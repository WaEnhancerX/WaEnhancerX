package com.waenhancer.calls;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.nio.file.Files;

/** Runs the production audio scanner over generated ADTS and Ogg files, including cut-off ones. */
public final class RecordingAudioChecks {
    private static int checks;

    private static void check(boolean condition, String message) {
        checks++;
        if (!condition) throw new AssertionError(message);
    }

    /** One AAC-LC, 44.1 kHz, stereo frame without CRC. */
    static byte[] adtsFrame(int totalBytes) {
        byte[] frame = new byte[totalBytes];
        frame[0] = (byte) 0xFF;
        frame[1] = (byte) 0xF1;
        frame[2] = (byte) 0x50;
        frame[3] = (byte) (0x80 | ((totalBytes >> 11) & 3));
        frame[4] = (byte) ((totalBytes >> 3) & 0xFF);
        frame[5] = (byte) (((totalBytes & 7) << 5) | 0x1F);
        frame[6] = (byte) 0xFC;
        return frame;
    }

    static byte[] adts(int frames) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        for (int i = 0; i < frames; i++) out.write(adtsFrame(200 + (i % 50)));
        return out.toByteArray();
    }

    static byte[] oggPage(long granule, int bodyBytes) throws IOException {
        int segments = (bodyBytes + 254) / 255;
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.write(new byte[] {'O', 'g', 'g', 'S', 0, 0});
        for (int i = 0; i < 8; i++) out.write((int) ((granule >> (8 * i)) & 0xFF));
        out.write(new byte[12]);
        out.write(segments);
        int left = bodyBytes;
        for (int i = 0; i < segments; i++) {
            int lace = Math.min(255, left);
            out.write(lace);
            left -= lace;
        }
        out.write(new byte[bodyBytes]);
        return out.toByteArray();
    }

    private static File write(File dir, String name, byte[]... parts) throws IOException {
        File file = new File(dir, name);
        ByteArrayOutputStream all = new ByteArrayOutputStream();
        for (byte[] part : parts) all.write(part);
        Files.write(file.toPath(), all.toByteArray());
        return file;
    }

    public static void main(String[] args) throws Exception {
        File dir = Files.createTempDirectory("waex-audio-scan").toFile();

        byte[] threeSeconds = adts(130);
        RecordingAudio.Scan whole = RecordingAudio.scanAdts(write(dir, "whole.adts", threeSeconds));
        check(whole.validBytes == threeSeconds.length, "A complete file was not read to its end");
        check(whole.durationMs == 130L * 1024 * 1000 / 44100, "ADTS duration is not frames x 1024 / sample rate");

        // A process killed mid-write leaves part of one frame at the end.
        byte[] cut = new byte[threeSeconds.length + 90];
        System.arraycopy(threeSeconds, 0, cut, 0, threeSeconds.length);
        System.arraycopy(adtsFrame(300), 0, cut, threeSeconds.length, 90);
        RecordingAudio.Scan tail = RecordingAudio.scanAdts(write(dir, "cut.adts", cut));
        check(tail.validBytes == threeSeconds.length, "A half-written last frame was counted as audio");
        check(tail.durationMs == whole.durationMs, "A half-written frame changed the duration");

        RecordingAudio.Scan cutHeader = RecordingAudio.scanAdts(write(dir, "header.adts", threeSeconds, new byte[] {(byte) 0xFF, (byte) 0xF1}));
        check(cutHeader.validBytes == threeSeconds.length, "A cut-off frame header was counted as audio");

        RecordingAudio.Scan garbage = RecordingAudio.scanAdts(write(dir, "garbage.adts", threeSeconds, new byte[300]));
        check(garbage.validBytes == threeSeconds.length && garbage.durationMs == whole.durationMs,
                "Bytes after the last valid frame were counted as audio");

        check(RecordingAudio.scanAdts(write(dir, "empty.adts")).durationMs == 0, "An empty file has audio");
        check(RecordingAudio.scanAdts(write(dir, "text.adts", "not audio at all".getBytes())).validBytes == 0,
                "Non-audio bytes were accepted");
        // A file that starts mid-stream is not a valid ADTS file; nothing is guessed.
        byte[] shifted = new byte[threeSeconds.length + 3];
        System.arraycopy(threeSeconds, 0, shifted, 3, threeSeconds.length);
        check(RecordingAudio.scanAdts(write(dir, "shifted.adts", shifted)).validBytes == 0,
                "A file with junk before the first frame was resynchronized");

        // The one-second threshold lies between 43 and 44 frames at 44.1 kHz.
        check(RecordingAudio.scanAdts(write(dir, "f43.adts", adts(43))).durationMs < RecordingAudio.MIN_DURATION_MS,
                "43 frames must count as under one second");
        check(RecordingAudio.scanAdts(write(dir, "f44.adts", adts(44))).durationMs >= RecordingAudio.MIN_DURATION_MS,
                "44 frames must count as at least one second");

        // A frame with a CRC has a nine byte header; its length field still covers the whole frame.
        byte[] crcFrame = adtsFrame(210);
        crcFrame[1] = (byte) 0xF0;
        RecordingAudio.Scan crc = RecordingAudio.scanAdts(write(dir, "crc.adts", crcFrame, adts(3)));
        check(crc.validBytes == 210 + adts(3).length, "A frame with CRC was not read");

        // A different sample rate mid-file is corruption, not audio.
        byte[] other = adtsFrame(200);
        other[2] = (byte) 0x54;
        RecordingAudio.Scan changed = RecordingAudio.scanAdts(write(dir, "rate.adts", adts(5), other));
        check(changed.validBytes == adts(5).length, "A frame with another sample rate was accepted");

        byte[] head = oggPage(0, 19);
        byte[] tags = oggPage(0, 40);
        byte[] first = oggPage(48000, 600);
        byte[] second = oggPage(96000, 700);
        byte[] open = oggPage(-1, 255 * 3);
        RecordingAudio.Scan ogg = RecordingAudio.scanOgg(write(dir, "ok.ogg", head, tags, first, second));
        check(ogg.durationMs == 2000, "Ogg duration is not the last granule position at 48 kHz");
        check(ogg.validBytes == head.length + tags.length + first.length + second.length, "Ogg valid length is wrong");
        RecordingAudio.Scan unfinished = RecordingAudio.scanOgg(write(dir, "tail.ogg", head, tags, first, second, open, new byte[] {'O', 'g', 'g'}));
        check(unfinished.durationMs == 2000, "A page without a granule position or a cut-off page changed the duration");
        check(unfinished.validBytes == ogg.validBytes + open.length, "A complete page with no granule was dropped");
        byte[] cutPage = oggPage(144000, 900);
        byte[] partialPage = java.util.Arrays.copyOf(cutPage, cutPage.length - 100);
        RecordingAudio.Scan cutOgg = RecordingAudio.scanOgg(write(dir, "cut.ogg", head, tags, first, second, partialPage));
        check(cutOgg.durationMs == 2000 && cutOgg.validBytes == ogg.validBytes, "A cut-off Ogg page was counted");
        check(RecordingAudio.scanOgg(write(dir, "bad.ogg", "RIFFxxxx".getBytes())).validBytes == 0, "Non-Ogg bytes were accepted");

        check(RecordingAudio.scan(write(dir, "by-ext.adts", threeSeconds), ".m4a").durationMs == whole.durationMs,
                "The .m4a extension must be scanned as ADTS");
        check(RecordingAudio.scan(write(dir, "by-ext.ogg", head, tags, first, second), ".opus").durationMs == 2000,
                "The .opus extension must be scanned as Ogg");
        try {
            RecordingAudio.scan(dir, ".wav");
            throw new AssertionError("Unsupported extension accepted");
        } catch (IllegalArgumentException expected) {
            checks++;
        }

        System.out.println("PASS " + checks + " checks: ADTS and Ogg scanning with whole, cut-off, corrupt and short files");
        System.out.println("BOUNDARY: local JVM files; no Android media classes, MediaRecorder or device");
    }
}
