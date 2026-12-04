package com.waenhancer.xposed.features.privacy

import android.content.Context
import com.waenhancer.xposed.core.HookRegistrar
import com.waenhancer.xposed.core.devkit.DexSearchEngine
import com.waenhancer.xposed.utils.ActivityTracker
import com.waenhancer.xposed.utils.HookErrors
import com.waenhancer.xposed.utils.HostFields
import de.robv.android.xposed.XC_MethodHook
import org.luckypray.dexkit.DexKitBridge
import org.luckypray.dexkit.query.FindClass
import org.luckypray.dexkit.query.FindMethod
import org.luckypray.dexkit.query.enums.StringMatchType
import org.luckypray.dexkit.query.matchers.ClassMatcher
import org.luckypray.dexkit.query.matchers.MethodMatcher
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.util.concurrent.locks.ReentrantReadWriteLock
import kotlin.concurrent.write

/**
 * Keeps locked chats out of the places besides notifications and the contact picker that would
 * still name them: the calls tab, status updates, status playback and the missed call
 * notification. Each surface is installed on its own, so one that a build changed does not take
 * the others with it.
 *
 * @param locked the identities to hide right now; empty while the feature is off.
 */
internal class LockedChatSurfaces(
    private val context: Context,
    private val classLoader: ClassLoader,
    private val locked: () -> Set<String>
) {

    fun install() {
        surface("call history", ::hookCallHistory)
        surface("status updates", ::hookStatusUpdates)
        surface("status playback", ::hookStatusPlayback)
        surface("missed call notification", ::hookMissedCalls)
    }

    private fun surface(label: String, install: () -> Boolean) {
        try {
            if (!install()) HookRegistrar.BRIDGE.log("$TAG $label target not found")
        } catch (error: Throwable) {
            HookRegistrar.BRIDGE.log("$TAG $label hook failed: ${error.javaClass.simpleName}")
        }
    }

    private fun hookCallHistory(): Boolean {
        val build = method("waex_locked_call_history_v1") { bridge, loader ->
            val viewModel = bridge.findClass(
                FindClass.create().matcher(
                    ClassMatcher.create().className(CALLS_VIEW_MODEL, StringMatchType.EndsWith)
                )
            ).singleOrNull()?.getInstance(loader) ?: return@method null
            viewModel.declaredMethods.singleOrNull { isHistoryBuilder(it, viewModel) }
        } ?: return false
        before(build) { param, hidden ->
            val history = param.args[HISTORY_MAP] as? Map<*, *> ?: return@before
            LockedRowFilter.map(history, hidden, ::callRowIds)?.let { param.args[HISTORY_MAP] = it }
        }
        return true
    }

    private fun hookStatusUpdates(): Boolean {
        val updates = DexSearchEngine.getInstance().findClassWithCache(
            context, classLoader, "waex_locked_status_updates_v1"
        ) { bridge, loader ->
            bridge.findClass(
                FindClass.create().matcher(
                    ClassMatcher.create().addUsingString("StatusListUpdates", StringMatchType.Contains)
                )
            ).singleOrNull()?.getInstance(loader)
        } ?: return false
        HookRegistrar.BRIDGE.hookAllConstructors(updates, callback { param, hidden ->
            for (index in param.args.indices) {
                val rows = param.args[index] as? List<*> ?: continue
                LockedRowFilter.list(rows, hidden, ContactIdentityExtractor::identities)
                    ?.let { param.args[index] = it }
            }
        })
        return true
    }

    private fun hookStatusPlayback(): Boolean {
        val populate = method("waex_locked_status_playback_v1", ::findPlaybackPopulator)
            ?: return false
        before(populate) { param, hidden ->
            val contacts = param.args[PLAYBACK_LIST] as? List<*> ?: return@before
            val shown = LockedRowFilter.withoutRequested(hidden, requestedChats())
            LockedRowFilter.list(contacts, shown, ContactIdentityExtractor::identities)
                ?.let { param.args[PLAYBACK_LIST] = it }
        }
        return true
    }

    private fun hookMissedCalls(): Boolean {
        val update = method("waex_locked_missed_calls_v1") { bridge, loader ->
            bridge.findMethod(
                FindMethod.create().matcher(
                    MethodMatcher.create()
                        .modifiers(Modifier.STATIC)
                        .returnType("void")
                        .paramCount(MISSED_CALL_PARAMS)
                        .addUsingString("missedcallnotification/update count: ", StringMatchType.Contains)
                )
            ).singleOrNull()?.getMethodInstance(loader)
        } ?: return false
        before(update) { param, hidden -> param.args[0]?.let { dropMissedCalls(it, hidden) } }
        return true
    }

    /** The notification is rebuilt from the manager's own list, so the records are removed there. */
    private fun dropMissedCalls(manager: Any, hidden: Set<String>) {
        val fields = HostFields.declared(manager.javaClass).filterNot { Modifier.isStatic(it.modifiers) }
        val calls = fields.singleOrNull { List::class.java.isAssignableFrom(it.type) } ?: return
        val lock = fields.singleOrNull { it.type == ReentrantReadWriteLock::class.java }
            ?.get(manager) as? ReentrantReadWriteLock ?: return
        lock.write {
            val records = calls.get(manager) as? List<*> ?: return
            LockedRowFilter.list(records, hidden, ::callRecordIds)?.let { calls.set(manager, it) }
        }
    }

    private fun callRecordIds(record: Any): Collection<String> =
        ContactIdentityExtractor.identities(LockedCallPeer.of(record))

    /** A calls tab row exposes its chat through getJid(). */
    private fun callRowIds(row: Any): Collection<String> {
        val getJid = row.javaClass.methods.firstOrNull { it.name == "getJid" && it.parameterTypes.isEmpty() }
            ?: return emptyList()
        getJid.isAccessible = true
        return ContactIdentityExtractor.identities(getJid.invoke(row))
    }

    /** Chat ids the visible screen was opened with. */
    private fun requestedChats(): List<String> {
        val extras = ActivityTracker.getCurrentActivity()?.intent?.extras ?: return emptyList()
        return extras.keySet().mapNotNull { extras.getString(it) }.filter { '@' in it }
    }

    /**
     * The playback pager is filled from a list of contacts by a static (carousel, list, boolean)
     * method. The carousel is recognised from the page navigation routine, which asks it for the
     * index of a chat id.
     */
    private fun findPlaybackPopulator(bridge: DexKitBridge, loader: ClassLoader): Method? {
        val navigation = bridge.findMethod(
            FindMethod.create().matcher(
                MethodMatcher.create().addUsingString(
                    "StatusPlaybackActivity/archive end-of-chain reached, finishing",
                    StringMatchType.Contains
                )
            )
        ).singleOrNull() ?: return null
        val carousel = navigation.invokes
            .filter { it.returnTypeName == "int" && it.paramTypeNames == listOf("java.lang.String") }
            .mapNotNull { runCatching { it.getMethodInstance(loader).declaringClass }.getOrNull() }
            .distinct()
            .singleOrNull { isCarousel(it) } ?: return null
        return bridge.findMethod(
            FindMethod.create().matcher(
                MethodMatcher.create()
                    .modifiers(Modifier.STATIC)
                    .returnType("void")
                    .paramTypes(carousel.name, "java.util.List", "boolean")
            )
        ).singleOrNull()?.getMethodInstance(loader)
    }

    private fun isCarousel(type: Class<*>): Boolean {
        val fields = HostFields.declared(type)
        return fields.any { List::class.java.isAssignableFrom(it.type) } &&
            fields.any { Map::class.java.isAssignableFrom(it.type) }
    }

    private fun isHistoryBuilder(method: Method, viewModel: Class<*>): Boolean =
        Modifier.isStatic(method.modifiers) && method.returnType == Void.TYPE &&
            method.parameterTypes.contentEquals(
                arrayOf(
                    viewModel, ArrayList::class.java, LinkedHashMap::class.java,
                    List::class.java, List::class.java
                )
            )

    private fun method(key: String, find: (DexKitBridge, ClassLoader) -> Method?): Method? =
        DexSearchEngine.getInstance().findMethodWithCache(context, classLoader, key) { bridge, loader ->
            find(bridge, loader)
        }

    private fun before(target: Method, action: (XC_MethodHook.MethodHookParam, Set<String>) -> Unit) {
        HookRegistrar.BRIDGE.hookMethod(target, callback(action))
    }

    /** Runs [action] only while something is hidden; a failure leaves WhatsApp untouched. */
    private fun callback(action: (XC_MethodHook.MethodHookParam, Set<String>) -> Unit) =
        object : XC_MethodHook() {
            override fun beforeHookedMethod(param: MethodHookParam) {
                try {
                    val hidden = locked()
                    if (hidden.isNotEmpty()) action(param, hidden)
                } catch (error: Throwable) {
                    HookErrors.swallowed("LockedChatSurfaces", error)
                }
            }
        }

    private companion object {
        const val TAG = "[WAEX][LockedChats]"
        const val CALLS_VIEW_MODEL = ".CallsHistoryFragmentViewModel"
        const val HISTORY_MAP = 2
        const val PLAYBACK_LIST = 1
        const val MISSED_CALL_PARAMS = 3
    }
}
