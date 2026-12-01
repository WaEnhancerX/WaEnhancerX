package com.waenhancer.calls;

import android.content.Context;
import android.database.sqlite.SQLiteConstraintException;
import android.database.sqlite.SQLiteDatabase;
import android.os.Binder;
import android.os.IBinder;
import java.io.File;
import java.io.IOException;
import java.lang.reflect.Constructor;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import static com.waenhancer.calls.CallRecordingFinalizer.Outcome.*;
import static com.waenhancer.calls.RecordingMediaChecks.*;
import static org.junit.Assert.*;

/** Production index, registry and finalizer on Android SQLite with real files. Containers come from
 * RecordingMediaChecks; SQLite failures come from triggers, file failures from a read-only folder. */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = {24, 34}, manifest = Config.NONE)
public class CallRecordingCrashSafetyTest {
    private static final String NAME = "call_recordings.db";
    private static final long BOOT = 1_800_000_000_000L;
    private static final long NOW = BOOT + 24 * 60 * 60_000L;
    private static final long MINUTE = 60_000L;
    private static final long SETTLE = CallRecordingFinalizer.SETTLE_AFTER_DEATH_MS;

    @Rule public TemporaryFolder folder = new TemporaryFolder();
    private Context context;
    private CallRecordingStore store;
    private File recordings;
    private CallRecordingWriters writers;
    private CallRecordingFinalizer finalizer;
    private final List<String> deaths = new ArrayList<>(), wakes = new ArrayList<>();
    private long uptime = 10 * MINUTE;
    private String boot = "boot-a";

    /** A token whose death the test triggers. */
    static final class FakeToken extends Binder {
        IBinder.DeathRecipient recipient;
        int unlinks;
        @Override public void linkToDeath(IBinder.DeathRecipient r, int flags) { recipient = r; }
        @Override public boolean unlinkToDeath(IBinder.DeathRecipient r, int flags) { unlinks++; recipient = null; return true; }
        void die() { recipient.binderDied(); }
    }

    @Before public void before() throws Exception {
        context = RuntimeEnvironment.getApplication();
        context.deleteDatabase(NAME);
        recordings = folder.newFolder("CallRecordings");
        writers = new CallRecordingWriters(deaths::add);
        openStore();
    }

    @After public void after() {
        recordings.setWritable(true);
        store.close();
        context.deleteDatabase(NAME);
    }

    private void openStore() throws Exception {
        Constructor<CallRecordingStore> constructor = CallRecordingStore.class.getDeclaredConstructor(Context.class, kotlin.jvm.functions.Function0.class);
        constructor.setAccessible(true);
        store = constructor.newInstance(context, (kotlin.jvm.functions.Function0<String>) () -> boot);
        finalizer = newFinalizer(writers);
    }

    /** A finalizer as a provider process would build it from this database and a registry. */
    private CallRecordingFinalizer newFinalizer(CallRecordingWriters registry) {
        return new CallRecordingFinalizer(store, registry, () -> NOW, () -> uptime, () -> boot,
                (id, delay) -> { wakes.add(id + "@" + delay); return kotlin.Unit.INSTANCE; });
    }

    private FakeToken liveWriter(String recordingId) {
        FakeToken token = new FakeToken();
        writers.register(recordingId, token);
        return token;
    }

    private void sql(String statement) { store.getWritableDatabase().execSQL(statement); }

    /** Makes every status change fail the way the reviewer's injected SQLite failures did. */
    private void failStatusUpdates(String action) {
        sql("CREATE TRIGGER fail_status BEFORE UPDATE OF status ON call_recordings BEGIN SELECT RAISE(" + action + "); END");
    }

    /** Makes storing writer evidence fail. */
    private void failProofUpdates(String action) {
        sql("CREATE TRIGGER fail_proof BEFORE UPDATE OF writer_done_at ON call_recordings BEGIN SELECT RAISE(" + action + "); END");
    }

    private File file(String name, byte[] bytes, long modified) throws IOException {
        File file = new File(recordings, name);
        Files.write(file.toPath(), bytes);
        assertTrue(file.setLastModified(modified));
        return file;
    }

    private CallRecordingRecord record(String callId, String targetPackage, File file, String status, String recordingId) {
        return new CallRecordingRecord(callId, "1@s.whatsapp.net", "Sam", "outgoing", targetPackage,
                BOOT + MINUTE, null, file.getAbsolutePath(), status, false, recordingId, boot, null);
    }

    private CallRecordingRecord record(String callId, File file, String status, String recordingId) {
        return record(callId, "com.whatsapp", file, status, recordingId);
    }

    /** Adds a row whose recording id is {@code callId + "-r"}, started in the current boot. */
    private String beginRow(String callId, File file, String status) {
        assertTrue(store.begin(record(callId, file, status, callId + "-r")));
        return callId + "-r";
    }

    /** The newest row of a call. */
    private CallRecordingRecord row(String callId) {
        for (CallRecordingRecord row : store.all()) if (row.getCallId().equals(callId)) return row;
        return null;
    }

    private CallRecordingFinalizer.Result only(List<CallRecordingFinalizer.Result> results, String callId) {
        for (CallRecordingFinalizer.Result result : results) if (result.getCallId().equals(callId)) return result;
        fail("no result for " + callId);
        return null;
    }

    private CallRecordingFinalizer.Result finish(String callId) { return finalizer.finishCall(callId, callId + "-r", NOW, true); }

    // --- Writer proof: settle after death and unknown writers ------------------------------
    @Test public void liveWriterIsNeverFinalizedEvenWhenItsFileLooksAbandoned() throws Exception {
        File stale = file("live.m4a", m4aCut(), BOOT - MINUTE);
        FakeToken token = liveWriter(beginRow("LIVE", stale, "recording"));
        CallRecordingFinalizer.Result result = only(finalizer.recoverInterrupted(), "LIVE");
        assertEquals(WRITER_ALIVE, result.getOutcome());
        assertFalse(result.getRowChanged());
        assertEquals("no death is stored", WRITER_ALIVE, finalizer.finishDeadWriter("LIVE-r").getOutcome());
        assertEquals("recording", row("LIVE").getStatus());
        assertArrayEquals(m4aCut(), Files.readAllBytes(stale.toPath()));
        assertEquals(0, token.unlinks);
    }

    @Test public void deadWriterIsFinalizedOnlyAfterTheSettleTimeFromItsDeath() throws Exception {
        File audio = file("dead.m4a", m4aCut(), NOW - 5_000);
        String id = beginRow("DEAD", audio, "recording");
        liveWriter(id).die();
        assertEquals(List.of(id), deaths);
        assertTrue("the death is stored in the row", finalizer.writerDied(id));
        uptime += SETTLE - 1;
        assertEquals("a sweep during the settle time waits", WRITER_ALIVE, only(finalizer.recoverInterrupted(), "DEAD").getOutcome());
        assertEquals(WRITER_ALIVE, finalizer.finishDeadWriter(id).getOutcome());
        assertEquals("recording", row("DEAD").getStatus());
        assertArrayEquals(m4aCut(), Files.readAllBytes(audio.toPath()));
        // MediaServer finished the file; a provider restarted meanwhile still has the stored proof.
        file("dead.m4a", m4a(1), NOW - 4_000);
        uptime += 1;
        CallRecordingFinalizer.Result result = newFinalizer(new CallRecordingWriters(deaths::add)).finishDeadWriter(id);
        assertEquals(COMPLETED, result.getOutcome());
        assertTrue(result.getSucceeded());
        assertTrue(row("DEAD").getRecovered());
        assertEquals(Long.valueOf(NOW - 4_000), row("DEAD").getEndedAt());
    }

    @Test public void failedRowIsCompletedOnceItsKeptFileHoldsAudio() throws Exception {
        beginRow("LATE", file("late.m4a", m4aCut(), NOW), "recording");
        assertEquals(FAILED_KEPT, finish("LATE").getOutcome());
        file("late.m4a", m4a(1), NOW);
        CallRecordingFinalizer.Result result = only(finalizer.recoverInterrupted(), "LATE");
        assertEquals(COMPLETED, result.getOutcome());
        assertTrue(result.getRowChanged());
        assertEquals("completed", row("LATE").getStatus());
        assertFalse("a normal finish is not labelled recovered", row("LATE").getRecovered());
        assertTrue("a failed row that changes nothing is not listed", finalizer.recoverInterrupted().isEmpty());
    }

    @Test public void unknownWriterIsNeverFinalizedHoweverOldItsFile() throws Exception {
        beginRow("OLD", file("old.m4a", m4a(1), BOOT - 30 * 24 * 60 * MINUTE), "recording");
        uptime = 1000 * 24 * 60 * MINUTE;
        assertEquals(WRITER_ALIVE, only(finalizer.recoverInterrupted(), "OLD").getOutcome());
        boot = null;
        assertEquals("an unreadable boot id proves nothing", WRITER_ALIVE, only(finalizer.recoverInterrupted(), "OLD").getOutcome());
        assertEquals("recording", row("OLD").getStatus());
        boot = "boot-b";
        assertEquals("another boot proves the writer gone", COMPLETED, only(finalizer.recoverInterrupted(), "OLD").getOutcome());
        assertEquals(Long.valueOf(BOOT - 30 * 24 * 60 * MINUTE), row("OLD").getEndedAt());
    }

    @Test public void registryReportsDeathsUntilTheWriterIsForgotten() {
        List<String> died = new ArrayList<>();
        CallRecordingWriters registry = new CallRecordingWriters(died::add);
        FakeToken first = new FakeToken(), second = new FakeToken();
        registry.register("A", first);
        registry.register("B", second);
        first.die();
        IBinder.DeathRecipient linked = second.recipient;
        registry.forget("B");
        linked.binderDied();
        assertEquals(List.of("A"), died);
        assertEquals(1, second.unlinks);
    }

    // --- Durable writer evidence (round 3, point 2) ------------------------------------------
    @Test public void aDeathThatFailsToStoreIsStoredOnceTheDatabaseRecovers() throws Exception {
        for (String action : new String[]{"ABORT, 'injected'", "IGNORE"}) {
            String callId = action.startsWith("ABORT") ? "ABORTED" : "IGNORED";
            String id = beginRow(callId, file(callId + ".m4a", m4a(1), NOW), "recording");
            FakeToken token = liveWriter(id);
            failProofUpdates(action);
            token.die();
            assertFalse(action, finalizer.writerDied(id));
            assertEquals(action, WRITER_ALIVE, only(finalizer.recoverInterrupted(), callId).getOutcome());
            sql("DROP TRIGGER fail_proof");
            uptime += SETTLE;
            assertEquals("the held death is stored by the next sweep in the same boot: " + action,
                    COMPLETED, only(finalizer.recoverInterrupted(), callId).getOutcome());
            assertTrue(row(callId).getRecovered());
        }
    }

    @Test public void aFinishProofThatFailsToStoreIsStoredByTheNextSweep() throws Exception {
        String id = beginRow("PROOF", file("proof.m4a", m4a(1), NOW), "recording");
        FakeToken token = liveWriter(id);
        failProofUpdates("ABORT, 'injected'");
        assertEquals(ERROR, finish("PROOF").getOutcome());
        assertEquals("the writer stays watched until the proof is stored", 0, token.unlinks);
        sql("DROP TRIGGER fail_proof");
        CallRecordingFinalizer.Result result = only(finalizer.recoverInterrupted(), "PROOF");
        assertEquals(COMPLETED, result.getOutcome());
        assertEquals("completed", row("PROOF").getStatus());
    }

    @Test public void aRestartedProviderWatchesTheWriterAgain() throws Exception {
        String id = beginRow("RESTART", file("restart.m4a", m4a(1), NOW), "recording");
        liveWriter(id);
        // The provider process restarted: an empty registry. The hook hands over its token again.
        List<String> laterDeaths = new ArrayList<>();
        CallRecordingFinalizer restarted = newFinalizer(new CallRecordingWriters(laterDeaths::add));
        FakeToken token = new FakeToken();
        assertTrue(restarted.watch(id, token));
        token.die();
        assertEquals(List.of(id), laterDeaths);
        assertTrue(restarted.writerDied(id));
        uptime += SETTLE;
        assertEquals(COMPLETED, restarted.finishDeadWriter(id).getOutcome());
        assertFalse("a finished recording is not watched again", restarted.watch(id, new FakeToken()));
        assertFalse("an unknown recording is not watched", restarted.watch("nobody", new FakeToken()));
    }

    // --- Mixed versions (round 3, point 3) ---------------------------------------------------
    @Test public void aHookBuiltBeforeRecordingIdsFinishesItsOwnRecording() throws Exception {
        CallRecordingRecord legacy = finalizer.begin(record("LEGACY", file("legacy.m4a", m4a(1), NOW), "recording", null), null);
        finalizer.begin(record("LEGACY", "com.whatsapp.w4b", file("business.m4a", m4a(1), NOW), "recording", null), null);
        assertNull("no writer token: the row gets no recording id", legacy.getRecordingId());
        CallRecordingRecord current = finalizer.begin(record("CURRENT", file("current.m4a", m4a(1), NOW), "recording", null), new FakeToken());
        assertNotNull(current.getRecordingId());
        assertEquals("a finish without an id never touches a row that has one",
                NOT_RECORDING, finalizer.finishCall("CURRENT", null, NOW, true, "com.whatsapp").getOutcome());
        assertEquals("a finish without an id needs its app", NOT_RECORDING, finalizer.finishCall("LEGACY", null, NOW, true).getOutcome());
        assertEquals(COMPLETED, finalizer.finishCall("LEGACY", null, NOW, true, "com.whatsapp.w4b").getOutcome());
        assertEquals("the same call id in Personal was not touched", COMPLETED, finalizer.finishCall("LEGACY", null, NOW, true, "com.whatsapp").getOutcome());
        assertEquals(COMPLETED, finalizer.finishCall("CURRENT", current.getRecordingId(), NOW, true).getOutcome());
    }

    // --- Identity and metadata (round 3, point 4) --------------------------------------------
    @Test public void recordingsOfTheSameCallNeverTouchEachOther() throws Exception {
        CallRecordingRecord first = record("CALL", file("one.m4a", m4a(1), NOW), "recording", "rec-1");
        assertTrue(store.begin(first));
        assertFalse("a call recording in the same app is never replaced",
                store.begin(record("CALL", new File(recordings, "x.m4a"), "recording", "rec-x")));
        assertEquals(COMPLETED, finalizer.finishCall("CALL", "rec-1", NOW, true).getOutcome());
        assertTrue("a finished call may be recorded again",
                store.begin(record("CALL", file("two.m4a", m4a(1), NOW), "recording", "rec-2")));
        FakeToken token = liveWriter("rec-2");
        assertEquals(NOT_RECORDING, finalizer.finishCall("CALL", "rec-1", NOW, true).getOutcome());
        assertEquals(NOT_RECORDING, finalizer.finishCall("CALL", null, NOW, true).getOutcome());
        assertFalse("a stale row snapshot does not update the newer row", store.setStatus(first, "completed", NOW, false));
        assertEquals("recording", store.findRecording("rec-2").getStatus());
        CallRecordingRecord kept = store.findRecording("rec-1");
        assertTrue("the earlier row and its metadata stay", kept != null && "completed".equals(kept.getStatus()) && "Sam".equals(kept.getContactName()));
        assertEquals("the newer writer is still watched", 0, token.unlinks);
    }

    @Test public void theSameCallIdInPersonalAndBusinessRecordsBoth() throws Exception {
        assertTrue(store.begin(record("SAME", "com.whatsapp", file("personal.m4a", m4a(1), NOW), "recording", "p-1")));
        assertTrue("WhatsApp Business may use the same call id",
                store.begin(record("SAME", "com.whatsapp.w4b", file("business.m4a", m4a(1), NOW), "recording", "b-1")));
        assertEquals(COMPLETED, finalizer.finishCall("SAME", "p-1", NOW, true).getOutcome());
        assertEquals(COMPLETED, finalizer.finishCall("SAME", "b-1", NOW, true).getOutcome());
    }

    @Test public void sidecarImportKeepsAnIndexedRecordingAsItIs() throws Exception {
        String id = beginRow("KEPT", file("kept.m4a", m4a(1), NOW), "recording");
        assertTrue(finalizer.writerDied(id));
        uptime += SETTLE;
        assertEquals(COMPLETED, only(finalizer.recoverInterrupted(), "KEPT").getOutcome());
        Files.write(new File(recordings, "kept.call.json").toPath(),
                "{\"call_id\":\"KEPT\",\"audio_file\":\"kept.m4a\",\"contact_name\":\"Other\"}".getBytes());
        file("new.m4a", m4a(1), NOW);
        Files.write(new File(recordings, "new.call.json").toPath(),
                "{\"call_id\":\"NEW\",\"audio_file\":\"new.m4a\",\"recovered\":true,\"recording_id\":\"side-1\"}".getBytes());
        store.importSidecars(recordings);
        CallRecordingRecord kept = store.findRecording(id);
        assertTrue("import never resets a recovered row", kept.getRecovered());
        assertEquals("Sam", kept.getContactName());
        CallRecordingRecord imported = store.findRecording("side-1");
        assertNotNull("a sidecar's recording id is kept", imported);
        assertTrue("a sidecar can mark a call recovered", imported.getRecovered() && "completed".equals(imported.getStatus()));
    }

    // --- Close and delete (round 3, point 5) -------------------------------------------------
    @Test public void onlyAProvenCloseIsAFinishProof() throws Exception {
        String id = beginRow("CLOSE", file("close.m4a", m4a(1), NOW), "recording");
        FakeToken token = liveWriter(id);
        CallRecordingFinalizer.Result result = finalizer.finishCall("CLOSE", id, NOW, false);
        assertEquals(WRITER_ALIVE, result.getOutcome());
        assertFalse(result.getRowChanged());
        assertEquals("the writer stays watched", 0, token.unlinks);
        uptime += 1000 * MINUTE;
        assertEquals(WRITER_ALIVE, only(finalizer.recoverInterrupted(), "CLOSE").getOutcome());
        token.die();
        assertTrue(finalizer.writerDied(id));
        uptime += SETTLE;
        assertEquals("the writer's death finishes it", COMPLETED, only(finalizer.recoverInterrupted(), "CLOSE").getOutcome());
        assertTrue(row("CLOSE").getRecovered());
    }

    @Test public void deleteRemovesOnlyTheNamedRecording() throws Exception {
        File first = file("first.m4a", m4a(1), NOW), second = file("second.m4a", m4a(1), NOW);
        String firstId = beginRow("FIRST", first, "completed");
        String secondId = beginRow("SECOND", second, "completed");
        CallRecordingFinalizer.Deletion wrong = finalizer.deleteRecording(first, secondId);
        assertFalse(wrong.getFileDeleted());
        assertFalse(wrong.getRowChanged());
        assertTrue("another recording's id deletes nothing", first.isFile());
        assertNotNull(store.findRecording(firstId));
        CallRecordingFinalizer.Deletion named = finalizer.deleteRecording(first, firstId);
        assertTrue(named.getFileDeleted());
        assertTrue(named.getRowChanged());
        assertNull(store.findRecording(firstId));
        CallRecordingFinalizer.Deletion legacy = finalizer.deleteRecording(second, null);
        assertTrue("clients built before recording ids still delete by name", legacy.getFileDeleted() && legacy.getRowChanged());
    }

    // --- Rollback, rejected finishes, wake-ups and labels (review 4) ------------------------
    @Test public void aFailedCreateLeavesNoRowWriterOrFileBehind() throws Exception {
        File audio = file("create.m4a", new byte[0], NOW);
        Binder broken = new Binder() {
            @Override public void linkToDeath(IBinder.DeathRecipient r, int flags) { throw new IllegalStateException("injected"); }
        };
        try {
            finalizer.begin(record("CREATE", audio, "recording", null), broken);
            fail("a failed writer registration reaches the provider");
        } catch (IllegalStateException expected) {
            // The provider replies null; the hook records nothing.
        }
        assertNull("the row is rolled back", row("CREATE"));
        assertFalse("the reserved file is removed", audio.exists());
        FakeToken token = new FakeToken();
        CallRecordingRecord retry = finalizer.begin(record("CREATE", file("create.m4a", new byte[0], NOW), "recording", null), token);
        assertNotNull("the next create for the call succeeds", retry);
        // The reply fails after the row was added: the provider abandons the recording.
        finalizer.abandon(retry);
        assertNull(row("CREATE"));
        assertFalse(audio.exists());
        assertEquals("its writer is no longer watched", 1, token.unlinks);
        assertNotNull(finalizer.begin(record("CREATE", file("create.m4a", new byte[0], NOW), "recording", null), new FakeToken()));
    }

    @Test public void aRejectedFinishChangesNoWriterAndNoRow() throws Exception {
        String id = beginRow("OWN", file("own.m4a", m4a(1), NOW), "recording");
        FakeToken token = liveWriter(id);
        assertEquals(NOT_RECORDING, finalizer.finishCall("OTHER", id, NOW, true).getOutcome());
        assertEquals("a finish for another call leaves this writer watched", 0, token.unlinks);
        assertEquals("recording", row("OWN").getStatus());
        token.die();
        assertEquals(List.of(id), deaths);
    }

    @Test public void aSweepWaitingOnAStoredDeadlineWakesUpAtIt() throws Exception {
        String id = beginRow("WAKE", file("wake.m4a", m4a(1), NOW), "recording");
        liveWriter(beginRow("ALIVE", file("alive.m4a", m4a(1), NOW), "recording"));
        assertTrue(finalizer.writerDied(id));
        uptime += 1_000;
        // The provider restarted before the deadline; only the stored proof is left.
        CallRecordingFinalizer restarted = newFinalizer(new CallRecordingWriters(deaths::add));
        assertEquals(WRITER_ALIVE, only(restarted.recoverInterrupted(), "WAKE").getOutcome());
        assertEquals("one wake-up at the stored deadline, none for a live writer", List.of(id + "@" + (SETTLE - 1_000)), wakes);
        uptime += SETTLE - 1_000;
        assertEquals(COMPLETED, restarted.finishDeadWriter(id).getOutcome());
    }

    // --- Review 5 --------------------------------------------------------------------------
    @Test public void aLegacyFinishWhoseUpdateFailsStillStoresItsProof() throws Exception {
        finalizer.begin(record("OLD", file("old.m4a", m4a(1), NOW), "recording", null), null);
        failStatusUpdates("ABORT, 'injected'");
        assertEquals(ERROR, finalizer.finishCall("OLD", null, NOW, true, "com.whatsapp").getOutcome());
        sql("DROP TRIGGER fail_status");
        assertEquals("the next sweep in the same boot finishes it", COMPLETED, only(finalizer.recoverInterrupted(), "OLD").getOutcome());
    }

    @Test public void aFailedRewatchKeepsTheOldWatch() throws Exception {
        String id = beginRow("REWATCH", file("rewatch.m4a", m4a(1), NOW), "recording");
        FakeToken old = liveWriter(id);
        Binder broken = new Binder() {
            @Override public void linkToDeath(IBinder.DeathRecipient r, int flags) { throw new IllegalStateException("injected"); }
        };
        assertThrows(IllegalStateException.class, () -> finalizer.watch(id, broken));
        assertEquals("the old link stays until a new one exists", 0, old.unlinks);
        old.die();
        assertEquals(List.of(id), deaths);
    }

    @Test public void repeatedSweepsAskForOneWakePerDeadline() throws Exception {
        String id = beginRow("WAIT", file("wait.m4a", m4a(1), NOW), "recording");
        assertTrue(finalizer.writerDied(id));
        for (int i = 0; i < 100; i++) only(finalizer.recoverInterrupted(), "WAIT");
        assertEquals(1, wakes.size());
        uptime += SETTLE;
        assertEquals(COMPLETED, finalizer.finishDeadWriter(id).getOutcome());
    }

    @Test public void aRepeatedDeathNeverMovesTheStoredDeadline() throws Exception {
        String id = beginRow("TWICE", file("twice.m4a", m4a(1), NOW), "recording");
        assertTrue(finalizer.writerDied(id));
        long deadline = row("TWICE").getWriterDoneAt();
        uptime += 3_000;
        assertTrue(finalizer.writerDied(id));
        assertEquals(deadline, (long) row("TWICE").getWriterDoneAt());
    }

    @Test public void aHookNamesOnlyRowsOfItsOwnAppCallAndBoot() throws Exception {
        File audio = file("mine.m4a", m4a(1), NOW);
        String id = beginRow("MINE", audio, "recording");
        FakeToken token = liveWriter(id);
        assertEquals(NOT_RECORDING, finalizer.finishCall("MINE", id, NOW, true, "com.whatsapp.w4b").getOutcome());
        assertFalse(finalizer.watch(id, new FakeToken(), "com.whatsapp.w4b"));
        assertFalse(finalizer.deleteRecording(audio, id, "com.whatsapp.w4b", "MINE").getFileDeleted());
        assertFalse(finalizer.deleteRecording(audio, id, "com.whatsapp", "OTHER").getFileDeleted());
        boot = "boot-b";
        assertFalse("a row from another boot", finalizer.watch(id, new FakeToken(), "com.whatsapp"));
        boot = "boot-a";
        assertEquals(0, token.unlinks);
        assertEquals(COMPLETED, finalizer.finishCall("MINE", id, NOW, true, "com.whatsapp").getOutcome());
    }

    @Test public void aDeleteByNameStopsWatchingTheDeletedWriter() throws Exception {
        File audio = file("named.m4a", m4a(1), NOW);
        FakeToken token = liveWriter(beginRow("NAMED", audio, "recording"));
        CallRecordingFinalizer.Deletion deletion = finalizer.deleteRecording(audio, null);
        assertTrue(deletion.getFileDeleted() && deletion.getRowChanged());
        assertEquals("a delete without a recording id finds the row by its path", 1, token.unlinks);
    }

    @Test public void onlyAPlayableRecoveredRecordingIsLabelledRecovered() throws Exception {
        String id = beginRow("BAD", file("bad.m4a", m4aCut(), NOW), "recording");
        assertTrue(finalizer.writerDied(id));
        uptime += SETTLE;
        assertEquals(FAILED_KEPT, only(finalizer.recoverInterrupted(), "BAD").getOutcome());
        assertFalse("a failed recovery is not labelled Recovered", row("BAD").getShowsRecovered());
        file("bad.m4a", m4a(1), NOW);
        assertEquals(COMPLETED, only(finalizer.recoverInterrupted(), "BAD").getOutcome());
        assertTrue("its file completed later, so now it is", row("BAD").getShowsRecovered());
    }

    // --- Media verdicts as the finalizer applies them --------------------------------------
    @Test public void filesAreKeptUnlessTheyProvablyHoldNoAudio() throws Exception {
        // notable.m4a: a sound track with no sample table (review 5: deleted before).
        byte[][] bytes = {opus(1), opus(0), new byte[0], m4aCut(), concat(m4aCut(), box("moov")),
                "not a container".getBytes(), java.util.Arrays.copyOf(opus(1), opus(1).length - 10),
                mp4(new byte[0], box("trak", box("mdia", hdlr("soun"), box("minf"))))};
        String[] names = {"short.opus", "empty.opus", "zero.m4a", "cut.m4a", "bare.m4a", "junk.opus", "cut.opus", "notable.m4a"};
        CallRecordingFinalizer.Outcome[] expected = {COMPLETED, DISCARDED, DISCARDED, FAILED_KEPT, FAILED_KEPT, FAILED_KEPT, FAILED_KEPT, FAILED_KEPT};
        for (int i = 0; i < names.length; i++) {
            File audio = file(names[i], bytes[i], NOW);
            beginRow("U" + i, audio, "recording");
            CallRecordingFinalizer.Result result = finish("U" + i);
            boolean discarded = expected[i] == DISCARDED;
            assertEquals(names[i], expected[i], result.getOutcome());
            assertTrue(names[i], result.getRowChanged());
            assertEquals(names[i], discarded ? List.of(audio.getAbsolutePath()) : List.of(), result.getDeleted());
            assertEquals(names[i], !discarded, audio.isFile());
            if (!discarded) assertArrayEquals(names[i], bytes[i], Files.readAllBytes(audio.toPath()));
            assertEquals(names[i], expected[i] == COMPLETED ? "completed" : "failed", row("U" + i).getStatus());
        }
    }

    // --- Honest results under SQLite and file failures --------------------------------------
    @Test public void anUnchangedRowIsNeverReportedAsSuccess() throws Exception {
        beginRow("IGN", file("ign.m4a", m4a(1), NOW), "recording");
        failStatusUpdates("IGNORE");
        CallRecordingFinalizer.Result result = finish("IGN");
        assertEquals(ERROR, result.getOutcome());
        assertFalse(result.getSucceeded());
        assertFalse(result.getRowChanged());
        assertEquals("recording", row("IGN").getStatus());
    }

    @Test public void aFailedRowUpdateDeletesNothingAndTheNextSweepFinishes() throws Exception {
        FakeToken writer = liveWriter(beginRow("RETRY", file("retry.m4a", m4a(1), NOW), "recording"));
        File none = file("none.opus", opus(0), NOW);
        beginRow("NONE", none, "recording");
        failStatusUpdates("ABORT, 'injected'");
        assertEquals(ERROR, finish("RETRY").getOutcome());
        CallRecordingFinalizer.Result result = finish("NONE");
        assertEquals(ERROR, result.getOutcome());
        assertTrue(result.getDeleted().isEmpty());
        assertTrue("the file stays while its row could not change", none.isFile());
        assertEquals("recording", row("RETRY").getStatus());
        assertEquals("the writer stays watched while its row could not change", 0, writer.unlinks);
        assertNotNull(writer.recipient);
        sql("DROP TRIGGER fail_status");
        List<CallRecordingFinalizer.Result> results = finalizer.recoverInterrupted();
        assertEquals("no waiting: the writer said it finished", COMPLETED, only(results, "RETRY").getOutcome());
        assertEquals("a finished row stops watching its writer", 1, writer.unlinks);
        assertEquals(DISCARDED, only(results, "NONE").getOutcome());
    }

    @Test public void aFileThatCannotBeDeletedIsReportedAsKept() throws Exception {
        File audio = file("stuck.opus", opus(0), NOW);
        beginRow("STUCK", audio, "recording");
        assertTrue(recordings.setWritable(false));
        CallRecordingFinalizer.Result result = finish("STUCK");
        assertEquals(FAILED_KEPT, result.getOutcome());
        assertTrue(result.getDeleted().isEmpty());
        assertEquals(audio.getAbsolutePath(), result.getPath());
        assertTrue(audio.isFile());
        assertEquals("failed", row("STUCK").getStatus());
    }

    @Test public void deleteKeepsTheRowWhenTheFileStaysAndReportsBoth() throws Exception {
        File audio = file("del.m4a", m4a(1), NOW);
        String id = beginRow("DEL", audio, "completed");
        assertTrue(recordings.setWritable(false));
        CallRecordingFinalizer.Deletion stuck = finalizer.deleteRecording(audio, id);
        assertFalse(stuck.getFileDeleted());
        assertFalse(stuck.getRowChanged());
        assertTrue(audio.isFile());
        assertNotNull(row("DEL"));
        assertTrue(recordings.setWritable(true));
        sql("CREATE TRIGGER fail_delete BEFORE DELETE ON call_recordings BEGIN SELECT RAISE(ABORT, 'injected'); END");
        CallRecordingFinalizer.Deletion rowKept = finalizer.deleteRecording(audio, id);
        assertTrue(rowKept.getFileDeleted());
        assertFalse(rowKept.getRowChanged());
        assertFalse(audio.exists());
        sql("DROP TRIGGER fail_delete");
        CallRecordingFinalizer.Deletion rowOnly = finalizer.deleteRecording(audio, id);
        assertFalse(rowOnly.getFileDeleted());
        assertTrue("a row without its file is removed", rowOnly.getRowChanged());
        assertNull(row("DEL"));
    }

    // --- Sweep robustness and plain results -----------------------------------------------
    @Test public void unsupportedOrBrokenRowIsSkippedAndTheSweepGoesOn() throws Exception {
        assertTrue(finalizer.writerDied(beginRow("WAV", file("old.wav", new byte[100], NOW), "recording")));
        assertTrue(finalizer.writerDied(beginRow("GOOD", file("good.m4a", m4a(1), NOW), "recording")));
        uptime += SETTLE;
        List<CallRecordingFinalizer.Result> results = finalizer.recoverInterrupted();
        assertEquals(ERROR, only(results, "WAV").getOutcome());
        assertEquals("recording", row("WAV").getStatus());
        assertTrue(new File(recordings, "old.wav").isFile());
        assertEquals(COMPLETED, only(results, "GOOD").getOutcome());
        assertEquals("the errored row keeps its proof for the next sweep", ERROR, only(finalizer.recoverInterrupted(), "WAV").getOutcome());
    }

    @Test public void finishReportsUnknownFinishedAndMissingRecordings() throws Exception {
        beginRow("ONCE", file("once.m4a", m4a(1), NOW), "recording");
        assertTrue(finish("ONCE").getSucceeded());
        CallRecordingFinalizer.Result again = finish("ONCE");
        assertEquals(NOT_RECORDING, again.getOutcome());
        assertFalse(again.getRowChanged());
        assertFalse(again.getSucceeded());
        assertEquals(NOT_RECORDING, finalizer.finishCall("NOBODY", "x", NOW, true).getOutcome());
        beginRow("GONE", new File(recordings, "gone.m4a"), "recording");
        CallRecordingFinalizer.Result missing = finish("GONE");
        assertEquals(MISSING, missing.getOutcome());
        assertTrue(missing.getRowChanged());
        assertEquals("failed", row("GONE").getStatus());
    }

    // --- Store: upgrade and sidecars ------------------------------------------------------
    @Test public void upgradeFromVersionOneKeepsRows() throws Exception {
        store.close();
        context.deleteDatabase(NAME);
        SQLiteDatabase db = context.openOrCreateDatabase(NAME, Context.MODE_PRIVATE, null);
        db.execSQL("CREATE TABLE call_recordings (call_id TEXT PRIMARY KEY NOT NULL, contact_jid TEXT,"
                + "contact_name TEXT NOT NULL, direction TEXT NOT NULL CHECK(direction IN ('incoming','outgoing','unknown')),"
                + "target_package TEXT NOT NULL, started_at INTEGER NOT NULL, ended_at INTEGER,"
                + "recording_path TEXT NOT NULL UNIQUE,"
                + "status TEXT NOT NULL CHECK(status IN ('recording','completed','failed')))");
        db.execSQL("CREATE INDEX call_recordings_started_at ON call_recordings(started_at DESC)");
        db.execSQL("INSERT INTO call_recordings VALUES('V1-DONE','1@s.whatsapp.net','Sam','outgoing','com.whatsapp',100,200,'/x/a.m4a','completed')");
        db.execSQL("INSERT INTO call_recordings VALUES('V1-OPEN','2@s.whatsapp.net','Kim','incoming','com.whatsapp.w4b',300,NULL,'"
                + file("b.m4a", m4a(1), NOW).getAbsolutePath() + "','recording')");
        db.execSQL("INSERT INTO call_recordings VALUES('V1-STUCK','3@s.whatsapp.net','Lee','incoming','com.whatsapp',250,NULL,'"
                + file("s.m4a", m4a(1), NOW).getAbsolutePath() + "','recording')");
        db.setVersion(1);
        db.close();
        openStore();
        assertEquals(3, store.all().size());
        CallRecordingRecord row = row("V1-OPEN");
        assertEquals("recording", row.getStatus());
        assertEquals("Kim", row.getContactName());
        assertNull(row.getEndedAt());
        assertFalse(row.getRecovered());
        assertNull(row.getRecordingId());
        assertEquals(Long.valueOf(200), row("V1-DONE").getEndedAt());
        SQLiteDatabase after = store.getReadableDatabase();
        assertEquals(2, after.getVersion());
        try {
            after.execSQL("INSERT INTO call_recordings(call_id,contact_name,direction,target_package,started_at,recording_path,status)"
                    + " VALUES('BAD','x','incoming','p',1,'/x/c.m4a','bogus')");
            fail("the status CHECK constraint was lost in the upgrade");
        } catch (SQLiteConstraintException expected) {
            // The upgrade keeps every constraint but the per-call key.
        }
        assertTrue("the upgraded table keys rows by recording, not by call",
                store.begin(record("V1-OPEN", file("c.m4a", m4a(1), NOW), "recording", "after-upgrade")));
        assertEquals("an old row has no proof that its writer is gone", WRITER_ALIVE, only(finalizer.recoverInterrupted(), "V1-OPEN").getOutcome());
        assertEquals("a hook built before recording ids can still finish its own row",
                COMPLETED, finalizer.finishCall("V1-OPEN", null, 400, true, "com.whatsapp.w4b").getOutcome());
        boot = "boot-b";
        assertEquals("a row stuck before the update finishes after the next reboot",
                COMPLETED, only(finalizer.recoverInterrupted(), "V1-STUCK").getOutcome());
    }
}
