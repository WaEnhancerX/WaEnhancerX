package com.waenhancer.calls.bothsides;

/**
 * Decides when the both-sides recorder stops on its own.
 *
 * <p>The recorder normally stops when WaEnhancerX tells it the call ended. This watch is the safety
 * net for when that message never comes (WhatsApp or WaEnhancerX crashed, or was force-stopped):
 * the recorder stops once the call has looked over for {@link #quietMs}, when no call shows up at
 * all within {@link #graceMs} of the start, or at the maximum call length.
 */
public final class CallEndWatch {
    public static final String CALL_ENDED = "call ended";
    public static final String NO_CALL = "no call found";
    public static final String MAX_LENGTH = "maximum call length";

    private final long startedAt;
    private final long quietMs;
    private final long graceMs;
    private final long maxMs;
    private long lastInCall = Long.MIN_VALUE;

    public CallEndWatch(long startedAt, long quietMs, long graceMs, long maxMs) {
        if (quietMs <= 0 || graceMs <= 0 || maxMs <= 0) throw new IllegalArgumentException();
        this.startedAt = startedAt;
        this.quietMs = quietMs;
        this.graceMs = graceMs;
        this.maxMs = maxMs;
    }

    /** Records whether the call looks active at {@code now}; returns why to stop, or null. */
    public String check(long now, boolean inCall) {
        if (now - startedAt >= maxMs) return MAX_LENGTH;
        if (inCall) {
            lastInCall = now;
            return null;
        }
        if (lastInCall == Long.MIN_VALUE) return now - startedAt >= graceMs ? NO_CALL : null;
        return now - lastInCall >= quietMs ? CALL_ENDED : null;
    }
}
