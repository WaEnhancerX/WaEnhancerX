package com.waenhancer.calls.bothsides;

import android.annotation.SuppressLint;
import android.annotation.TargetApi;
import android.content.Context;
import android.media.AudioAttributes;
import android.media.AudioDeviceInfo;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioPlaybackConfiguration;
import android.media.AudioRecord;
import android.media.AudioRecordingConfiguration;
import android.media.AudioTimestamp;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaFormat;
import android.media.MediaRecorder;
import android.os.Build;
import android.os.Looper;
import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;

import java.io.BufferedReader;
import java.io.FileDescriptor;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.PrintStream;
import java.lang.reflect.Method;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.ShortBuffer;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * Root helper process that records both sides of a WhatsApp call into one AAC (ADTS) stream.
 *
 * <p>WaEnhancerX starts it through {@code su} with {@code app_process} and its own APK as class
 * path; see {@link BothSidesSessions}. Standard output is the {@code .part} file WaEnhancerX opened
 * for the call, so the file keeps the app's owner and SELinux label and the recorder never needs
 * a path into the app's storage. Standard error carries one status line ({@code READY},
 * {@code ERROR <what>} or {@code STOPPED <reason>}); a {@code stop} line on standard input ends
 * the recording. End of input is ignored: if WaEnhancerX dies mid-call the recording continues
 * and the {@link CallEndWatch} stops it once the call is over.
 *
 * <p>It drops to the shell uid (2000), the uid scrcpy uses: it holds the permissions to copy
 * another app's playback (a hidden AudioPolicy loopback limited to the WhatsApp uid, which keeps
 * playing to the user) and to open the mic next to WhatsApp's own capture.
 *
 * <p>Usage: {@code BothSidesRecorder --uid <WhatsApp uid> [--max-seconds <n>]}.
 */
@TargetApi(Build.VERSION_CODES.TIRAMISU)
public final class BothSidesRecorder {
    static final String READY = BothSidesSessions.READY;
    static final String ERROR = "ERROR";
    static final String STOPPED = "STOPPED";
    static final String STOP_COMMAND = BothSidesSessions.STOP_COMMAND;
    static final long QUIET_MS = 5_000;
    static final long GRACE_MS = 15_000;
    private static final int SHELL_UID = 2000;
    private static final int BIT_RATE = 96_000;

    private BothSidesRecorder() {}

    @SuppressWarnings("deprecation") // Os.setuid/setgid and prepareMainLooper, as app_process tools use them.
    public static void main(String[] args) {
        PrintStream status = System.err;
        final FileDescriptor audio;
        try {
            // Keep the recording descriptor for the audio and point fd 1 at /dev/null, so nothing
            // the runtime prints can ever land in the recording.
            audio = Os.dup(FileDescriptor.out);
            FileDescriptor nothing = Os.open("/dev/null", OsConstants.O_WRONLY, 0);
            Os.dup2(nothing, 1);
            Os.close(nothing);
            System.setOut(status);
        } catch (ErrnoException failure) {
            status.println(ERROR + " output");
            System.exit(2);
            return;
        }
        int uid = -1;
        long maxSeconds = 4 * 3600;
        try {
            for (int index = 0; index + 1 < args.length; index += 2) {
                if ("--uid".equals(args[index])) uid = Integer.parseInt(args[index + 1]);
                else if ("--max-seconds".equals(args[index])) maxSeconds = Long.parseLong(args[index + 1]);
            }
        } catch (NumberFormatException failure) {
            uid = -1;
        }
        if (uid < 0 || maxSeconds <= 0) {
            status.println(ERROR + " usage");
            System.exit(2);
            return;
        }
        try {
            if (Os.getuid() == 0) {
                Os.setgid(SHELL_UID);
                Os.setuid(SHELL_UID);
            }
        } catch (ErrnoException failure) {
            status.println(ERROR + " uid");
            System.exit(3);
            return;
        }

        Looper.prepareMainLooper();
        PlaybackCapture far = null;
        MicCapture mic = null;
        MediaCodecAac encoder = null;
        AudioManager audioManager;
        try {
            Workarounds.apply();
            audioManager = FakeContext.get().getSystemService(AudioManager.class);
            far = PlaybackCapture.open(uid);
            mic = MicCapture.open(audioManager, uid);
            encoder = MediaCodecAac.create(BothSidesEngine.SAMPLE_RATE, BIT_RATE);
        } catch (Throwable failure) {
            status.println(ERROR + " capture " + failure.getClass().getSimpleName());
            if (encoder != null) encoder.release();
            if (mic != null) mic.release();
            if (far != null) far.release();
            System.exit(3);
            return;
        }

        AdtsFrameWriter writer = new AdtsFrameWriter(new FileOutputStream(audio),
                BothSidesEngine.SAMPLE_RATE, 1);
        CallEndWatch watch = new CallEndWatch(System.nanoTime() / 1_000_000L, QUIET_MS, GRACE_MS,
                maxSeconds * 1000L);
        BothSidesEngine engine = new BothSidesEngine(far, mic, encoder, writer,
                new CallActivity(audioManager, uid), System::nanoTime, watch);
        CountDownLatch finished = new CountDownLatch(1);
        Thread control = new Thread(() -> {
            try (BufferedReader input = new BufferedReader(
                    new InputStreamReader(System.in, StandardCharsets.UTF_8))) {
                String line;
                while ((line = input.readLine()) != null) {
                    if (STOP_COMMAND.equals(line.trim())) engine.requestStop(BothSidesEngine.STOP_REQUESTED);
                }
            } catch (IOException ignored) {
                // No controller: the call-end watch stops the recording.
            }
        }, "WAEX-both-sides-control");
        control.setDaemon(true);
        control.start();
        // SIGTERM (WaEnhancerX gave up waiting) still finishes the file.
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            engine.requestStop("terminated");
            try {
                finished.await(3, TimeUnit.SECONDS);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            }
        }));
        status.println(READY);
        String reason = engine.run();
        mic.release();
        far.release();
        status.println(STOPPED + " " + reason + " frames=" + writer.frames());
        finished.countDown();
        System.exit(0);
    }

    static Object invoke(Object target, String name) {
        try {
            return target.getClass().getMethod(name).invoke(target);
        } catch (ReflectiveOperationException | RuntimeException failure) {
            return null;
        }
    }

    static int uidOf(Object configuration) {
        Object value = invoke(configuration, "getClientUid");
        return value instanceof Integer ? (Integer) value : -1;
    }

    /** The call is active while audio is in communication mode and the WhatsApp uid uses voice audio. */
    static final class CallActivity implements BothSidesEngine.CallSignal {
        private final AudioManager audio;
        private final int uid;

        CallActivity(AudioManager audio, int uid) {
            this.audio = audio;
            this.uid = uid;
        }

        @Override
        public boolean inCall() {
            try {
                if (audio.getMode() != AudioManager.MODE_IN_COMMUNICATION) return false;
                for (AudioPlaybackConfiguration player : audio.getActivePlaybackConfigurations()) {
                    if (uidOf(player) == uid && player.getAudioAttributes().getUsage()
                            == AudioAttributes.USAGE_VOICE_COMMUNICATION) return true;
                }
                return voiceCapture(audio, uid) != null;
            } catch (RuntimeException failure) {
                // Audio service restarting: not proof that the call ended yet.
                return true;
            }
        }
    }

    static AudioRecordingConfiguration voiceCapture(AudioManager audio, int uid) {
        for (AudioRecordingConfiguration capture : audio.getActiveRecordingConfigurations()) {
            if (uidOf(capture) == uid
                    && capture.getClientAudioSource() == MediaRecorder.AudioSource.VOICE_COMMUNICATION) {
                return capture;
            }
        }
        return null;
    }

    /** Reads one AudioRecord; shared by both captures. */
    abstract static class RecordCapture implements BothSidesEngine.Capture {
        final AudioRecord record;
        private final int channels;
        private final AudioTimestamp timestamp = new AudioTimestamp();

        RecordCapture(AudioRecord record, int channels) {
            this.record = record;
            this.channels = channels;
        }

        @Override
        public int channels() {
            return channels;
        }

        @Override
        public int read(short[] buffer) {
            int read = record.read(buffer, 0, buffer.length);
            if (read > 0) return read;
            if (read < 0 || record.getRecordingState() != AudioRecord.RECORDSTATE_RECORDING) return -1;
            return 0;
        }

        @Override
        public long frameTimeNanos(long framePosition) {
            if (record.getTimestamp(timestamp, AudioTimestamp.TIMEBASE_MONOTONIC) != AudioRecord.SUCCESS) {
                return Long.MIN_VALUE;
            }
            return timestamp.nanoTime + (framePosition - timestamp.framePosition) * 1_000_000_000L
                    / BothSidesEngine.SAMPLE_RATE;
        }

        @Override
        public void stop() {
            try {
                record.stop();
            } catch (IllegalStateException alreadyStopped) {
                // Nothing to wake.
            }
        }

        void release() {
            record.release();
        }
    }

    /**
     * The far side: everything the WhatsApp uid plays, copied through a hidden AudioPolicy loopback
     * (scrcpy's {@code --audio-source=playback --audio-dup}). LOOP_BACK_RENDER keeps the call
     * audible to the user. The rule matches the uid, so no other app's sound gets in.
     */
    @SuppressLint({"PrivateApi", "BlockedPrivateApi", "SoonBlockedPrivateApi"})
    static final class PlaybackCapture extends RecordCapture {
        private final Object policy;

        private PlaybackCapture(AudioRecord record, Object policy) {
            super(record, 2);
            this.policy = policy;
        }

        static PlaybackCapture open(int uid) throws ReflectiveOperationException {
            Class<?> ruleClass = Class.forName("android.media.audiopolicy.AudioMixingRule");
            Class<?> ruleBuilderClass = Class.forName("android.media.audiopolicy.AudioMixingRule$Builder");
            Object ruleBuilder = ruleBuilderClass.getConstructor().newInstance();
            ruleBuilderClass.getMethod("setTargetMixRole", int.class)
                    .invoke(ruleBuilder, ruleClass.getField("MIX_ROLE_PLAYERS").getInt(null));
            ruleBuilderClass.getMethod("addMixRule", int.class, Object.class)
                    .invoke(ruleBuilder, ruleClass.getField("RULE_MATCH_UID").getInt(null), uid);
            ruleBuilderClass.getMethod("voiceCommunicationCaptureAllowed", boolean.class).invoke(ruleBuilder, true);
            Object rule = ruleBuilderClass.getMethod("build").invoke(ruleBuilder);

            Class<?> mixClass = Class.forName("android.media.audiopolicy.AudioMix");
            Class<?> mixBuilderClass = Class.forName("android.media.audiopolicy.AudioMix$Builder");
            Object mixBuilder = mixBuilderClass.getConstructor(ruleClass).newInstance(rule);
            AudioFormat format = new AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(BothSidesEngine.SAMPLE_RATE).setChannelMask(AudioFormat.CHANNEL_IN_STEREO).build();
            mixBuilderClass.getMethod("setFormat", AudioFormat.class).invoke(mixBuilder, format);
            mixBuilderClass.getMethod("setRouteFlags", int.class)
                    .invoke(mixBuilder, mixClass.getField("ROUTE_FLAG_LOOP_BACK_RENDER").getInt(null));
            Object mix = mixBuilderClass.getMethod("build").invoke(mixBuilder);

            Class<?> policyClass = Class.forName("android.media.audiopolicy.AudioPolicy");
            Class<?> policyBuilderClass = Class.forName("android.media.audiopolicy.AudioPolicy$Builder");
            Object policyBuilder = policyBuilderClass.getConstructor(Context.class).newInstance(FakeContext.get());
            policyBuilderClass.getMethod("addMix", mixClass).invoke(policyBuilder, mix);
            Object policy = policyBuilderClass.getMethod("build").invoke(policyBuilder);
            Method register = AudioManager.class.getDeclaredMethod("registerAudioPolicyStatic", policyClass);
            register.setAccessible(true);
            int result = (int) register.invoke(null, policy);
            if (result != 0) throw new IllegalStateException("registerAudioPolicy returned " + result);
            AudioRecord record = null;
            try {
                record = (AudioRecord) policyClass.getMethod("createAudioRecordSink", mixClass).invoke(policy, mix);
                record.startRecording();
                return new PlaybackCapture(record, policy);
            } catch (ReflectiveOperationException | RuntimeException failure) {
                if (record != null) record.release();
                unregister(policy);
                throw failure;
            }
        }

        @Override
        void release() {
            super.release();
            unregister(policy);
        }

        private static void unregister(Object policy) {
            try {
                Class<?> policyClass = Class.forName("android.media.audiopolicy.AudioPolicy");
                Method unregister = AudioManager.class.getDeclaredMethod("unregisterAudioPolicyAsyncStatic", policyClass);
                unregister.setAccessible(true);
                unregister.invoke(null, policy);
            } catch (ReflectiveOperationException | RuntimeException ignored) {
                // The audio service also drops the policy when this process dies.
            }
        }
    }

    /** The user's voice: the mic, on the same input WhatsApp uses (earbuds when the call uses them). */
    static final class MicCapture extends RecordCapture {
        private MicCapture(AudioRecord record) {
            super(record, 1);
        }

        @SuppressLint("MissingPermission")
        static MicCapture open(AudioManager audio, int uid) {
            int rate = BothSidesEngine.SAMPLE_RATE;
            AudioRecord.Builder builder = new AudioRecord.Builder()
                    .setContext(FakeContext.get())
                    .setAudioSource(MediaRecorder.AudioSource.MIC)
                    .setAudioFormat(new AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                            .setSampleRate(rate).setChannelMask(AudioFormat.CHANNEL_IN_MONO).build());
            int minimum = AudioRecord.getMinBufferSize(rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT);
            if (minimum > 0) builder.setBufferSizeInBytes(8 * minimum);
            AudioRecord record = builder.build();
            try {
                AudioRecordingConfiguration call = voiceCapture(audio, uid);
                AudioDeviceInfo input = call == null ? null : call.getAudioDevice();
                if (input != null) record.setPreferredDevice(input);
                record.startRecording();
                return new MicCapture(record);
            } catch (RuntimeException failure) {
                record.release();
                throw failure;
            }
        }
    }

    /** AAC-LC mono through the platform encoder. */
    static final class MediaCodecAac implements BothSidesEngine.AacEncoder {
        private static final long INPUT_WAIT_US = 10_000;
        private static final long FINISH_LIMIT_NANOS = 2_000_000_000L;
        private final MediaCodec codec;
        private final MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
        private boolean released;

        private MediaCodecAac(MediaCodec codec) {
            this.codec = codec;
        }

        static MediaCodecAac create(int sampleRate, int bitRate) throws IOException {
            MediaFormat format = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, sampleRate, 1);
            format.setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC);
            format.setInteger(MediaFormat.KEY_BIT_RATE, bitRate);
            format.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 16 * 1024);
            MediaCodec codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC);
            try {
                codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
                codec.start();
            } catch (RuntimeException failure) {
                codec.release();
                throw failure;
            }
            return new MediaCodecAac(codec);
        }

        @Override
        public void encode(short[] pcm, int frames, long presentationUs, BothSidesEngine.FrameSink sink)
                throws IOException {
            int offset = 0;
            while (offset < frames) {
                int index = codec.dequeueInputBuffer(INPUT_WAIT_US);
                if (index < 0) {
                    drain(sink);
                    continue;
                }
                ByteBuffer input = codec.getInputBuffer(index);
                input.clear();
                ShortBuffer samples = input.order(ByteOrder.LITTLE_ENDIAN).asShortBuffer();
                int count = Math.min(frames - offset, samples.remaining());
                samples.put(pcm, offset, count);
                long time = presentationUs + offset * 1_000_000L / BothSidesEngine.SAMPLE_RATE;
                codec.queueInputBuffer(index, 0, count * 2, time, 0);
                offset += count;
            }
            drain(sink);
        }

        @Override
        public void finish(long presentationUs, BothSidesEngine.FrameSink sink) throws IOException {
            long deadline = System.nanoTime() + FINISH_LIMIT_NANOS;
            int index = -1;
            while (index < 0 && System.nanoTime() < deadline) index = codec.dequeueInputBuffer(INPUT_WAIT_US);
            if (index < 0) return;
            codec.queueInputBuffer(index, 0, 0, presentationUs, MediaCodec.BUFFER_FLAG_END_OF_STREAM);
            while (System.nanoTime() < deadline) {
                if (drainUntilEnd(sink)) return;
            }
        }

        private void drain(BothSidesEngine.FrameSink sink) throws IOException {
            while (true) {
                int index = codec.dequeueOutputBuffer(info, 0);
                if (index == MediaCodec.INFO_TRY_AGAIN_LATER) return;
                if (index >= 0) emit(index, sink);
            }
        }

        /** Returns true once the end-of-stream buffer came out. */
        private boolean drainUntilEnd(BothSidesEngine.FrameSink sink) throws IOException {
            int index = codec.dequeueOutputBuffer(info, INPUT_WAIT_US);
            if (index < 0) return false;
            boolean end = (info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0;
            emit(index, sink);
            return end;
        }

        private void emit(int index, BothSidesEngine.FrameSink sink) throws IOException {
            try {
                if ((info.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0 && info.size > 0) {
                    ByteBuffer output = codec.getOutputBuffer(index);
                    output.position(info.offset);
                    output.limit(info.offset + info.size);
                    sink.frame(output);
                }
            } finally {
                codec.releaseOutputBuffer(index, false);
            }
        }

        @Override
        public void release() {
            if (released) return;
            released = true;
            try {
                codec.stop();
            } catch (RuntimeException ignored) {
                // Already stopped or failed.
            }
            codec.release();
        }
    }
}
