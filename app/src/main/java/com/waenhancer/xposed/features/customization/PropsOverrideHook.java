package com.waenhancer.xposed.features.customization;

import android.content.Context;
import android.content.SharedPreferences;
import androidx.annotation.NonNull;
import com.waenhancer.xposed.core.BaseFeature;
import com.waenhancer.xposed.core.devkit.DexSearchEngine;
import com.waenhancer.licensing.customprops.CustomAbPropsRuntime;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.callbacks.XCallback;
import org.luckypray.dexkit.query.FindMethod;
import org.luckypray.dexkit.query.enums.StringMatchType;
import org.luckypray.dexkit.query.matchers.MethodMatcher;
import org.luckypray.dexkit.result.MethodData;

import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;

/** Central, type-safe registry for WhatsApp MobileConfig/AB property overrides. */
public final class PropsOverrideHook extends BaseFeature {
    private static final String TAG = "[WAEX][PropsOverride]";
    private static boolean hookInstalled;

    public static final ConcurrentHashMap<Integer, Boolean> BOOLEANS = new ConcurrentHashMap<>();
    public static final ConcurrentHashMap<Integer, Integer> INTEGERS = new ConcurrentHashMap<>();
    public static final ConcurrentHashMap<Integer, Float> FLOATS = new ConcurrentHashMap<>();
    public static final ConcurrentHashMap<Integer, String> STRINGS = new ConcurrentHashMap<>();

    public static boolean isHookInstalled() {
        return hookInstalled;
    }

    public PropsOverrideHook(@NonNull Context context, @NonNull ClassLoader classLoader,
                             @NonNull SharedPreferences prefs) {
        super(context, classLoader, prefs);
    }

    @NonNull @Override public String getName() { return "Props Override"; }
    @NonNull @Override public String getCategory() { return "Core"; }

    @Override
    public void hook() {
        // IGStatus is native-only. WhatsApp's own Chats stories row is controlled
        // by this MobileConfig flag; no module-owned header is injected anymore.
        boolean igStatus = prefs.getBoolean("igstatus", false);
        boolean nativeIgStatus = prefs.getBoolean("native_igstatus", true);
        boolean oldStatus = prefs.getBoolean("oldstatus", false);
        setIntegerOverride(3877, true, oldStatus ? (igStatus ? 2 : 0) : 2);
        setBooleanOverride(25327, igStatus && nativeIgStatus, true);
        synchronized (PropsOverrideHook.class) {
            if (hookInstalled) return;
            Method booleanGetter = findFallbackGetter("waex_props_boolean_method", "Unknown BooleanField");
            Method integerGetter = findFallbackGetter("waex_props_integer_method", "Unknown IntField");
            Method floatGetter = findFallbackGetter("waex_props_float_method", "Unknown FloatField");
            Method stringGetter = findFallbackGetter("waex_props_string_method", "Unknown StringField");
            Method resolver = booleanGetter == null ? null : selectResolver(
                    booleanGetter.getDeclaringClass().getDeclaredMethods(),
                    booleanGetter.getDeclaringClass());
            // The getters stay hooked beside the resolver: newer builds read some properties
            // without passing through it, and applying the same override twice changes nothing.
            boolean hooked = hookPropertyMethod(resolver);
            hooked |= hookPropertyMethod(booleanGetter);
            hooked |= hookPropertyMethod(integerGetter);
            hooked |= hookPropertyMethod(floatGetter);
            hooked |= hookPropertyMethod(stringGetter);
            hookInstalled = hooked;
        }
    }

    /** Applies a declarative early MobileConfig boolean override from the feature registry. */
    public static void setBooleanOverride(int id, boolean enabled, boolean value) {
        if (enabled) {
            BOOLEANS.put(id, value);
        } else {
            BOOLEANS.remove(id);
        }
    }

    /** Applies a declarative early MobileConfig integer override from the feature registry. */
    public static void setIntegerOverride(int id, boolean enabled, int value) {
        if (enabled) {
            INTEGERS.put(id, value);
        } else {
            INTEGERS.remove(id);
        }
    }

    private Method findFallbackGetter(String cacheKey, String anchor) {
        try {
            return DexSearchEngine.getInstance().findMethodWithCache(
                    context, classLoader, cacheKey, (bridge, loader) -> {
                        MethodData method = bridge.findMethod(FindMethod.create()
                                .matcher(MethodMatcher.create().addUsingString(
                                        anchor, StringMatchType.Contains))).firstOrNull();
                        return method != null && method.isMethod()
                                ? method.getMethodInstance(loader) : null;
                    });
        } catch (Throwable error) {
            XposedBridge.log(TAG + " Getter unavailable for " + anchor + ": "
                    + error.getClass().getSimpleName());
            return null;
        }
    }

    /**
     * Picks the method every property read funnels through. Older builds declare it as a static
     * helper receiving the props object; newer builds made it a private instance method taking a
     * boxed integer second. An ambiguous match selects nothing, leaving only the typed getters.
     */
    static Method selectResolver(Method[] declared, Class<?> propsClass) {
        List<Method> statics = new ArrayList<>();
        List<Method> instances = new ArrayList<>();
        for (Method candidate : declared) {
            if (candidate.getReturnType() != Object.class) continue;
            if (Modifier.isStatic(candidate.getModifiers())) {
                if (isStaticResolver(candidate.getParameterTypes(), propsClass)) statics.add(candidate);
            } else if (isInstanceResolver(candidate.getParameterTypes())) {
                instances.add(candidate);
            }
        }
        if (statics.size() > 1) {
            statics.removeIf(method -> method.getParameterTypes()[2] != Integer.class);
        }
        if (statics.size() == 1) return statics.get(0);
        return instances.size() == 1 ? instances.get(0) : null;
    }

    private static boolean isStaticResolver(Class<?>[] types, Class<?> propsClass) {
        int count = types.length;
        return count >= 4 && types[1] == propsClass
                && types[count - 2] == int.class && types[count - 1] == boolean.class;
    }

    private static boolean isInstanceResolver(Class<?>[] types) {
        int count = types.length;
        if (count < 5 || types[1] != Integer.class) return false;
        if (types[count - 1] == int.class) return true;
        return types[count - 1] == boolean.class && types[count - 2] == int.class;
    }

    private static boolean hookPropertyMethod(Method method) {
        if (method == null) return false;
        final int idIndex = lastPrimitiveIntParameter(method);
        if (idIndex < 0) return false;
        XposedBridge.hookMethod(method, new XC_MethodHook(XCallback.PRIORITY_HIGHEST) {
            @Override protected void afterHookedMethod(MethodHookParam param) {
                if (param.hasThrowable()) return;
                if (param.args == null || idIndex >= param.args.length
                        || !(param.args[idIndex] instanceof Integer)) return;
                Object override = resolveOverride((Integer) param.args[idIndex], param.getResult());
                if (override != null) param.setResult(override);
            }
        });
        return true;
    }

    private static int lastPrimitiveIntParameter(Method method) {
        Class<?>[] types = method.getParameterTypes();
        for (int index = types.length - 1; index >= 0; index--) {
            if (types[index] == int.class) return index;
        }
        return -1;
    }

    static Object resolveOverride(int id, Object original) {
        if (original instanceof Boolean) return BOOLEANS.get(id);
        if (original instanceof Integer) return INTEGERS.get(id);
        if (original instanceof Float) return FLOATS.get(id);
        if (original instanceof String) return STRINGS.get(id);
        if (original != null) return null;
        Object value = BOOLEANS.get(id);
        if (value == null) value = INTEGERS.get(id);
        if (value == null) value = FLOATS.get(id);
        if (value == null) value = STRINGS.get(id);
        return value;
    }
}
