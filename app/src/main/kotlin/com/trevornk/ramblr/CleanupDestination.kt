package com.trevornk.ramblr

/**
 * Derives the user-facing "where does cloud cleanup actually go" facts from the live provider chain,
 * so the off-device consent dialog and the Settings subtitles name the *real* destination instead of
 * the legacy `cleanup_base_url`/`cleanup_model` prefs that nothing writes (they always read
 * "api.openai.com" / "gpt-4o-mini" even when cleanup routes to Gemini/Anthropic/OmniRoute) (M9).
 * Pure -- takes the chain, no Context.
 */
object CleanupDestination {
    /** The entry that would actually serve cloud cleanup: the first non-LOCAL entry the cleanup
     *  resolver would use, or null when the chain is local-only / empty. Goes through
     *  [ProviderChain.capableEntriesFor] so a disabled entry, or one opted out of cleanup (#274),
     *  is never named as the destination in the consent dialog or Settings subtitle. */
    fun firstCloudEntry(chain: ProviderChain): ProviderChainEntry? =
        chain.capableEntriesFor(needsTranscription = false).firstOrNull { it.kind != ProviderKind.LOCAL }

    /** The entry that would actually serve cloud transcription: the first non-LOCAL entry the
     *  transcription resolver would use (M9; #274 enabled/opt-in gates included), or null when
     *  none is configured. */
    fun firstCloudTranscription(chain: ProviderChain): ProviderChainEntry? =
        chain.capableEntriesFor(needsTranscription = true).firstOrNull { it.kind != ProviderKind.LOCAL }

    internal const val UNCONFIGURED_OMNIROUTE_HOST = "OmniRoute (not configured)"

    /** Network host cloud cleanup would contact for [entry], e.g. "api.openai.com".
     *  Only OpenAI-compatible entries honor [ProviderChainEntry.baseUrlOverride] in the real
     *  cleanup/transcription clients; other kinds always call their fixed endpoint.
     *  Unconfigured/invalid OmniRoute never falls back to OpenAI's host. */
    fun hostFor(entry: ProviderChainEntry, omniRouteBaseUrl: String = OmniRoute.BASE_URL): String = when (entry.kind) {
        ProviderKind.OPENAI -> PostProcessor.destinationHost(entry.baseUrlOverride ?: PostProcessor.DEFAULT_BASE_URL)
        ProviderKind.GEMINI -> PostProcessor.destinationHost(GeminiCleanupProvider.BASE_URL)
        ProviderKind.ANTHROPIC -> PostProcessor.destinationHost(AnthropicCleanupProvider.BASE_URL)
        ProviderKind.OMNIROUTE ->
            PostProcessor.normalizeBaseUrl(omniRouteBaseUrl)?.let(PostProcessor::destinationHost)
                ?: UNCONFIGURED_OMNIROUTE_HOST
        ProviderKind.LOCAL -> "your device"
    }

    /** Display label for [kind], e.g. "OpenAI". */
    fun label(kind: ProviderKind): String = when (kind) {
        ProviderKind.OPENAI -> "OpenAI"
        ProviderKind.GEMINI -> "Gemini"
        ProviderKind.ANTHROPIC -> "Anthropic"
        ProviderKind.OMNIROUTE -> "OmniRoute"
        ProviderKind.LOCAL -> "on-device"
    }

    /** All distinct network hosts cloud cleanup may contact in [chain], in failover order
     *  (skipping LOCAL, disabled, cleanup-opted-out, and unconfigured OmniRoute entries). */
    fun cloudHosts(chain: ProviderChain, omniRouteBaseUrl: String = OmniRoute.BASE_URL): List<String> =
        chain.capableEntriesFor(needsTranscription = false)
            .filter { it.kind != ProviderKind.LOCAL }
            .filterNot { it.kind == ProviderKind.OMNIROUTE && PostProcessor.normalizeBaseUrl(omniRouteBaseUrl) == null }
            .map { hostFor(it, omniRouteBaseUrl) }
            .distinct()

    /** Formatted list of all distinct cloud hosts [chain] may send text to (e.g.
     *  "api.openai.com" or "api.openai.com, api.anthropic.com"), falling back to the default
     *  OpenAI host when no cloud entry exists (or [UNCONFIGURED_OMNIROUTE_HOST] when the only
     *  capable cloud entry is an unconfigured OmniRoute gateway). */
    fun consentHostsSummary(chain: ProviderChain, omniRouteBaseUrl: String = OmniRoute.BASE_URL): String {
        val hosts = cloudHosts(chain, omniRouteBaseUrl)
        if (hosts.isNotEmpty()) return hosts.joinToString(", ")
        val hasUnconfiguredOmniRoute = chain.capableEntriesFor(needsTranscription = false)
            .any { it.kind == ProviderKind.OMNIROUTE }
        return if (hasUnconfiguredOmniRoute) UNCONFIGURED_OMNIROUTE_HOST
        else PostProcessor.destinationHost(PostProcessor.DEFAULT_BASE_URL)
    }

    /** The "<provider> · <model>" detail for the Cleanup row's "Cloud · …" subtitle. */
    fun cloudSubtitleDetail(chain: ProviderChain): String {
        val entry = firstCloudEntry(chain)
            ?: return "${label(ProviderKind.OPENAI)} · ${PostProcessor.DEFAULT_MODEL}"
        val model = entry.model.ifBlank { defaultCleanupModelFor(entry.kind) }
        return "${label(entry.kind)} · $model"
    }

    /** The "<provider> · <model>" detail for the Transcription row's "Cloud · …" subtitle
     *  (#101 follow-up to #93/M9: previously showed only "Cloud · OpenAI" with no model, unlike
     *  the Cleanup row's matching "Cloud · OpenAI · gpt-5.4-mini" -- inconsistent and less
     *  useful at a glance). Uses [firstCloudTranscription], not [firstCloudEntry], since not
     *  every cloud provider is transcription-capable (Anthropic never is; OmniRoute isn't
     *  today), and [ProviderChainEntry.transcriptionModel] (#102: NOT [ProviderChainEntry.model],
     *  which is the cleanup model -- the two are genuinely different model namespaces on the
     *  same provider, e.g. OpenAI's gpt-5.4-mini for cleanup vs. gpt-4o-transcribe for
     *  transcription; showing entry.model here was the actual root cause of #102, not just a
     *  missing label). */
    fun cloudTranscriptionSubtitleDetail(chain: ProviderChain): String {
        val entry = firstCloudTranscription(chain)
            ?: return "${label(ProviderKind.OPENAI)} · ${TranscriberClient.DEFAULT_MODEL}"
        val model = entry.transcriptionModel?.ifBlank { null } ?: defaultTranscriptionModelFor(entry.kind)
        return "${label(entry.kind)} · $model"
    }

    private fun defaultCleanupModelFor(kind: ProviderKind): String = when (kind) {
        ProviderKind.GEMINI -> GeminiCleanupProvider.DEFAULT_MODEL
        else -> PostProcessor.DEFAULT_MODEL
    }

    private fun defaultTranscriptionModelFor(kind: ProviderKind): String = when (kind) {
        ProviderKind.GEMINI -> GeminiTranscriberClient.DEFAULT_MODEL
        else -> TranscriberClient.DEFAULT_MODEL
    }
}
