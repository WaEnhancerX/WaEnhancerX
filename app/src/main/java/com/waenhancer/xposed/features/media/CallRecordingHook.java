package com.waenhancer.xposed.features.media;

import android.content.Context;
import android.content.SharedPreferences;
import android.media.MediaRecorder;
import android.os.Binder;
import android.os.Build;
import android.os.Bundle;
import android.os.IBinder;
import android.os.ParcelFileDescriptor;

import androidx.annotation.NonNull;

import com.waenhancer.xposed.bridge.client.HookProviderIpc;
import com.waenhancer.xposed.core.BaseFeature;
import com.waenhancer.xposed.core.devkit.DexSearchEngine;
import com.waenhancer.utils.ContactNameResolver;
import com.waenhancer.calls.RecordingOutputFiles;
import com.waenhancer.xposed.utils.HookErrors;

import org.luckypray.dexkit.query.FindClass;
import org.luckypray.dexkit.query.enums.StringMatchType;
import org.luckypray.dexkit.query.matchers.ClassMatcher;
import org.luckypray.dexkit.result.ClassData;

import java.io.FileDescriptor;
import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;

/** Tries the selected platform audio sources while an identified WhatsApp call is active. */
public final class CallRecordingHook extends BaseFeature {
    private static final String TAG = "[WAEX][CallRecording]";
    private static final String ENABLED = "call_recording_enabled";

    private final AtomicBoolean recording = new AtomicBoolean(false);
    private final ScheduledThreadPoolExecutor worker = createWorker();
    private final Object installationLock = new Object();
    private boolean installed;
    // Host callbacks never wait for MediaRecorder.prepare/start/stop or storage IPC.
    private final Object sessionLock = new Object();
    private Session session;
    private boolean stopQueued;
    private final SharedPreferences.OnSharedPreferenceChangeListener enabledListener = (preferences, key) -> {
        if (key != null && !ENABLED.equals(key)) return;
        synchronized (sessionLock) {
            if (!isEnabled(ENABLED, false) && session != null) finishSession();
        }
    };
    private volatile ScheduledFuture<?> pendingStart;
    private volatile MediaRecorder recorder;
    private volatile ParcelFileDescriptor destination;
    private volatile String outputPath;
    private volatile String outputName;
    private volatile String outputCallId;
    private volatile String outputRecordingId;
    // Writer tokens of rows not settled yet, by recording id; a restarted provider gets the same token.
    private final Map<String, Binder> unsettled = new ConcurrentHashMap<>();
    // The provider process that watches each writer; a writer is handed over only to a provider that lacks it.
    private final Map<String, IBinder> watchedBy = new ConcurrentHashMap<>();
    // Held strongly: Android drops a death link once the proxy object it belongs to is collected.
    private volatile IBinder provider;
    private volatile IBinder.DeathRecipient providerWatch;
    // Guards the fields below, provider and providerWatch: the provider last heard from, linked or not, and one pending hand-over.
    private final Object providerLock = new Object();
    private IBinder lastProvider;
    private ScheduledFuture<?> pendingHandOver;
    private int failedHandOvers;
    // Failed hand-overs and links are tried again after 1, 2, 4... seconds, at most this many times in a row.
    private static final int MAX_FAILED_HAND_OVERS = 8;
    private static final long MAX_RETRY_MS = 60_000L;
    // Writers per hand-over call, so one Binder transaction stays small however many rows wait.
    private static final int MAX_BATCH = 32;
    // A new recording asks the provider which rows still wait once this many writers are unsettled; doubles while they stay live.
    private static final int RECONCILE_AT = 16;
    private volatile int reconcileAt = RECONCILE_AT;

    public CallRecordingHook(@NonNull Context context, @NonNull ClassLoader classLoader,
                             @NonNull SharedPreferences prefs) {
        super(context, classLoader, prefs);
    }

    @NonNull
    @Override
    public String getName() {
        return "CallRecording";
    }

    @Override
    public void hook() {
        synchronized (installationLock) {
            if (installed) return;
            installHooks();
            installed = true;
            // This process may follow a crash; the provider finishes calls whose writer is gone.
            worker.execute(this::requestRecovery);
        }
    }

    private void requestRecovery() {
        try {
            Bundle response = HookProviderIpc.call(context, "recover_call_recordings", null, null);
            if (response == null || !response.getBoolean("success")) {
                XposedBridge.log(TAG + " recovery failed; errors="
                        + (response == null ? "no provider" : response.getInt("errors")));
            }
        } catch (Throwable failure) {
            XposedBridge.log(TAG + " recovery failed: " + failure.getClass().getSimpleName());
        }
    }

    /** Links once to a provider process while a recording is unsettled; its death hands every unsettled writer to the next one. False when the link failed. */
    private boolean linkProvider(IBinder next) {
        synchronized (providerLock) {
            if (next == null) return false;
            lastProvider = next;
            if (next == provider) return true;
            unwatchProvider();
            IBinder.DeathRecipient died = () -> {
                synchronized (providerLock) { if (provider == next) unwatchProvider(); }
                scheduleHandOver(0);
            };
            try {
                next.linkToDeath(died, 0);
            } catch (Throwable failure) {
                return false;
            }
            provider = next;
            providerWatch = died;
            return true;
        }
    }

    private void unwatchProvider() {
        synchronized (providerLock) {
            IBinder linked = provider;
            IBinder.DeathRecipient watch = providerWatch;
            provider = null;
            providerWatch = null;
            if (linked != null) try { linked.unlinkToDeath(watch, 0); } catch (Throwable ignored) { HookErrors.swallowed("CallRecordingHook", ignored); }
        }
    }

    /** At most one hand-over is pending; more requests join it. */
    private void scheduleHandOver(long delayMs) {
        synchronized (providerLock) {
            if (pendingHandOver != null) return;
            try { pendingHandOver = worker.schedule(this::handOver, delayMs, TimeUnit.MILLISECONDS); }
            catch (Throwable ignored) { HookErrors.swallowed("CallRecordingHook", ignored); }
        }
    }

    private void retryHandOver() {
        int failures;
        synchronized (providerLock) { failures = ++failedHandOvers; }
        if (failures > MAX_FAILED_HAND_OVERS) XposedBridge.log(TAG + " hand-over failed; the next recording tries again");
        else scheduleHandOver(Math.min(1000L << (failures - 1), MAX_RETRY_MS));
    }

    /**
     * Hands the unsettled writers the last provider lacks to it, at most {@link #MAX_BATCH} per call; drops writers whose rows
     * no longer wait or are not ours. Done only once the provider that answered watches every unsettled writer, sent or not.
     */
    private void handOver() {
        IBinder known;
        synchronized (providerLock) { pendingHandOver = null; known = lastProvider; }
        Bundle writers = new Bundle();
        int sent = 0;
        for (Map.Entry<String, Binder> writer : unsettled.entrySet()) {
            if (sent == MAX_BATCH) break;
            if (known != null && known.isBinderAlive() && watchedBy.get(writer.getKey()) == known) continue;
            writers.putBinder(writer.getKey(), writer.getValue());
            sent++;
        }
        IBinder next = known;
        boolean answered = true;
        if (sent > 0) {
            Bundle request = new Bundle();
            request.putBundle("writers", writers);
            Bundle response = null;
            // A failed call is tried again later (retryHandOver), which also covers a passing database error.
            try { response = HookProviderIpc.call(context, "watch_call_recordings", null, request); }
            catch (Throwable failure) { XposedBridge.log(TAG + " watch failed: " + failure.getClass().getSimpleName()); }
            next = response == null ? null : response.getBinder("provider");
            if (next == null) { retryHandOver(); return; }
            List<String> watched = response.getStringArrayList("watched"), settled = response.getStringArrayList("settled"),
                    refused = response.getStringArrayList("refused");
            if (watched != null) for (String id : watched) if (unsettled.containsKey(id)) watchedBy.put(id, next);
            // The provider no longer waits on settled rows, and refused rows are not ours: their tokens prove nothing any more.
            if (settled != null) for (String id : settled) { unsettled.remove(id); watchedBy.remove(id); }
            if (refused != null) for (String id : refused) { unsettled.remove(id); watchedBy.remove(id); }
            // Unlisted rows could not be judged yet (ERROR); they keep their tokens.
            answered = watched != null && settled != null && refused != null && watched.size() + settled.size() + refused.size() == sent;
            reconcileAt = Math.max(RECONCILE_AT, 2 * unsettled.size());
        }
        if (unsettled.isEmpty()) { unwatchProvider(); return; }
        if (!linkProvider(next)) { retryHandOver(); return; }
        boolean complete = true;
        for (String id : unsettled.keySet()) complete &= watchedBy.get(id) == next;
        if (complete) { synchronized (providerLock) { failedHandOvers = 0; } return; }
        // A full batch that was all answered goes on at once; anything else, such as a provider that changed meanwhile, backs off.
        if (answered && sent == MAX_BATCH) scheduleHandOver(0);
        else retryHandOver();
    }

    private void installHooks() {
        Class<?> callbackClass = resolveCallbackClass();
        if (callbackClass == null) {
            throw new IllegalStateException("VoiceServiceEventCallback not found");
        }
        final CallRecordingEventContract contract;
        try {
            contract = CallRecordingEventContract.resolve(callbackClass);
        } catch (ReflectiveOperationException | RuntimeException | LinkageError failure) {
            XposedBridge.log(TAG + " Unsupported call recording event contract: " + failure);
            throw new IllegalStateException("Unsupported call recording event contract", failure);
        }
        AtomicBoolean ready = new AtomicBoolean(false);
        List<XC_MethodHook.Unhook> registered = new ArrayList<>(3);
        try {
            registered.add(XposedBridge.hookMethod(contract.stateChanged, new XC_MethodHook() {
                @Override protected void afterHookedMethod(MethodHookParam param) {
                    if (!ready.get() || param.hasThrowable()) return;
                    try {
                        // The first argument is the OLD state; the new state belongs to CallInfo.
                        applySnapshot(param.thisObject, contract.read(param.args[1]));
                    } catch (ReflectiveOperationException | RuntimeException | LinkageError failure) {
                        XposedBridge.log(TAG + " state callback failed: " + failure.getClass().getSimpleName());
                    }
                }
            }));
            registered.add(XposedBridge.hookMethod(contract.soundPortCreated,
                    new XC_MethodHook() {
                        @Override protected void afterHookedMethod(MethodHookParam param) {
                            if (!ready.get() || param.hasThrowable()) return;
                            try {
                                applySnapshot(param.thisObject, contract.current(param.thisObject));
                            } catch (ReflectiveOperationException | RuntimeException | LinkageError failure) {
                                XposedBridge.log(TAG + " audio callback failed: " + failure.getClass().getSimpleName());
                            }
                        }
                    }));
            registered.add(XposedBridge.hookMethod(contract.callEnding, new XC_MethodHook() {
                private final String snapshotKey = "waex.recording.callEnding.snapshot";

                @Override protected void beforeHookedMethod(MethodHookParam param) {
                    if (!ready.get()) return;
                    try {
                        // The host still exposes the ending call here; it may be absent after return.
                        param.setObjectExtra(snapshotKey, contract.current(param.thisObject));
                    } catch (ReflectiveOperationException | RuntimeException | LinkageError failure) {
                        XposedBridge.log(TAG + " ending snapshot failed: " + failure.getClass().getSimpleName());
                    }
                }

                @Override protected void afterHookedMethod(MethodHookParam param) {
                    if (!ready.get() || param.hasThrowable()) return;
                    Object value = param.getObjectExtra(snapshotKey);
                    if (!(value instanceof CallRecordingEventContract.Snapshot)) return;
                    CallRecordingEventContract.Snapshot ended = (CallRecordingEventContract.Snapshot) value;
                    synchronized (sessionLock) {
                        if (session != null && session.matches(param.thisObject, ended.callId)) finishSession();
                    }
                }
            }));
            prefs.registerOnSharedPreferenceChangeListener(enabledListener);
            ready.set(true);
        } catch (RuntimeException | LinkageError failure) {
            // A failed attempt never becomes active, even if removing a callback fails.
            for (int index = registered.size() - 1; index >= 0; index--) {
                try {
                    registered.get(index).unhook();
                } catch (RuntimeException | LinkageError cleanupFailure) {
                    XposedBridge.log(TAG + " unhook failed: " + cleanupFailure.getClass().getSimpleName());
                }
            }
            try {
                prefs.unregisterOnSharedPreferenceChangeListener(enabledListener);
            } catch (RuntimeException | LinkageError cleanupFailure) {
                XposedBridge.log(TAG + " listener cleanup failed: " + cleanupFailure.getClass().getSimpleName());
            }
            throw new IllegalStateException("Call recording hook installation failed", failure);
        }
    }

    private static ScheduledThreadPoolExecutor createWorker() {
        ScheduledThreadPoolExecutor executor = new ScheduledThreadPoolExecutor(1, r -> {
            Thread thread = new Thread(r, "WAEX-CallRecorder");
            thread.setDaemon(true);
            return thread;
        });
        executor.setRemoveOnCancelPolicy(true);
        return executor;
    }

    private Class<?> resolveCallbackClass() {
        String[] knownNames = {
                "com.whatsapp.voipcalling.VoiceServiceEventCallback",
                "com.whatsapp.calling.service.VoiceServiceEventCallback"
        };
        for (String name : knownNames) {
            Class<?> found = XposedHelpers.findClassIfExists(name, classLoader);
            if (found != null) return found;
        }
        return DexSearchEngine.getInstance().findClassWithCache(context, classLoader,
                "call_recording_callback_class", (bridge, loader) -> {
                    ClassData data = bridge.findClass(FindClass.create().matcher(
                            ClassMatcher.create().className(
                                    "VoiceServiceEventCallback", StringMatchType.EndsWith)))
                            .firstOrNull();
                    return data == null ? null : data.getInstance(loader);
                });
    }

    private void applySnapshot(Object callback, CallRecordingEventContract.Snapshot snapshot) {
        if (snapshot == null) return;
        synchronized (sessionLock) {
            if (snapshot.ended) {
                if (session != null && session.matches(callback, snapshot.callId)) finishSession();
                return;
            }
            if (!snapshot.active) return;
            if (!isEnabled(ENABLED, false)) {
                if (session != null && session.matches(callback, snapshot.callId)) finishSession();
                return;
            }
            if (session != null && !session.matches(callback, snapshot.callId)) finishSession();
            boolean newSession = session == null;
            if (newSession) session = new Session(callback, snapshot.callId, snapshot.peerJid,
                    snapshot.direction, System.currentTimeMillis());
            if ((!newSession && recording.get()) || pendingStart != null) return;
            Session expected = session;
            pendingStart = worker.schedule(() -> {
                synchronized (sessionLock) {
                    if (session != expected) return;
                    pendingStart = null;
                }
                if (!canRecord(expected)) return;
                startRecorder(expected);
                if (!canRecord(expected)) stopRecorder("call no longer active");
            }, 2, TimeUnit.SECONDS);
        }
    }

    /** Caller holds sessionLock; stopping the recorder happens only on the worker. */
    private void finishSession() {
        session = null;
        if (pendingStart != null) pendingStart.cancel(false);
        pendingStart = null;
        if (recording.get() && !stopQueued) {
            stopQueued = true;
            worker.execute(() -> {
                try {
                    stopRecorder("call ended");
                } finally {
                    synchronized (sessionLock) { stopQueued = false; }
                }
            });
        }
    }

    private boolean canRecord(Session expected) {
        synchronized (sessionLock) {
            return session == expected && expected.owner.get() != null && isEnabled(ENABLED, false);
        }
    }

    private synchronized void startRecorder(Session expected) {
        if (!canRecord(expected)) return;
        if (!recording.compareAndSet(false, true)) return;
        try {
            RecordingFormat format = RecordingFormat.from(prefs.getString("call_recording_format", "m4a"));
            Bundle request = new Bundle();
            outputName = RecordingOutputFiles.newName(format.extension);
            request.putString("name", outputName);
            outputCallId = expected.callId;
            request.putString("call_id", expected.callId);
            request.putString("contact_jid", expected.peerJid);
            request.putString("contact_name", expected.peerJid == null ? "Unknown contact"
                    : ContactNameResolver.INSTANCE.resolveName(context, expected.peerJid, null, null));
            request.putString("direction", expected.direction);
            request.putString("target_package", context.getPackageName());
            request.putLong("started_at", expected.startedAt);
            Binder writer = new Binder();
            request.putBinder("writer", writer);
            Bundle response = HookProviderIpc.call(context,
                    "create_call_recording", null, request);
            if (response == null) throw new IllegalStateException("WAEX storage bridge unavailable");
            destination = Build.VERSION.SDK_INT >= 33
                    ? response.getParcelable("descriptor", ParcelFileDescriptor.class)
                    : response.getParcelable("descriptor");
            outputPath = response.getString("path");
            outputRecordingId = response.getString("recording_id");
            if (outputRecordingId != null) {
                IBinder created = response.getBinder("provider");
                // Too many unsettled writers: ask the provider again about all of them, so tokens of settled rows go.
                if (unsettled.size() >= reconcileAt) watchedBy.clear();
                unsettled.put(outputRecordingId, writer);
                if (created != null) watchedBy.put(outputRecordingId, created);
                synchronized (providerLock) { failedHandOvers = 0; }
                // A working provider is a chance to hand over the writers an earlier hand-over missed.
                boolean missing = false;
                for (String id : unsettled.keySet()) missing |= watchedBy.get(id) != created;
                if (!linkProvider(created) || missing) scheduleHandOver(0);
            }
            if (destination == null) throw new IllegalStateException("Could not open output file");

            boolean preferCallAudio = prefs.getBoolean("call_recording_use_root", false);
            int[] sources = preferCallAudio
                    ? new int[]{MediaRecorder.AudioSource.VOICE_CALL,
                    MediaRecorder.AudioSource.VOICE_COMMUNICATION, MediaRecorder.AudioSource.MIC}
                    : new int[]{MediaRecorder.AudioSource.VOICE_COMMUNICATION,
                    MediaRecorder.AudioSource.MIC, MediaRecorder.AudioSource.VOICE_CALL};
            Throwable lastError = null;
            for (int source : sources) {
                if (!canRecord(expected)) throw new RecordingCancelledException();
                try {
                    recorder = createRecorder(source, destination.getFileDescriptor(), format, expected);
                    return;
                } catch (RecordingCancelledException cancelled) {
                    throw cancelled;
                } catch (Throwable failure) {
                    lastError = failure;
                    releaseRecorder(false);
                }
            }
            throw new IllegalStateException("No supported audio source", lastError);
        } catch (Throwable failure) {
            if (!(failure instanceof RecordingCancelledException)) {
                XposedBridge.log(TAG + " start failed: " + failure.getClass().getSimpleName());
            }
            recording.set(false);
            closeDestination(true, false, false);
        }
    }

    private MediaRecorder createRecorder(int source, FileDescriptor output,
                                         RecordingFormat format, Session expected) throws Exception {
        MediaRecorder candidate = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S
                ? new MediaRecorder(context) : new MediaRecorder();
        try {
            candidate.setAudioSource(source);
            candidate.setOutputFormat(format.outputFormat);
            candidate.setAudioEncoder(format.encoder);
            candidate.setAudioSamplingRate(format.sampleRate);
            candidate.setAudioEncodingBitRate(format.bitRate);
            candidate.setOutputFile(output);
            candidate.prepare();
            if (!canRecord(expected)) throw new RecordingCancelledException();
            candidate.start();
            return candidate;
        } catch (Throwable error) {
            try { candidate.release(); } catch (Throwable ignored) { HookErrors.swallowed("CallRecordingHook", ignored); }
            throw error;
        }
    }

    private synchronized void stopRecorder(String reason) {
        if (!recording.getAndSet(false)) return;
        MediaRecorder active = recorder;
        recorder = null;
        boolean stopped = false, released = false;
        try {
            if (active != null) {
                active.stop();
                stopped = true;
            }
        } catch (Throwable failure) {
            XposedBridge.log(TAG + " stop failed: " + failure.getClass().getSimpleName());
        } finally {
            try {
                if (active != null) active.release();
                released = true;
            } catch (Throwable failure) {
                XposedBridge.log(TAG + " release failed: " + failure.getClass().getSimpleName());
            } finally {
                // A failed stop() keeps the file; the provider decides from its content.
                closeDestination(false, stopped, released);
            }
        }
    }

    private void releaseRecorder(boolean stopFirst) {
        MediaRecorder active = recorder;
        recorder = null;
        if (active == null) return;
        if (stopFirst) try { active.stop(); } catch (Throwable ignored) { HookErrors.swallowed("CallRecordingHook", ignored); }
        try { active.reset(); } catch (Throwable ignored) { HookErrors.swallowed("CallRecordingHook", ignored); }
        try { active.release(); } catch (Throwable ignored) { HookErrors.swallowed("CallRecordingHook", ignored); }
    }

    private void closeDestination(boolean deleteUnstarted, boolean stopped, boolean released) {
        ParcelFileDescriptor active = destination;
        destination = null;
        boolean closed = false;
        try {
            if (active != null) active.close();
            closed = true;
        } catch (Throwable ignored) { HookErrors.swallowed("CallRecordingHook", ignored); }
        if (deleteUnstarted && outputPath != null) {
            try {
                Bundle request = new Bundle();
                request.putString("name", outputName);
                request.putString("recording_id", outputRecordingId);
                request.putString("call_id", outputCallId);
                HookProviderIpc.call(context,
                        "delete_call_recording", null, request);
            } catch (Throwable ignored) { HookErrors.swallowed("CallRecordingHook", ignored); }
        }
        // An older provider returns no recording id; it finishes by call id.
        if (outputCallId != null) {
            try {
                Bundle request = new Bundle();
                request.putString("call_id", outputCallId);
                request.putString("recording_id", outputRecordingId);
                request.putLong("ended_at", System.currentTimeMillis());
                request.putBoolean("successful", stopped);
                // Only all three succeeding proves the recorder no longer writes the file.
                request.putBoolean("stopped", stopped);
                request.putBoolean("released", released);
                request.putBoolean("closed", closed);
                Bundle response = HookProviderIpc.call(context, "finish_call_recording", null, request);
                // A finish by recording id never changes a row twice, so a provider that died meanwhile hears it again.
                if (response == null && outputRecordingId != null) response = HookProviderIpc.call(context, "finish_call_recording", null, request);
                String outcome = response == null ? "no provider" : response.getString("outcome");
                // Settled: the row changed, no longer records, or is not ours (final). ERROR keeps the token. An older provider only reports success.
                boolean settled = response != null && (outcome == null ? response.getBoolean("success")
                        : response.getBoolean("row_changed") || "NOT_RECORDING".equals(outcome) || "NOT_OWNED".equals(outcome));
                if (settled && outputRecordingId != null) {
                    watchedBy.remove(outputRecordingId);
                    if (unsettled.remove(outputRecordingId) != null && unsettled.isEmpty()) unwatchProvider();
                }
                if (!settled && !deleteUnstarted) XposedBridge.log(TAG + " finish not settled: " + outcome);
            } catch (Throwable ignored) { HookErrors.swallowed("CallRecordingHook", ignored); }
        }
        outputPath = null;
        outputName = null;
        outputCallId = null;
        outputRecordingId = null;
    }

    private static final class RecordingFormat {
        final String extension;
        final int outputFormat;
        final int encoder;
        final int sampleRate;
        final int bitRate;

        private RecordingFormat(String extension, int outputFormat, int encoder,
                                int sampleRate, int bitRate) {
            this.extension = extension;
            this.outputFormat = outputFormat;
            this.encoder = encoder;
            this.sampleRate = sampleRate;
            this.bitRate = bitRate;
        }

        static RecordingFormat from(String requested) {
            if ("opus".equals(requested) && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                return new RecordingFormat(".opus", MediaRecorder.OutputFormat.OGG,
                        MediaRecorder.AudioEncoder.OPUS, 48000, 64000);
            }
            return new RecordingFormat(".m4a", MediaRecorder.OutputFormat.MPEG_4,
                    MediaRecorder.AudioEncoder.AAC, 44100, 96000);
        }
    }

    private static final class Session {
        final WeakReference<Object> owner;
        final String callId;
        final String peerJid;
        final String direction;
        final long startedAt;

        Session(Object owner, String callId, String peerJid, String direction, long startedAt) {
            this.owner = new WeakReference<>(owner);
            this.callId = callId;
            this.peerJid = peerJid;
            this.direction = direction;
            this.startedAt = startedAt;
        }

        boolean matches(Object callback, String id) {
            return owner.get() == callback && callId.equals(id);
        }
    }

    private static final class RecordingCancelledException extends Exception {}
}
