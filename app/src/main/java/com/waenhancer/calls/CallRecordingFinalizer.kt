package com.waenhancer.calls

import android.content.Context
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile

/**
 * Turns the in-progress file of a call recording into its final file and keeps the index honest.
 *
 * While a call is recorded the audio goes to `<name>.part` in a streamable container (ADTS AAC for
 * `.m4a`, Ogg for `.opus`). An MPEG-4 file has no end-of-file index until `stop()`, so a phone
 * shutdown, battery death or media server crash would lose all of it; ADTS and Ogg keep every
 * frame written before the stop. A WhatsApp crash leaves a playable file but a row stuck at
 * `recording`, which recovery completes. Two entry points finish the file:
 *
 * - [finishCall]: the recorder ended the call, normally or after a failed `stop()`.
 * - [recoverInterrupted]: rows still marked `recording` whose file has not been written for
 *   [STALE_AFTER_MS] belong to a process that died. They are finalized and marked recovered.
 *
 * Audio is never deleted unless it is shorter than [RecordingAudio.MIN_DURATION_MS]. If the
 * MPEG-4 remux fails, the ADTS bytes are kept under a playable `.aac` name.
 */
class CallRecordingFinalizer(
    private val store: CallRecordingStore,
    private val remuxer: AudioRemuxer,
    private val clock: () -> Long = System::currentTimeMillis
) {
    enum class Outcome {
        /** Final file written and the row is `completed`. */
        COMPLETED,
        /** Remux failed; the audio is kept as a `.aac` file and the row is `completed`. */
        KEPT_ADTS,
        /** Less than a second of audio; file removed and the row is `failed`. */
        DISCARDED,
        /** Could not read or rename the file; nothing changed, so a later run retries. */
        DEFERRED
    }

    /** Finalizes the recording of a call whose recorder has just stopped. */
    fun finishCall(callId: String, endedAt: Long): Outcome? = synchronized(LOCK) {
        val row = store.find(callId)
        if (row == null || row.status != STATUS_RECORDING) null
        else finalize(row, endedAt, recovered = false)
    }

    /**
     * Finalizes every `recording` row whose file stopped changing. A live recorder writes every
     * few seconds, so a row that has been quiet for [STALE_AFTER_MS] is interrupted.
     * Returns how many calls had audio salvaged.
     */
    fun recoverInterrupted(): Int = synchronized(LOCK) {
        val now = clock()
        var salvaged = 0
        for (row in store.all()) {
            if (row.status != STATUS_RECORDING) continue
            val finalFile = File(row.recordingPath)
            val partial = RecordingOutputFiles.partialFile(finalFile)
            val hadPartial = partial.isFile
            val written = if (hadPartial) partial else finalFile
            if (written.isFile && !isInterrupted(written.lastModified(), now)) continue
            val endedAt = if (written.isFile) written.lastModified() else now
            val outcome = finalize(row, endedAt, recovered = hadPartial)
            if (hadPartial && (outcome == Outcome.COMPLETED || outcome == Outcome.KEPT_ADTS)) salvaged++
        }
        salvaged
    }

    private fun finalize(row: CallRecordingRecord, endedAt: Long, recovered: Boolean): Outcome {
        val finalFile = File(row.recordingPath)
        val partial = RecordingOutputFiles.partialFile(finalFile)
        if (!partial.isFile) {
            // A recording written directly to its final name (older builds), or a crash after the
            // partial file was already replaced. The file is whatever is on disk.
            if (finalFile.isFile && finalFile.length() > 0) {
                store.markCompleted(row.callId, endedAt, finalFile.absolutePath, recovered = false)
                return Outcome.COMPLETED
            }
            finalFile.delete()
            store.markFailed(row.callId, endedAt)
            return Outcome.DISCARDED
        }
        val extension = "." + finalFile.extension
        val scan = try {
            RecordingAudio.scan(partial, extension)
        } catch (_: IOException) {
            return Outcome.DEFERRED
        }
        if (scan.durationMs < RecordingAudio.MIN_DURATION_MS) {
            partial.delete()
            store.markFailed(row.callId, endedAt)
            return Outcome.DISCARDED
        }
        if (scan.validBytes < partial.length()) truncate(partial, scan.validBytes)
        if (!RecordingAudio.isAdtsExtension(extension)) {
            return if (partial.renameTo(finalFile)) {
                store.markCompleted(row.callId, endedAt, finalFile.absolutePath, recovered)
                Outcome.COMPLETED
            } else Outcome.DEFERRED
        }
        val scratch = RecordingOutputFiles.scratchFile(finalFile)
        scratch.delete()
        val remuxed = try {
            remuxer.remuxAdtsToM4a(partial, scratch) && scratch.length() > 0
        } catch (_: Exception) {
            false
        }
        if (remuxed && scratch.renameTo(finalFile)) {
            partial.delete()
            store.markCompleted(row.callId, endedAt, finalFile.absolutePath, recovered)
            return Outcome.COMPLETED
        }
        scratch.delete()
        val aac = File(finalFile.parentFile, finalFile.nameWithoutExtension + ".aac")
        return if (partial.renameTo(aac)) {
            store.markCompleted(row.callId, endedAt, aac.absolutePath, recovered)
            Outcome.KEPT_ADTS
        } else Outcome.DEFERRED
    }

    private fun truncate(file: File, length: Long) {
        try {
            RandomAccessFile(file, "rw").use { it.setLength(length) }
        } catch (_: IOException) {
            // The reader stops at the last complete frame anyway.
        }
    }

    companion object {
        /** A live recorder writes every few seconds; this long without a write means it is gone. */
        const val STALE_AFTER_MS = 60_000L
        private const val STATUS_RECORDING = "recording"
        private val LOCK = Any()

        @JvmStatic
        fun isInterrupted(lastModified: Long, now: Long): Boolean = now - lastModified >= STALE_AFTER_MS

        @JvmStatic
        fun get(context: Context): CallRecordingFinalizer =
            CallRecordingFinalizer(CallRecordingStore.get(context), AdtsRemuxer())
    }
}
