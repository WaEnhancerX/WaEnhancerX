package com.waenhancer.calls;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Arrays;
import static com.waenhancer.calls.RecordingMedia.Verdict.*;

/**
 * Production RecordingMedia on synthetic MPEG-4 and Ogg Opus byte layouts, including the
 * reviewer's counterexamples. Builders are shared with the crash-safety fixture.
 */
public final class RecordingMediaChecks {
    private static int checks;
    private static File folder;

    private static void check(boolean value, String message) {
        checks++;
        if (!value) throw new AssertionError(message);
    }

    // --- MPEG-4 ---------------------------------------------------------------------------
    static byte[] concat(byte[]... parts) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        for (byte[] part : parts) out.write(part, 0, part.length);
        return out.toByteArray();
    }

    static byte[] ints(long... values) {
        byte[] out = new byte[4 * values.length];
        for (int i = 0; i < values.length; i++) for (int b = 0; b < 4; b++) out[4 * i + b] = (byte) (values[i] >>> (24 - 8 * b));
        return out;
    }

    static byte[] box(String type, byte[]... body) {
        byte[] content = concat(body);
        return concat(ints(8 + content.length), type.getBytes(StandardCharsets.US_ASCII), content);
    }

    /** A track whose samples have {@code sizes} and whose chunks start at {@code offsets}, samples split evenly over the chunks. */
    static byte[] trak(String handler, long[] sizes, long... offsets) {
        byte[] stsc = offsets.length == 0 ? stsc() : stsc(1, sizes.length / offsets.length, 1);
        return track(handler, stsd(), stsz(sizes), stsc, stco(offsets));
    }

    /** A track with {@code handler} whose sample table holds exactly {@code tables}. */
    static byte[] track(String handler, byte[]... tables) {
        return box("trak", box("tkhd", new byte[84]), box("mdia", box("mdhd", new byte[24]), hdlr(handler), box("minf", box("stbl", tables))));
    }

    /** One sample description: an empty AAC entry. */
    static byte[] stsd() {
        return box("stsd", ints(0, 1), box("mp4a", new byte[28]));
    }

    /** Sample-to-chunk runs, three values each: first chunk, samples per chunk, description index. */
    static byte[] stsc(long... runs) {
        long[] values = new long[2 + runs.length];
        values[1] = runs.length / 3;
        System.arraycopy(runs, 0, values, 2, runs.length);
        return box("stsc", ints(values));
    }

    static byte[] stsz(long[] sizes) {
        long[] values = new long[3 + sizes.length];
        values[2] = sizes.length;
        System.arraycopy(sizes, 0, values, 3, sizes.length);
        return box("stsz", ints(values));
    }

    static byte[] stco(long... offsets) {
        long[] values = new long[2 + offsets.length];
        values[1] = offsets.length;
        System.arraycopy(offsets, 0, values, 2, offsets.length);
        return box("stco", ints(values));
    }

    static byte[] hdlr(String handler) {
        return box("hdlr", ints(0, 0), handler.getBytes(StandardCharsets.US_ASCII), new byte[13]);
    }

    /** The mdat payload starts here: after a 16-byte ftyp and the 8-byte mdat header. */
    static final long MDAT_START = 24;

    static byte[] mp4(byte[] payload, byte[]... traks) {
        return concat(box("ftyp", "M4A \0\0\0\0".getBytes(StandardCharsets.US_ASCII)), box("mdat", payload), box("moov", concat(box("mvhd", new byte[100]), concat(traks))));
    }

    /** The layout MediaRecorder writes in stop(): one audio track of {@code samples} 100-byte samples. */
    static byte[] m4a(int samples) {
        long[] sizes = new long[samples];
        Arrays.fill(sizes, 100);
        return samples == 0 ? mp4(new byte[0], trak("soun", sizes)) : mp4(new byte[100 * samples], trak("soun", sizes, MDAT_START));
    }

    /** What a killed media server leaves: ftyp and mdat, no moov. */
    static byte[] m4aCut() {
        return concat(box("ftyp", new byte[8]), box("mdat", new byte[400]));
    }

    // --- Ogg Opus -------------------------------------------------------------------------
    /** A bitwise Ogg CRC, written independently of the table-driven production one. */
    static long crc(byte[] page) {
        long crc = 0;
        for (byte value : page) {
            crc ^= (value & 0xFFL) << 24;
            for (int bit = 0; bit < 8; bit++) crc = ((crc & 0x80000000L) != 0 ? (crc << 1) ^ 0x04C11DB7L : crc << 1) & 0xFFFFFFFFL;
        }
        return crc;
    }

    /** One page; {@code lacing} lists the segment sizes of {@code body}. The CRC is filled in. */
    static byte[] page(int flags, long granule, int sequence, int[] lacing, byte[] body) {
        byte[] out = new byte[27 + lacing.length + body.length];
        out[0] = 'O'; out[1] = 'g'; out[2] = 'g'; out[3] = 'S';
        out[5] = (byte) flags;
        for (int i = 0; i < 8; i++) out[6 + i] = (byte) (granule >>> (8 * i));
        out[14] = 0x2A;
        for (int i = 0; i < 4; i++) out[18 + i] = (byte) (sequence >>> (8 * i));
        out[26] = (byte) lacing.length;
        for (int i = 0; i < lacing.length; i++) out[27 + i] = (byte) lacing[i];
        System.arraycopy(body, 0, out, 27 + lacing.length, body.length);
        long crc = crc(out);
        for (int i = 0; i < 4; i++) out[22 + i] = (byte) (crc >>> (8 * i));
        return out;
    }

    static byte[] packetPage(int flags, long granule, int sequence, byte[] packet) {
        int[] lacing = new int[packet.length / 255 + 1];
        Arrays.fill(lacing, 255);
        lacing[lacing.length - 1] = packet.length % 255;
        return page(flags, granule, sequence, lacing, packet);
    }

    static final byte[] OPUS_HEAD = concat("OpusHead".getBytes(StandardCharsets.US_ASCII), new byte[]{1, 1, 0, 0, (byte) 0x80, (byte) 0xBB, 0, 0, 0, 0, 0});
    static final byte[] OPUS_TAGS = concat("OpusTags".getBytes(StandardCharsets.US_ASCII), new byte[8]);

    /** OpusHead and OpusTags, then {@code audioPages} pages of one 40-byte packet each. */
    static byte[] opus(int audioPages) {
        return opus(OPUS_HEAD, OPUS_TAGS, audioPages);
    }

    static byte[] opus(byte[] head, byte[] tags, int audioPages) {
        byte[] out = concat(packetPage(2, 0, 0, head), packetPage(0, 0, 1, tags));
        for (int i = 1; i <= audioPages; i++) out = concat(out, packetPage(0, 960L * i, 1 + i, new byte[40]));
        return out;
    }

    /** An OpusHead with {@code fields} after the magic: version, channels, pre-skip, rate, gain, family, table. */
    static byte[] opusHead(int... fields) {
        byte[] out = new byte[fields.length];
        for (int i = 0; i < fields.length; i++) out[i] = (byte) fields[i];
        return concat("OpusHead".getBytes(StandardCharsets.US_ASCII), out);
    }

    /** Little-endian 32-bit values, as OpusTags stores lengths. */
    static byte[] le(long... values) {
        byte[] out = new byte[4 * values.length];
        for (int i = 0; i < values.length; i++) for (int b = 0; b < 4; b++) out[4 * i + b] = (byte) (values[i] >>> (8 * b));
        return out;
    }

    private static RecordingMedia.Verdict media(String name, byte[] bytes) throws Exception {
        File file = new File(folder, name);
        Files.write(file.toPath(), bytes);
        return RecordingMedia.check(file);
    }

    private static void mp4Checks() throws Exception {
        long[] one = {100};
        check(media("ok.m4a", m4a(1)) == PLAYABLE, "one audio sample inside mdat is playable");
        check(media("video.m4a", mp4(new byte[100], trak("vide", one, MDAT_START))) == INVALID,
                "a video-only MP4 has no audio; it is kept, not playable");
        check(media("both.m4a", mp4(new byte[200], trak("vide", one, MDAT_START), trak("soun", one, MDAT_START + 100))) == PLAYABLE,
                "an MP4 with an audio track next to video is playable");
        check(media("toolarge.m4a", mp4(new byte[100], trak("soun", new long[]{100, 100}, MDAT_START))) == INVALID,
                "sample sizes larger than mdat are incoherent");
        check(media("outside.m4a", mp4(new byte[100], trak("soun", one, 4))) == INVALID,
                "a chunk offset outside mdat is incoherent");
        byte[] counted = mp4(new byte[100], trak("soun", one, MDAT_START));
        byte[] stsz = "stsz".getBytes(StandardCharsets.US_ASCII);
        int at = indexOf(counted, stsz) + 12;
        counted[at + 3] = 5;
        check(media("count.m4a", counted) == INVALID, "a sample count larger than its table is incoherent");
        byte[] fixed = mp4(new byte[100], trak("soun", one, MDAT_START));
        fixed[indexOf(fixed, stsz) + 11] = 100;
        check(media("fixed.m4a", fixed) == INVALID, "a fixed sample size with a size table is incoherent");
        byte[] overflow = m4a(1);
        int trak = indexOf(overflow, "trak".getBytes(StandardCharsets.US_ASCII)) - 4;
        overflow[trak + 2] = 0x10;
        check(media("overflow.m4a", overflow) == INVALID, "a child box larger than its parent is incoherent");
        check(media("cut.m4a", m4aCut()) == INVALID, "no moov: kept");
        check(media("empty-moov.m4a", concat(m4aCut(), box("moov"))) == INVALID, "an empty moov proves nothing");
        check(media("zero.m4a", m4a(0)) == NO_AUDIO, "a complete file without samples or mdat bytes has no audio");
        check(media("unindexed.m4a", concat(m4aCut(), box("moov", trak("soun", new long[0])))) == INVALID,
                "mdat bytes that no table indexes are kept");
        byte[] whole = m4a(1);
        check(media("short.m4a", Arrays.copyOf(whole, whole.length - 1)) == INVALID, "a truncated box is incoherent");
        check(media("twice.m4a", concat(m4a(1), box("moov", trak("soun", one, MDAT_START)))) == INVALID, "two moov boxes are incoherent");
        check(media("zero-bytes.m4a", new byte[0]) == NO_AUDIO, "zero bytes hold no audio");
        // 200,000 nested moov boxes: the old recursive walk threw StackOverflowError.
        int depth = 200_000;
        byte[] deep = new byte[8 * depth];
        for (int i = 0; i < depth; i++) {
            System.arraycopy(ints(8L * (depth - i)), 0, deep, 8 * i, 4);
            System.arraycopy("moov".getBytes(StandardCharsets.US_ASCII), 0, deep, 8 * i + 4, 4);
        }
        check(media("deep.m4a", deep) == INVALID, "deep nesting is parsed without recursion and kept");
        // Two tracks of 0xFFFFFFFF * 0x7FFFFFFF bytes: their sum wrapped below the mdat size. Now over the work cap too.
        byte[] huge = track("soun", stsd(), box("stsz", ints(0, 0xFFFFFFFFL, 0x7FFFFFFFL)), stsc(1, 0x7FFFFFFFL, 1), stco(MDAT_START));
        check(media("sum.m4a", mp4(new byte[100], huge, huge)) == INVALID, "sample bytes that overflow are incoherent");
        check(media("badtrak.m4a", mp4(new byte[0], box("trak", ints(5, 0)))) == INVALID, "an incoherent trak is not proof of no audio");
        check(media("badminf.m4a", mp4(new byte[0], box("trak", box("mdia", hdlr("soun"), box("minf", ints(5, 0)))))) == INVALID,
                "an incoherent minf is not proof of no audio");
        byte[] boxes = m4a(1), mdats = m4a(1);
        for (int i = 0; i < 1100; i++) boxes = concat(boxes, box("free"));
        for (int i = 0; i < 20; i++) mdats = concat(mdats, box("mdat"));
        check(media("boxes.m4a", boxes) == INVALID, "more boxes than any recording has are not judged");
        check(media("mdats.m4a", mdats) == INVALID, "more mdat boxes than any recording has are not judged");
        extentChecks();
        tableChecks();
    }

    /** Review of #278, point 1: every sample's bytes, placed by stsc, stsz and the chunk offsets, lie inside one mdat. */
    private static void extentChecks() throws Exception {
        long[] two = {50, 50};
        check(media("runs.m4a", mp4(new byte[100], track("soun", stsd(), stsz(two), stsc(1, 1, 1), stco(MDAT_START, MDAT_START + 50)))) == PLAYABLE,
                "two chunks of one sample each, back to back inside mdat, are playable");
        check(media("past.m4a", mp4(new byte[100], track("soun", stsd(), stsz(two), stsc(1, 1, 1), stco(MDAT_START + 60, MDAT_START)))) == INVALID,
                "a sample whose chunk starts inside mdat but ends past it is incoherent, though the total fits");
        check(media("spans.m4a", concat(box("ftyp", "M4A \0\0\0\0".getBytes(StandardCharsets.US_ASCII)), box("mdat", new byte[50]), box("mdat", new byte[50]),
                box("moov", box("mvhd", new byte[100]), track("soun", stsd(), stsz(new long[]{60}), stsc(1, 1, 1), stco(MDAT_START))))) == INVALID,
                "a sample that runs from one mdat into the next is incoherent");
        check(media("leftover.m4a", mp4(new byte[100], track("soun", stsd(), stsz(two), stsc(1, 1, 1), stco(MDAT_START)))) == INVALID,
                "samples that no chunk holds are incoherent");
        check(media("missing.m4a", mp4(new byte[100], track("soun", stsd(), stsz(two), stsc(1, 2, 1), stco(MDAT_START, MDAT_START + 50)))) == INVALID,
                "chunks that claim more samples than the table has are incoherent");
        check(media("firstrun.m4a", mp4(new byte[100], track("soun", stsd(), stsz(two), stsc(2, 2, 1), stco(MDAT_START, MDAT_START)))) == INVALID,
                "sample-to-chunk runs must start at chunk 1");
        check(media("order.m4a", mp4(new byte[100], track("soun", stsd(), stsz(two), stsc(1, 1, 1, 1, 1, 1), stco(MDAT_START, MDAT_START + 50)))) == INVALID,
                "sample-to-chunk runs must go up");
        check(media("pastchunk.m4a", mp4(new byte[100], track("soun", stsd(), stsz(two), stsc(1, 1, 1, 3, 1, 1), stco(MDAT_START, MDAT_START + 50)))) == INVALID,
                "a run that starts after the last chunk is incoherent");
        check(media("nodesc.m4a", mp4(new byte[100], track("soun", stsd(), stsz(new long[]{100}), stsc(1, 1, 2), stco(MDAT_START)))) == INVALID,
                "a run that names a missing sample description is incoherent");
        check(media("emptyrun.m4a", mp4(new byte[100], track("soun", stsd(), stsz(new long[]{100}), stsc(1, 0, 1, 2, 1, 1), stco(MDAT_START, MDAT_START)))) == INVALID,
                "a run of empty chunks is incoherent");
        check(media("shared.m4a", mp4(new byte[100], trak("soun", new long[]{100}, MDAT_START), trak("soun", new long[]{100}, MDAT_START))) == INVALID,
                "two tracks that index more bytes than mdat holds are incoherent");
        check(media("orphan.m4a", mp4(new byte[100], trak("soun", new long[]{100}, MDAT_START), track("soun", stsd(), stsz(new long[0]), stsc(), stco(MDAT_START)))) == INVALID,
                "a chunk with no sample-to-chunk run is incoherent");
        byte[] co64 = box("co64", ints(0, 1, 0, MDAT_START));
        check(media("co64.m4a", mp4(new byte[100], track("soun", stsd(), stsz(new long[]{100}), stsc(1, 1, 1), co64))) == PLAYABLE,
                "64-bit chunk offsets work");
        // stz2 with 16-bit and 4-bit fields: sizes 60 and 40, then 9 and 6.
        check(media("stz2.m4a", mp4(new byte[100], track("soun", stsd(), box("stz2", ints(0, 16, 2), new byte[]{0, 60, 0, 40}), stsc(1, 2, 1), stco(MDAT_START)))) == PLAYABLE,
                "compact 16-bit sample sizes work");
        check(media("stz2-4.m4a", mp4(new byte[15], track("soun", stsd(), box("stz2", ints(0, 4, 2), new byte[]{(byte) 0x96}), stsc(1, 2, 1), stco(MDAT_START)))) == PLAYABLE,
                "compact 4-bit sample sizes work");
        check(media("stz2-4-past.m4a", mp4(new byte[14], track("soun", stsd(), box("stz2", ints(0, 4, 2), new byte[]{(byte) 0x96}), stsc(1, 2, 1), stco(MDAT_START)))) == INVALID,
                "4-bit sizes are read high nibble first");
        check(media("stz2-bad.m4a", mp4(new byte[100], track("soun", stsd(), box("stz2", ints(0, 24, 1), new byte[]{0, 0, 100}), stsc(1, 1, 1), stco(MDAT_START)))) == INVALID,
                "a compact field size other than 4, 8 or 16 is incoherent");
        // One past the work cap: 1-byte samples in one chunk. Within the cap the same layout is playable.
        int cap = 1 << 22;
        check(media("cap.m4a", mp4(new byte[cap], track("soun", stsd(), box("stsz", ints(0, 1, cap)), stsc(1, cap, 1), stco(MDAT_START)))) == PLAYABLE,
                "a table at the work cap is judged");
        check(media("overcap.m4a", mp4(new byte[cap + 1], track("soun", stsd(), box("stsz", ints(0, 1, cap + 1)), stsc(1, cap + 1, 1), stco(MDAT_START)))) == INVALID,
                "a table past the work cap is not judged");
    }

    /** Review of #278, point 2: a track without its full sample table is never proof of no audio. */
    private static void tableChecks() throws Exception {
        byte[] none = new byte[0];
        byte[][] partial = {
                box("trak", box("tkhd", new byte[84])),
                box("trak", box("mdia", box("mdhd", new byte[24]), box("minf", box("stbl", stsd(), stsz(new long[0]), stsc(), stco())))),
                box("trak", box("mdia", hdlr("soun"))),
                box("trak", box("mdia", hdlr("soun"), box("minf"))),
                track("soun", stsz(new long[0]), stsc(), stco()),
                track("soun", stsd(), stsc(), stco()),
                track("soun", stsd(), stsz(new long[0]), stco()),
                track("soun", stsd(), stsz(new long[0]), stsc()),
                track("soun", box("stsd", ints(0, 0)), stsz(new long[0]), stsc(), stco()),
                track("soun", box("stsd", ints(0, 2), box("mp4a", new byte[28])), stsz(new long[0]), stsc(), stco()),
                track("soun", stsd(), stsz(new long[0]), stsc(), stco(MDAT_START)),
                track("soun", stsd(), stsz(new long[0]), stsc(), stco(), stco()),
        };
        for (int i = 0; i < partial.length; i++) {
            check(media("partial" + i + ".m4a", mp4(none, partial[i])) == INVALID, "an incomplete or inconsistent track is not empty: case " + i);
        }
        check(media("zero-stz2.m4a", mp4(none, track("soun", stsd(), box("stz2", ints(0, 8, 0)), stsc(), stco()))) == NO_AUDIO,
                "a complete track with a compact empty table holds no audio");
        check(media("ftyp-only.m4a", box("ftyp", new byte[8])) == INVALID, "a header with no moov is not proof of no audio");
    }

    private static void oggChecks() throws Exception {
        // The first page of a real libopus file (ffmpeg); its stored CRC is 0xFD4730CA.
        byte[] real = hex("4f6767530002000000000000000085e05e3700000000ca3047fd01134f707573486561640101380180bb0000000000");
        byte[] zeroed = real.clone();
        Arrays.fill(zeroed, 22, 26, (byte) 0);
        check(crc(zeroed) == 0xFD4730CAL, "fixture CRC disagrees with a real Ogg page");
        check(RecordingMedia.crc(real, real.length) == 0xFD4730CAL, "production CRC disagrees with a real Ogg page");
        check(media("one.opus", opus(1)) == PLAYABLE, "one complete audio packet is playable");
        check(media("headers.opus", opus(0)) == NO_AUDIO, "complete headers and nothing else hold no audio");
        check(media("emptypage.opus", concat(opus(0), page(0, 960, 2, new int[]{0}, new byte[0]))) == NO_AUDIO,
                "an empty packet with a positive granule holds no audio");
        byte[] badCrc = opus(1);
        badCrc[badCrc.length - 1] ^= 1;
        check(media("badcrc.opus", badCrc) == INVALID, "an audio page with a bad CRC proves nothing; kept");
        byte[] badHeaderCrc = opus(1);
        badHeaderCrc[38] ^= 1;
        check(media("badhead.opus", badHeaderCrc) == INVALID, "a header page with a bad CRC proves nothing; kept");
        check(media("headonly.opus", packetPage(2, 0, 0, OPUS_HEAD)) == INVALID, "OpusTags never came: kept");
        byte[] openTags = page(0, 0, 1, new int[]{255}, concat(OPUS_TAGS, new byte[255 - OPUS_TAGS.length]));
        check(media("opentags.opus", concat(packetPage(2, 0, 0, OPUS_HEAD), openTags)) == INVALID,
                "an incomplete header packet is never NO_AUDIO");
        check(media("cut.opus", Arrays.copyOf(opus(1), opus(1).length - 10)) == INVALID, "a cut page may hold audio");
        check(media("cutlate.opus", Arrays.copyOf(opus(2), opus(2).length - 10)) == PLAYABLE, "audio before a cut page counts");
        check(media("open.opus", concat(opus(0), page(0, -1, 2, new int[]{255}, new byte[255]))) == INVALID,
                "an unfinished audio packet still holds audio bytes");
        byte[] gap = concat(opus(0), packetPage(0, 960, 3, new byte[40]));
        check(media("gap.opus", gap) == INVALID, "a missing page breaks the stream");
        byte[] stray = concat(opus(0), packetPage(1, 960, 2, new byte[40]));
        check(media("stray.opus", stray) == INVALID, "a continued packet with nothing open breaks the stream");
        check(media("vorbis.opus", packetPage(2, 0, 0, "\u0001vorbis-header-bytes".getBytes(StandardCharsets.US_ASCII))) == INVALID, "not Opus");
        check(media("zero.opus", new byte[0]) == NO_AUDIO, "zero bytes hold no audio");
        opusHeaderChecks();
    }

    /** Review of #278, point 3: OpusHead and OpusTags follow RFC 7845, or the file is kept. */
    private static void opusHeaderChecks() throws Exception {
        int[] rate = {0, 0, 0x80, 0xBB, 0, 0, 0, 0};
        check(media("stereo.opus", opus(opusHead(concatInts(new int[]{1, 2}, rate, new int[]{0})), OPUS_TAGS, 1)) == PLAYABLE, "a stereo family 0 head is playable");
        check(media("v16.opus", opus(opusHead(concatInts(new int[]{16, 1}, rate, new int[]{0})), OPUS_TAGS, 1)) == INVALID, "version 16 is an unknown major version");
        check(media("v0.opus", opus(opusHead(concatInts(new int[]{0, 1}, rate, new int[]{0})), OPUS_TAGS, 1)) == INVALID, "version 0 is not Opus 1.x");
        check(media("v2.opus", opus(opusHead(concatInts(new int[]{2, 1}, rate, new int[]{0, 7})), OPUS_TAGS, 1)) == PLAYABLE,
                "a newer minor version may add bytes");
        check(media("ch0.opus", opus(opusHead(concatInts(new int[]{1, 0}, rate, new int[]{0})), OPUS_TAGS, 1)) == INVALID, "zero channels");
        check(media("ch3.opus", opus(opusHead(concatInts(new int[]{1, 3}, rate, new int[]{0})), OPUS_TAGS, 1)) == INVALID, "family 0 allows 1 or 2 channels");
        check(media("long.opus", opus(opusHead(concatInts(new int[]{1, 1}, rate, new int[]{0, 0})), OPUS_TAGS, 1)) == INVALID,
                "family 0 in version 1 has no table and no extra bytes");
        check(media("short.opus", opus(opusHead(concatInts(new int[]{1, 1}, new int[]{0, 0, 0x80, 0xBB, 0, 0, 0}, new int[0])), OPUS_TAGS, 1)) == INVALID,
                "a head too short for its fields");
        check(media("fam1.opus", opus(opusHead(concatInts(new int[]{1, 2}, rate, new int[]{1, 1, 1, 0, 1})), OPUS_TAGS, 1)) == PLAYABLE,
                "family 1 with a valid table is playable");
        check(media("fam255.opus", opus(opusHead(concatInts(new int[]{1, 2}, rate, new int[]{255, 2, 0, 0, 255})), OPUS_TAGS, 1)) == PLAYABLE,
                "family 255 with a silent channel is playable");
        check(media("fam1-9.opus", opus(opusHead(concatInts(new int[]{1, 9}, rate, new int[]{1, 9, 0, 0, 1, 2, 3, 4, 5, 6, 7, 8})), OPUS_TAGS, 1)) == INVALID,
                "family 1 allows at most 8 channels");
        check(media("streams0.opus", opus(opusHead(concatInts(new int[]{1, 1}, rate, new int[]{1, 0, 0, 255})), OPUS_TAGS, 1)) == INVALID, "zero streams");
        check(media("coupled.opus", opus(opusHead(concatInts(new int[]{1, 2}, rate, new int[]{1, 1, 2, 0, 1})), OPUS_TAGS, 1)) == INVALID,
                "more coupled streams than streams");
        check(media("index.opus", opus(opusHead(concatInts(new int[]{1, 2}, rate, new int[]{1, 1, 1, 0, 2})), OPUS_TAGS, 1)) == INVALID,
                "a mapping index past the decoded channels");
        check(media("table.opus", opus(opusHead(concatInts(new int[]{1, 2}, rate, new int[]{1, 1, 1, 0})), OPUS_TAGS, 1)) == INVALID,
                "a mapping table cut short");
        check(media("headnone.opus", opus(opusHead(concatInts(new int[]{0, 1}, rate, new int[]{0})), OPUS_TAGS, 0)) == INVALID,
                "a bad head with no audio is kept, not empty");
        // Version 2 may carry extra bytes, so only the page rule rejects this head.
        byte[] longHead = concat(opusHead(concatInts(new int[]{2, 1}, rate, new int[]{0})), new byte[255 - 19]);
        check(media("longhead.opus", opus(longHead, OPUS_TAGS, 1)) == PLAYABLE, "a 255-byte version 2 head on the first page is playable");
        byte[] split = concat(page(2, 0, 0, new int[]{255}, longHead), packetPage(1, 0, 1, new byte[0]));
        check(media("split.opus", concat(split, packetPage(0, 0, 2, OPUS_TAGS), packetPage(0, 960, 3, new byte[40]))) == INVALID,
                "OpusHead must complete on the first page");
        byte[] tag = "OpusTags".getBytes(StandardCharsets.US_ASCII);
        check(media("tags.opus", opus(OPUS_HEAD, concat(tag, le(3), "abc".getBytes(StandardCharsets.US_ASCII), le(2, 1), new byte[]{'a'}, le(0), new byte[]{1, 2}), 1)) == PLAYABLE,
                "a vendor, two comments and trailing data are playable");
        byte[][] badTags = {
                concat(tag, le(4), "abc".getBytes(StandardCharsets.US_ASCII), le(0)),
                concat(tag, le(0xFFFFFFFFL)),
                concat(tag, le(0, 1)),
                concat(tag, le(0, 2, 0)),
                concat(tag, le(0, 1, 5), new byte[4]),
                concat(tag, le(0), new byte[3]),
                concat("OpusTagz".getBytes(StandardCharsets.US_ASCII), le(0, 0)),
        };
        for (int i = 0; i < badTags.length; i++) {
            check(media("badtags" + i + ".opus", opus(OPUS_HEAD, badTags[i], 1)) == INVALID, "malformed OpusTags with audio: case " + i);
            check(media("badtags-none" + i + ".opus", opus(OPUS_HEAD, badTags[i], 0)) == INVALID, "malformed OpusTags without audio: case " + i);
        }
    }

    /**
     * NO_AUDIO is a delete, so it needs a small file (at most 64 KiB) with, in MPEG-4, only
     * ftyp, moov, free or skip and an empty mdat at top level. Padding is not read.
     */
    private static void emptyFileChecks() throws Exception {
        int limit = 64 * 1024;
        byte[] empty = m4a(0);
        byte[] tag = "OpusTags".getBytes(StandardCharsets.US_ASCII);
        check(media("free-1m.m4a", concat(empty, box("free", new byte[1 << 20]))) == INVALID, "a 1 MiB free box is not proof of an empty file");
        check(media("wxyz-1m.m4a", concat(empty, box("wxyz", new byte[1 << 20]))) == INVALID, "a 1 MiB unknown box is not proof of an empty file");
        check(media("wxyz.m4a", concat(empty, box("wxyz", new byte[100]))) == INVALID, "a small unknown top-level box is not proof of an empty file");
        check(media("uuid.m4a", concat(empty, box("uuid", new byte[100]))) == INVALID, "a uuid box at top level is not proof of an empty file");
        check(media("free.m4a", concat(empty, box("free", new byte[100]), box("skip", new byte[100]))) == NO_AUDIO, "small free and skip padding is still empty");
        check(media("free-64k.m4a", concat(empty, box("free", new byte[limit - empty.length - 8]))) == NO_AUDIO, "an empty file of exactly 64 KiB holds no audio");
        check(media("free-64k1.m4a", concat(empty, box("free", new byte[limit - empty.length - 7]))) == INVALID, "one byte past 64 KiB is kept");
        byte[] header = box("ftyp", "M4A \0\0\0\0".getBytes(StandardCharsets.US_ASCII));
        byte[] nested = concat(header, box("moov", box("mvhd", new byte[100]), trak("soun", new long[0]), box("mdat", new byte[1 << 20])));
        check(media("inmoov-1m.m4a", nested) == INVALID, "1 MiB of mdat inside moov is not proof of an empty file");
        check(media("inmoov.m4a", concat(header, box("moov", box("mvhd", new byte[100]), trak("soun", new long[0]), box("mdat", new byte[100])))) == INVALID,
                "an mdat inside moov is not proof of an empty file");
        check(media("bigtags.opus", concat(packetPage(2, 0, 0, OPUS_HEAD), packetPages(1, concat(tag, le(1), new byte[]{'x'}, le(1, 1 << 20), new byte[1 << 20])))) == INVALID,
                "valid headers with a 1 MiB comment are not proof of an empty file");
        byte[] exact = null, over = null;
        for (int comment = limit - 400; comment < limit && (exact == null || over == null); comment++) {
            byte[] file = concat(packetPage(2, 0, 0, OPUS_HEAD), packetPages(1, concat(tag, le(0, 1, comment), new byte[comment])));
            if (file.length == limit) exact = file;
            if (file.length == limit + 1) over = file;
        }
        check(exact != null && over != null, "fixture could not build 64 KiB Ogg files");
        check(media("tags-64k.opus", exact) == NO_AUDIO, "valid headers in exactly 64 KiB hold no audio");
        check(media("tags-64k1.opus", over) == INVALID, "valid headers one byte past 64 KiB are kept");
    }

    /** One packet over as many pages as it needs, sequence numbers from {@code sequence}. */
    static byte[] packetPages(int sequence, byte[] packet) {
        byte[] out = new byte[0];
        int at = 0, flags = 0;
        // A page holds 255 lacing values; a packet that goes on fills all 255 with 255.
        while (packet.length - at > 254 * 255 + 254) {
            int[] lacing = new int[255];
            Arrays.fill(lacing, 255);
            out = concat(out, page(flags, -1, sequence++, lacing, Arrays.copyOfRange(packet, at, at + 255 * 255)));
            at += 255 * 255;
            flags = 1;
        }
        byte[] rest = Arrays.copyOfRange(packet, at, packet.length);
        int[] lacing = new int[rest.length / 255 + 1];
        Arrays.fill(lacing, 255);
        lacing[lacing.length - 1] = rest.length % 255;
        return concat(out, page(flags, 0, sequence, lacing, rest));
    }

    private static int[] concatInts(int[]... parts) {
        int length = 0;
        for (int[] part : parts) length += part.length;
        int[] out = new int[length];
        int at = 0;
        for (int[] part : parts) {
            System.arraycopy(part, 0, out, at, part.length);
            at += part.length;
        }
        return out;
    }

    private static byte[] hex(String text) {
        byte[] out = new byte[text.length() / 2];
        for (int i = 0; i < out.length; i++) out[i] = (byte) Integer.parseInt(text.substring(2 * i, 2 * i + 2), 16);
        return out;
    }

    private static int indexOf(byte[] haystack, byte[] needle) {
        for (int i = 0; i + needle.length <= haystack.length; i++) {
            if (Arrays.equals(Arrays.copyOfRange(haystack, i, i + needle.length), needle)) return i;
        }
        throw new AssertionError("fixture layout changed");
    }

    public static void main(String[] args) throws Exception {
        folder = Files.createTempDirectory("waex-media-").toFile();
        try {
            mp4Checks();
            oggChecks();
            emptyFileChecks();
            try {
                RecordingMedia.check(new File(folder, "x.wav"));
                check(false, "an unsupported extension was judged");
            } catch (IllegalArgumentException expected) {
                checks++;
            }
        } finally {
            for (File file : folder.listFiles()) file.delete();
            folder.delete();
        }
        System.out.println("PASS: " + checks + " recording media checks");
        System.out.println("Synthetic MPEG-4 and Ogg Opus layouts; no decoder, MediaRecorder or device.");
    }
}
