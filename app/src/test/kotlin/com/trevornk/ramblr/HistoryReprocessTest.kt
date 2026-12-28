package com.trevornk.ramblr

import org.junit.Assert.*
import org.junit.Test

class HistoryReprocessTest {
    private val saved = DictationHistoryEntry(1001, "Synthetic meeting note.", "Saved synthetic text.")
    private val cloud = ProviderChainEntry(ProviderKind.OPENAI, "gpt-test", id = "test")
    private val local = ProviderChainEntry(ProviderKind.LOCAL, "", id = "local")
    private val cleanup = HistoryReprocessAction.Cleanup(CleanupPersonas.CASUAL)
    private val spanish = TranslationLanguage("es", "Spanish", "Español")
    private val translate = HistoryReprocessAction.Translate(spanish)

    private class Fixture(
        var saved: DictationHistoryEntry?,
        var entries: List<ProviderChainEntry>,
    ) {
        var retention = true
        var privateMode = false
        var cloudEnabled = true
        var consentMissing = false
        var credential = "synthetic-key"
        var languages = listOf(TranslationLanguage("es", "Spanish", "Español"))
        var reads = 0

        val environment = HistoryReprocessEnvironment(
            savedAccessDenial = { HistoryReprocessBlock.PRIVATE.takeIf { privateMode } },
            retentionEnabled = { retention },
            contains = { reads++; it == saved },
            entries = { entries },
            cloudEnabled = { cloudEnabled },
            consentMissing = { consentMissing },
            credential = { credential },
            localModel = { HistoryLocalModel("/synthetic/model.gguf", "Generic test model", PostProcessor.SIMPLE_PROMPT) },
            actionCurrent = { it !is HistoryReprocessAction.Translate || it.language in languages },
        )
    }

    @Test
    fun legacyCleanedOnlyCanBeComparedButNeverReprocessed() {
        val legacy = saved.copy(rawText = "")
        val fixture = Fixture(legacy, listOf(cloud))
        val options = fixture.environment.options(legacy, cleanup)
        assertEquals("Saved synthetic text.", legacy.cleanedText)
        assertEquals(HistoryReprocessBlock.RAW_MISSING, options.block)
        assertTrue(options.routes.isEmpty())
    }

    @Test
    fun localIsExplicitAndWorksWithCloudDisabledAndWithoutConsent() {
        val fixture = Fixture(saved, listOf(cloud, local)).apply {
            cloudEnabled = false
            consentMissing = true
        }
        val options = fixture.environment.options(saved, cleanup)
        assertEquals(local, options.routes.single().entry)
        assertNull(options.routes.single().endpoint)
        val incompatible = fixture.environment.options(saved, HistoryReprocessAction.Cleanup(CleanupPersonas.EMAIL))
        assertTrue(incompatible.routes.isEmpty())
        assertEquals(HistoryReprocessBlock.LOCAL_INCOMPATIBLE, incompatible.block)
        assertEquals(HistoryReprocessBlock.CLOUD_OFF, fixture.environment.options(saved, translate).block)
    }

    @Test
    fun cloudNeedsToggleAndExistingConsentAndTranslationOnlyListsCloud() {
        val fixture = Fixture(saved, listOf(local, cloud))
        fixture.cloudEnabled = false
        assertEquals(HistoryReprocessBlock.CLOUD_OFF, fixture.environment.options(saved, translate).block)
        fixture.cloudEnabled = true
        fixture.consentMissing = true
        assertEquals(HistoryReprocessBlock.CONSENT_MISSING, fixture.environment.options(saved, translate).block)
        fixture.consentMissing = false
        assertEquals(cloud, fixture.environment.options(saved, translate).routes.single().entry)
        assertEquals(CleanupStyleIntent.TRANSLATION, translate.intent)
        assertFalse(translate.fidelityGuard)
        assertTrue(translate.prompt.contains("Return only the Spanish text"))
        assertFalse(translate.prompt.contains("{{vocabulary}}"))
    }

    @Test
    fun privateAndRetentionDenialsPrecedeSourceRead() {
        val fixture = Fixture(saved, listOf(cloud))
        val plan = fixture.environment.options(saved, translate).routes.single()
        val session = HistoryReprocessSession(saved, fixture.environment)
        val attempt = session.begin(plan)!!
        fixture.reads = 0
        fixture.privateMode = true
        assertEquals(HistoryReprocessBlock.PRIVATE, session.invalidReason(attempt))
        assertEquals(HistoryReprocessBlock.PRIVATE, fixture.environment.sourceDenial(saved))
        fixture.retention = false
        assertEquals(HistoryReprocessBlock.PRIVATE, fixture.environment.sourceDenial(saved))
        fixture.privateMode = false
        assertEquals(HistoryReprocessBlock.RETENTION_OFF, session.invalidReason(attempt))
        assertEquals(0, fixture.reads)
        assertNull(fixture.environment.sourceDenial(saved))
        assertEquals(1, fixture.reads)
    }

    @Test
    fun duplicateSelectionAndConfirmationAreRejectedAndCancellationSurvivesHolderReset() {
        val fixture = Fixture(saved, listOf(cloud))
        val plan = fixture.environment.options(saved, cleanup).routes.single()
        val session = HistoryReprocessSession(saved, fixture.environment)
        val first = session.begin(plan)!!
        assertNull(session.begin(plan))
        assertTrue(session.confirm(first))
        assertFalse(session.confirm(first))
        session.cancel()
        first.holder.beginWork()
        assertFalse(first.holder.isCancelled)
        val second = session.begin(plan)!!
        assertNotSame(first.holder, second.holder)
        assertFalse(session.finish(first))
        assertTrue(session.finish(second))
    }

    @Test
    fun confirmationBindsFullConfigurationCredentialAndSource() {
        val fixture = Fixture(saved, listOf(cloud))
        val plan = fixture.environment.options(saved, translate).routes.single()
        val session = HistoryReprocessSession(saved, fixture.environment)
        val attempt = session.begin(plan)!!
        fixture.entries = listOf(cloud.copy(model = "changed-on-same-host"))
        assertEquals(HistoryReprocessBlock.ROUTE_CHANGED, session.invalidReason(attempt))
        assertFalse(session.confirm(attempt))
        fixture.entries = listOf(cloud)
        assertTrue(session.confirm(attempt))
        fixture.credential = "different-synthetic-key"
        assertEquals(HistoryReprocessBlock.ROUTE_CHANGED, session.invalidReason(attempt))
        fixture.credential = "synthetic-key"
        fixture.languages = emptyList()
        assertEquals(HistoryReprocessBlock.ROUTE_CHANGED, session.invalidReason(attempt))
        fixture.languages = listOf(spanish)
        fixture.saved = saved.copy(cleanedText = "Changed saved version")
        assertEquals(HistoryReprocessBlock.SOURCE_REMOVED, session.invalidReason(attempt))
    }

    @Test
    fun deleteOrEvictionInvalidatesLateResult() {
        val fixture = Fixture(saved, listOf(local))
        val plan = fixture.environment.options(saved, cleanup).routes.single()
        val session = HistoryReprocessSession(saved, fixture.environment)
        val attempt = session.begin(plan)!!
        assertTrue(session.confirm(attempt))
        fixture.saved = null
        assertEquals(HistoryReprocessBlock.SOURCE_REMOVED, session.invalidReason(attempt))
    }

    @Test
    fun disclosedHostsUseExecutorEndpointsIncludingFixedProviderUrls() {
        val override = "https://synthetic.example/v1"
        val entries = ProviderKind.entries.filter { it != ProviderKind.LOCAL }
            .map { ProviderChainEntry(it, "test", override, id = it.name) }
        val fixture = Fixture(saved, entries)
        val hosts = fixture.environment.options(saved, translate).routes.associate { it.entry.kind to it.endpoint!!.host }
        assertEquals("synthetic.example", hosts[ProviderKind.OPENAI])
        assertEquals("generativelanguage.googleapis.com", hosts[ProviderKind.GEMINI])
        assertEquals("api.anthropic.com", hosts[ProviderKind.ANTHROPIC])
        if (OmniRoute.isConfigured) {
            assertEquals(PostProcessor.destinationHost(OmniRoute.BASE_URL), hosts[ProviderKind.OMNIROUTE])
        } else {
            assertNull(hosts[ProviderKind.OMNIROUTE])
        }
        fixture.entries = listOf(cloud.copy(baseUrlOverride = "broken"))
        assertTrue(fixture.environment.options(saved, translate).routes.isEmpty())
    }

    @Test
    fun omniRouteEndpointIsNullWhenUnconfiguredOrInvalidAndUsesConfiguredGateway() {
        val omni = ProviderChainEntry(ProviderKind.OMNIROUTE, "claude/claude-sonnet-4-6", id = "omni")
        assertNull(historyReprocessEndpoint(omni, omniRouteBaseUrl = ""))
        assertNull(historyReprocessEndpoint(omni, omniRouteBaseUrl = "   "))
        assertNull(historyReprocessEndpoint(omni, omniRouteBaseUrl = "not a url"))
        assertEquals(
            "https://gateway.example/v1/chat/completions",
            historyReprocessEndpoint(omni, omniRouteBaseUrl = "https://gateway.example/v1")?.toString(),
        )
    }
}
