/*
 * Copyright (C) 2018 Genymobile
 * Copyright (C) 2018-2025 Romain Vimont
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 *
 * Trimmed from scrcpy (https://github.com/Genymobile/scrcpy), server/.../Workarounds.java:
 * only the parts audio capture needs from a process started with app_process.
 */
package com.waenhancer.calls.bothsides;

import android.annotation.SuppressLint;
import android.app.Application;
import android.app.Instrumentation;
import android.content.Context;
import android.content.pm.ApplicationInfo;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;

/**
 * Gives a process started with app_process enough of an app environment (an ActivityThread, a
 * bound application and a system context) for AudioRecord, AudioPolicy and MediaCodec to work.
 */
@SuppressLint({"PrivateApi", "DiscouragedPrivateApi", "SoonBlockedPrivateApi"})
final class Workarounds {
    private static Class<?> activityThreadClass;
    private static Object activityThread;
    private static boolean applied;

    private Workarounds() {}

    static synchronized void apply() {
        if (applied) return;
        applied = true;
        try {
            activityThreadClass = Class.forName("android.app.ActivityThread");
            Constructor<?> constructor = activityThreadClass.getDeclaredConstructor();
            constructor.setAccessible(true);
            activityThread = constructor.newInstance();
            Field current = activityThreadClass.getDeclaredField("sCurrentActivityThread");
            current.setAccessible(true);
            current.set(null, activityThread);
            Field system = activityThreadClass.getDeclaredField("mSystemThread");
            system.setAccessible(true);
            system.setBoolean(activityThread, true);
        } catch (ReflectiveOperationException failure) {
            throw new IllegalStateException("Could not create an ActivityThread", failure);
        }
        try {
            Class<?> controllerClass = Class.forName("android.app.ConfigurationController");
            Class<?> internalClass = Class.forName("android.app.ActivityThreadInternal");
            Constructor<?> constructor = controllerClass.getDeclaredConstructor(internalClass);
            constructor.setAccessible(true);
            Field field = activityThreadClass.getDeclaredField("mConfigurationController");
            field.setAccessible(true);
            field.set(activityThread, constructor.newInstance(activityThread));
        } catch (Throwable ignored) {
            // Only some Android versions need a configuration controller.
        }
        try {
            Class<?> bindDataClass = Class.forName("android.app.ActivityThread$AppBindData");
            Constructor<?> constructor = bindDataClass.getDeclaredConstructor();
            constructor.setAccessible(true);
            Object bindData = constructor.newInstance();
            ApplicationInfo info = new ApplicationInfo();
            info.packageName = FakeContext.PACKAGE_NAME;
            Field appInfo = bindDataClass.getDeclaredField("appInfo");
            appInfo.setAccessible(true);
            appInfo.set(bindData, info);
            Field bound = activityThreadClass.getDeclaredField("mBoundApplication");
            bound.setAccessible(true);
            bound.set(activityThread, bindData);
        } catch (Throwable ignored) {
            // AudioRecord reads the package name from here on some versions.
        }
        try {
            Application application = Instrumentation.newApplication(Application.class, FakeContext.get());
            Field initial = activityThreadClass.getDeclaredField("mInitialApplication");
            initial.setAccessible(true);
            initial.set(activityThread, application);
        } catch (Throwable ignored) {
            // AudioRecord needs an initial application on some versions.
        }
    }

    static Context systemContext() {
        try {
            Method method = activityThreadClass.getDeclaredMethod("getSystemContext");
            return (Context) method.invoke(activityThread);
        } catch (Throwable failure) {
            return null;
        }
    }
}
