package com.trevornk.ramblr

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.widget.Toast
import androidx.work.WorkInfo
import androidx.work.WorkManager
import java.io.File
import kotlin.concurrent.thread

/**
 * Host seam for [DictationRuntime] (#143 Phase 1): the minimal set of callbacks the extracted
 * dictation engine needs from whatever component is hosting it. Today the only implementation
 * lives in [WhisperAccessibilityService] (and, via inheritance, [SystemControlsAccessibilityService]);
 * a future IME host (#143 Phase 3) provides its own.
 *
 * The three UI-state callbacks ([onRecordingStarted], [onEnterTranscribingUi], [onIdleUi]) map
 * 1:1 onto the states the overlay ring already distinguishes (RECORDING red, TRANSCRIBING busy,
 * IDLE). The remaining callbacks are the host-owned pieces of the pipeline the runtime
 * orchestrates around: pre-recording teardown of host delivery state, streaming-preview
 * bookkeeping (the host owns the injected-node references), text delivery (the host owns the
 * injection/preview apparatus), and the foreground-package read (an accessibility API only an
 * a11y host can answer; an IME host may return null).
 *
 * Threading: every callback except [foregroundPackageName] is invoked on the main thread.
 * [foregroundPackageName] is invoked from the runtime's background transcription threads,
 * exactly as [WhisperAccessibilityService.currentForegroundPackageName] was called from
 * `handleTranscriptionResult`'s background thread before the extraction.
 */
interface RuntimeListener {
    /** Host-visible operational message (permission, busy lease, errors, limits). Main thread. */
    fun onUserMessage(message: String) {}

    /** Cleanup has begun after transcription. Main thread. */
    fun onCleaningStarted() {}

    /** Recording is about to start (permission + warm-ups already done): the host must resolve
     *  any still-pending preview and reset its per-recording streaming/delivery state, exactly
     *  as the pre-extraction `startRecording` prologue did. Main thread. */
    fun onRecordingStartRequested()

    /** The recorder failed to start (mic busy). Mirrors the pre-extraction failure path's
     *  `endStreamingSession()` call. Main thread. */
    fun onRecordingStartFailed()

    /** Recording is live: show the RECORDING ring state (red + pulse). Main thread. */
    fun onRecordingStarted()

    /** #474: the microphone has been released; the recording is held open. Main thread. */
    fun onRecordingPaused() {}

    /** #474: the microphone is live again for the same recording. Main thread. */
    fun onRecordingResumed() {}

    /** The pipeline entered TRANSCRIBING: show the busy ring state (grey + spinner). Main
     *  thread (called from `stopAndTranscribe` / the max-duration mint, both main-thread). */
    fun onEnterTranscribingUi()

    /** The pipeline is back at IDLE: show the idle ring state. Called from `resetToIdle`'s
     *  always-runs funnel, immediately before [onStreamingTeardown]. Main thread. */
    fun onIdleUi()

    /** #414: a finished dictation ended without a transcript after every candidate failed. Called
     *  once, on main, right AFTER the [onIdleUi] of that same reset, only for the current session
     *  (never for a stale token, an explicit cancel, or a fallback that succeeded). Hosts that
     *  don't render failures inherit the no-op. */
    fun onDictationFailed(failure: DictationFailure) {}

    /** #414: offered right after [onDictationFailed] with the typed status text the toast would
     *  show. Return true only if it is now on screen inline; false keeps the toast. Main thread. */
    fun showFailureMessage(message: String): Boolean = false

    /** Offers a neutral notice ("No speech detected") for inline display; true only if it is now
     *  visible, false keeps the toast. Deliberately NOT a failure ([onDictationFailed] /
     *  [showFailureMessage]): nothing broke and no audio was saved to retry (it is discarded),
     *  and it often follows an accidental tap, so it gets no red "!" and no shake and stays
     *  distinct from a transcription error. Called on main after [onIdleUi]. */
    fun showNoticeMessage(message: String): Boolean = false

    /** The host part of the pre-extraction `teardownStreamingPreview()`: flush the previous
     *  pending streaming handoff and move the live streaming session (if any) into the pending
     *  handoff slot. The runtime ends the streaming recognizer's session right after this
     *  returns, preserving the original ordering. Main thread. */
    fun onStreamingTeardown()

    /** A new streaming-preview hypothesis is available (#29). The host decides whether/where to
     *  surface it (live field partial or feedback bubble). Main thread (posted). */
    fun onStreamingPartial(text: String)

    /** Provider-neutral cloud-live interim. IME may render it generation-safely; accessibility
     * deliberately inherits this no-op and remains final-only. Main thread. */
    fun onCloudLiveInterim(text: String) {}

    /**
     * A finished dictation result is ready to deliver. The host owns delivery: the a11y host
     * routes this through its candidate-scan injection (or preview-before-inject when [rawText]
     * is non-null and the toggle is on -- the exact pre-extraction branch). Invoked on the main
     * thread with the runtime's guard already checked; `resetToIdle` runs immediately after this
     * returns, preserving the original inject-then-reset ordering.
     *
     * [cleanupError] is non-null exactly when cleanup ran and failed (then [text] is the fallback:
     * the raw transcript, with spoken numbers as digits when the chain has an on-device step).
     * [rawText] is the spoken transcript the user can switch back to: non-null when cleanup
     * succeeded (then [text] is the cleaned candidate), and on a failure whose fallback converted
     * numbers. A host that only wants the success case checks `cleanupError == null` too.
     */
    fun deliverText(
        text: String,
        rawText: String?,
        paidFallbackGroup: CleanupStepGroup?,
        cleanupError: String?,
        feedbackDurationMs: Long,
    )

    fun deliveryRoute(): DeliveryRoute? = null

    fun deliverMeasuredText(
        text: String,
        rawText: String?,
        paidFallbackGroup: CleanupStepGroup?,
        cleanupError: String?,
        feedbackDurationMs: Long,
        timing: PipelineMeasurement?,
        editorText: ((String) -> String)? = null,
    ) {
        deliverText(text, rawText, paidFallbackGroup, cleanupError, feedbackDurationMs)
        timing?.settle(DeliveryOutcome.UNKNOWN)
    }

    /** Best-effort package name of the foreground app, for per-app persona resolution (#103).
     *  May be called from background threads. An IME host may return null. */
    fun foregroundPackageName(): String?

    /** Whether this host/session permits retention of transcript-bearing diagnostics. */
    fun allowsTranscriptRetention(): Boolean = true

    /** The "Translate to" setting: English name of the language this dictation should be
     *  translated into, or null to keep the spoken language. Read once, when cleanup starts. Only
     *  hosts that insert into a text field (the voice keyboard and the floating icon) return
     *  non-null; any thread. */
    fun translationTarget(): String? = null

    /** A requested translation could not run and the dictation goes in untranslated: the one-time
     *  off-device consent is missing ([consentMissing]) or there is no cloud step with a key.
     *  Return true when the host shows that itself (the floating icon's bubble); false makes the
     *  runtime show the default message (a toast, which the keyboard mirrors into its panel).
     *  Main thread. */
    fun onTranslationUnavailable(consentMissing: Boolean): Boolean = false

    /** Whether the host animates a mic level. Only then does the recorder's reader thread measure
     *  loudness at all; the floating ring never pays for it. */
    fun wantsAudioLevel(): Boolean = false

    /** Mic loudness from 0 (silence) to 1, about 20 times a second while recording. Main thread.
     *  Only called when [wantsAudioLevel] is true. */
    fun onAudioLevel(level: Float) {}

    /**
     * #284: a dictation ended without any text to deliver (nothing heard, provider/chain error,
     * timeout). Invoked on the main thread immediately BEFORE the [onIdleUi] funnel for that
     * dictation, so a host can still tell whether the user could see it. Never invoked for a
     * user-initiated cancel. The runtime has already shown its own toast; a host adds a
     * notification only when the user can no longer see the field the dictation was for.
     * Carries a coarse [BackgroundFailure], never the raw error (those can echo provider bodies).
     */
    fun onDictationFailed(failure: BackgroundFailure) {}
}

/**
 * Test seams for the native recognizer slots (#305): creation, release, and the off-main hop.
 * The defaults are exactly the production behavior (`LocalTranscriber.create`, `release()`, and
 * a plain `thread {}`); tests substitute fakes and a manually drained executor so the
 * release-vs-reload ordering is deterministic instead of a thread-scheduling coin flip.
 */
internal class TranscriberHooks(
    val createLocal: (Context, String) -> LocalTranscriber? = { ctx, name -> LocalTranscriber.create(ctx, name) },
    val releaseLocal: (LocalTranscriber) -> Unit = { it.release() },
    /** Unsegmented batch decode (#310: lets a test prove a lazily loaded recognizer is the one
     *  that actually transcribes; the real [LocalTranscriber] needs a native model). */
    val decodeLocal: (LocalTranscriber, FloatArray, Int) -> String = { t, samples, rate -> t.transcribe(samples, rate) },
    val createStreaming: (Context, Model) -> StreamingTranscriber? = { ctx, model -> StreamingTranscriber.create(ctx, model) },
    val releaseStreaming: (StreamingTranscriber) -> Unit = { it.release() },
    val beginStreamingSession: (StreamingTranscriber) -> Unit = { it.beginSession() },
    val acceptStreamingChunk: (StreamingTranscriber, FloatArray, Int) -> String? = { s, samples, rate -> s.acceptChunk(samples, rate) },
    val endStreamingSession: (StreamingTranscriber) -> Unit = { it.endSession() },
    val runOffMain: (() -> Unit) -> Unit = { work -> thread { work() } },
    val isParakeetLocal: (LocalTranscriber) -> Boolean = { it.isParakeetModel },
    val createVad: (File) -> ClosableVadHandle? = { SherpaVadHandle.create(it) },
    val createSilenceAutoStop: (File, Long, () -> Unit) -> SilenceAutoStopHandle? = { modelFile, thresholdMs, onExceeded ->
        SilenceAutoStopSession(modelFile, thresholdMs, onExceeded)
    },
)

/**
 * The service-independent dictation engine (#143 Phase 1): record -> transcribe -> clean ->
 * deliver, extracted verbatim from [WhisperAccessibilityService] so a future IME host can drive
 * the same pipeline without an accessibility service. Pure refactor: every method body below was
 * moved from the service with names, comments, threading, and behavior intact -- the only edits
 * are the mechanical ones the move forces (`this`-as-Context becomes [context], host UI/delivery
 * calls become [listener] callbacks).
 *
 * The runtime owns: the recording state machine, the recording engine + optional per-recording
 * sessions (silence auto-stop VAD #108, AAC encoder #109), the transcription guard/token/
 * watchdog/pipeline-timing lifecycle, local + cloud transcription dispatch, the cleanup
 * waterfall invocation, junk/no-speech gating (#192), the transcriber slots and their trim/warm
 * lifecycle, and the streaming recognizer slot (decode only -- the host owns where partials go).
 *
 * The host keeps: overlay/ring UI, all text injection and preview/undo/clipboard state, history
 * recording (which happens at delivery time, inside the host's injection funnel), and
 * accessibility-only reads.
 *
 * Threading contract (as found, unchanged):
 *  - [onTap], [startRecording], [stopAndTranscribe], [cancelTranscription], [resetToIdle]:
 *    main thread.
 *  - The engine's `onFinished` -> [onRecordingFinished]: RecordingEngine reader thread.
 *  - [continueTranscription]: reader thread, or a fresh `thread {}` from the main-thread token
 *    resolutions.
 *  - [handleTranscriptionResult]: whatever background thread the transcriber's callback used;
 *    every UI/delivery mutation hops to [handler].
 *  - [reset]: any thread (hops).
 *  - [shutdown]: main thread (the host's onDestroy).
 *
 * [context] is whatever Context the host is (the service passes itself); the runtime only uses
 * Context-level APIs (prefs, cacheDir, system services, Toast), never service-only ones.
 */
class DictationRuntime internal constructor(
    private val context: Context,
    private val listener: RuntimeListener,
    private val leaseRegistry: DictationSessionLeaseRegistry = ProcessDictationSessionLeaseRegistry,
    /**
     * Explicit internal seam: yields null in every shipped host until the user opts in, so this
     * slice changes no default or provider catalog. Deliberately a *provider* re-invoked at the
     * start of every [beginCloudLiveAttempt] rather than a resolved value captured once at
     * construction time -- [WhisperAccessibilityService] and [RamblrImeService] can each keep a
     * single [DictationRuntime] alive across many dictations (the accessibility host in
     * particular holds one for its whole process lifetime), and [CloudLiveWiring.factoryOrNull]
     * reads live preferences (opt-in toggle, cloud/local choice, Gemini credential). Resolving it
     * once at construction meant flipping the toggle or rotating the API key mid-session had no
     * effect until the host was torn down and rebuilt -- a live preference change silently didn't
     * take effect. Re-reading it per attempt makes every dictation see current preferences,
     * exactly like every other pref this runtime already reads live (e.g. `use_local`).
     */
    private val cloudLiveFactory: () -> CloudLiveTranscriptionSessionFactory? = { null },
    /** Test-only observation seam proving the preserved-PCM batch path is claimed once. */
    private val onCloudLiveBatchFallback: () -> Unit = {},
    /** Captured once per runtime: capacity is stable during a process, while this keeps Android's
     *  ActivityManager calls out of the pure sequencing decisions and test seams. */
    private val deviceMemoryTier: DeviceMemoryTier = DeviceMemoryTierDetector.tier(context),
    /** #284: asked to keep the process at foreground priority from the moment the host reports the
     *  user is leaving ([holdForLeavingHost]) until the pipeline is terminal. Lazy: a dictation
     *  that stays in its field never touches it. [BackgroundWork.None] (the default) changes
     *  nothing. */
    private val backgroundWork: BackgroundWork = BackgroundWork.None,
    /** Test seam for the recognizer slots (#305); the default is the production behavior. */
    private val transcriberHooks: TranscriberHooks = TranscriberHooks(),
    /** #385: start/stop haptic tick. Lazy-safe: with the setting off (the default) it never touches the vibrator. */
    private val haptics: HapticFeedback = DictationHaptics.forContext(context),
    /** Bench-only capture & incremental telemetry gate; always false in production builds. */
    private val benchCaptureInstrumentationEnabled: Boolean = IncrementalLocalDecodeConfig.isBenchBuild(),
    /** Enables incremental completed-segment local decode (#440) on qualifying direct local routes
     *  (always true in production builds; overridable in bench builds for A/B). */
    private val incrementalLocalDecodeEnabled: () -> Boolean = {
        IncrementalLocalDecodeConfig.isEnabled(context.getSharedPreferences("ramblr", Context.MODE_PRIVATE))
    },
    private val incrementalMaxQueuedChunks: Int = IncrementalLocalDecodeSession.DEFAULT_MAX_QUEUED_CHUNKS,
    private val incrementalMaxQueuedBytes: Int = IncrementalLocalDecodeSession.DEFAULT_MAX_QUEUED_BYTES,
    /** Test seam: lets host-side unit tests substitute a fake engine at the capture boundary.
     *  The default is exactly the pre-extraction construction (with bench capture stats enabled
     *  only in bench builds). Kept last so trailing-lambda test call sites stay source-compatible. */
    private val engineFactory: (File, RecordingStateMachine) -> RecordingEngine =
        { cacheDir, stateMachine ->
            RecordingEngine(
                cacheDir, stateMachine,
                captureInstrumentationEnabled = benchCaptureInstrumentationEnabled,
                audioManager = context.getSystemService(android.media.AudioManager::class.java),
            )
        },
) {

    companion object {
        private const val TAG = "PhoneWhisper"
        private const val SAMPLE_RATE = 16000
        const val BUSY_MESSAGE = "Ramblr is already dictating from another input surface"
        private const val NO_SPEECH_MESSAGE = "No speech detected"

        /** Backstop: two 180s callTimeouts (transcription + cleanup) plus 40s margin.
         * Connect timeouts are included in each whole-call budget (#363). */
        private const val WATCHDOG_TIMEOUT_MS = 400_000L
        private const val TIMED_OUT_MESSAGE = "Transcription timed out"
        private const val CLOUD_LIVE_FINAL_WAIT_MS = 2_500L

        /**
         * #305: how long the runtime may sit IDLE before the on-device recognizers are released.
         * Mirrors [LocalCleanupModelSlot.IDLE_UNLOAD_MS]. Uniform across device tiers: the
         * reporter's 8 GB phone is a CAPABLE-tier device, so gating by tier would not help.
         */
        internal const val TRANSCRIBER_IDLE_UNLOAD_MS = 5 * 60 * 1000L
    }

    private val stateMachine = RecordingStateMachine()

    @Volatile private var recordingEngine: RecordingEngine? = null
    @Volatile private var sessionLease: DictationSessionLease? = null
    @Volatile private var shuttingDown = false
    @Volatile private var shutdownLeaseAwaitingReader: DictationSessionLease? = null

    private class CloudLiveAttempt(val lease: DictationSessionLease, val spokenLanguage: String?) {
        var session: CloudLiveTranscriptionSession? = null
        var terminal: CloudLiveTerminal? = null
        var recordingResult: RecordingEngine.Result? = null
        var token: Int = 0
        var claimed = false
        var finalWait: Runnable? = null
        /** Newest [CloudLiveTiming] seen from any callback (#233 item 10). Main-thread only, same
         *  as every other field here. Kept so a fallback that happens because NO terminal ever
         *  arrived can still report that setup landed and interims flowed -- otherwise the most
         *  interesting failure on a real device (mid-stream drop) would log nothing but nulls. */
        var lastTiming: CloudLiveTiming? = null
        /** Display-only spacing repair for this attempt's interims; see [CloudInterimNormalizer]. */
        val interimText = CloudInterimNormalizer()
    }

    @Volatile private var cloudLiveAttempt: CloudLiveAttempt? = null

    /** Releases only the exact session captured by the caller; stale callbacks are harmless. */
    private fun releaseSessionLease(lease: DictationSessionLease?) {
        if (lease == null) return
        synchronized(this) {
            if (sessionLease !== lease) return
            sessionLease = null
        }
        // #284: the session is over on every path (including discarded handoffs that never reach
        // resetToIdle), so the process-hold ends with it. Idempotent.
        endBackgroundHold()
        leaseRegistry.release(lease)
    }

    /** Non-null only while a recording with silence-based auto-stop (#108, mode 1) active is in
     *  progress -- see [startRecording]/[onRecordingFinished]. Zero-cost when the feature is off
     *  or the VAD model isn't installed: this field simply stays null, no [SilenceAutoStopSession]
     *  (and therefore no native [com.k2fsa.sherpa.onnx.Vad]) is ever created. */
    @Volatile private var silenceAutoStopSession: SilenceAutoStopHandle? = null

    /** Non-null only while a recording with compressed-upload encoding (#109) active is in
     *  progress -- see [startRecording]/[onRecordingFinished]. Zero-cost when [CompressedUploadToggle]
     *  is off: this field simply stays null, no [AacEncoderSession] (and therefore no MediaCodec/
     *  MediaMuxer) is ever created. */
    @Volatile private var aacEncoderSession: AacEncoderSession? = null

    /** Incremental completed-segment local decode session (#440) for the active recording. Null on
     *  ineligible routes (cloud, cloud-live, streaming preview, silence auto-stop) or when the
     *  local model/VAD is not ready. */
    @Volatile private var activeIncrementalSession: IncrementalLocalDecodeSession? = null

    /** Single lazy bounded serial worker for incremental completed-segment local decode (#440).
     *  Allocates no thread unless a qualifying local recording session starts. */
    private val incrementalWorker = IncrementalLocalDecodeWorker { msg, t -> Log.w(TAG, msg, t) }

    private fun clearActiveIncrementalSession(session: IncrementalLocalDecodeSession?) {
        if (session != null && activeIncrementalSession === session) {
            activeIncrementalSession = null
        }
    }

    private val guard = TranscriptionGuard()

    /**
     * Bounded partial wakelock across the recording+transcription window (M6 audit, 2026-08-26).
     * Screen-off long dictations otherwise risk the CPU being throttled mid local decode (the
     * multi-minute sherpa path), and OEM battery managers are quicker to silence the mic for an
     * app holding no wakelock. Lazily created once (PowerManager.newWakeLock), then reused for
     * every dictation; non-reference-counted so acquire/release are idempotent under the rapid
     * cancel->restart races #193 documents -- a re-acquire simply refreshes the timeout, and a
     * second release is a no-op instead of a RuntimeException.
     *
     * Deliberately minimal scope: a full foregroundServiceType="microphone" FGS migration is the
     * robust fix for OEM mic silencing and is tracked as future work in #204 -- this is the
     * bounded, low-risk slice of it.
     */
    private var transcriptionWakeLock: android.os.PowerManager.WakeLock? = null

    /** Leak backstop for [transcriptionWakeLock]: recording caps at 10 min and a worst-case
     *  local decode adds multi-minute tail, so 20 min comfortably covers one dictation while
     *  guaranteeing the OS drops the lock even if every release path were somehow missed. Each
     *  [acquireTranscriptionWakeLock] refreshes this window for the new dictation. */
    private val TRANSCRIPTION_WAKELOCK_TIMEOUT_MS = 20 * 60 * 1000L

    /** Acquires (or refreshes) the bounded partial wakelock for a dictation that just started
     *  recording. Main thread only (called from [startRecording]). Any failure is swallowed:
     *  a wakelock is an optimization for screen-off reliability, never worth failing a
     *  dictation over. */
    private fun acquireTranscriptionWakeLock() {
        runCatching {
            val lock = transcriptionWakeLock ?: (context.getSystemService(Context.POWER_SERVICE) as android.os.PowerManager)
                .newWakeLock(android.os.PowerManager.PARTIAL_WAKE_LOCK, "ramblr:transcription")
                .apply { setReferenceCounted(false) }
                .also { transcriptionWakeLock = it }
            lock.acquire(TRANSCRIPTION_WAKELOCK_TIMEOUT_MS)
        }.onFailure { Log.w(TAG, "Couldn't acquire transcription wakelock", it) }
    }

    /** Releases the wakelock at a pipeline terminal state. isHeld-guarded (and the lock is
     *  non-reference-counted), so calling this from multiple teardown paths -- [resetToIdle]'s
     *  always-runs funnel and [shutdown]'s belt-and-suspenders -- is safe. */
    private fun releaseTranscriptionWakeLock() {
        runCatching {
            transcriptionWakeLock?.takeIf { it.isHeld }?.release()
        }.onFailure { Log.w(TAG, "Couldn't release transcription wakelock", it) }
    }

    /** #284: true between [holdForLeavingHost] and [endBackgroundHold]. One flag per runtime keeps
     *  begin/end balanced however many terminal paths fire (resetToIdle, shutdown, cancel). */
    private val backgroundHeld = java.util.concurrent.atomic.AtomicBoolean(false)

    /**
     * #284, lazy hold: the host calls this on the main thread at the instant it learns the user is
     * leaving the field (the IME's onFinishInput / onWindowHidden), and only then does a
     * transcription in flight ask for the foreground-service hold. The stay-in-field path never
     * reaches here, so it shows no notification, status icon or active-apps entry. No-op unless a
     * transcription is actually in flight. Failure is swallowed: an unprotected dictation is
     * exactly what shipped before #284, never worth failing over.
     */
    fun holdForLeavingHost() {
        if (stateMachine.current() != RecordingStateMachine.State.TRANSCRIBING) return
        if (!backgroundHeld.compareAndSet(false, true)) return
        runCatching { backgroundWork.begin() }.onFailure { Log.w(TAG, "Couldn't begin background hold", it) }
    }

    /** Idempotent: safe from every terminal path. */
    private fun endBackgroundHold() {
        if (!backgroundHeld.compareAndSet(true, false)) return
        runCatching { backgroundWork.end() }.onFailure { Log.w(TAG, "Couldn't end background hold", it) }
    }

    /** Reports a no-text terminal outcome to the host, if this dictation is still the live one. */
    private fun reportFailure(failure: BackgroundFailure) {
        runCatching { listener.onDictationFailed(failure) }
            .onFailure { Log.w(TAG, "onDictationFailed threw", it) }
    }

    // A fresh namespace per runtime prevents token collisions across routes and service restarts.
    private val processLaunchId = java.util.UUID.randomUUID()
    private fun correlationIdFor(token: Int) = "tok-$processLaunchId-$token"

    private val inFlightCall = InFlightCall()
    private val cleanupCursor = CleanupWaterfallCursor()

    /** Signature of the cleanup waterfall the [cleanupCursor]'s index was last recorded against, so
     *  a chain edit in Settings (which reshapes the step list) resets the position-based cursor
     *  rather than resuming at a now-different step (M3). */
    private var lastCleanupWaterfallSignature: String? = null
    /** Separate from [cleanupCursor]: a translation runs on a cloud-only copy of the waterfall,
     *  so the shared cursor's step index would point at a different step there. */
    private val translationCursor = CleanupWaterfallCursor()
    private var lastTranslationWaterfallSignature: String? = null

    @Volatile private var activeToken: Int = 0

    internal val pipelineTiming = PipelineTimingSlot()

    private fun startTiming(token: Int, stop: Long, origin: StopOrigin) {
        val route = listener.deliveryRoute() ?: return
        val id = correlationIdFor(token)
        val outputId = if (token == 0) "recorder-${java.util.UUID.randomUUID()}" else id
        val measurement = PipelineMeasurement(route, origin, stop, android.os.SystemClock::elapsedRealtime) {
            BenchmarkLogger.log(context, outputId, pipeline = it)
        }
        pipelineTiming.start(PipelineTiming(stop, id, measurement = measurement))
    }

    private fun settleTiming(token: Int, outcome: DeliveryOutcome) {
        pipelineTiming.take(correlationIdFor(token))?.settle(outcome)
    }

    private fun deliverMeasuredText(
        token: Int?,
        text: String,
        rawText: String?,
        paidFallbackGroup: CleanupStepGroup?,
        cleanupError: String?,
        feedbackDurationMs: Long,
        editorText: ((String) -> String)? = null,
    ) {
        val timing = token?.let { pipelineTiming.take(correlationIdFor(it)) }
        try {
            listener.deliverMeasuredText(text, rawText, paidFallbackGroup, cleanupError, feedbackDurationMs, timing, editorText)
        } catch (failure: Exception) {
            timing?.settle(DeliveryOutcome.FAILED)
            throw failure
        }
    }

    private val handler = Handler(Looper.getMainLooper())

    /** The currently-armed transcription watchdog (#L14), held so it can be removed on normal
     *  completion/teardown instead of one accumulating in the handler queue per dictation. */
    private var watchdogRunnable: Runnable? = null

    // Local transcription engine (loaded lazily)
    private val transcriberSlot = TranscriberSlot<LocalTranscriber> { transcriberHooks.releaseLocal(it) }
    private val transcriberLifecycle = TranscriberLifecycle(transcriberSlot)

    // Streaming live-preview engine (#29) — only loaded when the opt-in setting is on and the
    // streaming model is installed (see initStreamingModel/shouldUseStreamingPreview). Kept loaded
    // across back-to-back recordings like transcriberSlot (both are released after
    // TRANSCRIBER_IDLE_UNLOAD_MS idle, #305); only its per-recording OnlineStream is torn down
    // between dictations (see StreamingTranscriber.beginSession/endSession).
    private val streamingTranscriberSlot = TranscriberSlot<StreamingTranscriber> { transcriberHooks.releaseStreaming(it) }
    private val streamingTranscriberLifecycle = TranscriberLifecycle(streamingTranscriberSlot)

    // Set by onTrimMemory (#98) or the idle unload (#305) when both transcriber slots were released;
    // cleared once warmUpTranscribersIfTrimmed reloads them. Avoids reloading on every single
    // recording start -- only after a real release actually emptied the slots. Always set on the
    // main thread BEFORE the off-main release is dispatched, so a startRecording that follows is
    // guaranteed to see it and reload.
    @Volatile private var transcribersTrimmed = false

    // Constrained devices release only the batch recognizer between local ASR and local cleanup.
    // Its next recording-start reload is deliberately separate from transcribersTrimmed so an
    // optional streaming recognizer is not needlessly churned by this sequencing policy.
    @Volatile private var batchTranscriberReleasedForCleanup = false

    /** Current [RecordingStateMachine.State] of the pipeline. */
    fun currentState(): RecordingStateMachine.State = stateMachine.current()

    fun isRecording(): Boolean = stateMachine.isRecording()

    /** The primary reset trigger for [cleanupCursor], per ADR-0001 (#61) -- see the host's
     *  network-callback registration for when this fires. */
    internal fun onDefaultNetworkChanged() {
        cleanupCursor.reset()
        translationCursor.reset()
    }

    // #280: serializes batch-model loads so a dictation that stops while a load is still in
    // progress (the recording-start reload after a trim, a settings-change reload, or the
    // service-connect load) waits for that load instead of seeing an empty slot.
    private val localModelLoadLock = Any()

    /**
     * The preload entry point (service connect, IME show, post-trim / post-cleanup reload,
     * settings and download reloads). Preloads the batch recognizer only when `use_local` is on
     * (#310, [BatchRecognizerPolicy]); otherwise it loads nothing and drops a recognizer left over
     * from before the user switched to cloud. A LOCAL fallback candidate in a cloud-first chain is
     * not preloaded: [awaitLocalTranscriber] loads it on demand through [initLocalModelLocked],
     * which bypasses this gate by design.
     */
    internal fun initLocalModel() = synchronized(localModelLoadLock) {
        if (batchRecognizerCanBeUsed()) {
            initLocalModelLocked()
        } else {
            releaseUnusedBatchRecognizerLocked()
        }
    }

    private fun batchRecognizerCanBeUsed(): Boolean = BatchRecognizerPolicy.canBeUsed(
        useLocal = prefs().getBoolean("use_local", true),
    )

    private fun releaseUnusedBatchRecognizerLocked() {
        Log.i(TAG, "On-device batch recognizer not preloaded: use_local is off")
        val release = transcriberLifecycle.beginRelease() ?: return
        transcriberLifecycle.releaseIfCurrent(release)
    }

    /**
     * Re-evaluates the preload after `use_local` changed: loads when it newly can be used,
     * releases when it no longer can, and otherwise leaves a loaded recognizer alone.
     * Off-main only.
     */
    internal fun syncBatchRecognizerWithSettings() = synchronized(localModelLoadLock) {
        if (shuttingDown) return@synchronized
        if (!batchRecognizerCanBeUsed()) {
            releaseUnusedBatchRecognizerLocked()
        } else if (transcriberSlot.get() == null) {
            initLocalModelLocked()
        }
    }

    // #310: use_local is written from several screens, so watching the pref here is what
    // guarantees "switch to local" loads the model. SharedPreferences
    // holds listeners weakly, hence the field; unregistered in [beginShutdown].
    private val batchPolicyPrefsListener =
        android.content.SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (key in BatchRecognizerPolicy.DEPENDENT_PREF_KEYS && !shuttingDown) {
                transcriberHooks.runOffMain { syncBatchRecognizerWithSettings() }
            }
        }

    init {
        prefs().registerOnSharedPreferenceChangeListener(batchPolicyPrefsListener)
    }

    private fun initLocalModelLocked() {
        val initialization = transcriberLifecycle.beginInitialization() ?: return
        val modelName = prefs().getString("model_name", "") ?: ""
        val newTranscriber = if (modelName.isBlank()) {
            // Auto-detect first available model
            val models = LocalTranscriber.availableModels(context)
            if (models.isNotEmpty()) {
                Log.i(TAG, "Auto-detected model: ${models.first()}")
                transcriberHooks.createLocal(context, models.first())
            } else null
        } else {
            transcriberHooks.createLocal(context, modelName)
        }
        // Swap in the new transcriber, then release the old one — waiting for any transcription
        // still in flight on it — so switching models never holds more than one native recognizer.
        val installed = transcriberLifecycle.install(initialization, newTranscriber)
        if (installed && newTranscriber != null) {
            Log.i(TAG, "Local transcription ready")
            armIdleUnloadAfterLoad()
        } else if (installed) {
            Log.i(TAG, "No local model found, will use API")
        }
    }

    /** Reload local model (called from MainActivity when settings change) */
    fun reloadModel() { thread { initLocalModel() } }

    /**
     * (Re)loads the streaming live-preview model (#29), gated on both the opt-in setting and the
     * streaming model being installed (see [shouldUseStreamingPreview]). Called from MainActivity
     * when either changes, mirroring [reloadModel]'s pattern for the offline model.
     */
    internal fun initStreamingModel() {
        val initialization = streamingTranscriberLifecycle.beginInitialization() ?: return
        val archive = prefs().getString("streaming_model_name", STREAMING_MODEL.archive) ?: STREAMING_MODEL.archive
        val model = ModelDownloader.resolveActiveModel(STREAMING_MODEL_CATALOG, archive)
        val enabled = shouldUseStreamingPreview(
            settingEnabled = prefs().getBoolean("streaming_preview_enabled", false),
            streamingModelInstalled = StreamingTranscriber.isAvailable(context, model)
        )
        val newTranscriber = if (enabled) transcriberHooks.createStreaming(context, model) else null
        val installed = streamingTranscriberLifecycle.install(initialization, newTranscriber)
        if (installed) {
            Log.i(TAG, if (newTranscriber != null) "Streaming preview ready" else "Streaming preview unavailable")
            if (newTranscriber != null) armIdleUnloadAfterLoad()
        }
    }

    /** Reload the streaming preview model (called from MainActivity when the toggle or the
     *  streaming model's install state changes). */
    fun reloadStreamingModel() { thread { initStreamingModel() } }

    /**
     * Under memory pressure, drop the cached local-cleanup model (#74) -- it's a pure cache, and
     * the next dictation reloads it. RUNNING_LOW is the threshold; every higher-numbered level
     * (RUNNING_CRITICAL, plus the UI_HIDDEN/BACKGROUND/MODERATE/COMPLETE band, which all signal
     * at least as much pressure or less foreground relevance) qualifies too.
     *
     * The transcriber slots ARE released here too, as of #98: see the host's onTrimMemory
     * override, which delegates the raw level here; the threshold check and slot release live
     * here exactly as they did in the service body. [warmUpTranscribersIfTrimmed] reloads them
     * the next time recording starts.
     *
     * This is NOT the only release trigger (#305): on API 34+ only UI_HIDDEN and BACKGROUND are
     * delivered and a process held by a bound accessibility service never reaches BACKGROUND,
     * so this path alone left ~800 MB of recognizers resident forever. The runtime therefore
     * also releases them after [TRANSCRIBER_IDLE_UNLOAD_MS] idle -- see [unloadTranscribersIfIdle].
     */
    fun onTrimMemory(level: Int) {
        if (level >= android.content.ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW) {
            LocalCleanupModelHolder.releaseAsync()
            // #280: UI_HIDDEN is not memory pressure -- Android sends it every time this
            // process's activities leave the screen (e.g. closing Ramblr's settings), and on
            // API 34+ it is one of only two levels still delivered at all. Dropping the batch/
            // streaming recognizers on it meant almost every first dictation after visiting
            // settings started with an empty slot. Keep the (much larger) cleanup-model release
            // above as-is; only the transcribers are exempt.
            if (!TranscriberTrimPolicy.shouldReleaseTranscribers(level)) return
            activeIncrementalSession?.abort(IncrementalDecodeStatus.FALLBACK_MODEL_CHANGED)
            transcribersTrimmed = true
            releaseTranscribersOffMain()
        }
    }

    /**
     * Releases both recognizers off the main thread without being able to clobber a newer load.
     *
     * replace(null) takes the slot's write lock, which blocks until any in-flight transcription
     * (a full batch on a background thread, up to a 10-minute recording) finishes, so doing it
     * inline would ANR the accessibility service -- hence the hop (H3), mirroring reloadModel().
     * The hop opens a window, though: the caller has already set [transcribersTrimmed], so a
     * startRecording that lands before the hopped work runs spawns a reload, and an unconditional
     * replace(null) running after that reload installs would null the fresh model and
     * reintroduce #280's empty slot. So the release is *claimed* here, synchronously, via
     * [TranscriberLifecycle.beginRelease] (a generation), and the hopped work only drops the slot
     * if no newer initialization has begun since. A reload always begins after this claim (it is
     * spawned by a startRecording that observes [transcribersTrimmed]), so it either supersedes
     * the release or runs entirely after it -- never before it.
     *
     * [onReleased] runs off-main once at least one slot was actually released.
     */
    private fun releaseTranscribersOffMain(onReleased: () -> Unit = {}) {
        val batch = transcriberLifecycle.beginRelease()
        val streaming = streamingTranscriberLifecycle.beginRelease()
        transcriberHooks.runOffMain {
            val batchReleased = batch != null && transcriberLifecycle.releaseIfCurrent(batch)
            val streamingReleased = streaming != null && streamingTranscriberLifecycle.releaseIfCurrent(streaming)
            if (batchReleased || streamingReleased) onReleased()
        }
    }

    // --- Idle unload (#305) ---

    /** Pending idle-unload timer, or null. Mutated on the main thread (and by shutdown). */
    @Volatile private var idleUnloadRunnable: Runnable? = null

    /** (Re)starts the idle window. Main thread only. A shut-down runtime never arms it. */
    private fun scheduleIdleUnload() {
        cancelIdleUnload()
        if (shuttingDown) return
        val runnable = Runnable {
            idleUnloadRunnable = null
            unloadTranscribersIfIdle()
        }
        idleUnloadRunnable = runnable
        handler.postDelayed(runnable, TRANSCRIBER_IDLE_UNLOAD_MS)
    }

    private fun cancelIdleUnload() {
        idleUnloadRunnable?.let { handler.removeCallbacks(it) }
        idleUnloadRunnable = null
    }

    /** Arms the idle window if the runtime is genuinely idle (no state, no session lease). Main only. */
    private fun scheduleIdleUnloadIfIdle() {
        if (stateMachine.current() == RecordingStateMachine.State.IDLE && sessionLease == null) {
            scheduleIdleUnload()
        }
    }

    /**
     * A recognizer finished loading (service connect, settings reload, IME show, post-release
     * reload). Called from the loading thread; hops to main because the state machine is main-
     * owned. If the runtime is idle the load starts the idle window; if a dictation is already
     * running, [resetToIdle] arms it when that dictation ends.
     */
    private fun armIdleUnloadAfterLoad() {
        handler.post { scheduleIdleUnloadIfIdle() }
    }

    /**
     * Idle-window expiry, main thread. Releases the recognizers only if the runtime is still
     * IDLE with no session lease (never during RECORDING/TRANSCRIBING or while a background
     * transcription holds the session). [transcribersTrimmed] is set here, on main, before the
     * release is dispatched -- see [releaseTranscribersOffMain] for why that ordering matters.
     * Both recognizers are released together and [warmUpTranscribersIfTrimmed] reloads both, so
     * a [batchTranscriberReleasedForCleanup] pending from constrained-device sequencing is
     * simply subsumed (warmUp clears both flags; no double reload, no skipped reload).
     */
    private fun unloadTranscribersIfIdle() {
        if (shuttingDown) return
        if (stateMachine.current() != RecordingStateMachine.State.IDLE) return
        if (sessionLease != null) {
            // IDLE but the session is still held (e.g. reader teardown pending): look again later.
            scheduleIdleUnload()
            return
        }
        if (transcriberSlot.get() == null && streamingTranscriberSlot.get() == null) return
        transcribersTrimmed = true
        releaseTranscribersOffMain {
            Log.i(TAG, "Released on-device recognizers after ${TRANSCRIBER_IDLE_UNLOAD_MS / 60_000} idle minutes")
        }
    }

    // --- State machine ---

    fun onTap() {
        when (stateMachine.current()) {
            RecordingStateMachine.State.IDLE -> startRecording()
            RecordingStateMachine.State.RECORDING -> stopAndTranscribe()
            RecordingStateMachine.State.TRANSCRIBING -> {}
        }
    }

    internal fun startRecording() {
        val lease = leaseRegistry.tryAcquire()
        if (lease == null) {
            toast(BUSY_MESSAGE)
            return
        }
        sessionLease = lease
        // #305: activity -- the idle window is over. Cancelled BEFORE warmUpTranscribersIfTrimmed
        // so a timer that already fired is the only release that can precede the reload.
        cancelIdleUnload()
        var recordingStarted = false
        var liveAttempt: CloudLiveAttempt? = null
        var incrementalSession: IncrementalLocalDecodeSession? = null
        try {
            if (context.checkSelfPermission(android.Manifest.permission.RECORD_AUDIO)
                != android.content.pm.PackageManager.PERMISSION_GRANTED) {
                toast("Grant audio permission in Ramblr app"); return
            }

        // Host-owned pre-recording teardown: resolve a still-pending preview (#40), end the
        // previous streaming session, flush the pending handoff, and reset the live-preview
        // bubble throttle -- verbatim the pre-extraction startRecording prologue, now behind the
        // listener seam because every one of those pieces is host delivery state.
            recordingSerial++
            paused = false
            pauseSupported = false
            listener.onRecordingStartRequested()
            val (styleKey, rawPrompt) = selectedCleanupStyle()
            val styleIntent = PostProcessor.styleIntent(styleKey, rawPrompt)
            warmUpLocalCleanupModelIfNeeded(styleIntent)
            warmUpTranscribersIfTrimmed()
            warmUpCloudConnectionsIfNeeded(styleIntent)
            val liveFactory = cloudLiveFactory()
            liveAttempt = liveFactory?.let { beginCloudLiveAttempt(lease, it) }
            val streamingActive = streamingTranscriberSlot.get() != null
            // #474: live modes hold an open recognizer/socket across the recording; no pause there.
            val pauseSupportedForRun = liveAttempt == null && !streamingActive
            if (streamingActive) streamingTranscriberSlot.use { transcriberHooks.beginStreamingSession(it) }

        // Silence-based auto-stop (#108, mode 1): additive and opt-in -- a session (and the
        // native Vad it owns) is only ever created when the toggle is on AND the model is
        // actually installed. Either condition being false means zero VAD instantiation and
        // byte-for-byte identical recording behavior to before this feature existed.
            val silenceAutoStopEnabled = SilenceAutoStopToggle.isEnabled(context)
            val autoStopSession = if (silenceAutoStopEnabled) {
            ModelDownloader.vadModelFile(context, SILERO_VAD_MODEL)?.let { modelFile ->
                try {
                    transcriberHooks.createSilenceAutoStop(
                        modelFile,
                        SilenceAutoStopThreshold.millisOrDefault(context),
                    ) {
                        handler.post { if (sessionLease === lease && !paused) stopAndTranscribe(StopOrigin.SILENCE) }
                    }
                } catch (e: Exception) {
                    Log.e(TAG, "Failed to start silence auto-stop VAD session", e)
                    null
                }
            }
        } else null
            silenceAutoStopSession = autoStopSession
            lease.prerecordedLocalInput = liveFactory == null && !streamingActive && autoStopSession == null

            // Incremental completed-segment local decode (#440), scoped to qualifying direct local
            // recording routes (on-device mode with no cloud-live, streaming preview, or silence
            // auto-stop). Both keyboard IME and floating overlay/bubble routes qualify.
            val useLocalAtStart = prefs().getBoolean("use_local", true)
            val incrementalEnabledForRun = incrementalLocalDecodeEnabled()
            var incrementalSkipStatus: IncrementalDecodeStatus? = null
            incrementalSession = when {
                !incrementalEnabledForRun -> {
                    if (benchCaptureInstrumentationEnabled) incrementalSkipStatus = IncrementalDecodeStatus.DISABLED
                    null
                }
                !useLocalAtStart || !lease.prerecordedLocalInput || silenceAutoStopEnabled -> {
                    if (benchCaptureInstrumentationEnabled) incrementalSkipStatus = IncrementalDecodeStatus.INELIGIBLE_ROUTE
                    null
                }
                else -> {
                    val expectedTranscriber = transcriberSlot.get()
                    val vadFile = ModelDownloader.vadModelFile(context, SILERO_VAD_MODEL)
                    when {
                        expectedTranscriber == null -> {
                            incrementalSkipStatus = IncrementalDecodeStatus.SKIPPED_MODEL_NOT_READY
                            null
                        }
                        vadFile == null -> {
                            incrementalSkipStatus = IncrementalDecodeStatus.SKIPPED_VAD_MISSING
                            null
                        }
                        else -> {
                            val session = IncrementalLocalDecodeSession(
                                lease = lease,
                                expectedTranscriber = expectedTranscriber,
                                prerecordedLive = true,
                                isParakeet = transcriberHooks.isParakeetLocal(expectedTranscriber),
                                sampleRate = SAMPLE_RATE,
                                createVad = { transcriberHooks.createVad(vadFile) },
                                decodeSegment = { segment, expected ->
                                    transcriberSlot.use { current ->
                                        if (current !== expected) return@use null
                                        transcriberHooks.decodeLocal(current, segment, SAMPLE_RATE)
                                    }
                                },
                                maxQueuedChunks = incrementalMaxQueuedChunks,
                                maxQueuedBytes = incrementalMaxQueuedBytes,
                                onError = { msg, t -> Log.w(TAG, msg, t) },
                            )
                            if (incrementalWorker.submit(Runnable { session.runWorker() })) {
                                session
                            } else {
                                session.abort(IncrementalDecodeStatus.FALLBACK_CANCELLED)
                                incrementalSkipStatus = IncrementalDecodeStatus.FALLBACK_CANCELLED
                                null
                            }
                        }
                    }
                }
            }
            activeIncrementalSession?.abort(IncrementalDecodeStatus.FALLBACK_CANCELLED)
            activeIncrementalSession = incrementalSession

        // Compressed-upload AAC encoding (#109): additive and opt-in -- a session (and the
        // MediaCodec/MediaMuxer it owns) is only ever created when CompressedUploadToggle is on.
        // Unlike #108's VAD, no model download or extra precondition is needed: AAC-LC is a
        // built-in platform codec. Toggle off means zero AacEncoderSession instantiation and
        // byte-for-byte identical recording behavior to before this feature existed.
            val aacSession = if (CompressedUploadToggle.isEnabled(context)) {
            try {
                AacEncoderSession(context.cacheDir)
            } catch (e: Exception) {
                Log.e(TAG, "Failed to start AAC encoder session", e)
                null
            }
        } else null
            aacEncoderSession = aacSession

            val existingOnChunk: (ByteArray, Int) -> Unit = when {
            streamingActive && autoStopSession != null && aacSession != null -> { buf, len ->
                handleStreamingChunk(buf, len)
                autoStopSession.onChunk(buf, len)
                aacSession.onChunk(buf, len)
            }
            streamingActive && autoStopSession != null -> { buf, len ->
                handleStreamingChunk(buf, len)
                autoStopSession.onChunk(buf, len)
            }
            streamingActive && aacSession != null -> { buf, len ->
                handleStreamingChunk(buf, len)
                aacSession.onChunk(buf, len)
            }
            autoStopSession != null && aacSession != null -> { buf, len ->
                autoStopSession.onChunk(buf, len)
                aacSession.onChunk(buf, len)
            }
            streamingActive -> ::handleStreamingChunk
            autoStopSession != null -> autoStopSession::onChunk
            aacSession != null -> aacSession::onChunk
            else -> { _, _ -> }
        }
            val onChunk: (ByteArray, Int) -> Unit = if (liveAttempt == null) existingOnChunk else { buf, len ->
                existingOnChunk(buf, len)
                // Cloud live is an optional tee. Its contract copies before returning; failure is
                // terminal to only that attempt and never interrupts the PCM file write.
                runCatching { liveAttempt.session?.sendPcm(buf, len) }
            }

            // Loudness for a host that animates the mic (the voice keyboard): measured on the reader
            // thread, posted at most ~20 times a second, and dropped once this recording is no
            // longer the live one. Hosts that do not ask for it get the original callback untouched.
            val levelMeter = if (listener.wantsAudioLevel()) AudioLevelMeter() else null
            val meteredOnChunk: (ByteArray, Int) -> Unit = if (levelMeter == null) onChunk else { buf, len ->
                onChunk(buf, len)
                levelMeter.offer(buf, len, android.os.SystemClock.uptimeMillis())?.let { level ->
                    handler.post { if (stateMachine.isRecording()) listener.onAudioLevel(level) }
                }
            }

            val sessionForRecording = incrementalSession
            val skipStatusForRecording = incrementalSkipStatus
            // Reader-owned marks captured by this recording's callbacks only.
            var lastAudioAt: Long? = null
            val engine = engineFactory(context.cacheDir, stateMachine)
            val started = engine.start(
            onFinished = { result ->
                val drainedAt = android.os.SystemClock.elapsedRealtime()
                sessionForRecording?.markStopRequested()
                // H1 (#193): release the per-recording LOCALS captured by this closure, never the
                // fields. A reader stalled in AudioRecord.read() can outlive a rapid
                // cancel->restart; by the time its onFinished runs, the fields already hold the
                // NEW recording's sessions, and releasing those would kill the new recording's
                // silence auto-stop and finalize its AAC encoder mid-recording. The fields are
                // only nulled when they still reference these exact instances -- the same
                // identity-guard pattern onRecordingFinished uses for `recordingEngine === engine`.
                autoStopSession?.release()
                if (silenceAutoStopSession === autoStopSession) silenceAutoStopSession = null
                val compressedFile = aacSession?.finish()
                aacSession?.release()
                if (aacEncoderSession === aacSession) aacEncoderSession = null
                val finalResult = if (compressedFile != null) result.copy(compressedFile = compressedFile) else result
                onRecordingFinished(
                    engine, finalResult, lease,
                    // #474: stopped while paused, "last audio" is from before the pause.
                    lastAudioAt.takeUnless { result.stoppedWhilePaused }, drainedAt,
                    sessionForRecording, skipStatusForRecording,
                )
            },
            onChunk = { buffer, size ->
                if (size > 0) lastAudioAt = android.os.SystemClock.elapsedRealtime()
                sessionForRecording?.offerPcm(buffer, size)
                meteredOnChunk(buffer, size)
            }
        )
            if (!started) {
            // End the streaming session so a failed recorder start doesn't leak the OnlineStream
            // opened by beginSession() above until the next recording (L11).
            if (streamingActive) listener.onRecordingStartFailed()
            autoStopSession?.release()
            silenceAutoStopSession = null
            aacSession?.release()
            aacEncoderSession = null
            sessionForRecording?.abort(IncrementalDecodeStatus.FALLBACK_CANCELLED)
            if (activeIncrementalSession === sessionForRecording) activeIncrementalSession = null
            toast("Couldn't start recording — mic busy?")
                return
            }

            recordingStarted = true
            recordingEngine = engine
            pauseSupported = pauseSupportedForRun
        // M6: recording is genuinely live -- open the bounded wakelock window that spans
        // recording + transcription; resetToIdle (the terminal-state funnel) closes it.
        // Placed after the `started` check so a failed recorder start never acquires.
            acquireTranscriptionWakeLock()
            listener.onRecordingStarted()
            // #385: only now -- engine.start succeeded and the UI already knows -- so a failed
            // start never ticks and vibration never sits ahead of recording on the start path.
            // Accepted: the buzz can land in the first ~25 ms of the clip, and (on stop) in at
            // most one read buffer of the tail.
            haptics.onRecordingStarted()
        } finally {
            if (!recordingStarted) {
                incrementalSession?.abort(IncrementalDecodeStatus.FALLBACK_CANCELLED)
                if (activeIncrementalSession === incrementalSession) activeIncrementalSession = null
                cancelCloudLiveAttempt(liveAttempt)
                releaseSessionLease(lease)
                // #305: a start that fails never reaches resetToIdle; the window must not stay cancelled.
                scheduleIdleUnloadIfIdle()
            }
        }
    }

    private fun beginCloudLiveAttempt(
        lease: DictationSessionLease,
        factory: CloudLiveTranscriptionSessionFactory,
    ): CloudLiveAttempt? {
        val attempt = CloudLiveAttempt(lease, factory.spokenLanguage)
        return try {
            attempt.session = factory.create(object : CloudLiveTranscriptionListener {
                override fun onInterim(text: String, timing: CloudLiveTiming) {
                    handler.post {
                        if (cloudLiveAttempt !== attempt) return@post
                        // #233 item 10: record the marks even when this interim isn't shown (a
                        // claimed/stopped attempt still produced real setup + first-interim
                        // timing, and that is exactly what the device trial needs to read back).
                        attempt.lastTiming = timing
                        if (sessionLease === lease &&
                            stateMachine.current() == RecordingStateMachine.State.RECORDING && !attempt.claimed) {
                            // Gemini's cumulative interims intermittently lose the space at a revised
                            // seam; repair it once here so field, bubble and IME all show the same text.
                            listener.onCloudLiveInterim(attempt.interimText.normalize(text))
                        }
                    }
                }

                override fun onTerminal(result: CloudLiveTerminal) {
                    handler.post {
                        if (cloudLiveAttempt !== attempt || sessionLease !== lease || attempt.claimed) return@post
                        attempt.terminal = result
                        attempt.lastTiming = result.timing
                        resolveCloudLiveAttempt(attempt)
                    }
                }
            })
            // Overwriting the field is the LAST reference anyone holds to an incumbent, so it must
            // be cancelled first -- otherwise a rapid abandon->restart leaves an authenticated,
            // still-open microphone socket with no owner and no armed timeout (its catch block
            // below already got this right).
            cancelCloudLiveAttempt()
            cloudLiveAttempt = attempt
            val session = requireNotNull(attempt.session)
            session.connect()
            if (!session.startActivity()) throw IllegalStateException("Cloud-live start rejected")
            attempt
        } catch (e: Exception) {
            // Never fails the dictation -- cloud-live is an optional tee -- but a silent catch here
            // meant a misconfigured endpoint, bad model id or blank key (all init `require`s)
            // disabled the feature with zero diagnostics. Control flow is unchanged; this only
            // makes the cause visible.
            Log.w(TAG, "Cloud-live attempt could not start; continuing with the batch pipeline", e)
            if (cloudLiveAttempt === attempt) cloudLiveAttempt = null
            attempt.session?.let { session -> runCatching { session.cancel(); session.close() } }
            null
        }
    }

    /** Flips shared state; the reader thread notices, drains, tears down and hands off via [onRecordingFinished]. */
    internal fun stopAndTranscribe(origin: StopOrigin = StopOrigin.USER) {
        val lease = sessionLease ?: return
        val stop = android.os.SystemClock.elapsedRealtime()
        if (!stateMachine.tryStartTranscribing()) return
        // #474: a pause gave the wakelock back; transcription needs it again.
        if (paused) acquireTranscriptionWakeLock()
        paused = false
        // #385: the one stop path for the ring/IME/tile/automation taps AND silence auto-stop
        // (which posts here). There is no cancel-while-recording: a long-press while recording is
        // just a stop tap. Shutdown / keyboard dismissal mid-recording deliberately gives no tick.
        haptics.onRecordingStopped()
        activeIncrementalSession?.takeIf { it.lease === lease }?.markStopRequested()
        val token = guard.start()
        inFlightCall.beginWork()
        startTiming(token, stop, origin)
        activeToken = token
        cloudLiveAttempt?.takeIf { it.lease === lease }?.let { attempt ->
            runCatching { attempt.session?.endActivity() }
        }
        armWatchdog(activeToken, lease)
        listener.onEnterTranscribingUi()
    }

    /**
     * Pre-warms the local cleanup model (#95) at recording start on capable devices, so its cold
     * GGUF load (mmap + first-touch page faults on a several-hundred-MB file) overlaps with the
     * user still talking and the transcription that follows rather than consuming
     * [CLEANUP_WATERFALL_HARD_CAP_MS]'s cleanup budget -- see [LocalCleanupModelHolder.warmUpAsync].
     *
     * The F-Droid Redmi Note 8T reviewer measured 1.58 GB VmRSS on a 3.6 GB device while the
     * ~1 GB cleanup model overlapped batch ASR. [LocalCleanupPrewarmDecision] therefore defers
     * only that speculative load on constrained hardware; capable devices retain the exact former
     * behavior because a cold GGUF load has consumed the entire cleanup waterfall budget in use.
     *
     * Deliberately checked (not unconditional): only bothers when cleanup is actually enabled
     * and the configured waterfall would use LOCAL_LLM for at least one step, since otherwise
     * this would resident-load a multi-hundred-MB model into memory for a dictation that will
     * never touch it (e.g. cleanup off, or an all-cloud waterfall).
     */
    private fun warmUpLocalCleanupModelIfNeeded(styleIntent: CleanupStyleIntent) {
        if (!LocalCleanupPrewarmDecision.shouldWarmUp(deviceMemoryTier)) return
        if (!PostProcessingToggle.shouldRunCleanup(PostProcessingToggle.isEnabled(context))) return
        if (!LocalCleanupProvider.supportsStyleIntent(styleIntent, LocalCleanupProvider.RENDERED_SIMPLE_PROMPT)) return
        val providerChain = ProviderChainStore.load(context)
        if (!providerChain.usesLocalLlm()) return
        val model = LocalCleanupProvider.selectedModel(context)
        if (!LocalCleanupProvider.supportsStyleIntent(styleIntent, LocalCleanupProvider.systemPromptFor(model))) return
        val modelPath = ModelDownloader.localCleanupModelFile(context, model)?.absolutePath
            ?: return
        LocalCleanupModelHolder.warmUpAsync(modelPath)
    }

    /**
     * Reloads the batch (and, if enabled, streaming) transcriber if [onTrimMemory] released them
     * under memory pressure (#98) or [unloadTranscribersIfIdle] released them after idling (#305), or reloads only batch ASR after constrained-device cleanup
     * sequencing. Both paths run when recording starts so their smaller model loads overlap with
     * the user speaking rather than adding transcription-time latency.
     */
    private fun warmUpTranscribersIfTrimmed() {
        if (transcribersTrimmed) {
            transcribersTrimmed = false
            batchTranscriberReleasedForCleanup = false
            transcriberHooks.runOffMain { initLocalModel() }
            transcriberHooks.runOffMain { initStreamingModel() }
        } else if (batchTranscriberReleasedForCleanup) {
            batchTranscriberReleasedForCleanup = false
            transcriberHooks.runOffMain { initLocalModel() }
        }
    }

    /**
     * Pre-warms DNS/TCP/TLS for whatever cloud host(s) this dictation would actually call (#100
     * perceived-latency follow-up), the same "pay the cost while the user is still talking"
     * timing [warmUpLocalCleanupModelIfNeeded]/[warmUpTranscribersIfTrimmed] already use. Reads
     * the same [ProviderChainStore]/[CloudFeatureToggle] state the real transcription and cleanup
     * call sites resolve against, so this only opens connections a real call could actually use.
     *
     * The [ProviderCredentialStore] gate (#168) is what makes that last sentence true: without
     * it this warmed a host for a provider that has no key, which both real call paths refuse to
     * contact, so a Local-mode user with cleanup off and no key still opened a TLS connection to
     * api.openai.com on every dictation.
     */
    private fun warmUpCloudConnectionsIfNeeded(styleIntent: CleanupStyleIntent) {
        val chain = ProviderChainStore.load(context)
        val useLocal = prefs().getBoolean("use_local", true)
        val requestedTranslation = listener.translationTarget()
        val cloudLiveEnabled = CloudLiveToggle.isEnabled(context)
        val cloudLiveAllowed = cloudLiveEnabled && !useLocal && CloudLiveWiring.isLiveAllowed(
            toggleEnabled = true,
            useLocalTranscription = false,
            geminiKey = ProviderCredentialStore.getForKind(context, chain, ProviderKind.GEMINI),
        )
        val cleanupConsentMissing = KeyboardTranslationReadiness.consentMissing(context)
        val hosts = NetworkWarmup.hostsToWarmForDictation(
            chain = chain,
            useLocalTranscription = useLocal,
            allowCloudFallback = DictationModeToggle.allowCloudFallback(context),
            allowLocalFallback = DictationModeToggle.allowLocalFallback(context),
            postProcessingEnabled = PostProcessingToggle.shouldRunCleanup(PostProcessingToggle.isEnabled(context)),
            cloudCleanupEnabled = CloudFeatureToggle.cleanupEnabled(context),
            styleIntent = styleIntent,
            translationTarget = requestedTranslation,
            translationConsentMissing = requestedTranslation != null && cleanupConsentMissing,
            hasCredential = { ProviderCredentialStore.isConfiguredOrLegacy(context, it) },
            hasCleanupCredential = { KeyboardTranslationReadiness.hasCredential(context, it) },
            cloudLiveAllowed = cloudLiveAllowed,
            cleanupConsentMissing = cleanupConsentMissing,
        )
        NetworkWarmup.warmUpAsync(hosts)
    }

    /** Long-press while TRANSCRIBING (see the host's overlay touch listener): abort the in-flight call and return to idle. */
    fun cancelTranscription() {
        if (stateMachine.current() != RecordingStateMachine.State.TRANSCRIBING) return
        val lease = sessionLease ?: return
        // #408: an explicit cancel is the one stale-callback cause whose audio may be discarded.
        userCancelledToken = activeToken
        inFlightCall.cancel()
        settleTiming(activeToken, DeliveryOutcome.CANCELLED)
        resetToIdle(lease)
        toast("Transcription cancelled")
    }

    /**
     * #415: identity of the recording in progress -- the session lease's generation, unique per
     * recording and the same fence every stale callback here already uses -- or null unless the
     * state is RECORDING. The recording menu captures it when it opens and passes it back to
     * [discardRecording] / [stopRecording], so a menu can never act on a later recording.
     */
    fun currentRecordingId(): Long? =
        if (stateMachine.current() == RecordingStateMachine.State.RECORDING) sessionLease?.generation else null

    /**
     * #415: explicit discard of a recording in progress (recording-menu "Discard"). Nothing is
     * kept: no transcription request, no injection, no retryable Audio-files job. Only acts in
     * RECORDING, and, when [expectedRecordingId] is given, only for that exact recording (returns
     * false otherwise). A reader that already self-claimed TRANSCRIBING (max-duration/mic error)
     * is left to [cancelTranscription].
     *
     * Mirrors cancel-while-recording: [resetToIdle] flips the state to IDLE, stops the watchdog,
     * live preview and cloud-live attempt (no further sends/delivery -- audio already streamed to
     * a live provider is not retracted), and keeps the lease until the draining reader hands off.
     * That handoff then sees state != TRANSCRIBING, so it is `discarded` and deletes its PCM; late
     * stop/silence posts fail the RECORDING -> TRANSCRIBING CAS. No stop haptic: #385 gives
     * cancels no tick.
     */
    fun discardRecording(expectedRecordingId: Long? = null): Boolean {
        if (stateMachine.current() != RecordingStateMachine.State.RECORDING) return false
        val lease = sessionLease ?: return false
        if (expectedRecordingId != null && lease.generation != expectedRecordingId) return false
        resetToIdle(lease)
        toast("Recording discarded")
        return true
    }

    /**
     * #415: recording-menu "Stop and transcribe". Exactly the tap-while-recording path
     * ([onTap] -> [stopAndTranscribe]: same haptic, same pipeline), fenced to the recording the
     * menu was opened for; a recording that already stopped or was replaced is left untouched.
     */
    fun stopRecording(expectedRecordingId: Long): Boolean {
        if (currentRecordingId() != expectedRecordingId) return false
        onTap()
        return true
    }

    // --- Pause / resume (#474) ---
    // The state machine stays RECORDING while paused: it is one recording, one lease, one file, and
    // stop / discard / teardown work unchanged. [paused] is main-thread owned and only set once the
    // engine has confirmed the microphone is released.

    @Volatile private var paused = false
    @Volatile private var pauseSupported = false

    fun isPaused(): Boolean = paused && stateMachine.isRecording()

    /** Whether the recording in progress can be paused (false in live/streaming modes). */
    fun canPause(): Boolean = pauseSupported && !paused && stateMachine.isRecording()

    /**
     * Requests a pause of exactly [expectedRecordingId]. Returns false (no-op) if that recording is
     * gone, already paused or pausing, or can't be paused. The host is told through
     * [RuntimeListener.onRecordingPaused] once the mic is actually released.
     */
    fun pauseRecording(expectedRecordingId: Long): Boolean {
        if (currentRecordingId() != expectedRecordingId || !canPause()) return false
        val lease = sessionLease ?: return false
        val engine = recordingEngine ?: return false
        return engine.requestPause { failure -> handler.post { onEnginePaused(engine, lease, failure) } }
    }

    private fun onEnginePaused(engine: RecordingEngine, lease: DictationSessionLease, failure: String?) {
        if (sessionLease !== lease || recordingEngine !== engine || !engine.isPaused()) return
        paused = true
        releaseTranscriptionWakeLock()
        haptics.onRecordingStopped()
        listener.onRecordingPaused()
        if (failure != null) {
            Log.e(TAG, "Resumed recording failed: $failure")
            toast(context.getString(R.string.recording_resume_failed))
        }
    }

    /**
     * Turns the mic back on for the paused recording [expectedRecordingId]. Returns false if that
     * recording is gone or not paused (silent no-op), or the mic can't be had (says so; the
     * recording stays paused and can still be stopped and transcribed).
     */
    fun resumeRecording(expectedRecordingId: Long): Boolean {
        if (currentRecordingId() != expectedRecordingId || !paused) return false
        val engine = recordingEngine ?: return false
        silenceAutoStopSession?.onResume()
        acquireTranscriptionWakeLock()
        if (!engine.resume()) {
            releaseTranscriptionWakeLock()
            toast(context.getString(R.string.recording_resume_failed))
            return false
        }
        paused = false
        haptics.onRecordingStarted()
        listener.onRecordingResumed()
        return true
    }

    /** #408: token of the dictation the user explicitly cancelled; its audio is discarded, not saved. */
    @Volatile private var userCancelledToken = 0

    /** #414: the finished recording of the transcription in flight (token to rec), so the watchdog
     *  can retain it and report saved/not-saved truthfully. Cleared by [resetToIdle]. */
    @Volatile private var inFlightRec: Pair<Int, FinishedDictation>? = null

    /** #414: bumped at every recording start; a late terminal signal for an older session is dropped. */
    @Volatile private var recordingSerial = 0

    private fun registerInFlight(token: Int, rec: FinishedDictation): FinishedDictation {
        inFlightRec = token to rec
        return rec
    }

    /** #408: wraps a finished recording so its terminal error hands the audio to Audio files once. */
    private fun finishedDictation(pcm: File) = FinishedDictation(
        pcm,
        save = { f, failure, reason ->
            FailedDictationHandoff.save(
                context.filesDir, AudioJobs.store(context), f,
                context.getString(
                    R.string.audio_files_dictation_name,
                    android.text.format.DateFormat.format("MMM d, h:mm a", System.currentTimeMillis()),
                ),
                failure,
                reason,
            )
        },
        onSaved = { job -> AudioJobNotifications.postResult(context, job, AudioNoticeKind.RECORDING_SAVED) },
    )

    /**
     * #408: the terminal-error exit for a finished recording. A guard that is no longer current
     * means a cancel or the watchdog already reset the UI: an explicit cancel (or shutdown)
     * discards, but a watchdog timeout is an error on a finished recording, so it is saved.
     * Returns whether the audio is now safely in Audio files. Does file I/O: not for the main thread.
     */
    private fun retainFailedDictation(
        rec: FinishedDictation, token: Int, failure: JobFailure, vararg alsoDelete: File?,
    ): Boolean = retainFailedDictation(rec, token, failure, null as FailureReason?, *alsoDelete)

    private fun retainFailedDictation(
        rec: FinishedDictation, token: Int, failure: JobFailure, reason: FailureReason?, vararg alsoDelete: File?,
    ): Boolean {
        val stale = !guard.isCurrent(token)
        if (stale && (shuttingDown || token == userCancelledToken)) {
            rec.discard(*alsoDelete)
            return false
        }
        return rec.retainOrDiscard(if (stale) JobFailure.TIMED_OUT else failure, if (stale) FailureReason.TIMEOUT else reason, *alsoDelete)
    }

    /** Backstop for a callback that never arrives (stalled socket, hung local model, etc). See #20. */
    private fun armWatchdog(token: Int, lease: DictationSessionLease) {
        // Remove any previously-armed watchdog so a fresh arm (e.g. the transcribe->cleanup handoff
        // arms a second one) doesn't leave the first runnable sitting in the handler queue for its
        // full 400s (L14). The runnable is held so resetToIdle/shutdown can remove it on normal
        // completion instead of letting one accumulate per dictation.
        cancelWatchdog()
        val runnable = Runnable {
            watchdogRunnable = null
            if (guard.isCurrent(token)) {
                inFlightCall.cancel()
                settleTiming(token, DeliveryOutcome.TIMEOUT)
                reportFailure(BackgroundFailure.TIMED_OUT)
                val rec = inFlightRec?.takeIf { it.first == token }?.second
                val serial = recordingSerial
                resetToIdle(lease)
                handler.post { listener.onUserMessage(TIMED_OUT_MESSAGE) }
                // #414: a timed-out finished recording is retained as TIMED_OUT (idempotent with the
                // cancelled call's own late callback); report it only if no newer recording began.
                thread {
                    val saved = rec != null && retainFailedDictation(rec, token, JobFailure.TIMED_OUT, FailureReason.TIMEOUT)
                    handler.post {
                        var shownInline = false
                        if (!shuttingDown && recordingSerial == serial) {
                            listener.onDictationFailed(DictationFailure(FailureReason.TIMEOUT, saved))
                            shownInline = listener.showFailureMessage(FinishedDictation.statusFor(saved, FailureReason.TIMEOUT))
                        }
                        if (!shownInline) showToast(TIMED_OUT_MESSAGE)
                    }
                }
            }
        }
        watchdogRunnable = runnable
        handler.postDelayed(runnable, WATCHDOG_TIMEOUT_MS)
    }

    private fun cancelWatchdog() {
        watchdogRunnable?.let { handler.removeCallbacks(it) }
        watchdogRunnable = null
    }

    /** Common teardown for every path back to IDLE: normal completion, cancel, or watchdog. */
    internal fun resetToIdle(expectedLease: DictationSessionLease) {
        if (sessionLease !== expectedLease) return
        try {
            haptics.reset()
            activeIncrementalSession?.takeIf { it.lease === expectedLease }?.let { session ->
                session.abort(IncrementalDecodeStatus.FALLBACK_CANCELLED)
                if (activeIncrementalSession === session) activeIncrementalSession = null
            }
            cancelCloudLiveAttempt()
            cancelWatchdog()
            settleTiming(activeToken, DeliveryOutcome.CANCELLED)
            guard.cancel()
            activeToken = 0
            // M6: the pipeline is terminal here -- injection finished, cancel, watchdog, or error
            // (reset(msg) funnels here too) -- so the recording+transcription wakelock window ends.
            // isHeld-guarded and non-reference-counted, so the paths where no dictation was running
            // (e.g. preview-before-inject's early resetToIdle) are harmless no-ops or early releases
            // that the next startRecording() re-acquires.
            releaseTranscriptionWakeLock()
            // #284: the pipeline is terminal, so the foreground-service hold ends with the wakelock.
            endBackgroundHold()
            inFlightRec = null
            stateMachine.reset()
            listener.onIdleUi()
            teardownStreamingPreview()
        } finally {
            // Cancellation can reach IDLE while AudioRecord's reader is still draining. Its exact
            // lease stays held until onRecordingFinished confirms the microphone is released.
            if (recordingEngine?.isReaderTeardownPending() != true) {
                releaseSessionLease(expectedLease)
            }
        }
        // #305: back to IDLE (only reached when the lease matched) -- start the idle window. Armed
        // even when the lease is still held for a draining reader (cancel while recording): that
        // lease is later released by onRecordingFinished's discarded path, which never arms the
        // timer, and unloadTranscribersIfIdle re-arms itself while it still finds the lease held.
        if (stateMachine.current() == RecordingStateMachine.State.IDLE) scheduleIdleUnload()
    }

    /** The runtime half of streaming teardown. Host/UI cleanup is always delivered on main; native
     *  stream release stays on the caller so asynchronous shutdown never routes UI callbacks from
     *  its worker thread. */
    private fun teardownStreamingPreview() {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            listener.onStreamingTeardown()
        } else {
            handler.post { listener.onStreamingTeardown() }
        }
        streamingTranscriberSlot.use { transcriberHooks.endStreamingSession(it) }
    }

    /** Called on the reader thread once the AudioRecord has been drained and released. */
    private fun onRecordingFinished(
        engine: RecordingEngine,
        result: RecordingEngine.Result,
        lease: DictationSessionLease,
        lastAudioAt: Long?,
        drainedAt: Long,
        incrementalSession: IncrementalLocalDecodeSession? = null,
        incrementalSkipStatus: IncrementalDecodeStatus? = null,
    ) {
        // Clear the reference only if it still points at THIS engine (H2): a late old-session
        // handoff must not null out the *new* engine's reference, or shutdown would skip its
        // teardown and leave the new reader keeping the mic hot after the service appears off.
        if (recordingEngine === engine) recordingEngine = null
        if (result.discarded) {
            incrementalSession?.abort(IncrementalDecodeStatus.FALLBACK_CANCELLED)
            clearActiveIncrementalSession(incrementalSession)
            // The attempt is abandoned with it: nothing downstream will ever claim or time it out
            // (setupTimeout is cancelled once setup lands, finalTimeout is only armed by
            // endActivity, and stopAndTranscribe never ran), so without this the authenticated
            // microphone socket stays open with no reference held anywhere.
            cancelCloudLiveAttemptForLeaseOnMain(lease)
            result.compressedFile?.delete() // #415: the AAC encoder's file would otherwise leak
            // During shutdown the host deliberately keeps ownership until reader teardown AND
            // cancellation finish below. Every other discarded handoff can release immediately.
            if (!shuttingDown) {
                releaseSessionLease(lease)
            } else if (shutdownLeaseAwaitingReader === lease) {
                shutdownLeaseAwaitingReader = null
                releaseSessionLease(lease)
            }
            return // service destroyed / recording forced off — nothing to transcribe
        }

        val candidateToken = activeToken
        if (sessionLease !== lease) {
            incrementalSession?.abort(IncrementalDecodeStatus.FALLBACK_CANCELLED)
            clearActiveIncrementalSession(incrementalSession)
            cancelCloudLiveAttemptForLeaseOnMain(lease)
            result.pcmFile?.delete()
            result.compressedFile?.delete()
            return
        }
        val token = when {
            candidateToken != 0 && guard.isCurrent(candidateToken) -> candidateToken
            result.stopReason == RecordingEngine.StopReason.MAX_DURATION ||
                result.stopReason == RecordingEngine.StopReason.SILENCED -> {
                startMaxDurationTranscription(
                    result, lease, lastAudioAt, drainedAt, incrementalSession, incrementalSkipStatus,
                )
                return
            }
            else -> {
                // No valid token from this thread's view — but that view can be stale (#66): the
                // stop tap mints the token on the main thread *after* the RECORDING->TRANSCRIBING
                // CAS this reader thread reacted to, so deciding to discard here could silently
                // drop a real dictation. Resolve on the main thread instead, where token/state
                // are authoritative — mirroring startMaxDurationTranscription's pattern.
                handler.post {
                    resolveLateRecordingOnMain(
                        result, lease, lastAudioAt, drainedAt, incrementalSession, incrementalSkipStatus,
                    )
                }
                return
            }
        }
        pipelineTiming.markDrained(drainedAt, correlationIdFor(token), lastAudioAt)
        continueWithCloudLiveOrBatch(result, token, lease, incrementalSession, incrementalSkipStatus)
    }

    /** Main-thread resolution for a recording that finished without a token (#66/#90) — see
     *  [resolveLateRecording] for the decision table. */
    private fun resolveLateRecordingOnMain(
        result: RecordingEngine.Result,
        lease: DictationSessionLease,
        lastAudioAt: Long?,
        drainedAt: Long,
        incrementalSession: IncrementalLocalDecodeSession? = null,
        incrementalSkipStatus: IncrementalDecodeStatus? = null,
    ) {
        val token = activeToken
        val resolution = if (sessionLease !== lease) {
            LateRecordingResolution.DISCARD
        } else {
            resolveLateRecording(token, guard.isCurrent(token), stateMachine.current())
        }
        when (resolution) {
            LateRecordingResolution.CONTINUE_TRANSCRIPTION -> {
                pipelineTiming.markDrained(drainedAt, correlationIdFor(token), lastAudioAt)
                thread {
                    continueWithCloudLiveOrBatch(
                        result, token, lease, incrementalSession, incrementalSkipStatus,
                    )
                }
            }
            LateRecordingResolution.DISCARD -> {
                incrementalSession?.abort(IncrementalDecodeStatus.FALLBACK_CANCELLED)
                clearActiveIncrementalSession(incrementalSession)
                // Abandoned without reaching resetToIdle: the attempt would otherwise keep an
                // authenticated, un-timed-out microphone socket open with no owner.
                cloudLiveAttempt?.takeIf { it.lease === lease }?.let(::cancelCloudLiveAttempt)
                result.pcmFile?.delete()
                result.compressedFile?.delete()
                releaseSessionLease(lease)
            }
            LateRecordingResolution.DISCARD_AND_RESET -> {
                incrementalSession?.abort(IncrementalDecodeStatus.FALLBACK_BYTE_MISMATCH)
                clearActiveIncrementalSession(incrementalSession)
                logBenchEarlyExit(token, result.captureStats, incrementalSession, incrementalSkipStatus, IncrementalDecodeStatus.FALLBACK_BYTE_MISMATCH)
                // Mic error mid-recording (#90): the reader thread self-claimed TRANSCRIBING but
                // no transcription will run and no watchdog was armed — without this reset the
                // overlay stays stuck in TRANSCRIBING with taps as no-ops forever.
                result.pcmFile?.delete()
                result.compressedFile?.delete()
                startTiming(token, drainedAt, StopOrigin.RECORDER_ERROR)
                pipelineTiming.markDrained(drainedAt, correlationIdFor(token), lastAudioAt)
                resetRecordingError(
                    result.errorMessage?.let { "Recording error: $it" } ?: "Recording stopped unexpectedly",
                    lease,
                )
            }
        }
    }

    /**
     * The reader thread can hit the duration cap without a UI tap, so no token exists yet. Mint
     * that token on the main thread with a fresh state check; if the user/service already reset to
     * IDLE, discard the temp file instead of resurrecting a cancelled transcription.
     */
    private fun startMaxDurationTranscription(
        result: RecordingEngine.Result,
        lease: DictationSessionLease,
        lastAudioAt: Long?,
        drainedAt: Long,
        incrementalSession: IncrementalLocalDecodeSession? = null,
        incrementalSkipStatus: IncrementalDecodeStatus? = null,
    ) {
        handler.post {
            if (sessionLease !== lease || stateMachine.current() != RecordingStateMachine.State.TRANSCRIBING || activeToken != 0) {
                incrementalSession?.abort(IncrementalDecodeStatus.FALLBACK_CANCELLED)
                clearActiveIncrementalSession(incrementalSession)
                // Same abandon-without-resetToIdle shape as the other discard paths.
                cloudLiveAttempt?.takeIf { it.lease === lease }?.let(::cancelCloudLiveAttempt)
                result.pcmFile?.delete()
                result.compressedFile?.delete()
                releaseSessionLease(lease)
                return@post
            }
            // #385: max-duration cap stop gets the stop tick (ERROR stops deliberately do not).
            haptics.onRecordingStopped()
            val token = guard.start()
            inFlightCall.beginWork()
            activeToken = token
            cloudLiveAttempt?.takeIf { it.lease === lease }?.let { attempt ->
                runCatching { attempt.session?.endActivity() }
            }
            startTiming(token, drainedAt, StopOrigin.DURATION_CAP_DRAIN)
            pipelineTiming.markDrained(drainedAt, correlationIdFor(token), lastAudioAt)
            armWatchdog(token, lease)
            listener.onEnterTranscribingUi()
            if (result.stopReason == RecordingEngine.StopReason.SILENCED) {
                if (result.pcmFile != null) {
                    toast(context.getString(R.string.dictation_silenced_by_other_app))
                }
            } else {
                toast("Recording limit reached (10 min) — transcribing…")
            }
            thread {
                continueWithCloudLiveOrBatch(
                    result, token, lease, incrementalSession, incrementalSkipStatus,
                )
            }
        }
    }

    private fun continueWithCloudLiveOrBatch(
        result: RecordingEngine.Result,
        token: Int,
        lease: DictationSessionLease,
        incrementalSession: IncrementalLocalDecodeSession? = null,
        incrementalSkipStatus: IncrementalDecodeStatus? = null,
    ) {
        val attempt = cloudLiveAttempt
        if (attempt == null || attempt.lease !== lease) {
            continueTranscription(result, token, lease, incrementalSession, incrementalSkipStatus)
            return
        }
        incrementalSession?.abort(IncrementalDecodeStatus.INELIGIBLE_ROUTE)
        clearActiveIncrementalSession(incrementalSession)
        handler.post {
            if (cloudLiveAttempt !== attempt || sessionLease !== lease || !guard.isCurrent(token)) {
                // This attempt can never be claimed now (recordingResult was never set and no
                // finalWait was armed, so resolveCloudLiveAttempt would bail forever) -- cancel it
                // rather than leaving an inert, still-open authenticated socket behind.
                cancelCloudLiveAttempt(attempt)
                result.pcmFile?.delete()
                result.compressedFile?.delete()
                return@post
            }
            attempt.recordingResult = result
            attempt.token = token
            resolveCloudLiveAttempt(attempt)
            if (!attempt.claimed && attempt.finalWait == null) {
                val timeout = Runnable {
                    attempt.finalWait = null
                    // No terminal ever arrived within the bounded wait -- the mid-stream drop /
                    // wedged-socket case, which reports no CloudLiveFailureReason of its own
                    // (#233 item 10). Distinguished from BATCH_SERVED_LIVE_FAILED so a device
                    // trial can tell "the session told us it broke" from "it went silent".
                    if (cloudLiveAttempt === attempt && !attempt.claimed) {
                        startCloudLiveBatchFallback(
                            attempt,
                            if (attempt.terminal == null) CloudLiveOutcome.BATCH_SERVED_NO_TERMINAL
                            else CloudLiveOutcome.BATCH_SERVED_LIVE_FAILED,
                        )
                    }
                }
                attempt.finalWait = timeout
                handler.postDelayed(timeout, CLOUD_LIVE_FINAL_WAIT_MS)
            }
        }
    }

    /** Main-thread arbitration point: preserved PCM is owned by exactly one of live success or the
     * unchanged batch pipeline. A terminal event alone cannot claim it until reader handoff. */
    private fun resolveCloudLiveAttempt(attempt: CloudLiveAttempt) {
        val result = attempt.recordingResult ?: return
        val terminal = attempt.terminal ?: return
        if (attempt.claimed || cloudLiveAttempt !== attempt || sessionLease !== attempt.lease) return
        when (terminal) {
            is CloudLiveTerminal.Success -> {
                // #306: a live final that is just the vocabulary list is not a transcript --
                // take the batch fallback, which re-checks the audio and its own output.
                if (terminal.text.isBlank() || result.pcmFile == null ||
                    isBelowMinimumDuration(result.pcmFile.length(), SAMPLE_RATE) ||
                    VocabularyEchoGuard.isEcho(terminal.text, vocabularyTerms())) {
                    startCloudLiveBatchFallback(attempt, CloudLiveOutcome.BATCH_SERVED_UNUSABLE_FINAL)
                    return
                }
                pipelineTiming.get(correlationIdFor(attempt.token))?.recognitionDone()
                attempt.claimed = true
                attempt.finalWait?.let(handler::removeCallbacks)
                attempt.finalWait = null
                cloudLiveAttempt = null
                runCatching { attempt.session?.close() }
                result.pcmFile.delete()
                result.compressedFile?.delete()
                logCloudLiveAttempt(attempt, CloudLiveOutcome.LIVE_DELIVERED)
                thread { handleTranscriptionResult(terminal.text, attempt.token, attempt.lease, attempt.spokenLanguage) }
            }
            is CloudLiveTerminal.Failure -> startCloudLiveBatchFallback(attempt, CloudLiveOutcome.BATCH_SERVED_LIVE_FAILED)
        }
    }

    /**
     * Writes this attempt's timing + outcome to the existing per-dictation [BenchmarkLogger] line
     * (#233 Phase 1 item 10).
     *
     * The reason this exists at all: the live->batch fallback is lossless, so on a real device a
     * live failure and a live success look identical from the outside -- the same text is
     * delivered the same way either way. Without a durable record, nobody can tell whether live
     * ever ran, which makes the device acceptance gate unfalsifiable.
     *
     * Correlated by [correlationIdFor] on the attempt's own token, i.e. the exact id the
     * transcription/cleanup/pipeline lines for this same dictation already use -- no second id
     * scheme. Emitted as its own JSONL line (not folded into another call site's line) because
     * live resolution happens strictly before the batch/cleanup lines are written and a line is
     * self-contained by design; a reader groups on correlationId, which is what that key is for.
     *
     * Length-only, like the rest of this log: durations, enum names and booleans, never the
     * interim or final text. Failure-isolated -- [BenchmarkLogger.log] already wraps its I/O in
     * runCatching on a daemon executor, and the extra runCatching here means even a malformed
     * derivation can't take the delivery path down with it.
     */
    private fun logCloudLiveAttempt(attempt: CloudLiveAttempt, outcome: CloudLiveOutcome) {
        runCatching {
            BenchmarkLogger.log(
                context = context,
                correlationId = correlationIdFor(attempt.token),
                cloudLive = cloudLiveBenchmarkStage(outcome, attempt.terminal, attempt.lastTiming),
            )
        }.onFailure { Log.w(TAG, "Couldn't record cloud-live benchmark timing", it) }
    }

    private fun startCloudLiveBatchFallback(attempt: CloudLiveAttempt, outcome: CloudLiveOutcome) {
        val result = attempt.recordingResult ?: return
        if (attempt.claimed || cloudLiveAttempt !== attempt || sessionLease !== attempt.lease) return
        attempt.claimed = true
        attempt.finalWait?.let(handler::removeCallbacks)
        attempt.finalWait = null
        cloudLiveAttempt = null
        runCatching { attempt.session?.close() }
        logCloudLiveAttempt(attempt, outcome)
        onCloudLiveBatchFallback()
        thread { continueTranscription(result, attempt.token, attempt.lease) }
    }

    private fun cancelCloudLiveAttempt(attempt: CloudLiveAttempt? = cloudLiveAttempt) {
        if (attempt == null) return
        if (cloudLiveAttempt === attempt) cloudLiveAttempt = null
        attempt.claimed = true
        attempt.finalWait?.let(handler::removeCallbacks)
        attempt.finalWait = null
        attempt.session?.let { session -> runCatching { session.cancel(); session.close() } }
    }

    /**
     * Cancels the live attempt belonging to [lease] from a path that abandons its recording
     * without reaching [resetToIdle] -- the reader thread's `discarded` handoff, and the
     * main-thread late/max-duration resolutions that discard.
     *
     * Lease-compared (never the bare field) so a stalled old reader's late handoff can't tear down
     * the attempt of the *new* dictation the user has already started -- the same identity guard
     * `recordingEngine === engine` uses. Hops to main because [cancelCloudLiveAttempt] touches
     * handler callbacks and the field the main-looper arbitration owns; already-on-main callers
     * just see a queued no-op after the field is cleared.
     */
    private fun cancelCloudLiveAttemptForLeaseOnMain(lease: DictationSessionLease) {
        handler.post { cloudLiveAttempt?.takeIf { it.lease === lease }?.let(::cancelCloudLiveAttempt) }
    }

    private fun logBenchEarlyExit(
        token: Int,
        captureStats: RecordingEngine.CaptureStats?,
        incrementalSession: IncrementalLocalDecodeSession?,
        incrementalSkipStatus: IncrementalDecodeStatus?,
        defaultStatus: IncrementalDecodeStatus,
    ) {
        if (!benchCaptureInstrumentationEnabled) return
        val stage = incrementalSession?.snapshotAbortedStage(defaultStatus)
            ?: IncrementalLocalStage(
                enabled = false,
                usedIncremental = false,
                status = (incrementalSkipStatus ?: defaultStatus).name,
                fallbackTriggered = false,
                preStopDecodedSegments = 0,
                inFlightAtStopSegments = 0,
                postStopDecodedSegments = 0,
                totalSegments = 0,
                wastedPreStopDecodedSegments = 0,
                maxQueuedChunks = 0,
                maxQueuedBytes = 0,
                preStopDecodeMs = 0L,
                reconcileWaitMs = null,
            )
        val correlationId = if (token != 0) correlationIdFor(token) else "bench-notok-${java.util.UUID.randomUUID()}"
        BenchmarkLogger.log(
            context = context,
            correlationId = correlationId,
            localBench = LocalBenchStage(capture = captureStats, incremental = stage),
        )
    }

    private fun continueTranscription(
        result: RecordingEngine.Result,
        token: Int,
        lease: DictationSessionLease,
        incrementalSession: IncrementalLocalDecodeSession? = null,
        incrementalSkipStatus: IncrementalDecodeStatus? = null,
    ) {
        val file = result.pcmFile
        if (file == null) {
            incrementalSession?.abort(IncrementalDecodeStatus.FALLBACK_CANCELLED)
            clearActiveIncrementalSession(incrementalSession)
            logBenchEarlyExit(token, result.captureStats, incrementalSession, incrementalSkipStatus, IncrementalDecodeStatus.FALLBACK_CANCELLED)
            reset(
                if (result.stopReason == RecordingEngine.StopReason.SILENCED) {
                    context.getString(R.string.dictation_silenced_by_other_app)
                } else {
                    "No audio captured"
                },
                token, lease, failure = DictationFailure(FailureReason.UNKNOWN, saved = false),
            )
            return
        }
        if (result.errorMessage != null) Log.e(TAG, "Recording ended with error: ${result.errorMessage}")

        // M3a (#192): a recording under the minimum duration floor (~300ms of PCM) cannot contain
        // usable speech -- discard it with the existing "No speech detected" UX *before* paying
        // for a full local decode or cloud upload that would only ever produce a blank transcript.
        if (isBelowMinimumDuration(file.length(), SAMPLE_RATE)) {
            Log.i(TAG, "Recording below ${MIN_RECORDING_DURATION_MS}ms floor (${file.length()} bytes); discarding")
            incrementalSession?.abort(IncrementalDecodeStatus.FALLBACK_CANCELLED)
            clearActiveIncrementalSession(incrementalSession)
            logBenchEarlyExit(token, result.captureStats, incrementalSession, incrementalSkipStatus, IncrementalDecodeStatus.FALLBACK_CANCELLED)
            file.delete()
            result.compressedFile?.delete()
            val silenced = result.stopReason == RecordingEngine.StopReason.SILENCED
            reset(
                if (silenced) context.getString(R.string.dictation_silenced_by_other_app) else NO_SPEECH_MESSAGE,
                token, lease,
                failure = if (silenced) DictationFailure(FailureReason.UNKNOWN, saved = false) else null,
            )
            return
        }

        val useLocal = prefs().getBoolean("use_local", true)
        val allowCloudFallback = DictationModeToggle.allowCloudFallback(context)
        // #109: the compressed .m4a (when the toggle was on and AacEncoderSession's encode
        // succeeded) only ever matters to a cloud upload -- the local transcriber reads raw PCM
        // samples directly, never a file upload, so it's discarded (never uploaded) on that path.
        val compressedFile = result.compressedFile

        // #280: wait for an in-progress (or needed) load of an installed model before deciding
        // the local model is unavailable. Safe to block: continueTranscription always runs on
        // a background thread.
        val timing = pipelineTiming.get(correlationIdFor(token))
        val localReady = useLocal && timing.measureLocal(LocalTimingStage.MODEL_READY) {
            awaitLocalTranscriber(timing)
        }

        when {
            localReady -> {
                compressedFile?.delete()
                transcribeLocal(
                    file, token, lease,
                    timing = timing,
                    prerecordedLive = lease.prerecordedLocalInput,
                    bytesRecorded = result.bytesRecorded,
                    stopReason = result.stopReason,
                    captureStats = result.captureStats,
                    incrementalSession = incrementalSession,
                    incrementalSkipStatus = incrementalSkipStatus,
                )
            }
            // #98 UX follow-up: previously this fell straight through to transcribeApi() whenever
            // the local model wasn't loaded yet, regardless of *why* -- including the real-world
            // case of a fresh install where onboarding's model download is still in progress.
            // Since a local-mode user typically never entered a cloud API key, that produced a
            // confusing "Set API key in Ramblr app" error with no connection to the actual cause,
            // making the whole dictation feature look silently broken during exactly the moment
            // (onboarding's "Try it out" step) a new user is forming their first impression.
            // Give an honest, specific message instead of misrouting to a path that was never
            // configured -- unless #100's "fall back to cloud if on-device fails" toggle is on,
            // in which case a not-yet-downloaded local model is exactly the case that toggle
            // exists for.
            useLocal && allowCloudFallback -> {
                incrementalSession?.abort(IncrementalDecodeStatus.INELIGIBLE_ROUTE)
                clearActiveIncrementalSession(incrementalSession)
                transcribeApi(file, token, compressedFile, lease)
            }
            useLocal -> {
                incrementalSession?.abort(IncrementalDecodeStatus.SKIPPED_MODEL_NOT_READY)
                clearActiveIncrementalSession(incrementalSession)
                logBenchEarlyExit(token, result.captureStats, incrementalSession, incrementalSkipStatus, IncrementalDecodeStatus.SKIPPED_MODEL_NOT_READY)
                compressedFile?.delete()
                // #408: the model isn't ready and fallback is off -- keep the recording so the
                // user can transcribe it once the model is installed.
                val saved = retainFailedDictation(finishedDictation(file), token, JobFailure.LOCAL_UNAVAILABLE)
                val reason = localUnavailableMessage()
                reset(
                    if (saved) FinishedDictation.savedWithReason(reason) else reason, token, lease,
                    failure = DictationFailure(FailureReason.UNKNOWN, saved),
                )
            }
            else -> {
                incrementalSession?.abort(IncrementalDecodeStatus.INELIGIBLE_ROUTE)
                clearActiveIncrementalSession(incrementalSession)
                transcribeApi(file, token, compressedFile, lease)
            }
        }
    }

    /**
     * Returns true once the batch transcriber is loaded, loading it first if a model is
     * installed but the slot is empty (trimmed, failed earlier, or a load is still running --
     * in which case this blocks on [localModelLoadLock] until that load finishes). Never call
     * from the main thread: a cold load of a 0.6B model takes seconds.
     */
    private fun awaitLocalTranscriber(timing: PipelineMeasurement? = null): Boolean {
        if (transcriberSlot.get() != null) return true
        val waitStarted = timing?.now()
        synchronized(localModelLoadLock) {
            if (waitStarted != null) timing.addLocalTime(LocalTimingStage.MODEL_LOAD_LOCK, waitStarted)
            if (transcriberSlot.get() != null) return true
            if (LocalTranscriber.availableModels(context).isEmpty()) return false
            initLocalModelLocked()
        }
        return transcriberSlot.get() != null
    }

    /** #280: user-facing reason the local model can't run, instead of always blaming a download. */
    private fun localUnavailableMessage(): String = LocalModelUnavailability.message(
        installed = LocalTranscriber.availableModels(context).isNotEmpty(),
        downloadInFlight = MODEL_CATALOG.any { transcriptionDownloadInFlight(it) },
    )

    private fun transcriptionDownloadInFlight(model: Model): Boolean = try {
        WorkManager.getInstance(context)
            .getWorkInfosForUniqueWork(ModelDownloadWorker.workName(model.archive))
            .get()
            .any { !it.state.isFinished }
    } catch (e: Exception) {
        Log.w(TAG, "Couldn't read model download state for ${model.archive}", e)
        false
    }

    /**
     * Current WorkManager state of [model]'s download, or null when no work has ever been
     * enqueued for it (#139).
     *
     * Queried synchronously because [transcribeLocal] already runs on its own background thread
     * -- never call this from the main thread. Any failure resolves to null, which makes
     * [VadModelProvisioning.shouldFetch] fall through to enqueueing; `ExistingWorkPolicy.KEEP`
     * then collapses the duplicate, so the safe direction is preserved.
     */
    private fun vadDownloadStateFor(model: Model): WorkInfo.State? = try {
        WorkManager.getInstance(context)
            .getWorkInfosForUniqueWork(ModelDownloadWorker.workName(model.archive))
            .get()
            .firstOrNull { !it.state.isFinished }
            ?.state
    } catch (e: Exception) {
        Log.w(TAG, "Couldn't read VAD download state; treating as not in flight", e)
        null
    }

    /**
     * Decodes the recording one VAD-detected speech segment at a time when the Silero VAD model
     * is available (#132), falling back to the original whole-file decode when it isn't.
     *
     * The segmented path is what keeps peak memory bounded by utterance length: the old path read
     * the take into one FloatArray and handed all of it to a single `OfflineStream`, which drove
     * ~2GB RSS on a 5:52 dictation and got the process OOM-killed before any text or error could
     * reach the user. Contrary to this method's previous doc comment, that FloatArray was never
     * the dominant allocation (~22MB for a 6-minute take) -- the single-shot native decode was.
     *
     * The fallback is deliberate rather than a hard failure: the VAD model is an optional ~1-2MB
     * download today (see [SILERO_VAD_MODEL]), so a user who has never enabled silence auto-stop
     * would otherwise lose local transcription entirely. Short takes are unaffected either way.
     * Since #139 this path also provisions that model itself, so the fallback is a transient
     * state for local-transcription users rather than a permanent one.
     *
     * PCM lifetime (M5 audit, 2026-08-26): [file] is deleted here on success (the transcript
     * exists, nothing downstream needs audio) and on failure of the *direct* pure-local path
     * ([onChainFailure] null -- nothing could retry, so keeping it would only leak cache). When
     * the provider-chain walk calls this as a candidate it passes [onChainFailure], taking the
     * failure-path PCM lifetime for itself: the file is kept alive so the next candidate can
     * still transcribe it, and [transcribeApi]'s `advanceOrGiveUp` deletes it once the chain is
     * exhausted -- the [TranscriptionChain.shouldDeletePcm] contract.
     */
    private fun transcribeLocal(
        file: File,
        token: Int,
        lease: DictationSessionLease,
        timing: PipelineMeasurement? = null,
        prerecordedLive: Boolean = false,
        onChainFailure: ((String) -> Unit)? = null,
        bytesRecorded: Long = file.length(),
        stopReason: RecordingEngine.StopReason = RecordingEngine.StopReason.USER,
        captureStats: RecordingEngine.CaptureStats? = null,
        incrementalSession: IncrementalLocalDecodeSession? = null,
        incrementalSkipStatus: IncrementalDecodeStatus? = null,
    ) {
        // #414: the direct path's recording is registered up front so a watchdog timeout and this
        // path's own late failure share one FinishedDictation (one job, truthful saved status).
        val directRec = if (onChainFailure == null) registerInFlight(token, finishedDictation(file)) else null
        thread {
            // Benchmark-log timing starts before the read/decode too, so a failure there (rare,
            // but possible on a corrupt/truncated PCM file) still gets an honest latency instead
            // of one measured from a t0 that never ran (GH #100 benchmark logger).
            val benchmarkStartMs = System.currentTimeMillis()
            var localBenchStage: LocalBenchStage? = null
            var incrementalFallback: IncrementalReconcileResult.Fallback? = null
            try {
                val t0 = System.currentTimeMillis()
                val durationSeconds = (file.length() / 2 / SAMPLE_RATE).toInt()
                val dictationLanguage = DictationLanguage.languageOrNull(context)

                // Attempt incremental completed-segment reconciliation first on qualifying direct
                // local recording routes (#440). Any speculative failure, queue overflow, model
                // swap/trim, or inexact partition immediately falls through to the untouched 1.1.1
                // post-stop whole-file decode path.
                var committedResult: Pair<String, String?>? = null
                var committedStage: IncrementalLocalStage? = null

                if (incrementalSession != null && onChainFailure == null && prerecordedLive) {
                    val reconcileTimingStart = timing?.now()
                    val reconcile = incrementalSession.awaitReconciled(
                        expectedPcmBytes = file.length(),
                        resultBytesRecorded = bytesRecorded,
                        stopReason = stopReason,
                        timing = timing,
                        checkAbortReason = {
                            when {
                                !guard.isCurrent(token) || shuttingDown -> IncrementalDecodeStatus.FALLBACK_CANCELLED
                                transcriberSlot.get() !== incrementalSession.expectedTranscriber -> IncrementalDecodeStatus.FALLBACK_MODEL_CHANGED
                                else -> null
                            }
                        },
                    )
                    val reconcileTimingEnd = timing?.now()
                    when (reconcile) {
                        is IncrementalReconcileResult.Committed -> {
                            val matched = transcriberSlot.use { current ->
                                if (current === incrementalSession.expectedTranscriber) {
                                    true to current.spokenLanguage(dictationLanguage)
                                } else {
                                    false to null
                                }
                            }
                            if (matched?.first == true) {
                                if (timing != null && reconcileTimingStart != null && reconcileTimingEnd != null) {
                                    val passDuration = (reconcileTimingEnd - reconcileTimingStart).coerceAtLeast(0L)
                                    timing.addLocalDuration(LocalTimingStage.SEGMENTED_PASS, passDuration)
                                    reconcile.postStopTimingDecodeMs?.let { decodeMs ->
                                        timing.addLocalDuration(LocalTimingStage.DECODE, decodeMs.coerceAtMost(passDuration))
                                    }
                                }
                                committedResult = reconcile.text to matched.second
                                committedStage = reconcile.stage
                            } else {
                                incrementalFallback = IncrementalReconcileResult.Fallback(
                                    status = IncrementalDecodeStatus.FALLBACK_MODEL_CHANGED,
                                    preStopDecodedBeforeFallback = reconcile.stage.preStopDecodedSegments + reconcile.stage.inFlightAtStopSegments,
                                    maxQueuedChunks = reconcile.stage.maxQueuedChunks,
                                    maxQueuedBytes = reconcile.stage.maxQueuedBytes,
                                    preStopDecodeMs = reconcile.stage.preStopDecodeMs,
                                    reconcileWaitMs = reconcile.stage.reconcileWaitMs,
                                )
                            }
                        }
                        is IncrementalReconcileResult.Fallback -> {
                            incrementalFallback = reconcile
                            if (reconcile.status == IncrementalDecodeStatus.FALLBACK_CANCELLED &&
                                (!guard.isCurrent(token) || shuttingDown)
                            ) {
                                if (benchCaptureInstrumentationEnabled) {
                                    localBenchStage = LocalBenchStage(
                                        capture = captureStats,
                                        incremental = IncrementalLocalStage(
                                            enabled = true,
                                            usedIncremental = false,
                                            status = reconcile.status.name,
                                            fallbackTriggered = true,
                                            preStopDecodedSegments = reconcile.preStopDecodedBeforeFallback,
                                            inFlightAtStopSegments = 0,
                                            postStopDecodedSegments = 0,
                                            totalSegments = 0,
                                            wastedPreStopDecodedSegments = reconcile.preStopDecodedBeforeFallback,
                                            maxQueuedChunks = reconcile.maxQueuedChunks,
                                            maxQueuedBytes = reconcile.maxQueuedBytes,
                                            preStopDecodeMs = reconcile.preStopDecodeMs,
                                            reconcileWaitMs = reconcile.reconcileWaitMs,
                                        ),
                                    )
                                }
                                retainFailedDictation(directRec ?: finishedDictation(file), token, JobFailure.TIMED_OUT)
                                return@thread
                            }
                        }
                    }
                } else {
                    incrementalSession?.abort(IncrementalDecodeStatus.INELIGIBLE_ROUTE)
                }

                val (text, spokenLanguage) = if (committedResult != null) {
                    if (benchCaptureInstrumentationEnabled) {
                        localBenchStage = LocalBenchStage(capture = captureStats, incremental = committedStage!!)
                    }
                    committedResult
                } else {
                    val vadStarted = timing?.now()
                    val vadModelFile = ModelDownloader.vadModelFile(context, SILERO_VAD_MODEL)
                    // #139: provision the VAD model for local transcription itself, rather than
                    // leaving it to the unrelated silence-auto-stop toggle (#108). Without this the
                    // segmented decode below is unreachable for anyone who never enabled that
                    // feature, silently pinning them to the unsegmented path #132 was filed to fix.
                    // Asynchronous by design: this take still falls back below, and a later one gets
                    // segmented decode once the ~644KB download lands.
                    if (VadModelProvisioning.shouldFetch(
                            modelInstalled = vadModelFile != null,
                            downloadInFlight = ModelDownloadWorker.isInFlight(
                                vadDownloadStateFor(SILERO_VAD_MODEL)
                            ),
                        )
                    ) {
                        Log.i(TAG, "VAD model missing — enqueueing download for segmented decode (#139)")
                        ModelDownloadWorker.enqueue(context, SILERO_VAD_MODEL)
                    }
                    val vad = vadModelFile?.let { transcriberHooks.createVad(it) }
                    if (vadStarted != null) timing.addLocalTime(LocalTimingStage.VAD_SETUP, vadStarted)

                    var fallbackSegmentCount = 0
                    fun runFallbackDecode(): Pair<String, String?>? {
                        val lockStarted = timing?.now()
                        return transcriberSlot.use { transcriber ->
                            if (timing != null && lockStarted != null) {
                                timing.addLocalTime(LocalTimingStage.RECOGNIZER_READ_LOCK, lockStarted)
                            }
                            val transcript = if (vad != null) {
                                timing.measureLocal(LocalTimingStage.SEGMENTED_PASS) {
                                    val outcome = LocalTranscriber.decodeSegmentsWithOutcome(
                                        file = file,
                                        vad = vad,
                                        sampleRate = SAMPLE_RATE,
                                        chunkSamples = LocalTranscriber.SEGMENT_READ_CHUNK_SAMPLES,
                                        prerecordedLive = prerecordedLive,
                                        isParakeet = transcriberHooks.isParakeetLocal(transcriber),
                                    ) { segment ->
                                        timing.measureLocal(LocalTimingStage.DECODE) {
                                            transcriberHooks.decodeLocal(transcriber, segment, SAMPLE_RATE)
                                        }
                                    }
                                    fallbackSegmentCount = outcome.segmentCount
                                    outcome.text
                                }
                            } else {
                                Log.i(TAG, "VAD model unavailable — decoding unsegmented (#132)")
                                val samples = timing.measureLocal(LocalTimingStage.PCM_READ) { PcmFileBuffer.readAsFloatArray(file) }
                                fallbackSegmentCount = 1
                                timing.measureLocal(LocalTimingStage.DECODE) {
                                    transcriberHooks.decodeLocal(transcriber, samples, SAMPLE_RATE)
                                }
                            }
                            transcript to transcriber.spokenLanguage(dictationLanguage)
                        }
                    }
                    val decoded = try {
                        runFallbackDecode()
                            ?: if (!shuttingDown && guard.isCurrent(token) && awaitLocalTranscriber(timing)) {
                                runFallbackDecode()
                            } else {
                                null
                            }
                            ?: throw IllegalStateException("Local model was unloaded during transcription")
                    } finally {
                        vad?.close()
                    }
                    if (benchCaptureInstrumentationEnabled) {
                        val fb = incrementalFallback
                        val status = fb?.status ?: incrementalSkipStatus ?: IncrementalDecodeStatus.DISABLED
                        val stage = IncrementalLocalStage(
                            enabled = fb != null,
                            usedIncremental = false,
                            status = status.name,
                            fallbackTriggered = fb != null,
                            preStopDecodedSegments = fb?.preStopDecodedBeforeFallback ?: 0,
                            inFlightAtStopSegments = 0,
                            postStopDecodedSegments = fallbackSegmentCount,
                            totalSegments = fallbackSegmentCount,
                            wastedPreStopDecodedSegments = fb?.preStopDecodedBeforeFallback ?: 0,
                            maxQueuedChunks = fb?.maxQueuedChunks ?: 0,
                            maxQueuedBytes = fb?.maxQueuedBytes ?: 0,
                            preStopDecodeMs = fb?.preStopDecodeMs ?: 0L,
                            reconcileWaitMs = fb?.reconcileWaitMs,
                        )
                        localBenchStage = LocalBenchStage(capture = captureStats, incremental = stage)
                    }
                    decoded
                }
                // Success: the transcript exists, so no candidate (chain or otherwise) needs the
                // audio anymore -- mirrors the delete-on-success the cloud candidates do (M5).
                file.delete()
                val ms = System.currentTimeMillis() - t0
                Log.i(TAG, "Local transcription: ${ms}ms, ${durationSeconds}s audio")
                BenchmarkLogger.log(
                    context = context,
                    correlationId = correlationIdFor(token),
                    transcription = BenchmarkStage(
                        provider = ProviderKind.LOCAL.name,
                        model = localTranscriptionModelId(),
                        latencyMs = System.currentTimeMillis() - benchmarkStartMs,
                        success = true,
                    ),
                    rawTextLength = text.length,
                )
                if (listener.allowsTranscriptRetention()) QualityLogger.log(
                    context = context,
                    correlationId = correlationIdFor(token),
                    transcription = QualityStage(
                        provider = ProviderKind.LOCAL.name,
                        model = localTranscriptionModelId(),
                    ),
                    rawText = text,
                )

                handleTranscriptionResult(text, token, lease, spokenLanguage)
            } catch (e: Exception) {
                Log.e(TAG, "Local transcription failed", e)
                if (benchCaptureInstrumentationEnabled && localBenchStage == null) {
                    val fb = incrementalFallback
                    val status = fb?.status ?: incrementalSkipStatus ?: IncrementalDecodeStatus.FALLBACK_SPECULATIVE_ERROR
                    localBenchStage = LocalBenchStage(
                        capture = captureStats,
                        incremental = IncrementalLocalStage(
                            enabled = fb != null || incrementalSession != null,
                            usedIncremental = false,
                            status = status.name,
                            fallbackTriggered = fb != null,
                            preStopDecodedSegments = fb?.preStopDecodedBeforeFallback ?: 0,
                            inFlightAtStopSegments = 0,
                            postStopDecodedSegments = 0,
                            totalSegments = 0,
                            wastedPreStopDecodedSegments = fb?.preStopDecodedBeforeFallback ?: 0,
                            maxQueuedChunks = fb?.maxQueuedChunks ?: 0,
                            maxQueuedBytes = fb?.maxQueuedBytes ?: 0,
                            preStopDecodeMs = fb?.preStopDecodeMs ?: 0L,
                            reconcileWaitMs = fb?.reconcileWaitMs,
                        ),
                    )
                }
                BenchmarkLogger.log(
                    context = context,
                    correlationId = correlationIdFor(token),
                    transcription = BenchmarkStage(
                        provider = ProviderKind.LOCAL.name,
                        model = localTranscriptionModelId(),
                        latencyMs = System.currentTimeMillis() - benchmarkStartMs,
                        success = false,
                        // #138: this catch already had the reason and sent it only to logcat,
                        // which rotates within hours while this file is the durable artifact.
                        error = sanitizeError(e.toString()),
                    ),
                )
                if (listener.allowsTranscriptRetention()) QualityLogger.log(
                    context = context,
                    correlationId = correlationIdFor(token),
                    transcription = QualityStage(
                        provider = ProviderKind.LOCAL.name,
                        model = localTranscriptionModelId(),
                    ),
                )
                if (onChainFailure != null) {
                    // Chain-candidate path (M5): the PCM is deliberately NOT deleted -- the walk
                    // owns its lifetime now (see kdoc above), so the next candidate can still
                    // upload it. advanceOrGiveUp hops to main, re-checks the guard, and either
                    // advances or deletes the audio and surfaces this error at chain exhaustion.
                    onChainFailure("Local error: ${e.message}")
                } else {
                    // Direct pure-local path (continueTranscription): no chain walk owns the PCM
                    // and nothing can retry without one, so delete it here and report honestly.
                    // Cloud fallback for this path is only wired at the "model not loaded yet"
                    // branch in continueTranscription -- a post-load failure this late is rare
                    // and re-recording is cheap.
                    // #408: keep the audio for an explicit retry instead (hand-off happens here,
                    // off the main thread, before anything deletes it).
                    val saved = retainFailedDictation(directRec ?: finishedDictation(file), token, JobFailure.TRANSCRIPTION_FAILED)
                    // #414: typed failure; reset() ignores a cancelled or superseded session.
                    reset(
                        if (saved) FinishedDictation.SAVED_STATUS else FinishedDictation.NOT_SAVED_STATUS,
                        token, lease, failure = DictationFailure(FailureReason.UNKNOWN, saved),
                    )
                }
            } finally {
                incrementalSession?.abort(IncrementalDecodeStatus.FALLBACK_CANCELLED)
                clearActiveIncrementalSession(incrementalSession)
                if (benchCaptureInstrumentationEnabled && localBenchStage != null) {
                    BenchmarkLogger.log(
                        context = context,
                        correlationId = correlationIdFor(token),
                        localBench = localBenchStage,
                    )
                }
            }
        }
    }

    /** The on-device transcription model currently selected via [TranscriptionActivity] (a
     *  separate model-picker system from [ProviderChainEntry.transcriptionModel] -- see that
     *  field's kdoc). Read straight from the same "model_name" preference key
     *  [ModelDownloader]/[TranscriptionActivity] use, so benchmark-log entries reflect the real
     *  active local model rather than guessing at a chain entry that doesn't apply to LOCAL. */
    private fun localTranscriptionModelId(): String = prefs().getString("model_name", "") ?: ""

    /** The user's personal vocabulary terms (#26/#114), read from the same "custom_vocabulary_terms"
     *  prefs key [BehaviorActivity] writes -- shared by both the cleanup-stage prompt interpolation
     *  below and the transcription-stage prompt biasing (OpenAI/Gemini) in [transcribeApi]. */
    private fun vocabularyTerms(): List<String> =
        VocabularyTerms.parse(prefs().getString("custom_vocabulary_terms", VocabularyTerms.DEFAULT_SERIALIZED))

    internal fun finalizeForDelivery(text: String, explicitTerminalPeriod: Boolean = false): String =
        if (explicitTerminalPeriod) text else ShortUtterancePunctuation.stripTrailingPeriod(text)

    /**
     * Freeze phrase rules and authored snippets before the host may wait on history. The scoped
     * variant is available only to the bound editor. Undo travels as the original transcript.
     */
    internal fun deliverFinalText(
        candidate: String,
        rawText: String?,
        paidFallbackGroup: CleanupStepGroup?,
        cleanupError: String?,
        feedbackDurationMs: Long,
        token: Int? = null,
        explicitTerminalPeriod: Boolean = false,
    ) {
        val text = finalizeForDelivery(candidate, explicitTerminalPeriod)
        val snippets = SnippetRuntimeSupport.activeSnippets(context)
        val mappings = try {
            CorrectionMemoryStore.forContext(context).all()
        } catch (_: java.io.IOException) {
            emptyList()
        }
        val globalText = CorrectionDelivery.apply(text, mappings, boundPackage = null, activeSnippets = snippets)
        val editorText: ((String) -> String)? = if (mappings.any { it.targetPackage != null }) {
            { pkg -> CorrectionDelivery.apply(text, mappings, boundPackage = pkg, activeSnippets = snippets) }
        } else {
            null
        }
        deliverMeasuredText(token, globalText, rawText, paidFallbackGroup, cleanupError, feedbackDurationMs, editorText)
    }

    private fun transcribeApi(
        file: File,
        token: Int,
        compressedFile: File? = null,
        lease: DictationSessionLease,
    ) {
        val chain = ProviderChainStore.load(context)
        val allowLocalFallback = DictationModeToggle.allowLocalFallback(context)
        val candidates = ProviderChainRuntime.transcriptionCandidates(chain, allowLocalFallback)
        // #408: at most one saved job per dictation, however many terminal callbacks fire.
        val rec = registerInFlight(token, finishedDictation(file))
        if (candidates.isEmpty()) {
            val saved = retainFailedDictation(rec, token, JobFailure.NO_PROVIDER, FailureReason.NO_PROVIDER, compressedFile)
            reset(
                FinishedDictation.statusFor(saved, FailureReason.NO_PROVIDER), token, lease,
                failure = DictationFailure(FailureReason.NO_PROVIDER, saved),
            )
            return
        }

        // M5: which compressed .m4a copy (if any) the walk still holds. A LOCAL candidate never
        // uploads, so its branch deletes the compressed copy and nulls this -- and now that LOCAL
        // can *fail through* to a later cloud candidate (see its branch below), that candidate
        // must see null (upload raw PCM) rather than a File pointing at deleted bytes. Only ever
        // written before a candidate runs and read after its completion posts back, so the
        // walk's existing thread handoffs (thread{}/handler.post) order every access.
        var remainingCompressedFile: File? = compressedFile
        // #414: most specific failure cause seen so far in this walk (main-thread access only).
        var chainReason: FailureReason? = null
        // Fixed redirect message from NetworkClients.redirectMessage (never contains provider text).
        var chainRedirectMessage: String? = null

        fun attempt(index: Int) {
            if (index >= candidates.size) {
                val saved = retainFailedDictation(rec, token, JobFailure.NO_PROVIDER, FailureReason.NO_PROVIDER, remainingCompressedFile)
                reset(
                    FinishedDictation.statusFor(saved, FailureReason.NO_PROVIDER), token, lease,
                    failure = DictationFailure(FailureReason.NO_PROVIDER, saved),
                )
                return
            }
            val entry = candidates[index]

            // A candidate failed to produce a transcript (unusable, HTTP error, timeout, or empty).
            // Fall through to the next configured candidate -- Gemini, or the on-device LOCAL floor
            // -- instead of losing the dictation. Only once every candidate is exhausted do we
            // delete the audio and reset with the last real error. The PCM file is kept alive
            // across the whole walk precisely so a later candidate can still use it (#H1). Runs on
            // whatever thread the failing candidate's callback used; hop to the main thread and
            // re-check the guard first so a cancel/watchdog reset stops the walk.
            fun advanceOrGiveUp(error: String?, reason: FailureReason? = null) {
                handler.post {
                    // #414: the most specific cause seen anywhere in the walk; a later generic
                    // failure (e.g. the on-device floor not being loaded) must not hide it.
                    if (reason != null && reason != FailureReason.UNKNOWN) {
                        chainReason = reason
                        chainRedirectMessage = if (reason == FailureReason.REDIRECT) {
                            NetworkClients.redirectCodeIn(error)?.let(NetworkClients::redirectMessage)
                        } else {
                            null
                        }
                    }
                    if (!guard.isCurrent(token)) {
                        // Cancelled or watchdog already reset the UI: nothing more to try. #408: an
                        // explicit cancel discards the PCM; a watchdog timeout saves it. The handoff
                        // copies a file, so it runs off the main thread.
                        val leftover = remainingCompressedFile
                        thread { retainFailedDictation(rec, token, JobFailure.TIMED_OUT, leftover) }
                        return@post
                    }
                    if (TranscriptionChain.hasNextCandidate(index, candidates.size)) {
                        Log.w(TAG, "Transcription candidate #$index (${entry.kind}) failed: ${error ?: "unusable"}; trying next candidate")
                        // M2 (2026-08-25 audit): the guard re-check above belongs on main, but
                        // attempt() itself must not run there -- a fallback candidate's request
                        // prep is real work (a GEMINI candidate readBytes()es the whole PCM, up
                        // to ~10MB, and base64s it to ~13MB inside GeminiTranscriberClient before
                        // OkHttp ever sees it). Mirrors the thread { continueTranscription(...) }
                        // hop resolveLateRecordingOnMain/startMaxDurationTranscription already
                        // use: attempt(0) already runs on that reader thread, so everything
                        // attempt() touches is exercised off-main today -- the thread{}/
                        // handler.post handoffs order every access to the walk's shared state
                        // (remainingCompressedFile, guard, candidates).
                        thread { attempt(index + 1) }
                    } else {
                        // #408: chain exhausted on an error (offline, timeout, rate limit, bad key,
                        // failed on-device fallback): hand the audio to Audio files BEFORE deleting
                        // anything, then say so only if that worked.
                        val leftover = remainingCompressedFile
                        val finalReason = chainReason ?: FailureReason.UNKNOWN
                        val redirectMsg = chainRedirectMessage.takeIf { finalReason == FailureReason.REDIRECT }
                        thread {
                            val saved = retainFailedDictation(rec, token, JobFailure.TRANSCRIPTION_FAILED, finalReason, leftover)
                            val statusMsg = if (redirectMsg != null) {
                                if (saved) FinishedDictation.savedWithReason(redirectMsg) else "Error: $redirectMsg"
                            } else {
                                FinishedDictation.statusFor(saved, finalReason)
                            }
                            reset(
                                statusMsg, token, lease,
                                failure = DictationFailure(finalReason, saved),
                            )
                        }
                    }
                }
            }

            // #280: like the direct path, a LOCAL candidate waits for an in-progress load of an
            // installed model rather than skipping it. attempt() runs off-main (see thread{}
            // handoffs below), so blocking here is safe.
            val localLoaded = if (entry.kind == ProviderKind.LOCAL) awaitLocalTranscriber() else transcriberSlot.get() != null
            val hasCredential = when (entry.kind) {
                ProviderKind.OPENAI -> ProviderCredentialStore.getOrLegacy(context, entry).isNotBlank()
                ProviderKind.GEMINI -> ProviderCredentialStore.getOrLegacy(context, entry).isNotBlank()
                else -> false
            }
            if (TranscriptionChain.precheck(entry.kind, hasCredential, localLoaded) == TranscriptionChain.Precheck.SKIP) {
                when (entry.kind) {
                    ProviderKind.LOCAL ->
                        // A LOCAL entry whose model hasn't loaded advances to the next candidate;
                        // only if it's the last one do we surface "still downloading" (#H1).
                        advanceOrGiveUp(localUnavailableMessage())
                    else -> {
                        Log.w(TAG, "Skipping transcription provider ${entry.kind}: not usable (no credential / not implemented)")
                        attempt(index + 1)
                    }
                }
                return
            }

            when (entry.kind) {
                ProviderKind.OPENAI -> {
                    val apiKey = ProviderCredentialStore.getOrLegacy(context, entry)
                    Log.i(TAG, "Cloud transcription via ProviderChain provider=${entry.kind} (OpenAI audio/transcriptions)")
                    val transcribeStartMs = System.currentTimeMillis()
                    // Honor the entry's base-URL override and TRANSCRIPTION model (#101/#102: a
                    // separate field from entry.model, which is the CLEANUP model -- OpenAI's
                    // chat-completions models like "gpt-5.4-mini" can never serve
                    // /v1/audio/transcriptions, which needs "gpt-transcribe").
                    // .ifBlank { null } (#104 audit finding): the current UI never persists a
                    // literal "" here, but without this guard a hand-edited SharedPreferences
                    // value or a future regression could send an empty-string model id straight
                    // to OpenAI instead of falling back to DEFAULT_MODEL -- matches the same
                    // guard already applied on the Gemini call site just below.
                    // #114 parts 1/2: bias transcription itself toward the user's vocabulary, not
                    // just the cleanup stage -- same terms already read below at the cleanup call
                    // site (see vocabularyTerms()).
                    // M5: capture the compressed copy this attempt actually uploads as a local
                    // (the #193 locals-capture pattern) -- remainingCompressedFile can be nulled
                    // by a LOCAL candidate, and this callback must report/delete what IT sent.
                    val uploadCompressedFile = remainingCompressedFile
                    val spokenLanguage = DictationLanguage.languageOrNull(context)
                    TranscriberClient.transcribe(
                        file, apiKey, inFlightCall,
                        baseUrl = entry.baseUrlOverride ?: PostProcessor.DEFAULT_BASE_URL,
                        model = entry.transcriptionModel?.ifBlank { null } ?: TranscriberClient.DEFAULT_MODEL,
                        vocabularyTerms = vocabularyTerms(),
                        compressedFile = uploadCompressedFile,
                        // #290: skip auto-detection when the user set their dictation language.
                        language = spokenLanguage,
                    ) { result ->
                        val roundTripMs = System.currentTimeMillis() - transcribeStartMs
                        Log.i(TAG, "OpenAI transcription HTTP round-trip took ${roundTripMs}ms")
                        val success = result.text != null && result.text.isNotBlank()
                        BenchmarkLogger.log(
                            context = context,
                            correlationId = correlationIdFor(token),
                            transcription = BenchmarkStage(
                                provider = entry.kind.name,
                                model = entry.transcriptionModel?.ifBlank { null } ?: TranscriberClient.DEFAULT_MODEL,
                                latencyMs = roundTripMs,
                                success = success,
                                compressedUpload = uploadCompressedFile != null,
                                // #138: a provider error envelope yields blank text, so this
                                // records success=false; without the reason a bad key, a rate
                                // limit and a timeout are indistinguishable after logcat rotates.
                                error = sanitizeError(result.error),
                            ),
                            rawTextLength = result.text?.length,
                        )
                        if (listener.allowsTranscriptRetention()) QualityLogger.log(
                            context = context,
                            correlationId = correlationIdFor(token),
                            transcription = QualityStage(
                                provider = entry.kind.name,
                                model = entry.transcriptionModel?.ifBlank { null } ?: TranscriberClient.DEFAULT_MODEL,
                            ),
                            rawText = result.text,
                        )
                        if (success) {
                            file.delete()
                            uploadCompressedFile?.delete()
                            handleTranscriptionResult(result.text, token, lease, spokenLanguage)
                        } else if (isNoSpeechTranscript(result.text, result.error)) {
                            // #306: an empty transcript is "no speech", not a provider failure --
                            // the next candidate would be handed the same silence.
                            file.delete()
                            uploadCompressedFile?.delete()
                            handleTranscriptionResult(null, token, lease)
                        } else {
                            advanceOrGiveUp(result.error ?: "empty transcript", result.reason)
                        }
                    }
                }
                ProviderKind.LOCAL -> {
                    Log.i(TAG, "Transcription via ProviderChain provider=${entry.kind}")
                    // The local transcriber reads raw PCM, never an upload (#109) -- but null the
                    // walk-level handle too (M5), so a cloud candidate reached via LOCAL's new
                    // fail-through below uploads the raw PCM instead of a deleted .m4a path.
                    remainingCompressedFile?.delete()
                    remainingCompressedFile = null
                    // M5: as a chain candidate, LOCAL's failure must behave like any cloud
                    // candidate's -- keep the PCM alive and walk on via advanceOrGiveUp (which
                    // deletes it at chain exhaustion) instead of transcribeLocal's direct-path
                    // delete-and-reset. See transcribeLocal's PCM-lifetime kdoc and
                    // TranscriptionChain.shouldDeletePcm.
                    transcribeLocal(file, token, lease, onChainFailure = { error -> advanceOrGiveUp(error) })
                }
                ProviderKind.GEMINI -> {
                    val apiKey = ProviderCredentialStore.getOrLegacy(context, entry)
                    val geminiModel = entry.transcriptionModel?.ifBlank { null } ?: GeminiTranscriberClient.DEFAULT_MODEL
                    val isInteractions = GeminiTranscriberClient.isInteractionsModel(geminiModel)
                    // Gemini's inline-audio path buffers the recording ~4x in memory, so gate it by
                    // size: above the threshold, fall through to the next candidate rather than risk
                    // an OOM stacked on the resident STT/cleanup models (M6). Interactions models
                    // (`gemini-transcribe-*`) stream a file upload via the Files API instead of
                    // base64-inlining in memory, so this inline-memory cap does not apply to them.
                    if (!isInteractions && !GeminiTranscriberClient.canInlineAudio(file.length())) {
                        Log.w(TAG, "Recording too large for Gemini inline audio (${file.length()} bytes); trying next candidate")
                        advanceOrGiveUp("Recording too large for Gemini transcription")
                    } else {
                        val pathLabel = if (isInteractions) "Gemini Interactions audio" else "Gemini generateContent audio"
                        Log.i(TAG, "Cloud transcription via ProviderChain provider=${entry.kind} ($pathLabel)")
                        val geminiStartMs = System.currentTimeMillis()
                        // M5: same locals-capture as the OpenAI branch above.
                        val uploadCompressedFile = remainingCompressedFile
                        val spokenLanguage = DictationLanguage.languageOrNull(context)
                        GeminiTranscriberClient.transcribe(
                            file, apiKey, geminiModel, inFlightCall,
                            vocabularyTerms = vocabularyTerms(),
                            compressedFile = uploadCompressedFile,
                            language = spokenLanguage,
                        ) { result ->
                            val success = result.text != null && result.text.isNotBlank()
                            BenchmarkLogger.log(
                                context = context,
                                correlationId = correlationIdFor(token),
                                transcription = BenchmarkStage(
                                    provider = entry.kind.name,
                                    model = geminiModel,
                                    latencyMs = System.currentTimeMillis() - geminiStartMs,
                                    success = success,
                                    compressedUpload = uploadCompressedFile != null,
                                    // #138: same as the OpenAI path -- Gemini reports failure as
                                    // an error envelope with blank text, not an exception.
                                    error = sanitizeError(result.error),
                                ),
                                rawTextLength = result.text?.length,
                            )
                            if (listener.allowsTranscriptRetention()) QualityLogger.log(
                                context = context,
                                correlationId = correlationIdFor(token),
                                transcription = QualityStage(
                                    provider = entry.kind.name,
                                    model = geminiModel,
                                ),
                                rawText = result.text,
                            )
                            if (success) {
                                file.delete()
                                uploadCompressedFile?.delete()
                                handleTranscriptionResult(result.text, token, lease, spokenLanguage)
                            } else if (isNoSpeechTranscript(result.text, result.error)) {
                                // #306: see the OpenAI branch above.
                                file.delete()
                                uploadCompressedFile?.delete()
                                handleTranscriptionResult(null, token, lease)
                            } else {
                                advanceOrGiveUp(result.error ?: "empty transcript", result.reason)
                            }
                        }
                    }
                }
                ProviderKind.ANTHROPIC, ProviderKind.OMNIROUTE -> attempt(index + 1) // filtered out by capability; defensive only
            }
        }

        attempt(0)
    }

    /**
     * On constrained devices, discard batch ASR before entering a waterfall that can load the
     * ~1 GB local cleanup model. The F-Droid Redmi Note 8T review measured their simultaneous
     * residency as a 1.58 GB VmRSS peak; serializing them turns that component of the peak into
     * max(ASR, cleanup). [TranscriberSlot.replace] can wait on a read-locked transcription, so
     * this is always dispatched off main. The lifecycle remains live (no shutdown/invalidation),
     * preserving its generation-gated initialization behavior for the recording-start reload.
     */
    private fun releaseBatchTranscriberBeforeLocalCleanupIfNeeded(
        localEligible: Boolean,
        afterRelease: () -> Unit,
    ) {
        if (!LocalCleanupPrewarmDecision.shouldReleaseBatchTranscriberBeforeCleanup(
                tier = deviceMemoryTier,
                cleanupUsesLocalLlm = localEligible,
            )
        ) {
            afterRelease()
            return
        }
        thread {
            transcriberSlot.replace(null)
            batchTranscriberReleasedForCleanup = true
            afterRelease()
        }
    }

    private fun perAppCleanupStyleKey(): String? =
        if (PerAppPersonaToggle.isEnabled(context)) {
            PerAppPersonaStore.personaKeyFor(context, listener.foregroundPackageName())
        } else {
            null
        }

    private fun selectedCleanupStyle(): Pair<String?, String> {
        val perAppKey = perAppCleanupStyleKey()
        val styleKey = perAppKey ?: prefs().getString("cleanup_style", null)
        val rawPrompt = if (perAppKey != null) {
            CleanupPersonas.promptForExplicitSelection(PersonaRegistry.resolve(context, perAppKey))
        } else {
            PostProcessor.effectiveSavedPrompt(prefs().getString("post_processing_prompt", null), styleKey)
        }
        return styleKey to rawPrompt
    }

    /** Test seam for a completed transcript; stale tokens never borrow a newer lease. */
    internal fun handleTranscriptionResult(text: String?, token: Int, spokenLanguage: String? = null) {
        val lease = sessionLease ?: return
        if (activeToken != token || !guard.isCurrent(token)) return
        handleTranscriptionResult(text, token, lease, spokenLanguage)
    }

    private fun handleTranscriptionResult(
        text: String?,
        token: Int,
        lease: DictationSessionLease,
        spokenLanguage: String? = null,
    ) {
        if (!guard.isCurrent(token) || sessionLease !== lease) return
        if (text.isNullOrBlank()) {
            handler.post {
                if (!guard.isCurrent(token)) return@post
                settleTiming(token, DeliveryOutcome.FAILED)
                reportFailure(BackgroundFailure.NO_SPEECH)
                resetToIdle(lease)
                listener.onUserMessage(NO_SPEECH_MESSAGE)
                if (!listener.showNoticeMessage(NO_SPEECH_MESSAGE)) showToast(NO_SPEECH_MESSAGE)
            }
            return
        }
        pipelineTiming.get(correlationIdFor(token))?.recognitionDone()

        val (styleKey, rawPrompt) = selectedCleanupStyle()
        val baseStyleIntent = PostProcessor.styleIntent(styleKey, rawPrompt)
        if (baseStyleIntent == CleanupStyleIntent.VERBATIM) {
            handler.post {
                if (!guard.isCurrent(token)) return@post
                val translationSkipped = listener.translationTarget() != null
                val reason = PostProcessor.VERBATIM_TRANSLATION_UNAVAILABLE.takeIf { translationSkipped }
                if (reason != null) toast("Not translated: ${CleanupFailureNotice.summarize(reason)}")
                Log.i(TAG, "Dictation processing profile=${CleanupProcessingProfile.VERBATIM_BYPASS}")
                deliverMeasuredText(token, text, rawText = null, paidFallbackGroup = null, cleanupError = reason, feedbackDurationMs = if (translationSkipped) 4000 else 2000)
                resetToIdle(lease)
            }
            return
        }

        // M3b (#192): a non-blank but content-free transcript (ASR hallucinations like "." or
        // "you"-length fragments) has nothing for a cleanup model to improve -- running the full
        // waterfall (network calls, LOCAL_LLM load) on it is pure waste. Inject it raw directly.
        if (isJunkTranscript(text)) {
            Log.i(TAG, "Transcript is content-free (len=${text.length}); skipping cleanup waterfall")
            handler.post {
                if (!guard.isCurrent(token)) return@post
                deliverFinalText(text, rawText = null, paidFallbackGroup = null, cleanupError = null, feedbackDurationMs = 2000, token = token)
                resetToIdle(lease)
            }
            return
        }

        val cleanupEnabled = PostProcessingToggle.shouldRunCleanup(PostProcessingToggle.isEnabled(context))
        val formattingAutoSelected = DictationLanguage.languageOrNull(context) == null
        // Dictation translation, keyboard and floating icon (see KeyboardTranslationRouting): done by the first cloud cleanup step
        // that has a key -- never by an on-device step, which ignores the prompt -- and when nothing
        // can translate the dictation goes in untranslated with the reason shown in the panel.
        val requestedTranslation = listener.translationTarget()
        val translationRoute = KeyboardTranslationRouting.route(
            target = requestedTranslation,
            effectiveChain = if (requestedTranslation == null) ProviderChain(emptyList()) else KeyboardTranslationReadiness.effectiveChain(context),
            consentMissing = requestedTranslation != null && KeyboardTranslationReadiness.consentMissing(context),
            hasCredential = { KeyboardTranslationReadiness.hasCredential(context, it) },
        )
        val translationConsentNoticeShown = translationRoute is KeyboardTranslationRouting.Route.Unavailable &&
            translationRoute.reason == KeyboardTranslationRouting.Reason.CONSENT_MISSING
        if (translationRoute is KeyboardTranslationRouting.Route.Unavailable) {
            if (!listener.onTranslationUnavailable(translationRoute.reason == KeyboardTranslationRouting.Reason.CONSENT_MISSING)) {
                toast(context.getString(KeyboardTranslationRouting.messageRes(translationRoute.reason)))
            }
        }
        val translation = translationRoute as? KeyboardTranslationRouting.Route.Cloud
        val usePostProcessing = cleanupEnabled || translation != null

        if (usePostProcessing) {
            // Phase 3 (#95): "Use cloud for Cleanup" toggle on the new unified Cloud screen --
            // applied here as a pure filter ahead of cleanup resolution so this call site is the
            // only place that needs to know about it; everything downstream (cleanupWaterfallFor,
            // shouldUseCleanupExecutor, processProviderChain) keeps operating on a plain
            // ProviderChain exactly as Phase 2 verified.
            // A translation runs on its own cloud-only chain (and its own cursor, since the shared
            // cursor's step index belongs to the full waterfall).
            // Non-translation cleanup also enforces the #23 on-device-speech consent gate at send
            // time via the shared helper so legacy installs without consent never hit cloud cleanup.
            val cleanupResolution = if (translation == null) {
                KeyboardTranslationReadiness.effectiveCleanupChain(context)
            } else {
                null
            }
            val providerChain = translation?.chain ?: cleanupResolution!!.chain
            val cloudSkippedForConsent = cleanupResolution?.cloudSkippedForConsent == true
            val showConsentSkippedNotice = {
                if (cloudSkippedForConsent && !translationConsentNoticeShown) {
                    val msg = context.getString(R.string.cleanup_skipped_consent_notice)
                    listener.onUserMessage(msg)
                    if (!listener.showNoticeMessage(msg)) showToast(msg)
                }
            }
            val cleanupWaterfall = translation?.waterfall ?: ProviderChainRuntime.cleanupWaterfallFor(providerChain)
            val activeCursor = if (translation != null) translationCursor else cleanupCursor

            // Reset the position-based waterfall cursor whenever the chain reshapes since the last
            // cleanup (add/remove/reorder/toggle in Settings), so a cached raw index can't resume at
            // a step that now occupies a different position -- which would skip newly-added free/
            // local steps and mis-attribute success to the wrong step (M3).
            val waterfallSignature = cleanupWaterfallSignature(cleanupWaterfall)
            if (translation != null) {
                if (waterfallSignature != lastTranslationWaterfallSignature) {
                    translationCursor.reset()
                    lastTranslationWaterfallSignature = waterfallSignature
                }
            } else if (waterfallSignature != lastCleanupWaterfallSignature) {
                cleanupCursor.reset()
                lastCleanupWaterfallSignature = waterfallSignature
            }

            // A zero-step provider chain means the user explicitly removed every executable cleanup
            // step: cleanup is disabled, so inject raw instead of falling back to any legacy store.
            if (cleanupWaterfall.steps.isEmpty()) {
                handler.post {
                    if (!guard.isCurrent(token)) return@post
                    deliverFinalText(text, rawText = null, paidFallbackGroup = null, cleanupError = null, feedbackDurationMs = 2000, token = token)
                    resetToIdle(lease)
                    showConsentSkippedNotice()
                }
                return
            }

            // A single-OpenAI chain has exactly one required credential and no other step to fall
            // through to, so a missing key is worth failing fast on here, before the executor makes
            // a network call it can only fail. Real multi-step chains resolve credentials inside
            // CleanupWaterfallExecutor and can fall through past an unconfigured cloud step to
            // another provider (including LOCAL). Note this is only a pre-flight check -- since
            // #105 every chain, this one included, is executed by CleanupWaterfallExecutor.
            // (A translation chain only holds steps that already have a key.)
            val cleanupCapableEntries = providerChain.capableEntriesFor(needsTranscription = false)
            if (translation == null && !ProviderChainRuntime.shouldUseCleanupExecutor(providerChain) &&
                cleanupCapableEntries.firstOrNull()?.let { ProviderCredentialStore.getOrLegacy(context, it) }.isNullOrBlank()) {
                handler.post {
                    if (!guard.isCurrent(token)) return@post
                    toast("Post-processing needs API key. Using raw text.")
                    deliverFinalText(text, rawText = null, paidFallbackGroup = null, cleanupError = null, feedbackDurationMs = 2000, token = token)
                    resetToIdle(lease)
                }
                return
            }

            val styleIntent = if (translation != null && requestedTranslation != null) {
                CleanupStyleIntent.TRANSLATION
            } else {
                baseStyleIntent
            }
            val vocabulary = vocabularyTerms()
            val prompt = if (translation != null && requestedTranslation != null) {
                // The keyboard asked for a translation: the language clause replaces the
                // keep-language rule below, and the fidelity guard is off for the call (see processProviderChain).
                KeyboardTranslationRouting.prompt(cleanupEnabled, rawPrompt, vocabulary, requestedTranslation)
            } else {
                // #290: keep cleanup in the transcript's language (see KEEP_LANGUAGE_CLAUSE).
                PostProcessor.withKeepLanguage(PostProcessor.interpolateVocabulary(rawPrompt, vocabulary))
            }

            if (!guard.isCurrent(token)) return
            handler.post { if (guard.isCurrent(token)) listener.onCleaningStarted() }
            Log.i(TAG, "Cleanup via ProviderChain entries=${providerChain.entries.map { it.kind }} executableSteps=${cleanupWaterfall.steps.map { it.group }}")
            val hasLocalRoute = cleanupWaterfall.usesLocalLlm()
            val localModel = if (hasLocalRoute &&
                LocalCleanupProvider.supportsStyleIntent(styleIntent, LocalCleanupProvider.RENDERED_SIMPLE_PROMPT)
            ) LocalCleanupProvider.selectedModel(context) else null
            val localPrompt = localModel?.let(LocalCleanupProvider::systemPromptFor)
                ?: LocalCleanupProvider.RENDERED_SIMPLE_PROMPT
            val localEligible = localModel != null && LocalCleanupProvider.supportsStyleIntent(styleIntent, localPrompt)
            pipelineTiming.get(correlationIdFor(token))?.cleanupStarted()
            releaseBatchTranscriberBeforeLocalCleanupIfNeeded(localEligible) {
                PostProcessor.processProviderChain(
                    text = text,
                    prompt = prompt,
                    chain = providerChain,
                    cursor = activeCursor,
                    cancelHolder = inFlightCall,
                    credentialLookup = { kind -> ProviderCredentialStore.getLegacyByKind(context, kind) },
                    entryCredentialLookup = { entryId -> ProviderCredentialStore.get(context, entryId) },
                    localModelPath = { localModel?.let { ModelDownloader.localCleanupModelFile(context, it)?.absolutePath } },
                    localPrompt = localPrompt,
                    // #182 option 2: local cleanup applies the same terms as a deterministic
                    // post-pass over its output instead of in its prompt (which broke LFM2.5).
                    localVocabulary = vocabulary,
                    temperatureCacheContext = context.applicationContext,
                    benchmarkContext = context.takeIf { listener.allowsTranscriptRetention() },
                    benchmarkCorrelationId = correlationIdFor(token),
                    // Translated output shares no words with the transcript, so the wording guard
                    // would reject every translation.
                    fidelityGuard = translation == null && PostProcessor.preservesWording(prompt),
                    styleIntent = styleIntent,
                    // Interactive dictation formats once at delivery, where even an unavailable
                    // translation request is known. Other callers keep the executor's legacy pass.
                    spokenLanguage = null,
                ) { result ->
                    pipelineTiming.get(correlationIdFor(token))?.cleanupDone()
                    handler.post {
                        if (!guard.isCurrent(token)) return@post // cancelled or watchdog already reset the UI
                        if (result.text != null && result.text.isNotBlank()) {
                            val processing = result.processing
                            val servingGroup = processing?.stepGroup
                            val servingStep = processing?.stepIndex?.let(cleanupWaterfall.steps::getOrNull)
                            if (servingStep != null && servingStep.group == servingGroup) {
                                CleanupStepStatusStore.record(context, servingStep, CleanupStepHealth.SUCCESS)
                            }
                            val paidFallbackGroup = servingGroup?.takeIf { it.isPaidFallback() }
                            Log.i(TAG, "Dictation cleanup profile=${processing?.profile} group=$servingGroup partial=${processing?.partial}")
                            // #248: Snippets expand AFTER cleanup and AFTER vocabulary correction
                            // (VocabularyPostCorrector already ran inside processProviderChain's
                            // LOCAL step), on the text actually about to be delivered -- never on
                            // rawText, which exists only as the "tap to undo cleanup" raw transcript
                            // and must stay the literal, unexpanded ASR output.
                            val formatting = SpokenFormattingDelivery.apply(
                                text, result, styleIntent, spokenLanguage, formattingAutoSelected, requestedTranslation,
                            )
                            deliverFinalText(
                                formatting?.text ?: result.text,
                                rawText = text,
                                paidFallbackGroup = paidFallbackGroup,
                                cleanupError = null,
                                feedbackDurationMs = 2000,
                                token = token,
                                explicitTerminalPeriod = formatting?.explicitTerminalPeriod ?: result.explicitTerminalPeriod,
                            )
                        } else if (result.isStyleUnavailable) {
                            val reason = PostProcessor.STYLE_UNAVAILABLE
                            Log.w(TAG, "Cleanup style unavailable, injecting raw text: $reason")
                            deliverMeasuredText(token, text, rawText = null, paidFallbackGroup = null, cleanupError = reason, feedbackDurationMs = 4000)
                        } else {
                            // Log + surface the real failure reason (bad/missing key, HTTP status,
                            // network error, etc.) instead of a generic "cleanup failed" that gives
                            // the user and any future debugging nothing to go on (#98, Trevor hit
                            // this directly: OpenAI key rejected/failed with zero visible reason).
                            // result.error already carries this from PostProcessor.Result/
                            // CleanupStepOutcome -- it was just being discarded here.
                            val reason = result.error?.takeIf { it.isNotBlank() } ?: "unknown error"
                            Log.w(TAG, "Cleanup failed, injecting raw text: $reason")
                            // #175: pass the raw error, not a finished message -- the host's
                            // injectText() builds the user-facing notice once the injection method is
                            // known, so it can state the truth about the clipboard and keep executor
                            // diagnostics (nested prefixes, provider error bodies) out of a floating
                            // overlay.
                            // With a local step, the fallback has spoken numbers as digits. When that
                            // changed anything, pass the spoken transcript as rawText so the user can
                            // undo the conversion the same way they undo a cleanup.
                            val fallback = if (localEligible) {
                                CleanupWaterfallExecutor.failureFallbackText(cleanupWaterfall, text)
                            } else {
                                text
                            }
                            if (hasLocalRoute && !localEligible) {
                                deliverMeasuredText(token, text, rawText = null, paidFallbackGroup = null, cleanupError = reason, feedbackDurationMs = 4000)
                            } else {
                                deliverFinalText(fallback, rawText = text.takeIf { fallback != text }, paidFallbackGroup = null, cleanupError = reason, feedbackDurationMs = 4000, token = token)
                            }
                        }
                        resetToIdle(lease)
                        showConsentSkippedNotice()
                    }
                }
            }

        } else {
            handler.post {
                if (!guard.isCurrent(token)) return@post
                deliverFinalText(text, rawText = null, paidFallbackGroup = null, cleanupError = null, feedbackDurationMs = 2000, token = token)
                resetToIdle(lease)
            }
        }
    }

    /** Safe to call from any thread; both token and lease bind the reset to its originating session. */
    private fun reset(
        msg: String, token: Int, expectedLease: DictationSessionLease, failure: DictationFailure? = null,
    ) {
        if (!guard.isCurrent(token) || sessionLease !== expectedLease) return
        // #414: for a typed failure the toast waits until the host has had a chance to show the
        // same text inline, so there is exactly one of the two.
        // No-speech is a neutral notice: the host may show it inline after the idle reset
        // (below); otherwise it is toasted there. Everything else keeps its toast.
        val notice = failure == null && msg == NO_SPEECH_MESSAGE
        if (notice || failure != null) handler.post { listener.onUserMessage(msg) } else toast(msg)
        handler.post {
            if (!guard.isCurrent(token) || sessionLease !== expectedLease) {
                if (notice) showToast(msg) // superseded: keep the old always-toast behavior
                return@post
            }
            settleTiming(token, if (failure?.reason == FailureReason.TIMEOUT) DeliveryOutcome.TIMEOUT else DeliveryOutcome.FAILED)
            reportFailure(if (msg == NO_SPEECH_MESSAGE) BackgroundFailure.NO_SPEECH else BackgroundFailure.FAILED)
            resetToIdle(expectedLease)
            // #414: same main-thread block as the validated reset, so a newer recording cannot
            // have started in between; the host's error state then overlays the idle it just got.
            if (failure != null) {
                listener.onDictationFailed(failure)
                if (!listener.showFailureMessage(msg)) showToast(msg)
            } else if (notice && !listener.showNoticeMessage(msg)) {
                showToast(msg)
            }
        }
    }

    /** Tokenless recorder-error reset, still compare-bound to the exact recording lease. */
    private fun resetRecordingError(msg: String, expectedLease: DictationSessionLease) {
        if (sessionLease !== expectedLease) return
        // Typed like reset(): the toast waits until the host has had a chance to show it inline.
        handler.post { listener.onUserMessage(msg) }
        handler.post {
            if (sessionLease !== expectedLease) {
                showToast(msg) // superseded: keep the old always-toast behavior
                return@post
            }
            settleTiming(activeToken, DeliveryOutcome.FAILED)
            reportFailure(BackgroundFailure.FAILED)
            resetToIdle(expectedLease)
            listener.onDictationFailed(DictationFailure(FailureReason.UNKNOWN, saved = false))
            if (!listener.showFailureMessage(msg)) showToast(msg)
        }
    }

    // --- Streaming preview (#29) ---

    /**
     * Runs on [RecordingEngine]'s reader thread (see [RecordingEngine.start]'s `onChunk`): converts
     * the raw PCM chunk and feeds it to the streaming recognizer, then hops to the main thread only
     * if there's a new hypothesis to potentially show. Decoding happens on every chunk regardless of
     * whether the result ends up injected — the host's `maybeInjectPartial` is what throttles actual
     * UI/field updates, not this.
     */
    private fun handleStreamingChunk(buf: ByteArray, len: Int) {
        val samples = PcmFileBuffer.bytesToFloatArray(buf, len)
        val text = streamingTranscriberSlot.use { transcriberHooks.acceptStreamingChunk(it, samples, SAMPLE_RATE) } ?: return
        handler.post { listener.onStreamingPartial(text) }
    }

    // --- Host lifecycle hooks ---

    /**
     * Terminal teardown for the host's onDestroy, running the runtime-owned pieces of the
     * pre-extraction `WhisperAccessibilityService.onDestroy` in their exact original order (the
     * host interleaves its own pieces around this call -- see the service's onDestroy).
     */
    /** Synchronous invalidation phase: no waits, and every late callback fails closed immediately. */
    fun beginShutdown() {
        synchronized(this) {
            if (shuttingDown) return
            shuttingDown = true
            transcriberLifecycle.beginShutdown()
            streamingTranscriberLifecycle.beginShutdown()
        }
        prefs().unregisterOnSharedPreferenceChangeListener(batchPolicyPrefsListener)
        cancelIdleUnload()
        haptics.reset()
        activeIncrementalSession?.abort(IncrementalDecodeStatus.FALLBACK_CANCELLED)
        activeIncrementalSession = null
        val lease = sessionLease
        if (recordingEngine != null) shutdownLeaseAwaitingReader = lease
        cancelCloudLiveAttempt()
        inFlightCall.cancel()
        stateMachine.reset()
        cancelWatchdog()
        guard.cancel()
        settleTiming(activeToken, DeliveryOutcome.CANCELLED)
        activeToken = 0
        endBackgroundHold()
    }

    /** Compatibility path for the accessibility host; IME uses the split async path below. */
    fun shutdown() {
        beginShutdown()
        finishShutdown()
    }

    /** Blocking audio/native teardown phase. Never invoke this directly from an IME callback. */
    private fun finishShutdown() {
        val lease = sessionLease
        val engine = recordingEngine
        if (engine != null) shutdownLeaseAwaitingReader = lease
        // Cancel transcription work before waiting for capture teardown. If the reader times out,
        // its eventual callback can now release ownership knowing both terminal conditions hold.
        inFlightCall.cancel()
        var readerTeardownCompleted = engine == null
        try {
            // If a recording is in progress, force the reader thread off RECORDING/TRANSCRIBING so
            // it tears down the AudioRecord and discards buffered PCM instead of leaking the mic or
            // silently continuing to record after the service appears off. reset() runs
            // unconditionally (H2): even if recordingEngine reads null here, a late old-session
            // handoff could have raced our read of it while a reader is still live, so we must always
            // walk the shared state machine out of RECORDING/TRANSCRIBING.
            stateMachine.reset()
            readerTeardownCompleted = engine?.awaitTeardown() ?: true
            recordingEngine = null
            // Belt-and-suspenders alongside the release already wired into startRecording's onFinished
            // (#108): awaitTeardown above blocks until the reader thread's onFinished has run, so this
            // is normally already null, but a stray VAD session must never survive service teardown.
            silenceAutoStopSession?.release()
            silenceAutoStopSession = null
            // Belt-and-suspenders alongside the release already wired into startRecording's onFinished
            // (#109): awaitTeardown above blocks until the reader thread's onFinished has run, so this
            // is normally already null, but a stray encoder session must never survive service teardown
            // and leave a partial .m4a temp file behind.
            aacEncoderSession?.release()
            aacEncoderSession = null
            activeIncrementalSession?.abort(IncrementalDecodeStatus.FALLBACK_CANCELLED)
            activeIncrementalSession = null
            incrementalWorker.shutdown()
            cancelWatchdog()
            guard.cancel()
        } finally {
            // A timed-out reader keeps the lease until its onFinished callback confirms AudioRecord
            // teardown. Otherwise release now; active capture never migrates to another destination.
            if (readerTeardownCompleted) {
                if (shutdownLeaseAwaitingReader === lease) shutdownLeaseAwaitingReader = null
                releaseSessionLease(lease)
            }
        }
        // M6 belt-and-suspenders: service teardown is terminal for any in-flight dictation, and
        // resetToIdle may never run for it. isHeld-guarded, so a no-dictation destroy is a no-op.
        releaseTranscriptionWakeLock()
        // The cancel above makes any in-flight local completion abort at its next piece check
        // (#83), so the holder's daemon thread can close the cached ~1 GB cleanup model promptly
        // without this main-thread teardown waiting on it (#74).
        LocalCleanupModelHolder.releaseAsync()
        teardownStreamingPreview()
    }

    /** Blocking IME teardown stage; callers must serialize it off main before any new model load. */
    internal fun finishShutdownAndReleaseTranscribers() {
        finishShutdown()
        transcriberLifecycle.releaseInstalled()
        streamingTranscriberLifecycle.releaseInstalled()
    }

    /** IME teardown compatibility helper for non-serialized hosts. */
    fun finishShutdownAsync() {
        thread { finishShutdownAndReleaseTranscribers() }
    }

    /**
     * Releases the native transcriber recognizers (M7) at host teardown: like onTrimMemory,
     * replace(null) can block on an in-flight transcription, so it runs off the main thread.
     * Without this, a service destroy/recreate in the same process (accessibility toggle off/on)
     * leaves the old instance's recognizers (batch model up to 465MB) resident alongside the new
     * ones until process death. Called by the host's onDestroy after it has flushed its pending
     * streaming handoff -- the same position the `thread { ... replace(null) ... }` block held in
     * the pre-extraction onDestroy.
     */
    fun releaseTranscribersAsync() {
        transcriberLifecycle.beginShutdown()
        streamingTranscriberLifecycle.beginShutdown()
        thread {
            transcriberLifecycle.releaseInstalled()
            streamingTranscriberLifecycle.releaseInstalled()
        }
    }

    private fun prefs() = context.getSharedPreferences("ramblr", Context.MODE_PRIVATE)

    private fun toast(msg: String) {
        handler.post {
            listener.onUserMessage(msg)
            showToast(msg)
        }
    }

    private fun showToast(msg: String) = Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()
}
