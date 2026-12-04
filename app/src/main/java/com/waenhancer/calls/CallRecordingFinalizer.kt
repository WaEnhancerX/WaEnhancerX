package com.waenhancer.calls

import android.content.Context
import android.os.IBinder
import android.os.SystemClock
import android.util.Log
import java.io.File
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit

/**
 * Finishes call recording rows. A row stays `recording` until it holds proof that its writer is
 * gone: a finish after a stop, release and close that all worked ([finishCall]), a token death
 * [SETTLE_AFTER_DEATH_MS] ago ([writerDied]), or another boot. Proof that fails to store is held
 * in memory and stored by the next call. A sweep that waits on a stored deadline asks [wake] to
 * run [finishDeadWriter] then. `completed` needs a playable file ([RecordingMedia]); only a
 * zero-byte file is deleted. Every change names the exact row it read.
 */
class CallRecordingFinalizer(
    private val store: CallRecordingStore,
    private val writers: CallRecordingWriters,
    private val clock: () -> Long = System::currentTimeMillis,
    private val uptime: () -> Long = SystemClock::elapsedRealtime,
    private val bootId: () -> String? = { currentBootId() },
    private val wake: (recordingId: String, delayMs: Long) -> Unit
) {
    enum class Outcome {
        COMPLETED, // The file holds audio; the row is now `completed`.
        FAILED_KEPT, // The file is not proven to hold audio; it stays on disk, the row is now `failed`.
        DISCARDED, // The file had zero bytes and was deleted; the row is now `failed`.
        MISSING, // No file exists for the row; the row is now `failed`.
        WRITER_ALIVE, // The writer is not proven gone, or its file is still settling; nothing changed. From [watch]: now watched.
        NOT_RECORDING, // No row in `recording` state for this recording; nothing changed. Final.
        NOT_OWNED, // The row is not the caller's app, call or boot; nothing changed. Final for this caller.
        ERROR // Nothing changed: the index failed or this boot could not be read. Ask again later.
    }

    /** [path]: the file the row points to after this step, if it still exists; [deleted]: files deleted. */
    class Result(val callId: String, val outcome: Outcome, val path: String?, val deleted: List<String>, val rowChanged: Boolean) {
        val succeeded: Boolean get() = outcome == Outcome.COMPLETED && rowChanged
    }

    /** What deleting a recording did on disk and in the index. */
    class Deletion(val fileDeleted: Boolean, val rowChanged: Boolean)

    /**
     * Adds a row and watches [writer]. No writer: a hook built before recording ids; the row gets no
     * id. Null when already recording. A failed watch undoes the row and the file, then throws.
     */
    fun begin(record: CallRecordingRecord, writer: IBinder?): CallRecordingRecord? = synchronized(LOCK) {
        storeHeldProofs()
        val row = record.copy(recordingId = writer?.let { UUID.randomUUID().toString() }, bootId = bootId())
        if (!store.begin(row)) return@synchronized null
        try {
            row.recordingId?.let { writers.register(it, writer!!) }
        } catch (failure: RuntimeException) {
            abandon(row)
            throw failure
        }
        row
    }

    /** Undoes [begin] when the reply fails: removes the row, then stops watching its writer and deletes its file. */
    fun abandon(row: CallRecordingRecord): Unit = synchronized(LOCK) {
        // A row that could not be removed keeps its watch; the writer's death finishes it as missing.
        if (runCatching { store.delete(row) }.getOrDefault(false)) row.recordingId?.let(writers::forget)
        File(row.recordingPath).delete()
    }

    /**
     * The hook's finish. [recordingId] is null only from hooks built before recording ids, which match in [targetPackage]; only [closed] is proof.
     * A non-null [targetPackage] is the caller's app: a named row must belong to it and to this boot ([owned]).
     */
    @JvmOverloads
    fun finishCall(callId: String, recordingId: String?, endedAt: Long, closed: Boolean, targetPackage: String? = null): Result = synchronized(LOCK) {
        storeHeldProofs()
        val row = if (recordingId != null) store.findRecording(recordingId) else store.findLegacy(callId, targetPackage)
        if (row == null) return@synchronized notRecording(callId)
        val owned = owned(row, targetPackage, callId) ?: return@synchronized error(row)
        if (!owned) return@synchronized Result(callId, Outcome.NOT_OWNED, null, emptyList(), false)
        if (row.status != STATUS_RECORDING || row.callId != callId) return@synchronized notRecording(callId)
        if (!closed) return@synchronized Result(callId, Outcome.WRITER_ALIVE, row.recordingPath, emptyList(), false)
        guarded(row) {
            // Stored first: if the steps below fail, the next sweep can finish the row at once. A legacy row has no id to hold proof under.
            val stored = if (recordingId != null) storeProof(recordingId, uptime()) else store.markWriterDone(row, uptime())
            if (!stored) return@guarded error(row)
            // The writer stays watched until its row really changed.
            finalize(row, endedAt, recovered = false).also { if (it.rowChanged) recordingId?.let(writers::forget) }
        }
    }

    /** Stores that the writer of [recordingId] died. True when the row now holds that evidence. */
    fun writerDied(recordingId: String): Boolean = synchronized(LOCK) {
        storeProof(recordingId, uptime() + SETTLE_AFTER_DEATH_MS)
    }

    /** A provider that restarted watches a writer again: WRITER_ALIVE when now watched; [targetPackage] as in [finishCall]. */
    @JvmOverloads
    fun watch(recordingId: String, writer: IBinder, targetPackage: String? = null): Outcome = synchronized(LOCK) {
        storeHeldProofs()
        val row = (try { store.findRecording(recordingId) } catch (failure: Exception) { return@synchronized Outcome.ERROR })
            ?: return@synchronized Outcome.NOT_RECORDING
        when (owned(row, targetPackage, null)) {
            null -> Outcome.ERROR
            false -> Outcome.NOT_OWNED
            true -> if (row.status != STATUS_RECORDING || row.writerDoneAt != null) Outcome.NOT_RECORDING
                else Outcome.WRITER_ALIVE.also { writers.register(recordingId, writer) }
        }
    }

    /** Finishes the row of a dead writer once its file settled. A failed step wakes again, at most [WAKE_RETRIES] times in a row. */
    fun finishDeadWriter(recordingId: String): Result = synchronized(LOCK) {
        writers.woke(recordingId)
        val result = try {
            storeHeldProofs()
            val row = store.findRecording(recordingId)
            if (row == null || row.status != STATUS_RECORDING) notRecording(row?.callId ?: "") else recover(row, bootId(), uptime())
        } catch (failure: Exception) {
            Result("", Outcome.ERROR, null, emptyList(), false)
        }
        val failures = writers.failedWake(recordingId, result.outcome == Outcome.ERROR)
        if (failures in 1..WAKE_RETRIES) wake(recordingId, SETTLE_AFTER_DEATH_MS shl (failures - 1))
        result
    }

    /**
     * Finalizes every `recording` row whose writer is proven gone, and completes every `failed`
     * row whose kept file now holds audio. A row that fails is logged and skipped; the sweep goes
     * on with the next row. Rows that did not change and need nothing are not listed.
     */
    fun recoverInterrupted(): List<Result> = synchronized(LOCK) {
        storeHeldProofs()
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

    /**
     * Deletes a recording file, then its row. With [recordingId], only when that recording owns
     * [file]; null comes from clients built before recording ids. The row stays when the file
     * could not be deleted. [targetPackage] and [callId] come from a hook; a row must be [owned].
     * A failed lookup cannot tell an absent row from another app's row: it deletes nothing.
     */
    @JvmOverloads
    fun deleteRecording(file: File, recordingId: String?, targetPackage: String? = null, callId: String? = null): Deletion = synchronized(LOCK) {
        val path = file.absolutePath
        val row = try {
            if (recordingId != null) store.findRecording(recordingId) else store.findByPath(path)
        } catch (failure: Exception) {
            return@synchronized Deletion(false, false)
        }
        if (recordingId != null && row?.recordingPath != path) return@synchronized Deletion(false, false)
        if (row != null && owned(row, targetPackage, callId) != true) return@synchronized Deletion(false, false)
        val existed = file.exists()
        if (existed && !file.delete()) return@synchronized Deletion(fileDeleted = false, rowChanged = false)
        val rowChanged = try {
            if (row != null) store.delete(row) else store.deleteByPath(path)
        } catch (failure: Exception) {
            Log.w(TAG, "Could not remove a call recording row: " + failure.javaClass.simpleName)
            false
        }
        // A row that stays keeps its watch; the writer's death finishes it as missing.
        if (rowChanged) row?.recordingId?.let(writers::forget)
        Deletion(existed, rowChanged)
    }

    /** Holds [doneAt] for [recordingId] and stores every held proof. True when this one is stored. */
    private fun storeProof(recordingId: String, doneAt: Long): Boolean {
        writers.holdProof(recordingId, doneAt)
        storeHeldProofs()
        return !writers.heldProofs().containsKey(recordingId)
    }

    private fun storeHeldProofs() {
        for ((id, doneAt) in writers.heldProofs()) {
            val stored = try {
                store.markWriterDone(id, doneAt) ||
                    store.findRecording(id).let { it == null || it.status != STATUS_RECORDING || it.writerDoneAt != null }
            } catch (failure: Exception) {
                Log.w(TAG, "Could not store writer evidence: " + failure.javaClass.simpleName)
                false
            }
            if (stored) writers.dropProof(id)
        }
    }

    private fun recover(row: CallRecordingRecord, boot: String?, now: Long): Result = guarded(row) {
        if (writerGone(row, boot, now)) {
            finalize(row, null, recovered = true).also { if (it.rowChanged) row.recordingId?.let(writers::forget) }
        } else {
            // A stored deadline outlives a provider restart; nothing else would look at the row again. One wake per deadline.
            if (row.writerDoneAt != null && row.recordingId != null && writers.wakeAt(row.recordingId, row.writerDoneAt)) {
                wake(row.recordingId, row.writerDoneAt - now)
            }
            Result(row.callId, Outcome.WRITER_ALIVE, row.recordingPath, emptyList(), false)
        }
    }

    private fun writerGone(row: CallRecordingRecord, boot: String?, now: Long): Boolean =
        (row.bootId != null && boot != null && row.bootId != boot) ||
            (row.writerDoneAt != null && now >= row.writerDoneAt)

    /** A hook ([targetPackage] not null) may name only a row of its own app and call, started in this boot. Null: this boot is unknown for now. */
    private fun owned(row: CallRecordingRecord, targetPackage: String?, callId: String?): Boolean? = when {
        targetPackage == null -> true
        row.targetPackage != targetPackage || (callId != null && row.callId != callId) -> false
        row.bootId == null -> true
        else -> bootId()?.let { it == row.bootId }
    }

    /** A `failed` row whose file was incomplete when it was judged; null when nothing changes. */
    private fun completeLateFile(row: CallRecordingRecord): Result? {
        val file = File(row.recordingPath)
        if (!file.isFile || runCatching { RecordingMedia.check(file) }.getOrNull() != RecordingMedia.Verdict.PLAYABLE) return null
        if (!store.setStatus(row, STATUS_COMPLETED, row.endedAt ?: file.lastModified(), row.recovered)) return error(row)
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
        /** A dead writer's finish that failed wakes again after 5 s, 10 s, 20 s... this many times; then the next sweep retries. */
        const val WAKE_RETRIES = 8
        /** A death that could not be stored is stored again this often while this process lives. */
        private const val RETRY_MS = 30_000L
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
                CallRecordingWriters { recordingId -> deathWork.execute { settle(app, recordingId) } }.also { processWriters = it }
            }
        }

        /** Stores a death, then finishes the row once its file settled; retries while the store fails. */
        private fun settle(app: Context, recordingId: String) {
            val stored = get(app).writerDied(recordingId)
            deathWork.schedule({ if (stored) get(app).finishDeadWriter(recordingId) else settle(app, recordingId) },
                if (stored) SETTLE_AFTER_DEATH_MS else RETRY_MS, TimeUnit.MILLISECONDS)
        }

        @JvmStatic
        fun get(context: Context): CallRecordingFinalizer = context.applicationContext.let { app ->
            CallRecordingFinalizer(CallRecordingStore.get(app), writers(app), wake = { recordingId, delayMs ->
                deathWork.schedule({ get(app).finishDeadWriter(recordingId) }, delayMs, TimeUnit.MILLISECONDS)
            })
        }

        /** The kernel's id for the current boot, or null when this process cannot read it. */
        @JvmStatic
        fun currentBootId(): String? = try {
            File("/proc/sys/kernel/random/boot_id").readText().trim().takeIf { it.isNotEmpty() }
        } catch (failure: Exception) {
            null
        }
    }
}
