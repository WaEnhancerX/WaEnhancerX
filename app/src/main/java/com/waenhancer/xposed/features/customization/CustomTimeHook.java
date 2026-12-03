package com.waenhancer.xposed.features.customization;

import android.content.Context;
import android.content.SharedPreferences;
import androidx.annotation.NonNull;
import com.waenhancer.xposed.core.BaseFeature;
import com.waenhancer.xposed.core.devkit.DexSearchEngine;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import org.luckypray.dexkit.DexKitBridge;
import org.luckypray.dexkit.query.FindMethod;
import org.luckypray.dexkit.query.matchers.MethodMatcher;
import org.luckypray.dexkit.result.MethodData;
import org.luckypray.dexkit.result.MethodDataList;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.List;
import java.util.Locale;

public class CustomTimeHook extends BaseFeature {

    private static final String TAG = "[WAEX][CustomTime]";
    private static final String CALENDAR_TYPE = "java.util.Calendar";

    public CustomTimeHook(@NonNull Context context,
                          @NonNull ClassLoader classLoader,
                          @NonNull SharedPreferences prefs) {
        super(context, classLoader, prefs);
    }

    @NonNull
    @Override
    public String getName() {
        return "Custom Timestamp";
    }

    @NonNull
    @Override
    public String getCategory() {
        return "Customization";
    }

    /**
     * Finds the static (context, Calendar) formatter behind message timestamps. Older builds pick
     * the time pattern inside it; newer ones moved that into a (Locale, boolean) helper, so the
     * formatter is then found as the helper's only matching caller.
     */
    private static Method findTimeFormatter(DexKitBridge bridge, ClassLoader loader)
            throws NoSuchMethodException {
        MethodData direct = bridge.findMethod(FindMethod.create()
                .matcher(MethodMatcher.create()
                        .usingNumbers(223, 224)
                        .modifiers(Modifier.STATIC)
                        .returnType("java.lang.String")
                        .paramCount(2)
                        .paramTypes(null, CALENDAR_TYPE))
        ).firstOrNull();
        if (direct != null && direct.isMethod()) return direct.getMethodInstance(loader);

        MethodDataList helpers = bridge.findMethod(FindMethod.create()
                .matcher(MethodMatcher.create()
                        .usingNumbers(223, 224)
                        .modifiers(Modifier.STATIC)
                        .returnType("int")
                        .paramTypes("java.util.Locale", "boolean")));
        if (helpers.size() != 1) return null;
        List<MethodData> formatters = new ArrayList<>();
        for (MethodData caller : helpers.get(0).getCallers()) {
            List<String> types = caller.getParamTypeNames();
            if (caller.isMethod() && Modifier.isStatic(caller.getModifiers())
                    && "java.lang.String".equals(caller.getReturnTypeName())
                    && types.size() == 2 && CALENDAR_TYPE.equals(types.get(1))) {
                formatters.add(caller);
            }
        }
        return formatters.size() == 1 ? formatters.get(0).getMethodInstance(loader) : null;
    }

    static String formatRelative(long millis) {
        long now = System.currentTimeMillis();
        long diff = now - millis;
        Locale loc = Locale.getDefault();
        if (diff < 0) diff = 0;
        long minutes = diff / 60_000L;
        long hours = diff / 3_600_000L;
        if (diff < 60_000L) return "Just now";
        if (minutes < 60) return minutes == 1 ? "1 minute ago" : minutes + " minutes ago";
        if (hours < 24) return hours == 1 ? "1 hour ago" : hours + " hours ago";

        ZoneId zone = ZoneId.systemDefault();
        java.time.LocalDate today = java.time.LocalDate.now(zone);
        java.time.ZonedDateTime then = Instant.ofEpochMilli(millis).atZone(zone);
        long days = java.time.temporal.ChronoUnit.DAYS.between(then.toLocalDate(), today);
        if (days <= 1) {
            return "Yesterday at " + DateTimeFormatter.ofPattern("h:mm a", loc).format(then);
        }
        if (days < 7) return days + " days ago";
        if (days < 35) {
            long weeks = days / 7;
            return weeks == 1 ? "Last week" : weeks + " weeks ago";
        }
        if (then.getYear() == today.getYear()) {
            return DateTimeFormatter.ofPattern("MMM d", loc).format(then);
        }
        return DateTimeFormatter.ofPattern("MMM d, yyyy", loc).format(then);
    }

    @Override
    public void hook() throws Throwable {
        boolean secondsToTime = prefs.getBoolean("segundos", false);
        if (!secondsToTime) {
            return;
        }

        DexSearchEngine engine = DexSearchEngine.getInstance();
        engine.initialize(context);

        try {
            Method timeMethod = engine.findMethodWithCache(
                    context, classLoader, "waex_time_to_seconds_method",
                    CustomTimeHook::findTimeFormatter);

            if (timeMethod != null) {
                XposedBridge.hookMethod(timeMethod, new XC_MethodHook() {
                    private String cachedPattern = null;
                    private DateTimeFormatter cachedFormatter = null;

                    @Override
                    protected void afterHookedMethod(MethodHookParam param) {
                        if (param.args != null && param.args.length > 1 && param.args[1] instanceof Calendar) {
                            Calendar calendar = (Calendar) param.args[1];
                            if (prefs.getBoolean("timestamp_relative", false)) {
                                param.setResult(formatRelative(calendar.getTimeInMillis()));
                                return;
                            }
                            String formatChoice = prefs.getString("timestamp_format", "HH:mm a");
                            String pattern;
                            if ("Custom Pattern".equals(formatChoice)) {
                                pattern = prefs.getString("timestamp_custom_pattern", "HH:mm a");
                                if (pattern == null || pattern.trim().isEmpty()) {
                                    pattern = "HH:mm a";
                                }
                            } else {
                                pattern = formatChoice != null && !formatChoice.trim().isEmpty() ? formatChoice : "HH:mm a";
                            }

                            DateTimeFormatter formatter = cachedFormatter;
                            if (formatter == null || !pattern.equals(cachedPattern)) {
                                try {
                                    formatter = DateTimeFormatter.ofPattern(pattern, Locale.getDefault())
                                            .withZone(ZoneId.systemDefault());
                                } catch (Throwable t) {
                                    formatter = DateTimeFormatter.ofPattern("HH:mm a", Locale.getDefault())
                                            .withZone(ZoneId.systemDefault());
                                }
                                cachedPattern = pattern;
                                cachedFormatter = formatter;
                            }

                            String timeStr = formatter.format(Instant.ofEpochMilli(calendar.getTimeInMillis()));
                            String template = prefs.getString("timestamp_custom_text", "${t}");
                            if (template == null || template.isEmpty()) {
                                template = "${t}";
                            }
                            String result;
                            if (template.contains("${t}")) {
                                result = template.replace("${t}", timeStr);
                            } else {
                                result = template;
                            }
                            param.setResult(result);
                        }
                    }
                });
            } else {
                XposedBridge.log(TAG + " Could not find timeToSeconds method via DexKit");
            }
        } catch (Throwable t) {
            XposedBridge.log(TAG + " Failed to hook timestamp formatting: " + t.getMessage());
        }
    }
}
