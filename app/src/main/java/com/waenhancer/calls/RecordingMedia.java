package com.waenhancer.calls;

import java.io.BufferedInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * Checks whether a call recording holds audio, without Android media classes. It reads container
 * structure only and does not decode audio. Only a file proven to hold no audio may be deleted.
 *
 * <p>MPEG-4: box sizes must nest exactly, and an audio track ({@code hdlr} type {@code soun})
 * needs at least one sample, a sample table whose sizes fit inside {@code mdat} and chunk
 * offsets inside {@code mdat}. The parser descends only the fixed path
 * {@code moov/trak/mdia/minf/stbl}, so nesting depth is bounded. Sizes that overflow, and more
 * boxes per level or {@code mdat} boxes than any recording has, are INVALID.
 *
 * <p>Ogg Opus: pages must carry valid CRCs and a single stream in sequence, the first two
 * packets must be OpusHead and OpusTags, and one complete non-empty packet must follow.
 */
public final class RecordingMedia {
    /**
     * PLAYABLE: at least one complete audio sample or packet in a container that checks out.
     * NO_AUDIO: zero bytes, or a complete container that provably holds no audio; safe to delete.
     * INVALID: anything else, including files we cannot judge; kept on disk, never deleted.
     */
    public enum Verdict { PLAYABLE, NO_AUDIO, INVALID }

    private static final int MOOV = 0x6D6F6F76, TRAK = 0x7472616B, MDIA = 0x6D646961, MINF = 0x6D696E66,
            STBL = 0x7374626C, HDLR = 0x68646C72, STSZ = 0x7374737A, STCO = 0x7374636F, CO64 = 0x636F3634,
            MDAT = 0x6D646174, SOUN = 0x736F756E;
    private static final int OGG_HEADER_BYTES = 27, MAX_BOXES = 1024, MAX_MDAT = 16;
    private static final int[] CRC = new int[256];

    static {
        for (int i = 0; i < 256; i++) {
            int r = i << 24;
            for (int bit = 0; bit < 8; bit++) r = (r & 0x80000000) != 0 ? (r << 1) ^ 0x04C11DB7 : r << 1;
            CRC[i] = r;
        }
    }

    private RecordingMedia() {}

    /** Checks a final recording file. Unsupported extensions throw IllegalArgumentException. */
    public static Verdict check(File file) throws IOException {
        String name = file.getName();
        if (name.endsWith(".m4a")) return checkMp4(file);
        if (name.endsWith(".opus")) return checkOgg(file);
        throw new IllegalArgumentException("Unsupported recording extension");
    }

    /** One box: where its body starts and ends, and its type. */
    private static final class Box {
        final int type;
        final long body, end;

        Box(int type, long body, long end) {
            this.type = type;
            this.body = body;
            this.end = end;
        }
    }

    /**
     * The boxes that exactly fill {@code [start, end)}, or null when a box is truncated or
     * overflows its parent, or there are more than {@link #MAX_BOXES}.
     */
    private static List<Box> children(RandomAccessFile in, long start, long end) throws IOException {
        List<Box> boxes = new ArrayList<>();
        long position = start;
        while (position < end) {
            if (end - position < 8) return null;
            in.seek(position);
            long size = in.readInt() & 0xFFFFFFFFL;
            int type = in.readInt();
            long header = 8;
            if (size == 1) {
                if (end - position < 16) return null;
                size = in.readLong();
                header = 16;
            } else if (size == 0) {
                size = end - position;
            }
            if (size < header || size > end - position || boxes.size() == MAX_BOXES) return null;
            boxes.add(new Box(type, position + header, position + size));
            position += size;
        }
        return boxes;
    }

    /** What one track's sample table proves. */
    private static final class Track {
        int handler;
        long samples = -1, sampleBytes, chunks = -1;
        boolean chunksInMdat = true;
    }

    /** Walks the MPEG-4 boxes down to the sample tables. Anything incoherent is INVALID. */
    public static Verdict checkMp4(File file) throws IOException {
        long length = file.length();
        if (length == 0) return Verdict.NO_AUDIO;
        try (RandomAccessFile in = new RandomAccessFile(file, "r")) {
            List<Box> top = children(in, 0, length);
            if (top == null) return Verdict.INVALID;
            List<long[]> mdat = new ArrayList<>();
            long mdatBytes = 0;
            Box moov = null;
            for (Box box : top) {
                if (box.type == MDAT) {
                    if (mdat.size() == MAX_MDAT) return Verdict.INVALID;
                    mdat.add(new long[]{box.body, box.end});
                    mdatBytes = Math.addExact(mdatBytes, box.end - box.body);
                } else if (box.type == MOOV) {
                    if (moov != null) return Verdict.INVALID;
                    moov = box;
                }
            }
            if (moov == null) return Verdict.INVALID;
            List<Box> traks = children(in, moov.body, moov.end);
            if (traks == null) return Verdict.INVALID;
            int tracks = 0;
            long audioBytes = 0, indexed = 0;
            boolean audio = false;
            for (Box trak : traks) {
                if (trak.type != TRAK) continue;
                tracks++;
                Track track = readTrack(in, trak, mdat);
                if (track == null) return Verdict.INVALID;
                indexed += Math.max(0, track.samples);
                if (track.handler == SOUN && track.samples > 0 && track.sampleBytes > 0
                        && track.chunks > 0 && track.chunksInMdat) {
                    audio = true;
                    audioBytes = Math.addExact(audioBytes, track.sampleBytes);
                }
            }
            if (audio) return audioBytes <= mdatBytes ? Verdict.PLAYABLE : Verdict.INVALID;
            return tracks > 0 && indexed == 0 && mdatBytes == 0 ? Verdict.NO_AUDIO : Verdict.INVALID;
        } catch (ArithmeticException overflow) {
            return Verdict.INVALID;
        }
    }

    /** Reads trak/mdia/{hdlr, minf/stbl/{stsz, stco|co64}}; null when a box there is incoherent. */
    private static Track readTrack(RandomAccessFile in, Box trak, List<long[]> mdat) throws IOException {
        Track track = new Track();
        Box mdia = only(in, trak, MDIA);
        if (mdia == BROKEN) return null;
        if (mdia == null) return track;
        List<Box> inside = children(in, mdia.body, mdia.end);
        if (inside == null) return null;
        Box minf = null;
        for (Box box : inside) {
            if (box.type == HDLR) {
                if (box.end - box.body < 12) return null;
                in.seek(box.body + 8);
                track.handler = in.readInt();
            } else if (box.type == MINF) {
                minf = box;
            }
        }
        Box stbl = minf == null ? null : only(in, minf, STBL);
        if (stbl == BROKEN) return null;
        if (stbl == null) return track;
        List<Box> table = children(in, stbl.body, stbl.end);
        if (table == null) return null;
        for (Box box : table) {
            long body = box.end - box.body;
            if (box.type == STSZ) {
                if (track.samples >= 0 || body < 12) return null;
                in.seek(box.body + 4);
                long size = in.readInt() & 0xFFFFFFFFL;
                track.samples = in.readInt() & 0xFFFFFFFFL;
                if (body != 12 + (size == 0 ? 4 * track.samples : 0)) return null;
                track.sampleBytes = size != 0 ? Math.multiplyExact(size, track.samples) : sum(in, box.body + 12, track.samples);
            } else if (box.type == STCO || box.type == CO64) {
                int width = box.type == STCO ? 4 : 8;
                if (track.chunks >= 0 || body < 8) return null;
                in.seek(box.body + 4);
                track.chunks = in.readInt() & 0xFFFFFFFFL;
                if (body != 8 + width * track.chunks) return null;
                track.chunksInMdat = offsetsInside(in, box.body + 8, track.chunks, width, mdat);
            }
        }
        return track;
    }

    /** Marks a parent whose body is incoherent, as opposed to a child that is absent. */
    private static final Box BROKEN = new Box(0, 0, 0);

    /** The first child of {@code parent} with {@code type}; null when absent, BROKEN when incoherent. */
    private static Box only(RandomAccessFile in, Box parent, int type) throws IOException {
        List<Box> boxes = children(in, parent.body, parent.end);
        if (boxes == null) return BROKEN;
        for (Box box : boxes) if (box.type == type) return box;
        return null;
    }

    private static long sum(RandomAccessFile in, long position, long count) throws IOException {
        long total = 0;
        DataReader reader = new DataReader(in, position);
        for (long i = 0; i < count; i++) total = Math.addExact(total, reader.next(4));
        return total;
    }

    private static boolean offsetsInside(RandomAccessFile in, long position, long count, int width,
                                         List<long[]> mdat) throws IOException {
        DataReader reader = new DataReader(in, position);
        for (long i = 0; i < count; i++) {
            long offset = reader.next(width);
            boolean inside = false;
            for (long[] range : mdat) inside |= offset >= range[0] && offset < range[1];
            if (!inside) return false;
        }
        return true;
    }

    /** Reads big-endian unsigned values in 64 KiB blocks. */
    private static final class DataReader {
        private final RandomAccessFile in;
        private final byte[] buffer = new byte[1 << 16];
        private long position;
        private int offset, limit;

        DataReader(RandomAccessFile in, long position) {
            this.in = in;
            this.position = position;
        }

        long next(int width) throws IOException {
            long value = 0;
            for (int i = 0; i < width; i++) {
                if (offset == limit) {
                    in.seek(position);
                    limit = in.read(buffer);
                    if (limit <= 0) throw new IOException("Unexpected end of table");
                    position += limit;
                    offset = 0;
                }
                value = (value << 8) | (buffer[offset++] & 0xFF);
            }
            return value;
        }
    }

    /**
     * Walks Ogg pages in order and rebuilds packets from the lacing values. Scanning stops at the
     * first page that is cut off, has a bad CRC or breaks the stream; audio before it still counts.
     * A file is NO_AUDIO only when valid pages cover every byte, both header packets are complete
     * and no audio packet, finished or not, exists.
     */
    public static Verdict checkOgg(File file) throws IOException {
        long length = file.length();
        if (length == 0) return Verdict.NO_AUDIO;
        long position = 0, audio = 0, packetBytes = 0, serial = 0, sequence = 0;
        int packets = 0;
        byte[] head = new byte[8];
        byte[] page = new byte[OGG_HEADER_BYTES + 255 + 255 * 255];
        try (InputStream in = new BufferedInputStream(new FileInputStream(file), 1 << 16)) {
            while (readFully(in, page, 0, OGG_HEADER_BYTES)) {
                if (page[0] != 'O' || page[1] != 'g' || page[2] != 'g' || page[3] != 'S' || page[4] != 0) break;
                int flags = page[5] & 0xFF, segments = page[26] & 0xFF;
                if (!readFully(in, page, OGG_HEADER_BYTES, segments)) break;
                int bodyBytes = 0;
                for (int i = 0; i < segments; i++) bodyBytes += page[OGG_HEADER_BYTES + i] & 0xFF;
                int pageBytes = OGG_HEADER_BYTES + segments + bodyBytes;
                if (!readFully(in, page, OGG_HEADER_BYTES + segments, bodyBytes)) break;
                if (le32(page, 22) != crc(page, pageBytes)) break;
                boolean first = position == 0;
                long pageSerial = le32(page, 14), pageSequence = le32(page, 18);
                if (first != ((flags & 0x02) != 0)) break;
                if (!first && (pageSerial != serial || pageSequence != sequence + 1)) break;
                // A page continues a packet exactly when the page before left one open.
                if (((flags & 0x01) != 0) != (packetBytes > 0)) break;
                serial = pageSerial;
                sequence = pageSequence;
                int offset = OGG_HEADER_BYTES + segments;
                for (int i = 0; i < segments; i++) {
                    int lace = page[OGG_HEADER_BYTES + i] & 0xFF;
                    if (packetBytes < head.length) {
                        int copy = (int) Math.min(lace, head.length - packetBytes);
                        System.arraycopy(page, offset, head, (int) packetBytes, copy);
                    }
                    packetBytes += lace;
                    offset += lace;
                    if (lace == 255) continue;
                    if (packets < 2) {
                        String expected = packets == 0 ? "OpusHead" : "OpusTags";
                        boolean valid = packetBytes >= (packets == 0 ? 19 : 16)
                                && expected.equals(new String(head, StandardCharsets.US_ASCII));
                        if (!valid) return Verdict.INVALID;
                    } else if (packetBytes > 0) {
                        audio++;
                    }
                    packets++;
                    packetBytes = 0;
                }
                position += pageBytes;
            }
        }
        if (audio > 0) return Verdict.PLAYABLE;
        // Headers that never completed, a cut page or an unfinished packet: keep the file.
        boolean complete = position == length && packets >= 2 && packetBytes == 0;
        return complete ? Verdict.NO_AUDIO : Verdict.INVALID;
    }

    /** The Ogg page CRC: polynomial 0x04C11DB7, no reflection, CRC field read as zero. */
    static long crc(byte[] page, int length) {
        int crc = 0;
        for (int i = 0; i < length; i++) {
            int value = i >= 22 && i < 26 ? 0 : page[i] & 0xFF;
            crc = (crc << 8) ^ CRC[((crc >>> 24) ^ value) & 0xFF];
        }
        return crc & 0xFFFFFFFFL;
    }

    private static long le32(byte[] bytes, int offset) {
        return (bytes[offset] & 0xFFL) | (bytes[offset + 1] & 0xFFL) << 8
                | (bytes[offset + 2] & 0xFFL) << 16 | (bytes[offset + 3] & 0xFFL) << 24;
    }

    private static boolean readFully(InputStream in, byte[] buffer, int offset, int count) throws IOException {
        int done = 0;
        while (done < count) {
            int read = in.read(buffer, offset + done, count - done);
            if (read < 0) return false;
            done += read;
        }
        return true;
    }
}
