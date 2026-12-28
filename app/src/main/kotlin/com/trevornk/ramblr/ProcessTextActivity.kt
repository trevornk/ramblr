package com.trevornk.ramblr

import android.app.Activity
import android.app.AlertDialog
import android.app.KeyguardManager
import android.content.Intent
import android.content.res.Configuration
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.WindowManager
import android.widget.Toast
import java.util.concurrent.Executors

/**
 * "Type to fix" entry point (#157, Option B): the user selects text in any app, taps **Ramblr**
 * in Android's text-selection menu, picks a style, and gets the cleaned text back in place.
 *
 * This is deliberately a plain, self-contained Activity with **no accessibility involvement at
 * all**: [WhisperAccessibilityService] is not modified, not consulted, and does not even have to
 * be enabled for this to work. `onAccessibilityEvent` stays empty by default (it only handles
 * window/focus events if the user opts into a non-Always "Show the icon" mode, see
 * [RingEventTypes]), which is the load-bearing sentence of Ramblr's privacy posture
 * (`PRIVACY.md`) — #157 rejects the inline-typed-trigger option precisely because it would delete it.
 *
 * Running the real cleanup pipeline from here needs no service refactor: [PostProcessor
 * .processProviderChain], [ProviderChainStore], [CloudFeatureToggle], [PersonaRegistry] and
 * [LocalCleanupModelHolder] are all `Context`-scoped, so this Activity assembles the same
 * chain/waterfall/persona inputs [WhisperAccessibilityService]'s dictation call site assembles
 * and calls the identical entry point. The pure parts of that assembly live in
 * [ProcessTextRequest.kt] so they are unit-testable without Robolectric.
 *
 * Threading: the cleanup call is issued from [worker], never the main thread — the LOCAL_LLM step
 * is synchronous on-device inference, and [CleanupWaterfallExecutor]'s cloud steps block on
 * OkHttp. Every result is posted back to [handler] and dropped if the Activity is already gone
 * (see [deliver]).
 *
 * Local-model contention with a concurrent dictation is safe by construction rather than by luck:
 * [LocalCleanupModelHolder.withInference] is `@Synchronized` on a process-scoped singleton and
 * checks [LocalCleanupModelSlot.needsReload] *inside* that monitor, so two callers can never
 * double-load the model, and [RealLocalInferenceEngine] runs it through
 * [BoundedBlockingCall.runWithDeadline] on one shared single-thread executor with a wall-clock
 * deadline. A local step that loses the race therefore times out and falls through to the next
 * waterfall step (or fails cleanly) instead of deadlocking.
 */
class ProcessTextActivity : Activity() {

    private val handler = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor { r ->
        Thread(r, "process-text-cleanup").apply { isDaemon = true }
    }
    private val inFlightCall = InFlightCall()

    /** Fresh per Activity instance, so a selection-menu cleanup never resumes at a step index
     *  recorded for a different chain by a previous invocation. */
    private val cursor = CleanupWaterfallCursor()

    private var pickerDialog: AlertDialog? = null
    private var progressDialog: android.app.AlertDialog? = null

    private var voice: SelectionVoiceDialog? = null
    private var voiceEntered = false
    private var voiceReadOnly = true
    private var resumed = false

    /** Set once the user backs out or the Activity is destroyed: a callback that arrives after
     *  this must not touch the window, or it leaks/crashes on a dead Activity. */
    @Volatile private var abandoned = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        if (savedInstanceState?.getBoolean(STATE_VOICE_ENTERED) == true) {
            stripSelection()
            return cancelAndFinish()
        }

        if (intent?.action != Intent.ACTION_PROCESS_TEXT) {
            Log.w(TAG, "Started with unexpected action=${intent?.action}; finishing")
            finish()
            return
        }

        val rawText = intent.getCharSequenceExtra(Intent.EXTRA_PROCESS_TEXT)
        val parse = ProcessTextIntent.parse(
            rawText = rawText,
            readOnly = intent.getBooleanExtra(Intent.EXTRA_PROCESS_TEXT_READONLY, false),
        )
        val request = when (parse) {
            is ProcessTextParse.EmptySelection -> {
                Log.i(TAG, "Empty selection; nothing to clean up")
                return failAndFinish("Nothing selected to clean up")
            }
            is ProcessTextParse.TooLong -> {
                Log.i(TAG, "Selection of ${parse.length} chars exceeds limit ${parse.limit}")
                return failAndFinish("Selection too long (${parse.length} characters, limit ${parse.limit})")
            }
            is ProcessTextParse.Accepted -> parse.request
        }

        // The platform excludes password fields from its selection menu. A result caller and
        // explicit editable flag permit a preview, but cannot identify a live editor or range.
        val voiceSelection = rawText?.takeIf {
            SelectionVoiceEdit.isEligible(
                hasResultCaller = callingActivity != null,
                readOnly = if (intent.hasExtra(Intent.EXTRA_PROCESS_TEXT_READONLY)) {
                    intent.getBooleanExtra(Intent.EXTRA_PROCESS_TEXT_READONLY, true)
                } else null,
                locked = deviceLocked(),
                length = it.length,
            )
        }?.toString()

        val plan = ProcessTextCleanupPlanner.plan(
            chain = ProviderChainStore.load(this),
            cloudCleanupEnabled = CloudFeatureToggle.cleanupEnabled(this),
            allowLocalFallback = DictationModeToggle.allowLocalFallback(this),
            isCredentialConfigured = { kind -> ProviderCredentialStore.isConfiguredForKind(this, ProviderChainStore.load(this), kind) },
        )
        val ready = when (plan) {
            is ProcessTextCleanupPlan.Unavailable -> {
                Log.i(TAG, "Cleanup unavailable for selection: ${plan.reason}")
                val message = messageFor(plan.reason)
                if (voiceSelection == null) return failAndFinish(message)
                pickerDialog = AlertDialog.Builder(this)
                    .setTitle(R.string.selection_voice_selection_actions)
                    .setMessage(message)
                    .setPositiveButton(R.string.selection_voice_action) { _, _ -> enterVoice(voiceSelection) }
                    .setNegativeButton(android.R.string.cancel) { _, _ -> cancelAndFinish() }
                    .setOnCancelListener { cancelAndFinish() }
                    .show()
                return
            }
            is ProcessTextCleanupPlan.Ready -> plan
        }

        showPicker(request, ready, voiceSelection)
    }

    private fun messageFor(reason: ProcessTextUnavailableReason): String = when (reason) {
        ProcessTextUnavailableReason.CLOUD_CLEANUP_DISABLED ->
            "Cloud cleanup is turned off and no on-device cleanup model is configured"
        ProcessTextUnavailableReason.NO_CLEANUP_CONFIGURED ->
            "No cleanup provider is configured — set one up in Ramblr"
        ProcessTextUnavailableReason.MISSING_OPENAI_KEY ->
            "Cleanup needs an OpenAI API key"
    }

    private fun showPicker(
        request: ProcessTextRequest,
        plan: ProcessTextCleanupPlan.Ready,
        voiceSelection: String?,
    ) {
        val personas = PersonaRegistry.all(this)
        if (personas.isEmpty()) {
            // Defensive only: BUILT_IN is non-empty by construction, so this cannot happen today.
            return failAndFinish("No cleanup styles available")
        }
        val current = PersonaRegistry.currentPersona(
            this,
            prefs().getString(KEY_CLEANUP_STYLE, null),
            PostProcessor.effectiveSavedPrompt(prefs().getString(KEY_POST_PROCESSING_PROMPT, null), prefs().getString(KEY_CLEANUP_STYLE, null)),
        )
        // #360: the languages configured for dictation translation also appear here, after the
        // styles. A pick is one-off -- the shared keyboard_translate_to target is never written.
        val choices = ProcessTextPicker.choices(personas, KeyboardTranslation.chosen(this))
        val checked = ProcessTextPicker.checkedIndex(choices, current.key)

        pickerDialog = android.app.AlertDialog.Builder(this)
            .setTitle("Clean up with")
            .setSingleChoiceItems(choices.map(ProcessTextPicker::label).toTypedArray(), checked) { dialog, which ->
                dialog.dismiss()
                when (val choice = choices[which]) {
                    is ProcessTextChoice.Style -> startCleanup(request, plan, choice.persona)
                    is ProcessTextChoice.Translate -> startTranslation(request, choice.language)
                }
            }
            .apply {
                if (voiceSelection != null) {
                    setNeutralButton(R.string.selection_voice_action) { _, _ -> enterVoice(voiceSelection) }
                }
            }
            .setNegativeButton("Cancel") { _, _ -> cancelAndFinish() }
            .setOnCancelListener { cancelAndFinish() }
            .show()
    }

    private fun deviceLocked(): Boolean = getSystemService(KeyguardManager::class.java).let {
        it.isKeyguardLocked || it.isDeviceLocked
    }

    private fun canUseVoice(): Boolean =
        resumed && !abandoned && !isFinishing && !isDestroyed && !deviceLocked()

    private fun enterVoice(selection: String) {
        if (!canUseVoice()) return cancelAndFinish()
        voiceEntered = true
        voiceReadOnly = intent.getBooleanExtra(Intent.EXTRA_PROCESS_TEXT_READONLY, true)
        setResult(RESULT_CANCELED)
        stripSelection()
        dismissDialogs()
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        voice = SelectionVoiceDialog(
            this,
            selection,
            ::canUseVoice,
            ::deliverVoiceEdit,
            ::cancelAndFinish,
        ).also { it.show() }
    }

    internal fun deliverVoiceEdit(text: String) {
        when (SelectionVoiceEdit.deliveryFor(voiceReadOnly, canUseVoice())) {
            VoiceDelivery.CANCELED -> cancelAndFinish()
            VoiceDelivery.CLIPBOARD_ONLY -> {
                abandoned = true
                voice?.close()
                voice = null
                setResult(RESULT_CANCELED)
                finish()
            }
            VoiceDelivery.REPLACE_IN_HOST -> {
                abandoned = true
                voice?.close()
                voice = null
                setResult(RESULT_OK, Intent().putExtra(Intent.EXTRA_PROCESS_TEXT, text))
                finish()
            }
        }
    }

    private fun stripSelection() {
        intent.removeExtra(Intent.EXTRA_PROCESS_TEXT)
        intent.removeExtra(Intent.EXTRA_PROCESS_TEXT_READONLY)
    }

    override fun onResume() {
        super.onResume()
        resumed = true
    }

    override fun onPause() {
        resumed = false
        if (voiceEntered && !abandoned) cancelAndFinish()
        super.onPause()
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        if (voiceEntered && !abandoned) cancelAndFinish()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        if (voiceEntered) outState.putBoolean(STATE_VOICE_ENTERED, true)
    }

    private fun vocabularyTerms() = VocabularyTerms.parse(
        prefs().getString(KEY_VOCABULARY_TERMS, VocabularyTerms.DEFAULT_SERIALIZED)
    )

    private fun startCleanup(
        request: ProcessTextRequest,
        plan: ProcessTextCleanupPlan.Ready,
        persona: CleanupPersona,
    ) {
        val vocabulary = vocabularyTerms()
        // An explicit pick in the dialog above is an explicit selection, so the persona's own
        // prompt is used verbatim -- the same contract as the overlay's quick style menu.
        val rawPrompt = CleanupPersonas.promptForExplicitSelection(persona)
        val styleIntent = PostProcessor.styleIntent(persona.key, rawPrompt)
        val prompt = PostProcessor.withKeepLanguage(
            PostProcessor.interpolateVocabulary(
                rawPrompt,
                vocabulary,
            )
        )
        runProcessing(
            request, plan.chain, plan.waterfall, prompt, vocabulary,
            fidelityGuard = PostProcessor.preservesWording(prompt),
            styleIntent = styleIntent,
            kind = ProcessingKind.CLEANUP, what = "persona=${persona.key}",
        )
    }

    /**
     * #360: translate the selection into [language] by the dictation-translation route (cloud steps
     * only, translate-only prompt, no fidelity guard). If the one-time off-device consent is still
     * due, ask for it here -- this Activity can show a dialog, unlike the keyboard panel -- and
     * then continue; any other reason it cannot run is a toast, and the selection is left alone.
     */
    private fun startTranslation(request: ProcessTextRequest, language: TranslationLanguage) {
        val vocabulary = vocabularyTerms()
        val translation = processTextTranslationPlan(
            language = language,
            effectiveChain = KeyboardTranslationReadiness.effectiveChain(this),
            consentMissing = KeyboardTranslationReadiness.consentMissing(this),
            hasCredential = { KeyboardTranslationReadiness.hasCredential(this, it) },
            vocabulary = vocabulary,
        )
        when (translation) {
            is ProcessTextTranslationPlan.Unavailable -> when (translation.reason) {
                KeyboardTranslationRouting.Reason.CONSENT_MISSING -> askTranslationConsent(request, language)
                KeyboardTranslationRouting.Reason.NO_CLOUD_PROVIDER -> {
                    Log.i(TAG, "Translation unavailable for selection: ${translation.reason}")
                    failAndFinish(getString(KeyboardTranslationRouting.messageRes(translation.reason)))
                }
            }
            is ProcessTextTranslationPlan.Ready -> runProcessing(
                request, translation.chain, translation.waterfall, translation.prompt, vocabulary,
                fidelityGuard = translation.fidelityGuard,
                styleIntent = CleanupStyleIntent.TRANSLATION,
                kind = ProcessingKind.TRANSLATION, what = "language=${language.code}",
            )
        }
    }

    private fun askTranslationConsent(request: ProcessTextRequest, language: TranslationLanguage) {
        val hosts = KeyboardTranslationReadiness.consentHosts(this)
        pickerDialog = android.app.AlertDialog.Builder(this)
            .setTitle(getString(R.string.ime_translate_consent_title, hosts))
            .setMessage(getString(R.string.process_text_translate_consent_body, hosts))
            .setPositiveButton(R.string.ime_translate_consent_allow) { _, _ ->
                KeyboardTranslationReadiness.grantConsent(this)
                startTranslation(request, language)
            }
            .setNegativeButton(R.string.ime_translate_consent_decline) { _, _ -> cancelAndFinish() }
            .setOnCancelListener { cancelAndFinish() }
            .show()
    }

    private enum class ProcessingKind(val progressTitle: String, val progressVerb: String, val failureLabel: String) {
        CLEANUP("Cleaning up…", "cleaning up", "Cleanup"),
        TRANSLATION("Translating…", "translating", "Translation"),
    }

    private fun runProcessing(
        request: ProcessTextRequest,
        chain: ProviderChain,
        waterfall: CleanupWaterfall,
        prompt: String,
        vocabulary: List<String>,
        fidelityGuard: Boolean,
        styleIntent: CleanupStyleIntent,
        kind: ProcessingKind,
        what: String,
    ) {
        if (styleIntent == CleanupStyleIntent.VERBATIM) {
            Log.i(TAG, "Selection cleanup profile=${CleanupProcessingProfile.VERBATIM_BYPASS}")
            deliver(request, kind, ProcessTextOutcome.Cleaned(request.text), verbatim = true)
            return
        }
        val localModel = if (waterfall.usesLocalLlm() &&
            LocalCleanupProvider.supportsStyleIntent(styleIntent, LocalCleanupProvider.RENDERED_SIMPLE_PROMPT)
        ) LocalCleanupProvider.selectedModel(this) else null
        val localPrompt = localModel?.let(LocalCleanupProvider::systemPromptFor)
            ?: LocalCleanupProvider.RENDERED_SIMPLE_PROMPT

        progressDialog = android.app.AlertDialog.Builder(this)
            .setTitle(kind.progressTitle)
            .setMessage("Ramblr is ${kind.progressVerb} ${request.text.length} characters.")
            .setNegativeButton("Cancel") { _, _ -> cancelAndFinish() }
            .setOnCancelListener { cancelAndFinish() }
            .show()

        Log.i(
            TAG,
            "Selection ${kind.name.lowercase()} starting: chars=${request.text.length} readOnly=${request.readOnly} " +
                "$what steps=${waterfall.steps.map { it.group }}",
        )

        worker.execute {
            try {
                PostProcessor.processProviderChain(
                    text = request.text,
                    prompt = prompt,
                    chain = chain,
                    cursor = cursor,
                    cancelHolder = inFlightCall,
                    credentialLookup = { kind -> ProviderCredentialStore.getLegacyByKind(this, kind) },
                    entryCredentialLookup = { entryId -> ProviderCredentialStore.get(this, entryId) },
                    localModelPath = { localModel?.let { ModelDownloader.localCleanupModelFile(this, it)?.absolutePath } },
                    localPrompt = localPrompt,
                    // #182 option 2: local cleanup applies the same terms as a deterministic
                    // post-pass over its output instead of in its prompt (which broke LFM2.5).
                    localVocabulary = vocabulary,
                    temperatureCacheContext = applicationContext,
                    // Off for a translation (#360), exactly as for dictation translation: the
                    // output shares no words with the selection. Otherwise the default the
                    // prompt implies.
                    fidelityGuard = fidelityGuard,
                    styleIntent = styleIntent,
                    // Deliberately no benchmarkContext/correlationId: BenchmarkLogger and
                    // QualityLogger exist to correlate a cleanup stage with the transcription
                    // stage of the same dictation (#100/#105), and a selection-menu cleanup has
                    // no transcription stage. QualityLogger additionally persists the actual text,
                    // and text selected out of some other app is not this app's to record.
                ) { result ->
                    result.processing?.let {
                        Log.i(TAG, "Selection cleanup profile=${it.profile} group=${it.stepGroup} partial=${it.partial}")
                    }
                    // #248: expand snippets on the accepted cleanup, as in dictation.
                    val expandedText = result.text?.let { SnippetRuntimeSupport.expand(this, it) }
                    val reason = if (expandedText.isNullOrBlank()) CleanupFailureNotice.summarize(result.error) else null
                    deliver(request, kind, processTextOutcome(expandedText, reason))
                }
            } catch (t: Throwable) {
                // processProviderChain's own steps report failures through the callback; anything
                // escaping here is a programming/native error that would otherwise leave the
                // Activity showing a spinner forever.
                Log.e(TAG, "Selection cleanup threw", t)
                deliver(request, kind, ProcessTextOutcome.Failed(CleanupFailureNotice.UNKNOWN_REASON))
            }
        }
    }

    private fun deliver(
        request: ProcessTextRequest,
        kind: ProcessingKind,
        outcome: ProcessTextOutcome,
        verbatim: Boolean = false,
    ) {
        handler.post {
            if (abandoned || isFinishing || isDestroyed) {
                Log.i(TAG, "Dropping cleanup result: activity already gone")
                return@post
            }
            dismissDialogs()
            when (outcome) {
                is ProcessTextOutcome.Failed -> {
                    Log.w(TAG, "Selection cleanup failed: ${outcome.reason}")
                    failAndFinish("${kind.failureLabel} failed (${outcome.reason})")
                }
                is ProcessTextOutcome.Cleaned -> {
                    // Always copy first, matching the dictation path's copy-then-write order
                    // (WhisperAccessibilityService.injectText). It is what makes the honest
                    // fallback work for a host that accepts the selection but then ignores our
                    // RESULT_OK: the cleaned text is already on the clipboard rather than lost.
                    // #157 explicitly rules out SwiftSlate's alternative (a TTL handoff to the
                    // accessibility service watching for the host's text-changed event), because
                    // that re-introduces the entire privacy cost this option exists to avoid.
                    ClipboardUtil.copy(this, outcome.text)
                    when (deliveryFor(request.readOnly)) {
                        ProcessTextDelivery.CLIPBOARD_ONLY -> {
                            Log.i(TAG, "Read-only host: returning no replacement, ${outcome.text.length} chars copied")
                            val copied = if (verbatim) "original text" else "cleaned text"
                            toast("Read-only field — $copied copied to clipboard")
                            setResult(RESULT_CANCELED)
                        }
                        ProcessTextDelivery.REPLACE_IN_HOST -> {
                            Log.i(TAG, "Returning selection: ${outcome.text.length} chars")
                            setResult(
                                RESULT_OK,
                                Intent().putExtra(Intent.EXTRA_PROCESS_TEXT, outcome.text),
                            )
                        }
                    }
                    finish()
                }
            }
        }
    }

    /** User dismissed the picker or the spinner: abort any in-flight provider call (a paid step
     *  must never keep running after a cancel, #63) and return nothing to the host. */
    private fun cancelAndFinish() {
        abandoned = true
        voice?.close()
        voice = null
        inFlightCall.cancel()
        dismissDialogs()
        setResult(RESULT_CANCELED)
        finish()
    }

    private fun failAndFinish(message: String) {
        toast(message)
        setResult(RESULT_CANCELED)
        finish()
    }

    private fun dismissDialogs() {
        pickerDialog?.takeIf { it.isShowing }?.dismiss()
        pickerDialog = null
        progressDialog?.takeIf { it.isShowing }?.dismiss()
        progressDialog = null
    }

    override fun onDestroy() {
        abandoned = true
        voice?.close()
        voice = null
        inFlightCall.cancel()
        dismissDialogs()
        handler.removeCallbacksAndMessages(null)
        // The worker is not awaited: an abandoned local-inference call is already bounded by
        // BoundedBlockingCall's deadline, and shutdown() lets the thread die once it drains.
        worker.shutdown()
        super.onDestroy()
    }

    private fun prefs() = getSharedPreferences(PREFS_NAME, MODE_PRIVATE)

    private fun toast(message: String) = Toast.makeText(this, message, Toast.LENGTH_LONG).show()

    private companion object {
        const val STATE_VOICE_ENTERED = "selection_voice_entered"
        const val TAG = "ProcessTextActivity"
        const val PREFS_NAME = "ramblr"
        const val KEY_CLEANUP_STYLE = "cleanup_style"
        const val KEY_POST_PROCESSING_PROMPT = "post_processing_prompt"
        const val KEY_VOCABULARY_TERMS = "custom_vocabulary_terms"
    }
}
