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
 * A row stays `recording` until one of these happens:
 * - [finishCall]: the hook stopped the recorder and closed the file.
 * - [finishDeadWriter]: the Binder token of the hooked process died (see [CallRecordingWriters]).
 * - [recoverInterrupted]: a sweep at app start and when the hook installs in a new process.
 *
 * The sweep never finalizes a row whose writer is alive. It needs positive evidence that the
 * writer is gone: the token died, or no token is known in this process and either the file was
 * last written before the current boot, or it has not been written for [ORPHAN_QUIET_MS]. The
 * quiet-time fallback only covers a WaEnhancerX process that was restarted while a call was
 * recorded; it is long because MediaRecorder appends audio every few seconds for the whole call.
 *
 * A file is only marked `completed` when it is a readable container ([RecordingMedia]). An empty
 * file is deleted. A non-empty file that is not readable is marked `failed` and kept on disk.
 */
class CallRecordingFinalizer(
    private val store: CallRecordingStore,
    private val writers: CallRecordingWriters,
    private val clock: () -> Long = System::currentTimeMillis,
    private val bootTime: () -> Long = { System.currentTimeMillis() - SystemClock.elapsedRealtime() }
) {
    enum class Outcome {
        /** The file is a readable container and the row is `completed`. */
        COMPLETED,
        /** The file is not readable; it stays on disk and the row is `failed`. */
        FAILED_KEPT,
        /** The file held no audio; it was deleted and the row is `failed`. */
        DISCARDED,
        /** No file exists for the row; the row is `failed`. */
        MISSING,
        /** The writer may still be recording; nothing changed. */
        WRITER_ALIVE,
        /** No row in `recording` state for this call; nothing changed. */
        NOT_RECORDING,
        /** The row could not be processed; nothing changed and a later sweep retries. */
        ERROR
    }

    class Result(
        val callId: String,
        val outcome: Outcome,
        /** The file the row points to after this step, if any. */
        val path: String?,
        /** Absolute paths of files this step deleted. */
        val deleted: List<String>,
        /** True when the row was updated. */
        val rowChanged: Boolean
    ) {
        val succeeded: Boolean get() = outcome == Outcome.COMPLETED
    }

    /** The hook reports that it stopped its recorder and closed the file. */
    fun finishCall(callId: String, endedAt: Long): Result = synchronized(LOCK) {
        val row = store.find(callId)
        if (row == null || row.status != STATUS_RECORDING) notRecording(callId)
        else guarded(row) { finalize(row, endedAt, recovered = false) }
    }.also { writers.forget(callId) }

    /** The hooked process died while it held the writer token of [callId]. */
    fun finishDeadWriter(callId: String): Result = synchronized(LOCK) {
        val row = store.find(callId)
        if (row == null || row.status != STATUS_RECORDING) notRecording(callId)
        else if (writers.state(callId) != CallRecordingWriters.State.DEAD) Result(callId, Outcome.WRITER_ALIVE, row.recordingPath, emptyList(), false)
        else guarded(row) { finalize(row, null, recovered = true) }
    }.also { forgetIfFinal(it) }

    /**
     * Finalizes every `recording` row whose writer is gone. A row that fails is logged and
     * skipped; the sweep goes on with the next row.
     */
    fun recoverInterrupted(): List<Result> = synchronized(LOCK) {
        val now = clock()
        val boot = bootTime()
        store.all().filter { it.status == STATUS_RECORDING }.map { row ->
            guarded(row) {
                if (!writerGone(row, writers.state(row.callId), now, boot)) {
                    Result(row.callId, Outcome.WRITER_ALIVE, row.recordingPath, emptyList(), false)
                } else finalize(row, null, recovered = true)
            }.also { forgetIfFinal(it) }
        }
    }

    private fun forgetIfFinal(result: Result) {
        if (result.outcome != Outcome.WRITER_ALIVE && result.outcome != Outcome.ERROR) writers.forget(result.callId)
    }

    private fun writerGone(row: CallRecordingRecord, state: CallRecordingWriters.State, now: Long, boot: Long): Boolean =
        when (state) {
            CallRecordingWriters.State.ALIVE -> false
            CallRecordingWriters.State.DEAD -> true
            CallRecordingWriters.State.UNKNOWN -> {
                val file = File(row.recordingPath)
                val lastWrite = if (file.isFile) file.lastModified() else row.startedAt
                lastWrite < boot || now - lastWrite >= ORPHAN_QUIET_MS
            }
        }

    private fun finalize(row: CallRecordingRecord, endedAt: Long?, recovered: Boolean): Result {
        val file = File(row.recordingPath)
        if (!file.isFile) {
            val changed = store.markFailed(row.callId, endedAt ?: clock())
            return Result(row.callId, Outcome.MISSING, null, emptyList(), changed)
        }
        val end = endedAt ?: file.lastModified()
        return when (RecordingMedia.check(file)) {
            RecordingMedia.Verdict.PLAYABLE -> Result(row.callId, Outcome.COMPLETED, file.absolutePath,
                emptyList(), store.markCompleted(row.callId, end, recovered))
            RecordingMedia.Verdict.INVALID -> Result(row.callId, Outcome.FAILED_KEPT, file.absolutePath,
                emptyList(), store.markFailed(row.callId, end))
            RecordingMedia.Verdict.NO_AUDIO -> {
                val deleted = if (file.delete()) listOf(file.absolutePath) else emptyList()
                val changed = store.markFailed(row.callId, end)
                Result(row.callId, Outcome.DISCARDED, if (deleted.isEmpty()) file.absolutePath else null, deleted, changed)
            }
        }
    }

    private fun notRecording(callId: String) = Result(callId, Outcome.NOT_RECORDING, null, emptyList(), false)

    private inline fun guarded(row: CallRecordingRecord, block: () -> Result): Result = try {
        block()
    } catch (failure: Exception) {
        // No call identity or path enters the log.
        Log.w(TAG, "Skipped a call recording row: " + failure.javaClass.simpleName)
        Result(row.callId, Outcome.ERROR, row.recordingPath, emptyList(), false)
    }

    companion object {
        /**
         * Without a token, a row whose file has not changed for this long has no live writer.
         * MediaRecorder writes audio every few seconds while a call lasts, so six hours of silence
         * on disk does not happen during a live recording.
         */
        const val ORPHAN_QUIET_MS = 6 * 60 * 60 * 1000L
        private const val STATUS_RECORDING = "recording"
        private const val TAG = "WAEX-CallRecording"
        private val LOCK = Any()

        /** MediaServer finalizes a recording after its client dies; give it this long first. */
        private const val SETTLE_AFTER_DEATH_MS = 5_000L

        @Volatile private var processWriters: CallRecordingWriters? = null
        private val deathWork: ScheduledExecutorService by lazy {
            Executors.newSingleThreadScheduledExecutor { task -> Thread(task, "WAEX-RecordingRecovery").apply { isDaemon = true } }
        }

        /** One registry per process: a token only means something to the process that linked it. */
        @JvmStatic
        fun writers(context: Context): CallRecordingWriters = processWriters ?: synchronized(LOCK) {
            processWriters ?: context.applicationContext.let { app ->
                CallRecordingWriters { callId ->
                    deathWork.schedule({ get(app).finishDeadWriter(callId) }, SETTLE_AFTER_DEATH_MS, TimeUnit.MILLISECONDS)
                }.also { processWriters = it }
            }
        }

        @JvmStatic
        fun get(context: Context): CallRecordingFinalizer =
            CallRecordingFinalizer(CallRecordingStore.get(context), writers(context))
    }
}
