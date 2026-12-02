package com.waenhancer.xposed.features.conversation

import android.content.Context
import android.content.SharedPreferences
import android.graphics.PorterDuff
import android.os.Handler
import android.os.Looper
import android.util.LruCache
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.HeaderViewListAdapter
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ListAdapter
import android.widget.ListView
import android.widget.TextView

import com.waenhancer.xposed.core.BaseFeature
import com.waenhancer.xposed.core.db.HideSeenStore
import com.waenhancer.xposed.core.wa.WaJid
import com.waenhancer.xposed.core.wa.WaMessage
import com.waenhancer.xposed.utils.ActivityTracker
import com.waenhancer.xposed.utils.HookErrors

import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers

import java.lang.ref.WeakReference
import java.lang.reflect.Field
import java.lang.reflect.Modifier
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Seen Trace.
 *
 * Marks every received message with a small colored dot that tells you whether your own read
 * receipt actually went out: green when WhatsApp (or a manual / blue-on-reply send) delivered the
 * receipt, red when it was withheld (Ghost Mode, Hide blue ticks, Hide delivered). View-once and
 * voice media additionally tint their play icon to mirror the "played" receipt.
 *
 * The truth comes from [HideSeenStore], the same ledger WAEX's receipt-privacy hooks write to. The
 * logic follows WaEnhancer's "View Seen Tick", but reworked for WAEX: each chat's receipt state is
 * read once off the main thread and cached per JID, so binding a row while scrolling never touches
 * SQLite; live changes arrive through [HideSeenStore.ReceiptChangeListener] and flip only the
 * affected bubble.
 */
class SeenTraceHook(
    context: Context,
    classLoader: ClassLoader,
    prefs: SharedPreferences
) : BaseFeature(context, classLoader, prefs) {

    override val name: String get() = "Seen Trace"

    override val category: String get() = "Conversation"

    @Throws(Throwable::class)
    override fun hook() {
        if (!isEnabled(PREF_KEY, false)) return

        WaMessage.init(context, classLoader)

        HideSeenStore.setChangeListener { jid, messageId, type, sent ->
            onReceiptChanged(jid, messageId, type, sent)
        }

        hookConversationAdapter()
    }

    // ─── Row binding ─────────────────────────────────────────────────────

    private fun hookConversationAdapter() {
        XposedHelpers.findAndHookMethod(
            ListView::class.java, "setAdapter", ListAdapter::class.java,
            object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    if (!isEnabled(PREF_KEY, false)) return
                    val activity = ActivityTracker.getCurrentActivity() ?: return
                    if (!activity.javaClass.simpleName.contains("Conversation")) return

                    var adapter = param.args[0] as? ListAdapter ?: return
                    if (adapter is HeaderViewListAdapter) adapter = adapter.wrappedAdapter ?: return
                    if (!hookedAdapterClasses.add(adapter.javaClass)) return

                    val getView = findConcreteGetView(adapter.javaClass) ?: return
                    XposedBridge.hookMethod(getView, object : XC_MethodHook() {
                        override fun afterHookedMethod(p: MethodHookParam) {
                            if (!isEnabled(PREF_KEY, false)) return
                            val activeAdapter = p.thisObject as? ListAdapter ?: return
                            val row = p.result as? ViewGroup ?: return
                            val item = try {
                                activeAdapter.getItem(p.args[0] as Int)
                            } catch (t: Throwable) {
                                HookErrors.swallowed(TAG, t); return
                            }
                            val message = unwrapMessage(item) ?: return
                            bindRow(row, message)
                        }
                    })
                }
            }
        )
    }

    private fun bindRow(row: ViewGroup, message: Any) {
        val fromMe = WaMessage.isFromMe(message)
        // Only received messages carry a receipt we may have withheld.
        if (fromMe == null || fromMe) {
            clearRow(row)
            return
        }

        val chat = WaMessage.remoteJid(message)
        val messageId = WaMessage.id(message)
        if (chat == null || messageId == null || messageId.isEmpty() || !isTrackableChat(chat)) {
            clearRow(row)
            return
        }

        val dot = ensureDot(row) ?: return
        XposedHelpers.setAdditionalInstanceField(dot, FIELD_MSG_ID, messageId)
        XposedHelpers.setAdditionalInstanceField(dot, FIELD_JID, chat)
        registerDot(messageId, dot)

        applyRead(dot, cachedState(chat, messageId, HideSeenStore.TYPE_READ))

        val mediaType = WaMessage.mediaType(message)
        if (WaMessage.isViewOnceType(mediaType) || WaMessage.isVoiceNoteType(mediaType)) {
            applyPlayed(row, cachedState(chat, messageId, HideSeenStore.TYPE_PLAYED))
        } else {
            clearPlayedTint(row)
        }

        // Unknown state means this JID's ledger is not in the cache yet: load it once, off the
        // main thread, then flip every bound row for the chat.
        if (!isLoaded(chat)) loadChatAsync(chat)
    }

    private fun clearRow(row: ViewGroup) {
        findDot(row)?.let {
            it.visibility = View.GONE
            XposedHelpers.setAdditionalInstanceField(it, FIELD_MSG_ID, null)
        }
        clearPlayedTint(row)
    }

    // ─── Indicator rendering (main thread) ───────────────────────────────

    private fun applyRead(dot: TextView, sent: Boolean?) {
        if (sent == null) {
            dot.visibility = View.GONE
            return
        }
        dot.visibility = View.VISIBLE
        dot.setTextColor(if (sent) COLOR_SENT else COLOR_WITHHELD)
    }

    private fun applyPlayed(row: ViewGroup, played: Boolean?) {
        val icon = playIcon(row) ?: return
        if (played == null) {
            icon.clearColorFilter()
        } else {
            icon.setColorFilter(if (played) COLOR_SENT else COLOR_WITHHELD, PorterDuff.Mode.SRC_ATOP)
        }
    }

    private fun clearPlayedTint(row: ViewGroup) {
        playIcon(row)?.clearColorFilter()
    }

    private fun ensureDot(row: ViewGroup): TextView? {
        findDot(row)?.let { return it }
        val wrapper = dateWrapper(row) ?: return null
        return TextView(row.context).apply {
            tag = DOT_TAG
            textSize = 9f
            text = DOT_GLYPH
            visibility = View.GONE
            val lp = ViewGroup.MarginLayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
            )
            lp.marginStart = dp(context, 3f)
            layoutParams = lp
            if (this@apply.parent == null) {
                if (wrapper is LinearLayout) wrapper.gravity = wrapper.gravity or Gravity.CENTER_VERTICAL
                wrapper.addView(this)
            }
        }
    }

    private fun findDot(row: ViewGroup): TextView? =
        dateWrapper(row)?.findViewWithTag(DOT_TAG) as? TextView

    private fun dateWrapper(row: ViewGroup): ViewGroup? {
        resolveIds(row.context)
        if (dateWrapperId > 0) return row.findViewById(dateWrapperId) as? ViewGroup
        return null
    }

    private fun playIcon(row: ViewGroup): ImageView? {
        resolveIds(row.context)
        if (playIconId > 0) return row.findViewById(playIconId) as? ImageView
        return null
    }

    private fun resolveIds(ctx: Context) {
        if (idsResolved) return
        val res = ctx.resources
        val pkg = ctx.packageName
        dateWrapperId = res.getIdentifier("date_wrapper", "id", pkg)
        playIconId = res.getIdentifier("view_once_control_icon", "id", pkg)
        idsResolved = true
    }

    // ─── Per-JID cache ───────────────────────────────────────────────────

    private fun cachedState(jid: String, messageId: String, type: Int): Boolean? {
        synchronized(CACHE_LOCK) {
            val cache = jidCache.get(jid) ?: return null
            val map = if (type == HideSeenStore.TYPE_PLAYED) cache.played else cache.read
            return map[messageId]
        }
    }

    private fun isLoaded(jid: String): Boolean = loadedJids.containsKey(jid)

    private fun loadChatAsync(jid: String) {
        if (loadingJids.putIfAbsent(jid, true) != null) return
        loadExecutor.execute {
            try {
                val read = HashMap<String, Boolean>()
                val played = HashMap<String, Boolean>()
                // A chat can appear under both its phone and LID identity in the ledger.
                for (alias in WaJid.aliases(context, jid)) {
                    fill(read, alias, HideSeenStore.TYPE_READ)
                    fill(played, alias, HideSeenStore.TYPE_PLAYED)
                }
                synchronized(CACHE_LOCK) {
                    val cache = jidCache.get(jid) ?: JidCache().also { jidCache.put(jid, it) }
                    read.forEach { (k, v) -> cache.read[k] = v }
                    played.forEach { (k, v) -> cache.played[k] = v }
                }
                loadedJids[jid] = true
                requestRefresh()
            } catch (t: Throwable) {
                HookErrors.swallowed(TAG, t)
            } finally {
                loadingJids.remove(jid)
            }
        }
    }

    private fun fill(into: HashMap<String, Boolean>, jid: String, type: Int) {
        val store = HideSeenStore.getInstance(context)
        store.getHideSeenMessages(jid, type, true).forEach { into[it.messageId] = true }
        store.getHideSeenMessages(jid, type, false).forEach { into[it.messageId] = false }
    }

    // ─── Live updates ────────────────────────────────────────────────────

    private fun onReceiptChanged(jid: String, messageId: String, type: Int, sent: Boolean) {
        synchronized(CACHE_LOCK) {
            val cache = jidCache.get(jid) ?: JidCache().also { jidCache.put(jid, it) }
            if (type == HideSeenStore.TYPE_PLAYED) cache.played[messageId] = sent
            else cache.read[messageId] = sent
        }
        if (type != HideSeenStore.TYPE_READ) {
            // Media play state has no single owning view registered; a rebind on scroll picks it up.
            return
        }
        val ref = dotRegistry[messageId] ?: return
        uiHandler.post {
            val dot = ref.get() ?: return@post
            if (messageId == XposedHelpers.getAdditionalInstanceField(dot, FIELD_MSG_ID)) {
                applyRead(dot, sent)
            }
        }
    }

    private fun registerDot(messageId: String, dot: TextView) {
        dotRegistry[messageId] = WeakReference(dot)
    }

    /** Re-reads every currently bound dot from the cache after a chat's ledger loads. */
    private fun requestRefresh() {
        if (!refreshScheduled.compareAndSet(false, true)) return
        uiHandler.postDelayed({
            refreshScheduled.set(false)
            for ((messageId, ref) in dotRegistry) {
                val dot = ref.get()
                if (dot == null) {
                    // The row was recycled away and garbage-collected; drop the dead entry.
                    dotRegistry.remove(messageId, ref)
                    continue
                }
                if (messageId != XposedHelpers.getAdditionalInstanceField(dot, FIELD_MSG_ID)) continue
                val jid = XposedHelpers.getAdditionalInstanceField(dot, FIELD_JID) as? String ?: continue
                applyRead(dot, cachedState(jid, messageId, HideSeenStore.TYPE_READ))
            }
        }, REFRESH_DEBOUNCE_MS)
    }

    // ─── Message / adapter reflection ────────────────────────────────────

    private fun unwrapMessage(item: Any?): Any? {
        if (item == null) return null
        if (WaMessage.isMessage(item)) return item
        val type = item.javaClass
        if (wrapperMisses.contains(type)) return null
        val cached = wrapperField[type]
        if (cached != null) {
            return try {
                cached.get(item)
            } catch (t: Throwable) {
                HookErrors.swallowed(TAG, t); null
            }
        }
        val messageClass = WaMessage.messageClass() ?: return null
        var current: Class<*>? = type
        while (current != null && current != Any::class.java) {
            for (field in current.declaredFields) {
                if (Modifier.isStatic(field.modifiers)) continue
                if (!messageClass.isAssignableFrom(field.type)) continue
                return try {
                    field.isAccessible = true
                    wrapperField[type] = field
                    field.get(item)
                } catch (t: Throwable) {
                    HookErrors.swallowed(TAG, t); null
                }
            }
            current = current.superclass
        }
        wrapperMisses.add(type)
        return null
    }

    private fun findConcreteGetView(adapterClass: Class<*>): java.lang.reflect.Method? {
        var current: Class<*>? = adapterClass
        while (current != null && current != Any::class.java) {
            try {
                val method = current.getDeclaredMethod(
                    "getView", Int::class.javaPrimitiveType, View::class.java, ViewGroup::class.java
                )
                if (!Modifier.isAbstract(method.modifiers)) {
                    method.isAccessible = true
                    return method
                }
            } catch (ignored: NoSuchMethodException) {
                // Inherited from an obfuscated base; keep walking up.
            }
            current = current.superclass
        }
        return null
    }

    private fun isTrackableChat(chat: String): Boolean =
        WaJid.isPhone(chat) || WaJid.isLid(chat) || WaJid.isGroup(chat)

    private val hookedAdapterClasses: MutableSet<Class<*>> =
        Collections.newSetFromMap(ConcurrentHashMap())

    companion object {
        const val PREF_KEY = "seen_trace"
        private const val TAG = "SeenTraceHook"

        private const val DOT_TAG = "waex_seen_trace"
        private const val DOT_GLYPH = "●" // ●
        private const val FIELD_MSG_ID = "waex_seen_trace_msg_id"
        private const val FIELD_JID = "waex_seen_trace_jid"

        private const val COLOR_SENT = 0xFF25D366.toInt()      // WhatsApp green: receipt delivered
        private const val COLOR_WITHHELD = 0xFFF15C6D.toInt()  // red: receipt withheld

        private const val JID_CACHE_SIZE = 24
        private const val REFRESH_DEBOUNCE_MS = 80L

        @Volatile private var idsResolved = false
        @Volatile private var dateWrapperId = 0
        @Volatile private var playIconId = 0

        private val CACHE_LOCK = Any()
        private val loadingJids = ConcurrentHashMap<String, Boolean>()
        private val loadedJids = ConcurrentHashMap<String, Boolean>()
        private val jidCache = object : LruCache<String, JidCache>(JID_CACHE_SIZE) {
            override fun entryRemoved(evicted: Boolean, key: String, old: JidCache?, new: JidCache?) {
                loadedJids.remove(key)
            }
        }

        private val dotRegistry = ConcurrentHashMap<String, WeakReference<TextView>>()
        private val wrapperField = ConcurrentHashMap<Class<*>, Field>()
        private val wrapperMisses: MutableSet<Class<*>> =
            Collections.newSetFromMap(ConcurrentHashMap())

        private val uiHandler = Handler(Looper.getMainLooper())
        private val refreshScheduled = AtomicBoolean(false)
        private val loadExecutor = Executors.newSingleThreadExecutor { r ->
            Thread(r, "waex-seen-trace").apply { isDaemon = true }
        }

        private fun dp(ctx: Context, value: Float): Int =
            (value * ctx.resources.displayMetrics.density + 0.5f).toInt()
    }

    private class JidCache {
        val read = HashMap<String, Boolean>()
        val played = HashMap<String, Boolean>()
    }
}
