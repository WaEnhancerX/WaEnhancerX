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
import static org.junit.Assert.*;

/**
 * Runs the production index, container checks, writer registry and finalizer on Android's
 * SQLiteOpenHelper with real files. Containers are synthetic byte layouts, not encoded audio.
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = {24, 34}, manifest = Config.NONE)
public class CallRecordingCrashSafetyTest {
    private static final String NAME = "call_recordings.db";
    private static final long BOOT = 1_800_000_000_000L;
    private static final long NOW = BOOT + 24 * 60 * 60_000L;
    private static final long MINUTE = 60_000L;

    @Rule public TemporaryFolder folder = new TemporaryFolder();
    private Context context;
    private CallRecordingStore store;
    private File recordings;
    private CallRecordingWriters writers;
    private CallRecordingFinalizer finalizer;
    private final List<String> deaths = new ArrayList<>();

    /** A token whose death the test triggers. */
    static final class FakeToken extends Binder {
        IBinder.DeathRecipient recipient;
        boolean alive = true;
        int unlinks;

        @Override public void linkToDeath(IBinder.DeathRecipient r, int flags) { recipient = r; }
        @Override public boolean unlinkToDeath(IBinder.DeathRecipient r, int flags) { unlinks++; recipient = null; return true; }
        @Override public boolean isBinderAlive() { return alive; }
        void die() { alive = false; recipient.binderDied(); }
    }

    @Before public void before() throws Exception {
        context = RuntimeEnvironment.getApplication();
        context.deleteDatabase(NAME);
        recordings = folder.newFolder("CallRecordings");
        writers = new CallRecordingWriters(deaths::add);
    }

    @After public void after() {
        if (store != null) store.close();
        context.deleteDatabase(NAME);
    }

    private void openStore() throws Exception {
        Constructor<CallRecordingStore> constructor = CallRecordingStore.class.getDeclaredConstructor(Context.class);
        constructor.setAccessible(true);
        store = constructor.newInstance(context);
        finalizer = new CallRecordingFinalizer(store, writers, () -> NOW, () -> BOOT);
    }

    private FakeToken liveWriter(String callId) {
        FakeToken token = new FakeToken();
        writers.register(callId, token);
        return token;
    }

    private void deadWriter(String callId) {
        liveWriter(callId).die();
    }

    // --- Synthetic containers -------------------------------------------------------------

    static byte[] box(String type, byte[] body) {
        int size = 8 + body.length;
        byte[] out = new byte[size];
        out[0] = (byte) (size >>> 24); out[1] = (byte) (size >>> 16); out[2] = (byte) (size >>> 8); out[3] = (byte) size;
        for (int i = 0; i < 4; i++) out[4 + i] = (byte) type.charAt(i);
        System.arraycopy(body, 0, out, 8, body.length);
        return out;
    }

    static byte[] concat(byte[]... parts) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        for (byte[] part : parts) out.write(part, 0, part.length);
        return out.toByteArray();
    }

    /** ftyp, mdat and, when finished, moov: the layout MediaRecorder writes in stop(). */
    static byte[] mp4(boolean finished) {
        byte[] head = concat(box("ftyp", "M4A \0\0\0\0".getBytes()), box("mdat", new byte[400]));
        return finished ? concat(head, box("moov", new byte[64])) : head;
    }

    static byte[] oggPage(long granule, int bodyBytes) {
        byte[] page = new byte[27 + 1 + bodyBytes];
        page[0] = 'O'; page[1] = 'g'; page[2] = 'g'; page[3] = 'S';
        for (int i = 0; i < 8; i++) page[6 + i] = (byte) (granule >>> (8 * i));
        page[26] = 1;
        page[27] = (byte) bodyBytes;
        return page;
    }

    /** Opus headers (granule 0) followed by {@code audioPages} pages of 20 ms each. */
    static byte[] ogg(int audioPages) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] head = oggPage(0, 19), tags = oggPage(0, 16);
        out.write(head, 0, head.length);
        out.write(tags, 0, tags.length);
        for (int i = 1; i <= audioPages; i++) {
            byte[] page = oggPage(960L * i, 40);
            out.write(page, 0, page.length);
        }
        return out.toByteArray();
    }

    private File file(String name, byte[] bytes, long modified) throws IOException {
        File file = new File(recordings, name);
        Files.write(file.toPath(), bytes);
        assertTrue(file.setLastModified(modified));
        return file;
    }

    private void beginRow(String callId, File file, String status) {
        store.begin(new CallRecordingRecord(callId, "1@s.whatsapp.net", "Sam", "outgoing", "com.whatsapp",
                BOOT + MINUTE, null, file.getAbsolutePath(), status, false));
    }

    private CallRecordingRecord row(String callId) {
        for (CallRecordingRecord record : store.all()) if (record.getCallId().equals(callId)) return record;
        return null;
    }

    private CallRecordingFinalizer.Result only(List<CallRecordingFinalizer.Result> results, String callId) {
        for (CallRecordingFinalizer.Result result : results) if (result.getCallId().equals(callId)) return result;
        fail("no result for " + callId);
        return null;
    }

    // --- Live writer (review point 3) -----------------------------------------------------

    @Test public void liveWriterIsNeverFinalizedEvenWhenItsFileLooksAbandoned() throws Exception {
        openStore();
        File stale = file("live.m4a", mp4(false), BOOT - MINUTE);
        beginRow("LIVE", stale, "recording");
        FakeToken token = liveWriter("LIVE");

        CallRecordingFinalizer.Result result = only(finalizer.recoverInterrupted(), "LIVE");

        assertEquals(CallRecordingFinalizer.Outcome.WRITER_ALIVE, result.getOutcome());
        assertFalse(result.getRowChanged());
        assertEquals("recording", row("LIVE").getStatus());
        assertArrayEquals(mp4(false), Files.readAllBytes(stale.toPath()));
        assertEquals(CallRecordingWriters.State.ALIVE, writers.state("LIVE"));
        assertEquals(0, token.unlinks);
    }

    @Test public void deadTokenFinalizesAtOnceAndMarksRecovered() throws Exception {
        openStore();
        File audio = file("dead.m4a", mp4(true), NOW - 5_000);
        beginRow("DEAD", audio, "recording");
        deadWriter("DEAD");

        CallRecordingFinalizer.Result result = finalizer.finishDeadWriter("DEAD");

        assertEquals(CallRecordingFinalizer.Outcome.COMPLETED, result.getOutcome());
        assertTrue(result.getRowChanged());
        assertEquals("completed", row("DEAD").getStatus());
        assertTrue(row("DEAD").getRecovered());
        assertEquals(Long.valueOf(NOW - 5_000), row("DEAD").getEndedAt());
        assertEquals("a finished row is no longer tracked", CallRecordingWriters.State.UNKNOWN, writers.state("DEAD"));
    }

    @Test public void deathNoticeIsIgnoredWhileTheWriterIsStillAlive() throws Exception {
        openStore();
        beginRow("BACK", file("back.m4a", mp4(true), NOW), "recording");
        liveWriter("BACK");

        assertEquals(CallRecordingFinalizer.Outcome.WRITER_ALIVE, finalizer.finishDeadWriter("BACK").getOutcome());
        assertEquals("recording", row("BACK").getStatus());
    }

    @Test public void withoutATokenAFileQuietForLessThanSixHoursIsLeftAlone() throws Exception {
        openStore();
        beginRow("FRESH", file("fresh.m4a", mp4(true), NOW - 6 * 60 * MINUTE + MINUTE), "recording");
        beginRow("HOUR", file("hour.m4a", mp4(true), NOW - 60 * MINUTE), "recording");

        List<CallRecordingFinalizer.Result> results = finalizer.recoverInterrupted();

        assertEquals(CallRecordingFinalizer.Outcome.WRITER_ALIVE, only(results, "FRESH").getOutcome());
        assertEquals(CallRecordingFinalizer.Outcome.WRITER_ALIVE, only(results, "HOUR").getOutcome());
        assertEquals("recording", row("FRESH").getStatus());
    }

    @Test public void withoutATokenASixHourQuietFileIsRecovered() throws Exception {
        openStore();
        beginRow("QUIET", file("quiet.m4a", mp4(true), NOW - 6 * 60 * MINUTE), "recording");

        assertEquals(CallRecordingFinalizer.Outcome.COMPLETED, only(finalizer.recoverInterrupted(), "QUIET").getOutcome());
        assertTrue(row("QUIET").getRecovered());
    }

    @Test public void withoutATokenAFileFromBeforeThisBootIsRecoveredAtOnce() throws Exception {
        openStore();
        long bootedTenMinutesAgo = NOW - 10 * MINUTE;
        CallRecordingFinalizer afterReboot = new CallRecordingFinalizer(store, writers, () -> NOW, () -> bootedTenMinutesAgo);
        beginRow("BOOT", file("boot.m4a", mp4(true), bootedTenMinutesAgo - MINUTE), "recording");

        assertEquals(CallRecordingFinalizer.Outcome.COMPLETED, only(afterReboot.recoverInterrupted(), "BOOT").getOutcome());
        assertEquals(Long.valueOf(bootedTenMinutesAgo - MINUTE), row("BOOT").getEndedAt());
    }

    @Test public void registryReportsAliveUntilTheTokenDies() {
        List<String> died = new ArrayList<>();
        CallRecordingWriters registry = new CallRecordingWriters(died::add);
        FakeToken token = new FakeToken();
        assertEquals(CallRecordingWriters.State.UNKNOWN, registry.state("A"));

        registry.register("A", token);
        assertEquals(CallRecordingWriters.State.ALIVE, registry.state("A"));

        token.die();
        assertEquals(CallRecordingWriters.State.DEAD, registry.state("A"));
        assertEquals(List.of("A"), died);

        registry.forget("A");
        assertEquals(CallRecordingWriters.State.UNKNOWN, registry.state("A"));
    }

    @Test public void forgottenTokenIsUnlinkedAndItsLaterDeathIsIgnored() {
        List<String> died = new ArrayList<>();
        CallRecordingWriters registry = new CallRecordingWriters(died::add);
        FakeToken token = new FakeToken();
        registry.register("A", token);
        IBinder.DeathRecipient linked = token.recipient;

        registry.forget("A");
        linked.binderDied();

        assertEquals(1, token.unlinks);
        assertTrue(died.isEmpty());
        assertEquals(CallRecordingWriters.State.UNKNOWN, registry.state("A"));
    }

    // --- Short recordings and invalid media (points 4 and 5) ------------------------------

    @Test public void oneAudioPageIsKept() throws Exception {
        openStore();
        File audio = file("short.opus", ogg(1), NOW);
        beginRow("SHORT", audio, "recording");

        CallRecordingFinalizer.Result result = finalizer.finishCall("SHORT", NOW);

        assertEquals(CallRecordingFinalizer.Outcome.COMPLETED, result.getOutcome());
        assertTrue(audio.isFile());
        assertEquals("completed", row("SHORT").getStatus());
    }

    @Test public void headersWithoutAudioAreDeletedAndReported() throws Exception {
        openStore();
        File audio = file("empty.opus", ogg(0), NOW);
        beginRow("EMPTY", audio, "recording");

        CallRecordingFinalizer.Result result = finalizer.finishCall("EMPTY", NOW);

        assertEquals(CallRecordingFinalizer.Outcome.DISCARDED, result.getOutcome());
        assertEquals(List.of(audio.getAbsolutePath()), result.getDeleted());
        assertFalse(audio.exists());
        assertEquals("failed", row("EMPTY").getStatus());
    }

    @Test public void emptyFileIsDeleted() throws Exception {
        openStore();
        File audio = file("zero.m4a", new byte[0], NOW);
        beginRow("ZERO", audio, "recording");

        assertEquals(CallRecordingFinalizer.Outcome.DISCARDED, finalizer.finishCall("ZERO", NOW).getOutcome());
        assertFalse(audio.exists());
    }

    @Test public void mpeg4WithoutIndexIsFailedButKept() throws Exception {
        openStore();
        File audio = file("cut.m4a", mp4(false), NOW);
        beginRow("CUT", audio, "recording");

        CallRecordingFinalizer.Result result = finalizer.finishCall("CUT", NOW);

        assertEquals(CallRecordingFinalizer.Outcome.FAILED_KEPT, result.getOutcome());
        assertTrue(result.getDeleted().isEmpty());
        assertArrayEquals(mp4(false), Files.readAllBytes(audio.toPath()));
        assertEquals("failed", row("CUT").getStatus());
    }

    @Test public void garbageIsFailedButKept() throws Exception {
        openStore();
        File audio = file("junk.opus", "not a container".getBytes(), NOW);
        beginRow("JUNK", audio, "recording");

        assertEquals(CallRecordingFinalizer.Outcome.FAILED_KEPT, finalizer.finishCall("JUNK", NOW).getOutcome());
        assertTrue(audio.isFile());
    }

    @Test public void mp4BoxScanRejectsTruncatedAndOversizedBoxes() throws Exception {
        assertEquals(RecordingMedia.Verdict.PLAYABLE, RecordingMedia.checkMp4(file("ok.m4a", mp4(true), NOW)));
        byte[] whole = mp4(true);
        byte[] truncated = java.util.Arrays.copyOf(whole, whole.length - 1);
        assertEquals(RecordingMedia.Verdict.INVALID, RecordingMedia.checkMp4(file("short.m4a", truncated, NOW)));
        byte[] oversized = box("ftyp", new byte[8]);
        oversized[3] = (byte) 0x7F;
        assertEquals(RecordingMedia.Verdict.INVALID, RecordingMedia.checkMp4(file("big.m4a", oversized, NOW)));
    }

    // --- Sweep robustness (point 6) -------------------------------------------------------

    @Test public void unsupportedOrBrokenRowIsSkippedAndTheSweepGoesOn() throws Exception {
        openStore();
        beginRow("WAV", file("old.wav", new byte[100], BOOT - 1), "recording");
        deadWriter("WAV");
        beginRow("GOOD", file("good.m4a", mp4(true), BOOT - 1), "recording");

        List<CallRecordingFinalizer.Result> results = finalizer.recoverInterrupted();

        assertEquals(CallRecordingFinalizer.Outcome.ERROR, only(results, "WAV").getOutcome());
        assertEquals("recording", row("WAV").getStatus());
        assertTrue(new File(recordings, "old.wav").isFile());
        assertEquals(CallRecordingFinalizer.Outcome.COMPLETED, only(results, "GOOD").getOutcome());
        assertEquals("completed", row("GOOD").getStatus());
        assertEquals("an errored row keeps its writer state for the next sweep", CallRecordingWriters.State.DEAD, writers.state("WAV"));
    }

    // --- Honest results (point 7) ---------------------------------------------------------

    @Test public void finishReportsUnknownAndAlreadyFinishedCalls() throws Exception {
        openStore();
        beginRow("ONCE", file("once.m4a", mp4(true), NOW), "recording");

        assertTrue(finalizer.finishCall("ONCE", NOW).getRowChanged());
        CallRecordingFinalizer.Result again = finalizer.finishCall("ONCE", NOW);
        assertEquals(CallRecordingFinalizer.Outcome.NOT_RECORDING, again.getOutcome());
        assertFalse(again.getRowChanged());
        assertFalse(again.getSucceeded());
        assertEquals(CallRecordingFinalizer.Outcome.NOT_RECORDING, finalizer.finishCall("NOBODY", NOW).getOutcome());
        assertFalse(store.markCompleted("ONCE", NOW, true));
    }

    @Test public void missingFileFailsTheRow() throws Exception {
        openStore();
        beginRow("GONE", new File(recordings, "gone.m4a"), "recording");

        CallRecordingFinalizer.Result result = finalizer.finishCall("GONE", NOW);

        assertEquals(CallRecordingFinalizer.Outcome.MISSING, result.getOutcome());
        assertTrue(result.getRowChanged());
        assertEquals("failed", row("GONE").getStatus());
    }

    @Test public void finishedRowsAreNeverTouchedBySweeps() throws Exception {
        openStore();
        File done = file("done.m4a", mp4(false), BOOT - 1);
        beginRow("DONE", done, "completed");

        assertTrue(finalizer.recoverInterrupted().isEmpty());
        assertEquals("completed", row("DONE").getStatus());
        assertTrue(done.isFile());
    }

    // --- Store: upgrade and sidecars ------------------------------------------------------

    @Test public void upgradeFromVersionOneKeepsRows() throws Exception {
        SQLiteDatabase db = context.openOrCreateDatabase(NAME, Context.MODE_PRIVATE, null);
        db.execSQL("CREATE TABLE call_recordings (call_id TEXT PRIMARY KEY NOT NULL, contact_jid TEXT,"
                + "contact_name TEXT NOT NULL, direction TEXT NOT NULL CHECK(direction IN ('incoming','outgoing','unknown')),"
                + "target_package TEXT NOT NULL, started_at INTEGER NOT NULL, ended_at INTEGER,"
                + "recording_path TEXT NOT NULL UNIQUE,"
                + "status TEXT NOT NULL CHECK(status IN ('recording','completed','failed')))");
        db.execSQL("CREATE INDEX call_recordings_started_at ON call_recordings(started_at DESC)");
        db.execSQL("INSERT INTO call_recordings VALUES('V1-DONE','1@s.whatsapp.net','Sam','outgoing','com.whatsapp',100,200,'/x/a.m4a','completed')");
        db.execSQL("INSERT INTO call_recordings VALUES('V1-OPEN','2@s.whatsapp.net','Kim','incoming','com.whatsapp.w4b',300,NULL,'/x/b.m4a','recording')");
        db.setVersion(1);
        db.close();

        openStore();

        assertEquals(2, store.all().size());
        CallRecordingRecord open = row("V1-OPEN");
        assertEquals("recording", open.getStatus());
        assertEquals("Kim", open.getContactName());
        assertEquals("/x/b.m4a", open.getRecordingPath());
        assertNull(open.getEndedAt());
        assertEquals("com.whatsapp.w4b", open.getTargetPackage());
        assertFalse(open.getRecovered());
        assertEquals(Long.valueOf(200), row("V1-DONE").getEndedAt());
        SQLiteDatabase after = store.getReadableDatabase();
        assertEquals(2, after.getVersion());
        try {
            after.execSQL("INSERT INTO call_recordings(call_id,contact_name,direction,target_package,started_at,recording_path,status)"
                    + " VALUES('BAD','x','incoming','p',1,'/x/c.m4a','bogus')");
            fail("the status CHECK constraint was lost in the upgrade");
        } catch (SQLiteConstraintException expected) {
            // The upgrade only adds a column.
        }
        assertTrue(store.markCompleted("V1-OPEN", 400, true));
        assertTrue(row("V1-OPEN").getRecovered());
    }

    @Test public void sidecarCanMarkACallRecovered() throws Exception {
        openStore();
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
        List<String> columns = new ArrayList<>();
        try (Cursor cursor = store.getReadableDatabase().rawQuery("PRAGMA table_info(call_recordings)", null)) {
            while (cursor.moveToNext()) columns.add(cursor.getString(1));
        }
        assertTrue(columns.contains("recovered"));
    }
}
