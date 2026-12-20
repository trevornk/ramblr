package com.trevornk.ramblr

import android.content.SharedPreferences
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/**
 * Configuration for incremental completed-segment local transcription (#440).
 *
 * Production builds always have `BuildConfig.LOCAL_BENCH_440 == false`, so [isBenchBuild] is
 * false (keeping bench telemetry dormant) while [isEnabled] returns true unconditionally for
 * qualifying local routes regardless of SharedPreferences state.
 *
 * In explicit local-bench debug builds (`BuildConfig.LOCAL_BENCH_440 == true`), [isEnabled]
 * still defaults to true and honors [PREF_KEY] so A/B runs can force incremental decode off.
 */
internal object IncrementalLocalDecodeConfig {
    const val PREF_KEY = "bench_incremental_local_decode"

    fun isBenchBuild(
        isDebug: Boolean = BuildConfig.DEBUG,
        isLocalBench440: Boolean = BuildConfig.LOCAL_BENCH_440,
    ): Boolean = isDebug && isLocalBench440

    fun isEnabled(
        prefs: SharedPreferences,
        isDebug: Boolean = BuildConfig.DEBUG,
        isLocalBench440: Boolean = BuildConfig.LOCAL_BENCH_440,
    ): Boolean {
        if (!isBenchBuild(isDebug, isLocalBench440)) return true
        return prefs.getBoolean(PREF_KEY, true)
    }
}

internal enum class IncrementalDecodeStatus {
    COMMITTED,
    DISABLED,
    INELIGIBLE_ROUTE,
    SKIPPED_MODEL_NOT_READY,
    SKIPPED_VAD_MISSING,
    FALLBACK_VAD_INIT_FAILED,
    FALLBACK_QUEUE_OVERFLOW,
    FALLBACK_SPECULATIVE_ERROR,
    FALLBACK_MODEL_CHANGED,
    FALLBACK_BYTE_MISMATCH,
    FALLBACK_BOUNDARY_INVARIANT,
    FALLBACK_CANCELLED,
}

/**
 * Bench-only telemetry for one local dictation's incremental-decode lifecycle.
 * Strictly numeric/boolean/enum metadata — never contains transcript text or audio bytes.
 */
data class IncrementalLocalStage(
    val enabled: Boolean,
    val usedIncremental: Boolean,
    val status: String,
    val fallbackTriggered: Boolean,
    val preStopDecodedSegments: Int,
    val inFlightAtStopSegments: Int,
    val postStopDecodedSegments: Int,
    val totalSegments: Int,
    val wastedPreStopDecodedSegments: Int,
    val maxQueuedChunks: Int,
    val maxQueuedBytes: Int,
    val preStopDecodeMs: Long,
    val reconcileWaitMs: Long?,
)

/** Combined bench-only capture + incremental-decode record serialized into benchmark_log.jsonl. */
data class LocalBenchStage(
    val capture: RecordingEngine.CaptureStats?,
    val incremental: IncrementalLocalStage,
)

/** Cached result of one Silero-VAD-closed segment with exact sample boundaries. */
internal data class CachedDecodedSegment(
    val index: Int,
    val preRollStart: Int,
    val vadStart: Int,
    val vadEnd: Int,
    val text: String,
)

internal sealed class IncrementalReconcileResult {
    data class Committed(
        val text: String,
        val stage: IncrementalLocalStage,
        val postStopTimingDecodeMs: Long? = null,
    ) : IncrementalReconcileResult()

    data class Fallback(
        val status: IncrementalDecodeStatus,
        val preStopDecodedBeforeFallback: Int,
        val maxQueuedChunks: Int,
        val maxQueuedBytes: Int,
        val preStopDecodeMs: Long,
        val reconcileWaitMs: Long?,
    ) : IncrementalReconcileResult()
}

/**
 * Single bounded serial daemon worker owned by [DictationRuntime] for incremental
 * completed-segment local decode (#440). Lazily allocates its thread only when a qualifying
 * session is actually submitted, so cloud-only or ineligible routes never create a thread.
 */
internal class IncrementalLocalDecodeWorker(
    private val onError: (String, Throwable) -> Unit = { _, _ -> },
) {
    private var executor: ExecutorService? = null
    private var shutDown = false

    @Synchronized
    fun submit(task: Runnable): Boolean {
        if (shutDown) return false
        val exec = executor ?: Executors.newSingleThreadExecutor { r ->
            Thread(r, "LocalIncrementalDecode-worker").apply { isDaemon = true }
        }.also { executor = it }
        return try {
            exec.execute(task)
            true
        } catch (e: Exception) {
            onError("Incremental local decode worker submit failed", e)
            false
        }
    }

    @Synchronized
    fun shutdown() {
        shutDown = true
        executor?.shutdownNow()
        executor = null
    }
}

/**
 * Verifies exact, monotonic, non-overlapping segment boundaries over the whole-audio VAD stream.
 * Any violation forces fallback to the untouched 1.1.1 post-stop path.
 */
internal fun verifySegmentPartition(
    segments: List<CachedDecodedSegment>,
    totalSamplesFed: Int,
): Boolean {
    var prevEnd = 0
    for ((i, seg) in segments.withIndex()) {
        if (seg.index != i) return false
        if (seg.preRollStart < prevEnd) return false
        if (seg.vadStart < seg.preRollStart) return false
        if (seg.vadEnd < seg.vadStart) return false
        if (seg.vadEnd > totalSamplesFed) return false
        prevEnd = seg.vadEnd
    }
    return true
}

/**
 * One recording's incremental completed-segment local transcription session (#440).
 *
 * Invariants:
 *  - [offerPcm] runs on the capture thread: it NEVER runs VAD, NEVER runs inference, and NEVER
 *    blocks. On queue backpressure it immediately marks [IncrementalDecodeStatus.FALLBACK_QUEUE_OVERFLOW],
 *    drops queued buffers, and falls back to the untouched 1.1.1 post-stop path.
 *  - [runWorker] runs on a single serial worker thread: it creates, drives, flushes, and closes
 *    the [ClosableVadHandle] on that same thread, matching 1.1.1 exact 512-sample VAD windows,
 *    900 ms pre-roll, bounded quiet Parakeet gain, segment ordering, and [SegmentedTranscript.join].
 *  - Never publishes speculative text. Text is returned solely from [awaitReconciled] after EOS
 *    reconciliation confirms exact whole-audio byte parity and boundary invariants.
 *  - Any speculative error, overflow, model swap/unload, byte-count mismatch, boundary invariant
 *    failure, or cancellation returns [IncrementalReconcileResult.Fallback] so the caller runs
 *    the original untouched post-stop path.
 */
internal class IncrementalLocalDecodeSession(
    val lease: DictationSessionLease,
    val expectedTranscriber: LocalTranscriber,
    private val prerecordedLive: Boolean,
    private val isParakeet: Boolean,
    private val sampleRate: Int = RecordingEngine.SAMPLE_RATE,
    private val createVad: () -> ClosableVadHandle?,
    private val decodeSegment: (FloatArray, LocalTranscriber) -> String?,
    private val maxQueuedChunks: Int = DEFAULT_MAX_QUEUED_CHUNKS,
    private val maxQueuedBytes: Int = DEFAULT_MAX_QUEUED_BYTES,
    private val clockMs: () -> Long = { System.nanoTime() / 1_000_000L },
    private val onError: (String, Throwable) -> Unit = { _, _ -> },
) {
    companion object {
        /** 512 KB ≈ 16 seconds of 16 kHz mono 16-bit PCM: bounded heap with headroom for segment decodes. */
        const val DEFAULT_MAX_QUEUED_BYTES = 512 * 1024
        const val DEFAULT_MAX_QUEUED_CHUNKS = 512
        private const val RECONCILE_POLL_MS = 50L
    }

    private val queueLock = Object()
    private val queue = ArrayDeque<ByteArray>()
    private var queuedBytes = 0
    private var acceptedBytes = 0L
    private var maxObservedQueuedChunks = 0
    private var maxObservedQueuedBytes = 0
    private var eosSignaled = false
    private var expectedTotalBytes = -1L
    private var abortedReason: IncrementalDecodeStatus? = null
    private var workerFinished = false
    private var postStopTiming: PipelineMeasurement? = null
    private var postStopWindowStartMs = 0L
    private var postStopTimingDecodeMs = 0L
    private var hasPostStopTimingDecode = false

    // Updated under queueLock whenever a segment finishes decoding so fallback snapshots are race-free.
    private var preStopDecodedCount = 0
    private var inFlightAtStopCount = 0
    private var postStopDecodedCount = 0
    private var preStopDecodeMs = 0L
    private var finalCommittedText: String? = null

    // Worker-thread-only state.
    private val cachedSegments = mutableListOf<CachedDecodedSegment>()
    private var workerProcessedBytes = 0L

    @Volatile private var fastAborted = false
    @Volatile private var stopRequested = false

    fun isAborted(): Boolean = fastAborted

    /** Capture-thread entry point: non-blocking copy into bounded queue; immediate fallback on overflow. */
    fun offerPcm(buf: ByteArray, len: Int) {
        if (fastAborted || len <= 0) return
        val copy = buf.copyOf(len)
        synchronized(queueLock) {
            if (abortedReason != null || eosSignaled) return
            if (queue.size >= maxQueuedChunks || queuedBytes + len > maxQueuedBytes) {
                abortLocked(IncrementalDecodeStatus.FALLBACK_QUEUE_OVERFLOW)
                return
            }
            queue.addLast(copy)
            queuedBytes += len
            acceptedBytes += len.toLong()
            if (queue.size > maxObservedQueuedChunks) maxObservedQueuedChunks = queue.size
            if (queuedBytes > maxObservedQueuedBytes) maxObservedQueuedBytes = queuedBytes
            queueLock.notifyAll()
        }
    }

    /** Anchors pre-stop vs in-flight-at-stop vs post-stop segment accounting. Non-blocking. */
    fun markStopRequested() {
        stopRequested = true
    }

    /** Idempotent, non-blocking abort. First failure/cancel reason wins. */
    fun abort(reason: IncrementalDecodeStatus) {
        synchronized(queueLock) {
            abortLocked(reason)
        }
    }

    private fun abortLocked(reason: IncrementalDecodeStatus) {
        if (abortedReason != null) return
        abortedReason = reason
        fastAborted = true
        queue.clear()
        queuedBytes = 0
        queueLock.notifyAll()
    }

    /** Snapshot for bench telemetry when a recording exits before post-stop reconciliation. */
    fun snapshotAbortedStage(defaultStatus: IncrementalDecodeStatus): IncrementalLocalStage =
        synchronized(queueLock) {
            val status = abortedReason ?: defaultStatus
            val wasted = preStopDecodedCount + inFlightAtStopCount
            IncrementalLocalStage(
                enabled = true,
                usedIncremental = false,
                status = status.name,
                fallbackTriggered = abortedReason != null,
                preStopDecodedSegments = wasted,
                inFlightAtStopSegments = 0,
                postStopDecodedSegments = 0,
                totalSegments = 0,
                wastedPreStopDecodedSegments = wasted,
                maxQueuedChunks = maxObservedQueuedChunks,
                maxQueuedBytes = maxObservedQueuedBytes,
                preStopDecodeMs = preStopDecodeMs,
                reconcileWaitMs = null,
            )
        }

    /** Serial worker main loop. Creates, drives, flushes, and closes [ClosableVadHandle] on this thread. */
    fun runWorker() {
        var vad: ClosableVadHandle? = null
        try {
            if (Thread.currentThread().isInterrupted) {
                abort(IncrementalDecodeStatus.FALLBACK_CANCELLED)
                return
            }
            if (fastAborted) return
            vad = try {
                createVad()
            } catch (e: Exception) {
                onError("Incremental local decode VAD init failed", e)
                null
            }
            if (vad == null) {
                abort(IncrementalDecodeStatus.FALLBACK_VAD_INIT_FAILED)
                return
            }

            val preRollSamples = LocalTranscriber.preRollSamplesFor(sampleRate, prerecordedLive)
            val segmenter = SpeechSegmenter(vad, preRollSamples = preRollSamples)
            val pcmDecoder = Pcm16StreamDecoder()

            val onSegment: (EmittedSegment) -> Unit = { emitted ->
                handleEmittedSegment(emitted)
            }

            while (true) {
                val chunk: ByteArray? = synchronized(queueLock) {
                    while (queue.isEmpty() && !eosSignaled && abortedReason == null) {
                        if (Thread.currentThread().isInterrupted) {
                            abortLocked(IncrementalDecodeStatus.FALLBACK_CANCELLED)
                            return@synchronized null
                        }
                        try {
                            queueLock.wait()
                        } catch (_: InterruptedException) {
                            Thread.currentThread().interrupt()
                            abortLocked(IncrementalDecodeStatus.FALLBACK_CANCELLED)
                            return@synchronized null
                        }
                    }
                    if (Thread.currentThread().isInterrupted) {
                        abortLocked(IncrementalDecodeStatus.FALLBACK_CANCELLED)
                        return@synchronized null
                    }
                    if (abortedReason != null) return@synchronized null
                    if (queue.isNotEmpty()) {
                        val next = queue.removeFirst()
                        queuedBytes -= next.size
                        next
                    } else {
                        null
                    }
                }

                if (fastAborted) return

                if (chunk != null) {
                    val samples = pcmDecoder.decode(chunk)
                    workerProcessedBytes += chunk.size.toLong()
                    if (samples.isNotEmpty()) {
                        segmenter.acceptDetailed(samples, onSegment)
                    }
                    if (fastAborted) return
                    continue
                }

                // EOS reached with empty queue: verify exact whole-audio byte parity before flush.
                val expected = synchronized(queueLock) { expectedTotalBytes }
                if (workerProcessedBytes != expected || pcmDecoder.bytesDecoded != expected) {
                    abort(IncrementalDecodeStatus.FALLBACK_BYTE_MISMATCH)
                    return
                }

                segmenter.finishDetailed(onSegment)
                if (fastAborted) return

                if (!verifySegmentPartition(cachedSegments, segmenter.totalSamplesFed)) {
                    abort(IncrementalDecodeStatus.FALLBACK_BOUNDARY_INVARIANT)
                    return
                }

                val joined = SegmentedTranscript.join(cachedSegments.map { it.text })
                synchronized(queueLock) {
                    if (abortedReason == null) {
                        finalCommittedText = joined
                    }
                }
                return
            }
        } catch (e: Exception) {
            onError("Incremental local decode worker failed; falling back to post-stop decode", e)
            abort(IncrementalDecodeStatus.FALLBACK_SPECULATIVE_ERROR)
        } finally {
            runCatching { vad?.close() }.onFailure { e ->
                onError("Incremental local decode VAD close failed", e)
            }
            synchronized(queueLock) {
                workerFinished = true
                queueLock.notifyAll()
            }
        }
    }

    private fun handleEmittedSegment(emitted: EmittedSegment) {
        if (Thread.currentThread().isInterrupted) {
            abort(IncrementalDecodeStatus.FALLBACK_CANCELLED)
            return
        }
        if (fastAborted) return
        val segmentSamples = emitted.samples
        if (prerecordedLive && isParakeet) {
            LocalTranscriber.boostQuietParakeetInput(segmentSamples)
        }

        val startedBeforeStop = !stopRequested
        val timingDecodeStart = synchronized(queueLock) { postStopTiming?.now() }
        val wallStartMs = clockMs()
        val decoded = decodeSegment(segmentSamples, expectedTranscriber)
        val wallEndMs = clockMs()

        if (decoded == null) {
            abort(IncrementalDecodeStatus.FALLBACK_MODEL_CHANGED)
            return
        }
        if (fastAborted) return

        val finishedBeforeStop = !stopRequested
        val decodeElapsedMs = (wallEndMs - wallStartMs).coerceAtLeast(0L)

        synchronized(queueLock) {
            if (abortedReason != null) return
            val timingForRecord = postStopTiming
            val windowStart = postStopWindowStartMs
            when {
                startedBeforeStop && finishedBeforeStop -> {
                    preStopDecodedCount++
                    preStopDecodeMs += decodeElapsedMs
                }
                startedBeforeStop && !finishedBeforeStop -> {
                    inFlightAtStopCount++
                    preStopDecodeMs += decodeElapsedMs
                }
                else -> {
                    postStopDecodedCount++
                }
            }
            if (timingForRecord != null && !finishedBeforeStop) {
                val decodeEnd = timingForRecord.now()
                val clampedStart = if (timingDecodeStart != null) maxOf(timingDecodeStart, windowStart) else windowStart
                postStopTimingDecodeMs += (decodeEnd - clampedStart).coerceAtLeast(0L)
                hasPostStopTimingDecode = true
            }
        }

        cachedSegments += CachedDecodedSegment(
            index = cachedSegments.size,
            preRollStart = emitted.preRollStart,
            vadStart = emitted.vadStart,
            vadEnd = emitted.vadEnd,
            text = decoded,
        )
    }

    /**
     * Post-stop reconciliation entry point (called on the background transcription thread).
     * Guarantees whole-audio PCM byte parity, drains remaining buffered chunks + EOS flush, and
     * either returns the exact reconciled transcript or a [IncrementalReconcileResult.Fallback].
     */
    fun awaitReconciled(
        expectedPcmBytes: Long,
        resultBytesRecorded: Long,
        stopReason: RecordingEngine.StopReason,
        timing: PipelineMeasurement?,
        checkAbortReason: () -> IncrementalDecodeStatus? = { null },
    ): IncrementalReconcileResult {
        val reconcileStartMs = clockMs()
        markStopRequested()

        if (stopReason == RecordingEngine.StopReason.ERROR) {
            synchronized(queueLock) {
                abortLocked(IncrementalDecodeStatus.FALLBACK_BYTE_MISMATCH)
                return buildFallbackLocked(reconcileStartMs)
            }
        }

        synchronized(queueLock) {
            if (abortedReason != null) {
                return buildFallbackLocked(reconcileStartMs)
            }
            checkAbortReason()?.let { reason ->
                abortLocked(reason)
                return buildFallbackLocked(reconcileStartMs)
            }
            if (expectedPcmBytes <= 0L ||
                expectedPcmBytes != resultBytesRecorded ||
                acceptedBytes != expectedPcmBytes
            ) {
                abortLocked(IncrementalDecodeStatus.FALLBACK_BYTE_MISMATCH)
                return buildFallbackLocked(reconcileStartMs)
            }
            postStopTiming = timing
            postStopWindowStartMs = timing?.now() ?: 0L
            expectedTotalBytes = expectedPcmBytes
            eosSignaled = true
            queueLock.notifyAll()
        }

        synchronized(queueLock) {
            while (!workerFinished) {
                checkAbortReason()?.let { reason ->
                    abortLocked(reason)
                    return buildFallbackLocked(reconcileStartMs)
                }
                try {
                    queueLock.wait(RECONCILE_POLL_MS)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    abortLocked(IncrementalDecodeStatus.FALLBACK_CANCELLED)
                    return buildFallbackLocked(reconcileStartMs)
                }
            }
            val waitMs = (clockMs() - reconcileStartMs).coerceAtLeast(0L)
            val reason = abortedReason
            val committed = finalCommittedText
            if (reason != null || committed == null) {
                return IncrementalReconcileResult.Fallback(
                    status = reason ?: IncrementalDecodeStatus.FALLBACK_SPECULATIVE_ERROR,
                    preStopDecodedBeforeFallback = preStopDecodedCount + inFlightAtStopCount,
                    maxQueuedChunks = maxObservedQueuedChunks,
                    maxQueuedBytes = maxObservedQueuedBytes,
                    preStopDecodeMs = preStopDecodeMs,
                    reconcileWaitMs = waitMs,
                )
            }
            val total = preStopDecodedCount + inFlightAtStopCount + postStopDecodedCount
            return IncrementalReconcileResult.Committed(
                text = committed,
                stage = IncrementalLocalStage(
                    enabled = true,
                    usedIncremental = true,
                    status = IncrementalDecodeStatus.COMMITTED.name,
                    fallbackTriggered = false,
                    preStopDecodedSegments = preStopDecodedCount,
                    inFlightAtStopSegments = inFlightAtStopCount,
                    postStopDecodedSegments = postStopDecodedCount,
                    totalSegments = total,
                    wastedPreStopDecodedSegments = 0,
                    maxQueuedChunks = maxObservedQueuedChunks,
                    maxQueuedBytes = maxObservedQueuedBytes,
                    preStopDecodeMs = preStopDecodeMs,
                    reconcileWaitMs = waitMs,
                ),
                postStopTimingDecodeMs = if (hasPostStopTimingDecode) postStopTimingDecodeMs else null,
            )
        }
    }

    private fun buildFallbackLocked(reconcileStartMs: Long): IncrementalReconcileResult.Fallback {
        val waitMs = (clockMs() - reconcileStartMs).coerceAtLeast(0L)
        return IncrementalReconcileResult.Fallback(
            status = abortedReason ?: IncrementalDecodeStatus.FALLBACK_SPECULATIVE_ERROR,
            preStopDecodedBeforeFallback = preStopDecodedCount + inFlightAtStopCount,
            maxQueuedChunks = maxObservedQueuedChunks,
            maxQueuedBytes = maxObservedQueuedBytes,
            preStopDecodeMs = preStopDecodeMs,
            reconcileWaitMs = waitMs,
        )
    }
}
