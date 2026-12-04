package com.waenhancer.xposed.features.conversation

import android.app.Activity
import android.content.Context
import android.content.SharedPreferences
import android.graphics.PorterDuff
import android.os.Handler
import android.os.Looper
import android.util.LongSparseArray
import android.util.LruCache
import android.util.SparseArray
import android.view.Gravity
import android.view.Menu
import android.view.MenuItem
import android.view.View
import android.view.ViewGroup
import android.widget.HeaderViewListAdapter
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ListAdapter
import android.widget.ListView
import android.widget.TextView
import android.widget.Toast

import com.waenhancer.app.R
import com.waenhancer.utils.UiText
import com.waenhancer.xposed.core.BaseFeature
import com.waenhancer.xposed.core.db.HideSeenStore
import com.waenhancer.xposed.core.devkit.DexSearchEngine
import com.waenhancer.xposed.core.wa.WaJid
import com.waenhancer.xposed.core.wa.WaMessage
import com.waenhancer.xposed.features.homescreen.MenuIconLoader
import com.waenhancer.xposed.features.privacy.BlueOnReplyHook
import com.waenhancer.xposed.utils.ActivityTracker
import com.waenhancer.xposed.utils.HookErrors
import com.waenhancer.xposed.utils.HostFields

import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers

import org.luckypray.dexkit.query.FindMethod
import org.luckypray.dexkit.query.matchers.MethodMatcher

import java.lang.ref.WeakReference
import java.lang.reflect.Field
import java.lang.reflect.Modifier
import java.util.Collections
import java.util.IdentityHashMap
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
        hookSelectionMenu()
        if (DEBUG) XposedBridge.log("$TAG installed (seen_trace on)")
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

    // ─── Selection menu ("Send blue tick" on long-press) ─────────────────

    /**
     * Adds a "Send blue tick" item to the message-selection action bar. Hooks the framework
     * entry points (plain and AppCompat) rather than any WhatsApp-specific selection class, so it
     * survives version changes. On tap, every selected received message that is still red (owed)
     * gets its read receipt sent; the rest are ignored. With no selection the user still has the
     * chat-wide "Send blue tick" overflow button (the seentick feature).
     */
    private fun hookSelectionMenu() {
        val handler = object : XC_MethodHook() {
            override fun afterHookedMethod(param: MethodHookParam) {
                try {
                    injectSelectionItem(param.thisObject, param.args)
                } catch (t: Throwable) {
                    HookErrors.swallowed(TAG, t)
                }
            }
        }
        var hooked = 0
        for (method in findActionModeCallbackMethods()) {
            try {
                XposedBridge.hookMethod(method, handler)
                hooked++
            } catch (t: Throwable) {
                HookErrors.swallowed(TAG, t)
            }
        }
        if (DEBUG) XposedBridge.log("$TAG hookSelectionMenu: hooked $hooked ActionMode.Callback methods")
    }

    /**
     * Every `onCreateActionMode` / `onPrepareActionMode` in the app, found by signature only — a
     * boolean method taking two parameters one of which is android.view.Menu. The obfuscated
     * action-mode parameter type is never named, so this holds across WhatsApp versions. We hook
     * them all and keep only the one whose callback actually owns selected messages.
     */
    private fun findActionModeCallbackMethods(): List<java.lang.reflect.Method> {
        val result = DexSearchEngine.getInstance().findMethodsWithCache(
            context, classLoader, "waex_seen_trace_actionmode_cb_v1"
        ) { bridge, loader ->
            val out = ArrayList<java.lang.reflect.Method>()
            for (data in bridge.findMethod(FindMethod.create().matcher(
                MethodMatcher.create().returnType("boolean").paramCount(2)
            ))) {
                if (!data.paramTypeNames.contains("android.view.Menu")) continue
                try {
                    out.add(data.getMethodInstance(loader))
                } catch (t: Throwable) {
                    HookErrors.swallowed(TAG, t)
                }
            }
            out.toTypedArray()
        }
        return result?.toList() ?: emptyList()
    }

    /**
     * [callback] is the ActionMode.Callback instance (the hook's receiver) — it owns the selected
     * messages directly. [args] are (ActionMode, Menu) in some order.
     */
    private fun injectSelectionItem(callback: Any?, args: Array<Any?>) {
        if (callback == null) return
        if (!isEnabled(PREF_KEY, false)) return
        val activity = ActivityTracker.getCurrentActivity() ?: return
        if (!activity.javaClass.simpleName.contains("Conversation")) return

        val menu = args.firstOrNull { it is Menu } as? Menu ?: return
        val mode = args.firstOrNull { it != null && it !is Menu }
        // The selection lives on the callback (or the mode). An empty result means this is some
        // other action mode (text selection, media) — leave it alone.
        val selected = selectedMessages(callback, mode)
        if (DEBUG) debugSelection("inject", callback, mode, selected)
        if (selected.isEmpty()) return
        if (menu.findItem(MENU_SEND_SEEN) != null) return

        val item = menu.add(0, MENU_SEND_SEEN, 0, UiText.get(R.string.waex_ui_send_blue_tick, "Send blue tick"))
        val icon = MenuIconLoader.load(context, "ic_waex_mark_read")
        if (icon != null) {
            item.icon = icon
        } else {
            val id = context.resources.getIdentifier("ic_notif_mark_read", "drawable", "com.whatsapp")
            if (id != 0) item.setIcon(id)
        }
        // Show as an icon alongside WhatsApp's own selection actions, like star/forward/delete.
        item.setShowAsAction(MenuItem.SHOW_AS_ACTION_IF_ROOM)
        item.setOnMenuItemClickListener {
            onSendSeenClicked(activity, callback, mode)
            true
        }
    }

    private fun onSendSeenClicked(activity: Activity, callback: Any, mode: Any?) {
        val byChat = LinkedHashMap<String, MutableSet<String>>()
        for (message in selectedMessages(callback, mode)) {
            val fromMe = WaMessage.isFromMe(message)
            if (fromMe == null || fromMe) continue
            val chat = WaMessage.remoteJid(message) ?: continue
            val id = WaMessage.id(message) ?: continue
            if (id.isEmpty() || !isTrackableChat(chat)) continue
            byChat.getOrPut(chat) { HashSet() }.add(id)
        }
        if (DEBUG) XposedBridge.log("$TAG click byChat=${byChat.mapValues { it.value.size }}")
        finishMode(mode)

        if (byChat.isEmpty()) {
            toast(activity, UiText.get(R.string.waex_ui_no_hidden_read_receipt_to_send, "No hidden read receipt to send"))
            return
        }

        loadExecutor.execute {
            var sent = 0
            var blocked = false
            for ((chat, ids) in byChat) {
                val result = BlueOnReplyHook.sendReadReceiptsForIds(chat, ids)
                if (result < 0) blocked = true else sent += result
            }
            val sentFinal = sent
            val blockedFinal = blocked
            uiHandler.post {
                val text = when {
                    sentFinal > 0 -> UiText.get(R.string.waex_ui_blue_tick_sent, "Blue ticks sent")
                    blockedFinal -> UiText.get(R.string.waex_ui_hide_delivered_receipts, "Hide Delivered Receipts")
                    else -> UiText.get(R.string.waex_ui_no_hidden_read_receipt_to_send, "No hidden read receipt to send")
                }
                toast(activity, text)
            }
        }
    }

    private fun toast(context: Context, text: String) {
        Toast.makeText(context, text, Toast.LENGTH_SHORT).show()
    }

    /**
     * The messages WhatsApp currently has selected. Found by shape, not by any obfuscated name:
     * the selection is a keyed container (Set / Map / SparseArray / LongSparseArray) of FMessage
     * objects — the same structure the Delete-for-me path relies on. Plain Lists are skipped so the
     * full timeline is never mistaken for a selection, and an implausibly large container is
     * rejected by the same reasoning.
     *
     * The callback is scanned first: it owns exactly the selected set, so the full message list
     * the activity holds is never in reach. The action mode is only a fallback.
     */
    private fun selectedMessages(callback: Any, mode: Any?): List<Any> {
        val fromCallback = scanRoot(callback)
        if (fromCallback.isNotEmpty()) return fromCallback
        return if (mode != null) scanRoot(mode) else emptyList()
    }

    private fun scanRoot(root: Any): List<Any> {
        val out = ArrayList<Any>()
        val visited = Collections.newSetFromMap(IdentityHashMap<Any, Boolean>())
        scanForSelection(root, 0, visited, out)
        return out
    }

    private fun finishMode(mode: Any?) {
        if (mode == null) return
        try {
            XposedHelpers.callMethod(mode, "finish")
        } catch (ignored: Throwable) {
            // ActionMode.finish() may be obfuscated on this build; leaving the bar open is harmless.
        }
    }

    private fun debugSelection(phase: String, callback: Any, mode: Any?, selected: List<Any>) {
        try {
            val summary = selected.joinToString(" | ") { m ->
                "fromMe=${WaMessage.isFromMe(m)} id=${WaMessage.id(m)?.take(6)} chat=${WaMessage.remoteJid(m)?.take(14)}"
            }
            XposedBridge.log("$TAG DBG $phase cb=${callback.javaClass.simpleName} selected=${selected.size} [$summary]")
            XposedBridge.log("$TAG DBG containers from callback:")
            dumpContainers(callback, 0, Collections.newSetFromMap(IdentityHashMap()))
            if (mode != null) {
                XposedBridge.log("$TAG DBG containers from mode:")
                dumpContainers(mode, 0, Collections.newSetFromMap(IdentityHashMap()))
            }
        } catch (t: Throwable) { HookErrors.swallowed(TAG, t) }
    }

    private fun dumpContainers(obj: Any?, depth: Int, visited: MutableSet<Any>) {
        if (obj == null || depth > MAX_SCAN_DEPTH || !visited.add(obj)) return
        var cls: Class<*>? = obj.javaClass
        while (cls != null && cls != Any::class.java) {
            for (field in try { HostFields.declared(cls) } catch (t: Throwable) { emptyArray<Field>() }) {
                if (Modifier.isStatic(field.modifiers) || field.type.isPrimitive) continue
                val value = try { field.get(obj) } catch (t: Throwable) { continue } ?: continue
                val msgCount = when (value) {
                    is Collection<*> -> value.count { it != null && WaMessage.key(it) != null }
                    is Map<*, *> -> value.values.count { it != null && WaMessage.key(it) != null } +
                        value.keys.count { it != null && WaMessage.key(it) != null }
                    is SparseArray<*> -> (0 until value.size()).count { WaMessage.key(value.valueAt(it)) != null }
                    is LongSparseArray<*> -> (0 until value.size()).count { WaMessage.key(value.valueAt(it)) != null }
                    else -> -1
                }
                val total = sizeOf(value)
                if (total in 1..20) {
                    val sample = sampleElement(value)
                    XposedBridge.log("$TAG DBG   ${cls!!.simpleName}.${field.name}: ${value.javaClass.simpleName} size=$total msgs=$msgCount el=${sample}")
                }
                if (msgCount < 0) {
                    val tn = value.javaClass.name
                    if (value !is Context && value !is android.content.res.Resources
                        && (tn.startsWith("com.whatsapp") || tn.startsWith("X."))
                    ) {
                        dumpContainers(value, depth + 1, visited)
                    }
                }
            }
            cls = cls.superclass
        }
    }

    private fun sizeOf(value: Any): Int = when (value) {
        is Collection<*> -> value.size
        is Map<*, *> -> value.size
        is SparseArray<*> -> value.size()
        is LongSparseArray<*> -> value.size()
        else -> -1
    }

    private fun sampleElement(value: Any): String {
        val e: Any? = when (value) {
            is Collection<*> -> value.firstOrNull()
            is Map<*, *> -> value.entries.firstOrNull()?.let { "${it.key?.javaClass?.simpleName}->${it.value?.javaClass?.simpleName}" }
            is SparseArray<*> -> if (value.size() > 0) value.valueAt(0) else null
            is LongSparseArray<*> -> if (value.size() > 0) value.valueAt(0) else null
            else -> null
        }
        if (e is String) return "String"
        return e?.javaClass?.simpleName ?: e?.toString() ?: "null"
    }

    private fun scanForSelection(obj: Any?, depth: Int, visited: MutableSet<Any>, out: MutableList<Any>) {
        if (obj == null || depth > MAX_SCAN_DEPTH || !visited.add(obj)) return
        var cls: Class<*>? = obj.javaClass
        while (cls != null && cls != Any::class.java) {
            val fields = try { HostFields.declared(cls) } catch (t: Throwable) { emptyArray<Field>() }
            for (field in fields) {
                if (Modifier.isStatic(field.modifiers) || field.type.isPrimitive) continue
                val value = try { field.get(obj) } catch (t: Throwable) { continue } ?: continue
                when (value) {
                    is Set<*> -> harvest(value, out)
                    is Map<*, *> -> { harvest(value.values, out); harvest(value.keys, out) }
                    is SparseArray<*> -> harvestSparse(value, out)
                    is LongSparseArray<*> -> harvestLongSparse(value, out)
                    else -> {
                        // Recurse only into WhatsApp's own objects (a selection manager/controller),
                        // never into framework types or collection internals — and never into a
                        // Context/Activity, whose message list is the whole chat, not a selection.
                        val typeName = value.javaClass.name
                        if (out.isEmpty() && value !is Context
                            && (typeName.startsWith("com.whatsapp") || typeName.startsWith("X."))
                        ) {
                            scanForSelection(value, depth + 1, visited, out)
                        }
                    }
                }
                // First keyed message container found is the selection; stop before merging others.
                if (out.isNotEmpty()) return
            }
            cls = cls.superclass
        }
    }

    private fun harvest(items: Iterable<*>, out: MutableList<Any>) {
        val local = ArrayList<Any>()
        for (element in items) {
            if (element != null && WaMessage.key(element) != null) {
                local.add(element)
                // A container this large is the full message list, not a user selection.
                if (local.size > SELECTION_SANITY_CAP) return
            }
        }
        out.addAll(local)
    }

    private fun harvestSparse(array: SparseArray<*>, out: MutableList<Any>) {
        val local = ArrayList<Any>()
        for (i in 0 until array.size()) {
            val element = array.valueAt(i) ?: continue
            if (WaMessage.key(element) != null) {
                local.add(element)
                if (local.size > SELECTION_SANITY_CAP) return
            }
        }
        out.addAll(local)
    }

    private fun harvestLongSparse(array: LongSparseArray<*>, out: MutableList<Any>) {
        val local = ArrayList<Any>()
        for (i in 0 until array.size()) {
            val element = array.valueAt(i) ?: continue
            if (WaMessage.key(element) != null) {
                local.add(element)
                if (local.size > SELECTION_SANITY_CAP) return
            }
        }
        out.addAll(local)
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
        private const val DEBUG = false

        private const val DOT_TAG = "waex_seen_trace"
        private const val DOT_GLYPH = "●" // ●
        private const val FIELD_MSG_ID = "waex_seen_trace_msg_id"
        private const val FIELD_JID = "waex_seen_trace_jid"

        private const val COLOR_SENT = 0xFF25D366.toInt()      // WhatsApp green: receipt delivered
        private const val COLOR_WITHHELD = 0xFFF15C6D.toInt()  // red: receipt withheld

        private const val JID_CACHE_SIZE = 24
        private const val REFRESH_DEBOUNCE_MS = 80L

        // Stable, unlikely-to-collide id for our selection-menu item.
        private const val MENU_SEND_SEEN = 0x7EAE0013
        private const val MAX_SCAN_DEPTH = 4
        private const val SELECTION_SANITY_CAP = 100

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
