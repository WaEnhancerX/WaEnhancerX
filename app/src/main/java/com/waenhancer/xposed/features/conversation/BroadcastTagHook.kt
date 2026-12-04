package com.waenhancer.xposed.features.conversation

import android.content.Context
import android.content.SharedPreferences
import android.graphics.drawable.Drawable
import android.os.Handler
import android.os.Looper
import android.util.LruCache
import android.view.View
import android.view.ViewGroup
import android.widget.HeaderViewListAdapter
import android.widget.ListAdapter
import android.widget.ListView
import android.widget.TextView
import com.waenhancer.xposed.core.BaseFeature
import com.waenhancer.xposed.core.db.MessageStore
import com.waenhancer.xposed.core.wa.WaMessage
import com.waenhancer.xposed.utils.ActivityTracker
import com.waenhancer.xposed.utils.HookErrors
import com.waenhancer.xposed.utils.HostResourceIds
import de.robv.android.xposed.XC_MethodHook
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors

/**
 * Marks received messages that arrived through a broadcast list with an icon beside their time.
 *
 * Whether a message was broadcast is read from the "broadcast" column of WhatsApp's own message
 * table, off the UI thread, and remembered per message id so rebinding rows stays cheap.
 */
class BroadcastTagHook(
    context: Context,
    classLoader: ClassLoader,
    prefs: SharedPreferences
) : BaseFeature(context, classLoader, prefs) {

    override val name: String
        get() = "Broadcast Message Icon"

    private val hookedAdapters = ConcurrentHashMap.newKeySet<Class<*>>()
    private val messageFields = ConcurrentHashMap<Class<*>, Field>()
    private val known = LruCache<String, Boolean>(CACHE_SIZE)
    private val lookups = Executors.newSingleThreadExecutor { task ->
        Thread(task, "waex-broadcast-tag").apply { isDaemon = true }
    }
    private val main = Handler(Looper.getMainLooper())

    /** What this hook put on a date view, so a recycled row gets its own drawables back. */
    private class Mark(val messageId: String) {
        var original: Array<Drawable?>? = null
        var originalPadding = 0
    }

    override fun hook() {
        if (!isEnabled(PREF_KEY, false)) return
        WaMessage.init(context, classLoader)
        WaMessage.requireKeyContract()
        XposedHelpers.findAndHookMethod(
            ListView::class.java, "setAdapter", ListAdapter::class.java,
            object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    val activity = ActivityTracker.getCurrentActivity() ?: return
                    if (!activity.javaClass.simpleName.contains("Conversation")) return
                    var adapter = param.args[0] as? ListAdapter ?: return
                    if (adapter is HeaderViewListAdapter) adapter = adapter.wrappedAdapter
                    hookRows(adapter.javaClass)
                }
            }
        )
    }

    private fun hookRows(adapterClass: Class<*>) {
        if (!hookedAdapters.add(adapterClass)) return
        val getView = findGetView(adapterClass) ?: return
        XposedBridge.hookMethod(getView, object : XC_MethodHook() {
            override fun afterHookedMethod(param: MethodHookParam) {
                try {
                    val adapter = param.thisObject as? ListAdapter ?: return
                    val row = param.result as? ViewGroup ?: return
                    val position = param.args[0] as? Int ?: return
                    bind(row, messageOf(adapter.getItem(position)))
                } catch (error: Throwable) {
                    HookErrors.swallowed("BroadcastTagHook", error)
                }
            }
        })
    }

    private fun findGetView(type: Class<*>): Method? =
        generateSequence<Class<*>>(type) { it.superclass }
            .mapNotNull { current ->
                current.declaredMethods.firstOrNull {
                    it.name == "getView" && !Modifier.isAbstract(it.modifiers) &&
                        it.parameterTypes.contentEquals(
                            arrayOf(Int::class.javaPrimitiveType, View::class.java, ViewGroup::class.java)
                        )
                }
            }
            .firstOrNull()

    /** Adapter items are either the message itself or a holder with a message-typed field. */
    private fun messageOf(item: Any?): Any? {
        if (item == null || WaMessage.isMessage(item)) return item
        val messageClass = WaMessage.messageClass() ?: return null
        val field = messageFields[item.javaClass]
            ?: generateSequence<Class<*>>(item.javaClass) { it.superclass }
                .flatMap { it.declaredFields.asSequence() }
                .firstOrNull {
                    !Modifier.isStatic(it.modifiers) && messageClass.isAssignableFrom(it.type)
                }
                ?.also {
                    it.isAccessible = true
                    messageFields[item.javaClass] = it
                }
        return field?.get(item)
    }

    private fun bind(row: ViewGroup, message: Any?) {
        val dateId = HostResourceIds.id(row.context, "date")
        if (dateId <= 0) return
        val date = row.findViewById<View>(dateId) as? TextView ?: return
        clear(date)
        if (!isEnabled(PREF_KEY, false) || WaMessage.isFromMe(message) != false) return
        val id = WaMessage.id(message) ?: return
        val mark = Mark(id)
        XposedHelpers.setAdditionalInstanceField(date, FIELD_MARK, mark)
        val cached = known.get(id)
        if (cached != null) {
            if (cached) show(date, mark)
            return
        }
        lookups.execute {
            val broadcast = readBroadcast(id) ?: return@execute
            known.put(id, broadcast)
            if (broadcast) main.post {
                // The row may have been recycled for another message while the database was read.
                if (XposedHelpers.getAdditionalInstanceField(date, FIELD_MARK) === mark) show(date, mark)
            }
        }
    }

    /** Null when the message row cannot be read yet, so that it is asked for again later. */
    private fun readBroadcast(messageId: String): Boolean? = try {
        MessageStore.getInstance(context).database?.rawQuery(QUERY, arrayOf(messageId))?.use {
            if (it.moveToFirst()) it.getInt(0) != 0 else null
        }
    } catch (error: Throwable) {
        HookErrors.swallowed("BroadcastTagHook", error)
        null
    }

    private fun show(date: TextView, mark: Mark) {
        val resource = HostResourceIds.resolve(date.context, ICON_NAME, "drawable")
        if (resource == 0) return
        val icon = date.context.getDrawable(resource)?.mutate() ?: return
        val size = date.textSize.toInt()
        icon.setBounds(0, 0, size, size)
        icon.setTint(date.currentTextColor)
        val current = date.compoundDrawablesRelative
        mark.original = current
        mark.originalPadding = date.compoundDrawablePadding
        date.compoundDrawablePadding = (ICON_GAP_DP * date.resources.displayMetrics.density).toInt()
        date.setCompoundDrawablesRelative(icon, current[1], current[2], current[3])
    }

    private fun clear(date: TextView) {
        val mark = XposedHelpers.getAdditionalInstanceField(date, FIELD_MARK) as? Mark ?: return
        XposedHelpers.removeAdditionalInstanceField(date, FIELD_MARK)
        val original = mark.original ?: return
        date.compoundDrawablePadding = mark.originalPadding
        date.setCompoundDrawablesRelative(original[0], original[1], original[2], original[3])
    }

    companion object {
        const val PREF_KEY = "broadcast_tag"
        private const val FIELD_MARK = "waex_broadcast_mark"
        private const val ICON_NAME = "wds_ic_broadcast_message"
        private const val ICON_GAP_DP = 3
        private const val CACHE_SIZE = 2000
        private const val QUERY =
            "SELECT broadcast FROM message WHERE key_id = ? AND from_me = 0 LIMIT 1"
    }
}
