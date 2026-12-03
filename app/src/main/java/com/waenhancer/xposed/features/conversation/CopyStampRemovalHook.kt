package com.waenhancer.xposed.features.conversation

import android.content.Context
import android.content.SharedPreferences
import com.waenhancer.xposed.core.BaseFeature
import com.waenhancer.xposed.core.devkit.DexSearchEngine
import de.robv.android.xposed.XC_MethodHook
import org.luckypray.dexkit.query.FindMethod
import org.luckypray.dexkit.query.enums.StringMatchType
import org.luckypray.dexkit.query.matchers.MethodMatcher

/**
 * Copies several messages as their text only, without the "[date] name:" stamp.
 *
 * WhatsApp's copy routine takes the selected messages as its last argument and adds a stamp to
 * each one only while that collection reports more than one entry. The hook hands it a view of
 * the same messages that reports a single entry until they have all been read.
 */
class CopyStampRemovalHook(
    context: Context,
    classLoader: ClassLoader,
    prefs: SharedPreferences
) : BaseFeature(context, classLoader, prefs) {

    override val name: String
        get() = "Remove Copied Message Stamp"

    override fun hook() {
        if (!isEnabled(PREF_KEY, false)) return
        val copy = DexSearchEngine.getInstance().findMethodWithCache(
            context, classLoader, CACHE_KEY
        ) { bridge, loader ->
            bridge.findMethod(
                FindMethod.create().matcher(
                    MethodMatcher.create()
                        .returnType("void")
                        .addUsingString("conversation/copymessage", StringMatchType.Contains)
                )
            ).singleOrNull { it.paramTypeNames.lastOrNull() == COLLECTION_TYPE }
                ?.getMethodInstance(loader)
        }
        if (copy == null || copy.parameterTypes.lastOrNull() != Collection::class.java) {
            XposedBridge.log("$TAG copy routine not found")
            return
        }
        XposedBridge.hookMethod(copy, object : XC_MethodHook() {
            override fun beforeHookedMethod(param: MethodHookParam) {
                if (!isEnabled(PREF_KEY, false)) return
                val index = param.args.lastIndex
                val messages = param.args[index] as? Collection<*> ?: return
                if (messages.size > 1) param.args[index] = UnstampedMessages(messages)
            }
        })
    }

    companion object {
        const val PREF_KEY = "stamp_copied_message"
        private const val TAG = "[WAEX][CopyStamp]"
        private const val CACHE_KEY = "waex_copy_messages_v1"
        private const val COLLECTION_TYPE = "java.util.Collection"
    }
}
