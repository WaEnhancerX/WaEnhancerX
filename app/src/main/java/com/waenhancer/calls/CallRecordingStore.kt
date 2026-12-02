package com.waenhancer.calls

import android.content.ContentValues
import android.content.Context
import android.database.DatabaseUtils
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import java.io.File
import org.json.JSONObject

data class CallRecordingRecord @JvmOverloads constructor(
    val callId: String,
    val contactJid: String?,
    val contactName: String,
    val direction: String,
    val targetPackage: String,
    val startedAt: Long,
    val endedAt: Long?,
    val recordingPath: String,
    val status: String,
    /** True when the call was interrupted and its file was finished afterwards. */
    val recovered: Boolean = false,
    /** Generated for each recording; a finish must name it. Null for rows from version 1 and from hooks built before recording ids. */
    val recordingId: String? = null,
    /** The kernel boot id when the recording started; a different boot id proves its writer is gone. */
    val bootId: String? = null,
    /** `elapsedRealtime` from which the file is final: its writer finished, or died and settled. */
    val writerDoneAt: Long? = null
) {
    /** The "Recovered" label: a recovered call whose audio plays. A failed recovery keeps [recovered] but shows no label. */
    val showsRecovered: Boolean get() = recovered && status == "completed"
}

/** Durable index with one row per recording; audio files are never the source of call identity. */
class CallRecordingStore private constructor(context: Context, private val bootId: () -> String?) : SQLiteOpenHelper(
    context.applicationContext, DATABASE_NAME, null, VERSION
) {
    override fun onCreate(db: SQLiteDatabase) = createTable(db)

    /**
     * Version 2 keys rows by recording, not by call. SQLite cannot drop a primary key in place, so
     * the table is copied; old rows keep their values and have no recording id or proof. A row
     * still recording gets this boot's id, so the next boot proves its writer gone. All of this
     * runs in the upgrade's one transaction: a throw rolls it back. There is no downgrade.
     */
    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        if (oldVersion >= 2) return
        db.execSQL("ALTER TABLE call_recordings RENAME TO call_recordings_v1")
        db.execSQL("DROP INDEX IF EXISTS call_recordings_started_at")
        createTable(db)
        val columns = "call_id, contact_jid, contact_name, direction, target_package, started_at, ended_at, recording_path, status"
        db.execSQL("INSERT INTO call_recordings ($columns) SELECT $columns FROM call_recordings_v1")
        bootId()?.let { db.execSQL("UPDATE call_recordings SET boot_id = ? WHERE status = 'recording'", arrayOf(it)) }
        check(DatabaseUtils.queryNumEntries(db, "call_recordings") == DatabaseUtils.queryNumEntries(db, "call_recordings_v1"))
        db.execSQL("DROP TABLE call_recordings_v1")
    }

    private fun createTable(db: SQLiteDatabase) {
        db.execSQL(
            """CREATE TABLE call_recordings (
                call_id TEXT NOT NULL,
                contact_jid TEXT,
                contact_name TEXT NOT NULL,
                direction TEXT NOT NULL CHECK(direction IN ('incoming','outgoing','unknown')),
                target_package TEXT NOT NULL,
                started_at INTEGER NOT NULL,
                ended_at INTEGER,
                recording_path TEXT NOT NULL UNIQUE,
                status TEXT NOT NULL CHECK(status IN ('recording','completed','failed')),
                recovered INTEGER NOT NULL DEFAULT 0,
                recording_id TEXT UNIQUE,
                boot_id TEXT,
                writer_done_at INTEGER
            )""".trimIndent()
        )
        db.execSQL("CREATE INDEX call_recordings_started_at ON call_recordings(started_at DESC)")
        // One live recording per call and app; finished rows of the same call stay.
        db.execSQL("CREATE UNIQUE INDEX call_recordings_live ON call_recordings(target_package, call_id) WHERE status = 'recording'")
    }

    /** Adds a row. False when the path or recording id is taken or the call is already recording in that app. */
    fun begin(record: CallRecordingRecord): Boolean =
        writableDatabase.insertWithOnConflict("call_recordings", null, record.values(), SQLiteDatabase.CONFLICT_IGNORE) != -1L

    fun findRecording(recordingId: String): CallRecordingRecord? =
        query("recording_id = ?", arrayOf(recordingId)).firstOrNull()

    fun findByPath(path: String): CallRecordingRecord? = query("recording_path = ?", arrayOf(path)).firstOrNull()

    /** The live row a hook built before recording ids created for [callId] in [targetPackage], when exactly one exists. */
    fun findLegacy(callId: String, targetPackage: String?): CallRecordingRecord? = targetPackage?.let {
        query("call_id = ? AND target_package = ? AND recording_id IS NULL AND status = 'recording'", arrayOf(callId, it)).singleOrNull()
    }

    /**
     * Records when the file of a recording still in `recording` state is final. An earlier stored
     * time stays: a repeated or later proof never moves it forward. True when the row holds a time.
     */
    fun markWriterDone(recordingId: String, doneAt: Long): Boolean = markDone("recording_id = ?", arrayOf(recordingId), doneAt)

    /** The same for exactly [row]; a row from a hook built before recording ids has no id. */
    fun markWriterDone(row: CallRecordingRecord, doneAt: Long): Boolean =
        markDone(same(row), listOfNotNull(row.recordingPath, row.recordingId).toTypedArray(), doneAt)

    private fun markDone(where: String, arguments: Array<String>, doneAt: Long): Boolean = writableDatabase.compileStatement(
        "UPDATE call_recordings SET writer_done_at = MIN(COALESCE(writer_done_at, ?), ?) WHERE $where AND status = 'recording'"
    ).use { statement ->
        statement.bindLong(1, doneAt)
        statement.bindLong(2, doneAt)
        arguments.forEachIndexed { index, argument -> statement.bindString(index + 3, argument) }
        statement.executeUpdateDelete() == 1
    }

    /** Moves exactly [row], as read, to [status]. False when the row changed meanwhile or was not updated. */
    fun setStatus(row: CallRecordingRecord, status: String, endedAt: Long, recovered: Boolean): Boolean {
        val values = ContentValues().apply {
            put("ended_at", endedAt)
            put("status", status)
            put("recovered", if (recovered) 1 else 0)
        }
        return writableDatabase.update("call_recordings", values, "${same(row)} AND status = ?",
            listOfNotNull(row.recordingPath, row.recordingId, row.status).toTypedArray()) == 1
    }

    /** Removes exactly [row]: same path and recording id. True when it was removed. */
    fun delete(row: CallRecordingRecord): Boolean =
        writableDatabase.delete("call_recordings", same(row), listOfNotNull(row.recordingPath, row.recordingId).toTypedArray()) > 0

    private fun same(row: CallRecordingRecord) =
        "recording_path = ? AND " + if (row.recordingId == null) "recording_id IS NULL" else "recording_id = ?"

    /** Returns true when a row was removed. */
    fun deleteByPath(path: String): Boolean =
        writableDatabase.delete("call_recordings", "recording_path = ?", arrayOf(path)) > 0

    fun all(): List<CallRecordingRecord> = query(null, null)

    private fun query(selection: String?, arguments: Array<String>?): List<CallRecordingRecord> {
        val result = mutableListOf<CallRecordingRecord>()
        readableDatabase.query(
            "call_recordings", null, selection, arguments, null, null, "started_at DESC"
        ).use { cursor ->
            while (cursor.moveToNext()) {
                result += CallRecordingRecord(
                    callId = cursor.getString(cursor.getColumnIndexOrThrow("call_id")),
                    contactJid = cursor.getString(cursor.getColumnIndexOrThrow("contact_jid")),
                    contactName = cursor.getString(cursor.getColumnIndexOrThrow("contact_name")),
                    direction = cursor.getString(cursor.getColumnIndexOrThrow("direction")),
                    targetPackage = cursor.getString(cursor.getColumnIndexOrThrow("target_package")),
                    startedAt = cursor.getLong(cursor.getColumnIndexOrThrow("started_at")),
                    endedAt = cursor.getColumnIndexOrThrow("ended_at").let { if (cursor.isNull(it)) null else cursor.getLong(it) },
                    recordingPath = cursor.getString(cursor.getColumnIndexOrThrow("recording_path")),
                    status = cursor.getString(cursor.getColumnIndexOrThrow("status")),
                    recovered = cursor.getInt(cursor.getColumnIndexOrThrow("recovered")) != 0,
                    recordingId = cursor.getString(cursor.getColumnIndexOrThrow("recording_id")),
                    bootId = cursor.getString(cursor.getColumnIndexOrThrow("boot_id")),
                    writerDoneAt = cursor.getColumnIndexOrThrow("writer_done_at").let { if (cursor.isNull(it)) null else cursor.getLong(it) }
                )
            }
        }
        return result
    }

    /**
     * Imports metadata delivered alongside an audio file (backup/restore and test seeding). A file
     * that already has a row keeps that row as it is.
     */
    fun importSidecars(directory: File) {
        directory.listFiles { file -> file.isFile && file.name.endsWith(".call.json") }
            ?.forEach { sidecar ->
                runCatching {
                    val json = JSONObject(sidecar.readText())
                    val audio = File(directory, json.getString("audio_file"))
                    if (!audio.isFile) return@runCatching
                    begin(CallRecordingRecord(
                        callId = json.getString("call_id"),
                        contactJid = json.optString("contact_jid").takeIf { it.isNotBlank() },
                        contactName = json.optString("contact_name", "Unknown contact"),
                        direction = json.optString("direction", "unknown"),
                        targetPackage = json.optString("target_package", "unknown"),
                        startedAt = json.optLong("started_at", audio.lastModified()),
                        endedAt = json.optLong("ended_at", audio.lastModified()),
                        recordingPath = audio.absolutePath,
                        status = "completed",
                        recovered = json.optBoolean("recovered", false),
                        recordingId = json.optString("recording_id").takeIf { it.isNotBlank() }
                    ))
                }
            }
    }

    private fun CallRecordingRecord.values() = ContentValues().apply {
        put("call_id", callId)
        put("contact_jid", contactJid)
        put("contact_name", contactName)
        put("direction", direction)
        put("target_package", targetPackage)
        put("started_at", startedAt)
        if (endedAt == null) putNull("ended_at") else put("ended_at", endedAt)
        put("recording_path", recordingPath)
        put("status", status)
        put("recovered", if (recovered) 1 else 0)
        put("recording_id", recordingId)
        put("boot_id", bootId)
        if (writerDoneAt == null) putNull("writer_done_at") else put("writer_done_at", writerDoneAt)
    }

    companion object {
        private const val DATABASE_NAME = "call_recordings.db"
        private const val VERSION = 2
        @Volatile private var instance: CallRecordingStore? = null

        @JvmStatic fun get(context: Context): CallRecordingStore = instance ?: synchronized(this) {
            instance ?: CallRecordingStore(context) { CallRecordingFinalizer.currentBootId() }.also { instance = it }
        }
    }
}
