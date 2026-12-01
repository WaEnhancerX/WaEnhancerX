package com.waenhancer.calls;

import android.os.IBinder;
import android.os.RemoteException;

import java.util.HashMap;
import java.util.Map;

/**
 * Watches the writers of call recordings through Binder tokens, keyed by recording id. The hook
 * holds its token until it has stopped and closed the file; the kernel reports the token's death
 * when the hooked process dies, for any reason. Links live in this process only, so the listener
 * stores each death in the row (see {@link CallRecordingFinalizer#writerDied}). Proof that could
 * not be stored yet is held here and stored again by later calls.
 */
public final class CallRecordingWriters {
    /** Called on a Binder thread when a writer dies before finishing its recording. */
    public interface DeathListener {
        void onWriterDied(String recordingId);
    }

    private final Map<String, Link> links = new HashMap<>();
    private final Map<String, Long> proofs = new HashMap<>();
    private final DeathListener listener;

    public CallRecordingWriters(DeathListener listener) {
        this.listener = listener;
    }

    private final class Link implements IBinder.DeathRecipient {
        final String recordingId;
        final IBinder token;

        Link(String recordingId, IBinder token) {
            this.recordingId = recordingId;
            this.token = token;
        }

        @Override
        public void binderDied() {
            synchronized (CallRecordingWriters.this) {
                if (links.get(recordingId) != this) return;
                links.remove(recordingId);
            }
            listener.onWriterDied(recordingId);
        }
    }

    /** Watches the writer of {@code recordingId}. A token that is already dead reports at once. */
    public void register(String recordingId, IBinder token) {
        Link link = new Link(recordingId, token);
        synchronized (this) {
            Link previous = links.put(recordingId, link);
            if (previous != null) unlink(previous);
        }
        try {
            token.linkToDeath(link, 0);
        } catch (RemoteException alreadyDead) {
            link.binderDied();
        } catch (RuntimeException failure) {
            // Nothing is linked; keep no stale entry for a row the caller now rolls back.
            synchronized (this) {
                links.remove(recordingId, link);
            }
            throw failure;
        }
    }

    /** The writer finished; its later death means nothing. */
    public synchronized void forget(String recordingId) {
        Link link = links.remove(recordingId);
        if (link != null) unlink(link);
    }

    /** Holds proof, as the {@code elapsedRealtime} from which the file is final, until the row stores it. The first proof stays. */
    public synchronized void holdProof(String recordingId, long doneAt) {
        proofs.putIfAbsent(recordingId, doneAt);
    }

    public synchronized Map<String, Long> heldProofs() {
        return new HashMap<>(proofs);
    }

    /** The row stored the proof, or no longer needs it. */
    public synchronized void dropProof(String recordingId) {
        proofs.remove(recordingId);
    }

    private static void unlink(Link link) {
        try {
            link.token.unlinkToDeath(link, 0);
        } catch (RuntimeException ignored) {
            // The token already died; nothing is linked any more.
        }
    }
}
