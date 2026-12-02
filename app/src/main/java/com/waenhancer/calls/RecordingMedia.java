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
 * <p>MPEG-4: box sizes must nest exactly. Every track needs {@code mdia} with {@code hdlr} and
 * {@code minf/stbl}, and the sample table needs {@code stsd}, {@code stsz} or {@code stz2},
 * {@code stsc} and {@code stco} or {@code co64}. Walking the chunks through {@code stsc} must use
 * every sample exactly once, and each sample's bytes must lie inside one {@code mdat} payload. All
 * tracks together may not index more bytes than {@code mdat} holds; overlap is not checked. The
 * parser descends only the fixed path {@code moov/trak/mdia/minf/stbl}, so nesting depth is
 * bounded. Sizes that overflow, and more boxes per level, {@code mdat} boxes or samples than any
 * recording has, are INVALID.
 *
 * <p>Ogg Opus: pages must carry valid CRCs and a single stream in sequence. The first packet must
 * be an OpusHead that follows RFC 7845 section 5.1 and ends on the first page, the second an
 * OpusTags whose lengths fit inside it (section 5.2), and one complete non-empty packet must
 * follow.
 */
public final class RecordingMedia {
    /**
     * PLAYABLE: a container that checks out and holds at least one complete audio sample or packet.
     * It is a structural verdict; no audio is decoded.
     * NO_AUDIO: zero bytes, or a file of at most {@link #NO_AUDIO_MAX_BYTES} whose container checks
     * out and holds no sample or packet at all; safe to delete.
     * INVALID: anything else, including files we cannot judge; kept on disk, never deleted.
     */
    public enum Verdict { PLAYABLE, NO_AUDIO, INVALID }

    /** A file proven empty is headers and padding only; anything larger is kept. */
    static final long NO_AUDIO_MAX_BYTES = 64 * 1024;
    private static final int MOOV = 0x6D6F6F76, TRAK = 0x7472616B, MDIA = 0x6D646961, MINF = 0x6D696E66,
            STBL = 0x7374626C, HDLR = 0x68646C72, STSD = 0x73747364, STSZ = 0x7374737A, STZ2 = 0x73747A32,
            STSC = 0x73747363, STCO = 0x7374636F, CO64 = 0x636F3634, MDAT = 0x6D646174, SOUN = 0x736F756E,
            FTYP = 0x66747970, FREE = 0x66726565, SKIP = 0x736B6970;
    private static final int OGG_HEADER_BYTES = 27, MAX_BOXES = 1024, MAX_MDAT = 16;
    /** Samples per file, over all tracks: about 25 hours of 48 kHz AAC. Bounds the table walk. */
    static final long MAX_SAMPLES = 1 << 22;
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
        long samples, sampleBytes;
    }

    /**
     * Walks the MPEG-4 boxes down to the sample tables. Anything incomplete or incoherent is
     * INVALID. NO_AUDIO needs a file of at most {@link #NO_AUDIO_MAX_BYTES}, only ftyp, moov,
     * free or skip and an empty mdat at top level, no mdat directly inside moov, at least one track, and
     * every track complete with zero samples and zero chunks.
     */
    public static Verdict checkMp4(File file) throws IOException {
        long length = file.length();
        if (length == 0) return Verdict.NO_AUDIO;
        try (RandomAccessFile in = new RandomAccessFile(file, "r")) {
            List<Box> top = children(in, 0, length);
            if (top == null) return Verdict.INVALID;
            List<long[]> mdat = new ArrayList<>();
            long mdatBytes = 0;
            Box moov = null;
            // A box an empty recording never has: its bytes are not proven empty.
            boolean extra = false;
            for (Box box : top) {
                if (box.type == MDAT) {
                    if (mdat.size() == MAX_MDAT) return Verdict.INVALID;
                    mdat.add(new long[]{box.body, box.end});
                    mdatBytes = Math.addExact(mdatBytes, box.end - box.body);
                } else if (box.type == MOOV) {
                    if (moov != null) return Verdict.INVALID;
                    moov = box;
                } else if (box.type != FTYP && box.type != FREE && box.type != SKIP) {
                    extra = true;
                }
            }
            if (moov == null) return Verdict.INVALID;
            List<Box> traks = children(in, moov.body, moov.end);
            if (traks == null) return Verdict.INVALID;
            int tracks = 0;
            long samples = 0, indexedBytes = 0;
            boolean audio = false;
            for (Box trak : traks) {
                if (trak.type == MDAT) extra = true;
                if (trak.type != TRAK) continue;
                tracks++;
                Track track = readTrack(in, trak, mdat, MAX_SAMPLES - samples);
                if (track == null) return Verdict.INVALID;
                samples += track.samples;
                indexedBytes = Math.addExact(indexedBytes, track.sampleBytes);
                if (track.handler == SOUN && track.samples > 0 && track.sampleBytes > 0) audio = true;
            }
            // All tracks together may not index more bytes than mdat holds.
            if (indexedBytes > mdatBytes) return Verdict.INVALID;
            if (audio) return Verdict.PLAYABLE;
            boolean empty = !extra && length <= NO_AUDIO_MAX_BYTES && tracks > 0 && samples == 0 && mdatBytes == 0;
            return empty ? Verdict.NO_AUDIO : Verdict.INVALID;
        } catch (ArithmeticException overflow) {
            return Verdict.INVALID;
        }
    }

    /**
     * Reads trak/mdia/{hdlr, minf/stbl/{stsd, stsz|stz2, stsc, stco|co64}} and walks the samples;
     * null when a box there is missing or incoherent, or the track has more than {@code budget}
     * samples.
     */
    private static Track readTrack(RandomAccessFile in, Box trak, List<long[]> mdat, long budget) throws IOException {
        Track track = new Track();
        Box mdia = only(in, trak, MDIA);
        if (mdia == null) return null;
        List<Box> inside = children(in, mdia.body, mdia.end);
        if (inside == null) return null;
        Box hdlr = null, minf = null;
        for (Box box : inside) {
            if (box.type == HDLR && hdlr == null) hdlr = box;
            else if (box.type == MINF && minf == null) minf = box;
        }
        if (hdlr == null || minf == null || hdlr.end - hdlr.body < 12) return null;
        in.seek(hdlr.body + 8);
        track.handler = in.readInt();
        Box stbl = only(in, minf, STBL);
        if (stbl == null) return null;
        List<Box> table = children(in, stbl.body, stbl.end);
        if (table == null) return null;
        Box stsd = null, sizes = null, stsc = null, offsets = null;
        for (Box box : table) {
            if (box.type == STSD) {
                if (stsd != null) return null;
                stsd = box;
            } else if (box.type == STSZ || box.type == STZ2) {
                if (sizes != null) return null;
                sizes = box;
            } else if (box.type == STSC) {
                if (stsc != null) return null;
                stsc = box;
            } else if (box.type == STCO || box.type == CO64) {
                if (offsets != null) return null;
                offsets = box;
            }
        }
        if (stsd == null || sizes == null || stsc == null || offsets == null) return null;

        // stsd: a full-box header, an entry count, and exactly that many entry boxes.
        if (stsd.end - stsd.body < 8) return null;
        in.seek(stsd.body + 4);
        long descriptions = in.readInt() & 0xFFFFFFFFL;
        List<Box> entries = children(in, stsd.body + 8, stsd.end);
        if (descriptions == 0 || entries == null || entries.size() != descriptions) return null;

        SampleSizes sampleSizes = SampleSizes.read(in, sizes);
        if (sampleSizes == null) return null;
        track.samples = sampleSizes.count;
        if (track.samples > budget) return null;

        if (stsc.end - stsc.body < 8) return null;
        in.seek(stsc.body + 4);
        long runs = in.readInt() & 0xFFFFFFFFL;
        if (stsc.end - stsc.body != 8 + 12 * runs) return null;

        int width = offsets.type == STCO ? 4 : 8;
        if (offsets.end - offsets.body < 8) return null;
        in.seek(offsets.body + 4);
        long chunks = in.readInt() & 0xFFFFFFFFL;
        if (offsets.end - offsets.body != 8 + width * chunks) return null;

        // Walk chunk by chunk. Runs start at chunk 1, go strictly up and stay within the chunks;
        // every chunk holds at least one sample; samples run out exactly at the last chunk.
        if (runs == 0 && chunks > 0) return null;
        DataReader runReader = new DataReader(in, stsc.body + 8);
        DataReader chunkReader = new DataReader(in, offsets.body + 8);
        long sample = 0, chunk = 1, perChunk = 0;
        for (long run = 0; run <= runs; run++) {
            long next = chunks + 1, nextPerChunk = 0;
            if (run < runs) {
                next = runReader.next(4);
                nextPerChunk = runReader.next(4);
                long description = runReader.next(4);
                if (run == 0 ? next != 1 : next <= chunk) return null;
                if (next > chunks || nextPerChunk == 0 || description == 0 || description > descriptions) return null;
            }
            for (; chunk < next; chunk++) {
                long offset = chunkReader.next(width);
                long[] range = null;
                for (long[] candidate : mdat) if (offset >= candidate[0] && offset < candidate[1]) range = candidate;
                if (range == null) return null;
                for (long i = 0; i < perChunk; i++) {
                    if (sample == track.samples) return null;
                    long size = sampleSizes.next();
                    offset = Math.addExact(offset, size);
                    if (offset > range[1]) return null;
                    track.sampleBytes = Math.addExact(track.sampleBytes, size);
                    sample++;
                }
            }
            perChunk = nextPerChunk;
        }
        return sample == track.samples ? track : null;
    }

    /** stsz or stz2: the sample count and a reader over the sizes. */
    private static final class SampleSizes {
        final long count;
        private final long fixed;
        private final int bits;
        private final DataReader reader;
        private long nibbles = -1;

        private SampleSizes(long count, long fixed, int bits, DataReader reader) {
            this.count = count;
            this.fixed = fixed;
            this.bits = bits;
            this.reader = reader;
        }

        /** Null when the box's length does not match its count and field size. */
        static SampleSizes read(RandomAccessFile in, Box box) throws IOException {
            long body = box.end - box.body;
            if (body < 12) return null;
            in.seek(box.body + 4);
            if (box.type == STSZ) {
                long fixed = in.readInt() & 0xFFFFFFFFL;
                long count = in.readInt() & 0xFFFFFFFFL;
                if (body != 12 + (fixed == 0 ? 4 * count : 0)) return null;
                return new SampleSizes(count, fixed, 32, new DataReader(in, box.body + 12));
            }
            int bits = in.readInt() & 0xFF;
            long count = in.readInt() & 0xFFFFFFFFL;
            if ((bits != 4 && bits != 8 && bits != 16) || body != 12 + (count * bits + 7) / 8) return null;
            return new SampleSizes(count, 0, bits, new DataReader(in, box.body + 12));
        }

        long next() throws IOException {
            if (fixed != 0) return fixed;
            if (bits != 4) return reader.next(bits / 8);
            if (nibbles < 0) {
                nibbles = reader.next(1);
                return nibbles >>> 4;
            }
            long low = nibbles & 0x0F;
            nibbles = -1;
            return low;
        }
    }

    /** The first child of {@code parent} with {@code type}; null when absent or when the parent is incoherent. */
    private static Box only(RandomAccessFile in, Box parent, int type) throws IOException {
        List<Box> boxes = children(in, parent.body, parent.end);
        if (boxes == null) return null;
        for (Box box : boxes) if (box.type == type) return box;
        return null;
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
     * A malformed OpusHead or OpusTags is INVALID. A file is NO_AUDIO only when it has at most
     * {@link #NO_AUDIO_MAX_BYTES}, valid pages cover every byte, both header packets are complete
     * and valid, and no audio packet, finished or not, exists.
     */
    public static Verdict checkOgg(File file) throws IOException {
        long length = file.length();
        if (length == 0) return Verdict.NO_AUDIO;
        long position = 0, audio = 0, packetBytes = 0, serial = 0, sequence = 0;
        int packets = 0;
        byte[] head = new byte[OPUS_HEAD_MAX];
        OpusTags tags = new OpusTags();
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
                    if (packets == 0 && packetBytes < head.length) {
                        System.arraycopy(page, offset, head, (int) packetBytes, (int) Math.min(lace, head.length - packetBytes));
                    } else if (packets == 1) {
                        tags.feed(page, offset, lace);
                    }
                    packetBytes += lace;
                    offset += lace;
                    if (lace == 255) continue;
                    if (packets == 0) {
                        // RFC 7845 5.1: the ID header completes on the first page.
                        if (!first || !validHead(head, packetBytes)) return Verdict.INVALID;
                    } else if (packets == 1) {
                        if (!tags.valid()) return Verdict.INVALID;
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
        // Headers that never completed, a cut page, an unfinished packet or a large file: keep it.
        boolean complete = length <= NO_AUDIO_MAX_BYTES && position == length && packets >= 2 && packetBytes == 0;
        return complete ? Verdict.NO_AUDIO : Verdict.INVALID;
    }

    /** The longest OpusHead we judge: 21 bytes and a 255-entry mapping table. */
    private static final int OPUS_HEAD_MAX = 21 + 255;

    /** RFC 7845 section 5.1: magic, version, channel count and the mapping family's rules. */
    static boolean validHead(byte[] head, long length) {
        if (length < 19 || !"OpusHead".equals(new String(head, 0, 8, StandardCharsets.US_ASCII))) return false;
        int version = head[8] & 0xFF, channels = head[9] & 0xFF, family = head[18] & 0xFF;
        // Version 1, or a later minor version of major 0, which may append fields.
        if (version == 0 || version > 15 || channels == 0) return false;
        long needed = family == 0 ? 19 : 21 + channels;
        if (version == 1 ? length != needed : length < needed) return false;
        if (family == 0) return channels <= 2;
        if (family == 1 && channels > 8) return false;
        int streams = head[19] & 0xFF, coupled = head[20] & 0xFF;
        if (streams == 0 || coupled > streams || streams + coupled > 255) return false;
        for (int i = 0; i < channels; i++) {
            int index = head[21 + i] & 0xFF;
            if (index != 255 && index >= streams + coupled) return false;
        }
        return true;
    }

    /**
     * RFC 7845 section 5.2, read as the bytes arrive so tags of any size cost no memory: the
     * magic, a vendor string and a comment list whose lengths all fit inside the packet. Bytes
     * after the last comment are allowed.
     */
    static final class OpusTags {
        private static final byte[] MAGIC = "OpusTags".getBytes(StandardCharsets.US_ASCII);
        private long position, fieldAt = 8, value, comments = -1;
        private int fieldBytes;
        private boolean magic = true, vendorRead, done;

        void feed(byte[] bytes, int offset, int count) {
            for (int i = 0; i < count; i++, position++) {
                if (position < 8) {
                    magic &= bytes[offset + i] == MAGIC[(int) position];
                    continue;
                }
                if (done || position < fieldAt) continue;
                value |= (bytes[offset + i] & 0xFFL) << (8 * fieldBytes);
                if (++fieldBytes < 4) continue;
                // One 32-bit little-endian field is complete: a length or the comment count.
                long next = position + 1;
                if (!vendorRead) {
                    vendorRead = true;
                    fieldAt = next + value;
                } else if (comments < 0) {
                    comments = value;
                    fieldAt = next;
                    done = comments == 0;
                } else {
                    fieldAt = next + value;
                    done = --comments == 0;
                }
                value = 0;
                fieldBytes = 0;
            }
        }

        /** True when the packet so far is a complete header. */
        boolean valid() {
            return magic && position >= 8 && done && position >= fieldAt;
        }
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
