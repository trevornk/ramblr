package com.trevornk.ramblr

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Pure-logic coverage for [ProviderCredentialStore]'s pref-key mapping -- the encrypted-prefs
 *  parts need a real Context/Keystore and can't be JVM-tested. */
class ProviderCredentialStoreTest {

    @Test fun `each non-local provider kind maps to its own distinct legacy pref key`() {
        val nonLocal = ProviderKind.values().filter { it != ProviderKind.LOCAL }
        val keys = nonLocal.map { ProviderCredentialStore.legacyPrefKeyFor(it) }
        assertEquals(keys.size, keys.toSet().size)
        assertEquals("openai_key", ProviderCredentialStore.legacyPrefKeyFor(ProviderKind.OPENAI))
        assertEquals("anthropic_key", ProviderCredentialStore.legacyPrefKeyFor(ProviderKind.ANTHROPIC))
        assertEquals("gemini_key", ProviderCredentialStore.legacyPrefKeyFor(ProviderKind.GEMINI))
        assertEquals("omniroute_key", ProviderCredentialStore.legacyPrefKeyFor(ProviderKind.OMNIROUTE))
    }

    @Test fun `local has no legacy credential slot`() {
        assertEquals(null, ProviderCredentialStore.legacyPrefKeyFor(ProviderKind.LOCAL))
    }

    @Test fun `two distinct entry ids map to two distinct pref keys (#273)`() {
        val keyA = ProviderCredentialStore.entryPrefKeyFor("entry-a")
        val keyB = ProviderCredentialStore.entryPrefKeyFor("entry-b")
        assertTrue(keyA != null && keyB != null && keyA != keyB)
    }

    @Test fun `a blank entry id has no pref key`() {
        assertEquals(null, ProviderCredentialStore.entryPrefKeyFor(""))
    }

    @Test fun `maskForDisplay is blank for a blank value`() {
        assertEquals("", ProviderCredentialStore.maskForDisplay(""))
    }

    @Test fun `maskForDisplay shows only the last 4 characters for a long value`() {
        assertEquals("***cdef", ProviderCredentialStore.maskForDisplay("sk-abcdef"))
    }

    @Test fun `maskForDisplay does not crash on a short value`() {
        assertEquals("***", ProviderCredentialStore.maskForDisplay("ab"))
    }

    // --- canUseLegacyKey predicate table ---

    @Test fun `canUseLegacyKey allows default and equivalent explicit OpenAI base URLs`() {
        val allowed = listOf(
            null,
            "",
            "   ",
            "https://api.openai.com/v1",
            "https://api.openai.com/v1/",
            "https://API.OPENAI.COM/v1/",
            "https://api.openai.com:443/v1",
            "https://api.openai.com:443/v1/",
            // normalizeBaseUrl returns null for inputs java.net.URI rejects, and the executor
            // then falls back to PostProcessor.DEFAULT_BASE_URL (api.openai.com).
            "not a url",
        )
        allowed.forEach { override ->
            assertTrue(
                "expected allowed for OPENAI baseUrlOverride=$override",
                ProviderCredentialStore.canUseLegacyKey(ProviderKind.OPENAI, override),
            )
        }
    }

    @Test fun `canUseLegacyKey rejects non-default, insecure, spoofed, and OkHttp-unparsable OpenAI URLs`() {
        val denied = listOf(
            "http://api.openai.com/v1",
            "https://api.openai.com:8443/v1",
            "https://api.groq.com/openai/v1",
            "https://openrouter.ai/api/v1",
            "https://api.openai.com.evil.com/v1",
            "https://api.openai.com@evil.com/v1",
            "https://api.openai.com:443@evil.com/v1",
            "https://user:pass@api.openai.com/v1",
            // Passes java.net.URI in normalizeBaseUrl, rejected by OkHttp toHttpUrlOrNull().
            "https://api.openai.com:99999/v1",
        )
        denied.forEach { override ->
            assertFalse(
                "expected denied for OPENAI baseUrlOverride=$override",
                ProviderCredentialStore.canUseLegacyKey(ProviderKind.OPENAI, override),
            )
        }
    }

    @Test fun `canUseLegacyKey allows non-OPENAI kinds regardless of baseUrlOverride`() {
        ProviderKind.values()
            .filter { it != ProviderKind.OPENAI }
            .forEach { kind ->
                assertTrue(ProviderCredentialStore.canUseLegacyKey(kind, "https://api.groq.com/openai/v1"))
                assertTrue(ProviderCredentialStore.canUseLegacyKey(kind, "https://api.openai.com:99999/v1"))
            }
    }
}
