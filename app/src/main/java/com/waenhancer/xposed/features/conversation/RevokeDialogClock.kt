package com.waenhancer.xposed.features.conversation

import android.content.Context
import com.waenhancer.xposed.core.HookRegistrar
import com.waenhancer.xposed.core.db.MessageStore
import com.waenhancer.xposed.core.devkit.DexSearchEngine
import com.waenhancer.xposed.core.wa.WaMessage
import com.waenhancer.xposed.utils.HookErrors
import de.robv.android.xposed.XC_MethodHook
import org.luckypray.dexkit.query.FindClass
import org.luckypray.dexkit.query.FindMethod
import org.luckypray.dexkit.query.enums.StringMatchType
import org.luckypray.dexkit.query.matchers.ClassMatcher
import org.luckypray.dexkit.query.matchers.MethodMatcher
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.util.concurrent.TimeUnit

/**
 * Keeps "Delete for everyone" on offer in the delete dialog for older messages.
 *
 * Besides its yes/no revoke check, the dialog compares message ages against WhatsApp's own
 * server-corrected clock. While the dialog for recent enough messages is being built, and only
 * then, that clock reads zero so no age limit is exceeded. Messages past [MAX_AGE_MS] keep the
 * real clock: offering a revoke that old would only look like it worked.
 */
internal class RevokeDialogClock(
    private val context: Context,
    private val classLoader: ClassLoader,
    private val enabled: () -> Boolean
) {
    private val frozen = ThreadLocal<Boolean>()

    fun install() {
        WaMessage.init(context, classLoader)
        val clock = findClock()
        val dialog = findDeleteDialog()
        if (clock == null || dialog == null) {
            HookRegistrar.BRIDGE.log("$TAG delete dialog clock not found")
            return
        }
        HookRegistrar.BRIDGE.hookMethod(clock, object : XC_MethodHook() {
            override fun afterHookedMethod(param: MethodHookParam) {
                if (frozen.get() == true) param.result = 0L
            }
        })
        HookRegistrar.BRIDGE.hookMethod(dialog, object : XC_MethodHook() {
            override fun beforeHookedMethod(param: MethodHookParam) {
                if (enabled() && selectionIsRecent(param.args)) frozen.set(true)
            }

            override fun afterHookedMethod(param: MethodHookParam) {
                frozen.remove()
            }
        })
    }

    private fun selectionIsRecent(args: Array<Any?>): Boolean = try {
        val selection = args.firstNotNullOfOrNull { it as? Set<*> }.orEmpty()
        val ids = selection.mapNotNull { WaMessage.id(it) }
        ids.isNotEmpty() && isWithinWindow(oldestTimestamp(ids), System.currentTimeMillis())
    } catch (error: Throwable) {
        HookErrors.swallowed("RevokeDialogClock", error)
        false
    }

    private fun oldestTimestamp(ids: List<String>): Long? {
        val database = MessageStore.getInstance(context).database?.takeIf { it.isOpen } ?: return null
        val slots = ids.joinToString(",") { "?" }
        val sql = "SELECT MIN(timestamp) FROM message WHERE from_me = 1 AND key_id IN ($slots)"
        return database.rawQuery(sql, ids.toTypedArray()).use { cursor ->
            if (cursor.moveToFirst() && !cursor.isNull(0)) cursor.getLong(0) else null
        }
    }

    /** The single static long reader of the class that processes server time updates. */
    private fun findClock(): Method? = DexSearchEngine.getInstance().findMethodWithCache(
        context, classLoader, "waex_revoke_server_clock_v1"
    ) { bridge, loader ->
        bridge.findClass(
            FindClass.create().matcher(
                ClassMatcher.create()
                    .addUsingString("app/time server update processed", StringMatchType.Contains)
            )
        ).singleOrNull()?.getInstance(loader)?.declaredMethods?.singleOrNull {
            Modifier.isStatic(it.modifiers) && it.returnType == Long::class.javaPrimitiveType
        }
    }

    private fun findDeleteDialog(): Method? = DexSearchEngine.getInstance().findMethodWithCache(
        context, classLoader, "waex_delete_dialog_builder_v1"
    ) { bridge, loader ->
        bridge.findMethod(
            FindMethod.create().matcher(
                MethodMatcher.create()
                    .addUsingString("dialog/delete no messages", StringMatchType.Contains)
                    .addUsingString("pref_delete_media", StringMatchType.Contains)
            )
        ).singleOrNull { "java.util.Set" in it.paramTypeNames }?.getMethodInstance(loader)
    }

    companion object {
        private const val TAG = "[WAEX][RevokeClock]"
        private val MAX_AGE_MS = TimeUnit.DAYS.toMillis(3)

        @JvmStatic
        fun isWithinWindow(oldest: Long?, now: Long): Boolean =
            oldest != null && now - oldest <= MAX_AGE_MS
    }
}
