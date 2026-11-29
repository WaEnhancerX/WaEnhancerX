package com.waenhancer.calls;

import android.content.Context;
import android.database.Cursor;
import android.database.sqlite.SQLiteConstraintException;
import android.database.sqlite.SQLiteDatabase;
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
 * Runs the production index, scanner and finalizer on Android's SQLiteOpenHelper with real files.
 * The MPEG-4 remux is a recorded fake: MediaMuxer output is a device-only check.
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = {24, 34}, manifest = Config.NONE)
public class CallRecordingCrashSafetyTest {
    private static final String NAME = "call_recordings.db";
    private static final long NOW = 1_800_000_000_000L;
    private static final long MINUTE = 60_000L;

    @Rule public TemporaryFolder folder = new TemporaryFolder();
    private Context context;
    private CallRecordingStore store;
    private File recordings;
    private FakeRemuxer remuxer;
    private CallRecordingFinalizer finalizer;

    /** Copies the partial bytes to the output, unless told to fail. */
    static final class FakeRemuxer implements AudioRemuxer {
        int calls;
        long lastInputLength = -1;
        boolean returnFalse;
        boolean throwFailure;

        @Override public boolean remuxAdtsToM4a(File adts, File output) throws IOException {
            calls++;
            lastInputLength = adts.length();
            if (throwFailure) throw new IOException("controlled remux failure");
            if (returnFalse) return false;
            Files.write(output.toPath(), ("MP4:" + new String(Files.readAllBytes(adts.toPath()), "ISO-8859-1")).getBytes("ISO-8859-1"));
            return true;
        }
    }

    @Before public void before() throws Exception {
        context = RuntimeEnvironment.getApplication();
        context.deleteDatabase(NAME);
        recordings = folder.newFolder("CallRecordings");
        remuxer = new FakeRemuxer();
    }

    @After public void after() {
        if (store != null) store.close();
        context.deleteDatabase(NAME);
    }

    private CallRecordingStore openStore() throws Exception {
        Constructor<CallRecordingStore> constructor = CallRecordingStore.class.getDeclaredConstructor(Context.class);
        constructor.setAccessible(true);
        store = constructor.newInstance(context);
        finalizer = new CallRecordingFinalizer(store, remuxer, () -> NOW);
        return store;
    }

    private static byte[] adtsFrames(int frames) throws IOException {
        return RecordingAudioChecks.adts(frames);
    }

    private File recording(String name, long age, String extensionOnDisk, byte[] bytes) throws IOException {
        File file = new File(recordings, name + extensionOnDisk);
        Files.write(file.toPath(), bytes);
        assertTrue(file.setLastModified(NOW - age));
        return file;
    }

    private void beginRow(String callId, String name, String status) throws Exception {
        store.begin(new CallRecordingRecord(callId, "123@s.whatsapp.net", "Alex", "incoming", "com.whatsapp",
                NOW - 10 * MINUTE, null, new File(recordings, name).getAbsolutePath(), status, false));
    }

    private CallRecordingRecord row(String callId) {
        CallRecordingRecord found = store.find(callId);
        assertNotNull("row " + callId, found);
        return found;
    }

    @Test public void stalenessBoundaryIsSixtySeconds() {
        assertFalse(CallRecordingFinalizer.isInterrupted(NOW - 59_999, NOW));
        assertTrue(CallRecordingFinalizer.isInterrupted(NOW - 60_000, NOW));
        assertFalse("a file stamped in the future is not interrupted", CallRecordingFinalizer.isInterrupted(NOW + 5_000, NOW));
    }

    @Test public void staleRowIsFinalizedAndMarkedRecovered() throws Exception {
        openStore();
        byte[] audio = adtsFrames(130);
        File partial = recording("call-a.m4a", 5 * MINUTE, ".part", audio);
        beginRow("A", "call-a.m4a", "recording");

        assertEquals(1, finalizer.recoverInterrupted());

        File finished = new File(recordings, "call-a.m4a");
        assertTrue("final file written", finished.isFile());
        assertFalse("partial removed after a successful remux", partial.exists());
        assertFalse("scratch removed", RecordingOutputFiles.scratchFile(finished).exists());
        CallRecordingRecord record = row("A");
        assertEquals("completed", record.getStatus());
        assertTrue(record.getRecovered());
        assertEquals("ended_at is the last write to the file", Long.valueOf(NOW - 5 * MINUTE), record.getEndedAt());
        assertEquals(finished.getAbsolutePath(), record.getRecordingPath());
        assertEquals(1, remuxer.calls);
        assertEquals("a second pass finds nothing to do", 0, finalizer.recoverInterrupted());
    }

    @Test public void freshRowIsLeftAloneBecauseItsRecorderIsStillWriting() throws Exception {
        openStore();
        File partial = recording("live.m4a", 59_000, ".part", adtsFrames(130));
        beginRow("LIVE", "live.m4a", "recording");

        assertEquals(0, finalizer.recoverInterrupted());

        assertTrue(partial.isFile());
        assertEquals("recording", row("LIVE").getStatus());
        assertEquals(0, remuxer.calls);
    }

    @Test public void tooShortRecordingIsFailedAndRemoved() throws Exception {
        openStore();
        File partial = recording("short.m4a", 5 * MINUTE, ".part", adtsFrames(43));
        beginRow("SHORT", "short.m4a", "recording");

        assertEquals(0, finalizer.recoverInterrupted());

        assertFalse(partial.exists());
        assertFalse(new File(recordings, "short.m4a").exists());
        assertEquals("failed", row("SHORT").getStatus());
        assertFalse(row("SHORT").getRecovered());
        assertEquals(0, remuxer.calls);
    }

    @Test public void justOverOneSecondIsKept() throws Exception {
        openStore();
        recording("edge.m4a", 5 * MINUTE, ".part", adtsFrames(44));
        beginRow("EDGE", "edge.m4a", "recording");
        assertEquals(1, finalizer.recoverInterrupted());
        assertEquals("completed", row("EDGE").getStatus());
    }

    @Test public void halfWrittenLastFrameIsCutBeforeTheRemux() throws Exception {
        openStore();
        byte[] audio = adtsFrames(130);
        byte[] cut = new byte[audio.length + 90];
        System.arraycopy(audio, 0, cut, 0, audio.length);
        System.arraycopy(RecordingAudioChecks.adtsFrame(300), 0, cut, audio.length, 90);
        recording("cut.m4a", 5 * MINUTE, ".part", cut);
        beginRow("CUT", "cut.m4a", "recording");

        assertEquals(1, finalizer.recoverInterrupted());

        assertEquals("the remuxer sees only complete frames", audio.length, remuxer.lastInputLength);
    }

    @Test public void failedRemuxKeepsTheAudioAsPlayableAac() throws Exception {
        openStore();
        byte[] audio = adtsFrames(130);
        recording("keep.m4a", 5 * MINUTE, ".part", audio);
        beginRow("KEEP", "keep.m4a", "recording");
        remuxer.throwFailure = true;

        assertEquals(1, finalizer.recoverInterrupted());

        File aac = new File(recordings, "keep.aac");
        assertTrue("audio kept under a name the list shows", aac.isFile());
        assertArrayEquals(audio, Files.readAllBytes(aac.toPath()));
        assertFalse(new File(recordings, "keep.m4a").exists());
        assertFalse(new File(recordings, "keep.m4a.part").exists());
        CallRecordingRecord record = row("KEEP");
        assertEquals("completed", record.getStatus());
        assertEquals(aac.getAbsolutePath(), record.getRecordingPath());
        assertTrue(record.getRecovered());
    }

    @Test public void remuxReturningFalseAlsoKeepsTheAudio() throws Exception {
        openStore();
        byte[] audio = adtsFrames(130);
        recording("false.m4a", 5 * MINUTE, ".part", audio);
        beginRow("FALSE", "false.m4a", "recording");
        remuxer.returnFalse = true;
        assertEquals(1, finalizer.recoverInterrupted());
        assertArrayEquals(audio, Files.readAllBytes(new File(recordings, "false.aac").toPath()));
    }

    @Test public void oggRecordingIsRenamedWithoutRemux() throws Exception {
        openStore();
        byte[] head = RecordingAudioChecks.oggPage(0, 19);
        byte[] tags = RecordingAudioChecks.oggPage(0, 40);
        byte[] page = RecordingAudioChecks.oggPage(144000, 800);
        byte[] bytes = new byte[head.length + tags.length + page.length];
        System.arraycopy(head, 0, bytes, 0, head.length);
        System.arraycopy(tags, 0, bytes, head.length, tags.length);
        System.arraycopy(page, 0, bytes, head.length + tags.length, page.length);
        recording("voice.opus", 5 * MINUTE, ".part", bytes);
        beginRow("OGG", "voice.opus", "recording");

        assertEquals(1, finalizer.recoverInterrupted());

        File finished = new File(recordings, "voice.opus");
        assertArrayEquals(bytes, Files.readAllBytes(finished.toPath()));
        assertFalse(new File(recordings, "voice.opus.part").exists());
        assertEquals(0, remuxer.calls);
        assertTrue(row("OGG").getRecovered());
    }

    @Test public void normalFinishFinalizesWithoutTheRecoveredMark() throws Exception {
        openStore();
        recording("done.m4a", 1_000, ".part", adtsFrames(130));
        beginRow("DONE", "done.m4a", "recording");

        assertEquals(CallRecordingFinalizer.Outcome.COMPLETED, finalizer.finishCall("DONE", NOW));

        CallRecordingRecord record = row("DONE");
        assertEquals("completed", record.getStatus());
        assertFalse("a normal finish is not a recovery", record.getRecovered());
        assertEquals(Long.valueOf(NOW), record.getEndedAt());
        assertTrue(new File(recordings, "done.m4a").isFile());
    }

    @Test public void failedStopKeepsAudioThatIsLongEnough() throws Exception {
        openStore();
        byte[] audio = adtsFrames(130);
        recording("stopfail.m4a", 1_000, ".part", audio);
        beginRow("STOP", "stopfail.m4a", "recording");
        remuxer.throwFailure = true;

        assertEquals(CallRecordingFinalizer.Outcome.KEPT_ADTS, finalizer.finishCall("STOP", NOW));

        assertArrayEquals(audio, Files.readAllBytes(new File(recordings, "stopfail.aac").toPath()));
        assertEquals("completed", row("STOP").getStatus());
        assertFalse(row("STOP").getRecovered());
    }

    @Test public void finishOfAnEmptyRecordingFailsTheRow() throws Exception {
        openStore();
        File partial = recording("empty.m4a", 1_000, ".part", new byte[0]);
        beginRow("EMPTY", "empty.m4a", "recording");
        assertEquals(CallRecordingFinalizer.Outcome.DISCARDED, finalizer.finishCall("EMPTY", NOW));
        assertFalse(partial.exists());
        assertEquals("failed", row("EMPTY").getStatus());
    }

    @Test public void finishIgnoresUnknownAndAlreadyFinishedCalls() throws Exception {
        openStore();
        beginRow("OLD", "old.m4a", "completed");
        assertNull(finalizer.finishCall("OLD", NOW));
        assertNull(finalizer.finishCall("NOPE", NOW));
        assertEquals("completed", row("OLD").getStatus());
    }

    @Test public void rowWrittenDirectlyByAnOlderBuildIsCompletedNotRecovered() throws Exception {
        openStore();
        recording("legacy.m4a", 5 * MINUTE, "", "older build wrote here".getBytes());
        beginRow("LEGACY", "legacy.m4a", "recording");

        assertEquals("nothing was salvaged", 0, finalizer.recoverInterrupted());

        CallRecordingRecord record = row("LEGACY");
        assertEquals("completed", record.getStatus());
        assertFalse(record.getRecovered());
        assertTrue(new File(recordings, "legacy.m4a").isFile());
    }

    @Test public void rowWhoseFileIsGoneIsFailed() throws Exception {
        openStore();
        beginRow("GONE", "gone.m4a", "recording");
        assertEquals(0, finalizer.recoverInterrupted());
        assertEquals("failed", row("GONE").getStatus());
    }

    @Test public void finalFileLeftByAnEarlierAttemptIsReplaced() throws Exception {
        openStore();
        byte[] audio = adtsFrames(130);
        recording("twice.m4a", 5 * MINUTE, ".part", audio);
        recording("twice.m4a", 5 * MINUTE, "", "half-copied".getBytes());
        beginRow("TWICE", "twice.m4a", "recording");

        assertEquals(1, finalizer.recoverInterrupted());

        assertTrue(new String(Files.readAllBytes(new File(recordings, "twice.m4a").toPath())).startsWith("MP4:"));
    }

    @Test public void completedAndFailedRowsAreNeverTouched() throws Exception {
        openStore();
        recording("kept.m4a", 5 * MINUTE, ".part", adtsFrames(130));
        beginRow("K", "kept.m4a", "failed");
        assertEquals(0, finalizer.recoverInterrupted());
        assertTrue(new File(recordings, "kept.m4a.part").isFile());
        assertEquals("failed", row("K").getStatus());
    }

    @Test public void freshDatabaseHasTheRecoveredColumn() throws Exception {
        openStore();
        beginRow("N", "n.m4a", "completed");
        assertFalse(row("N").getRecovered());
        store.markCompleted("N", NOW, new File(recordings, "n.m4a").getAbsolutePath(), true);
        assertTrue(row("N").getRecovered());
    }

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
        List<CallRecordingRecord> rows = store.all();

        assertEquals(2, rows.size());
        CallRecordingRecord open = row("V1-OPEN");
        assertEquals("recording", open.getStatus());
        assertEquals("Kim", open.getContactName());
        assertEquals("/x/b.m4a", open.getRecordingPath());
        assertNull(open.getEndedAt());
        assertEquals("com.whatsapp.w4b", open.getTargetPackage());
        assertFalse("upgraded rows start as not recovered", open.getRecovered());
        assertEquals("completed", row("V1-DONE").getStatus());
        assertEquals(Long.valueOf(200), row("V1-DONE").getEndedAt());

        SQLiteDatabase after = store.getReadableDatabase();
        assertEquals(2, after.getVersion());
        List<String> columns = new ArrayList<>();
        try (Cursor cursor = after.rawQuery("PRAGMA table_info(call_recordings)", null)) {
            while (cursor.moveToNext()) columns.add(cursor.getString(1));
        }
        assertTrue(columns.contains("recovered"));
        try {
            after.execSQL("INSERT INTO call_recordings(call_id,contact_name,direction,target_package,started_at,recording_path,status)"
                    + " VALUES('BAD','x','incoming','p',1,'/x/c.m4a','bogus')");
            fail("the status CHECK constraint was lost in the upgrade");
        } catch (SQLiteConstraintException expected) {
            // The upgrade keeps the original constraint.
        }
        try {
            after.execSQL("INSERT INTO call_recordings(call_id,contact_name,direction,target_package,started_at,recording_path,status)"
                    + " VALUES('BAD2','x','sideways','p',1,'/x/d.m4a','completed')");
            fail("the direction CHECK constraint was lost in the upgrade");
        } catch (SQLiteConstraintException expected) {
            // Same for the direction column.
        }
        // The new column is writable on an upgraded row.
        store.markCompleted("V1-OPEN", 400, "/x/b.m4a", true);
        assertTrue(row("V1-OPEN").getRecovered());
    }

    @Test public void sidecarCanMarkACallRecovered() throws Exception {
        openStore();
        Files.write(new File(recordings, "rescued.m4a").toPath(), new byte[] {1, 2, 3});
        Files.write(new File(recordings, "plain.m4a").toPath(), new byte[] {1, 2, 3});
        Files.write(new File(recordings, "rescued.call.json").toPath(),
                ("{\"call_id\":\"R\",\"audio_file\":\"rescued.m4a\",\"contact_name\":\"Rae\",\"direction\":\"incoming\","
                        + "\"target_package\":\"com.whatsapp\",\"started_at\":10,\"ended_at\":20,\"recovered\":true}").getBytes());
        Files.write(new File(recordings, "plain.call.json").toPath(),
                ("{\"call_id\":\"P\",\"audio_file\":\"plain.m4a\",\"contact_name\":\"Pat\"}").getBytes());

        store.importSidecars(recordings);

        assertTrue(row("R").getRecovered());
        assertEquals("completed", row("R").getStatus());
        assertEquals("Rae", row("R").getContactName());
        assertFalse("a sidecar without the field is not recovered", row("P").getRecovered());
    }
}
