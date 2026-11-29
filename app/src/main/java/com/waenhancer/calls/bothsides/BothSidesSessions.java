package com.waenhancer.calls.bothsides;

import java.io.BufferedReader;
import java.io.File;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * Starts and stops the root both-sides recorder ({@link BothSidesRecorder}) for each call. Runs in
 * the WaEnhancerX app process, behind the hook provider.
 *
 * <p>The recorder's standard output is the call's {@code .part} file, opened here in append mode.
 * So the root process writes into a file WaEnhancerX created and owns; nothing has to fix owners
 * or SELinux labels afterwards, and the crash-safe finish and recovery of the {@code .part} file
 * work unchanged. A start counts only once the recorder reports {@code READY}; otherwise the
 * caller records the microphone as before.
 *
 * <p>If the recorder ends on its own (the call ended while WhatsApp or the hook was gone), the
 * {@link Finisher} finalizes the recording right away.
 */
public final class BothSidesSessions {
    public static final String RECORDER_CLASS = "com.waenhancer.calls.bothsides.BothSidesRecorder";
    public static final String PROCESS_NAME = "waex-call-recorder";
    /** Status line the recorder prints once both captures run. */
    static final String READY = "READY";
    /** Control line that makes the recorder finish the file and exit. */
    static final String STOP_COMMAND = "stop";
    /** Safety limit passed to the recorder; it stops by itself after this long. */
    public static final long MAX_CALL_SECONDS = 4 * 3600;

    /** Starts {@code sh -c command} as root with standard output appended to {@code output}. */
    public interface Starter {
        Process start(String command, File output) throws IOException;
    }

    /** Finalizes a call whose recorder ended by itself. */
    public interface Finisher {
        void finish(String callId, long endedAt);
    }

    private final Starter starter;
    private final Finisher finisher;
    private final long readyTimeoutMs;
    private final long stopTimeoutMs;
    private final long quietMs;
    private final long quietLimitMs;
    private final Map<String, Session> sessions = new HashMap<>();

    public BothSidesSessions(Starter starter, Finisher finisher, long readyTimeoutMs, long stopTimeoutMs,
                             long quietMs, long quietLimitMs) {
        this.starter = starter;
        this.finisher = finisher;
        this.readyTimeoutMs = readyTimeoutMs;
        this.stopTimeoutMs = stopTimeoutMs;
        this.quietMs = quietMs;
        this.quietLimitMs = quietLimitMs;
    }

    /**
     * The first root prompt can take a few seconds to answer; after {@code 10 s} the call is
     * recorded from the microphone instead. Stopping flushes in well under a second.
     */
    public static BothSidesSessions standard(Starter starter, Finisher finisher) {
        return new BothSidesSessions(starter, finisher, 10_000, 10_000, 2_000, 20_000);
    }

    /**
     * The root shell command. It first moves itself out of the WaEnhancerX process group, so the
     * system neither freezes nor kills the recorder together with a cached WaEnhancerX process,
     * then becomes the recorder through {@code app_process} with the WaEnhancerX APK as class path.
     */
    public static String command(String apkPath, int uid, long maxSeconds) {
        if (apkPath == null || apkPath.isEmpty() || apkPath.indexOf('\'') >= 0 || uid < 0 || maxSeconds <= 0) {
            throw new IllegalArgumentException("Invalid recorder launch");
        }
        return "for f in /sys/fs/cgroup/cgroup.procs /acct/cgroup.procs; do echo $$ > $f; done 2>/dev/null; "
                + "CLASSPATH='" + apkPath + "' exec /system/bin/app_process /system/bin --nice-name=" + PROCESS_NAME
                + " " + RECORDER_CLASS + " --uid " + uid + " --max-seconds " + maxSeconds;
    }

    /**
     * Starts recording call {@code callId} of the app with {@code uid} into {@code partial}.
     * Returns true once the recorder reported it captures both sides. On false nothing is left
     * running, and the caller should record the microphone instead.
     */
    public boolean start(String callId, File partial, String apkPath, int uid) {
        synchronized (sessions) {
            if (sessions.containsKey(callId)) return false;
        }
        final String command;
        final Process process;
        try {
            command = command(apkPath, uid, MAX_CALL_SECONDS);
            process = starter.start(command, partial);
        } catch (IOException | RuntimeException failure) {
            return false;
        }
        Session session = new Session(callId, partial, process);
        session.readStatus();
        if (!session.awaitReady(readyTimeoutMs)) {
            session.end(0);
            return false;
        }
        synchronized (sessions) {
            if (sessions.containsKey(callId)) {
                session.end(stopTimeoutMs);
                return false;
            }
            sessions.put(callId, session);
        }
        session.watchExit();
        return true;
    }

    /**
     * Stops the recorder of {@code callId} and waits until the file is complete. If this process
     * lost the recorder (WaEnhancerX restarted mid-call), waits until {@code partial} stops growing,
     * which happens a few seconds after the call ends. Returns true if a running recorder was stopped.
     */
    public boolean stop(String callId, File partial) {
        Session session;
        synchronized (sessions) {
            session = sessions.remove(callId);
        }
        if (session != null) {
            session.end(stopTimeoutMs);
            return true;
        }
        awaitQuiet(partial);
        return false;
    }

    /** True while a recorder started here is running for {@code callId}. */
    public boolean isRecording(String callId) {
        synchronized (sessions) {
            return sessions.containsKey(callId);
        }
    }

    private void awaitQuiet(File partial) {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(quietLimitMs);
        long length = -1;
        long quietSince = System.nanoTime();
        while (partial != null && partial.isFile() && System.nanoTime() < deadline) {
            long current = partial.length();
            long now = System.nanoTime();
            if (current != length) {
                length = current;
                quietSince = now;
            } else if (now - quietSince >= TimeUnit.MILLISECONDS.toNanos(quietMs)) {
                return;
            }
            sleep(Math.min(250, quietMs));
        }
    }

    private static boolean exited(Process process) {
        try {
            process.exitValue();
            return true;
        } catch (IllegalThreadStateException running) {
            return false;
        }
    }

    private static void sleep(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
    }

    private final class Session {
        final String callId;
        final File partial;
        final Process process;
        final CountDownLatch ready = new CountDownLatch(1);
        volatile boolean stopRequested;

        Session(String callId, File partial, Process process) {
            this.callId = callId;
            this.partial = partial;
            this.process = process;
        }

        /** Reads status lines for the whole life of the recorder, so its pipe never fills. */
        void readStatus() {
            Thread reader = new Thread(() -> {
                try (BufferedReader status = new BufferedReader(
                        new InputStreamReader(process.getErrorStream(), StandardCharsets.UTF_8))) {
                    String line;
                    while ((line = status.readLine()) != null) {
                        if (READY.equals(line.trim())) ready.countDown();
                    }
                } catch (IOException ignored) {
                    // The recorder exited.
                }
            }, "WAEX-both-sides-status");
            reader.setDaemon(true);
            reader.start();
        }

        boolean awaitReady(long timeoutMs) {
            long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs);
            while (System.nanoTime() < deadline) {
                try {
                    if (ready.await(25, TimeUnit.MILLISECONDS)) return !exited(process);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    return false;
                }
                if (exited(process)) return false;
            }
            return false;
        }

        /** Finalizes the call if the recorder ends without being asked to. */
        void watchExit() {
            Thread watcher = new Thread(() -> {
                try {
                    process.waitFor();
                } catch (InterruptedException interrupted) {
                    return;
                }
                if (stopRequested) return;
                boolean ours;
                synchronized (sessions) {
                    ours = sessions.remove(callId, this);
                }
                if (ours) finisher.finish(callId, System.currentTimeMillis());
            }, "WAEX-both-sides-exit");
            watcher.setDaemon(true);
            watcher.start();
        }

        /** Asks the recorder to finish and waits up to {@code timeoutMs}; then terminates it. */
        void end(long timeoutMs) {
            stopRequested = true;
            try (OutputStream control = process.getOutputStream()) {
                control.write((STOP_COMMAND + "\n").getBytes(StandardCharsets.UTF_8));
                control.flush();
            } catch (IOException alreadyGone) {
                // The recorder exited already.
            }
            long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs);
            while (!exited(process) && System.nanoTime() < deadline) sleep(25);
            if (!exited(process)) process.destroy();
        }
    }
}
