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

    /** A track whose samples have {@code sizes} and whose chunks start at {@code offsets}. */
    static byte[] trak(String handler, long[] sizes, long... offsets) {
        long[] stsz = new long[3 + sizes.length];
        stsz[2] = sizes.length;
        System.arraycopy(sizes, 0, stsz, 3, sizes.length);
        long[] stco = new long[2 + offsets.length];
        stco[1] = offsets.length;
        System.arraycopy(offsets, 0, stco, 2, offsets.length);
        byte[] stbl = box("stbl", box("stsd", new byte[8]), box("stsz", ints(stsz)), box("stco", ints(stco)));
        return box("trak", box("tkhd", new byte[84]), box("mdia", box("mdhd", new byte[24]), hdlr(handler), box("minf", stbl)));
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
        byte[] out = concat(packetPage(2, 0, 0, OPUS_HEAD), packetPage(0, 0, 1, OPUS_TAGS));
        for (int i = 1; i <= audioPages; i++) out = concat(out, packetPage(0, 960L * i, 1 + i, new byte[40]));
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
        // Two tracks of 0xFFFFFFFF * 0x7FFFFFFF bytes: their sum wrapped below the mdat size.
        byte[] huge = box("trak", box("mdia", hdlr("soun"), box("minf", box("stbl",
                box("stsz", ints(0, 0xFFFFFFFFL, 0x7FFFFFFFL)), box("stco", ints(0, 1, MDAT_START))))));
        check(media("sum.m4a", mp4(new byte[100], huge, huge)) == INVALID, "sample bytes that overflow are incoherent");
        check(media("badtrak.m4a", mp4(new byte[0], box("trak", ints(5, 0)))) == INVALID, "an incoherent trak is not proof of no audio");
        check(media("badminf.m4a", mp4(new byte[0], box("trak", box("mdia", hdlr("soun"), box("minf", ints(5, 0)))))) == INVALID,
                "an incoherent minf is not proof of no audio");
        byte[] boxes = m4a(1), mdats = m4a(1);
        for (int i = 0; i < 1100; i++) boxes = concat(boxes, box("free"));
        for (int i = 0; i < 20; i++) mdats = concat(mdats, box("mdat"));
        check(media("boxes.m4a", boxes) == INVALID, "more boxes than any recording has are not judged");
        check(media("mdats.m4a", mdats) == INVALID, "more mdat boxes than any recording has are not judged");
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
