package com.waenhancer.calls.bothsides;

import com.waenhancer.calls.RecordingAudio;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Runs the production both-voices recorder core and its launcher with fake audio, a fake AAC
 * encoder and fake root processes. Covers the mix timeline, the ADTS output PR1 finalizes, the
 * self-stop safety net, start with fallback when root fails, and stop.
 */
public final class CallRecordingBothSidesChecks {
    private static int checks;
    private static File scratch;

    private static void check(boolean value, String message) {
        checks++;
        if (!value) throw new AssertionError(message);
    }

    public static void main(String[] args) throws Exception {
        scratch = Files.createTempDirectory("waex-both-sides").toFile();
        try {
            mixer();
            adts();
            callEndWatch();
            engine();
            launcher();
        } finally {
            deleteTree(scratch);
        }
        System.out.println("PASS: " + checks + " both-voices recorder checks");
        System.out.println("Fake audio, fake AAC encoder and fake root processes; no AudioRecord, MediaCodec, su or device.");
    }

    // ------------------------------------------------------------------ mix timeline

    private static void mixer() {
        TimelineMixer mixer = new TimelineMixer(2, 100, 2);
        mixer.write(0, 0, fill(10, (short) 100), 10);
        mixer.write(1, 5, fill(10, (short) 7), 10);
        short[] out = new short[20];
        check(mixer.read(out, mixer.end()) == 15, "The mix must end at the last frame any source wrote");
        check(out[0] == 100 && out[4] == 100 && out[5] == 107 && out[9] == 107 && out[10] == 7 && out[14] == 7,
                "Two sources must add up on their own capture frames");

        mixer = new TimelineMixer(2, 100, 2);
        mixer.write(0, 0, fill(4, (short) 1), 4);
        mixer.write(0, 5, fill(4, (short) 2), 4);
        check(mixer.end() == 8, "A gap within the clock jitter must be written back to back");
        mixer.write(0, 30, fill(4, (short) 3), 4);
        short[] all = new short[40];
        check(mixer.read(all, mixer.end()) == 34 && all[8] == 0 && all[29] == 0 && all[30] == 3,
                "A real gap in one source must stay silent, not shift its later audio");

        mixer = new TimelineMixer(2, 100, 2);
        mixer.write(0, 0, fill(10, Short.MAX_VALUE), 10);
        mixer.write(1, 0, fill(10, Short.MAX_VALUE), 10);
        mixer.write(0, 10, fill(10, Short.MIN_VALUE), 10);
        mixer.write(1, 10, fill(10, Short.MIN_VALUE), 10);
        short[] clipped = new short[20];
        mixer.read(clipped, 20);
        check(clipped[0] == Short.MAX_VALUE && clipped[19] == Short.MIN_VALUE, "Loud speech must clip, never wrap around");

        mixer = new TimelineMixer(2, 50, 2);
        mixer.read(new short[10], 10);
        mixer.write(0, 0, fill(20, (short) 9), 20);
        check(mixer.dropped() == 10, "Audio that arrives after its frame was encoded must be dropped");
        mixer.write(1, 10, fill(100, (short) 1), 100);
        check(mixer.dropped() == 10 + 50, "Audio beyond the ring must be dropped, not overwrite unread audio");
        short[] rest = new short[50];
        check(mixer.read(rest, 100) == 50 && rest[0] == 10, "The ring kept the right audio after an overflow");
    }

    // ------------------------------------------------------------------ ADTS output

    private static void adts() throws IOException {
        File file = new File(scratch, "frames.m4a.part");
        int frames = AdtsFrameWriter.SYNC_EVERY_FRAMES + 30;
        try (FileOutputStream out = new FileOutputStream(file)) {
            AdtsFrameWriter writer = new AdtsFrameWriter(out, 48000, 1);
            for (int index = 0; index < frames; index++) writer.write(ByteBuffer.wrap(payload(index, 100 + index % 300)));
            check(writer.frames() == frames, "Every frame must be counted");
        }
        byte[] bytes = Files.readAllBytes(file.toPath());
        check((bytes[0] & 0xFF) == 0xFF && (bytes[1] & 0xFF) == 0xF1, "Frames must start with an MPEG-4 ADTS sync word");
        check(((bytes[2] >> 6) & 3) == 1 && ((bytes[2] >> 2) & 0xF) == 3, "Header must say AAC-LC at 48 kHz");
        check((((bytes[2] & 1) << 2) | ((bytes[3] >> 6) & 3)) == 1, "Header must say mono");
        RecordingAudio.Scan scan = RecordingAudio.scanAdts(file);
        check(scan.validBytes == file.length(), "PR1's scanner must accept every frame the recorder wrote");
        check(scan.durationMs == frames * 1024L * 1000 / 48000, "PR1's scanner must read the right duration");

        long cut = file.length() - 37;
        try (RandomAccessFile handle = new RandomAccessFile(file, "rw")) {
            handle.setLength(cut);
        }
        RecordingAudio.Scan crashed = RecordingAudio.scanAdts(file);
        check(crashed.validBytes < cut && crashed.durationMs == (frames - 1) * 1024L * 1000 / 48000,
                "A recorder killed mid-frame must leave every earlier frame readable");

        try (FileOutputStream out = new FileOutputStream(new File(scratch, "big.part"))) {
            AdtsFrameWriter writer = new AdtsFrameWriter(out, 48000, 1);
            boolean refused = false;
            try {
                writer.write(ByteBuffer.wrap(new byte[9000]));
            } catch (IOException expected) {
                refused = true;
            }
            check(refused, "A frame too large for an ADTS header must be refused, not written corrupt");
        }
        boolean badRate = false;
        try {
            new AdtsFrameWriter(new FileOutputStream(new File(scratch, "rate.part")), 47000, 1);
        } catch (IllegalArgumentException expected) {
            badRate = true;
        }
        check(badRate, "An unsupported sample rate must be refused");
    }

    // ------------------------------------------------------------------ self-stop safety net

    private static void callEndWatch() {
        CallEndWatch watch = new CallEndWatch(0, 5_000, 15_000, 3_600_000);
        check(watch.check(1_000, false) == null, "The call may not show yet right after the start");
        check(watch.check(2_000, true) == null, "An active call keeps recording");
        check(watch.check(6_000, false) == null, "A short dip (call audio rerouting) must not stop the recording");
        check(watch.check(6_500, true) == null, "The call came back");
        check(watch.check(11_400, false) == null, "Stopped before the quiet time passed");
        check(CallEndWatch.CALL_ENDED.equals(watch.check(11_500, false)), "The recorder must stop once the call has been over for the quiet time");

        CallEndWatch never = new CallEndWatch(1_000, 5_000, 15_000, 3_600_000);
        check(never.check(15_999, false) == null, "No call yet, still within the grace time");
        check(CallEndWatch.NO_CALL.equals(never.check(16_000, false)), "No call within the grace time must stop the recorder");

        CallEndWatch longest = new CallEndWatch(0, 5_000, 15_000, 60_000);
        check(longest.check(59_999, true) == null, "A call under the limit keeps recording");
        check(CallEndWatch.MAX_LENGTH.equals(longest.check(60_000, true)), "The maximum call length must stop even an active call");
    }

    // ------------------------------------------------------------------ recorder core

    private static void engine() throws Exception {
        // Steady speech on both sides: far is stereo (1000, 3000) so mono 2000, mic is 500.
        FakeCapture far = new FakeCapture(2, new short[]{1000, 3000});
        FakeCapture mic = new FakeCapture(1, new short[]{500});
        FakeEncoder encoder = new FakeEncoder();
        File file = new File(scratch, "call.m4a.part");
        String reason;
        AtomicLong liveBytes = new AtomicLong();
        try (FileOutputStream out = new FileOutputStream(file)) {
            BothSidesEngine engine = new BothSidesEngine(far, mic, encoder, new AdtsFrameWriter(out, 48000, 1),
                    () -> true, System::nanoTime, new CallEndWatch(System.nanoTime() / 1_000_000, 5_000, 15_000, 3_600_000));
            Thread stopper = new Thread(() -> {
                sleep(1_500);
                liveBytes.set(file.length());
                engine.requestStop(BothSidesEngine.STOP_REQUESTED);
            });
            stopper.start();
            reason = engine.run();
            stopper.join();
        }
        check(BothSidesEngine.STOP_REQUESTED.equals(reason), "A stop request must end the recording");
        check(liveBytes.get() > 0, "Frames must reach the file while the call is still going");
        check(far.stopped.get() && mic.stopped.get(), "Stopping must end both captures");
        check(encoder.finished && encoder.released, "Stopping must flush and release the encoder");
        RecordingAudio.Scan scan = RecordingAudio.scanAdts(file);
        check(scan.validBytes == file.length(), "The finished file must be whole ADTS frames only");
        check(scan.durationMs >= 1_200 && scan.durationMs <= 1_800,
                "The file must hold the whole call, including the last half second: " + scan.durationMs + " ms");
        int steady = 0;
        for (int index = encoder.pcm.size() / 4; index < encoder.pcm.size() * 3 / 4; index++) {
            if (encoder.pcm.get(index) == 2500) steady++;
        }
        check(steady > encoder.pcm.size() / 2 * 9 / 10, "The mix must be far side (stereo averaged) plus mic: " + steady);
        check(encoder.lastPresentationUs > 0 && encoder.monotonic, "Presentation times must rise with the audio");

        // Safety net: the call ends but nobody sends stop (WhatsApp or WaEnhancerX died).
        AtomicBoolean inCall = new AtomicBoolean(true);
        FakeCapture quietFar = new FakeCapture(2, new short[]{0, 0});
        FakeCapture quietMic = new FakeCapture(1, new short[]{0});
        File orphan = new File(scratch, "orphan.m4a.part");
        long started = System.nanoTime();
        try (FileOutputStream out = new FileOutputStream(orphan)) {
            BothSidesEngine engine = new BothSidesEngine(quietFar, quietMic, new FakeEncoder(),
                    new AdtsFrameWriter(out, 48000, 1), inCall::get, System::nanoTime,
                    new CallEndWatch(System.nanoTime() / 1_000_000, 300, 15_000, 3_600_000));
            Thread hangUp = new Thread(() -> {
                sleep(1_200);
                inCall.set(false);
            });
            hangUp.start();
            reason = engine.run();
            hangUp.join();
        }
        long tookMs = (System.nanoTime() - started) / 1_000_000;
        check(CallEndWatch.CALL_ENDED.equals(reason), "The recorder must stop by itself when the call ends: " + reason);
        check(tookMs < 4_000, "The self-stop must come within seconds of the hang-up: " + tookMs + " ms");
        check(RecordingAudio.scanAdts(orphan).durationMs >= 1_000, "The self-stopped file must keep the call audio");

        // Audio service died: both captures end.
        FakeCapture deadFar = new FakeCapture(2, new short[]{1, 1});
        FakeCapture deadMic = new FakeCapture(1, new short[]{1});
        deadFar.endAfterReads = 5;
        deadMic.endAfterReads = 5;
        try (FileOutputStream out = new FileOutputStream(new File(scratch, "dead.m4a.part"))) {
            reason = new BothSidesEngine(deadFar, deadMic, new FakeEncoder(), new AdtsFrameWriter(out, 48000, 1),
                    () -> true, System::nanoTime, new CallEndWatch(System.nanoTime() / 1_000_000, 5_000, 15_000, 3_600_000)).run();
        }
        check(BothSidesEngine.CAPTURE_ENDED.equals(reason), "Both captures ending must stop the recording");

        // Storage gone (descriptor closed): stop instead of spinning.
        FileOutputStream closed = new FileOutputStream(new File(scratch, "closed.m4a.part"));
        closed.close();
        FakeEncoder lost = new FakeEncoder();
        reason = new BothSidesEngine(new FakeCapture(2, new short[]{5, 5}), new FakeCapture(1, new short[]{5}), lost,
                new AdtsFrameWriter(closed, 48000, 1), () -> true, System::nanoTime,
                new CallEndWatch(System.nanoTime() / 1_000_000, 5_000, 15_000, 3_600_000)).run();
        check(BothSidesEngine.WRITE_FAILED.equals(reason) && lost.released, "A failed write must end the recording and free the encoder");
    }

    /** Produces 1024-frame chunks in real time, like an AudioRecord. */
    private static final class FakeCapture implements BothSidesEngine.Capture {
        final int channels;
        final short[] frame;
        final AtomicBoolean stopped = new AtomicBoolean();
        int endAfterReads = Integer.MAX_VALUE;
        int reads;

        FakeCapture(int channels, short[] frame) {
            this.channels = channels;
            this.frame = frame;
        }

        @Override public int channels() { return channels; }

        @Override public int read(short[] buffer) {
            if (stopped.get() || reads++ >= endAfterReads) return -1;
            sleep(1024 * 1000L / 48000);
            for (int index = 0; index < buffer.length; index++) buffer[index] = frame[index % channels];
            return buffer.length;
        }

        @Override public long frameTimeNanos(long framePosition) { return Long.MIN_VALUE; }

        @Override public void stop() { stopped.set(true); }
    }

    /** One fake AAC frame per 1024 input frames; remembers the PCM it was given. */
    private static final class FakeEncoder implements BothSidesEngine.AacEncoder {
        final List<Short> pcm = Collections.synchronizedList(new ArrayList<>());
        long lastPresentationUs = -1;
        boolean monotonic = true;
        boolean finished;
        boolean released;
        int pending;
        int sequence;

        @Override public void encode(short[] input, int frames, long presentationUs, BothSidesEngine.FrameSink sink)
                throws IOException {
            if (presentationUs <= lastPresentationUs) monotonic = false;
            lastPresentationUs = presentationUs;
            for (int index = 0; index < frames; index++) pcm.add(input[index]);
            pending += frames;
            while (pending >= 1024) {
                pending -= 1024;
                sink.frame(ByteBuffer.wrap(payload(sequence++, 180)));
            }
        }

        @Override public void finish(long presentationUs, BothSidesEngine.FrameSink sink) throws IOException {
            if (pending > 0) sink.frame(ByteBuffer.wrap(payload(sequence++, 120)));
            pending = 0;
            finished = true;
        }

        @Override public void release() { released = true; }
    }

    // ------------------------------------------------------------------ root launcher

    private static void launcher() throws Exception {
        String command = BothSidesSessions.command("/data/app/~~a1==/com.waenhancer-b2==/base.apk", 10234, 14_400);
        check(command.contains("CLASSPATH='/data/app/~~a1==/com.waenhancer-b2==/base.apk'"), "The APK path must be the quoted class path");
        check(command.contains("exec /system/bin/app_process /system/bin --nice-name=" + BothSidesSessions.PROCESS_NAME + " "
                + BothSidesSessions.RECORDER_CLASS + " --uid 10234 --max-seconds 14400"), "Wrong recorder command: " + command);
        check(command.indexOf("/sys/fs/cgroup/cgroup.procs") < command.indexOf("exec "),
                "The recorder must leave the app's process group before it starts, so freezing WaEnhancerX cannot pause it");
        boolean refused = false;
        try {
            BothSidesSessions.command("/data/app/x'; reboot; '/base.apk", 10234, 60);
        } catch (IllegalArgumentException expected) {
            refused = true;
        }
        check(refused, "An APK path that could break out of the quotes must be refused");

        File partial = new File(scratch, "WhatsApp_Call_1.m4a.part");
        List<String> finished = new CopyOnWriteArrayList<>();
        List<FakeProcess> processes = new CopyOnWriteArrayList<>();
        List<File> outputs = new CopyOnWriteArrayList<>();
        FakeProcess.Behaviour behaviour = new FakeProcess.Behaviour();
        BothSidesSessions sessions = new BothSidesSessions((cmd, output) -> {
            outputs.add(output);
            if (behaviour.noRoot) throw new IOException("su: not found");
            FakeProcess process = new FakeProcess(output, behaviour);
            processes.add(process);
            return process;
        }, (callId, endedAt) -> finished.add(callId), 600, 2_000, 200, 3_000);

        // Start and stop: the recorder flushes its last frames before stop returns.
        Files.write(partial.toPath(), new byte[0]);
        check(sessions.start("call-1", partial, "/data/app/base.apk", 10234), "READY must count as started");
        check(outputs.get(0).equals(partial), "The recorder must write into the call's .part file");
        check(sessions.isRecording("call-1"), "A started recorder must be tracked");
        check(!sessions.start("call-1", partial, "/data/app/base.apk", 10234), "One call must never get two recorders");
        check(sessions.stop("call-1", partial), "Stop must reach the running recorder");
        FakeProcess first = processes.get(0);
        check(first.stopCommands.get() == 1 && !first.destroyed, "Stop must ask the recorder to finish, not kill it");
        check(RecordingAudio.scanAdts(partial).durationMs > 0, "The recorder's last frames must be on disk when stop returns");
        sleep(100);
        check(finished.isEmpty(), "A stopped call is finished by the hook, not twice by the launcher");

        // No su binary: fall back at once.
        behaviour.noRoot = true;
        long before = System.nanoTime();
        check(!sessions.start("call-2", partial, "/data/app/base.apk", 10234), "A phone without root must fall back");
        check((System.nanoTime() - before) / 1_000_000 < 300, "A missing su must not delay the fallback");
        behaviour.noRoot = false;

        // Root denied: su exits before READY.
        behaviour.exitBeforeReady = true;
        check(!sessions.start("call-3", partial, "/data/app/base.apk", 10234), "Denied root must fall back");
        check(!sessions.isRecording("call-3"), "A denied start must leave nothing tracked");
        behaviour.exitBeforeReady = false;

        // Recorder never gets ready (unanswered root prompt, audio refused): time out and clean up.
        behaviour.neverReady = true;
        before = System.nanoTime();
        check(!sessions.start("call-4", partial, "/data/app/base.apk", 10234), "A recorder that is not ready in time must fall back");
        long waited = (System.nanoTime() - before) / 1_000_000;
        check(waited >= 550 && waited < 1_500, "The start must wait for READY only up to its timeout: " + waited + " ms");
        FakeProcess stuck = processes.get(processes.size() - 1);
        check(stuck.stopCommands.get() == 1 && stuck.exited(), "A timed-out recorder must be told to stop and must not stay running");
        behaviour.neverReady = false;

        // Safety net: the call ends while the hook is gone; the recorder stops itself and the call is finished.
        check(sessions.start("call-5", partial, "/data/app/base.apk", 10234), "Start for the self-stop case");
        FakeProcess selfStopping = processes.get(processes.size() - 1);
        selfStopping.finishOnItsOwn();
        for (int wait = 0; wait < 100 && finished.isEmpty(); wait++) sleep(20);
        check(finished.equals(List.of("call-5")), "A recorder that stopped by itself must get its call finished once: " + finished);
        check(!sessions.isRecording("call-5"), "A self-stopped recorder must not stay tracked");
        partial.delete();
        before = System.nanoTime();
        check(!sessions.stop("call-5", partial), "A late stop finds no recorder");
        check((System.nanoTime() - before) / 1_000_000 < 300, "A late stop after the file was finalized must not wait");

        // WaEnhancerX restarted mid-call and lost its handle: wait until the file stops growing.
        File lost = new File(scratch, "WhatsApp_Call_6.m4a.part");
        Files.write(lost.toPath(), new byte[0]);
        Thread stillWriting = new Thread(() -> {
            try (FileOutputStream out = new FileOutputStream(lost, true)) {
                AdtsFrameWriter writer = new AdtsFrameWriter(out, 48000, 1);
                for (int index = 0; index < 40; index++) {
                    writer.write(ByteBuffer.wrap(payload(index, 150)));
                    sleep(20);
                }
            } catch (IOException failure) {
                throw new AssertionError(failure);
            }
        });
        before = System.nanoTime();
        stillWriting.start();
        sleep(50);
        check(!sessions.stop("call-6", lost), "No handle for a recorder started by an earlier process");
        long quietWait = (System.nanoTime() - before) / 1_000_000;
        stillWriting.join();
        check(quietWait >= 800 && quietWait < 3_000, "A lost recorder must be waited for until its file is quiet: " + quietWait + " ms");
        check(RecordingAudio.scanAdts(lost).validBytes == lost.length(), "The quiet file must be complete frames");
    }

    /** A root process stand-in: stdout is the .part file, stderr carries the status line. */
    private static final class FakeProcess extends Process {
        static final class Behaviour {
            volatile boolean noRoot;
            volatile boolean exitBeforeReady;
            volatile boolean neverReady;
        }

        final File output;
        final AtomicInteger stopCommands = new AtomicInteger();
        final CountDownLatch done = new CountDownLatch(1);
        final PipedInputStream status = new PipedInputStream(4096);
        final PipedOutputStream statusWriter;
        volatile Integer exitCode;
        volatile boolean destroyed;

        FakeProcess(File output, Behaviour behaviour) throws IOException {
            this.output = output;
            statusWriter = new PipedOutputStream(status);
            if (behaviour.exitBeforeReady) {
                exit(1);
            } else if (!behaviour.neverReady) {
                statusWriter.write((BothSidesSessions.READY + "\n").getBytes(StandardCharsets.UTF_8));
                statusWriter.flush();
            }
        }

        synchronized void exit(int code) {
            if (exitCode != null) return;
            exitCode = code;
            try {
                statusWriter.close();
            } catch (IOException ignored) {
                // Reader gone.
            }
            done.countDown();
        }

        boolean exited() {
            return exitCode != null;
        }

        /** Writes some frames and exits without a stop command, like a recorder whose call ended. */
        void finishOnItsOwn() {
            new Thread(() -> {
                writeFrames(5);
                exit(0);
            }).start();
        }

        void writeFrames(int count) {
            try (FileOutputStream out = new FileOutputStream(output, true)) {
                AdtsFrameWriter writer = new AdtsFrameWriter(out, 48000, 1);
                for (int index = 0; index < count; index++) writer.write(ByteBuffer.wrap(payload(index, 160)));
            } catch (IOException failure) {
                throw new AssertionError(failure);
            }
        }

        @Override public OutputStream getOutputStream() {
            return new ByteArrayOutputStream() {
                @Override public void close() {
                    String text = toString(StandardCharsets.UTF_8);
                    if (text.contains(BothSidesSessions.STOP_COMMAND + "\n")) {
                        stopCommands.incrementAndGet();
                        if (exitCode == null) {
                            // The recorder flushes for a moment, then exits.
                            new Thread(() -> {
                                sleep(150);
                                if (destroyed) return;
                                writeFrames(10);
                                exit(0);
                            }).start();
                        }
                    }
                }
            };
        }

        @Override public InputStream getInputStream() { return new ByteArrayInputStream(new byte[0]); }

        @Override public InputStream getErrorStream() { return status; }

        @Override public int waitFor() throws InterruptedException {
            done.await();
            return exitCode;
        }

        @Override public boolean waitFor(long timeout, TimeUnit unit) throws InterruptedException {
            return done.await(timeout, unit);
        }

        @Override public int exitValue() {
            Integer code = exitCode;
            if (code == null) throw new IllegalThreadStateException("running");
            return code;
        }

        @Override public void destroy() {
            destroyed = true;
            exit(143);
        }
    }

    // ------------------------------------------------------------------ helpers

    private static byte[] payload(int seed, int size) {
        byte[] bytes = new byte[size];
        for (int index = 0; index < size; index++) bytes[index] = (byte) (seed * 31 + index);
        return bytes;
    }

    private static short[] fill(int count, short value) {
        short[] samples = new short[count];
        java.util.Arrays.fill(samples, value);
        return samples;
    }

    private static void sleep(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
    }

    private static void deleteTree(File file) {
        File[] children = file.listFiles();
        if (children != null) for (File child : children) deleteTree(child);
        file.delete();
    }
}
