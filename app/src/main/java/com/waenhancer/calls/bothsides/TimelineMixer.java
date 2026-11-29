package com.waenhancer.calls.bothsides;

/**
 * Mixes two live mono sources into one track on a shared timeline.
 *
 * <p>Each source writes its samples at the frame where they were captured (frame 0 is the start
 * of the recording). The reader takes the sum, clipped to 16 bits, up to a frame it chooses. A
 * source that delivers nothing (the far side while nobody talks, a mic that stalls) leaves
 * silence, so one source never holds the other back. Samples that arrive after the reader passed
 * their frame are dropped. Memory is a fixed ring of {@code capacityFrames}.
 */
public final class TimelineMixer {
    /** A jump smaller than this is treated as clock jitter and written back to back. */
    private final long jitterFrames;
    private final int[] ring;
    private final long[] cursor;
    private long emitted;
    private long dropped;

    public TimelineMixer(int sources, int capacityFrames, long jitterFrames) {
        if (sources <= 0 || capacityFrames <= 0 || jitterFrames < 0) throw new IllegalArgumentException();
        this.ring = new int[capacityFrames];
        this.cursor = new long[sources];
        this.jitterFrames = jitterFrames;
    }

    /**
     * Adds {@code count} samples of {@code source} captured from frame {@code startFrame}.
     * A later start than expected leaves a gap of silence; an earlier or near start continues
     * where the source left off, so a source never overlaps itself.
     */
    public synchronized void write(int source, long startFrame, short[] samples, int count) {
        long position = cursor[source];
        if (startFrame - position > jitterFrames) position = startFrame;
        long limit = emitted + ring.length;
        for (int index = 0; index < count; index++, position++) {
            if (position < emitted || position >= limit) {
                dropped++;
                continue;
            }
            ring[(int) (position % ring.length)] += samples[index];
        }
        cursor[source] = position;
    }

    /** Takes the mix of frames up to (not including) {@code untilFrame}; returns how many. */
    public synchronized int read(short[] out, long untilFrame) {
        long available = untilFrame - emitted;
        if (available <= 0) return 0;
        int count = (int) Math.min(out.length, available);
        for (int index = 0; index < count; index++) {
            int slot = (int) ((emitted + index) % ring.length);
            int value = ring[slot];
            ring[slot] = 0;
            out[index] = (short) Math.max(Short.MIN_VALUE, Math.min(Short.MAX_VALUE, value));
        }
        emitted += count;
        return count;
    }

    /** The first frame no source has written yet: where the recording ends once sources stop. */
    public synchronized long end() {
        long end = emitted;
        for (long position : cursor) end = Math.max(end, position);
        return end;
    }

    /** Frames handed to the reader so far. */
    public synchronized long emitted() {
        return emitted;
    }

    /** Samples that arrived too late or too far ahead to be mixed. */
    public synchronized long dropped() {
        return dropped;
    }
}
