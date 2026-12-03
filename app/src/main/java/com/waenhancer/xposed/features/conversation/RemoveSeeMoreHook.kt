package com.waenhancer.xposed.features.conversation

import android.content.Context
import android.content.SharedPreferences
import com.waenhancer.xposed.core.BaseFeature
import com.waenhancer.xposed.core.devkit.DexSearchEngine
import de.robv.android.xposed.XC_MethodHook
import org.luckypray.dexkit.query.FindClass
import org.luckypray.dexkit.query.matchers.ClassMatcher
import org.luckypray.dexkit.query.matchers.MethodMatcher
import java.lang.reflect.Constructor

/**
 * Shows long messages in full instead of cutting them off behind "See more".
 *
 * WhatsApp describes how much of a message to render with a small limits object, built as
 * (page, maxChars, ...). For the collapsed first page the given character limit is used as is,
 * so raising it there leaves nothing to cut off. The class is recognised by its static
 * initializer, which sizes a second budget from the heap using 16, 16384, 64 and 512.
 */
class RemoveSeeMoreHook(
    context: Context,
    classLoader: ClassLoader,
    prefs: SharedPreferences
) : BaseFeature(context, classLoader, prefs) {

    override val name: String
        get() = "Remove See More"

    override fun hook() {
        if (!isEnabled(PREF_KEY, false)) return
        val limits = DexSearchEngine.getInstance().findClassWithCache(
            context, classLoader, CACHE_KEY
        ) { bridge, loader ->
            bridge.findClass(
                FindClass.create().matcher(
                    ClassMatcher.create().addMethod(
                        MethodMatcher.create().name("<clinit>").usingNumbers(16, 16384, 64, 512)
                    )
                )
            ).map { it.getInstance(loader) }.singleOrNull { limitsConstructor(it) != null }
        }
        val constructor = limits?.let { limitsConstructor(it) }
        if (constructor == null) {
            XposedBridge.log("$TAG message text limits class not found")
            return
        }
        XposedBridge.hookMethod(constructor, object : XC_MethodHook() {
            override fun beforeHookedMethod(param: MethodHookParam) {
                if (!isEnabled(PREF_KEY, false)) return
                val page = param.args[0] as? Int ?: return
                param.args[1] = expandedLimit(page, param.args[1] as? Int ?: return)
            }
        })
    }

    companion object {
        const val PREF_KEY = "removeseemore"
        private const val TAG = "[WAEX][SeeMore]"
        private const val CACHE_KEY = "waex_message_text_limits_v1"
        private const val FIRST_PAGE = 1

        /** The (page, maxChars, int, int, boolean) constructor every other one delegates to. */
        private fun limitsConstructor(type: Class<*>): Constructor<*>? = type.declaredConstructors
            .singleOrNull {
                val int = Int::class.javaPrimitiveType
                it.parameterTypes.contentEquals(
                    arrayOf(int, int, int, int, Boolean::class.javaPrimitiveType)
                )
            }

        /** Only the collapsed first page takes the limit as given; other pages derive their own. */
        @JvmStatic
        fun expandedLimit(page: Int, maxChars: Int): Int =
            if (page == FIRST_PAGE) Int.MAX_VALUE else maxChars
    }
}
