package com.trevornk.ramblr

import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioRecordingConfiguration
import android.media.MediaRecorder
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import java.io.File
import kotlin.concurrent.thread

/**
 * Owns the AudioRecord lifecycle end-to-end on a single reader thread: validate -> record ->
 * drain -> stop -> release. Callers (the UI thread, or `onDestroy`) only ever flip [stateMachine]
 * away from RECORDING; the reader thread is the sole owner of the `AudioRecord` instance and the
 * only thread that stops or releases it, so a released recorder is never read from cross-thread.
 *
 * PCM is streamed straight to a temp file in `cacheDir` instead of an in-memory buffer, so heap
 * stays flat for the duration of a recording, and a max recording duration auto-stops into
 * TRANSCRIBING with user feedback instead of growing unbounded.
 */
open class RecordingEngine(
    private val cacheDir: File,
    private val stateMachine: RecordingStateMachine,
    private val captureInstrumentationEnabled: Boolean = false,
    /** Used only to observe client silencing (#464); null disables the callback signal and the
     *  zero-chunk fallback in [ClientSilenceDetector] still applies. */
    private val audioManager: AudioManager? = null,
) {
    /** [SILENCED]: another (privacy-sensitive) recorder took the mic and the platform silenced our
     *  AudioRecord for a sustained period (#464); audio from the silencing onset is trimmed. */
    enum class StopReason { USER, MAX_DURATION, ERROR, SILENCED }

    /**
     * Bench-only capture health counters collected on the reader thread (zero cost and null in
     * production builds). Carries counts and monotonic durations only — never audio or text.
     */
    data class CaptureStats(
        val sampleRateHz: Int,
        val bufferSizeBytes: Int,
        val captureDurationMs: Long,
        val captureToFirstReadMs: Long?,
        val readCalls: Long,
        val framesRead: Long,
        val expectedFrames: Long,
        val shortReads: Long,
        val oddByteReads: Long,
        val zeroReads: Long,
        val readErrors: Long,
        val lastReadErrorCode: Int?,
        val readGaps: Long,
        val gapThresholdMs: Long,
        val maxInterReadMs: Long,
        val maxOnChunkUs: Long,
        val pcmBytesWritten: Long,
    )

    /**
     * Pure, lock-free capture counter accumulator owned exclusively by the reader thread
     * (and directly unit-testable on the JVM without [AudioRecord]).
     */
    internal class CaptureStatsAccumulator(
        private val sampleRateHz: Int,
        private val bufferSizeBytes: Int,
    ) {
        private val nominalBufferNs: Long =
            ((bufferSizeBytes / 2).coerceAtLeast(1).toLong() * 1_000_000_000L) / sampleRateHz.toLong()
        private val gapThresholdNs: Long = maxOf(nominalBufferNs * 2L, MIN_GAP_THRESHOLD_NS)

        private var startNs: Long = 0L
        private var firstReadEndNs: Long? = null
        private var lastPositiveReadEndNs: Long = 0L
        private var readCalls: Long = 0L
        private var framesRead: Long = 0L
        private var shortReads: Long = 0L
        private var oddByteReads: Long = 0L
        private var zeroReads: Long = 0L
        private var readErrors: Long = 0L
        private var lastReadErrorCode: Int? = null
        private var readGaps: Long = 0L
        private var maxInterReadNs: Long = 0L
        private var maxOnChunkUs: Long = 0L

        fun onCaptureStarted(nowNs: Long) {
            startNs = nowNs
        }

        fun onReadReturned(bytesRead: Int, readEndNs: Long) {
            readCalls++
            when {
                bytesRead > 0 -> {
                    if (firstReadEndNs == null) {
                        firstReadEndNs = readEndNs
                    } else {
                        val interReadNs = (readEndNs - lastPositiveReadEndNs).coerceAtLeast(0L)
                        if (interReadNs > maxInterReadNs) maxInterReadNs = interReadNs
                        if (interReadNs > gapThresholdNs) readGaps++
                    }
                    lastPositiveReadEndNs = readEndNs
                    framesRead += (bytesRead / 2).toLong()
                    if (bytesRead < bufferSizeBytes) shortReads++
                    if ((bytesRead and 1) != 0) oddByteReads++
                }
                bytesRead == 0 -> zeroReads++
                else -> {
                    readErrors++
                    lastReadErrorCode = bytesRead
                }
            }
        }

        /** #474: excludes a pause from the duration and inter-read gap figures. */
        fun onPauseGap(gapNs: Long) {
            startNs += gapNs
            firstReadEndNs = firstReadEndNs?.let { it + gapNs }
            lastPositiveReadEndNs += gapNs
        }

        fun onChunkCompleted(durationNs: Long) {
            val us = durationNs.coerceAtLeast(0L) / 1_000L
            if (us > maxOnChunkUs) maxOnChunkUs = us
        }

        fun finish(endNs: Long, pcmBytesWritten: Long): CaptureStats {
            val spanEndNs = if (firstReadEndNs != null) lastPositiveReadEndNs else endNs
            val durationNs = (spanEndNs - startNs).coerceAtLeast(0L)
            val expectedFrames = (durationNs * sampleRateHz.toLong()) / 1_000_000_000L
            val captureToFirstReadMs = firstReadEndNs?.let { ((it - startNs).coerceAtLeast(0L)) / 1_000_000L }
            return CaptureStats(
                sampleRateHz = sampleRateHz,
                bufferSizeBytes = bufferSizeBytes,
                captureDurationMs = durationNs / 1_000_000L,
                captureToFirstReadMs = captureToFirstReadMs,
                readCalls = readCalls,
                framesRead = framesRead,
                expectedFrames = expectedFrames,
                shortReads = shortReads,
                oddByteReads = oddByteReads,
                zeroReads = zeroReads,
                readErrors = readErrors,
                lastReadErrorCode = lastReadErrorCode,
                readGaps = readGaps,
                gapThresholdMs = gapThresholdNs / 1_000_000L,
                maxInterReadMs = maxInterReadNs / 1_000_000L,
                maxOnChunkUs = maxOnChunkUs,
                pcmBytesWritten = pcmBytesWritten,
            )
        }

        companion object {
            /** Floor so jitter on small buffers (~40 ms) is not misclassified as a scheduling gap. */
            const val MIN_GAP_THRESHOLD_NS = 100_000_000L
        }
    }

    /**
     * [pcmFile] is non-null only when there is audio to hand off to transcription; the caller
     * owns deleting it once read. [discarded] is true when the recording was torn down without
     * ever reaching TRANSCRIBING (e.g. the service was destroyed mid-recording) — callers must
     * not transcribe in that case.
     */
    data class Result(
        val pcmFile: File?,
        val bytesRecorded: Long,
        val discarded: Boolean,
        val stopReason: StopReason,
        val errorMessage: String? = null,
        /**
         * The finalized `.m4a` produced by an [AacEncoderSession] tee'd through this recording's
         * `onChunk` (#109), when the caller opted into compressed cloud uploads and the encode
         * actually produced usable audio. Always null when that opt-in is off (see
         * [CompressedUploadToggle]) -- [RecordingEngine] itself has no knowledge of compression,
         * this field only exists so the caller (which does own the encoder session, same as it
         * owns [SilenceAutoStopSession]) can attach the finished file onto the [Result] it
         * receives via `onFinished`, keeping the compressed file's lifetime attached 1:1 to
         * [pcmFile]'s from that point on -- both travel together and are deleted together by
         * every downstream call site, mirroring [pcmFile]'s own discard/delete discipline.
         */
        val compressedFile: File? = null,
        /** Bench-only capture stats; always null in production builds. */
        val captureStats: CaptureStats? = null,
        /** #474: the recording was stopped (or discarded) while paused. */
        val stoppedWhilePaused: Boolean = false,
    )

    companion object {
        private const val TAG = "RecordingEngine"
        private const val PAUSE_POLL_MS = 50L
        const val SAMPLE_RATE = 16000
        const val MAX_DURATION_MS = 10 * 60 * 1000L

        // Backstop independent of the elapsed-time cap: 16kHz mono 16-bit is 32,000 bytes/sec.
        const val MAX_BYTES = 32_000L * (MAX_DURATION_MS / 1000L)

        /** Monotonic id of the current recording session, shared across ALL RecordingEngine
         *  instances (#88 item 6 / H2). The service creates a fresh engine per recording, so an
         *  *instance*-private counter never changed across instances: an old reader stalled in
         *  onChunk/read across a stop->cancel->new-tap sequence saw its own generation as still
         *  current forever, then observed the shared state machine back in RECORDING (the NEW
         *  session) and resumed feeding audio concurrently with the new reader (mic contention,
         *  and it could CAS the new session's RECORDING->TRANSCRIBING, killing a live dictation).
         *  A process-wide counter makes every new recording's start() supersede all prior readers,
         *  so a resurrected reader sees generation != myGeneration and exits at its next check. */
        private val sessionGeneration = java.util.concurrent.atomic.AtomicInteger(0)

        /**
         * For a [StopReason.SILENCED] result with audio, truncates [pcmFile] to [onsetBytes]
         * (clamped to what was written) and reports only that. Returns a null `pcmFile` when
         * nothing before the onset remains (or the truncate fails -- never hand zeros on).
         * Any other result is returned untouched.
         */
        internal fun trimSilencedTail(result: Result, pcmFile: File, onsetBytes: Long): Result {
            if (result.stopReason != StopReason.SILENCED || result.pcmFile == null) return result
            val keep = onsetBytes.coerceIn(0L, result.bytesRecorded).let { it - (it % 2) }
            return try {
                java.io.RandomAccessFile(pcmFile, "rw").use { it.setLength(keep) }
                result.copy(pcmFile = if (keep > 0L) pcmFile else null, bytesRecorded = keep)
            } catch (e: Exception) {
                Log.e(TAG, "Failed to trim silenced PCM tail", e)
                result.copy(pcmFile = null, bytesRecorded = 0L)
            }
        }
    }

    @Volatile private var readerThread: Thread? = null

    // --- Pause (#474) ---
    // The reader thread releases the AudioRecord itself and then waits; [resume] opens a new one
    // and hands it to that same reader, so the PCM file, byte count and every tee carry on.
    private enum class PauseState { LIVE, PAUSING, PAUSED }

    private val pauseLock = Object()
    @Volatile private var pauseState = PauseState.LIVE
    private var resumedRecord: AudioRecord? = null // guarded by pauseLock
    @Volatile private var onPaused: ((String?) -> Unit)? = null
    @Volatile private var bufferBytes = 0

    /** True only once the microphone has actually been released for a pause. */
    open fun isPaused(): Boolean = pauseState == PauseState.PAUSED && stateMachine.isRecording()

    /**
     * Asks the reader thread to release the microphone and hold the recording open. [onPaused] runs
     * on the reader thread once the recorder is released (argument null), and again if a later
     * resumed recorder fails (argument = reason); it does not run if the recording ends first.
     * Returns false if there is no live recording to pause.
     */
    open fun requestPause(onPaused: (String?) -> Unit): Boolean = synchronized(pauseLock) {
        if (pauseState != PauseState.LIVE || readerThread?.isAlive != true || !stateMachine.isRecording()) {
            return false
        }
        this.onPaused = onPaused
        pauseState = PauseState.PAUSING
        true
    }

    /**
     * Re-acquires the microphone for a paused recording. Returns false, leaving the recording
     * paused and its audio intact, if not paused or the mic can't be had.
     */
    open fun resume(): Boolean = synchronized(pauseLock) {
        if (pauseState != PauseState.PAUSED || !stateMachine.isRecording()) return false
        val record = openRecorder(bufferBytes) ?: return false
        try {
            record.startRecording()
        } catch (e: Exception) {
            Log.e(TAG, "Failed to resume recording", e)
            record.release()
            return false
        }
        if (record.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
            Log.e(TAG, "AudioRecord did not start on resume (mic busy?)")
            record.release()
            return false
        }
        resumedRecord = record
        pauseState = PauseState.LIVE
        pauseLock.notifyAll()
        true
    }

    /** Wall clock behind the duration cap; a seam for tests. */
    internal open fun nowMs(): Long = System.currentTimeMillis()

    /** A new, initialized (not yet started) recorder, or null. A seam for tests. */
    internal open fun openRecorder(bufSize: Int): AudioRecord? {
        val audioRecord = try {
            AudioRecord(
                MediaRecorder.AudioSource.MIC, SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, bufSize
            )
        } catch (e: Exception) {
            Log.e(TAG, "AudioRecord construction failed", e)
            return null
        }

        if (audioRecord.state != AudioRecord.STATE_INITIALIZED) {
            audioRecord.release()
            Log.e(TAG, "AudioRecord failed to initialize (mic busy?)")
            return null
        }
        return audioRecord
    }

    /**
     * Validates the mic and starts the reader thread synchronously. Returns false with no side
     * effects if the AudioRecord could not be acquired (mic busy, permission race, bad
     * buffer size) — the caller should surface that as user feedback ("mic busy") rather than
     * crash. [onFinished] runs on the reader thread; callers must hop back to the main thread
     * themselves before touching UI (a MAX_DURATION stop is signalled via [Result.stopReason], not
     * a separate callback). [onChunk] is an optional tee (#29): called
     * with each freshly-read buffer and its valid length right after every successful
     * `AudioRecord.read`, before it's written to [PcmFileBuffer] — e.g. to feed live audio to a
     * streaming recognizer. Defaults to a no-op so callers that don't need it (the common case)
     * are unaffected. A throwing [onChunk] is caught and logged rather than tearing down the
     * recording, since a bug in an optional preview feature must never break base recording.
     */
    open fun start(
        onFinished: (Result) -> Unit,
        onChunk: (ByteArray, Int) -> Unit = { _, _ -> }
    ): Boolean {
        val bufSize = AudioRecord.getMinBufferSize(
            SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT
        )
        if (bufSize <= 0) {
            Log.e(TAG, "getMinBufferSize failed: $bufSize")
            return false
        }

        bufferBytes = bufSize
        val audioRecord = openRecorder(bufSize) ?: return false

        if (!stateMachine.tryStartRecording()) {
            audioRecord.release()
            return false
        }

        // Temp-file creation can fail under cache-dir/disk pressure (plausible on a phone
        // carrying multi-GB models). We already hold the RECORDING claim and the mic here, so a
        // throw must unwind both -- otherwise the state machine is wedged in RECORDING forever
        // and the mic handle leaks (#85).
        val pcmFile = try {
            File.createTempFile("rec_", ".pcm", cacheDir)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to create PCM temp file", e)
            audioRecord.release()
            stateMachine.reset()
            return false
        }
        try {
            audioRecord.startRecording()
        } catch (e: Exception) {
            Log.e(TAG, "Failed to start recording", e)
            pcmFile.delete()
            audioRecord.release()
            stateMachine.reset()
            return false
        }

        val captureStartNs = if (captureInstrumentationEnabled) SystemClock.elapsedRealtimeNanos() else 0L
        val myGeneration = sessionGeneration.incrementAndGet()
        readerThread = thread(name = "RecordingEngine-reader") {
            var stopReason = StopReason.USER
            var errorMessage: String? = null
            val buf = ByteArray(bufSize)
            var startedAt = nowMs() // shifted forward over each pause (#474)
            val captureAccumulator = if (captureInstrumentationEnabled) {
                CaptureStatsAccumulator(SAMPLE_RATE, bufSize).apply { onCaptureStarted(captureStartNs) }
            } else null

            // Opening the file-backed buffer can also fail under disk pressure. It must not
            // throw out of this bare thread (process death) with the recorder unreleased --
            // funnel the failure through the same ERROR result path as a mid-recording
            // exception (#85).
            val fileBuffer = try {
                PcmFileBuffer(pcmFile, MAX_BYTES)
            } catch (e: Exception) {
                Log.e(TAG, "Failed to open PCM buffer", e)
                try { audioRecord.stop() } catch (_: Exception) {}
                audioRecord.release()
                val superseded = sessionGeneration.get() != myGeneration
                if (RecorderHandoff.shouldClaimTranscribing(superseded)) stateMachine.tryStartTranscribing()
                val discarded = RecorderHandoff.discarded(superseded, stateMachine.current())
                pcmFile.delete()
                onFinished(Result(null, 0L, discarded, StopReason.ERROR, e.message))
                return@thread
            }

            // Client-silencing observation (#464). The callback only flips this volatile verdict.
            // Own-app recording configurations are NOT redacted for unprivileged apps (the
            // platform only withholds other apps' configs), so clientAudioSessionId is visible.
            // One observation and one detector per recorder: a resume (#474) starts afresh.
            var record: AudioRecord? = audioRecord
            var observation = SilenceObservation(audioRecord)
            var silenceDetector = ClientSilenceDetector()
            var silenceCandidateBytes = -1L // bytes written when the current candidate began
            var zeroRunStartBytes = -1L     // bytes written when the current all-zero run began
            var silencedOnsetBytes = -1L
            var resumed = false
            var stoppedWhilePaused = false

            fun releaseRecorder() {
                val current = record ?: return
                record = null
                observation.unregister()
                try { current.stop() } catch (_: Exception) {}
                current.release()
            }

            val result = fileBuffer.use { buffer ->
                // Silence check, tee and write for the [n] bytes in [buf]; false ends the recording.
                fun consume(n: Int): Boolean {
                    val allZero = ClientSilenceDetector.isAllZero(buf, n)
                    if (allZero) {
                        if (zeroRunStartBytes < 0L) zeroRunStartBytes = buffer.bytesWritten
                    } else {
                        zeroRunStartBytes = -1L
                    }
                    val silenceState = silenceDetector.update(
                        nowMs = SystemClock.elapsedRealtime(),
                        callbackSilenced = observation.silenced.get(),
                        chunkAllZero = allZero,
                        chunkAudioMs = (n / 2) * 1000L / SAMPLE_RATE,
                    )
                    if (silenceState != ClientSilenceDetector.State.CLEAR) {
                        if (silenceCandidateBytes < 0L) silenceCandidateBytes = buffer.bytesWritten
                    } else {
                        silenceCandidateBytes = -1L
                    }
                    if (silenceState == ClientSilenceDetector.State.SILENCED) {
                        // Onset: start of the running zero run when present, else candidate
                        // start. Even-aligned.
                        val onset = if (zeroRunStartBytes >= 0L) zeroRunStartBytes else silenceCandidateBytes
                        silencedOnsetBytes = onset - (onset % 2)
                        stopReason = StopReason.SILENCED
                        return false // this and later chunks are neither teed nor written
                    }
                    if (captureAccumulator != null) {
                        val chunkStartNs = SystemClock.elapsedRealtimeNanos()
                        try { onChunk(buf, n) } catch (e: Exception) { Log.e(TAG, "onChunk failed", e) }
                        captureAccumulator.onChunkCompleted(SystemClock.elapsedRealtimeNanos() - chunkStartNs)
                    } else {
                        try { onChunk(buf, n) } catch (e: Exception) { Log.e(TAG, "onChunk failed", e) }
                    }
                    if (!buffer.write(buf, 0, n)) {
                        stopReason = StopReason.MAX_DURATION
                        return false
                    }
                    return true
                }

                // The recorder is already released. Reports the pause and waits for resume(),
                // or for the recording to end (stop, discard, teardown, supersession).
                fun holdPaused(failure: String?) {
                    val pausedAtMs = nowMs()
                    val pausedAtNs = SystemClock.elapsedRealtimeNanos()
                    synchronized(pauseLock) { pauseState = PauseState.PAUSED }
                    if (stateMachine.isRecording() && sessionGeneration.get() == myGeneration) {
                        onPaused?.invoke(failure)
                    }
                    val next = synchronized(pauseLock) {
                        while (resumedRecord == null && stateMachine.isRecording() &&
                            sessionGeneration.get() == myGeneration
                        ) {
                            pauseLock.wait(PAUSE_POLL_MS)
                        }
                        resumedRecord.also { resumedRecord = null }
                    }
                    if (next == null) {
                        stoppedWhilePaused = true
                        return
                    }
                    record = next
                    resumed = true
                    observation = SilenceObservation(next)
                    silenceDetector = ClientSilenceDetector()
                    silenceCandidateBytes = -1L
                    zeroRunStartBytes = -1L
                    startedAt += nowMs() - pausedAtMs
                    captureAccumulator?.onPauseGap(SystemClock.elapsedRealtimeNanos() - pausedAtNs)
                }

                try {
                    while (stateMachine.isRecording() && sessionGeneration.get() == myGeneration) {
                        if (RecordingDurationCap.exceeded(startedAt, nowMs(), MAX_DURATION_MS)) {
                            stopReason = StopReason.MAX_DURATION
                            break
                        }
                        val current = record ?: break
                        if (pauseState == PauseState.PAUSING) {
                            // Keep what the recorder had already captured: its buffer is bufSize,
                            // so one non-blocking read takes all of it.
                            val tail = current.read(buf, 0, buf.size, AudioRecord.READ_NON_BLOCKING)
                            if (tail > 0 && !consume(tail)) break
                            releaseRecorder()
                            holdPaused(null)
                            continue
                        }
                        val n = current.read(buf, 0, buf.size)
                        captureAccumulator?.onReadReturned(n, SystemClock.elapsedRealtimeNanos())
                        if (n <= 0) {
                            // #474: a resumed recorder that fails must not cost the audio already
                            // captured -- fall back to paused so the user can still transcribe it.
                            if (resumed && stateMachine.isRecording()) {
                                releaseRecorder()
                                holdPaused("AudioRecord.read returned $n")
                                continue
                            }
                            if (n < 0) {
                                errorMessage = "AudioRecord.read returned $n"
                                stopReason = StopReason.ERROR
                            }
                            break
                        }
                        if (!consume(n)) break
                    }
                } catch (e: Exception) {
                    errorMessage = e.message
                    stopReason = StopReason.ERROR
                } finally {
                    releaseRecorder()
                    // A resume() that raced the end of the recording left a recorder behind.
                    synchronized(pauseLock) {
                        pauseState = PauseState.LIVE
                        resumedRecord?.let { orphan ->
                            try { orphan.stop() } catch (_: Exception) {}
                            orphan.release()
                        }
                        resumedRecord = null
                    }
                }

                // Claim the RECORDING -> TRANSCRIBING transition ourselves if nobody else has
                // (max-duration/error paths, where we're the one detecting the stop condition).
                // This is a no-op if the caller already made this transition (user-initiated
                // stop) — checking the *current* state afterwards, rather than this call's
                // return value, is what lets both callers agree on the outcome instead of
                // whoever loses the race being treated as "discarded".
                //
                // BUT a superseded reader (a newer recording has bumped the shared generation
                // counter past ours) must NOT claim: that transition now belongs to the NEW
                // session's RECORDING, and stealing it would discard the user's in-progress second
                // dictation (H2). A superseded reader always discards its own audio instead.
                val superseded = sessionGeneration.get() != myGeneration
                if (RecorderHandoff.shouldClaimTranscribing(superseded)) stateMachine.tryStartTranscribing()
                val discarded = RecorderHandoff.discarded(superseded, stateMachine.current())
                val bytes = buffer.bytesWritten
                val captureStats = captureAccumulator?.finish(SystemClock.elapsedRealtimeNanos(), bytes)
                Result(
                    pcmFile = if (!discarded && bytes > 0L) pcmFile else null,
                    bytesRecorded = bytes,
                    discarded = discarded,
                    stopReason = stopReason,
                    errorMessage = errorMessage,
                    captureStats = captureStats,
                    stoppedWhilePaused = stoppedWhilePaused,
                )
            }

            // The file-backed buffer must be closed before the handoff reads the file; otherwise
            // the reader thread can synchronously re-open the PCM file while its FileOutputStream
            // is still open.
            // Drop everything from the silencing onset on (#464) so zeros are never transcribed.
            // Done after close, before the handoff reads the file.
            val finalResult = trimSilencedTail(result, pcmFile, silencedOnsetBytes)
            if (finalResult.pcmFile == null) pcmFile.delete()
            onFinished(finalResult)
        }
        return true
    }

    /** The #464 client-silencing observation for one recorder. */
    private inner class SilenceObservation(audioRecord: AudioRecord) {
        val silenced = java.util.concurrent.atomic.AtomicReference<Boolean?>(null)
        private val sessionId = audioRecord.audioSessionId
        private val callback = if (audioManager != null) {
            object : AudioManager.AudioRecordingCallback() {
                override fun onRecordingConfigChanged(configs: List<AudioRecordingConfiguration>) {
                    if (sessionId <= 0) return
                    for (c in configs) {
                        if (c.clientAudioSessionId == sessionId) {
                            silenced.set(c.isClientSilenced)
                            return
                        }
                    }
                }
            }
        } else null

        init {
            if (audioManager != null && callback != null) {
                try {
                    // Push-based and cheap; the callback runs on main and only stores a flag.
                    audioManager.registerAudioRecordingCallback(callback, Handler(Looper.getMainLooper()))
                } catch (e: Exception) {
                    Log.w(TAG, "registerAudioRecordingCallback failed; zero-chunk fallback only", e)
                }
                try {
                    audioRecord.activeRecordingConfiguration?.isClientSilenced?.let {
                        silenced.compareAndSet(null, it)
                    }
                } catch (e: Exception) {
                    Log.w(TAG, "activeRecordingConfiguration lookup failed", e)
                }
            }
        }

        fun unregister() {
            if (audioManager != null && callback != null) {
                try { audioManager.unregisterAudioRecordingCallback(callback) } catch (_: Exception) {}
            }
        }
    }

    /**
     * Blocks until the reader thread has stopped/released the recorder, or [timeoutMs] elapses.
     * Returns true only when teardown is confirmed, so lifecycle owners do not hand microphone
     * ownership to a replacement host while a timed-out reader is still alive.
     */
    open fun awaitTeardown(timeoutMs: Long = 2000): Boolean {
        readerThread?.join(timeoutMs)
        return readerThread?.isAlive != true
    }

    /** Non-blocking teardown probe used by terminal reset paths before releasing a session lease. */
    open fun isReaderTeardownPending(): Boolean = readerThread?.isAlive == true
}
