package com.waenhancer.calls

import android.content.Context
import android.os.SystemClock
import android.util.Log
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit

/**
 * Finishes call recording rows and keeps the index consistent with the files on disk.
 *
 * A row stays `recording` until the row holds proof that its writer is gone: the hook finished
 * ([finishCall]), its Binder token died [SETTLE_AFTER_DEATH_MS] ago ([writerDied]), or the row
 * comes from another boot. Without proof a row is never finalized, however old its file is; the
 * file still shows in the Recordings tab, which lists files from disk, and the user can delete it.
 *
 * `completed` needs a file with audio ([RecordingMedia]). Only a file proven to hold no audio is
 * deleted; any other file is `failed` and kept, and a later sweep completes it once it holds
 * audio. Every status change names the exact recording it read, so a stale request never touches
 * a newer recording.
 */
class CallRecordingFinalizer(
    private val store: CallRecordingStore,
    private val writers: CallRecordingWriters,
    private val clock: () -> Long = System::currentTimeMillis,
    private val uptime: () -> Long = SystemClock::elapsedRealtime,
    private val bootId: () -> String? = { currentBootId() }
) {
    enum class Outcome {
        COMPLETED, // The file holds audio; the row is now `completed`.
        FAILED_KEPT, // The file is not proven to hold audio; it stays on disk, the row is now `failed`.
        DISCARDED, // The file held no audio and was deleted; the row is now `failed`.
        MISSING, // No file exists for the row; the row is now `failed`.
        WRITER_ALIVE, // The writer is not proven gone, or its file is still settling; nothing changed.
        NOT_RECORDING, // No row in `recording` state for this recording; nothing changed.
        ERROR // The row could not be updated; row and file are as they were. A later sweep retries.
    }

    /** [path]: the file the row points to after this step, if it still exists; [deleted]: files deleted. */
    class Result(val callId: String, val outcome: Outcome, val path: String?, val deleted: List<String>, val rowChanged: Boolean) {
        val succeeded: Boolean get() = outcome == Outcome.COMPLETED && rowChanged
    }

    /** What deleting a recording did on disk and in the index. */
    class Deletion(val fileDeleted: Boolean, val rowChanged: Boolean)

    /**
     * The hook reports that it stopped its recorder and closed the file. [recordingId] must name
     * the current recording of [callId]; it is null only for hooks built before recording ids.
     */
    fun finishCall(callId: String, recordingId: String?, endedAt: Long): Result = synchronized(LOCK) {
        val row = store.find(callId)
        if (row == null || row.status != STATUS_RECORDING || row.recordingId != recordingId) {
            recordingId?.let(writers::forget)
            return@synchronized notRecording(callId)
        }
        guarded(row) {
            // Stored first: if the steps below fail, the next sweep can finish the row at once.
            if (recordingId != null && !store.markWriterDone(recordingId, uptime())) return@guarded error(row)
            recordingId?.let(writers::forget)
            finalize(row, endedAt, recovered = false)
        }
    }

    /** Stores that the writer of [recordingId] died. True when the row now holds that evidence. */
    fun writerDied(recordingId: String): Boolean = synchronized(LOCK) {
        try {
            store.markWriterDone(recordingId, uptime() + SETTLE_AFTER_DEATH_MS)
        } catch (failure: Exception) {
            Log.w(TAG, "Could not store a writer death: " + failure.javaClass.simpleName)
            false
        }
    }

    /** Finishes the row of a dead writer once its file settled. */
    fun finishDeadWriter(recordingId: String): Result = synchronized(LOCK) {
        val row = store.findRecording(recordingId)
        if (row == null || row.status != STATUS_RECORDING) notRecording(row?.callId ?: "")
        else recover(row, bootId(), uptime())
    }

    /**
     * Finalizes every `recording` row whose writer is proven gone, and completes every `failed`
     * row whose kept file now holds audio. A row that fails is logged and skipped; the sweep goes
     * on with the next row. Rows that did not change and need nothing are not listed.
     */
    fun recoverInterrupted(): List<Result> = synchronized(LOCK) {
        val boot = bootId()
        val now = uptime()
        store.all().mapNotNull { row ->
            when (row.status) {
                STATUS_RECORDING -> recover(row, boot, now)
                STATUS_FAILED -> guarded(row) { completeLateFile(row) ?: return@mapNotNull null }
                else -> null
            }
        }
    }

    /** Deletes a recording file, then its row. The row stays when the file could not be deleted. */
    fun deleteRecording(file: File): Deletion = synchronized(LOCK) {
        val existed = file.exists()
        if (existed && !file.delete()) return@synchronized Deletion(fileDeleted = false, rowChanged = false)
        val rowChanged = try {
            store.deleteByPath(file.absolutePath)
        } catch (failure: Exception) {
            Log.w(TAG, "Could not remove a call recording row: " + failure.javaClass.simpleName)
            false
        }
        Deletion(existed, rowChanged)
    }

    private fun recover(row: CallRecordingRecord, boot: String?, now: Long): Result = guarded(row) {
        if (!writerGone(row, boot, now)) Result(row.callId, Outcome.WRITER_ALIVE, row.recordingPath, emptyList(), false)
        else finalize(row, null, recovered = true).also { if (it.rowChanged) row.recordingId?.let(writers::forget) }
    }

    private fun writerGone(row: CallRecordingRecord, boot: String?, now: Long): Boolean =
        (row.bootId != null && boot != null && row.bootId != boot) ||
            (row.writerDoneAt != null && now >= row.writerDoneAt)

    /** A `failed` row whose file was incomplete when it was judged; null when nothing changes. */
    private fun completeLateFile(row: CallRecordingRecord): Result? {
        val file = File(row.recordingPath)
        if (!file.isFile || runCatching { RecordingMedia.check(file) }.getOrNull() != RecordingMedia.Verdict.PLAYABLE) return null
        if (!store.setStatus(row, STATUS_COMPLETED, row.endedAt ?: file.lastModified(), recovered = true)) return error(row)
        return Result(row.callId, Outcome.COMPLETED, file.absolutePath, emptyList(), true)
    }

    private fun finalize(row: CallRecordingRecord, endedAt: Long?, recovered: Boolean): Result {
        val file = File(row.recordingPath)
        if (!file.isFile) {
            return if (store.setStatus(row, STATUS_FAILED, endedAt ?: clock(), recovered)) {
                Result(row.callId, Outcome.MISSING, null, emptyList(), true)
            } else error(row)
        }
        val end = endedAt ?: file.lastModified()
        val path = file.absolutePath
        val verdict = RecordingMedia.check(file)
        // The row changes first: if that fails, the file and the row stay as they were.
        val status = if (verdict == RecordingMedia.Verdict.PLAYABLE) STATUS_COMPLETED else STATUS_FAILED
        if (!store.setStatus(row, status, end, recovered)) return error(row)
        return when {
            verdict == RecordingMedia.Verdict.PLAYABLE -> Result(row.callId, Outcome.COMPLETED, path, emptyList(), true)
            verdict == RecordingMedia.Verdict.NO_AUDIO && file.delete() -> Result(row.callId, Outcome.DISCARDED, null, listOf(path), true)
            else -> Result(row.callId, Outcome.FAILED_KEPT, path, emptyList(), true)
        }
    }

    private fun notRecording(callId: String) = Result(callId, Outcome.NOT_RECORDING, null, emptyList(), false)

    private fun error(row: CallRecordingRecord) = Result(row.callId, Outcome.ERROR, row.recordingPath, emptyList(), false)

    private inline fun guarded(row: CallRecordingRecord, block: () -> Result): Result = try {
        block()
    } catch (failure: Exception) {
        // No call identity or path enters the log.
        Log.w(TAG, "Skipped a call recording row: " + failure.javaClass.simpleName)
        error(row)
    }

    companion object {
        /** MediaServer finishes a recording after its client dies; give it this long first. */
        const val SETTLE_AFTER_DEATH_MS = 5_000L
        private const val STATUS_RECORDING = "recording"
        private const val STATUS_COMPLETED = "completed"
        private const val STATUS_FAILED = "failed"
        private const val TAG = "WAEX-CallRecording"
        private val LOCK = Any()

        @Volatile private var processWriters: CallRecordingWriters? = null
        private val deathWork: ScheduledExecutorService by lazy {
            Executors.newSingleThreadScheduledExecutor { task -> Thread(task, "WAEX-RecordingRecovery").apply { isDaemon = true } }
        }

        /** One registry per process: a token only means something to the process that linked it. */
        @JvmStatic
        fun writers(context: Context): CallRecordingWriters = processWriters ?: synchronized(LOCK) {
            processWriters ?: context.applicationContext.let { app ->
                CallRecordingWriters { recordingId ->
                    deathWork.execute {
                        // The row holds the evidence now; this run finishes it once the file settled.
                        if (get(app).writerDied(recordingId)) {
                            deathWork.schedule({ get(app).finishDeadWriter(recordingId) }, SETTLE_AFTER_DEATH_MS, TimeUnit.MILLISECONDS)
                        }
                    }
                }.also { processWriters = it }
            }
        }

        @JvmStatic
        fun get(context: Context): CallRecordingFinalizer =
            CallRecordingFinalizer(CallRecordingStore.get(context), writers(context))

        /** The kernel's id for the current boot, or null when this process cannot read it. */
        @JvmStatic
        fun currentBootId(): String? = try {
            File("/proc/sys/kernel/random/boot_id").readText().trim().takeIf { it.isNotEmpty() }
        } catch (failure: Exception) {
            null
        }
    }
}
