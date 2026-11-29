package com.waenhancer.calls.bothsides;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Records one call: two live captures in, one mono AAC stream out, written frame by frame.
 *
 * <p>The far side (what WhatsApp plays) and the user's mic are read on their own threads and placed
 * on one timeline by capture time. The main loop mixes what is at least {@link #LATENCY_FRAMES}
 * old, encodes it and writes each AAC frame as ADTS straight away, so the file on disk is never
 * more than about half a second behind the call. It stops when asked, when a capture source dies,
 * or when the {@link CallEndWatch} decides the call is over. The Android pieces (AudioRecord,
 * MediaCodec, AudioManager) sit behind small interfaces so this loop runs the same in tests.
 */
public final class BothSidesEngine {
    public static final int SAMPLE_RATE = 48000;
    public static final String STOP_REQUESTED = "stop requested";
    public static final String CAPTURE_ENDED = "audio capture ended";
    public static final String WRITE_FAILED = "write failed";
    /** Mixed audio waits this long for the slower source before it is encoded. */
    static final int LATENCY_FRAMES = SAMPLE_RATE / 2;
    private static final int RING_FRAMES = SAMPLE_RATE * 4;
    private static final int JITTER_FRAMES = SAMPLE_RATE / 50;
    private static final int CHUNK_FRAMES = 1024;
    private static final long LOOP_MS = 20;
    private static final long CHECK_EVERY_NANOS = 1_000_000_000L;
    private static final long SANE_TIMESTAMP_NANOS = 500_000_000L;

    /** One live PCM-16 source. */
    public interface Capture {
        int channels();

        /**
         * Blocks until audio arrives and reads interleaved samples into {@code buffer}. Returns the
         * number of samples, 0 when there was nothing to read, or -1 once the source has ended.
         */
        int read(short[] buffer);

        /** Monotonic time in ns of frame {@code framePosition} of this source, or {@link Long#MIN_VALUE}. */
        long frameTimeNanos(long framePosition);

        /** Ends the source and wakes a blocked {@link #read}. */
        void stop();
    }

    /** Mono PCM-16 in, raw AAC frames out. */
    public interface AacEncoder {
        void encode(short[] pcm, int frames, long presentationUs, FrameSink sink) throws IOException;

        /** Encodes what is still buffered and emits the last frames. */
        void finish(long presentationUs, FrameSink sink) throws IOException;

        void release();
    }

    public interface FrameSink {
        void frame(ByteBuffer aac) throws IOException;
    }

    public interface CallSignal {
        boolean inCall();
    }

    public interface Clock {
        long nanos();
    }

    private final Capture far;
    private final Capture mic;
    private final AacEncoder encoder;
    private final AdtsFrameWriter writer;
    private final CallSignal signal;
    private final Clock clock;
    private final CallEndWatch watch;
    private final TimelineMixer mixer = new TimelineMixer(2, RING_FRAMES, JITTER_FRAMES);
    private final AtomicReference<String> stopReason = new AtomicReference<>();
    private final short[] chunk = new short[CHUNK_FRAMES];
    private final FrameSink sink;
    private final AtomicInteger liveCaptures = new AtomicInteger();
    private long t0;

    public BothSidesEngine(Capture far, Capture mic, AacEncoder encoder, AdtsFrameWriter writer,
                           CallSignal signal, Clock clock, CallEndWatch watch) {
        this.far = far;
        this.mic = mic;
        this.encoder = encoder;
        this.writer = writer;
        this.signal = signal;
        this.clock = clock;
        this.watch = watch;
        this.sink = writer::write;
    }

    /** Asks the running loop to finish the file and return; the first reason wins. */
    public void requestStop(String reason) {
        stopReason.compareAndSet(null, reason);
    }

    /** Records until a stop reason appears; returns it. The file is complete when this returns. */
    public String run() {
        t0 = clock.nanos();
        Thread[] pumps = {pump("far", 0, far), pump("mic", 1, mic)};
        liveCaptures.set(pumps.length);
        for (Thread pump : pumps) pump.start();
        long lastCheck = t0;
        try {
            while (stopReason.get() == null) {
                long now = clock.nanos();
                if (now - lastCheck >= CHECK_EVERY_NANOS) {
                    lastCheck = now;
                    String reason = watch.check(now / 1_000_000L, signal.inCall());
                    if (reason != null) requestStop(reason);
                }
                if (liveCaptures.get() == 0) requestStop(CAPTURE_ENDED);
                encodeUntil(frameAt(now) - LATENCY_FRAMES);
                if (stopReason.get() == null) sleep(LOOP_MS);
            }
        } catch (IOException failure) {
            requestStop(WRITE_FAILED);
        } finally {
            far.stop();
            mic.stop();
            for (Thread pump : pumps) {
                try {
                    pump.join(2000);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                }
            }
            try {
                encodeUntil(mixer.end());
                encoder.finish(mixer.emitted() * 1_000_000L / SAMPLE_RATE, sink);
                writer.sync();
            } catch (IOException failure) {
                requestStop(WRITE_FAILED);
            } finally {
                encoder.release();
            }
        }
        return stopReason.get();
    }

    private long frameAt(long nanos) {
        return (nanos - t0) * SAMPLE_RATE / 1_000_000_000L;
    }

    private void encodeUntil(long untilFrame) throws IOException {
        while (true) {
            long start = mixer.emitted();
            int frames = mixer.read(chunk, untilFrame);
            if (frames == 0) return;
            encoder.encode(chunk, frames, start * 1_000_000L / SAMPLE_RATE, sink);
        }
    }

    private Thread pump(String name, int source, Capture capture) {
        Thread thread = new Thread(() -> {
            int channels = capture.channels();
            short[] input = new short[CHUNK_FRAMES * channels];
            short[] mono = new short[CHUNK_FRAMES];
            long framesRead = 0;
            try {
                while (stopReason.get() == null) {
                    int samples = capture.read(input);
                    if (samples < 0) break;
                    int frames = samples / channels;
                    if (frames == 0) continue;
                    long now = clock.nanos();
                    long chunkStart = now - frames * 1_000_000_000L / SAMPLE_RATE;
                    long stamped = capture.frameTimeNanos(framesRead);
                    if (stamped != Long.MIN_VALUE && Math.abs(stamped - chunkStart) < SANE_TIMESTAMP_NANOS) {
                        chunkStart = stamped;
                    }
                    framesRead += frames;
                    for (int frame = 0; frame < frames; frame++) {
                        int sum = 0;
                        for (int channel = 0; channel < channels; channel++) sum += input[frame * channels + channel];
                        mono[frame] = (short) (sum / channels);
                    }
                    mixer.write(source, frameAt(chunkStart), mono, frames);
                }
            } finally {
                liveCaptures.decrementAndGet();
            }
        }, "WAEX-both-sides-" + name);
        thread.setDaemon(true);
        return thread;
    }

    private static void sleep(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
    }
}
