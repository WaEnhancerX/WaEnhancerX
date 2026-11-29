package com.waenhancer.calls.bothsides;

import java.io.FileOutputStream;
import java.io.IOException;
import java.io.SyncFailedException;
import java.nio.ByteBuffer;

/**
 * Writes raw AAC-LC frames as ADTS, one write per frame, straight to the recording file.
 *
 * <p>ADTS frames carry their own header, so the file is playable up to the last complete frame
 * whenever the process stops. The descriptor is synced to storage every {@link #SYNC_EVERY_FRAMES}
 * frames (about 5 s), so a power loss costs at most that much.
 */
public final class AdtsFrameWriter {
    private static final int HEADER_BYTES = 7;
    private static final int MAX_FRAME_BYTES = 0x1FFF;
    private static final int[] SAMPLE_RATES = {
            96000, 88200, 64000, 48000, 44100, 32000, 24000, 22050,
            16000, 12000, 11025, 8000, 7350};
    /** 1024 samples per frame at 48 kHz: 235 frames is about 5 s. */
    static final int SYNC_EVERY_FRAMES = 235;

    private final FileOutputStream out;
    private final int rateIndex;
    private final int channels;
    private byte[] frame = new byte[HEADER_BYTES + 1024];
    private long frames;

    public AdtsFrameWriter(FileOutputStream out, int sampleRate, int channels) {
        int index = -1;
        for (int candidate = 0; candidate < SAMPLE_RATES.length; candidate++) {
            if (SAMPLE_RATES[candidate] == sampleRate) index = candidate;
        }
        if (index < 0 || channels < 1 || channels > 7) throw new IllegalArgumentException();
        this.out = out;
        this.rateIndex = index;
        this.channels = channels;
    }

    /** The 7-byte ADTS header (no CRC) for an AAC-LC payload of {@code payloadBytes}. */
    static void header(byte[] target, int rateIndex, int channels, int payloadBytes) {
        int length = HEADER_BYTES + payloadBytes;
        target[0] = (byte) 0xFF;
        target[1] = (byte) 0xF1; // MPEG-4, layer 0, no CRC
        target[2] = (byte) ((1 << 6) | (rateIndex << 2) | (channels >> 2)); // profile LC
        target[3] = (byte) (((channels & 3) << 6) | (length >> 11));
        target[4] = (byte) ((length >> 3) & 0xFF);
        target[5] = (byte) (((length & 7) << 5) | 0x1F);
        target[6] = (byte) 0xFC;
    }

    /** Writes the remaining bytes of {@code payload} as one ADTS frame. */
    public void write(ByteBuffer payload) throws IOException {
        int size = payload.remaining();
        if (size == 0) return;
        if (size > MAX_FRAME_BYTES - HEADER_BYTES) throw new IOException("AAC frame too large: " + size);
        if (frame.length < HEADER_BYTES + size) frame = new byte[HEADER_BYTES + size];
        header(frame, rateIndex, channels, size);
        payload.get(frame, HEADER_BYTES, size);
        out.write(frame, 0, HEADER_BYTES + size);
        if (++frames % SYNC_EVERY_FRAMES == 0) sync();
    }

    public long frames() {
        return frames;
    }

    /** Forces written frames to storage. A descriptor that cannot sync (a pipe) is left as is. */
    public void sync() throws IOException {
        try {
            out.getFD().sync();
        } catch (SyncFailedException notAFile) {
            // Only regular files can be synced; the frames are written either way.
        }
    }
}
