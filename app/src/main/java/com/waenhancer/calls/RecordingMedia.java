package com.waenhancer.calls;

import java.io.BufferedInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;

/**
 * Cheap checks for call recordings, without Android media classes. MPEG-4 needs a track with at
 * least one sample in {@code moov} (written in {@code stop()}) and {@code mdat} bytes; Ogg Opus
 * needs its two header packets, then one complete non-empty audio packet. Only a file proven to
 * hold no audio may be deleted.
 */
public final class RecordingMedia {
    /**
     * PLAYABLE: a complete container with at least one audio sample or packet. NO_AUDIO: zero bytes,
     * or a complete container that provably holds no audio; safe to delete. INVALID: anything else;
     * kept on disk, never deleted.
     */
    public enum Verdict { PLAYABLE, NO_AUDIO, INVALID }

    private static final int OGG_HEADER_BYTES = 27;
    private static final int MOOV = 0x6D6F6F76, TRAK = 0x7472616B, MDIA = 0x6D646961, MINF = 0x6D696E66,
            STBL = 0x7374626C, STSZ = 0x7374737A, STZ2 = 0x73747A32, MDAT = 0x6D646174;

    private RecordingMedia() {}

    /** Checks a final recording file. Unsupported extensions throw IllegalArgumentException. */
    public static Verdict check(File file) throws IOException {
        String name = file.getName();
        if (name.endsWith(".m4a")) return checkMp4(file);
        if (name.endsWith(".opus")) return checkOgg(file);
        throw new IllegalArgumentException("Unsupported recording extension");
    }

    /** What a box walk found: tracks, their indexed samples and the audio payload size. */
    private static final class Mp4 { boolean moov; int tracks; long samples, mdatBytes; }

    /** Walks the MPEG-4 boxes down to the sample tables. Any truncated or oversized box is INVALID. */
    public static Verdict checkMp4(File file) throws IOException {
        long length = file.length();
        if (length == 0) return Verdict.NO_AUDIO;
        Mp4 found = new Mp4();
        try (RandomAccessFile in = new RandomAccessFile(file, "r")) {
            if (!walk(in, 0, length, found)) return Verdict.INVALID;
        }
        if (found.samples > 0 && found.mdatBytes > 0) return Verdict.PLAYABLE;
        if (found.moov && found.tracks > 0 && found.samples == 0 && found.mdatBytes == 0) return Verdict.NO_AUDIO;
        return Verdict.INVALID;
    }

    private static boolean walk(RandomAccessFile in, long start, long end, Mp4 found) throws IOException {
        long position = start;
        while (position < end) {
            if (position + 8 > end) return false;
            in.seek(position);
            long size = in.readInt() & 0xFFFFFFFFL;
            int type = in.readInt();
            long header = 8;
            if (size == 1) {
                if (position + 16 > end) return false;
                size = in.readLong();
                header = 16;
            } else if (size == 0) {
                size = end - position;
            }
            if (size < header || size > end - position) return false;
            long body = position + header;
            if (type == MOOV) found.moov = true;
            if (type == TRAK) found.tracks++;
            if (type == MDAT) found.mdatBytes += size - header;
            if (type == MOOV || type == TRAK || type == MDIA || type == MINF || type == STBL) {
                if (!walk(in, body, position + size, found)) return false;
            } else if (type == STSZ || type == STZ2) {
                // Both start with version and flags, then 4 bytes, then the sample count.
                if (size - header < 12) return false;
                in.seek(body + 8);
                found.samples += in.readInt() & 0xFFFFFFFFL;
            }
            position += size;
        }
        return true;
    }

    /**
     * Walks complete Ogg pages and rebuilds packets from the lacing values. The first two packets
     * must be OpusHead and OpusTags; every later non-empty packet is audio. A file is NO_AUDIO only
     * when complete pages cover every byte and no audio packet, finished or not, exists.
     */
    public static Verdict checkOgg(File file) throws IOException {
        long length = file.length();
        if (length == 0) return Verdict.NO_AUDIO;
        long position = 0;
        int packets = 0;
        long audio = 0;
        long open = 0;
        byte[] start = new byte[8];
        int startBytes = 0;
        byte[] header = new byte[OGG_HEADER_BYTES];
        byte[] lacing = new byte[255];
        byte[] body = new byte[255 * 255];
        try (InputStream in = new BufferedInputStream(new FileInputStream(file), 1 << 16)) {
            while (position + OGG_HEADER_BYTES <= length) {
                if (!readFully(in, header, OGG_HEADER_BYTES)) break;
                if (header[0] != 'O' || header[1] != 'g' || header[2] != 'g' || header[3] != 'S') break;
                int segments = header[26] & 0xFF;
                if (!readFully(in, lacing, segments)) break;
                int bodyBytes = 0;
                for (int i = 0; i < segments; i++) bodyBytes += lacing[i] & 0xFF;
                if (!readFully(in, body, bodyBytes)) break;
                int offset = 0;
                for (int i = 0; i < segments; i++) {
                    int lace = lacing[i] & 0xFF;
                    if (packets < 2) {
                        int copy = Math.min(lace, start.length - startBytes);
                        System.arraycopy(body, offset, start, startBytes, copy);
                        startBytes += copy;
                    }
                    open += lace;
                    offset += lace;
                    if (lace == 255) continue;
                    if (packets < 2) {
                        String expected = packets == 0 ? "OpusHead" : "OpusTags";
                        if (startBytes < 8 || !expected.equals(new String(start, 0, 8, StandardCharsets.US_ASCII))) {
                            return Verdict.INVALID;
                        }
                    } else if (open > 0) {
                        audio++;
                    }
                    packets++;
                    open = 0;
                    startBytes = 0;
                }
                position += OGG_HEADER_BYTES + segments + bodyBytes;
            }
        }
        if (audio > 0) return Verdict.PLAYABLE;
        // Only packets after the two headers carry audio; an unfinished one still holds audio bytes.
        boolean noAudioBytes = packets < 2 || open == 0;
        return position == length && position > 0 && noAudioBytes ? Verdict.NO_AUDIO : Verdict.INVALID;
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
}
