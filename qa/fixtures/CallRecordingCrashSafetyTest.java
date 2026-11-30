package com.waenhancer.calls;

import android.content.Context;
import android.database.Cursor;
import android.database.sqlite.SQLiteConstraintException;
import android.database.sqlite.SQLiteDatabase;
import android.os.Binder;
import android.os.IBinder;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.lang.reflect.Constructor;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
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
import static com.waenhancer.calls.RecordingMedia.Verdict.*;
import static org.junit.Assert.*;

/** Production index, media checks, registry and finalizer on Android SQLite with real files.
 * Containers are synthetic; SQLite failures come from triggers, file failures from a read-only folder. */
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
    private final List<String> deaths = new ArrayList<>();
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
        Constructor<CallRecordingStore> constructor = CallRecordingStore.class.getDeclaredConstructor(Context.class);
        constructor.setAccessible(true);
        store = constructor.newInstance(context);
        finalizer = newFinalizer();
    }

    /** A finalizer as a fresh provider process would build it: same database, empty registry. */
    private CallRecordingFinalizer newFinalizer() {
        return new CallRecordingFinalizer(store, writers, () -> NOW, () -> uptime, () -> boot);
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

    // --- Synthetic containers -------------------------------------------------------------
    static byte[] box(String type, byte[]... body) {
        byte[] content = concat(body);
        byte[] out = new byte[8 + content.length];
        for (int i = 0; i < 4; i++) out[i] = (byte) (out.length >>> (24 - 8 * i));
        for (int i = 0; i < 4; i++) out[4 + i] = (byte) type.charAt(i);
        System.arraycopy(content, 0, out, 8, content.length);
        return out;
    }

    static byte[] concat(byte[]... parts) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        for (byte[] part : parts) out.write(part, 0, part.length);
        return out.toByteArray();
    }

    /** A moov box with one track whose sample table lists {@code samples} samples. */
    static byte[] moov(int samples) {
        byte[] stsz = box("stsz", new byte[]{0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, (byte) samples});
        return box("moov", box("mvhd", new byte[100]), box("trak", box("mdia", box("minf", box("stbl", stsz)))));
    }

    /** ftyp, mdat and, when finished, moov with one sample: the layout MediaRecorder writes in stop(). */
    static byte[] mp4(boolean finished) {
        byte[] head = concat(box("ftyp", "M4A \0\0\0\0".getBytes()), box("mdat", new byte[400]));
        return finished ? concat(head, moov(1)) : head;
    }

    static byte[] oggPage(long granule, byte[] body) {
        int segments = body.length / 255 + 1;
        byte[] page = new byte[27 + segments + body.length];
        page[0] = 'O'; page[1] = 'g'; page[2] = 'g'; page[3] = 'S';
        for (int i = 0; i < 8; i++) page[6 + i] = (byte) (granule >>> (8 * i));
        page[26] = (byte) segments;
        for (int i = 0; i < segments; i++) page[27 + i] = (byte) (i < segments - 1 ? 255 : body.length % 255);
        System.arraycopy(body, 0, page, 27 + segments, body.length);
        return page;
    }

    /** OpusHead and OpusTags followed by {@code audioPages} pages of one 40-byte packet each. */
    static byte[] ogg(int audioPages) {
        byte[] out = concat(oggPage(0, concat("OpusHead".getBytes(), new byte[11])), oggPage(0, concat("OpusTags".getBytes(), new byte[8])));
        for (int i = 1; i <= audioPages; i++) out = concat(out, oggPage(960L * i, new byte[40]));
        return out;
    }

    private File file(String name, byte[] bytes, long modified) throws IOException {
        File file = new File(recordings, name);
        Files.write(file.toPath(), bytes);
        assertTrue(file.setLastModified(modified));
        return file;
    }

    private CallRecordingRecord record(String callId, File file, String status, String recordingId) {
        return new CallRecordingRecord(callId, "1@s.whatsapp.net", "Sam", "outgoing", "com.whatsapp",
                BOOT + MINUTE, null, file.getAbsolutePath(), status, false, recordingId, boot, null);
    }

    /** Adds a row whose recording id is {@code callId + "-r"}, started in the current boot. */
    private String beginRow(String callId, File file, String status) {
        assertTrue(store.begin(record(callId, file, status, callId + "-r")));
        return callId + "-r";
    }

    private CallRecordingRecord row(String callId) { return store.find(callId); }

    private CallRecordingFinalizer.Result only(List<CallRecordingFinalizer.Result> results, String callId) {
        for (CallRecordingFinalizer.Result result : results) if (result.getCallId().equals(callId)) return result;
        fail("no result for " + callId);
        return null;
    }

    private CallRecordingFinalizer.Result finish(String callId) { return finalizer.finishCall(callId, callId + "-r", NOW); }

    // --- Writer proof: settle after death (review point 1) and unknown writers (point 5) ----
    @Test public void liveWriterIsNeverFinalizedEvenWhenItsFileLooksAbandoned() throws Exception {
        File stale = file("live.m4a", mp4(false), BOOT - MINUTE);
        FakeToken token = liveWriter(beginRow("LIVE", stale, "recording"));
        CallRecordingFinalizer.Result result = only(finalizer.recoverInterrupted(), "LIVE");
        assertEquals(WRITER_ALIVE, result.getOutcome());
        assertFalse(result.getRowChanged());
        assertEquals("no death is stored", WRITER_ALIVE, finalizer.finishDeadWriter("LIVE-r").getOutcome());
        assertEquals("recording", row("LIVE").getStatus());
        assertArrayEquals(mp4(false), Files.readAllBytes(stale.toPath()));
        assertEquals(0, token.unlinks);
    }

    @Test public void deadWriterIsFinalizedOnlyAfterTheSettleTimeFromItsDeath() throws Exception {
        File audio = file("dead.m4a", mp4(false), NOW - 5_000);
        String id = beginRow("DEAD", audio, "recording");
        liveWriter(id).die();
        assertEquals(List.of(id), deaths);
        assertTrue("the death is stored in the row", finalizer.writerDied(id));
        uptime += SETTLE - 1;
        assertEquals("a sweep during the settle time waits", WRITER_ALIVE, only(finalizer.recoverInterrupted(), "DEAD").getOutcome());
        assertEquals(WRITER_ALIVE, finalizer.finishDeadWriter(id).getOutcome());
        assertEquals("recording", row("DEAD").getStatus());
        assertArrayEquals(mp4(false), Files.readAllBytes(audio.toPath()));
        // MediaServer finished the file; a provider restarted meanwhile still has the stored proof.
        file("dead.m4a", mp4(true), NOW - 4_000);
        uptime += 1;
        CallRecordingFinalizer.Result result = newFinalizer().finishDeadWriter(id);
        assertEquals(COMPLETED, result.getOutcome());
        assertTrue(result.getSucceeded());
        assertTrue(row("DEAD").getRecovered());
        assertEquals(Long.valueOf(NOW - 4_000), row("DEAD").getEndedAt());
    }

    @Test public void failedRowIsCompletedOnceItsKeptFileHoldsAudio() throws Exception {
        beginRow("LATE", file("late.m4a", mp4(false), NOW), "recording");
        assertEquals(FAILED_KEPT, finish("LATE").getOutcome());
        file("late.m4a", mp4(true), NOW);
        CallRecordingFinalizer.Result result = only(finalizer.recoverInterrupted(), "LATE");
        assertEquals(COMPLETED, result.getOutcome());
        assertTrue(result.getRowChanged());
        assertEquals("completed", row("LATE").getStatus());
        assertTrue(row("LATE").getRecovered());
        assertTrue("a failed row that changes nothing is not listed", finalizer.recoverInterrupted().isEmpty());
    }

    @Test public void unknownWriterIsNeverFinalizedHoweverOldItsFile() throws Exception {
        beginRow("OLD", file("old.m4a", mp4(true), BOOT - 30 * 24 * 60 * MINUTE), "recording");
        uptime = 1000 * 24 * 60 * MINUTE;
        assertEquals(WRITER_ALIVE, only(finalizer.recoverInterrupted(), "OLD").getOutcome());
        boot = null;
        assertEquals("an unreadable boot id proves nothing", WRITER_ALIVE, only(newFinalizer().recoverInterrupted(), "OLD").getOutcome());
        assertEquals("recording", row("OLD").getStatus());
        boot = "boot-b";
        assertEquals("another boot proves the writer gone", COMPLETED, only(newFinalizer().recoverInterrupted(), "OLD").getOutcome());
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

    // --- Recording identity (point 2) -----------------------------------------------------
    @Test public void staleFinishNeverTouchesANewerRecordingOfTheSameCall() throws Exception {
        CallRecordingRecord first = record("CALL", file("one.m4a", mp4(true), NOW), "recording", "rec-1");
        assertTrue(store.begin(first));
        assertFalse("a row still recording is never replaced",
                store.begin(record("CALL", new File(recordings, "x.m4a"), "recording", "rec-x")));
        assertEquals(COMPLETED, finalizer.finishCall("CALL", "rec-1", NOW).getOutcome());
        assertTrue("a finished row of the call may be replaced",
                store.begin(record("CALL", file("two.m4a", mp4(true), NOW), "recording", "rec-2")));
        FakeToken token = liveWriter("rec-2");
        assertEquals(NOT_RECORDING, finalizer.finishCall("CALL", "rec-1", NOW).getOutcome());
        assertEquals(NOT_RECORDING, finalizer.finishCall("CALL", null, NOW).getOutcome());
        assertFalse("a stale row snapshot does not update the newer row", store.setStatus(first, "completed", NOW, false));
        assertEquals("recording", row("CALL").getStatus());
        assertEquals("rec-2", row("CALL").getRecordingId());
        assertEquals("the newer writer is still watched", 0, token.unlinks);
    }

    // --- Media checks: real audio, keep what is uncertain (point 3) ------------------------
    private RecordingMedia.Verdict media(String name, byte[] bytes) throws IOException {
        return RecordingMedia.check(file(name, bytes, NOW));
    }

    @Test public void mp4NeedsASampleTableWithAudio() throws Exception {
        byte[] ftyp = box("ftyp", new byte[8]), whole = mp4(true), oversized = box("ftyp", new byte[8]);
        oversized[3] = (byte) 0x7F;
        assertEquals(PLAYABLE, media("ok.m4a", mp4(true)));
        assertEquals("an empty moov box has no audio", INVALID, media("bare.m4a", box("moov")));
        assertEquals(INVALID, media("emptymoov.m4a", concat(mp4(false), box("moov"))));
        assertEquals("indexed samples, no mdat bytes", INVALID, media("nomdat.m4a", concat(ftyp, moov(1))));
        assertEquals("no samples, no mdat bytes", NO_AUDIO, media("zero.m4a", concat(ftyp, box("mdat"), moov(0))));
        assertEquals("no samples, but mdat bytes", INVALID, media("unindexed.m4a", concat(mp4(false), moov(0))));
        assertEquals(INVALID, media("short.m4a", Arrays.copyOf(whole, whole.length - 1)));
        assertEquals(INVALID, media("big.m4a", oversized));
        assertEquals(NO_AUDIO, media("zero-bytes.m4a", new byte[0]));
    }

    @Test public void oggNeedsACompleteAudioPacketAndKeepsWhatItCannotJudge() throws Exception {
        byte[] head = oggPage(0, concat("OpusHead".getBytes(), new byte[11]));
        // One page with one 255-byte segment: the packet goes on in a page that never came.
        byte[] page = oggPage(960, new byte[255]);
        byte[] open = concat(Arrays.copyOf(page, 28), Arrays.copyOfRange(page, 29, page.length));
        open[26] = 1;
        assertEquals(PLAYABLE, media("one.opus", ogg(1)));
        assertEquals(NO_AUDIO, media("headers.opus", ogg(0)));
        assertEquals("an empty page with a positive granule has no audio", NO_AUDIO, media("emptypage.opus", concat(ogg(0), oggPage(960, new byte[0]))));
        assertEquals("a truncated page may hold audio", INVALID, media("cut.opus", Arrays.copyOf(ogg(1), ogg(1).length - 10)));
        assertEquals("one complete page, then a truncated one", INVALID, media("cuthead.opus", concat(head, Arrays.copyOf(head, 20))));
        assertEquals("an unfinished packet still holds audio bytes", INVALID, media("open.opus", concat(ogg(0), open)));
        assertEquals("not Opus", INVALID, media("vorbis.opus", oggPage(0, "\u0001vorbis-header".getBytes())));
        assertEquals(NO_AUDIO, media("zero.opus", new byte[0]));
    }

    @Test public void filesAreKeptUnlessTheyProvablyHoldNoAudio() throws Exception {
        byte[][] bytes = {ogg(1), ogg(0), new byte[0], mp4(false), concat(mp4(false), box("moov")),
                "not a container".getBytes(), Arrays.copyOf(ogg(1), ogg(1).length - 10)};
        String[] names = {"short.opus", "empty.opus", "zero.m4a", "cut.m4a", "bare.m4a", "junk.opus", "cut.opus"};
        CallRecordingFinalizer.Outcome[] expected = {COMPLETED, DISCARDED, DISCARDED, FAILED_KEPT, FAILED_KEPT, FAILED_KEPT, FAILED_KEPT};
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

    // --- Honest results under SQLite and file failures (point 4) ---------------------------
    @Test public void anUnchangedRowIsNeverReportedAsSuccess() throws Exception {
        beginRow("IGN", file("ign.m4a", mp4(true), NOW), "recording");
        failStatusUpdates("IGNORE");
        CallRecordingFinalizer.Result result = finish("IGN");
        assertEquals(ERROR, result.getOutcome());
        assertFalse(result.getSucceeded());
        assertFalse(result.getRowChanged());
        assertEquals("recording", row("IGN").getStatus());
    }

    @Test public void aFailedRowUpdateDeletesNothingAndTheNextSweepFinishes() throws Exception {
        liveWriter(beginRow("RETRY", file("retry.m4a", mp4(true), NOW), "recording"));
        File none = file("none.opus", ogg(0), NOW);
        beginRow("NONE", none, "recording");
        failStatusUpdates("ABORT, 'injected'");
        assertEquals(ERROR, finish("RETRY").getOutcome());
        CallRecordingFinalizer.Result result = finish("NONE");
        assertEquals(ERROR, result.getOutcome());
        assertTrue(result.getDeleted().isEmpty());
        assertTrue("the file stays while its row could not change", none.isFile());
        assertEquals("recording", row("RETRY").getStatus());
        sql("DROP TRIGGER fail_status");
        List<CallRecordingFinalizer.Result> results = newFinalizer().recoverInterrupted();
        assertEquals("no waiting: the writer said it finished", COMPLETED, only(results, "RETRY").getOutcome());
        assertEquals(DISCARDED, only(results, "NONE").getOutcome());
    }

    @Test public void aFileThatCannotBeDeletedIsReportedAsKept() throws Exception {
        File audio = file("stuck.opus", ogg(0), NOW);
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
        File audio = file("del.m4a", mp4(true), NOW);
        beginRow("DEL", audio, "completed");
        assertTrue(recordings.setWritable(false));
        CallRecordingFinalizer.Deletion stuck = finalizer.deleteRecording(audio);
        assertFalse(stuck.getFileDeleted());
        assertFalse(stuck.getRowChanged());
        assertTrue(audio.isFile());
        assertNotNull(row("DEL"));
        assertTrue(recordings.setWritable(true));
        sql("CREATE TRIGGER fail_delete BEFORE DELETE ON call_recordings BEGIN SELECT RAISE(ABORT, 'injected'); END");
        CallRecordingFinalizer.Deletion rowKept = finalizer.deleteRecording(audio);
        assertTrue(rowKept.getFileDeleted());
        assertFalse(rowKept.getRowChanged());
        assertFalse(audio.exists());
        sql("DROP TRIGGER fail_delete");
        CallRecordingFinalizer.Deletion rowOnly = finalizer.deleteRecording(audio);
        assertFalse(rowOnly.getFileDeleted());
        assertTrue("a row without its file is removed", rowOnly.getRowChanged());
        assertNull(row("DEL"));
    }

    // --- Sweep robustness and plain results -----------------------------------------------
    @Test public void unsupportedOrBrokenRowIsSkippedAndTheSweepGoesOn() throws Exception {
        assertTrue(finalizer.writerDied(beginRow("WAV", file("old.wav", new byte[100], NOW), "recording")));
        assertTrue(finalizer.writerDied(beginRow("GOOD", file("good.m4a", mp4(true), NOW), "recording")));
        uptime += SETTLE;
        List<CallRecordingFinalizer.Result> results = finalizer.recoverInterrupted();
        assertEquals(ERROR, only(results, "WAV").getOutcome());
        assertEquals("recording", row("WAV").getStatus());
        assertTrue(new File(recordings, "old.wav").isFile());
        assertEquals(COMPLETED, only(results, "GOOD").getOutcome());
        assertEquals("the errored row keeps its proof for the next sweep", ERROR, only(finalizer.recoverInterrupted(), "WAV").getOutcome());
    }

    @Test public void finishReportsUnknownFinishedAndMissingRecordings() throws Exception {
        beginRow("ONCE", file("once.m4a", mp4(true), NOW), "recording");
        assertTrue(finish("ONCE").getSucceeded());
        CallRecordingFinalizer.Result again = finish("ONCE");
        assertEquals(NOT_RECORDING, again.getOutcome());
        assertFalse(again.getRowChanged());
        assertFalse(again.getSucceeded());
        assertEquals(NOT_RECORDING, finalizer.finishCall("NOBODY", "x", NOW).getOutcome());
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
                + file("b.m4a", mp4(true), NOW).getAbsolutePath() + "','recording')");
        db.setVersion(1);
        db.close();
        openStore();
        assertEquals(2, store.all().size());
        CallRecordingRecord row = row("V1-OPEN");
        assertEquals("recording", row.getStatus());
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
            // The upgrade only adds columns.
        }
        assertEquals("an old row has no proof that its writer is gone", WRITER_ALIVE, only(finalizer.recoverInterrupted(), "V1-OPEN").getOutcome());
        assertEquals("a hook built before recording ids can still finish its own row",
                COMPLETED, finalizer.finishCall("V1-OPEN", null, 400).getOutcome());
    }

    @Test public void sidecarCanMarkACallRecovered() throws Exception {
        file("rescued.m4a", mp4(true), NOW);
        file("plain.m4a", mp4(true), NOW);
        Files.write(new File(recordings, "rescued.call.json").toPath(),
                ("{\"call_id\":\"R\",\"audio_file\":\"rescued.m4a\",\"contact_name\":\"Rae\",\"direction\":\"incoming\","
                        + "\"target_package\":\"com.whatsapp\",\"started_at\":10,\"ended_at\":20,\"recovered\":true}").getBytes());
        Files.write(new File(recordings, "plain.call.json").toPath(),
                "{\"call_id\":\"P\",\"audio_file\":\"plain.m4a\",\"contact_name\":\"Pat\"}".getBytes());
        store.importSidecars(recordings);
        assertTrue(row("R").getRecovered());
        assertEquals("completed", row("R").getStatus());
        assertFalse(row("P").getRecovered());
    }
}
