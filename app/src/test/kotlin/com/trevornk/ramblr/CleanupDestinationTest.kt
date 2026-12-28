package com.trevornk.ramblr

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class CleanupDestinationTest {

    private fun chain(vararg entries: ProviderChainEntry) = ProviderChain(entries.toList())

    @Test fun `first cloud entry skips the LOCAL floor (M9)`() {
        val c = chain(
            ProviderChainEntry(ProviderKind.LOCAL, "model-a"),
            ProviderChainEntry(ProviderKind.GEMINI, "gemini-2.5-flash"),
        )
        assertEquals(ProviderKind.GEMINI, CleanupDestination.firstCloudEntry(c)?.kind)
    }

    @Test fun `a local-only chain has no cloud entry`() {
        assertNull(CleanupDestination.firstCloudEntry(chain(ProviderChainEntry(ProviderKind.LOCAL, "m"))))
    }

    @Test fun `consent hosts summary names the real provider, not always OpenAI (M9)`() {
        val gemini = chain(ProviderChainEntry(ProviderKind.GEMINI, "gemini-2.5-flash"))
        assertEquals("generativelanguage.googleapis.com", CleanupDestination.consentHostsSummary(gemini))
        val anthropic = chain(ProviderChainEntry(ProviderKind.ANTHROPIC, "claude-haiku-4-5"))
        assertEquals("api.anthropic.com", CleanupDestination.consentHostsSummary(anthropic))
    }

    @Test fun `consent hosts summary falls back to the OpenAI default when no cloud entry exists`() {
        assertEquals("api.openai.com", CleanupDestination.consentHostsSummary(chain(ProviderChainEntry(ProviderKind.LOCAL, "m"))))
    }

    @Test fun `cloud subtitle detail names the provider and model (M9)`() {
        val c = chain(ProviderChainEntry(ProviderKind.GEMINI, "gemini-2.5-flash"))
        assertEquals("Gemini · gemini-2.5-flash", CleanupDestination.cloudSubtitleDetail(c))
    }

    @Test fun `cloud subtitle detail fills a blank model with the provider default`() {
        val c = chain(ProviderChainEntry(ProviderKind.OPENAI, ""))
        assertEquals("OpenAI · gpt-5.4-mini", CleanupDestination.cloudSubtitleDetail(c))
    }

    @Test fun `an OpenAI base URL override reflects the overridden host`() {
        val c = ProviderChainEntry(ProviderKind.OPENAI, "gpt-4o-mini", baseUrlOverride = "https://proxy.example.com/v1")
        assertEquals("proxy.example.com", CleanupDestination.hostFor(c))
    }

    @Test fun `non-OpenAI base URL overrides are ignored so consent matches the real endpoint`() {
        val anthropic = ProviderChainEntry(ProviderKind.ANTHROPIC, "claude-haiku-4-5", baseUrlOverride = "https://ignored.example.com/v1")
        val gemini = ProviderChainEntry(ProviderKind.GEMINI, "gemini-2.5-flash", baseUrlOverride = "https://ignored.example.com/v1")
        val omni = ProviderChainEntry(ProviderKind.OMNIROUTE, "m", baseUrlOverride = "https://ignored.example.com/v1")
        assertEquals("api.anthropic.com", CleanupDestination.hostFor(anthropic))
        assertEquals("generativelanguage.googleapis.com", CleanupDestination.hostFor(gemini))
        val expectedOmniHost = if (OmniRoute.isConfigured) {
            PostProcessor.destinationHost(OmniRoute.BASE_URL)
        } else {
            CleanupDestination.UNCONFIGURED_OMNIROUTE_HOST
        }
        assertEquals(expectedOmniHost, CleanupDestination.hostFor(omni))
    }

    @Test fun `unconfigured or invalid OmniRoute never reports api openai com`() {
        val omni = ProviderChainEntry(ProviderKind.OMNIROUTE, "claude/claude-sonnet-4-6")
        val omniOnly = chain(omni)
        val omniThenAnthropic = chain(omni, ProviderChainEntry(ProviderKind.ANTHROPIC, "claude-haiku-4-5"))
        for (badUrl in listOf("", "   ", "not a url")) {
            assertEquals(CleanupDestination.UNCONFIGURED_OMNIROUTE_HOST, CleanupDestination.hostFor(omni, badUrl))
            assertEquals(emptyList<String>(), CleanupDestination.cloudHosts(omniOnly, badUrl))
            assertEquals(CleanupDestination.UNCONFIGURED_OMNIROUTE_HOST, CleanupDestination.consentHostsSummary(omniOnly, badUrl))
            assertEquals(listOf("api.anthropic.com"), CleanupDestination.cloudHosts(omniThenAnthropic, badUrl))
            assertEquals("api.anthropic.com", CleanupDestination.consentHostsSummary(omniThenAnthropic, badUrl))
        }
        val configuredUrl = "https://gateway.example/v1"
        assertEquals("gateway.example", CleanupDestination.hostFor(omni, configuredUrl))
        assertEquals(listOf("gateway.example"), CleanupDestination.cloudHosts(omniOnly, configuredUrl))
        assertEquals("gateway.example", CleanupDestination.consentHostsSummary(omniOnly, configuredUrl))
        assertEquals(listOf("gateway.example", "api.anthropic.com"), CleanupDestination.cloudHosts(omniThenAnthropic, configuredUrl))
        assertEquals("gateway.example, api.anthropic.com", CleanupDestination.consentHostsSummary(omniThenAnthropic, configuredUrl))
    }

    @Test fun `first cloud transcription skips LOCAL and cleanup-only providers (M9)`() {
        val c = chain(
            ProviderChainEntry(ProviderKind.LOCAL, "m"),
            ProviderChainEntry(ProviderKind.ANTHROPIC, "claude-haiku-4-5"), // cleanup-only, can't transcribe
            ProviderChainEntry(ProviderKind.OPENAI, "whisper-1"),
        )
        assertEquals(ProviderKind.OPENAI, CleanupDestination.firstCloudTranscription(c)?.kind)
    }

    @Test fun `no cloud transcription entry when only cleanup-only providers are present`() {
        val c = chain(ProviderChainEntry(ProviderKind.ANTHROPIC, "claude-haiku-4-5"))
        assertNull(CleanupDestination.firstCloudTranscription(c))
    }

    @Test fun `cloud transcription subtitle detail names the provider and model (#101)`() {
        // transcriptionModel set explicitly -- with it null this only tested the default
        // fallback (and silently depended on DEFAULT_MODEL happening to be gpt-4o-transcribe,
        // which broke when the default moved to gpt-transcribe on 2026-07-31).
        val c = chain(ProviderChainEntry(ProviderKind.OPENAI, "gpt-5.4-nano", transcriptionModel = "gpt-4o-transcribe"))
        assertEquals("OpenAI · gpt-4o-transcribe", CleanupDestination.cloudTranscriptionSubtitleDetail(c))
    }

    @Test fun `cloud transcription subtitle detail fills a blank model with the transcription default, not the cleanup default (#101)`() {
        val c = chain(ProviderChainEntry(ProviderKind.OPENAI, ""))
        assertEquals("OpenAI · ${TranscriberClient.DEFAULT_MODEL}", CleanupDestination.cloudTranscriptionSubtitleDetail(c))
    }

    @Test fun `cloud transcription subtitle detail uses Gemini's transcription default, not its cleanup default (#101)`() {
        val c = chain(ProviderChainEntry(ProviderKind.GEMINI, ""))
        assertEquals("Gemini · ${GeminiTranscriberClient.DEFAULT_MODEL}", CleanupDestination.cloudTranscriptionSubtitleDetail(c))
    }

    @Test fun `cloud transcription subtitle detail skips a cleanup-only entry and falls back to the default when no transcription-capable entry exists (#101)`() {
        val c = chain(ProviderChainEntry(ProviderKind.ANTHROPIC, "claude-haiku-4-5"))
        assertEquals("OpenAI · ${TranscriberClient.DEFAULT_MODEL}", CleanupDestination.cloudTranscriptionSubtitleDetail(c))
    }
}

class CanFallBackToCloudCleanupTest {
    private fun chain(vararg entries: ProviderChainEntry) = ProviderChain(entries.toList())

    @Test fun `true when a configured cloud entry exists (M14)`() {
        val c = chain(
            ProviderChainEntry(ProviderKind.LOCAL, "m"),
            ProviderChainEntry(ProviderKind.GEMINI, "gemini-2.5-flash"),
        )
        assertEquals(true, canFallBackToCloudCleanup(c) { it.kind == ProviderKind.GEMINI })
    }

    @Test fun `false when the only cloud entry is unconfigured (M14)`() {
        val c = chain(ProviderChainEntry(ProviderKind.GEMINI, "gemini-2.5-flash"))
        assertEquals(false, canFallBackToCloudCleanup(c) { false })
    }

    @Test fun `a local-only chain falls back on the OpenAI default the Cloud switch would seed`() {
        val local = chain(ProviderChainEntry(ProviderKind.LOCAL, "m"))
        assertEquals(true, canFallBackToCloudCleanup(local) { it.kind == ProviderKind.OPENAI })
        assertEquals(false, canFallBackToCloudCleanup(local) { false })
    }

    // --- #274: subtitles/consent must name the entry the resolver would actually use ---

    @Test fun `disabled entries are skipped for both cleanup and transcription destinations`() {
        val c = chain(
            ProviderChainEntry(ProviderKind.OPENAI, "gpt-5.4-mini", enabled = false),
            ProviderChainEntry(ProviderKind.GEMINI, "gemini-2.5-flash"),
        )
        assertEquals(ProviderKind.GEMINI, CleanupDestination.firstCloudEntry(c)?.kind)
        assertEquals(ProviderKind.GEMINI, CleanupDestination.firstCloudTranscription(c)?.kind)
        assertEquals("generativelanguage.googleapis.com", CleanupDestination.consentHostsSummary(c))
    }

    @Test fun `per-task opt-outs pick different destinations per task`() {
        val c = chain(
            ProviderChainEntry(ProviderKind.OPENAI, "gpt-5.4-mini", useForCleanup = false),
            ProviderChainEntry(ProviderKind.GEMINI, "gemini-2.5-flash", useForTranscription = false),
        )
        assertEquals(ProviderKind.GEMINI, CleanupDestination.firstCloudEntry(c)?.kind)
        assertEquals(ProviderKind.OPENAI, CleanupDestination.firstCloudTranscription(c)?.kind)
    }

    @Test fun `a chain whose cloud entries are all disabled has no cloud destination`() {
        val c = chain(
            ProviderChainEntry(ProviderKind.OPENAI, "gpt-5.4-mini", enabled = false),
            ProviderChainEntry(ProviderKind.LOCAL, "m"),
        )
        assertNull(CleanupDestination.firstCloudEntry(c))
        assertNull(CleanupDestination.firstCloudTranscription(c))
    }

    @Test fun `cloudHosts lists all distinct cloud hosts in failover order skipping local and disabled entries`() {
        val c = chain(
            ProviderChainEntry(ProviderKind.LOCAL, "m"),
            ProviderChainEntry(ProviderKind.OPENAI, "gpt-5.4-mini", enabled = false),
            ProviderChainEntry(ProviderKind.OPENAI, "gpt-4o-mini", useForCleanup = false),
            ProviderChainEntry(ProviderKind.OPENAI, "gpt-5.4-mini"),
            ProviderChainEntry(ProviderKind.OPENAI, "gpt-4o-mini"), // duplicate host api.openai.com
            ProviderChainEntry(ProviderKind.OPENAI, "llama-3", baseUrlOverride = "https://api.groq.com/openai/v1"),
            ProviderChainEntry(ProviderKind.ANTHROPIC, "claude-haiku-4-5"),
            ProviderChainEntry(ProviderKind.GEMINI, "gemini-2.5-flash"),
        )
        assertEquals(
            listOf(
                "api.openai.com",
                "api.groq.com",
                "api.anthropic.com",
                "generativelanguage.googleapis.com",
            ),
            CleanupDestination.cloudHosts(c),
        )
        assertEquals(
            "api.openai.com, api.groq.com, api.anthropic.com, generativelanguage.googleapis.com",
            CleanupDestination.consentHostsSummary(c),
        )
    }

    @Test fun `consentHostsSummary falls back to default OpenAI host when local-only`() {
        val c = chain(ProviderChainEntry(ProviderKind.LOCAL, "m"))
        assertEquals(emptyList<String>(), CleanupDestination.cloudHosts(c))
        assertEquals("api.openai.com", CleanupDestination.consentHostsSummary(c))
    }

    @Test fun `selectionVoiceCloudSubtitleFor names all distinct fallback hosts`() {
        val multi = SelectionVoiceCloudPlan.Ready(
            chain(
                ProviderChainEntry(ProviderKind.OPENAI, "gpt-5.4-mini"),
                ProviderChainEntry(ProviderKind.ANTHROPIC, "claude-haiku-4-5"),
                ProviderChainEntry(ProviderKind.OPENAI, "gpt-4o-mini"),
            )
        )
        val onMulti = CloudProviderActivity.selectionVoiceCloudSubtitleFor(consentGranted = true, plan = multi)
        assertEquals(
            "On — may send selected text and your spoken edit to api.openai.com, api.anthropic.com (in fallback order)",
            onMulti,
        )
        val offMulti = CloudProviderActivity.selectionVoiceCloudSubtitleFor(consentGranted = false, plan = multi)
        assertEquals(
            "Off — Ramblr will ask before sending selected text to api.openai.com, api.anthropic.com",
            offMulti,
        )

        val single = SelectionVoiceCloudPlan.Ready(
            chain(ProviderChainEntry(ProviderKind.GEMINI, "gemini-2.5-flash"))
        )
        assertEquals(
            "On — sends selected text and your spoken edit to generativelanguage.googleapis.com",
            CloudProviderActivity.selectionVoiceCloudSubtitleFor(consentGranted = true, plan = single),
        )
    }
}
