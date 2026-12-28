package com.trevornk.ramblr

import android.view.inputmethod.EditorInfo
import java.util.concurrent.atomic.AtomicBoolean

/** Small, Android-free policy layer around the IME host so destination safety is deterministic. */
internal enum class ImeUiState { IDLE, RECORDING, TRANSCRIBING, CLEANING, ERROR, SECURE_FIELD }

internal enum class ImeLifecycleLoss { HIDDEN, INPUT_FINISHED, DESTROYED }

internal data class ImeEditorIdentity(
    val packageName: String?,
    val fieldId: Int,
    val inputType: Int,
    val imeOptions: Int = 0,
    val privateImeOptions: String? = null,
)

internal data class ImeEditorPolicy(
    val allowsDictation: Boolean,
    val allowsRetention: Boolean,
)

/** Password/PIN fields are never recorded; no-learning fields still dictate but retain no text. */
internal fun imeEditorPolicy(inputType: Int, imeOptions: Int): ImeEditorPolicy {
    val password = isPasswordInputType(inputType)
    val noLearning = imeOptions and EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING != 0
    return ImeEditorPolicy(allowsDictation = !password, allowsRetention = !password && !noLearning)
}

internal interface ImeRuntimeControl {
    fun onTap()
    /** Synchronous token/session invalidation; must never wait for native/audio teardown. */
    fun invalidate()
    /** Potentially blocking reader/native teardown, always launched off the IME main thread. */
    fun teardownAsync()
}

internal enum class ImeCommitResult { SUCCESS, STALE, REJECTED, DUPLICATE }

internal class ImeDestinationTicket internal constructor(
    internal val id: Long,
    internal val generation: Long,
    internal val identity: ImeEditorIdentity,
    internal val connection: Any,
) {
    private val consumed = AtomicBoolean(false)
    internal fun consume(): Boolean = consumed.compareAndSet(false, true)
}

/**
 * Binds one dictation to the exact editor generation, editor metadata, and InputConnection object
 * that existed when recording began. Each bind returns an immutable ticket, so asynchronous
 * persistence completion can only consume its own destination and never a newer dictation's.
 */
internal class ImeDestinationGuard {
    private data class Editor(val generation: Long, val identity: ImeEditorIdentity, val connection: Any)

    private var current: Editor? = null
    private var latestTicket: ImeDestinationTicket? = null
    private var nextTicketId = 0L

    fun editorChanged(generation: Long, identity: ImeEditorIdentity, connection: Any?) {
        current = connection?.let { Editor(generation, identity, it) }
    }

    fun bindDictation(): ImeDestinationTicket? {
        val editor = current ?: return null
        return ImeDestinationTicket(
            id = ++nextTicketId,
            generation = editor.generation,
            identity = editor.identity,
            connection = editor.connection,
        ).also { latestTicket = it }
    }

    fun invalidate() {
        current = null
        latestTicket = null
    }

    /** Non-consuming: is [ticket]'s editor still the bound one? Same test [commitIfCurrent] applies,
     *  without spending the ticket. Null/unbound is "not current". (#284) */
    fun isCurrent(ticket: ImeDestinationTicket?): Boolean {
        val bound = ticket ?: return false
        val now = current ?: return false
        return now.generation == bound.generation && now.identity == bound.identity &&
            now.connection === bound.connection
    }

    /** One fail-closed delivery attempt. False/throw are terminal and never redirected or retried. */
    fun commitIfCurrent(
        ticket: ImeDestinationTicket?,
        text: String,
        commit: (Any, String) -> Boolean,
    ): ImeCommitResult {
        val bound = ticket ?: return ImeCommitResult.STALE
        if (!bound.consume()) return ImeCommitResult.DUPLICATE
        val now = current ?: return ImeCommitResult.STALE
        if (now.generation != bound.generation || now.identity != bound.identity ||
            now.connection !== bound.connection
        ) return ImeCommitResult.STALE
        return try {
            if (commit(bound.connection, text)) ImeCommitResult.SUCCESS else ImeCommitResult.REJECTED
        } catch (_: Exception) {
            ImeCommitResult.REJECTED
        }
    }

    /** Compatibility helper for direct guard tests and non-async callers. */
    fun commitIfCurrent(
        generation: Long,
        identity: ImeEditorIdentity,
        connection: Any?,
        text: String,
        commit: (String) -> Boolean,
    ): ImeCommitResult {
        val ticket = latestTicket
        if (ticket == null || connection == null || ticket.generation != generation ||
            ticket.identity != identity || ticket.connection !== connection
        ) return ImeCommitResult.STALE
        val result = commitIfCurrent(ticket, text) { _, value -> commit(value) }
        return if (result == ImeCommitResult.DUPLICATE) ImeCommitResult.STALE else result
    }
}

/** Runtime listener + lifecycle adapter used by RamblrImeService. */
internal class ImePanelController(
    private val runtime: ImeRuntimeControl,
    private val renderState: (ImeUiState) -> Unit,
    private val destination: ImeDestinationGuard = ImeDestinationGuard(),
    private val editorSnapshot: (() -> Triple<Long, ImeEditorIdentity, Any?>)? = null,
    private val commitText: ((Any, String) -> Boolean)? = null,
    private val renderPartial: (String) -> Unit = {},
    private val userMessage: (String) -> Unit = {},
    private val recordHistory: (DictationHistoryEntry) -> Boolean = { false },
    private val nowMs: () -> Long = System::currentTimeMillis,
    private val runHistoryWrite: (() -> Unit) -> Unit = { it() },
    private val postToMain: (() -> Unit) -> Unit = { it() },
    // #256: the IME is a distinct OS registration from the accessibility service (a separate
    // invocation surface entirely -- see the issue's own "open questions" section), so it needs
    // its own exclusion read rather than inheriting WhisperAccessibilityService's. Checked against
    // the editor's package identity (the field this dictation is actually bound to), which the IME
    // already has for free via [ImeEditorIdentity] -- no accessibility-tree read, no new
    // permission, no polling: an editor package is only ever known because the OS handed it to
    // this IME's own onStartInput/onStartInputView.
    private val isPackageExcluded: (String?) -> Boolean = { false },
    /** Whether a dictation is currently RECORDING, so [onMicTap] can block only a NEW start
     *  (mirrors [ExclusionGating.shouldBlockNewRecording]) and never the stop tap of one already
     *  in flight. */
    private val isRecording: () -> Boolean = { false },
    /** #284: where a finished dictation goes when its editor is gone (clipboard + notification),
     *  and where a failed one reports. Null in tests that don't exercise it: the fallback is then
     *  exactly the pre-#284 "history + in-panel message". */
    private val backgroundSink: BackgroundResultSink? = null,
    /** #312: fired on the main thread once a delivered dictation's guarded commit attempt has run
     *  (success, stale, rejected or abandoned), so the keyboard can re-enable keys it held back
     *  while [isCommitPending]. */
    private val onCommitSettled: () -> Unit = {},
    /** The keyboard's translate target (English language name), or null for "keep the language
     *  spoken". Read once when a dictation starts, so a change applies to the NEXT dictation. */
    private val translationLanguage: () -> String? = { null },
    /** Mic loudness 0..1 while recording, for the panel's level animation. Null for no animation;
     *  the runtime then does not measure loudness at all. */
    private val renderLevel: ((Float) -> Unit)? = null,
    /** In-panel text for a dictation that asked for a translation and still failed cleanup, so the
     *  generic "cleanup failed" notice does not hide that it was the translation. Shown only when
     *  nothing more specific was reported for the dictation. */
    private val translationFailedMessage: String = "Translation failed — inserted untranslated text",
    private val commitOwnedText: ((Any, String, OwnedDeliveryAttempt) -> Boolean)? = null,
) {
    private var active = true
    private var deliveryTerminal = false
    private var deliveryTicket: ImeDestinationTicket? = null
    // Only a continuously current, eligible ticket may use app-scoped rules at commit.
    private var scopedCorrectionTicket: ImeDestinationTicket? = null
    private var ownedEditor: OwnedEditorBinding? = null
    private val pendingTimings = mutableSetOf<PipelineMeasurement>()
    private var latestUiTicket: ImeDestinationTicket? = null
    @Volatile private var cachedPackageName: String? = null
    @Volatile private var editorPolicy = ImeEditorPolicy(allowsDictation = true, allowsRetention = true)
    @Volatile private var sessionAllowsRetention = true
    @Volatile private var commitPending = false
    @Volatile private var dictationTranslation: String? = null
    /** The runtime's last message ("Error: ...", "No speech detected", ...). Its teardown repaints
     *  IDLE right after posting one, which used to overwrite the text before it could be read, so
     *  every idle repaint shows it again until the next recording starts. */
    private var lastMessage: String? = null
    private var lastIdentity: ImeEditorIdentity? = null

    /** A message that must outlive the idle repaint the runtime sends right after it. */
    private fun notice(message: String) {
        lastMessage = message
        userMessage(message)
    }

    /**
     * True from the moment a finished dictation is handed to [listener]'s `deliverText` until its
     * guarded, exactly-once commit attempt has run. The UI reports IDLE inside this window (the
     * durable history write is async and the commit hops back to main), so the keyboard's
     * submit-capable Enter key consults this rather than the rendered state alone (#312).
     */
    fun isCommitPending(): Boolean = commitPending

    val listener: RuntimeListener = object : RuntimeListener {
        override fun onRecordingStartRequested() {
            lastMessage = null
            scopedCorrectionTicket = null
            if (!active || !editorPolicy.allowsDictation) return
            dictationTranslation = translationLanguage()
            editorSnapshot?.invoke()?.let { (generation, identity, connection) ->
                onEditorChanged(generation, identity, connection)
            }
            deliveryTicket = destination.bindDictation()
            ownedEditor = OwnedDelivery.bind()?.takeIf { matchesOwned(it, deliveryTicket) }
            scopedCorrectionTicket = deliveryTicket?.takeIf { ticket ->
                val pkg = ticket.identity.packageName
                editorPolicy.allowsRetention && !pkg.isNullOrBlank() && !isPackageExcluded(pkg)
            }
            latestUiTicket = deliveryTicket
            deliveryTerminal = false
            sessionAllowsRetention = editorPolicy.allowsRetention
            renderPartial("")
        }

        override fun onRecordingStartFailed() {
            scopedCorrectionTicket = null
        }
        override fun onRecordingStarted() { if (active) renderState(ImeUiState.RECORDING) }
        override fun onEnterTranscribingUi() { if (active) renderState(ImeUiState.TRANSCRIBING) }
        override fun onCleaningStarted() { if (active) renderState(ImeUiState.CLEANING) }
        override fun onIdleUi() {
            if (!commitPending) scopedCorrectionTicket = null
            if (!active) return
            renderState(ImeUiState.IDLE)
            lastMessage?.let(userMessage)
        }
        override fun onStreamingTeardown() = Unit
        override fun onStreamingPartial(text: String) { if (active) renderPartial(text) }
        override fun onCloudLiveInterim(text: String) {
            if (active && deliveryTicket != null && latestUiTicket === deliveryTicket) renderPartial(text)
        }
        override fun onUserMessage(message: String) {
            if (!active) return
            renderState(ImeUiState.ERROR)
            notice(message)
        }

        override fun deliveryRoute() = DeliveryRoute.IME

        override fun deliverText(
            text: String,
            rawText: String?,
            paidFallbackGroup: CleanupStepGroup?,
            cleanupError: String?,
            feedbackDurationMs: Long,
        ) = deliverMeasuredText(text, rawText, paidFallbackGroup, cleanupError, feedbackDurationMs, null)

        override fun deliverMeasuredText(
            text: String,
            rawText: String?,
            paidFallbackGroup: CleanupStepGroup?,
            cleanupError: String?,
            feedbackDurationMs: Long,
            timing: PipelineMeasurement?,
            editorText: ((String) -> String)?,
        ) {
            if (!active || deliveryTerminal) {
                timing?.settle(DeliveryOutcome.CANCELLED)
                return
            }
            deliveryTerminal = true
            val ticket = deliveryTicket
            val binding = ownedEditor
            val retention = sessionAllowsRetention
            // A failed cleanup whose fallback converted numbers did not insert the raw transcript.
            val numbersConverted = cleanupError != null && rawText != null && rawText != text
            // History is saved before the guarded commit and is independently copyable.
            val entry = DictationHistoryEntry(
                timestamp = nowMs(),
                rawText = rawText ?: text,
                cleanedText = text.takeIf { rawText != null },
                paidFallbackGroup = paidFallbackGroup,
            )
            // #256: suppress the commit into an excluded editor. History still records what was
            // said (a local record, not a write into the excluded app -- same rationale as the
            // accessibility-service path, which records before its own exclusion return), but the
            // commit itself never reaches the field. Retention policy still wins: a no-retention
            // editor is never written to history, excluded or not.
            if (isPackageExcluded(cachedPackageName)) {
                timing?.settle(DeliveryOutcome.CANCELLED)
                val ownsUi = latestUiTicket === ticket
                if (ownsUi) latestUiTicket = null
                if (ownsUi && active) {
                    renderState(ImeUiState.IDLE)
                    notice("Ramblr is excluded in this app — nothing inserted")
                }
                // #284: when the user has since left that editor an in-panel message nobody sees
                // isn't enough. Nothing is copied (excluded); the notice states what was saved.
                fun noticeIfGone(historySaved: Boolean) {
                    if (!destination.isCurrent(ticket)) {
                        backgroundSink?.deliverTargetGone(
                            text, historySaved = historySaved, cleanupFailed = cleanupError != null,
                            excluded = true, numbersConverted = numbersConverted,
                        )
                    }
                }
                if (sessionAllowsRetention) {
                    val accepted = runCatching {
                        runHistoryWrite {
                            val saved = runCatching { recordHistory(entry) }.getOrDefault(false)
                            postToMain { if (active) noticeIfGone(saved) }
                        }
                    }.isSuccess
                    if (!accepted) noticeIfGone(false)
                } else {
                    noticeIfGone(false)
                }
                return
            }

            // File read/parse/rewrite is unbounded and must never run on the IME main thread. The
            // immutable ticket is revalidated only after the durable write returns to main.
            commitPending = true
            if (timing != null) pendingTimings.add(timing)
            if (sessionAllowsRetention) {
                val accepted = runCatching {
                    runHistoryWrite {
                        val historySaved = runCatching { recordHistory(entry) }.getOrDefault(false)
                        postToMain {
                            completeDelivery(ticket, text, cleanupError, historySaved, retention, numbersConverted, timing, binding, editorText = editorText)
                        }
                    }
                }.isSuccess
                if (!accepted) {
                    completeDelivery(ticket, text, cleanupError, historySaved = false, retention, numbersConverted, timing, binding, editorText = editorText)
                }
            } else {
                completeDelivery(ticket, text, cleanupError, historySaved = false, retention, numbersConverted, timing, binding, editorText = editorText)
            }
        }

        override fun foregroundPackageName(): String? = cachedPackageName
        override fun allowsTranscriptRetention(): Boolean = sessionAllowsRetention
        override fun translationTarget(): String? = dictationTranslation
        override fun wantsAudioLevel(): Boolean = renderLevel != null
        override fun onAudioLevel(level: Float) { if (active) renderLevel?.invoke(level) }

        // #284: only a notification when the editor this dictation was for is gone; while it is
        // still bound the runtime's own toast + the panel's ERROR state already say everything.
        override fun onDictationFailed(failure: BackgroundFailure) {
            if (!active) return
            // No ticket means nothing was ever bound for this dictation: nothing to report on.
            if (deliveryTicket == null || !shouldNotifyBackgroundFailure(destination.isCurrent(deliveryTicket))) return
            backgroundSink?.failed(failure)
        }
    }

    private fun matchesOwned(binding: OwnedEditorBinding, ticket: ImeDestinationTicket?): Boolean =
        ticket != null && binding.matches(ticket.identity)

    fun replayOwnedDelivery(binding: OwnedEditorBinding, text: String, timing: PipelineMeasurement): Boolean {
        if (!active || commitPending || !editorPolicy.allowsDictation || isPackageExcluded(cachedPackageName)) return false
        val ticket = destination.bindDictation() ?: return false
        if (!matchesOwned(binding, ticket)) return false
        completeDelivery(ticket, text, null, false, false, false, timing, binding, replay = true)
        return true
    }

    private fun completeDelivery(
        ticket: ImeDestinationTicket?,
        text: String,
        cleanupError: String?,
        historySaved: Boolean,
        retentionAllowed: Boolean,
        numbersConverted: Boolean,
        timing: PipelineMeasurement?,
        binding: OwnedEditorBinding?,
        replay: Boolean = false,
        editorText: ((String) -> String)? = null,
    ) {
        try {
            completeDeliveryGuarded(ticket, text, cleanupError, historySaved, retentionAllowed, numbersConverted, timing, binding, replay, editorText)
        } catch (failure: Exception) {
            timing?.settle(DeliveryOutcome.FAILED)
            throw failure
        } finally {
            if (timing != null) pendingTimings.remove(timing)
            if (scopedCorrectionTicket === ticket) scopedCorrectionTicket = null
            commitPending = false
            onCommitSettled()
        }
    }

    private fun completeDeliveryGuarded(
        ticket: ImeDestinationTicket?,
        text: String,
        cleanupError: String?,
        historySaved: Boolean,
        retentionAllowed: Boolean,
        numbersConverted: Boolean,
        timing: PipelineMeasurement?,
        binding: OwnedEditorBinding?,
        replay: Boolean,
        editorText: ((String) -> String)?,
    ) {
        if (!active || (replay && (binding == null || !matchesOwned(binding, ticket)))) {
            timing?.settle(DeliveryOutcome.CANCELLED)
            return
        }
        var proof: OwnedDeliveryAttempt? = null
        val result = if (commitText != null) {
            destination.commitIfCurrent(ticket, text) { connection, globalText ->
                val value = editorText?.let { resolve -> scopedPackage(ticket)?.let(resolve) } ?: globalText
                if (!destination.isCurrent(ticket)) return@commitIfCurrent false
                timing?.dispatch()
                val ownedCommit = commitOwnedText
                if (ownedCommit != null && binding != null && matchesOwned(binding, ticket)) {
                    proof = binding.arm(DeliveryRoute.IME, value, timing)
                }
                val attempt = proof
                when {
                    ownedCommit != null && attempt != null -> ownedCommit(connection, value, attempt)
                    replay -> false
                    else -> commitText.invoke(connection, value)
                }
            }
        } else {
            ImeCommitResult.STALE
        }
        if (result == ImeCommitResult.DUPLICATE) return
        // #284: STALE means the editor this dictation was for is gone (the user switched apps or
        // fields). The text was never typed anywhere; make sure it isn't only in history.
        val sink = backgroundSink
        if (result == ImeCommitResult.STALE && sink != null && !replay) {
            var copied: Boolean? = null
            sink.deliverTargetGone(
                text, historySaved = historySaved, cleanupFailed = cleanupError != null,
                excluded = isPackageExcluded(cachedPackageName), retentionAllowed = retentionAllowed,
                numbersConverted = numbersConverted,
                onClipboardAttempt = { timing?.dispatch() },
                onClipboardCopy = { copied = it },
            )
            when (copied) {
                true -> timing?.transport("NONE", DeliveryOutcome.CLIPBOARD)
                false -> timing?.transport("NONE", DeliveryOutcome.FAILED)
                null -> timing?.settle(DeliveryOutcome.CANCELLED)
            }
            // The notification is the message; an ERROR state painted on whatever editor the panel
            // is bound to now would just be noise about a field the user already left.
            if (latestUiTicket === ticket) {
                latestUiTicket = null
                renderState(ImeUiState.IDLE)
            }
            return
        }
        OwnedDelivery.resolveTransport(
            timing,
            "DIRECT".takeUnless { result == ImeCommitResult.STALE },
            when (result) {
                ImeCommitResult.SUCCESS -> DeliveryOutcome.UNKNOWN
                ImeCommitResult.REJECTED -> DeliveryOutcome.FAILED
                else -> DeliveryOutcome.CANCELLED
            },
            proof,
        )
        val ownsUi = latestUiTicket === ticket
        if (ownsUi) latestUiTicket = null
        if (!ownsUi) return
        if (result != ImeCommitResult.SUCCESS) {
            renderState(ImeUiState.ERROR)
            notice(
                if (historySaved) "Text could not be inserted — dictated text was saved in Ramblr history"
                else "Text could not be inserted"
            )
        } else if (cleanupError != null) {
            // A translating dictation that already got a more specific message this round (e.g.
            // "Not translated: needs a cloud provider") keeps it; the generic failure would hide it.
            val redirectMsg = NetworkClients.redirectCodeIn(cleanupError)?.let(NetworkClients::redirectMessage)
            notice(
                when {
                    dictationTranslation == null -> when {
                        redirectMsg != null -> "Cleanup failed — $redirectMsg"
                        numbersConverted -> "Cleanup failed — inserted text with numbers as digits"
                        else -> "Cleanup failed — inserted raw transcript"
                    }
                    redirectMsg != null -> "Not translated: $redirectMsg"
                    else -> lastMessage ?: translationFailedMessage
                },
            )
        }
    }

    private fun scopedPackage(ticket: ImeDestinationTicket?): String? {
        if (ticket == null || scopedCorrectionTicket !== ticket || !destination.isCurrent(ticket)) return null
        val pkg = ticket.identity.packageName ?: return null
        if (!editorPolicy.allowsRetention || isPackageExcluded(pkg)) return null
        val snapshot = editorSnapshot?.invoke()
        if (snapshot != null) {
            val (generation, identity, connection) = snapshot
            if (generation != ticket.generation || identity != ticket.identity || connection !== ticket.connection) return null
        }
        return pkg
    }

    fun onEditorChanged(generation: Long, identity: ImeEditorIdentity, connection: Any?) {
        // A message about the last field's dictation means nothing in a different field; the
        // keyboard repaints its idle text on such a change, so forget it here too.
        if (identity != lastIdentity) lastMessage = null
        lastIdentity = identity
        cachedPackageName = identity.packageName
        editorPolicy = imeEditorPolicy(identity.inputType, identity.imeOptions)
        if (editorPolicy.allowsDictation) destination.editorChanged(generation, identity, connection)
        else destination.invalidate()
        if (!destination.isCurrent(scopedCorrectionTicket)) scopedCorrectionTicket = null
    }

    fun currentEditorPolicy(): ImeEditorPolicy = editorPolicy

    fun onMicTap() {
        if (!active) return
        if (!editorPolicy.allowsDictation) {
            renderState(ImeUiState.SECURE_FIELD)
            userMessage("Voice input unavailable in secure fields")
            return
        }
        // #256: only blocks a NEW recording (not currently recording) -- stop stays reachable.
        if (!isRecording() && isPackageExcluded(cachedPackageName)) {
            notice("Ramblr is excluded in this app — see Settings > Privacy")
            return
        }
        runtime.onTap()
    }

    fun onLifecycleLost(reason: ImeLifecycleLoss) {
        @Suppress("UNUSED_VARIABLE") val lifecycleReason = reason
        if (!active) return
        active = false
        commitPending = false
        lastMessage = null
        sessionAllowsRetention = false
        pendingTimings.forEach { it.settle(DeliveryOutcome.CANCELLED) }
        pendingTimings.clear()
        ownedEditor = null
        deliveryTicket = null
        scopedCorrectionTicket = null
        latestUiTicket = null
        destination.invalidate()
        runtime.invalidate()
        runtime.teardownAsync()
    }
}

internal enum class ImeSwitchResult { SWITCHED, PICKER_SHOWN }

/**
 * #240: the mic is disabled in several states, but a custom oval GradientDrawable does not react to
 * View.isEnabled, so the affordance has to be chosen explicitly or a blocked mic still looks live.
 */
internal enum class ImeMicAppearance { READY, RECORDING, DISABLED }

internal fun imeMicEnabled(state: ImeUiState): Boolean = when (state) {
    ImeUiState.TRANSCRIBING, ImeUiState.CLEANING, ImeUiState.SECURE_FIELD -> false
    ImeUiState.IDLE, ImeUiState.RECORDING, ImeUiState.ERROR -> true
}

/** The recording is being transcribed or cleaned up: the mic is locked and a ring spins around it. */
internal fun imeIsProcessing(state: ImeUiState): Boolean =
    state == ImeUiState.TRANSCRIBING || state == ImeUiState.CLEANING

internal fun imeMicAppearance(state: ImeUiState): ImeMicAppearance = when {
    state == ImeUiState.RECORDING -> ImeMicAppearance.RECORDING
    !imeMicEnabled(state) -> ImeMicAppearance.DISABLED
    else -> ImeMicAppearance.READY
}

/**
 * #241: a secure editor tears the panel down via loseLifecycle. Android restarts input for a new
 * editor without always re-showing the input view (a WebView field switch calls onStartInput with
 * restarting=true and no onStartInputView), so the dictation branch must re-arm the runtime itself
 * and re-render, or the panel stays torn down with a stale secure-field status and a dead mic.
 *
 * Recovery is keyed on the panel actually being absent rather than on isInputViewShown, which is
 * false in exactly this restart path even though the view is on screen.
 */
internal data class ImeEditorTransition(
    val rearmRuntime: Boolean,
    val renderReady: Boolean,
    val blockSecure: Boolean,
)

internal fun imeEditorTransition(
    allowsDictation: Boolean,
    panelPresent: Boolean,
): ImeEditorTransition = if (!allowsDictation) {
    ImeEditorTransition(rearmRuntime = false, renderReady = false, blockSecure = true)
} else {
    ImeEditorTransition(rearmRuntime = !panelPresent, renderReady = true, blockSecure = false)
}

internal fun switchIme(tryPrevious: () -> Boolean, showPicker: () -> Unit): ImeSwitchResult {
    if (tryPrevious()) return ImeSwitchResult.SWITCHED
    showPicker()
    return ImeSwitchResult.PICKER_SHOWN
}
