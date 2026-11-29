package com.waenhancer.calls;

import android.os.IBinder;
import android.os.RemoteException;

import java.util.HashMap;
import java.util.Map;

/**
 * Knows which call recordings still have a live writer, from Binder tokens.
 *
 * <p>The hook sends a fresh Binder token with {@code create_call_recording} and keeps it until it
 * has stopped and closed the file. The provider links to the token's death: the kernel reports
 * it when the hooked process dies, for any reason. So a recording is only finalized on positive
 * evidence that its writer is gone: a finish request, or the death of the token.
 *
 * <p>Tokens live in this process. When the WaEnhancerX process itself was restarted during a call,
 * the state is {@link State#UNKNOWN} and the finalizer falls back to the boot time and a long
 * quiet time (see {@link CallRecordingFinalizer}).
 */
public final class CallRecordingWriters {
    public enum State { ALIVE, DEAD, UNKNOWN }

    /** Called on a Binder thread when a writer dies before finishing its call. */
    public interface DeathListener {
        void onWriterDied(String callId);
    }

    private final Map<String, Link> links = new HashMap<>();
    private final Map<String, Boolean> dead = new HashMap<>();
    private final DeathListener listener;

    public CallRecordingWriters(DeathListener listener) {
        this.listener = listener;
    }

    private final class Link implements IBinder.DeathRecipient {
        final String callId;
        final IBinder token;

        Link(String callId, IBinder token) {
            this.callId = callId;
            this.token = token;
        }

        @Override
        public void binderDied() {
            synchronized (CallRecordingWriters.this) {
                if (links.get(callId) != this) return;
                links.remove(callId);
                dead.put(callId, Boolean.TRUE);
            }
            listener.onWriterDied(callId);
        }
    }

    /** Tracks the writer of {@code callId}. A token that is already dead counts as a dead writer. */
    public void register(String callId, IBinder token) {
        Link link = new Link(callId, token);
        synchronized (this) {
            Link previous = links.put(callId, link);
            if (previous != null) unlink(previous);
            dead.remove(callId);
        }
        try {
            token.linkToDeath(link, 0);
        } catch (RemoteException alreadyDead) {
            link.binderDied();
        }
    }

    /** The writer stopped, or its row was finalized; it is no longer tracked. */
    public synchronized void forget(String callId) {
        Link link = links.remove(callId);
        if (link != null) unlink(link);
        dead.remove(callId);
    }

    public synchronized State state(String callId) {
        Link link = links.get(callId);
        if (link != null) return link.token.isBinderAlive() ? State.ALIVE : State.DEAD;
        return dead.containsKey(callId) ? State.DEAD : State.UNKNOWN;
    }

    private static void unlink(Link link) {
        try {
            link.token.unlinkToDeath(link, 0);
        } catch (RuntimeException ignored) {
            // The token already died; nothing is linked any more.
        }
    }
}
