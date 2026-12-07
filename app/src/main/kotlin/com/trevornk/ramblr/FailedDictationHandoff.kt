package com.trevornk.ramblr

import java.io.File
import java.io.IOException
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

/**
 * #408: when a dictation that the user finished (stop tap or max-duration) ends without a
 * transcript because of an *error* (offline, provider failure, exhausted fallback chain, watchdog
 * timeout), the recording is the user's only copy. Instead of deleting it, it is filed as a FAILED
 * [AudioJob] of kind RECORDED in the audio-file job system (#285), where "Try again" is already
 * wired. Retry is always an explicit tap; the result goes to History/clipboard through the normal
 * job path, never into the (possibly gone) text field.
 *
 * Audio stays in app-private `filesDir/audio_jobs`, which neither backup rule file includes
 * (both are include-only). Nothing here logs paths or audio.
 */
internal object FailedDictationHandoff {
    private const val SAMPLE_RATE = 16_000

    /**
     * Copies [pcm] (raw 16 kHz mono PCM16) into the job directory as a WAV -- the job decoder reads
     * containers, so a header is needed and a plain rename is not possible -- publishes it with an
     * atomic rename, then persists the job. Returns the job only once BOTH are durable; on any
     * failure everything half-written is removed and null is returned, so the caller keeps its
     * delete-and-report-error behavior and must not claim anything was saved.
     */
    fun save(
        filesDir: File,
        store: AudioJobStore,
        pcm: File,
        displayName: String,
        failure: JobFailure,
        now: Long = System.currentTimeMillis(),
        id: String = UUID.randomUUID().toString(),
    ): AudioJob? {
        val size = pcm.length()
        if (!pcm.isFile || size <= 0L) return null
        val dest = AudioJobFiles.sourceFile(filesDir, id)
        val part = File(dest.parentFile, "${dest.name}.part")
        return try {
            part.outputStream().buffered(256 * 1024).use { out ->
                out.write(WavWriter.header(size))
                pcm.inputStream().use { it.copyTo(out) }
            }
            if (part.length() != size + 44) throw IOException("short copy")
            if (!part.renameTo(dest)) throw IOException("rename failed")
            val job = AudioJob(
                id = id,
                displayName = displayName,
                kind = JobKind.RECORDED,
                status = JobStatus.FAILED,
                createdAt = now,
                hasLocalAudio = true,
                durationMs = size / 2 * 1000 / SAMPLE_RATE,
                failure = failure,
            )
            store.upsert(job)
            if (store.get(id) == null) throw IOException("job not persisted")
            job
        } catch (e: Exception) {
            part.delete()
            dest.delete()
            runCatching { store.delete(id) }
            null
        }
    }
}

/**
 * One finished recording's terminal outcome, decided exactly once however many callbacks fire
 * (a watchdog-cancelled call and its own late failure callback, a fallback walk and a reset...).
 * The first of [retainOrDiscard] / [discard] wins; later calls only make sure temp files are gone.
 *
 * [save] must durably hand [pcm] off and return the persisted job, or null; [onSaved] announces it.
 * Temp files are deleted only after [save] returned, so a failed handoff never loses audio that a
 * delete-first order would have lost, and a successful one never leaves a duplicate behind.
 */
internal class FinishedDictation(
    private val pcm: File,
    private val save: (File, JobFailure) -> AudioJob?,
    private val onSaved: (AudioJob) -> Unit = {},
) {
    private val handled = AtomicBoolean(false)
    @Volatile private var savedJob: AudioJob? = null

    /** True when the recording is now (or was already) safely in the job list. */
    fun retainOrDiscard(failure: JobFailure, vararg alsoDelete: File?): Boolean {
        if (handled.compareAndSet(false, true)) {
            val job = runCatching { save(pcm, failure) }.getOrNull()
            savedJob = job
            if (job != null) runCatching { onSaved(job) }
        }
        deleteTemp(alsoDelete)
        return savedJob != null
    }

    /** Explicit cancel / shutdown / not-an-error: no job, audio gone. */
    fun discard(vararg alsoDelete: File?) {
        handled.set(true)
        deleteTemp(alsoDelete)
    }

    private fun deleteTemp(alsoDelete: Array<out File?>) {
        pcm.delete()
        alsoDelete.forEach { it?.delete() }
    }

    companion object {
        const val SAVED_STATUS = "Transcription failed — recording saved to Audio files"

        /** Keeps a specific, actionable reason in front of the "saved" notice (e.g. no model installed). */
        fun savedWithReason(reason: String): String = "$reason — recording saved to Audio files"

        /** Toast/status text for a terminal error; only claims "saved" when it really is. */
        fun statusFor(saved: Boolean, error: String?): String =
            if (saved) SAVED_STATUS else "Error: ${error ?: "transcription failed"}"
    }
}
