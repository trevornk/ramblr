package com.trevornk.ramblr

/** Monotonic stop and drain marks for the current recording. */
data class PipelineTiming(
    val stopTapAtMs: Long,
    val correlationId: String,
    val drainAtMs: Long? = null,
    internal val measurement: PipelineMeasurement? = null,
)

/** A synchronized slot for the recording thread and main-thread handoff. */
class PipelineTimingSlot {
    private var timing: PipelineTiming? = null

    /** Anchors a fresh dictation timeline, overwriting anything left behind. */
    @Synchronized fun start(timing: PipelineTiming) { this.timing = timing }

    /** Stamps the reader-drain instant onto the active timeline; no-op when none is active. */
    @Synchronized fun markDrained(nowMs: Long, correlationId: String? = null, lastAudioAt: Long? = null) {
        val current = timing ?: return
        if (current.drainAtMs == null && (correlationId == null || current.correlationId == correlationId)) {
            current.measurement?.audio(lastAudioAt, nowMs)
            timing = current.copy(drainAtMs = nowMs)
        }
    }

    @Synchronized fun get(id: String): PipelineMeasurement? =
        timing?.takeIf { it.correlationId == id }?.measurement

    @Synchronized fun take(id: String): PipelineMeasurement? =
        if (timing?.correlationId == id) consume()?.measurement else null

    /** Returns the active timeline and clears it -- consume-exactly-once, or null when the
     *  dictation this injection belongs to never had / already used / abandoned its timing. */
    @Synchronized fun consume(): PipelineTiming? = timing.also { timing = null }

    /** Clears the legacy slot without transferring ownership. */
    @Synchronized fun abandon() { timing = null }
}


enum class DeliveryRoute { IME, OVERLAY }
enum class DeliveryOutcome { DELIVERED, CANCELLED, FAILED, CLIPBOARD, PREVIEW_DWELL, TIMEOUT, UNKNOWN }
enum class StopOrigin { USER, SILENCE, DURATION_CAP_DRAIN, RECORDER_ERROR, DEBUG_REPLAY }

internal const val DELIVERY_PROOF_TIMEOUT_MS = 1_500L

internal enum class LocalTimingStage {
    MODEL_READY, MODEL_LOAD_LOCK, RECOGNIZER_READ_LOCK, VAD_SETUP, SEGMENTED_PASS, PCM_READ, DECODE,
}

/** Records completed spans only. An unavailable measurement does no clock reads. */
internal inline fun <T> PipelineMeasurement?.measureLocal(stage: LocalTimingStage, block: () -> T): T {
    if (this == null) return block()
    val start = now()
    return block().also { addLocalTime(stage, start) }
}

/** One stopped dictation. The host takes ownership of this object when accepting the result. */
class PipelineMeasurement internal constructor(
    private val route: DeliveryRoute,
    private val origin: StopOrigin,
    private val stop: Long,
    private val clock: () -> Long,
    private val emit: (PipelineStage) -> Unit,
) {
    private var drained: Long? = null
    private var lastAudio: Long? = null
    private var recognized: Long? = null
    private var cleanupStarted: Long? = null
    private var cleaned: Long? = null
    private var previewStart: Long? = null
    private var dwell: Long? = null
    private var dispatch: Long? = null
    private var resolved: Long? = null
    private var changed: Long? = null
    private var localTimes: MutableMap<LocalTimingStage, Long>? = null
    private var legacyTotal = false
    private var method: String? = null
    private var attempt: Any? = null
    private var terminal = false

    @Synchronized fun audio(last: Long?, drain: Long) {
        if (!terminal && drained == null) {
            lastAudio = last
            drained = drain
        }
    }

    @Synchronized fun recognitionDone() { if (recognized == null) recognized = clock() }
    @Synchronized fun cleanupStarted() { if (!terminal && cleanupStarted == null) cleanupStarted = clock() }
    @Synchronized fun cleanupDone() { if (cleaned == null) cleaned = clock() }
    @Synchronized fun previewShown() { if (previewStart == null) previewStart = clock() }
    @Synchronized fun previewClosed() {
        if (dwell == null) dwell = previewStart?.let { clock() - it }
    }

    @Synchronized fun dispatch() { if (dispatch == null) dispatch = clock() }

    internal fun now(): Long = clock()

    @Synchronized internal fun addLocalTime(stage: LocalTimingStage, start: Long) =
        addLocalDuration(stage, clock() - start)

    @Synchronized internal fun addLocalDuration(stage: LocalTimingStage, durationMs: Long) {
        if (terminal) return
        val times = localTimes ?: java.util.EnumMap<LocalTimingStage, Long>(LocalTimingStage::class.java)
            .also { localTimes = it }
        times[stage] = (times[stage] ?: 0) + durationMs
    }

    /** The tagged, current owned-editor attempt calls this after an exact mutation. */
    @Synchronized internal fun destinationMutated(at: Long) {
        val dispatchedAt = dispatch ?: return
        if (!terminal && changed == null && at >= dispatchedAt) changed = at
    }

    @Synchronized fun transport(
        method: String?,
        outcome: DeliveryOutcome,
        proofAttempt: Any? = null,
        legacyTotal: Boolean = false,
    ) {
        if (terminal || resolved != null) return
        resolved = clock()
        this.method = method
        this.legacyTotal = legacyTotal
        if (outcome == DeliveryOutcome.UNKNOWN && proofAttempt != null) attempt = proofAttempt
        else settle(outcome)
    }

    @Synchronized fun visible(proofAttempt: Any, mutation: Long, preDraw: Long) {
        val accepted = resolved ?: return
        if (attempt !== proofAttempt || mutation < (dispatch ?: stop) || preDraw < mutation) return
        if (clock() - accepted >= DELIVERY_PROOF_TIMEOUT_MS) {
            expire()
            return
        }
        finish(DeliveryOutcome.DELIVERED, mutation, preDraw)
    }

    /** Returns the remaining confirmation time if the scheduler woke before the deadline. */
    @Synchronized fun expire(): Long? {
        val accepted = resolved ?: return null
        if (attempt == null) return null
        val remaining = DELIVERY_PROOF_TIMEOUT_MS - (clock() - accepted)
        if (remaining > 0) return remaining
        settle(DeliveryOutcome.TIMEOUT)
        return null
    }

    @Synchronized fun settle(outcome: DeliveryOutcome) = finish(outcome, null, null)

    private fun finish(outcome: DeliveryOutcome, mutation: Long?, preDraw: Long?) {
        if (terminal) return
        terminal = true
        attempt = null
        previewClosed()
        fun offset(mark: Long?) = mark?.minus(stop)
        val localDecode = localTimes?.get(LocalTimingStage.DECODE)
        val pcmAndVad = localTimes?.get(LocalTimingStage.SEGMENTED_PASS)?.minus(localDecode ?: 0)
            ?: localTimes?.get(LocalTimingStage.PCM_READ)
        emit(
            PipelineStage(
                stopToDrainMs = offset(drained),
                injectionAttemptMs = offset(dispatch),
                injectMethod = method,
                totalMs = offset(resolved.takeIf { legacyTotal }),
                route = route,
                outcome = outcome,
                stopOrigin = origin,
                lastAudioOffsetMs = offset(lastAudio),
                recognitionDoneMs = offset(recognized),
                cleanupDoneMs = offset(cleaned),
                transportDoneMs = offset(resolved),
                destinationChangedMs = offset(changed ?: mutation),
                destinationPreDrawMs = offset(preDraw),
                previewDwellMs = dwell,
                terminalMs = clock() - stop,
                localModelReadyMs = localTimes?.get(LocalTimingStage.MODEL_READY),
                localModelLoadLockMs = localTimes?.get(LocalTimingStage.MODEL_LOAD_LOCK),
                localRecognizerReadLockMs = localTimes?.get(LocalTimingStage.RECOGNIZER_READ_LOCK),
                localVadSetupMs = localTimes?.get(LocalTimingStage.VAD_SETUP),
                localPcmAndVadMs = pcmAndVad,
                localDecodeMs = localDecode,
                cleanupStartMs = offset(cleanupStarted),
            ),
        )
    }
}
