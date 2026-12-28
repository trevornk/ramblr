package com.trevornk.ramblr

import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Covers [NetworkWarmup.hostsToWarm], the pure part of the pre-warm fix (#100 perceived-latency
 * follow-up): given the resolved transcription candidates and effective cleanup chain for a
 * dictation, it must return exactly the distinct cloud hostnames a real call could hit -- no
 * more (that would waste a handshake on a host nothing will call, and #168 showed "waste" can
 * mean "contact a proprietary service the user opted out of"), no less (that would leave the
 * real call to pay full DNS+TLS cold).
 */
class NetworkWarmupTest {
    private fun entry(kind: ProviderKind, model: String = "m", baseUrlOverride: String? = null) =
        ProviderChainEntry(kind, model, baseUrlOverride)

    /** Default for the pre-#168 cases: every provider has a key, so gating changes nothing. */
    private val allKeysPresent: (ProviderChainEntry) -> Boolean = { true }

    @Test fun `maps each cloud provider kind to its default host`() {
        val hosts = NetworkWarmup.hostsToWarm(
            transcriptionCandidates = listOf(entry(ProviderKind.OPENAI)),
            cleanupChain = ProviderChain(listOf(entry(ProviderKind.ANTHROPIC), entry(ProviderKind.GEMINI))),
            hasCredential = allKeysPresent,
        )
        assertEquals(
            setOf("api.openai.com", "api.anthropic.com", "generativelanguage.googleapis.com"),
            hosts,
        )
    }

    @Test fun `LOCAL entries contribute no host`() {
        val hosts = NetworkWarmup.hostsToWarm(
            transcriptionCandidates = listOf(entry(ProviderKind.LOCAL)),
            cleanupChain = ProviderChain(listOf(entry(ProviderKind.LOCAL))),
            hasCredential = allKeysPresent,
        )
        assertEquals(emptySet<String>(), hosts)
    }

    @Test fun `duplicate hosts across transcription and cleanup are deduped`() {
        val hosts = NetworkWarmup.hostsToWarm(
            transcriptionCandidates = listOf(entry(ProviderKind.OPENAI)),
            cleanupChain = ProviderChain(listOf(entry(ProviderKind.OPENAI), entry(ProviderKind.OPENAI, "other-model"))),
            hasCredential = allKeysPresent,
        )
        assertEquals(setOf("api.openai.com"), hosts)
    }

    @Test fun `baseUrlOverride wins over the provider's default host`() {
        val hosts = NetworkWarmup.hostsToWarm(
            transcriptionCandidates = emptyList(),
            cleanupChain = ProviderChain(listOf(entry(ProviderKind.OPENAI, baseUrlOverride = "https://my-proxy.example.com/v1"))),
            hasCredential = allKeysPresent,
        )
        assertEquals(setOf("my-proxy.example.com"), hosts)
    }

    @Test fun `empty chains warm nothing`() {
        val hosts = NetworkWarmup.hostsToWarm(
            transcriptionCandidates = emptyList(),
            cleanupChain = ProviderChain(emptyList()),
            hasCredential = allKeysPresent,
        )
        assertEquals(emptySet<String>(), hosts)
    }

    @Test fun `OMNIROUTE warms OmniRoute BASE_URL's host when configured, otherwise contributes nothing`() {
        // Regression test for #110: OMNIROUTE used to unconditionally return null here ("no fixed
        // default host to guess at"), even though OmniRoute.BASE_URL (from local.properties via
        // BuildConfig, see OmniRoute.kt) is a real, build-time-known host once a dev configures
        // one. This repo is public and CI never sets OMNIROUTE_BASE_URL, so OmniRoute.isConfigured
        // is false in this test run -- mirroring OmniRouteTest, this pins the contract against
        // OmniRoute.isConfigured itself rather than a hardcoded assumption about its value, so the
        // same test is correct here and for any dev with a real local.properties override.
        //
        // NOTE: because isConfigured is false on CI, this case alone asserts emptySet() and passes
        // against the unfixed `-> null` too -- it cannot catch a regression in the environment that
        // actually gates merges. The override case below is the one with real teeth on CI; keep
        // both, since only this one pins the BuildConfig-sourced branch a configured dev hits.
        val hosts = NetworkWarmup.hostsToWarm(
            transcriptionCandidates = emptyList(),
            cleanupChain = ProviderChain(listOf(entry(ProviderKind.OMNIROUTE))),
            hasCredential = allKeysPresent,
        )
        val expected = if (OmniRoute.isConfigured) {
            setOfNotNull(OmniRoute.BASE_URL.toHttpUrlOrNull()?.host)
        } else {
            emptySet()
        }
        assertEquals(expected, hosts)
    }

    // ---- #168: credential gating ----

    /**
     * The exact scenario F-Droid review reproduced on a Redmi Note 8T against 1.0.24
     * (fdroiddata!42401): Local mode, cleanup off, no API key -- and yet every dictation opened a
     * TLS connection to api.openai.com. The chain still carries its OPENAI entry (capability
     * filtering keeps it; only a credential check removes it), so this is the shape that leaked.
     */
    @Test fun `no host is warmed for a provider with no credential configured`() {
        val hosts = NetworkWarmup.hostsToWarm(
            transcriptionCandidates = listOf(entry(ProviderKind.OPENAI), entry(ProviderKind.LOCAL)),
            cleanupChain = ProviderChain(listOf(entry(ProviderKind.LOCAL))),
            hasCredential = { false },
        )
        assertEquals(emptySet<String>(), hosts)
    }

    /** #100 must not regress: a user who HAS configured a key still gets the pre-warm. */
    @Test fun `a provider with a credential is still warmed`() {
        val hosts = NetworkWarmup.hostsToWarm(
            transcriptionCandidates = listOf(entry(ProviderKind.OPENAI)),
            cleanupChain = ProviderChain(emptyList()),
            hasCredential = { it.kind == ProviderKind.OPENAI },
        )
        assertEquals(setOf("api.openai.com"), hosts)
    }

    /** Gating is per-entry, not all-or-nothing: the keyed provider warms, the keyless one doesn't. */
    @Test fun `only the credentialed provider is warmed in a mixed chain`() {
        val hosts = NetworkWarmup.hostsToWarm(
            transcriptionCandidates = listOf(entry(ProviderKind.OPENAI)),
            cleanupChain = ProviderChain(listOf(entry(ProviderKind.GEMINI), entry(ProviderKind.ANTHROPIC))),
            hasCredential = { it.kind == ProviderKind.GEMINI },
        )
        assertEquals(setOf("generativelanguage.googleapis.com"), hosts)
    }

    /**
     * A self-hosted proxy still carries the provider's Authorization header, so the real call is
     * skipped without a key for exactly the same reason -- the override host must not be warmed
     * either. Without this, pointing at a proxy would reopen the leak through a different host.
     */
    @Test fun `baseUrlOverride does not bypass the credential gate`() {
        val hosts = NetworkWarmup.hostsToWarm(
            transcriptionCandidates = emptyList(),
            cleanupChain = ProviderChain(listOf(entry(ProviderKind.OPENAI, baseUrlOverride = "https://my-proxy.example.com/v1"))),
            hasCredential = { false },
        )
        assertEquals(emptySet<String>(), hosts)
    }

    /** LOCAL has no credential slot at all, so it must never be filtered out by the gate. */
    @Test fun `LOCAL is unaffected by the credential gate`() {
        val hosts = NetworkWarmup.hostsToWarm(
            transcriptionCandidates = listOf(entry(ProviderKind.LOCAL), entry(ProviderKind.OPENAI)),
            cleanupChain = ProviderChain(listOf(entry(ProviderKind.LOCAL))),
            hasCredential = { false },
        )
        assertEquals(emptySet<String>(), hosts)
    }

    /** Two same-kind entries with different credential state (#274) are told apart: only the
     *  configured one's host is warmed, proven by giving them different base URLs so their hosts
     *  are distinguishable. */
    @Test fun `two same-kind entries with different credential state are told apart`() {
        val configured = entry(ProviderKind.OPENAI, baseUrlOverride = "https://configured.example.com/v1")
        val unconfigured = entry(ProviderKind.OPENAI, baseUrlOverride = "https://unconfigured.example.com/v1")
        val hosts = NetworkWarmup.hostsToWarm(
            transcriptionCandidates = emptyList(),
            cleanupChain = ProviderChain(listOf(configured, unconfigured)),
            hasCredential = { it === configured },
        )
        assertEquals(setOf("configured.example.com"), hosts)
    }

    // ---- Mode matrix for hostsToWarmForDictation ----

    private fun fullChain() = ProviderChain(
        listOf(
            entry(ProviderKind.LOCAL, "local-model"),
            entry(ProviderKind.OPENAI, "gpt-5.4-mini"),
            entry(ProviderKind.ANTHROPIC, "claude-haiku-4-5"),
            entry(ProviderKind.GEMINI, "gemini-2.5-flash"),
        )
    )

    private fun hostsFor(
        chain: ProviderChain = fullChain(),
        useLocalTranscription: Boolean = true,
        allowCloudFallback: Boolean = false,
        allowLocalFallback: Boolean = true,
        postProcessingEnabled: Boolean = false,
        cloudCleanupEnabled: Boolean = false,
        styleIntent: CleanupStyleIntent = CleanupStyleIntent.NATURAL,
        translationTarget: String? = null,
        translationConsentMissing: Boolean = false,
        cleanupConsentMissing: Boolean = translationConsentMissing,
        hasCredential: (ProviderChainEntry) -> Boolean = allKeysPresent,
        hasCleanupCredential: (ProviderChainEntry) -> Boolean = hasCredential,
        cloudLiveAllowed: Boolean = false,
    ): Set<String> = NetworkWarmup.hostsToWarmForDictation(
        chain = chain,
        useLocalTranscription = useLocalTranscription,
        allowCloudFallback = allowCloudFallback,
        allowLocalFallback = allowLocalFallback,
        postProcessingEnabled = postProcessingEnabled,
        cloudCleanupEnabled = cloudCleanupEnabled,
        styleIntent = styleIntent,
        translationTarget = translationTarget,
        translationConsentMissing = translationConsentMissing,
        hasCredential = hasCredential,
        hasCleanupCredential = hasCleanupCredential,
        cloudLiveAllowed = cloudLiveAllowed,
        cleanupConsentMissing = cleanupConsentMissing,
    )

    @Test fun `local mode with cleanup off and cloud fallback off warms nothing even with saved keys`() {
        assertEquals(emptySet<String>(), hostsFor())
    }

    @Test fun `local mode with local cleanup on and cloud fallback off warms nothing even with saved keys`() {
        assertEquals(emptySet<String>(), hostsFor(postProcessingEnabled = true, cloudCleanupEnabled = false))
    }

    @Test fun `local mode with cleanup off and cloud fallback on warms only transcription hosts`() {
        // Anthropic is cleanup-only and must not be warmed for transcription.
        assertEquals(
            setOf("api.openai.com", "generativelanguage.googleapis.com"),
            hostsFor(allowCloudFallback = true),
        )
    }

    @Test fun `local mode with cloud cleanup on and post-processing off warms nothing`() {
        assertEquals(
            emptySet<String>(),
            hostsFor(postProcessingEnabled = false, cloudCleanupEnabled = true),
        )
    }

    @Test fun `local mode with cloud cleanup on and post-processing on warms cleanup hosts only`() {
        val chain = ProviderChain(
            listOf(
                entry(ProviderKind.LOCAL),
                entry(ProviderKind.OPENAI, baseUrlOverride = "https://stt-only.example.com/v1").copy(useForCleanup = false),
                entry(ProviderKind.ANTHROPIC),
            )
        )
        assertEquals(
            setOf("api.anthropic.com"),
            hostsFor(chain = chain, postProcessingEnabled = true, cloudCleanupEnabled = true),
        )
    }

    @Test fun `local mode with cloud cleanup on and VERBATIM style warms nothing`() {
        assertEquals(
            emptySet<String>(),
            hostsFor(
                postProcessingEnabled = true,
                cloudCleanupEnabled = true,
                styleIntent = CleanupStyleIntent.VERBATIM,
            ),
        )
    }

    @Test fun `cloud transcription with cleanup off warms only transcription hosts`() {
        assertEquals(
            setOf("api.openai.com", "generativelanguage.googleapis.com"),
            hostsFor(useLocalTranscription = false, postProcessingEnabled = false, cloudCleanupEnabled = false),
        )
    }

    @Test fun `cloud transcription with cloud cleanup on and post-processing on warms both`() {
        assertEquals(
            setOf("api.openai.com", "api.anthropic.com", "generativelanguage.googleapis.com"),
            hostsFor(useLocalTranscription = false, postProcessingEnabled = true, cloudCleanupEnabled = true),
        )
    }

    @Test fun `cloud transcription with local cleanup on warms only transcription hosts`() {
        assertEquals(
            setOf("api.openai.com", "generativelanguage.googleapis.com"),
            hostsFor(useLocalTranscription = false, postProcessingEnabled = true, cloudCleanupEnabled = false),
        )
    }

    @Test fun `translation warms cloud cleanup hosts even when AI cleanup is off`() {
        assertEquals(
            setOf("api.openai.com", "api.anthropic.com", "generativelanguage.googleapis.com"),
            hostsFor(
                postProcessingEnabled = false,
                cloudCleanupEnabled = true,
                translationTarget = "German",
                translationConsentMissing = false,
            ),
        )
    }

    @Test fun `translation does not warm when style is VERBATIM`() {
        assertEquals(
            emptySet<String>(),
            hostsFor(
                postProcessingEnabled = true,
                cloudCleanupEnabled = true,
                styleIntent = CleanupStyleIntent.VERBATIM,
                translationTarget = "German",
                translationConsentMissing = false,
            ),
        )
    }

    @Test fun `translation does not warm when consent is missing and cleanup is off`() {
        assertEquals(
            emptySet<String>(),
            hostsFor(
                postProcessingEnabled = false,
                cloudCleanupEnabled = true,
                translationTarget = "German",
                translationConsentMissing = true,
            ),
        )
    }

    @Test fun `translation does not warm when cloud cleanup is disabled`() {
        assertEquals(
            emptySet<String>(),
            hostsFor(
                postProcessingEnabled = false,
                cloudCleanupEnabled = false,
                translationTarget = "German",
                translationConsentMissing = false,
            ),
        )
    }

    @Test fun `when on-device consent is missing and cleanup is on, cleanup hosts do not warm`() {
        assertEquals(
            emptySet<String>(),
            hostsFor(
                useLocalTranscription = true,
                postProcessingEnabled = true,
                cloudCleanupEnabled = true,
                translationTarget = "German",
                translationConsentMissing = true,
                cleanupConsentMissing = true,
            ),
        )
    }

    @Test fun `local mode with cloud cleanup on and consent missing warms no cleanup hosts`() {
        assertEquals(
            emptySet<String>(),
            hostsFor(
                useLocalTranscription = true,
                allowCloudFallback = false,
                postProcessingEnabled = true,
                cloudCleanupEnabled = true,
                cleanupConsentMissing = true,
            ),
        )
    }

    @Test fun `local mode with cloud fallback on and consent missing warms only transcription hosts`() {
        assertEquals(
            setOf("api.openai.com", "generativelanguage.googleapis.com"),
            hostsFor(
                useLocalTranscription = true,
                allowCloudFallback = true,
                postProcessingEnabled = true,
                cloudCleanupEnabled = true,
                cleanupConsentMissing = true,
            ),
        )
    }

    @Test fun `cloud mode with cloud cleanup on still warms cleanup hosts even when consent flag is unset`() {
        assertEquals(
            setOf("api.openai.com", "api.anthropic.com", "generativelanguage.googleapis.com"),
            hostsFor(
                useLocalTranscription = false,
                postProcessingEnabled = true,
                cloudCleanupEnabled = true,
                cleanupConsentMissing = true,
            ),
        )
    }

    @Test fun `disabled and opted-out entries are not warmed`() {
        val chain = ProviderChain(
            listOf(
                entry(ProviderKind.OPENAI, baseUrlOverride = "https://disabled.example.com/v1").copy(enabled = false),
                entry(ProviderKind.OPENAI, baseUrlOverride = "https://no-cleanup.example.com/v1").copy(useForCleanup = false),
                entry(ProviderKind.OPENAI, baseUrlOverride = "https://no-stt.example.com/v1").copy(useForTranscription = false),
            )
        )
        assertEquals(
            setOf("no-stt.example.com"),
            hostsFor(chain = chain, postProcessingEnabled = true, cloudCleanupEnabled = true),
        )
        assertEquals(
            setOf("no-cleanup.example.com"),
            hostsFor(chain = chain, useLocalTranscription = false, postProcessingEnabled = false),
        )
    }

    @Test fun `credential gating still applies to mode-selected hosts`() {
        assertEquals(
            setOf("generativelanguage.googleapis.com"),
            hostsFor(
                useLocalTranscription = false,
                postProcessingEnabled = true,
                cloudCleanupEnabled = true,
                hasCredential = { it.kind == ProviderKind.GEMINI },
            ),
        )
    }

    @Test fun `cloud live warms Gemini even when Gemini entry is opted out of batch transcription`() {
        val chain = ProviderChain(
            listOf(entry(ProviderKind.GEMINI).copy(useForTranscription = false, enabled = false))
        )
        assertEquals(
            setOf("generativelanguage.googleapis.com"),
            hostsFor(
                chain = chain,
                useLocalTranscription = false,
                hasCredential = { false },
                cloudLiveAllowed = true,
            ),
        )
        assertEquals(
            emptySet<String>(),
            hostsFor(
                chain = chain,
                useLocalTranscription = false,
                hasCredential = { false },
                cloudLiveAllowed = false,
            ),
        )
    }

    @Test fun `cleanup and translation warm entries reachable via legacy key while transcription does not`() {
        val gemini = entry(ProviderKind.GEMINI).copy(id = "g1")
        val anthropic = entry(ProviderKind.ANTHROPIC).copy(id = "a1")
        val chain = ProviderChain(listOf(gemini, anthropic))

        assertEquals(
            emptySet<String>(),
            hostsFor(
                chain = chain,
                useLocalTranscription = false,
                postProcessingEnabled = false,
                cloudCleanupEnabled = false,
                hasCredential = { false },
                hasCleanupCredential = { true },
            ),
        )
        assertEquals(
            setOf("generativelanguage.googleapis.com", "api.anthropic.com"),
            hostsFor(
                chain = chain,
                useLocalTranscription = true,
                postProcessingEnabled = true,
                cloudCleanupEnabled = true,
                hasCredential = { false },
                hasCleanupCredential = { true },
            ),
        )
        assertEquals(
            setOf("generativelanguage.googleapis.com", "api.anthropic.com"),
            hostsFor(
                chain = chain,
                useLocalTranscription = true,
                postProcessingEnabled = false,
                cloudCleanupEnabled = true,
                translationTarget = "German",
                hasCredential = { false },
                hasCleanupCredential = { true },
            ),
        )
    }

    @Test fun `single OpenAI non-translation cleanup matches pre-flight credential lookup`() {
        val openai = entry(ProviderKind.OPENAI).copy(id = "o1")
        assertEquals(
            emptySet<String>(),
            hostsFor(
                chain = ProviderChain(listOf(openai)),
                postProcessingEnabled = true,
                cloudCleanupEnabled = true,
                hasCredential = { false },
                hasCleanupCredential = { true },
            ),
        )
    }

    @Test fun `baseUrlOverride is ignored for Anthropic, Gemini, and OmniRoute`() {
        val hosts = NetworkWarmup.hostsToWarm(
            transcriptionCandidates = listOf(entry(ProviderKind.GEMINI, baseUrlOverride = "https://ignored-g.example.com/v1")),
            cleanupChain = ProviderChain(
                listOf(
                    entry(ProviderKind.ANTHROPIC, baseUrlOverride = "https://ignored-a.example.com/v1"),
                    entry(ProviderKind.OMNIROUTE, baseUrlOverride = "https://ignored-o.example.com/v1"),
                    entry(ProviderKind.OPENAI, baseUrlOverride = "https://honored.example.com/v1"),
                )
            ),
            hasCredential = allKeysPresent,
        )
        val expectedOmni = if (OmniRoute.isConfigured) {
            setOfNotNull(OmniRoute.BASE_URL.toHttpUrlOrNull()?.host)
        } else {
            emptySet()
        }
        assertEquals(
            setOf("generativelanguage.googleapis.com", "api.anthropic.com", "honored.example.com") + expectedOmni,
            hosts,
        )
    }
}
