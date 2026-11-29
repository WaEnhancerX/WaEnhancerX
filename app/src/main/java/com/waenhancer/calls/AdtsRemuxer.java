package com.waenhancer.calls;

import android.media.MediaCodec;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.media.MediaMuxer;

import java.io.File;
import java.io.IOException;
import java.nio.ByteBuffer;

/** Copies the AAC frames of an ADTS file into an MPEG-4 audio container. No re-encoding. */
public final class AdtsRemuxer implements AudioRemuxer {
    private static final int SAMPLE_BUFFER_BYTES = 1 << 16;

    @Override
    public boolean remuxAdtsToM4a(File adts, File output) throws IOException {
        MediaExtractor extractor = new MediaExtractor();
        MediaMuxer muxer = null;
        boolean started = false;
        try {
            extractor.setDataSource(adts.getAbsolutePath());
            int track = -1;
            MediaFormat format = null;
            for (int index = 0; index < extractor.getTrackCount(); index++) {
                MediaFormat candidate = extractor.getTrackFormat(index);
                String mime = candidate.getString(MediaFormat.KEY_MIME);
                if (mime != null && mime.startsWith("audio/")) {
                    track = index;
                    format = candidate;
                    break;
                }
            }
            if (track < 0) return false;
            extractor.selectTrack(track);
            muxer = new MediaMuxer(output.getAbsolutePath(), MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);
            int muxerTrack = muxer.addTrack(format);
            muxer.start();
            started = true;
            ByteBuffer buffer = ByteBuffer.allocateDirect(SAMPLE_BUFFER_BYTES);
            MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
            long samples = 0;
            while (true) {
                buffer.clear();
                int size = extractor.readSampleData(buffer, 0);
                if (size < 0) break;
                info.set(0, size, extractor.getSampleTime(), 0);
                muxer.writeSampleData(muxerTrack, buffer, info);
                samples++;
                extractor.advance();
            }
            if (samples == 0) return false;
            // stop() writes the MPEG-4 index; if it throws, the output is unplayable and must not
            // replace the ADTS audio, so report the failure instead of returning success.
            muxer.stop();
            started = false;
            return true;
        } catch (RuntimeException failure) {
            // The framework reports unreadable media with unchecked exceptions; callers keep the
            // original audio when this returns false or throws.
            throw new IOException("Could not remux recording", failure);
        } finally {
            if (muxer != null) {
                try {
                    if (started) muxer.stop();
                } catch (RuntimeException ignored) {
                    // Only reached on a path that already failed or found no audio.
                }
                try {
                    muxer.release();
                } catch (RuntimeException ignored) {
                    // Best effort cleanup.
                }
            }
            extractor.release();
        }
    }
}
