package com.waenhancer.calls;

import java.io.BufferedInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;

/**
 * Reads how much complete audio a recording file holds, without Android media classes.
 *
 * <p>Call recordings are written in streamable containers (ADTS AAC and Ogg Opus), so a file
 * cut off by a phone shutdown, battery death or media server crash is still readable up to its
 * last complete frame or page. This class finds that point. It decides whether an interrupted
 * recording has anything worth keeping and where a half-written tail starts.
 */
public final class RecordingAudio {
    /** Audio shorter than this is treated as nothing recorded. */
    public static final long MIN_DURATION_MS = 1000;

    private static final int[] ADTS_SAMPLE_RATES = {
            96000, 88200, 64000, 48000, 44100, 32000, 24000, 22050,
            16000, 12000, 11025, 8000, 7350};
    private static final int ADTS_SAMPLES_PER_FRAME = 1024;
    private static final int OGG_HEADER_BYTES = 27;
    private static final int OPUS_GRANULE_RATE = 48000;

    private RecordingAudio() {}

    /** Complete audio found in a file. */
    public static final class Scan {
        /** Length of the usable prefix; bytes after it are a cut-off frame or page. */
        public final long validBytes;
        public final long durationMs;

        Scan(long validBytes, long durationMs) {
            this.validBytes = validBytes;
            this.durationMs = durationMs;
        }
    }

    /** True for the final extensions written as ADTS while recording. */
    public static boolean isAdtsExtension(String extension) {
        return ".m4a".equals(extension);
    }

    /** Scans the partial file of a recording whose final name ends with {@code finalExtension}. */
    public static Scan scan(File file, String finalExtension) throws IOException {
        if (isAdtsExtension(finalExtension)) return scanAdts(file);
        if (".opus".equals(finalExtension)) return scanOgg(file);
        throw new IllegalArgumentException("Unsupported recording extension");
    }

    /** Counts complete ADTS frames from the start of the file. Stops at the first bad header. */
    public static Scan scanAdts(File file) throws IOException {
        long length = file.length();
        long position = 0;
        long samples = 0;
        int sampleRateIndex = -1;
        byte[] header = new byte[7];
        try (InputStream in = new BufferedInputStream(new FileInputStream(file), 1 << 16)) {
            while (position + header.length <= length) {
                if (!readFully(in, header, header.length)) break;
                if ((header[0] & 0xFF) != 0xFF || (header[1] & 0xF6) != 0xF0) break;
                int index = (header[2] >> 2) & 0xF;
                if (index >= ADTS_SAMPLE_RATES.length) break;
                if (sampleRateIndex == -1) sampleRateIndex = index;
                else if (index != sampleRateIndex) break;
                int headerBytes = (header[1] & 1) == 0 ? 9 : 7;
                int frameBytes = ((header[3] & 3) << 11) | ((header[4] & 0xFF) << 3)
                        | ((header[5] & 0xFF) >> 5);
                if (frameBytes < headerBytes || position + frameBytes > length) break;
                if (!skipFully(in, frameBytes - header.length)) break;
                position += frameBytes;
                samples += (long) ADTS_SAMPLES_PER_FRAME * ((header[6] & 3) + 1);
            }
        }
        long durationMs = sampleRateIndex == -1 ? 0
                : samples * 1000L / ADTS_SAMPLE_RATES[sampleRateIndex];
        return new Scan(position, durationMs);
    }

    /** Walks complete Ogg pages and reads the last granule position (Opus counts at 48 kHz). */
    public static Scan scanOgg(File file) throws IOException {
        long length = file.length();
        long position = 0;
        long granule = 0;
        byte[] header = new byte[OGG_HEADER_BYTES];
        byte[] lacing = new byte[255];
        try (InputStream in = new BufferedInputStream(new FileInputStream(file), 1 << 16)) {
            while (position + OGG_HEADER_BYTES <= length) {
                if (!readFully(in, header, OGG_HEADER_BYTES)) break;
                if (header[0] != 'O' || header[1] != 'g' || header[2] != 'g' || header[3] != 'S') break;
                int segments = header[26] & 0xFF;
                if (position + OGG_HEADER_BYTES + segments > length) break;
                if (!readFully(in, lacing, segments)) break;
                long body = 0;
                for (int i = 0; i < segments; i++) body += lacing[i] & 0xFF;
                long pageBytes = OGG_HEADER_BYTES + segments + body;
                if (position + pageBytes > length) break;
                if (!skipFully(in, body)) break;
                long pageGranule = 0;
                for (int i = 7; i >= 0; i--) pageGranule = (pageGranule << 8) | (header[6 + i] & 0xFF);
                if (pageGranule > granule) granule = pageGranule;
                position += pageBytes;
            }
        }
        return new Scan(position, granule * 1000L / OPUS_GRANULE_RATE);
    }

    private static boolean readFully(InputStream in, byte[] buffer, int count) throws IOException {
        int done = 0;
        while (done < count) {
            int read = in.read(buffer, done, count - done);
            if (read < 0) return false;
            done += read;
        }
        return true;
    }

    private static boolean skipFully(InputStream in, long count) throws IOException {
        long remaining = count;
        while (remaining > 0) {
            long skipped = in.skip(remaining);
            if (skipped <= 0) {
                if (in.read() < 0) return false;
                skipped = 1;
            }
            remaining -= skipped;
        }
        return true;
    }
}
