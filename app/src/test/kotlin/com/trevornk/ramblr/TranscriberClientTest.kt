package com.trevornk.ramblr

import org.junit.Assert.*
import org.junit.Test

class TranscriberClientTest {

    @Test fun `parses success response`() {
        val r = TranscriberClient.parseResponse("""{"text": "Hello world"}""")
        assertEquals("Hello world", r.text)
        assertNull(r.error)
    }

    @Test fun `parses error response`() {
        val r = TranscriberClient.parseResponse("""{"error":{"message":"Invalid key","type":"auth"}}""")
        assertNull(r.text)
        assertEquals("Invalid key", r.error)
    }

    @Test fun `handles unknown format`() {
        val r = TranscriberClient.parseResponse("""{"foo":"bar"}""")
        assertNull(r.text)
        assertNotNull(r.error)
    }

    @Test fun `handles malformed json`() {
        val r = TranscriberClient.parseResponse("not json")
        assertNull(r.text)
        assertNotNull(r.error)
    }

    // --- transcript trimming (#140) ---
    // A trailing newline in the model's transcript was injected verbatim into the user's field,
    // leaving the cursor several lines below the dictated text (reported against Google Keep).
    // Every other transcription parser in the app already trims; this one was the exception.

    @Test fun `trailing newlines are trimmed off the transcript`() {
        val r = TranscriberClient.parseResponse("""{"text": "Hello world\n\n\n"}""")
        assertEquals("Hello world", r.text)
        assertNull(r.error)
    }

    @Test fun `leading whitespace is trimmed off the transcript`() {
        val r = TranscriberClient.parseResponse("""{"text": "  Hello world"}""")
        assertEquals("Hello world", r.text)
    }

    @Test fun `interior newlines are preserved`() {
        // Only the edges are trimmed -- a genuine multi-line dictation must survive intact.
        val r = TranscriberClient.parseResponse("""{"text": "\nline one\nline two\n"}""")
        assertEquals("line one\nline two", r.text)
    }

    // -- endpoint construction honors the base-URL override (M5) --

    @Test fun `default base url resolves to OpenAI's transcriptions endpoint`() {
        assertEquals(
            "https://api.openai.com/v1/audio/transcriptions",
            TranscriberClient.transcriptionEndpoint(PostProcessor.DEFAULT_BASE_URL),
        )
    }

    @Test fun `a proxy base url is honored, not hardcoded to api openai com (M5)`() {
        assertEquals(
            "https://proxy.example.com/v1/audio/transcriptions",
            TranscriberClient.transcriptionEndpoint("https://proxy.example.com/v1"),
        )
    }

    @Test fun `a blank base url falls back to the OpenAI default`() {
        assertEquals(
            "https://api.openai.com/v1/audio/transcriptions",
            TranscriberClient.transcriptionEndpoint(""),
        )
    }

    // -- #114: vocabulary terms as structured keywords[] vs legacy prompt --

    @Test fun `gpt-transcribe gets one keywords part per term, preserving multi-word terms`() {
        val parts = TranscriberClient.vocabularyFormParts(
            "gpt-transcribe", listOf("Solveit", "Claude Code", "Hetzner"),
        )
        assertEquals(
            listOf("keywords[]" to "Solveit", "keywords[]" to "Claude Code", "keywords[]" to "Hetzner"),
            parts,
        )
    }

    @Test fun `dated gpt-transcribe snapshots still qualify for keywords`() {
        assertTrue(TranscriberClient.supportsKeywords("gpt-transcribe-2026-07-31"))
    }

    @Test fun `gpt-4o-transcribe and whisper-1 keep the legacy comma-joined prompt`() {
        for (model in listOf("gpt-4o-transcribe", "whisper-1")) {
            assertEquals(
                listOf("prompt" to "Solveit, Claude Code"),
                TranscriberClient.vocabularyFormParts(model, listOf("Solveit", "Claude Code")),
            )
        }
    }

    @Test fun `the shipped default model uses structured keywords`() {
        // Guard: if DEFAULT_MODEL ever moves to a family without keywords support,
        // supportsKeywords must be updated in the same change.
        assertTrue(TranscriberClient.supportsKeywords(TranscriberClient.DEFAULT_MODEL))
    }

    @Test fun `openrouter openai gpt-transcribe does not use keywords and keeps the legacy prompt path`() {
        assertFalse(TranscriberClient.supportsKeywords("openai/gpt-transcribe"))
        assertEquals(
            listOf("prompt" to "Solveit, Claude Code"),
            TranscriberClient.vocabularyFormParts("openai/gpt-transcribe", listOf("Solveit", "Claude Code")),
        )
    }

    @Test fun `no terms yields no vocabulary form parts on any model`() {
        assertEquals(emptyList<Pair<String, String>>(), TranscriberClient.vocabularyFormParts("gpt-transcribe", emptyList()))
        assertEquals(emptyList<Pair<String, String>>(), TranscriberClient.vocabularyFormParts("whisper-1", emptyList()))
    }

    // --- #290: dictation language ---

    @Test fun `auto-detect sends no language part, same as every pre-290 build`() {
        assertEquals(
            emptyList<Pair<String, String>>(),
            TranscriberClient.languageFormParts(null, TranscriberClient.DEFAULT_MODEL, PostProcessor.DEFAULT_BASE_URL),
        )
        assertEquals(
            emptyList<Pair<String, String>>(),
            TranscriberClient.languageFormParts("", TranscriberClient.DEFAULT_MODEL, PostProcessor.DEFAULT_BASE_URL),
        )
        assertEquals(
            emptyList<Pair<String, String>>(),
            TranscriberClient.languageFormParts("  ", TranscriberClient.DEFAULT_MODEL, PostProcessor.DEFAULT_BASE_URL),
        )
        assertEquals(
            emptyList<Pair<String, String>>(),
            TranscriberClient.languageFormParts(null, "whisper-large-v3", ProviderPresets.GROQ.baseUrl),
        )
    }

    @Test fun `gpt-transcribe on the default OpenAI endpoint sends languages array instead of singular language`() {
        val defaultUrls = listOf(
            PostProcessor.DEFAULT_BASE_URL,
            "${PostProcessor.DEFAULT_BASE_URL}/",
            "https://API.OPENAI.COM/v1",
            "HTTPS://API.OPENAI.COM:443/v1/",
            "https://api.openai.com:443/v1",
            "",
            "   ",
        )
        for (baseUrl in defaultUrls) {
            val parts = TranscriberClient.languageFormParts("de", "gpt-transcribe", baseUrl)
            assertEquals("baseUrl=$baseUrl", listOf("languages[]" to "de"), parts)
            assertFalse(parts.any { it.first == "language" })
        }
        assertEquals(
            listOf("languages[]" to "de"),
            TranscriberClient.languageFormParts("de", "gpt-transcribe-2026-07-31", PostProcessor.DEFAULT_BASE_URL),
        )
    }

    @Test fun `blank model on default endpoint falls back to DEFAULT_MODEL and sends languages array`() {
        for (model in listOf("", "   ")) {
            val parts = TranscriberClient.languageFormParts("de", model, PostProcessor.DEFAULT_BASE_URL)
            assertEquals(listOf("languages[]" to "de"), parts)
            assertFalse(parts.any { it.first == "language" })
        }
        assertEquals(
            listOf("languages[]" to "de"),
            TranscriberClient.languageFormParts("de", "", ""),
        )
    }

    @Test fun `gpt-transcribe with a custom or unparsable baseUrl keeps the singular language field`() {
        val nonDefaultUrls = listOf(
            "https://proxy.example.com/v1",
            ProviderPresets.OPENROUTER.baseUrl,
            "http://api.openai.com/v1",
            "https://api.openai.com:8443/v1",
            "https://api.openai.com/v2",
            "not a url",
            "///",
        )
        for (baseUrl in nonDefaultUrls) {
            val parts = TranscriberClient.languageFormParts("de", "gpt-transcribe", baseUrl)
            assertEquals("baseUrl=$baseUrl", listOf("language" to "de"), parts)
            assertFalse(parts.any { it.first == "languages[]" })
        }
    }

    @Test fun `whisper-large-v3 and other non-gpt-transcribe models keep the singular language field`() {
        val cases = listOf(
            "whisper-large-v3" to ProviderPresets.GROQ.baseUrl,
            "whisper-large-v3" to PostProcessor.DEFAULT_BASE_URL,
            "openai/gpt-transcribe" to ProviderPresets.OPENROUTER.baseUrl,
            "whisper-1" to PostProcessor.DEFAULT_BASE_URL,
            "gpt-4o-transcribe" to PostProcessor.DEFAULT_BASE_URL,
        )
        for ((model, baseUrl) in cases) {
            val parts = TranscriberClient.languageFormParts("de", model, baseUrl)
            assertEquals("$model @ $baseUrl", listOf("language" to "de"), parts)
            assertFalse(parts.any { it.first == "languages[]" })
        }
    }

    private fun sent(baseUrl: String, terms: List<String> = listOf("Ramblr", "nbdev")): Pair<okhttp3.Request, String> {
        val pcm = java.io.File.createTempFile("ramblr", ".pcm").apply { writeBytes(ByteArray(320)); deleteOnExit() }
        val m4a = java.io.File.createTempFile("ramblr", ".m4a").apply { writeBytes(ByteArray(32)); deleteOnExit() }
        val request = TranscriberClient.buildRequest(pcm, "key", baseUrl, "openai/whisper-large-v3-turbo", terms, m4a, "de")
        return request to okio.Buffer().also { request.body!!.writeTo(it) }.readByteString().string(Charsets.ISO_8859_1)
    }

    @Test fun `TrustedRouter gets WAV, the language, the vocabulary and the app title`() {
        val (request, body) = sent(ProviderPresets.TRUSTEDROUTER.baseUrl)
        assertEquals("https://api.trustedrouter.com/v1/audio/transcriptions", request.url.toString())
        assertEquals("Bearer key", request.header("Authorization"))
        assertEquals("Ramblr", request.header("X-Title"))
        assertTrue(body.contains("filename=\"audio.wav\""))
        assertTrue(body.contains("name=\"language\""))
        assertTrue(body.contains("Ramblr, nbdev"))
    }

    @Test fun `other hosts still get the compressed upload and no app title`() {
        val (request, body) = sent(ProviderPresets.OPENROUTER.baseUrl)
        assertNull(request.header("X-Title"))
        assertTrue(body.contains("filename=\"audio.m4a\""))
    }

    @Test fun `only a host with a prompt limit gets a shortened vocabulary`() {
        val terms = (1..500).map { "Begriff$it" }
        assertFalse(sent(ProviderPresets.TRUSTEDROUTER.baseUrl, terms).second.contains("Begriff500"))
        assertTrue(sent(ProviderPresets.OPENROUTER.baseUrl, terms).second.contains("Begriff500"))
    }

    @Test fun `a recording over a preset's limit fails before anything is uploaded`() {
        val pcm = java.io.File.createTempFile("ramblr", ".pcm").apply { deleteOnExit() }
        java.io.RandomAccessFile(pcm, "rw").use { it.setLength(ProviderPresets.TRUSTEDROUTER.wavLimits!!.maxBytes) }
        var result: TranscriberClient.Result? = null
        TranscriberClient.transcribe(pcm, "key", InFlightCall(), baseUrl = ProviderPresets.TRUSTEDROUTER.baseUrl) { result = it }
        assertEquals("Recording too large for TrustedRouter transcription", result?.error)
    }
}
