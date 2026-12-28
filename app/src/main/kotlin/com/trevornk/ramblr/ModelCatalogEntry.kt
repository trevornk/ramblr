package com.trevornk.ramblr

/**
 * Simple 3-tier rating for a [ModelCatalogEntry] (#98). Deliberately not a 1-5 star scheme --
 * a coarse RECOMMENDED/GOOD/ADVANCED split is much easier to keep honest across a curated,
 * human-edited catalog than a fine-grained score nobody can consistently justify. ADVANCED is
 * also reused as the tier for the hidden "enter a custom model id" escape hatch (see
 * [ModelCatalogEntry.customAdvancedEntry]) -- a value outside the curated catalog is,
 * definitionally, unreviewed/advanced.
 */
enum class ModelTier { RECOMMENDED, GOOD, ADVANCED }

/**
 * Which feature(s) a [ModelCatalogEntry] is curated for. [BOTH] entries (e.g. Gemini's
 * multimodal models) show up in both the Cleanup and Transcription pickers; [CLEANUP]/
 * [TRANSCRIPTION]-only entries show up in just one.
 */
enum class ModelUseCase {
    CLEANUP, TRANSCRIPTION, BOTH;

    fun supportsCleanup(): Boolean = this == CLEANUP || this == BOTH
    fun supportsTranscription(): Boolean = this == TRANSCRIPTION || this == BOTH
}

/**
 * One curated entry in the remote-updatable model catalog (#98). Replaces the old free-text
 * model field's total lack of guidance: every entry the picker offers has a known [tier],
 * [description], and rough per-token cost, curated by Trevor rather than typed in blind by a
 * user who has no way to know which model ids are good, bad, or retired.
 *
 * [provider] reuses [ProviderKind] rather than introducing a parallel enum -- this catalog is
 * additive to the existing [ProviderChain]/[ProviderChainEntry] model, not a competing one; a
 * selected [modelId] is written straight into [ProviderChainEntry.model] unchanged.
 */
data class ModelCatalogEntry(
    val provider: ProviderKind,
    val modelId: String,
    val displayName: String,
    val description: String,
    val tier: ModelTier,
    val useCase: ModelUseCase,
    val costPer1MInputUsd: Double,
    val costPer1MOutputUsd: Double,
    /**
     * Preset marker (#275, e.g. "groq"/"openrouter"), or null for a plain-kind catalog entry.
     * [ModelCatalogResolver.entriesFor] filters by this so the "Add provider" model picker for a
     * Groq/OpenRouter entry shows only that preset's curated models, not every OPENAI-kind entry
     * in the catalog (which would otherwise include direct OpenAI's own models -- wrong host,
     * wrong pricing, wrong capability set for a third-party account).
     */
    val presetId: String? = null,
) {
    companion object {
        /**
         * Synthesizes the hidden "Advanced: enter a custom model id" picker option for
         * [modelId] typed by a power user (#98) -- not a real catalog entry (no cost data, no
         * curation), just enough of the shape for the picker/tier-badge UI to render it
         * consistently alongside real entries.
         */
        fun customAdvancedEntry(provider: ProviderKind, modelId: String): ModelCatalogEntry =
            ModelCatalogEntry(
                provider = provider,
                modelId = modelId,
                displayName = modelId,
                description = "Custom model id — untested, unsupported by the curated catalog.",
                tier = ModelTier.ADVANCED,
                useCase = ModelUseCase.BOTH,
                costPer1MInputUsd = 0.0,
                costPer1MOutputUsd = 0.0,
            )
    }
}

/**
 * The bundled, last-resort-fallback catalog (#98) -- ships inside the APK so a fresh install
 * with no network yet (and no cached fetch) still gets a curated picker instead of a blank
 * free-text field. See [ModelCatalogResolver] for how this fits into the
 * bundled -> cached -> fresh-fetch fallback chain.
 *
 * Seeded from the pass-2 live benchmark (#97, `eval-reports/pass2-full-benchmark.md`, 216 real
 * API calls across OpenAI/Anthropic/Gemini): cleanup quality is essentially indistinguishable
 * between a provider's cheapest tier and its next tier up, so the cheapest tier of each direct
 * provider is RECOMMENDED, not the priciest model available. Pricing figures are the providers'
 * own public per-1M-token list prices as of this pass, not secrets -- fine to ship in this JSON.
 */
val BUNDLED_DEFAULT_MODEL_CATALOG: List<ModelCatalogEntry> = listOf(
    // --- OpenAI: cleanup (chat-completions) and transcription (dedicated ASR endpoint) are
    // DISJOINT model namespaces on the same provider -- a cleanup model like gpt-5.4-nano can
    // never serve /v1/audio/transcriptions, and ASR models like gpt-transcribe can't serve chat
    // completions. Tagged CLEANUP vs. TRANSCRIPTION accordingly, never BOTH (#101/#102: the
    // real bug this fixes was a single shared model field silently sending a cleanup model id
    // to the transcription endpoint). ---
    ModelCatalogEntry(
        provider = ProviderKind.OPENAI,
        modelId = "gpt-5.6-luna",
        displayName = "GPT-5.6 Luna",
        description = "OpenAI's current cheapest tier (successor of GPT-5.4 Nano) — fastest and cheapest for cleanup.",
        tier = ModelTier.RECOMMENDED,
        useCase = ModelUseCase.CLEANUP,
        // 2026-08-26 price refresh: $0.20/$1.20 per OpenAI's pricing page (post the 2026-07-30
        // 80% Luna price cut). The old 0.05/0.40 was GPT-5.4 Nano's price, carried over
        // unchanged when #194 swapped the model id in this entry.
        costPer1MInputUsd = 0.20,
        costPer1MOutputUsd = 1.20,
    ),
    ModelCatalogEntry(
        provider = ProviderKind.OPENAI,
        modelId = "gpt-5.4-mini",
        displayName = "GPT-5.4 Mini",
        description = "Previous-generation mid tier — same real-world cleanup quality, costs more.",
        tier = ModelTier.GOOD,
        useCase = ModelUseCase.CLEANUP,
        // 2026-08-26: $0.75/$4.50 per OpenAI's pricing page -- matching the cx/gpt-5.4-mini
        // OmniRoute mirror below, which already had it right.
        costPer1MInputUsd = 0.75,
        costPer1MOutputUsd = 4.50,
    ),
    // Real 20-clip benchmark (2026-07-10): gpt-4o-transcribe beat whisper-1 on both WER
    // (2.86% vs 4.29%) and latency (~42% faster avg), zero dropped words on either including a
    // one-word clip. gpt-transcribe (2026-07-31): OpenAI's successor on the same endpoint --
    // better external benchmarks AND 25% cheaper ($0.0045/min vs $0.006/min); not yet run
    // through Ramblr's own clip protocol -- see TranscriberClient.DEFAULT_MODEL's kdoc.
    ModelCatalogEntry(
        provider = ProviderKind.OPENAI,
        modelId = "gpt-transcribe",
        displayName = "GPT-Transcribe",
        description = "OpenAI's current recommended file-transcription model — more accurate than GPT-4o Transcribe on OpenAI's and independent benchmarks, and 25% cheaper per minute.",
        tier = ModelTier.RECOMMENDED,
        useCase = ModelUseCase.TRANSCRIPTION,
        costPer1MInputUsd = 0.0, // priced per-minute of audio ($0.0045/min), not per-token
        costPer1MOutputUsd = 0.0,
    ),

    // --- Gemini: cleanup and transcription defaults deliberately DIVERGE here:
    // 3.5-flash-lite is the cleanup RECOMMENDED pick (measures ~3x slower on audio input, so
    // tagged CLEANUP only); gemini-transcribe-1 is Google's dedicated ASR model over the
    // Interactions API and the transcription RECOMMENDED pick (GeminiTranscriberClient.DEFAULT_MODEL).
    // 3.1-flash-lite remains as a GOOD option (BOTH) until Google retires it 2027-05-07. ---
    ModelCatalogEntry(
        provider = ProviderKind.GEMINI,
        modelId = "gemini-3.5-flash-lite",
        displayName = "Gemini 3.5 Flash-Lite",
        description = "Gemini's lite tier — current cleanup pick. Deliberately not used for transcription: it's ~3x slower than 3.1 Flash-Lite on audio input.",
        tier = ModelTier.RECOMMENDED,
        useCase = ModelUseCase.CLEANUP,
        // 2026-08-26 price refresh: $0.30/$2.50 per ai.google.dev's pricing page. The old
        // 0.25/1.50 was 3.1-flash-lite's price, carried over when this entry was added -- 3.5's
        // lite tier is slightly pricier than 3.1's, not identical.
        costPer1MInputUsd = 0.30,
        costPer1MOutputUsd = 2.50,
    ),
    ModelCatalogEntry(
        provider = ProviderKind.GEMINI,
        modelId = "gemini-transcribe-1",
        displayName = "Gemini Transcribe 1",
        description = "Google's dedicated transcription model — most accurate in our tests, no invented text on silence; ~1 s slower than Flash-Lite.",
        tier = ModelTier.RECOMMENDED,
        useCase = ModelUseCase.TRANSCRIPTION,
        costPer1MInputUsd = 0.0, // dedicated ASR model; not priced per-token in the catalog
        costPer1MOutputUsd = 0.0,
    ),
    ModelCatalogEntry(
        provider = ProviderKind.GEMINI,
        modelId = "gemini-3.1-flash-lite",
        displayName = "Gemini 3.1 Flash-Lite",
        description = "Faster than Gemini Transcribe 1, but less accurate — Google retires this model on 2027-05-07. Still works for cleanup too.",
        tier = ModelTier.GOOD,
        useCase = ModelUseCase.BOTH,
        costPer1MInputUsd = 0.25,
        costPer1MOutputUsd = 1.50,
    ),

    // --- Anthropic: cleanup-only power-user option (Claude has no audio-input capability at
    // all, confirmed via Anthropic's own docs -- never transcription-capable). Deliberately
    // GOOD, not RECOMMENDED: the benchmark found no clear cleanup-quality win over OpenAI/
    // Gemini's cheap tiers, and Anthropic requires a whole separate provider account most users
    // won't already have just for cleanup -- see #98 for the full reasoning. ---
    ModelCatalogEntry(
        provider = ProviderKind.ANTHROPIC,
        modelId = "claude-haiku-4-5-20251001",
        displayName = "Claude Haiku 4.5",
        description = "Legitimate power-user option if you already have Claude credits — not defaulted: no transcription capability, and cleanup quality doesn't clearly beat OpenAI/Gemini's cheap tiers.",
        tier = ModelTier.GOOD,
        useCase = ModelUseCase.CLEANUP,
        costPer1MInputUsd = 1.00,
        costPer1MOutputUsd = 5.00,
    ),

    // --- OmniRoute: the actual recommended DEFAULT cleanup path overall (#98), BUT tiered to
    // mirror the exact same cheap/good/advanced split as the direct providers above -- Trevor's
    // explicit correction: going through your own OmniRoute server should never default to a
    // *pricier* model than going direct just because OmniRoute happens to expose one. Re-queried
    // omniroute.example.com/v1/models live to confirm what's actually available before fixing
    // this (don't guess at alias names):
    //  - gemini/gemini-flash-lite-latest exists and auto-upgrades -- the correct RECOMMENDED
    //    pick, matching direct Gemini's flash-lite recommendation (previously this wrongly
    //    pointed at gemini/gemini-flash-latest, the pricier non-lite tier).
    //  - No "-latest"/"auto/" alias exists for Haiku specifically (only pinned
    //    cc/claude-haiku-4-5-20251001 / claude/claude-haiku-4-5-20251001) -- still the correct
    //    GOOD-tier pick to mirror direct Anthropic's Haiku entry, even though it won't auto-
    //    upgrade the same way the "-latest" aliases do; flagged honestly in its description
    //    rather than silently claiming an alias that doesn't exist.
    //  - No OpenAI "-latest"/"auto/" alias at all; cx/gpt-5.4-mini is OmniRoute's cheapest
    //    available OpenAI-family model (no nano-equivalent routes through OmniRoute today).
    //  - auto/claude-sonnet and gemini/gemini-pro-latest are demoted to ADVANCED (moved down
    //    from RECOMMENDED/GOOD) -- premium tiers, not the "cheapest that's still top-notch"
    //    default this catalog is supposed to steer people toward. ---
    ModelCatalogEntry(
        provider = ProviderKind.OMNIROUTE,
        modelId = "gemini/gemini-flash-lite-latest",
        displayName = "OmniRoute: Gemini Flash-Lite (auto-upgrading)",
        description = "Cheapest, auto-upgrading — mirrors direct Gemini's own recommended flash-lite tier so you don't overpay just because you're using OmniRoute. Recommended default cleanup path.",
        tier = ModelTier.RECOMMENDED,
        useCase = ModelUseCase.CLEANUP,
        // 2026-08-26 price refresh: an auto-upgrading alias is billed at whatever it currently
        // resolves to -- today that's the 3.5-flash-lite generation ($0.30/$2.50, matching the
        // direct Gemini entry above). The old 0.10/0.40 was 2.5-flash-lite's price, stale two
        // lite generations back. If Google moves the alias, this display price staled again --
        // same maintenance contract as every other price in this catalog (gist-updatable, #98).
        costPer1MInputUsd = 0.30,
        costPer1MOutputUsd = 2.50,
    ),
    ModelCatalogEntry(
        provider = ProviderKind.OMNIROUTE,
        modelId = "cx/gpt-5.4-mini",
        displayName = "OmniRoute: GPT-5.4 Mini",
        description = "OmniRoute's cheapest available OpenAI-family model (no nano-tier route exists through OmniRoute today). Pinned, not an auto-upgrading alias.",
        tier = ModelTier.GOOD,
        useCase = ModelUseCase.CLEANUP,
        costPer1MInputUsd = 0.75,
        costPer1MOutputUsd = 4.50,
    ),
    ModelCatalogEntry(
        provider = ProviderKind.OMNIROUTE,
        modelId = "cc/claude-haiku-4-5-20251001",
        displayName = "OmniRoute: Claude Haiku 4.5",
        description = "Mirrors direct Anthropic's Haiku entry — good cleanup quality, cheap. Pinned, not an auto-upgrading alias (no Haiku-specific \"-latest\"/\"auto/\" route exists on OmniRoute today).",
        tier = ModelTier.GOOD,
        useCase = ModelUseCase.CLEANUP,
        costPer1MInputUsd = 1.00,
        costPer1MOutputUsd = 5.00,
    ),
    ModelCatalogEntry(
        provider = ProviderKind.OMNIROUTE,
        modelId = "gemini/gemini-pro-latest",
        displayName = "OmniRoute: Gemini Pro (auto-upgrading)",
        description = "Always resolves to Google's current Pro-tier model server-side — higher cost, for when you deliberately want the strongest available cleanup quality over the cheap default.",
        tier = ModelTier.ADVANCED,
        useCase = ModelUseCase.CLEANUP,
        // 2026-08-26: current Pro tier is Gemini 3.1 Pro at $2/$12 (ai.google.dev). The old
        // 1.25/10 was 2.5 Pro's price. (3.1 Pro doubles input pricing above 200K tokens --
        // irrelevant at cleanup's transcript sizes.)
        costPer1MInputUsd = 2.00,
        costPer1MOutputUsd = 12.00,
    ),
    ModelCatalogEntry(
        provider = ProviderKind.OMNIROUTE,
        modelId = "auto/claude-sonnet",
        displayName = "OmniRoute: Claude Sonnet (auto-upgrading)",
        description = "Always resolves to Anthropic's current Sonnet-tier model server-side — premium, not the cost-efficient default.",
        tier = ModelTier.ADVANCED,
        useCase = ModelUseCase.CLEANUP,
        // 2026-08-26: current Sonnet tier is Sonnet 5 at $2/$10 -- Anthropic made the launch
        // pricing permanent (the scheduled Sept 2026 rise to $3/$15 was cancelled, per their
        // pricing page). The old 3/15 was the pre-Sonnet-5 tier price.
        costPer1MInputUsd = 2.00,
        costPer1MOutputUsd = 10.00,
    ),
    ModelCatalogEntry(
        provider = ProviderKind.OMNIROUTE,
        modelId = "auto/claude-opus",
        displayName = "OmniRoute: Claude Opus (auto-upgrading)",
        description = "Always resolves to Anthropic's current Opus-tier model server-side — the priciest OmniRoute option.",
        tier = ModelTier.ADVANCED,
        useCase = ModelUseCase.CLEANUP,
        // 2026-08-26: current Opus tier is Opus 5 at $5/$25 (platform.claude.com). The old
        // 15/75 was Opus 4.1's price -- Anthropic cut the Opus tier 3x with 4.5/5.
        costPer1MInputUsd = 5.00,
        costPer1MOutputUsd = 25.00,
    ),

    // --- Groq preset (#275): OpenAI-compatible host (ProviderKind.OPENAI under the hood, see
    // ProviderPresets.GROQ), verified live 2026-09-23 -- see the #275 PR body for the full
    // request/response verification (WAV upload, Ramblr's real compressed .m4a upload, `prompt`
    // vocabulary-biasing param, and chat completions). Free tier is rate-limited (20 req/min,
    // 2,000 req/day per Groq's docs) -- a real 429 surfaces through the existing HTTP-error path
    // and the chain falls through exactly like any other provider failure. ---
    ModelCatalogEntry(
        provider = ProviderKind.OPENAI,
        modelId = "whisper-large-v3-turbo",
        displayName = "Groq: Whisper Large v3 Turbo",
        description = "Groq's fast, free-tier ASR model — verified live against Ramblr's real upload (WAV and compressed .m4a) and the prompt vocabulary-biasing param. Default transcription pick for the Groq preset.",
        tier = ModelTier.RECOMMENDED,
        useCase = ModelUseCase.TRANSCRIPTION,
        costPer1MInputUsd = 0.0, // priced per-minute of audio on Groq's paid tier; free tier has no per-token cost
        costPer1MOutputUsd = 0.0,
        presetId = "groq",
    ),
    ModelCatalogEntry(
        provider = ProviderKind.OPENAI,
        modelId = "whisper-large-v3",
        displayName = "Groq: Whisper Large v3",
        description = "Groq's full (non-turbo) Whisper Large v3 — slightly slower than Turbo, same underlying model family.",
        tier = ModelTier.GOOD,
        useCase = ModelUseCase.TRANSCRIPTION,
        costPer1MInputUsd = 0.0,
        costPer1MOutputUsd = 0.0,
        presetId = "groq",
    ),
    ModelCatalogEntry(
        provider = ProviderKind.OPENAI,
        modelId = "openai/gpt-oss-20b",
        displayName = "Groq: GPT-OSS 20B",
        description = "Groq's cheapest current chat model — verified live for cleanup via /chat/completions with Ramblr's exact request shape. Default cleanup pick for the Groq preset.",
        tier = ModelTier.RECOMMENDED,
        useCase = ModelUseCase.CLEANUP,
        costPer1MInputUsd = 0.0, // Groq's free tier has no per-token cost for this benchmark run
        costPer1MOutputUsd = 0.0,
        presetId = "groq",
    ),
    ModelCatalogEntry(
        provider = ProviderKind.OPENAI,
        modelId = "openai/gpt-oss-120b",
        displayName = "Groq: GPT-OSS 120B",
        description = "Groq's larger chat model — verified live; pick for higher cleanup quality than the 20B default.",
        tier = ModelTier.GOOD,
        useCase = ModelUseCase.CLEANUP,
        costPer1MInputUsd = 0.0,
        costPer1MOutputUsd = 0.0,
        presetId = "groq",
    ),

    // --- OpenRouter preset (#275): OpenAI-compatible multi-model gateway (ProviderKind.OPENAI
    // under the hood, see ProviderPresets.OPENROUTER). Chat completions (and the former
    // openai/whisper-1 transcription route) were verified live 2026-09-23 against Ramblr's exact
    // request shape; the replacement openai/gpt-transcribe route below has not been verified live
    // against Ramblr's request shape yet. ---
    ModelCatalogEntry(
        provider = ProviderKind.OPENAI,
        modelId = "openai/gpt-transcribe",
        displayName = "OpenRouter: GPT-Transcribe",
        description = "OpenRouter's route to OpenAI's gpt-transcribe — default transcription pick for the OpenRouter preset (not yet verified live against Ramblr's request shape).",
        tier = ModelTier.RECOMMENDED,
        useCase = ModelUseCase.TRANSCRIPTION,
        costPer1MInputUsd = 0.0, // billed per-minute of audio through OpenRouter's usage-based pricing
        costPer1MOutputUsd = 0.0,
        presetId = "openrouter",
    ),
    ModelCatalogEntry(
        provider = ProviderKind.OPENAI,
        modelId = "openai/gpt-oss-120b",
        displayName = "OpenRouter: GPT-OSS 120B",
        description = "Verified live for cleanup via /chat/completions with Ramblr's exact request shape. Default cleanup pick for the OpenRouter preset -- one key routes to many chat models through OpenRouter, this is a solid inexpensive default.",
        tier = ModelTier.RECOMMENDED,
        useCase = ModelUseCase.CLEANUP,
        // 2026-09-23 live pricing per openrouter.ai/models: $0.05/$0.25 for this route.
        costPer1MInputUsd = 0.05,
        costPer1MOutputUsd = 0.25,
        presetId = "openrouter",
    ),

    // --- TrustedRouter preset: OpenAI-compatible multi-model gateway (ProviderKind.OPENAI under the
    // hood, see ProviderPresets.TRUSTEDROUTER). The transcription picks are Whisper ones
    // because those take both Ramblr's `language` and its vocabulary `prompt`. Prices per
    // api.trustedrouter.com/v1/models on 2026-12-27. ---
    ModelCatalogEntry(
        provider = ProviderKind.OPENAI,
        modelId = "openai/whisper-large-v3-turbo",
        displayName = "TrustedRouter: Whisper Large v3 Turbo",
        description = "Whisper Large v3 Turbo through TrustedRouter — takes the dictation language and your vocabulary. Default transcription pick for the TrustedRouter preset (not yet verified live against Ramblr's request shape).",
        tier = ModelTier.RECOMMENDED,
        useCase = ModelUseCase.TRANSCRIPTION,
        costPer1MInputUsd = 0.0, // billed per request
        costPer1MOutputUsd = 0.0,
        presetId = "trustedrouter",
    ),
    ModelCatalogEntry(
        provider = ProviderKind.OPENAI,
        modelId = "openai/whisper-large-v3",
        displayName = "TrustedRouter: Whisper Large v3",
        description = "The full (non-turbo) Whisper Large v3 through TrustedRouter — also takes the dictation language and your vocabulary.",
        tier = ModelTier.GOOD,
        useCase = ModelUseCase.TRANSCRIPTION,
        costPer1MInputUsd = 0.0, // billed per minute of audio
        costPer1MOutputUsd = 0.0,
        presetId = "trustedrouter",
    ),
    ModelCatalogEntry(
        provider = ProviderKind.OPENAI,
        modelId = "openai/gpt-oss-120b",
        displayName = "TrustedRouter: GPT-OSS 120B",
        description = "GPT-OSS 120B through TrustedRouter. Default cleanup pick for the TrustedRouter preset (not yet verified live against Ramblr's request shape).",
        tier = ModelTier.RECOMMENDED,
        useCase = ModelUseCase.CLEANUP,
        costPer1MInputUsd = 0.03165,
        costPer1MOutputUsd = 0.17935,
        presetId = "trustedrouter",
    ),
    ModelCatalogEntry(
        provider = ProviderKind.OPENAI,
        modelId = "openai/gpt-oss-20b",
        displayName = "TrustedRouter: GPT-OSS 20B",
        description = "The smaller GPT-OSS model — cheaper than the 120B default.",
        tier = ModelTier.GOOD,
        useCase = ModelUseCase.CLEANUP,
        costPer1MInputUsd = 0.01,
        costPer1MOutputUsd = 0.047475,
        presetId = "trustedrouter",
    ),
)
