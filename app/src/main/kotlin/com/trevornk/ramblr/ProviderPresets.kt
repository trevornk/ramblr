package com.trevornk.ramblr

/**
 * A curated third-party OpenAI-compatible provider preset (#275): under the hood it's a plain
 * [ProviderKind.OPENAI] chain entry with [baseUrl] as its [ProviderChainEntry.baseUrlOverride]
 * -- Groq and OpenRouter both really do speak the OpenAI wire format
 * ([TranscriberClient]'s multipart `/audio/transcriptions` and [PostProcessor]'s
 * `/chat/completions`) -- but the preset gives the "Add provider" dialog a prefilled base URL
 * and a curated model catalog slice ([ModelCatalogEntry.presetId]) instead of making the user
 * hand-type a base URL through the hidden advanced field on a plain OpenAI entry (#273's
 * original report).
 *
 * Hosts take the compressed upload unless [wavLimits] says otherwise: Groq was verified live against the real
 * `.m4a` (AAC-in-MP4) upload Ramblr actually sends (see the #275 PR body's API verification
 * section) and accepts it without issue, and OpenRouter's chat route was verified live while its
 * default transcription route (`openai/gpt-transcribe`) is not yet verified live.
 */
data class ProviderPreset(
    val id: String,
    val displayLabel: String,
    val kind: ProviderKind,
    val baseUrl: String,
    /** Set for a host that takes less audio per request than Ramblr sends by default. */
    val wavLimits: WavUploadLimits? = null,
    /** Sent to this host only, on top of the credential. */
    val headers: Map<String, String> = emptyMap(),
)

/** What a host that takes WAV but not the compressed `.m4a` upload accepts in one transcription request. */
data class WavUploadLimits(val maxBytes: Long, val maxPromptBytes: Int) {
    /** The most 16-bit mono samples that fit behind the 44-byte WAV header. */
    val maxSamples: Long get() = (maxBytes - 44) / 2
}

/** The full set of curated presets offered in "Add provider" (#275), plus lookup helpers. */
object ProviderPresets {
    val GROQ = ProviderPreset(
        id = "groq",
        displayLabel = "Groq",
        kind = ProviderKind.OPENAI,
        baseUrl = "https://api.groq.com/openai/v1",
    )

    val OPENROUTER = ProviderPreset(
        id = "openrouter",
        displayLabel = "OpenRouter",
        kind = ProviderKind.OPENAI,
        baseUrl = "https://openrouter.ai/api/v1",
    )

    /** Its `/audio/transcriptions` takes WAV and MP3 up to 7 MiB (64 KiB of it left for the form's
     *  other parts) and a `prompt` up to 2,048 bytes. */
    val TRUSTEDROUTER = ProviderPreset(
        id = "trustedrouter",
        displayLabel = "TrustedRouter",
        kind = ProviderKind.OPENAI,
        baseUrl = "https://api.trustedrouter.com/v1",
        wavLimits = WavUploadLimits(maxBytes = (7L * 1024 - 64) * 1024, maxPromptBytes = 2_048),
        headers = mapOf("X-Title" to "Ramblr"),
    )

    val ALL: List<ProviderPreset> = listOf(GROQ, OPENROUTER, TRUSTEDROUTER)

    fun forId(id: String?): ProviderPreset? = id?.let { presetId -> ALL.firstOrNull { it.id == presetId } }

    /** The preset whose host [baseUrl] points at. By host, not [ProviderChainEntry.presetId]: the
     *  base URL of a preset entry can be edited, and what a host accepts goes with the host. */
    fun forBaseUrl(baseUrl: String?): ProviderPreset? {
        val host = PostProcessor.destinationHost(baseUrl.orEmpty())
        return ALL.firstOrNull { PostProcessor.destinationHost(it.baseUrl).equals(host, ignoreCase = true) }
    }

    /** Display label for [entry]: its preset's label if it has one, else the plain kind label
     *  passed in as [kindLabel] (callers already have their own kind->label mapping, e.g.
     *  [CloudProviderActivity.providerLabel] -- this avoids a second competing one here). */
    fun displayLabel(entry: ProviderChainEntry, kindLabel: (ProviderKind) -> String): String =
        forId(entry.presetId)?.displayLabel ?: kindLabel(entry.kind)
}
