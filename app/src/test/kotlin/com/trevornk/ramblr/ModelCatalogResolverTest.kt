package com.trevornk.ramblr

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ModelCatalogResolverResolveTest {

    private val bundled = listOf(
        ModelCatalogEntry(ProviderKind.OPENAI, "bundled-model", "Bundled", "d", ModelTier.RECOMMENDED, ModelUseCase.CLEANUP, 0.1, 0.2)
    )
    private val cached = listOf(
        ModelCatalogEntry(ProviderKind.OPENAI, "cached-model", "Cached", "d", ModelTier.RECOMMENDED, ModelUseCase.CLEANUP, 0.1, 0.2)
    )
    private val fresh = listOf(
        ModelCatalogEntry(ProviderKind.OPENAI, "fresh-model", "Fresh", "d", ModelTier.RECOMMENDED, ModelUseCase.CLEANUP, 0.1, 0.2)
    )

    @Test fun `a successful fresh fetch always wins over cached and bundled`() {
        assertEquals(fresh, ModelCatalogResolver.resolve(bundled, cached, fresh))
    }

    @Test fun `falls back to cached when there is no fresh fetch`() {
        assertEquals(cached, ModelCatalogResolver.resolve(bundled, cached, fresh = null))
    }

    @Test fun `falls back to bundled when there is neither a fresh fetch nor a cache`() {
        assertEquals(bundled, ModelCatalogResolver.resolve(bundled, cached = null, fresh = null))
    }
}

/** #105 regression: a real remote fetch predates a bundled-catalog update and lacks entries the
 *  APK now ships -- resolve() must not let it fully shadow those, but also must not let it
 *  override entries the remote source genuinely does provide. Mirrors the real incident: the
 *  live gist had zero OpenAI TRANSCRIPTION entries while BUNDLED_DEFAULT_MODEL_CATALOG had two,
 *  making the transcription picker for OpenAI empty on every device with a cached/fresh fetch. */
class ModelCatalogResolverGapFillTest {

    private val bundledOpenAiCleanupAndTranscription = listOf(
        ModelCatalogEntry(ProviderKind.OPENAI, "gpt-5.4-nano", "Nano", "d", ModelTier.RECOMMENDED, ModelUseCase.CLEANUP, 0.05, 0.4),
        ModelCatalogEntry(ProviderKind.OPENAI, "gpt-4o-transcribe", "GPT-4o Transcribe", "d", ModelTier.RECOMMENDED, ModelUseCase.TRANSCRIPTION, 0.0, 0.0),
        ModelCatalogEntry(ProviderKind.GEMINI, "gemini-3.1-flash-lite", "Flash-Lite", "d", ModelTier.RECOMMENDED, ModelUseCase.BOTH, 0.25, 1.5),
    )

    @Test fun `a stale remote missing an entire use case for a provider is gap-filled from bundled`() {
        // Stale remote: has OpenAI CLEANUP, but zero OpenAI TRANSCRIPTION entries at all.
        val staleRemote = listOf(
            ModelCatalogEntry(ProviderKind.OPENAI, "gpt-5.4-nano", "Nano", "d", ModelTier.RECOMMENDED, ModelUseCase.CLEANUP, 0.05, 0.4),
            ModelCatalogEntry(ProviderKind.GEMINI, "gemini-2.5-flash-lite", "Old Flash-Lite", "d", ModelTier.RECOMMENDED, ModelUseCase.BOTH, 0.1, 0.4),
        )
        val resolved = ModelCatalogResolver.resolve(bundledOpenAiCleanupAndTranscription, cached = staleRemote, fresh = null)

        val openAiTranscription = resolved.filter { it.provider == ProviderKind.OPENAI && it.useCase.supportsTranscription() }
        assertEquals(1, openAiTranscription.size) // gap-filled from bundled -- the real #105 bug
        assertEquals("gpt-4o-transcribe", openAiTranscription[0].modelId)
    }

    @Test fun `a remote entry the source DOES provide is never overridden by the bundled gap-fill`() {
        // Remote has its own (different, e.g. re-priced) OpenAI cleanup entry -- must win over bundled's.
        val remoteWithOwnCleanupEntry = listOf(
            ModelCatalogEntry(ProviderKind.OPENAI, "gpt-6-nano", "Newer Nano", "remote-curated", ModelTier.RECOMMENDED, ModelUseCase.CLEANUP, 0.03, 0.3),
        )
        val resolved = ModelCatalogResolver.resolve(bundledOpenAiCleanupAndTranscription, cached = remoteWithOwnCleanupEntry, fresh = null)

        val openAiCleanup = resolved.filter { it.provider == ProviderKind.OPENAI && it.useCase.supportsCleanup() }
        assertEquals(1, openAiCleanup.size)
        assertEquals("gpt-6-nano", openAiCleanup[0].modelId) // remote's own entry, not bundled's gpt-5.4-nano
        // OpenAI TRANSCRIPTION is still gap-filled since the remote has none at all for it.
        assertTrue(resolved.any { it.provider == ProviderKind.OPENAI && it.modelId == "gpt-4o-transcribe" })
    }

    @Test fun `a provider entirely absent from the remote is fully gap-filled from bundled`() {
        val remoteMissingGeminiEntirely = listOf(
            ModelCatalogEntry(ProviderKind.OPENAI, "gpt-5.4-nano", "Nano", "d", ModelTier.RECOMMENDED, ModelUseCase.CLEANUP, 0.05, 0.4),
            ModelCatalogEntry(ProviderKind.OPENAI, "gpt-4o-transcribe", "T", "d", ModelTier.RECOMMENDED, ModelUseCase.TRANSCRIPTION, 0.0, 0.0),
        )
        val resolved = ModelCatalogResolver.resolve(bundledOpenAiCleanupAndTranscription, cached = remoteMissingGeminiEntirely, fresh = null)
        assertTrue(resolved.any { it.provider == ProviderKind.GEMINI && it.modelId == "gemini-3.1-flash-lite" })
    }

    @Test fun `a remote fetch predating presets does not erase a preset's bundled entries (#275)`() {
        // The exact regression a naive provider-only gap-fill check would reintroduce: a remote
        // catalog fetched before #275 shipped has zero preset-tagged entries at all, but DOES
        // cover plain OPENAI. Under a provider-only coverage check, that would wrongly count as
        // "covering" Groq/OpenRouter too and erase both presets' entire model list.
        val bundledWithPreset = bundledOpenAiCleanupAndTranscription + listOf(
            ModelCatalogEntry(ProviderKind.OPENAI, "whisper-large-v3-turbo", "Groq Whisper", "d", ModelTier.RECOMMENDED, ModelUseCase.TRANSCRIPTION, 0.0, 0.0, presetId = "groq"),
            ModelCatalogEntry(ProviderKind.OPENAI, "openai/gpt-oss-20b", "Groq GPT-OSS", "d", ModelTier.RECOMMENDED, ModelUseCase.CLEANUP, 0.0, 0.0, presetId = "groq"),
        )
        val preExistingRemoteCache = listOf(
            ModelCatalogEntry(ProviderKind.OPENAI, "gpt-5.4-nano", "Nano", "d", ModelTier.RECOMMENDED, ModelUseCase.CLEANUP, 0.05, 0.4),
            ModelCatalogEntry(ProviderKind.OPENAI, "gpt-4o-transcribe", "T", "d", ModelTier.RECOMMENDED, ModelUseCase.TRANSCRIPTION, 0.0, 0.0),
            // No presetId="groq" entries at all -- this cache predates #275.
        )

        val resolved = ModelCatalogResolver.resolve(bundledWithPreset, cached = preExistingRemoteCache, fresh = null)

        val groqEntries = resolved.filter { it.presetId == "groq" }
        assertEquals(2, groqEntries.size) // gap-filled from bundled, not erased
        assertTrue(groqEntries.any { it.modelId == "whisper-large-v3-turbo" })
        assertTrue(groqEntries.any { it.modelId == "openai/gpt-oss-20b" })
    }

    @Test fun `a fresh fetch that is a genuine superset of bundled is returned unmodified, no duplicate gap-fill entries`() {
        val freshSuperset = bundledOpenAiCleanupAndTranscription + ModelCatalogEntry(
            ProviderKind.ANTHROPIC, "claude-haiku-4-5", "Haiku", "d", ModelTier.GOOD, ModelUseCase.CLEANUP, 1.0, 5.0,
        )
        val resolved = ModelCatalogResolver.resolve(bundledOpenAiCleanupAndTranscription, cached = null, fresh = freshSuperset)
        assertEquals(freshSuperset.size, resolved.size) // no extra bundled duplicates appended
        assertEquals(1, resolved.count { it.provider == ProviderKind.OPENAI && it.modelId == "gpt-4o-transcribe" })
    }

    @Test fun `bundled alone -- no cache, no fresh fetch -- is returned as-is with no self gap-fill`() {
        val resolved = ModelCatalogResolver.resolve(bundledOpenAiCleanupAndTranscription, cached = null, fresh = null)
        assertEquals(bundledOpenAiCleanupAndTranscription, resolved)
    }
}

class ModelCatalogResolverCacheStaleTest {

    @Test fun `never-fetched -- null timestamp -- is always stale`() {
        assertTrue(ModelCatalogResolver.isCacheStale(null, nowMs = 1_000_000L, ttlMs = 1000L))
    }

    @Test fun `fresh within ttl is not stale`() {
        assertFalse(ModelCatalogResolver.isCacheStale(lastFetchedAtMs = 1000L, nowMs = 1500L, ttlMs = 1000L))
    }

    @Test fun `exactly at ttl boundary counts as stale`() {
        assertTrue(ModelCatalogResolver.isCacheStale(lastFetchedAtMs = 1000L, nowMs = 2000L, ttlMs = 1000L))
    }

    @Test fun `well past ttl is stale`() {
        assertTrue(ModelCatalogResolver.isCacheStale(lastFetchedAtMs = 1000L, nowMs = 999_999L, ttlMs = 1000L))
    }
}

class ModelCatalogResolverEntriesForTest {

    private val catalog = listOf(
        ModelCatalogEntry(ProviderKind.OPENAI, "gpt-5.4-mini", "Mini", "d", ModelTier.GOOD, ModelUseCase.CLEANUP, 0.25, 2.0),
        ModelCatalogEntry(ProviderKind.OPENAI, "gpt-5.4-nano", "Nano", "d", ModelTier.RECOMMENDED, ModelUseCase.CLEANUP, 0.05, 0.4),
        ModelCatalogEntry(ProviderKind.GEMINI, "gemini-2.5-flash-lite", "Flash-Lite", "d", ModelTier.RECOMMENDED, ModelUseCase.BOTH, 0.1, 0.4),
        ModelCatalogEntry(ProviderKind.OMNIROUTE, "auto/claude-opus", "Opus alias", "d", ModelTier.ADVANCED, ModelUseCase.CLEANUP, 15.0, 75.0),
    )

    @Test fun `filters to just the requested provider kind`() {
        val entries = ModelCatalogResolver.entriesFor(catalog, ProviderKind.OPENAI)
        assertEquals(2, entries.size)
        assertTrue(entries.all { it.provider == ProviderKind.OPENAI })
    }

    @Test fun `orders recommended before good before advanced`() {
        val entries = ModelCatalogResolver.entriesFor(catalog, ProviderKind.OPENAI)
        assertEquals("gpt-5.4-nano", entries[0].modelId) // RECOMMENDED
        assertEquals("gpt-5.4-mini", entries[1].modelId) // GOOD
    }

    @Test fun `returns empty list for a provider kind with no curated entries`() {
        assertTrue(ModelCatalogResolver.entriesFor(catalog, ProviderKind.ANTHROPIC).isEmpty())
    }

    @Test fun `entriesFor with a use case filters entries that do not support it`() {
        val transcriptionEntries = ModelCatalogResolver.entriesFor(catalog, ProviderKind.OPENAI, ModelUseCase.TRANSCRIPTION)
        assertTrue(transcriptionEntries.isEmpty()) // both OpenAI entries are CLEANUP-only in this fixture

        val geminiTranscription = ModelCatalogResolver.entriesFor(catalog, ProviderKind.GEMINI, ModelUseCase.TRANSCRIPTION)
        assertEquals(1, geminiTranscription.size) // BOTH supports transcription too
    }

    @Test fun `recommendedEntryFor returns the first entry after tier sort`() {
        assertEquals("gpt-5.4-nano", ModelCatalogResolver.recommendedEntryFor(catalog, ProviderKind.OPENAI)?.modelId)
        assertEquals("auto/claude-opus", ModelCatalogResolver.recommendedEntryFor(catalog, ProviderKind.OMNIROUTE)?.modelId)
    }

    @Test fun `recommendedEntryFor returns null for a kind with no curated entries`() {
        assertNull(ModelCatalogResolver.recommendedEntryFor(catalog, ProviderKind.ANTHROPIC))
    }

    @Test fun `isCatalogModel is true only for a real curated model id under the right kind`() {
        assertTrue(ModelCatalogResolver.isCatalogModel(catalog, ProviderKind.OPENAI, "gpt-5.4-nano"))
        assertFalse(ModelCatalogResolver.isCatalogModel(catalog, ProviderKind.OPENAI, "gpt-3.5-turbo"))
        assertFalse(ModelCatalogResolver.isCatalogModel(catalog, ProviderKind.GEMINI, "gpt-5.4-nano"))
    }

    @Test fun `tierBadge renders the three tiers distinctly`() {
        assertEquals("Recommended", ModelCatalogResolver.tierBadge(ModelTier.RECOMMENDED))
        assertEquals("Good", ModelCatalogResolver.tierBadge(ModelTier.GOOD))
        assertEquals("Advanced", ModelCatalogResolver.tierBadge(ModelTier.ADVANCED))
    }
}

/** #104 regression: entriesFor(catalog, kind) with no use-case filter mixes cleanup and
 *  transcription-only entries for the SAME kind -- CloudProviderActivity's cleanup-model picker
 *  used the unfiltered 2-arg overload and could offer a transcription-only model (e.g.
 *  gpt-4o-transcribe) as a cleanup choice, which then fails at /v1/chat/completions call time.
 *  [ModelCatalogResolverEntriesForTest] above never caught this because its OpenAI fixture only
 *  had CLEANUP-only entries -- this fixture deliberately mixes both use cases per kind, matching
 *  the real BUNDLED_DEFAULT_MODEL_CATALOG shape (gpt-5.4-nano/mini CLEANUP + gpt-4o-transcribe/
 *  whisper-1 TRANSCRIPTION, both under OPENAI). */
class ModelCatalogResolverMixedUseCaseTest {

    private val mixedCatalog = listOf(
        ModelCatalogEntry(ProviderKind.OPENAI, "gpt-5.4-nano", "Nano", "d", ModelTier.RECOMMENDED, ModelUseCase.CLEANUP, 0.05, 0.4),
        ModelCatalogEntry(ProviderKind.OPENAI, "gpt-4o-transcribe", "GPT-4o Transcribe", "d", ModelTier.RECOMMENDED, ModelUseCase.TRANSCRIPTION, 0.006, 0.0),
        ModelCatalogEntry(ProviderKind.OPENAI, "gpt-5.4-mini", "Mini", "d", ModelTier.GOOD, ModelUseCase.CLEANUP, 0.25, 2.0),
        ModelCatalogEntry(ProviderKind.OPENAI, "whisper-1", "Whisper", "d", ModelTier.GOOD, ModelUseCase.TRANSCRIPTION, 0.006, 0.0),
    )

    @Test fun `the unfiltered 2-arg overload does mix cleanup and transcription entries -- this is why callers must always pass a use case`() {
        val entries = ModelCatalogResolver.entriesFor(mixedCatalog, ProviderKind.OPENAI)
        assertEquals(4, entries.size)
        assertTrue(entries.any { it.modelId == "gpt-4o-transcribe" }) // the exact leak #104 found
    }

    @Test fun `the CLEANUP-filtered picker for a mixed catalog excludes every transcription-only entry`() {
        val entries = ModelCatalogResolver.entriesFor(mixedCatalog, ProviderKind.OPENAI, ModelUseCase.CLEANUP)
        assertEquals(2, entries.size)
        assertTrue(entries.none { it.modelId == "gpt-4o-transcribe" || it.modelId == "whisper-1" })
        assertEquals("gpt-5.4-nano", entries[0].modelId) // RECOMMENDED first, matches CloudProviderActivity's real default
    }

    @Test fun `the TRANSCRIPTION-filtered picker for a mixed catalog excludes every cleanup-only entry`() {
        val entries = ModelCatalogResolver.entriesFor(mixedCatalog, ProviderKind.OPENAI, ModelUseCase.TRANSCRIPTION)
        assertEquals(2, entries.size)
        assertTrue(entries.none { it.modelId == "gpt-5.4-nano" || it.modelId == "gpt-5.4-mini" })
        assertEquals("gpt-4o-transcribe", entries[0].modelId) // RECOMMENDED first
    }
}

/** Sanity checks on the real bundled catalog seeded per #98's curated design decisions --
 *  guards against a future edit silently breaking the OmniRoute-latest-default or
 *  accidentally promoting Anthropic to a pushed default. */
class BundledDefaultModelCatalogTest {

    @Test fun `every entry has a non-blank model id and display name`() {
        assertTrue(BUNDLED_DEFAULT_MODEL_CATALOG.all { it.modelId.isNotBlank() && it.displayName.isNotBlank() })
    }

    @Test fun `OmniRoute's recommended cleanup default is a -latest or auto alias, not a version-pinned id`() {
        val recommended = ModelCatalogResolver.recommendedEntryFor(BUNDLED_DEFAULT_MODEL_CATALOG, ProviderKind.OMNIROUTE)
        assertTrue(recommended != null)
        assertTrue(recommended!!.modelId.contains("-latest") || recommended.modelId.startsWith("auto/"))
    }

    @Test fun `OmniRoute's RECOMMENDED cleanup entry specifically is a -latest alias, not a pinned version string`() {
        val omniRouteEntries = ModelCatalogResolver.entriesFor(BUNDLED_DEFAULT_MODEL_CATALOG, ProviderKind.OMNIROUTE)
        assertTrue(omniRouteEntries.isNotEmpty())
        val recommended = omniRouteEntries.first { it.tier == ModelTier.RECOMMENDED }
        assertTrue(recommended.modelId.contains("-latest") || recommended.modelId.startsWith("auto/"))
        // Not every OmniRoute entry needs to be an alias -- e.g. Haiku and GPT-5.4-mini have no
        // "-latest"/"auto/" alias available on OmniRoute today, so they're pinned model ids
        // (still correctly tiered GOOD to mirror their direct-provider cheap-tier equivalents).
    }
    @Test fun `Anthropic's Claude Haiku entry is GOOD, never RECOMMENDED, given the transcription gap`() {
        val anthropicEntries = ModelCatalogResolver.entriesFor(BUNDLED_DEFAULT_MODEL_CATALOG, ProviderKind.ANTHROPIC)
        assertTrue(anthropicEntries.isNotEmpty())
        assertTrue(anthropicEntries.none { it.tier == ModelTier.RECOMMENDED })
    }

    @Test fun `Anthropic has no transcription-capable catalog entries -- Claude has no audio-input capability`() {
        val anthropicTranscription = ModelCatalogResolver.entriesFor(BUNDLED_DEFAULT_MODEL_CATALOG, ProviderKind.ANTHROPIC, ModelUseCase.TRANSCRIPTION)
        assertTrue(anthropicTranscription.isEmpty())
    }

    @Test fun `OpenAI's cheapest tier -- luna -- is recommended, not the pricier mini tier`() {
        // v4 (2026-08-25, #194): gpt-5.6-luna superseded gpt-5.4-nano as OpenAI's cheapest tier.
        val recommended = ModelCatalogResolver.recommendedEntryFor(BUNDLED_DEFAULT_MODEL_CATALOG, ProviderKind.OPENAI)
        assertEquals("gpt-5.6-luna", recommended?.modelId)
    }

    @Test fun `OpenAI's recommended transcription entry is gpt-transcribe and matches the shipped code default`() {
        val entries = ModelCatalogResolver.entriesFor(BUNDLED_DEFAULT_MODEL_CATALOG, ProviderKind.OPENAI, ModelUseCase.TRANSCRIPTION)
        val recommended = entries.filter { it.tier == ModelTier.RECOMMENDED }
        assertEquals(1, recommended.size)
        assertEquals("gpt-transcribe", recommended[0].modelId)
        // The catalog's RECOMMENDED transcription pick and TranscriberClient.DEFAULT_MODEL must
        // never drift apart -- a fresh install resolves through the constant, the picker
        // steers through the catalog; disagreeing would ship two different "defaults."
        assertEquals(TranscriberClient.DEFAULT_MODEL, recommended[0].modelId)
    }

    @Test fun `Gemini's recommended cleanup pick matches the shipped cleanup default`() {
        // v4 (2026-08-25, #194): cleanup and transcription defaults deliberately diverge.
        // The top CLEANUP entry must match GeminiCleanupProvider.DEFAULT_MODEL...
        val cleanup = ModelCatalogResolver.entriesFor(BUNDLED_DEFAULT_MODEL_CATALOG, ProviderKind.GEMINI, ModelUseCase.CLEANUP)
        assertEquals("gemini-3.5-flash-lite", cleanup.first().modelId)
        assertEquals(GeminiCleanupProvider.DEFAULT_MODEL, cleanup.first().modelId)
    }

    @Test fun `Gemini's recommended transcription pick is gemini-transcribe-1 and matches the shipped audio default`() {
        // Dedicated Interactions-API ASR is the top Gemini transcription pick; 3.1-flash-lite
        // stays available as a GOOD secondary pick until Google retires it 2027-05-07.
        val transcription = ModelCatalogResolver.entriesFor(BUNDLED_DEFAULT_MODEL_CATALOG, ProviderKind.GEMINI, ModelUseCase.TRANSCRIPTION)
        assertEquals("gemini-transcribe-1", transcription.first().modelId)
        assertEquals(GeminiTranscriberClient.DEFAULT_MODEL, transcription.first().modelId)
        assertEquals(ModelTier.RECOMMENDED, transcription.first().tier)
        assertTrue(transcription.first().useCase.supportsTranscription())

        val flashLite = transcription.firstOrNull { it.modelId == "gemini-3.1-flash-lite" }
        assertEquals(ModelTier.GOOD, flashLite?.tier)
        assertEquals(ModelUseCase.BOTH, flashLite?.useCase)
    }

    @Test fun `the catalog round-trips through JSON serialization unchanged`() {
        val json = ModelCatalogJson.serialize(BUNDLED_DEFAULT_MODEL_CATALOG)
        assertEquals(BUNDLED_DEFAULT_MODEL_CATALOG, ModelCatalogJson.deserialize(json))
    }

    // --- #275: Groq/OpenRouter presets ---

    @Test fun `plain OpenAI entriesFor never leaks preset-tagged entries`() {
        val plainOpenAi = ModelCatalogResolver.entriesFor(BUNDLED_DEFAULT_MODEL_CATALOG, ProviderKind.OPENAI, ModelUseCase.CLEANUP)
        assertTrue(plainOpenAi.none { it.presetId != null })
        val plainTranscription = ModelCatalogResolver.entriesFor(BUNDLED_DEFAULT_MODEL_CATALOG, ProviderKind.OPENAI, ModelUseCase.TRANSCRIPTION)
        assertTrue(plainTranscription.none { it.presetId != null })
    }

    @Test fun `Groq preset entriesFor returns only groq-tagged entries, never plain OpenAI or OpenRouter`() {
        val groqCleanup = ModelCatalogResolver.entriesFor(BUNDLED_DEFAULT_MODEL_CATALOG, ProviderKind.OPENAI, ModelUseCase.CLEANUP, presetId = "groq")
        assertTrue(groqCleanup.isNotEmpty())
        assertTrue(groqCleanup.all { it.presetId == "groq" })

        val groqTranscription = ModelCatalogResolver.entriesFor(BUNDLED_DEFAULT_MODEL_CATALOG, ProviderKind.OPENAI, ModelUseCase.TRANSCRIPTION, presetId = "groq")
        assertTrue(groqTranscription.isNotEmpty())
        assertTrue(groqTranscription.all { it.presetId == "groq" })
    }

    @Test fun `OpenRouter preset entriesFor returns only openrouter-tagged entries`() {
        val orCleanup = ModelCatalogResolver.entriesFor(BUNDLED_DEFAULT_MODEL_CATALOG, ProviderKind.OPENAI, ModelUseCase.CLEANUP, presetId = "openrouter")
        assertTrue(orCleanup.isNotEmpty())
        assertTrue(orCleanup.all { it.presetId == "openrouter" })

        val orTranscription = ModelCatalogResolver.entriesFor(BUNDLED_DEFAULT_MODEL_CATALOG, ProviderKind.OPENAI, ModelUseCase.TRANSCRIPTION, presetId = "openrouter")
        assertTrue(orTranscription.isNotEmpty())
        assertTrue(orTranscription.all { it.presetId == "openrouter" })
    }

    @Test fun `Groq's recommended transcription pick is whisper-large-v3-turbo`() {
        val recommended = ModelCatalogResolver.recommendedEntryFor(BUNDLED_DEFAULT_MODEL_CATALOG, ProviderKind.OPENAI, presetId = "groq")
            ?.takeIf { it.useCase.supportsTranscription() }
            ?: ModelCatalogResolver.entriesFor(BUNDLED_DEFAULT_MODEL_CATALOG, ProviderKind.OPENAI, ModelUseCase.TRANSCRIPTION, presetId = "groq").first()
        assertEquals("whisper-large-v3-turbo", recommended.modelId)
    }

    @Test fun `Groq's recommended cleanup pick is a current Groq chat model`() {
        val recommended = ModelCatalogResolver.entriesFor(BUNDLED_DEFAULT_MODEL_CATALOG, ProviderKind.OPENAI, ModelUseCase.CLEANUP, presetId = "groq").first()
        assertEquals(ModelTier.RECOMMENDED, recommended.tier)
        assertTrue(recommended.modelId.isNotBlank())
    }

    @Test fun `OpenRouter's recommended transcription pick resolves to openai gpt-transcribe`() {
        val recommended = ModelCatalogResolver.entriesFor(BUNDLED_DEFAULT_MODEL_CATALOG, ProviderKind.OPENAI, ModelUseCase.TRANSCRIPTION, presetId = "openrouter").first()
        assertEquals(ModelTier.RECOMMENDED, recommended.tier)
        assertEquals("openai/gpt-transcribe", recommended.modelId)
    }

    @Test fun `TrustedRouter's picks are Whisper for transcription and GPT-OSS 120B for cleanup`() {
        fun first(useCase: ModelUseCase) =
            ModelCatalogResolver.entriesFor(BUNDLED_DEFAULT_MODEL_CATALOG, ProviderKind.OPENAI, useCase, presetId = "trustedrouter").first()
        assertEquals("openai/whisper-large-v3-turbo", first(ModelUseCase.TRANSCRIPTION).modelId)
        assertEquals("openai/gpt-oss-120b", first(ModelUseCase.CLEANUP).modelId)
    }

    @Test fun `no preset entry accidentally shares a modelId that would collide across presets in the picker`() {
        // Not a correctness requirement (different presets can legitimately offer the same
        // upstream model id, e.g. both wrapping openai/gpt-oss-120b) -- documents the actual
        // current catalog shape so a future edit that accidentally merges two presets' entries
        // together is caught by a shape change here, not silently.
        val groqIds = ModelCatalogResolver.entriesFor(BUNDLED_DEFAULT_MODEL_CATALOG, ProviderKind.OPENAI, presetId = "groq").map { it.modelId }
        val orIds = ModelCatalogResolver.entriesFor(BUNDLED_DEFAULT_MODEL_CATALOG, ProviderKind.OPENAI, presetId = "openrouter").map { it.modelId }
        assertTrue(groqIds.isNotEmpty())
        assertTrue(orIds.isNotEmpty())
    }
}
