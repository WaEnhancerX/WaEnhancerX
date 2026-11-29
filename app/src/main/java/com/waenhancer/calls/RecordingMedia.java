package com.waenhancer.calls;

import java.io.BufferedInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.RandomAccessFile;

/**
 * Cheap container checks for call recordings, without Android media classes.
 *
 * <p>A row is only marked {@code completed} when its file is a readable container. MPEG-4 needs
 * a complete {@code moov} box: MediaRecorder writes it in {@code stop()}, so a file cut off before
 * that has audio bytes but no index and does not play. Ogg needs complete pages with audio.
 */
public final class RecordingMedia {
    /** What a recording file holds. */
    public enum Verdict {
        /** A complete container with audio. */
        PLAYABLE,
        /** Empty, or a valid container start with no complete audio frame. Safe to delete. */
        NO_AUDIO,
        /** Bytes that are not a readable container. Kept on disk, never deleted. */
        INVALID
    }

    private static final int OGG_HEADER_BYTES = 27;

    private RecordingMedia() {}

    /** True for the final extensions this class can check. */
    public static boolean isSupported(String fileName) {
        return fileName.endsWith(".m4a") || fileName.endsWith(".opus");
    }

    /** Checks a final recording file. Unsupported extensions throw IllegalArgumentException. */
    public static Verdict check(File file) throws IOException {
        String name = file.getName();
        if (name.endsWith(".m4a")) return checkMp4(file);
        if (name.endsWith(".opus")) return checkOgg(file);
        throw new IllegalArgumentException("Unsupported recording extension");
    }

    /** Walks the top-level MPEG-4 boxes. Playable only when a complete moov box is present. */
    public static Verdict checkMp4(File file) throws IOException {
        long length = file.length();
        if (length == 0) return Verdict.NO_AUDIO;
        try (RandomAccessFile in = new RandomAccessFile(file, "r")) {
            long position = 0;
            while (position + 8 <= length) {
                in.seek(position);
                long size = in.readInt() & 0xFFFFFFFFL;
                int type = in.readInt();
                long header = 8;
                if (size == 1) {
                    if (position + 16 > length) return Verdict.INVALID;
                    size = in.readLong();
                    header = 16;
                } else if (size == 0) {
                    size = length - position;
                }
                if (size < header || position + size > length) return Verdict.INVALID;
                if (type == 0x6D6F6F76) return Verdict.PLAYABLE; // "moov"
                position += size;
            }
        }
        return Verdict.INVALID;
    }

    /**
     * Walks complete Ogg pages. Opus counts its granule position at 48 kHz; a page with a
     * positive granule carries audio. Header-only files hold no audio.
     */
    public static Verdict checkOgg(File file) throws IOException {
        long length = file.length();
        if (length == 0) return Verdict.NO_AUDIO;
        long position = 0;
        long granule = 0;
        byte[] header = new byte[OGG_HEADER_BYTES];
        byte[] lacing = new byte[255];
        try (InputStream in = new BufferedInputStream(new FileInputStream(file), 1 << 16)) {
            while (position + OGG_HEADER_BYTES <= length) {
                if (!readFully(in, header, OGG_HEADER_BYTES)) break;
                if (header[0] != 'O' || header[1] != 'g' || header[2] != 'g' || header[3] != 'S') break;
                int segments = header[26] & 0xFF;
                if (!readFully(in, lacing, segments)) break;
                long body = 0;
                for (int i = 0; i < segments; i++) body += lacing[i] & 0xFF;
                if (position + OGG_HEADER_BYTES + segments + body > length) break;
                if (!skipFully(in, body)) break;
                long pageGranule = 0;
                for (int i = 7; i >= 0; i--) pageGranule = (pageGranule << 8) | (header[6 + i] & 0xFF);
                if (pageGranule > granule) granule = pageGranule;
                position += OGG_HEADER_BYTES + segments + body;
            }
        }
        if (position == 0) return Verdict.INVALID;
        return granule > 0 ? Verdict.PLAYABLE : Verdict.NO_AUDIO;
    }

    static boolean readFully(InputStream in, byte[] buffer, int count) throws IOException {
        int done = 0;
        while (done < count) {
            int read = in.read(buffer, done, count - done);
            if (read < 0) return false;
            done += read;
        }
        return true;
    }

    static boolean skipFully(InputStream in, long count) throws IOException {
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
