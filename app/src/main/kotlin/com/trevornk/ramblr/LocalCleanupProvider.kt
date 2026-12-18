package com.trevornk.ramblr

import android.content.Context

/**
 * The LOCAL_LLM waterfall step (#37): cleanup executed on-device via llama.cpp instead of over
 * HTTP. Mirrors the shape of [OmniRoute]/[AnthropicCleanupProvider] -- a small object owning the
 * one thing specific to this provider (here: which model to use) -- but there's no request body
 * to build or response JSON to parse, since [LocalInferenceEngine] already speaks in plain
 * system-prompt/user-text/response-text, not wire bytes.
 *
 * Deliberately reuses [PostProcessor]'s existing prompt constants unchanged (DEV_PROMPT/
 * SIMPLE_PROMPT/STRUCTURED_PROMPT): the same `prompt` string the executor passes to every cloud
 * step becomes the local model's system message, and `text` becomes its user message -- identical
 * to the `messages` array [PostProcessor.buildRequestBody] sends, just executed locally.
 */
object LocalCleanupProvider {
    /** Rendered [PostProcessor.SIMPLE_PROMPT] with its vocabulary placeholder stripped cleanly. */
    val RENDERED_SIMPLE_PROMPT: String =
        PostProcessor.interpolateVocabulary(PostProcessor.SIMPLE_PROMPT, emptyList())

    /** The catalog entry the user has actually picked for "Local" cleanup (#50), read from the
     *  "local_cleanup_model_name" preference and resolved through the installed-aware
     *  [ModelDownloader.resolveActiveModel] overload (#134). Every production consumer of "which
     *  local model is active" (the service, ProcessTextActivity, and CleanupActivity's picker)
     *  routes through that same overload, so an existing device with only LFM2.5 installed and
     *  the preference never written keeps resolving to its installed model after the #134
     *  default flip instead of landing on a not-installed recommended entry (which would make
     *  [ModelDownloader.localCleanupModelFile] return null and silently disable local cleanup).
     *
     *  (The old `MODEL` constant -- a hardcoded [LOCAL_CLEANUP_MODEL] fallback only this
     *  function consulted -- was removed with the centralization: a second, catalog-order-blind
     *  default is exactly the divergence #134 had to fix.) */
    fun selectedModel(ctx: Context): Model {
        val prefs = ctx.getSharedPreferences("ramblr", Context.MODE_PRIVATE)
        val archive = prefs.getString("local_cleanup_model_name", "") ?: ""
        return ModelDownloader.resolveActiveModel(LOCAL_CLEANUP_MODEL_CATALOG, archive) {
            ModelDownloader.isInstalled(ctx, it)
        }
    }

    /**
     * The system prompt [CleanupWaterfallExecutor]'s LOCAL_LLM step should actually send for the
     * currently [selectedModel]. Context-reading wrapper only -- the selection itself lives in
     * [systemPromptFor], which is unit-testable without a Context (no Robolectric here, so
     * pure-logic extraction is how the rest of this module stays covered).
     */
    fun selectedSystemPrompt(ctx: Context): String = systemPromptFor(selectedModel(ctx))

    /**
     * The model's own [Model.localSystemPrompt] when it declares one (a fine-tuned model like
     * `mumble-cleanup-2stage` that requires its exact training prompt), otherwise the
     * general-purpose [PostProcessor.SIMPLE_PROMPT].
     *
     * **The personal-vocabulary clause is deliberately NOT interpolated here (#182).** It is
     * still sent to cloud cleanup, where it works; on-device it made cleanup dramatically worse.
     * Measured on 10 real transcripts with the shipping validator, LFM2.5's valid-output rate
     * fell monotonically with the number of configured terms:
     *
     *   0 terms -> 8/10      5 terms -> 4/10      22 terms -> 2/10
     *
     * The failure is that a 350M model cannot reliably tell a 300-character list of proper nouns
     * in its instructions from content it is supposed to emit, so it returns the term list itself
     * as the "cleaned" transcript -- names and email addresses where the user's words should be.
     * Rewording did not fix it: a terser clause scored 4/10, moving it after the output
     * instruction 6/10, and moving it into the user message 3/10, all below the 8/10 baseline of
     * simply not sending it.
     *
     * Note this is not a regression for the other catalog entry: `mumble-cleanup-2stage` declares
     * its own [Model.localSystemPrompt], which carries no [PostProcessor.VOCABULARY_PLACEHOLDER],
     * so interpolation was always a no-op for it. Vocabulary support for local cleanup is instead
     * delivered by [VocabularyPostCorrector] (#182 option 2): a deterministic fuzzy-match
     * correction pass applied to the model's ACCEPTED output in the executor's LOCAL_LLM branch.
     * Being output-side and model-agnostic, it works identically for both catalog entries and
     * leaves the tuned model's training prompt intact.
     *
     * The placeholder must still be *removed* rather than left in the string. Shipping a literal
     * `{{vocabulary}}` to the model was the original on-device bug: LFM2.5 echoed it back as the
     * entire cleaned transcript. Interpolating an empty term list renders the surrounding
     * sentence cleanly (see [PostProcessor.vocabularyClause]).
     */
    fun systemPromptFor(model: Model): String =
        model.localSystemPrompt ?: RENDERED_SIMPLE_PROMPT

    /**
     * True when [localPrompt] is the generic [PostProcessor.SIMPLE_PROMPT] contract (exact match
     * to [RENDERED_SIMPLE_PROMPT], or the unrendered [PostProcessor.SIMPLE_PROMPT] default),
     * rather than a fine-tuned model's required training prompt.
     */
    fun isGenericSimplePrompt(localPrompt: String): Boolean =
        localPrompt == RENDERED_SIMPLE_PROMPT || localPrompt == PostProcessor.SIMPLE_PROMPT

    /**
     * Returns the actual [CleanupProcessingProfile] a LOCAL_LLM step using [localPrompt] can
     * execute for [styleIntent], or null if this local route is incompatible with [styleIntent].
     *
     * - `null` (legacy callers/tests): eligible, reporting the actual local profile.
     * - [CleanupStyleIntent.NATURAL]: eligible on both generic SIMPLE and tuned local models,
     *   explicitly reporting [CleanupProcessingProfile.LOCAL_GENERIC_SIMPLE] or
     *   [CleanupProcessingProfile.LOCAL_TUNED_NATURAL] (never the cloud Natural template).
     * - [CleanupStyleIntent.CASUAL]: eligible only on generic SIMPLE.
     * - Structured, styled, translation, and verbatim intents:
     *   incompatible.
     */
    fun processingProfileFor(
        styleIntent: CleanupStyleIntent?,
        localPrompt: String,
    ): CleanupProcessingProfile? {
        val genericSimple = isGenericSimplePrompt(localPrompt)
        val localProfile = if (genericSimple) {
            CleanupProcessingProfile.LOCAL_GENERIC_SIMPLE
        } else {
            CleanupProcessingProfile.LOCAL_TUNED_NATURAL
        }
        return when (styleIntent) {
            null, CleanupStyleIntent.NATURAL -> localProfile
            CleanupStyleIntent.CASUAL -> if (genericSimple) CleanupProcessingProfile.LOCAL_GENERIC_SIMPLE else null
            CleanupStyleIntent.STYLED,
            CleanupStyleIntent.STRUCTURED,
            CleanupStyleIntent.TRANSLATION,
            CleanupStyleIntent.VERBATIM,
            -> null
        }
    }

    fun supportsStyleIntent(styleIntent: CleanupStyleIntent?, localPrompt: String): Boolean =
        processingProfileFor(styleIntent, localPrompt) != null

    // A `run(text, prompt, modelPath, engine)` helper used to live here, kdoc-claiming the
    // Settings "Test" button drove local steps through it -- it never had a production caller
    // (Test goes through PostProcessor.processProviderChain like everything else), and its trim was
    // the only trimming local path while the executor injected untrimmed output. Deleted in #84;
    // the executor's LOCAL_LLM branch now trims, matching the cloud parsers.
}
