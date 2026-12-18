package com.trevornk.ramblr

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Unit tests for #433 style-intent classification, per-step route compatibility,
 * warm-cursor recovery, explicit verbatim bypass, prompt-safety constraints,
 * deterministic deadline handling, and offline request-shape comparisons.
 *
 * All tests use in-memory fake transport and local-inference seams with no network,
 * device, or wall-clock sleeps. Canned fake outputs are strictly plumbing/shape
 * fixtures and are never treated as empirical model-quality evidence.
 */
class CleanupStyleRouting433Test {

    private class RecordingTransport(
        private val outcomes: MutableList<CleanupHttpOutcome> = mutableListOf(),
        private val onSend: (() -> Unit)? = null,
    ) : CleanupHttpTransport {
        val urls = mutableListOf<String>()
        val bodies = mutableListOf<String>()
        val timeouts = mutableListOf<CleanupStepTimeouts>()

        override fun send(
            url: String,
            headers: Map<String, String>,
            jsonBody: String,
            timeouts: CleanupStepTimeouts,
            cancelHolder: InFlightCall,
            callback: (CleanupHttpOutcome) -> Unit,
        ) {
            urls.add(url)
            bodies.add(jsonBody)
            this.timeouts.add(timeouts)
            onSend?.invoke()
            val outcome = if (outcomes.isNotEmpty()) {
                outcomes.removeAt(0)
            } else {
                okCloud("cloud-cleaned")
            }
            callback(outcome)
        }
    }

    private class RecordingLocalInference(
        private val outcomes: MutableList<LocalInferenceResult> = mutableListOf(),
        private val onComplete: (() -> Unit)? = null,
    ) : LocalInferenceEngine {
        data class Call(
            val systemPrompt: String,
            val userText: String,
            val modelPath: String,
            val deadlineAtMs: Long,
        )

        val calls = mutableListOf<Call>()

        override fun complete(
            systemPrompt: String,
            userText: String,
            modelPath: String,
            deadlineAtMs: Long,
            isCancelled: () -> Boolean,
        ): LocalInferenceResult {
            calls.add(Call(systemPrompt, userText, modelPath, deadlineAtMs))
            onComplete?.invoke()
            return if (outcomes.isNotEmpty()) {
                outcomes.removeAt(0)
            } else {
                LocalInferenceResult.Success("local-cleaned")
            }
        }
    }

    private val genericLocalPrompt: String = LocalCleanupProvider.systemPromptFor(LOCAL_CLEANUP_MODEL)

    private val fineTunedModel: Model by lazy {
        LOCAL_CLEANUP_MODEL_CATALOG.first { it.localSystemPrompt != null }
    }

    private val fineTunedLocalPrompt: String by lazy {
        LocalCleanupProvider.systemPromptFor(fineTunedModel)
    }

    private companion object {
        fun okCloud(content: String): CleanupHttpOutcome =
            CleanupHttpOutcome.Ok("""{"choices":[{"message":{"content":"$content"}}]}""")
    }

    private fun failingCloud(): CleanupHttpOutcome =
        CleanupHttpOutcome.Ok("""{"choices":[]}""")

    private fun runChain(
        text: String = "um we should probably ship this tomorrow",
        prompt: String = PostProcessor.NATURAL_PROMPT,
        chain: ProviderChain,
        styleIntent: CleanupStyleIntent,
        cursor: CleanupWaterfallCursor = CleanupWaterfallCursor(),
        transport: CleanupHttpTransport = RecordingTransport(),
        localModelPath: () -> String? = { null },
        credentialLookup: (ProviderKind) -> String = { "test-api-key" },
        entryCredentialLookup: (String) -> String = { "" },
    ): PostProcessor.Result {
        var captured: PostProcessor.Result? = null
        PostProcessor.processProviderChain(
            text = text,
            prompt = prompt,
            chain = chain,
            cursor = cursor,
            cancelHolder = InFlightCall(),
            credentialLookup = credentialLookup,
            entryCredentialLookup = entryCredentialLookup,
            localModelPath = localModelPath,
            transport = transport,
            fidelityGuard = false,
            styleIntent = styleIntent,
            callback = { captured = it },
        )
        return captured ?: error("processProviderChain callback never fired")
    }

    private fun runChainWithLocalInference(
        text: String = "um we should probably ship this tomorrow",
        prompt: String = PostProcessor.NATURAL_PROMPT,
        chain: ProviderChain,
        styleIntent: CleanupStyleIntent,
        cursor: CleanupWaterfallCursor = CleanupWaterfallCursor(),
        transport: CleanupHttpTransport = RecordingTransport(),
        localInference: LocalInferenceEngine,
        localModelPath: () -> String? = { "/fake/local-model.gguf" },
        localPrompt: String = genericLocalPrompt,
        localVocabulary: List<String> = emptyList(),
    ): PostProcessor.Result = runExecutor(
        text = text,
        prompt = prompt,
        waterfall = ProviderChainRuntime.cleanupWaterfallFor(chain),
        styleIntent = styleIntent,
        cursor = cursor,
        transport = transport,
        localInference = localInference,
        localModelPath = localModelPath,
        localPrompt = localPrompt,
        localVocabulary = localVocabulary,
    )

    private fun runExecutor(
        text: String = "um we should probably ship this tomorrow",
        prompt: String = PostProcessor.NATURAL_PROMPT,
        waterfall: CleanupWaterfall,
        styleIntent: CleanupStyleIntent? = null,
        cursor: CleanupWaterfallCursor = CleanupWaterfallCursor(),
        cancelHolder: InFlightCall = InFlightCall(),
        transport: CleanupHttpTransport = RecordingTransport(),
        localInference: LocalInferenceEngine = RecordingLocalInference(),
        localModelPath: () -> String? = { "/fake/local-model.gguf" },
        localPrompt: String = genericLocalPrompt,
        localVocabulary: List<String> = emptyList(),
        nowMs: () -> Long = { 10_000L },
        fidelityGuard: Boolean = false,
    ): PostProcessor.Result {
        var captured: PostProcessor.Result? = null
        CleanupWaterfallExecutor.execute(
            text = text,
            prompt = prompt,
            waterfall = waterfall,
            cursor = cursor,
            cancelHolder = cancelHolder,
            credentialLookup = { "test-api-key" },
            transport = transport,
            localInference = localInference,
            localModelPath = localModelPath,
            localPrompt = localPrompt,
            localVocabulary = localVocabulary,
            nowMs = nowMs,
            fidelityGuard = fidelityGuard,
            styleIntent = styleIntent,
            callback = { captured = it },
        )
        return captured ?: error("CleanupWaterfallExecutor.execute callback never fired")
    }

    // --- 1. Exact key and custom prompt classification -----------------------------------------

    @Test fun `styleIntent classifies exact verbatim key regardless of prompt`() {
        assertEquals(
            CleanupStyleIntent.VERBATIM,
            PostProcessor.styleIntent("verbatim", ""),
        )
        assertEquals(
            CleanupStyleIntent.VERBATIM,
            PostProcessor.styleIntent("verbatim", PostProcessor.NATURAL_PROMPT),
        )
        assertEquals(
            CleanupStyleIntent.VERBATIM,
            PostProcessor.styleIntent("verbatim", "Custom prompt"),
        )
    }

    @Test fun `styleIntent classifies exact unrendered Natural and Casual with matching or absent key`() {
        assertEquals(
            CleanupStyleIntent.NATURAL,
            PostProcessor.styleIntent(CleanupPersonas.NATURAL.key, PostProcessor.NATURAL_PROMPT),
        )
        assertEquals(
            CleanupStyleIntent.NATURAL,
            PostProcessor.styleIntent(null, PostProcessor.NATURAL_PROMPT),
        )
        assertEquals(
            CleanupStyleIntent.CASUAL,
            PostProcessor.styleIntent(CleanupPersonas.CASUAL.key, PostProcessor.SIMPLE_PROMPT),
        )
        assertEquals(
            CleanupStyleIntent.CASUAL,
            PostProcessor.styleIntent(null, PostProcessor.SIMPLE_PROMPT),
        )
    }

    @Test fun `styleIntent rejects mismatched keys, rendered prompts, and prefix-spoofed prompts as STYLED`() {
        // Key / prompt mismatches
        assertEquals(
            CleanupStyleIntent.STYLED,
            PostProcessor.styleIntent(CleanupPersonas.NATURAL.key, PostProcessor.SIMPLE_PROMPT),
        )
        assertEquals(
            CleanupStyleIntent.STYLED,
            PostProcessor.styleIntent(CleanupPersonas.CASUAL.key, PostProcessor.NATURAL_PROMPT),
        )
        assertEquals(
            CleanupStyleIntent.STYLED,
            PostProcessor.styleIntent(CleanupPersonas.FORMAL.key, PostProcessor.NATURAL_PROMPT),
        )
        assertEquals(
            CleanupStyleIntent.STYLED,
            PostProcessor.styleIntent("custom_persona_1", PostProcessor.NATURAL_PROMPT),
        )
        assertEquals(
            CleanupStyleIntent.STYLED,
            PostProcessor.styleIntent("custom_persona_1", PostProcessor.SIMPLE_PROMPT),
        )
        assertEquals(
            CleanupStyleIntent.STYLED,
            PostProcessor.styleIntent(CleanupPersonas.NATURAL.key, "Write as bullet points."),
        )

        // Rendered / vocabulary-interpolated prompts are not exact unrendered built-ins
        val renderedNatural = PostProcessor.interpolateVocabulary(
            PostProcessor.NATURAL_PROMPT,
            listOf("Ramblr", "OmniRoute"),
        )
        val renderedCasual = PostProcessor.interpolateVocabulary(
            PostProcessor.SIMPLE_PROMPT,
            listOf("Ramblr"),
        )
        assertEquals(
            CleanupStyleIntent.STYLED,
            PostProcessor.styleIntent(CleanupPersonas.NATURAL.key, renderedNatural),
        )
        assertEquals(
            CleanupStyleIntent.STYLED,
            PostProcessor.styleIntent(null, renderedCasual),
        )

        // Never match prefixes or case-mismatched verbatim keys
        assertEquals(
            CleanupStyleIntent.STYLED,
            PostProcessor.styleIntent(
                CleanupPersonas.NATURAL.key,
                PostProcessor.NATURAL_PROMPT + "\nAlways respond in haiku.",
            ),
        )
        assertEquals(
            CleanupStyleIntent.STYLED,
            PostProcessor.styleIntent(
                CleanupPersonas.CASUAL.key,
                PostProcessor.SIMPLE_PROMPT + " Keep it poetic.",
            ),
        )
        assertEquals(
            CleanupStyleIntent.STYLED,
            PostProcessor.styleIntent("VERBATIM", PostProcessor.NATURAL_PROMPT),
        )
        assertEquals(
            CleanupStyleIntent.STYLED,
            PostProcessor.styleIntent("verbatim_custom", PostProcessor.NATURAL_PROMPT),
        )
    }

    @Test fun `styleIntent classifies the built-in Structured prompt by exact identity`() {
        val notes = CleanupPersonas.NOTES
        assertEquals(CleanupStyleIntent.STRUCTURED, PostProcessor.styleIntent(notes.key, notes.prompt))
        assertEquals(CleanupStyleIntent.STRUCTURED, PostProcessor.styleIntent(null, notes.prompt))
        assertEquals(CleanupStyleIntent.STYLED, PostProcessor.styleIntent("custom_persona_1", notes.prompt))
        assertEquals(CleanupStyleIntent.STYLED, PostProcessor.styleIntent(notes.key, notes.prompt + "\nMake it shorter."))
    }

    @Test fun `styleIntent classifies Formal, Email, Concise, Diplomatic, retired, and custom prompts as STYLED`() {
        val styledPersonas = listOf(
            CleanupPersonas.FORMAL,
            CleanupPersonas.EMAIL,
            CleanupPersonas.CONCISE,
            CleanupPersonas.DIPLOMATIC,
            CleanupPersonas.GANGSTER,
            CleanupPersonas.SMART,
            CleanupPersonas.TEACHER,
        )
        styledPersonas.forEach { persona ->
            assertEquals(
                "persona ${persona.key} should classify as STYLED",
                CleanupStyleIntent.STYLED,
                PostProcessor.styleIntent(persona.key, persona.prompt),
            )
            assertEquals(
                "legacy absent key with ${persona.key} prompt should classify as STYLED",
                CleanupStyleIntent.STYLED,
                PostProcessor.styleIntent(null, persona.prompt),
            )
        }
        assertEquals(
            CleanupStyleIntent.STYLED,
            PostProcessor.styleIntent(null, "Turn this into a crisp changelog entry."),
        )
    }

    // --- 2. Explicit verbatim hard bypass ------------------------------------------------------

    @Test fun `explicit VERBATIM returns raw text unchanged with zero provider, local, or credential work`() {
        val raw = "uh send 25 bucks to @alex   right now -- verbatim trigger"
        val transport = RecordingTransport()
        var credentialLookups = 0
        var entryCredentialLookups = 0
        var modelPathLookups = 0
        val cursor = CleanupWaterfallCursor()
        val chain = ProviderChain(
            listOf(
                ProviderChainEntry(ProviderKind.OPENAI, "gpt-4o-mini", id = "test-cloud-entry"),
                ProviderChainEntry(ProviderKind.LOCAL, "local-model"),
            ),
        )

        val result = runChain(
            text = raw,
            prompt = PostProcessor.DIPLOMATIC_PROMPT,
            chain = chain,
            styleIntent = CleanupStyleIntent.VERBATIM,
            cursor = cursor,
            transport = transport,
            localModelPath = {
                modelPathLookups++
                null
            },
            credentialLookup = {
                credentialLookups++
                "test-key"
            },
            entryCredentialLookup = {
                entryCredentialLookups++
                "entry-key"
            },
        )

        assertEquals(raw, result.text)
        assertNull(result.error)
        assertFalse(result.isStyleUnavailable)
        assertEquals(0, transport.urls.size)
        assertEquals(0, credentialLookups)
        assertEquals(0, entryCredentialLookups)
        assertEquals(0, modelPathLookups)
        assertEquals(0, cursor.startIndex(nowMs = 1_000L))
    }

    @Test fun `explicit VERBATIM succeeds even when no cleanup steps are configured`() {
        val raw = "raw untransformed text"
        val result = runChain(
            text = raw,
            prompt = "",
            chain = ProviderChain(emptyList()),
            styleIntent = CleanupStyleIntent.VERBATIM,
        )

        assertEquals(raw, result.text)
        assertNull(result.error)
        assertFalse(result.isStyleUnavailable)
    }

    // --- 3. Local-only, cloud-only, and mixed route compatibility ------------------------------

    @Test fun `local-only route allows NATURAL on both generic SIMPLE and fine-tuned training prompt`() {
        val localOnly = ProviderChain(listOf(ProviderChainEntry(ProviderKind.LOCAL, "local")))

        val genericLocal = RecordingLocalInference(mutableListOf(LocalInferenceResult.Success("generic ok")))
        val genericResult = runChainWithLocalInference(
            prompt = PostProcessor.NATURAL_PROMPT,
            chain = localOnly,
            styleIntent = CleanupStyleIntent.NATURAL,
            localInference = genericLocal,
            localPrompt = genericLocalPrompt,
        )
        assertEquals("generic ok", genericResult.text)
        assertFalse(genericResult.isStyleUnavailable)
        assertEquals(1, genericLocal.calls.size)
        assertEquals(genericLocalPrompt, genericLocal.calls.single().systemPrompt)

        val tunedLocal = RecordingLocalInference(mutableListOf(LocalInferenceResult.Success("tuned ok")))
        val tunedResult = runChainWithLocalInference(
            prompt = PostProcessor.NATURAL_PROMPT,
            chain = localOnly,
            styleIntent = CleanupStyleIntent.NATURAL,
            localInference = tunedLocal,
            localPrompt = fineTunedLocalPrompt,
        )
        assertEquals("tuned ok", tunedResult.text)
        assertFalse(tunedResult.isStyleUnavailable)
        assertEquals(1, tunedLocal.calls.size)
        assertEquals(fineTunedLocalPrompt, tunedLocal.calls.single().systemPrompt)
    }

    @Test fun `local-only route allows CASUAL only on rendered SIMPLE_PROMPT and rejects fine-tuned prompt`() {
        val localOnly = ProviderChain(listOf(ProviderChainEntry(ProviderKind.LOCAL, "local")))

        val genericLocal = RecordingLocalInference(mutableListOf(LocalInferenceResult.Success("casual local ok")))
        val genericResult = runChainWithLocalInference(
            prompt = PostProcessor.SIMPLE_PROMPT,
            chain = localOnly,
            styleIntent = CleanupStyleIntent.CASUAL,
            localInference = genericLocal,
            localPrompt = genericLocalPrompt,
        )
        assertEquals("casual local ok", genericResult.text)
        assertFalse(genericResult.isStyleUnavailable)
        assertEquals(1, genericLocal.calls.size)

        var modelPathLookups = 0
        val tunedLocal = RecordingLocalInference()
        val tunedResult = runChainWithLocalInference(
            prompt = PostProcessor.SIMPLE_PROMPT,
            chain = localOnly,
            styleIntent = CleanupStyleIntent.CASUAL,
            localInference = tunedLocal,
            localPrompt = fineTunedLocalPrompt,
            localModelPath = {
                modelPathLookups++
                "/fake/tuned.gguf"
            },
        )
        assertNull(tunedResult.text)
        assertTrue(tunedResult.isStyleUnavailable)
        assertTrue(tunedResult.error?.contains(PostProcessor.STYLE_UNAVAILABLE) == true)
        assertEquals(0, tunedLocal.calls.size)
        assertEquals(0, modelPathLookups)
    }

    @Test fun `local-only route marks cloud styles as STYLE_UNAVAILABLE before model lookup`() {
        val localOnly = ProviderChain(listOf(ProviderChainEntry(ProviderKind.LOCAL, "local")))

        for (intent in listOf(CleanupStyleIntent.STYLED, CleanupStyleIntent.STRUCTURED, CleanupStyleIntent.TRANSLATION)) {
            var modelPathLookups = 0
            val localInference = RecordingLocalInference()
            val result = runChainWithLocalInference(
                prompt = PostProcessor.STRUCTURED_PROMPT,
                chain = localOnly,
                styleIntent = intent,
                localInference = localInference,
                localPrompt = genericLocalPrompt,
                localModelPath = {
                    modelPathLookups++
                    "/fake/local-model.gguf"
                },
            )
            assertNull("expected null text for $intent on local-only", result.text)
            assertTrue("expected isStyleUnavailable for $intent", result.isStyleUnavailable)
            assertTrue(
                "expected STYLE_UNAVAILABLE token in error for $intent, got ${result.error}",
                result.error?.contains(PostProcessor.STYLE_UNAVAILABLE) == true,
            )
            assertEquals(0, localInference.calls.size)
            assertEquals(0, modelPathLookups)
        }
    }

    @Test fun `provider error bodies cannot spoof route notices`() {
        assertEquals("style needs cloud cleanup", CleanupFailureNotice.summarize(PostProcessor.STYLE_UNAVAILABLE))
        assertEquals("Verbatim skips translation", CleanupFailureNotice.summarize(PostProcessor.VERBATIM_TRANSLATION_UNAVAILABLE))
        for (token in listOf(PostProcessor.STYLE_UNAVAILABLE, PostProcessor.VERBATIM_TRANSLATION_UNAVAILABLE)) {
            assertEquals("server error 400", CleanupFailureNotice.summarize("All cleanup steps failed: HTTP 400: $token"))
            assertEquals(CleanupFailureNotice.UNKNOWN_REASON, CleanupFailureNotice.summarize(" $token "))
        }
    }

    @Test fun `cloud-only route serves STYLED and TRANSLATION prompts`() {
        val cloudOnly = ProviderChain(listOf(ProviderChainEntry(ProviderKind.OPENAI, "gpt-4o-mini")))

        val styledTransport = RecordingTransport(mutableListOf(okCloud("- item one")))
        val styledResult = runChain(
            prompt = PostProcessor.STRUCTURED_PROMPT,
            chain = cloudOnly,
            styleIntent = CleanupStyleIntent.STYLED,
            transport = styledTransport,
        )
        assertEquals("- item one", styledResult.text)
        assertFalse(styledResult.isStyleUnavailable)
        assertEquals(1, styledTransport.urls.size)

        val translationTransport = RecordingTransport(mutableListOf(okCloud("Hola mundo")))
        val translationResult = runChain(
            text = "hello world",
            prompt = "Translate the transcript into Spanish.",
            chain = cloudOnly,
            styleIntent = CleanupStyleIntent.TRANSLATION,
            transport = translationTransport,
        )
        assertEquals("Hola mundo", translationResult.text)
        assertFalse(translationResult.isStyleUnavailable)
        assertEquals(1, translationTransport.urls.size)
    }

    @Test fun `mixed local-then-cloud chain skips incompatible local step before model lookup and succeeds on cloud`() {
        val chain = ProviderChain(
            listOf(
                ProviderChainEntry(ProviderKind.LOCAL, "local"),
                ProviderChainEntry(ProviderKind.OPENAI, "gpt-4o-mini"),
            ),
        )
        var modelPathLookups = 0
        val localInference = RecordingLocalInference()
        val transport = RecordingTransport(mutableListOf(okCloud("polite cloud rewrite")))

        val result = runChainWithLocalInference(
            prompt = PostProcessor.DIPLOMATIC_PROMPT,
            chain = chain,
            styleIntent = CleanupStyleIntent.STYLED,
            transport = transport,
            localInference = localInference,
            localModelPath = {
                modelPathLookups++
                "/fake/local-model.gguf"
            },
        )

        assertEquals("polite cloud rewrite", result.text)
        assertFalse(result.isStyleUnavailable)
        assertEquals(0, modelPathLookups)
        assertEquals(0, localInference.calls.size)
        assertEquals(1, transport.urls.size)
    }

    @Test fun `warm cursor on incompatible local step resets search to index 0 so earlier compatible cloud is reached`() {
        val chain = ProviderChain(
            listOf(
                ProviderChainEntry(ProviderKind.OPENAI, "gpt-4o-mini"),
                ProviderChainEntry(ProviderKind.LOCAL, "local"),
            ),
        )
        val cursor = CleanupWaterfallCursor()

        // Run 1 (NATURAL): cloud fails, local succeeds -> cursor warms to index 1 (LOCAL_LLM).
        val warmupTransport = RecordingTransport(mutableListOf(failingCloud()))
        val warmupLocal = RecordingLocalInference(mutableListOf(LocalInferenceResult.Success("local warmup")))
        val first = runChainWithLocalInference(
            prompt = PostProcessor.NATURAL_PROMPT,
            chain = chain,
            styleIntent = CleanupStyleIntent.NATURAL,
            cursor = cursor,
            transport = warmupTransport,
            localInference = warmupLocal,
        )
        assertEquals("local warmup", first.text)
        assertEquals(1, cursor.startIndex(nowMs = 10_000L))

        // Run 2 (STYLED): cursor points at index 1 (incompatible local), must reset to index 0 (cloud).
        var secondModelPathLookups = 0
        val styledTransport = RecordingTransport(mutableListOf(okCloud("cloud styled ok")))
        val styledLocal = RecordingLocalInference()
        val second = runChainWithLocalInference(
            prompt = PostProcessor.EMAIL_PROMPT,
            chain = chain,
            styleIntent = CleanupStyleIntent.STYLED,
            cursor = cursor,
            transport = styledTransport,
            localInference = styledLocal,
            localModelPath = {
                secondModelPathLookups++
                "/fake/local-model.gguf"
            },
        )

        assertEquals("cloud styled ok", second.text)
        assertFalse(second.isStyleUnavailable)
        assertEquals(1, styledTransport.urls.size)
        assertEquals(0, styledLocal.calls.size)
        assertEquals(0, secondModelPathLookups)
        assertEquals(0, cursor.startIndex(nowMs = 10_000L))
    }

    // --- 4. Failure-notice summary and real-error preservation ---------------------------------

    @Test fun `compatible cloud failure followed by incompatible local preserves real failure, not STYLE_UNAVAILABLE`() {
        val chain = ProviderChain(
            listOf(
                ProviderChainEntry(ProviderKind.OPENAI, "gpt-4o-mini"),
                ProviderChainEntry(ProviderKind.LOCAL, "local"),
            ),
        )
        val transport = RecordingTransport(mutableListOf(failingCloud()))
        val localInference = RecordingLocalInference()
        var modelPathLookups = 0

        val result = runChainWithLocalInference(
            prompt = PostProcessor.STRUCTURED_PROMPT,
            chain = chain,
            styleIntent = CleanupStyleIntent.STYLED,
            transport = transport,
            localInference = localInference,
            localModelPath = {
                modelPathLookups++
                "/fake/local-model.gguf"
            },
        )

        assertNull(result.text)
        assertFalse(result.isStyleUnavailable)
        assertNotNull(result.error)
        assertFalse(result.error!!.contains(PostProcessor.STYLE_UNAVAILABLE))
        assertEquals(1, transport.urls.size)
        assertEquals(0, localInference.calls.size)
        assertEquals(0, modelPathLookups)
    }

    @Test fun `cancelled compatible local step is not swallowed or reported as STYLE_UNAVAILABLE`() {
        val chain = ProviderChain(
            listOf(
                ProviderChainEntry(ProviderKind.LOCAL, "local"),
                ProviderChainEntry(ProviderKind.OPENAI, "gpt-4o-mini"),
            ),
        )
        val localInference = RecordingLocalInference(mutableListOf(LocalInferenceResult.Cancelled))
        val transport = RecordingTransport()

        val result = runChainWithLocalInference(
            prompt = PostProcessor.NATURAL_PROMPT,
            chain = chain,
            styleIntent = CleanupStyleIntent.NATURAL,
            transport = transport,
            localInference = localInference,
        )

        assertNull(result.text)
        assertFalse(result.isStyleUnavailable)
        assertEquals("Cleanup cancelled", result.error)
        assertEquals(0, transport.urls.size)
    }

    @Test fun `timed-out compatible local step still falls through to cloud and never becomes STYLE_UNAVAILABLE`() {
        val chain = ProviderChain(
            listOf(
                ProviderChainEntry(ProviderKind.LOCAL, "local"),
                ProviderChainEntry(ProviderKind.OPENAI, "gpt-4o-mini"),
            ),
        )
        val localInference = RecordingLocalInference(
            mutableListOf(LocalInferenceResult.TimedOut("inference budget exceeded")),
        )
        val transport = RecordingTransport(mutableListOf(okCloud("cloud fallback ok")))

        val result = runChainWithLocalInference(
            prompt = PostProcessor.NATURAL_PROMPT,
            chain = chain,
            styleIntent = CleanupStyleIntent.NATURAL,
            transport = transport,
            localInference = localInference,
        )

        assertEquals("cloud fallback ok", result.text)
        assertFalse(result.isStyleUnavailable)
        assertEquals(1, localInference.calls.size)
        assertEquals(1, transport.urls.size)
    }

    // --- 5. Prompt safety: exact training prompt and vocabulary exclusion ----------------------

    @Test fun `fine-tuned local prompt is passed byte-for-byte with zero vocabulary injection under NATURAL`() {
        val terms = listOf("North-River", "OmniRoute", "Ramblr")
        val localOnly = ProviderChain(listOf(ProviderChainEntry(ProviderKind.LOCAL, "local")))
        val localInference = RecordingLocalInference(
            mutableListOf(LocalInferenceResult.Success("Shipped Ramblr today.")),
        )

        val result = runChainWithLocalInference(
            text = "shipped ramblr today",
            prompt = PostProcessor.NATURAL_PROMPT,
            chain = localOnly,
            styleIntent = CleanupStyleIntent.NATURAL,
            localInference = localInference,
            localPrompt = fineTunedLocalPrompt,
            localVocabulary = terms,
        )

        assertEquals("Shipped Ramblr today.", result.text)
        val sentPrompt = localInference.calls.single().systemPrompt
        assertEquals(fineTunedModel.localSystemPrompt, sentPrompt)
        assertFalse(sentPrompt.contains(PostProcessor.VOCABULARY_PLACEHOLDER))
        terms.forEach { term ->
            assertFalse("vocabulary term $term leaked into fine-tuned local prompt", sentPrompt.contains(term))
        }
    }

    @Test fun `generic local prompt strips placeholder and excludes personal vocabulary under NATURAL and CASUAL`() {
        val terms = listOf("North-River", "Iona", "iona@example.org")
        val localOnly = ProviderChain(listOf(ProviderChainEntry(ProviderKind.LOCAL, "local")))

        for (intent in listOf(CleanupStyleIntent.NATURAL, CleanupStyleIntent.CASUAL)) {
            val localInference = RecordingLocalInference(
                mutableListOf(LocalInferenceResult.Success("Cleaned text.")),
            )
            val result = runChainWithLocalInference(
                text = "cleaned text",
                prompt = if (intent == CleanupStyleIntent.NATURAL) PostProcessor.NATURAL_PROMPT else PostProcessor.SIMPLE_PROMPT,
                chain = localOnly,
                styleIntent = intent,
                localInference = localInference,
                localPrompt = genericLocalPrompt,
                localVocabulary = terms,
            )

            assertEquals("Cleaned text.", result.text)
            val sentPrompt = localInference.calls.single().systemPrompt
            assertEquals(
                PostProcessor.interpolateVocabulary(PostProcessor.SIMPLE_PROMPT, emptyList()),
                sentPrompt,
            )
            assertFalse(sentPrompt.contains(PostProcessor.VOCABULARY_PLACEHOLDER))
            assertFalse(sentPrompt.contains("{{"))
            terms.forEach { term ->
                assertFalse("vocabulary term $term leaked into generic local prompt", sentPrompt.contains(term))
            }
        }
    }

    // --- 6. Deterministic deadline behavior (no sleeps) ----------------------------------------

    @Test fun `executor keeps original absolute deadline after cloud failure before falling back to local`() {
        var now = 100_000L
        val startedAt = now
        val hardCapDeadline = startedAt + CLEANUP_WATERFALL_HARD_CAP_MS
        val waterfall = CleanupWaterfall(
            listOf(
                CleanupStep(CleanupStepGroup.OPENAI_DIRECT, "gpt-4o-mini"),
                CleanupStep(CleanupStepGroup.LOCAL_LLM, "local"),
                // Terminal local steps have their own budget.
                CleanupStep(CleanupStepGroup.ANTHROPIC_DIRECT, "claude-haiku"),
            ),
        )
        val transport = RecordingTransport(
            outcomes = mutableListOf(failingCloud()),
            onSend = { now = hardCapDeadline - 1_000L },
        )
        val localInference = RecordingLocalInference(
            mutableListOf(LocalInferenceResult.Success("local within remaining cap")),
        )

        val result = runExecutor(
            prompt = PostProcessor.NATURAL_PROMPT,
            waterfall = waterfall,
            styleIntent = CleanupStyleIntent.NATURAL,
            transport = transport,
            localInference = localInference,
            nowMs = { now },
        )

        assertEquals("local within remaining cap", result.text)
        val localDeadline = localInference.calls.single().deadlineAtMs
        assertTrue(
            "local deadline $localDeadline must stay bounded by original hard cap $hardCapDeadline",
            localDeadline <= hardCapDeadline,
        )
    }

    @Test fun `executor reports hard-cap timeout deterministically when budget expires after skipping incompatible step`() {
        var now = 50_000L
        val waterfall = CleanupWaterfall(
            listOf(
                CleanupStep(CleanupStepGroup.LOCAL_LLM, "local"),
                CleanupStep(CleanupStepGroup.OPENAI_DIRECT, "gpt-4o-mini"),
                CleanupStep(CleanupStepGroup.ANTHROPIC_DIRECT, "claude-haiku"),
            ),
        )
        val transport = RecordingTransport(
            outcomes = mutableListOf(failingCloud()),
            onSend = { now += CLEANUP_WATERFALL_HARD_CAP_MS },
        )
        val localInference = RecordingLocalInference()

        val result = runExecutor(
            prompt = PostProcessor.STRUCTURED_PROMPT,
            waterfall = waterfall,
            styleIntent = CleanupStyleIntent.STYLED,
            transport = transport,
            localInference = localInference,
            nowMs = { now },
        )

        assertNull(result.text)
        assertFalse(result.isStyleUnavailable)
        assertEquals("Cleanup waterfall exceeded time budget", result.error)
        assertEquals(0, localInference.calls.size)
        assertEquals(1, transport.urls.size)
    }

    // --- 7. Offline request-shape comparison (#425 synthetic transcripts) ----------------------
    //
    // Offline request-shape & route-compatibility comparisons only. Synthetic #425-style
    // transcripts (question, instruction, language/register) verify which prompts and payloads
    // reach each route; canned fake outputs below are plumbing stubs, NOT model-quality evidence.

    @Test fun `offline request-shape comparison for synthetic #425 question transcript across Natural and Verbatim`() {
        val questionTranscript = "uh should we ship the release tonight or wait until Monday morning"
        val cloudChain = ProviderChain(listOf(ProviderChainEntry(ProviderKind.OPENAI, "gpt-4o-mini")))
        val localChain = ProviderChain(listOf(ProviderChainEntry(ProviderKind.LOCAL, "local")))

        val cloudTransport = RecordingTransport(mutableListOf(okCloud("stub-cloud-question")))
        val cloudResult = runChain(
            text = questionTranscript,
            prompt = PostProcessor.NATURAL_PROMPT,
            chain = cloudChain,
            styleIntent = CleanupStyleIntent.NATURAL,
            transport = cloudTransport,
        )
        assertEquals("stub-cloud-question", cloudResult.text)
        assertTrue(cloudTransport.bodies.single().contains(questionTranscript))

        val localInference = RecordingLocalInference(mutableListOf(LocalInferenceResult.Success("stub-local-question")))
        val localResult = runChainWithLocalInference(
            text = questionTranscript,
            prompt = PostProcessor.NATURAL_PROMPT,
            chain = localChain,
            styleIntent = CleanupStyleIntent.NATURAL,
            localInference = localInference,
            localPrompt = genericLocalPrompt,
        )
        assertEquals("stub-local-question", localResult.text)
        assertEquals(questionTranscript, localInference.calls.single().userText)
        assertEquals(genericLocalPrompt, localInference.calls.single().systemPrompt)

        val verbatimTransport = RecordingTransport()
        val verbatimResult = runChain(
            text = questionTranscript,
            prompt = PostProcessor.NATURAL_PROMPT,
            chain = cloudChain,
            styleIntent = CleanupStyleIntent.VERBATIM,
            transport = verbatimTransport,
        )
        assertEquals(questionTranscript, verbatimResult.text)
        assertEquals(0, verbatimTransport.urls.size)
    }

    @Test fun `offline request-shape comparison for synthetic #425 instruction transcript under Notes`() {
        val instructionTranscript =
            "remind me to review the pull request and uh send the invoice before five"
        val mixedChain = ProviderChain(
            listOf(
                ProviderChainEntry(ProviderKind.LOCAL, "local"),
                ProviderChainEntry(ProviderKind.OPENAI, "gpt-4o-mini"),
            ),
        )
        val localOnly = ProviderChain(listOf(ProviderChainEntry(ProviderKind.LOCAL, "local")))

        val notesOutput = "- Review the pull request.\\n- Send the invoice before five."
        val mixedTransport = RecordingTransport(mutableListOf(okCloud(notesOutput)))
        val mixedLocal = RecordingLocalInference()
        val mixedResult = runChainWithLocalInference(
            text = instructionTranscript,
            prompt = PostProcessor.STRUCTURED_PROMPT,
            chain = mixedChain,
            styleIntent = PostProcessor.styleIntent(CleanupPersonas.NOTES.key, PostProcessor.STRUCTURED_PROMPT),
            transport = mixedTransport,
            localInference = mixedLocal,
        )
        assertEquals(notesOutput.replace("\\n", "\n"), mixedResult.text)
        assertEquals(0, mixedLocal.calls.size)
        assertTrue(mixedTransport.bodies.single().contains(instructionTranscript))

        val offlineLocal = RecordingLocalInference()
        val offlineResult = runChainWithLocalInference(
            text = instructionTranscript,
            prompt = PostProcessor.STRUCTURED_PROMPT,
            chain = localOnly,
            styleIntent = PostProcessor.styleIntent(CleanupPersonas.NOTES.key, PostProcessor.STRUCTURED_PROMPT),
            localInference = offlineLocal,
        )
        assertNull(offlineResult.text)
        assertTrue(offlineResult.isStyleUnavailable)
        assertEquals(0, offlineLocal.calls.size)
    }

    @Test fun `offline request-shape comparison for synthetic #425 language and register transcript`() {
        val registerTranscript =
            "honestly this build is totally busted man we gotta revert it asap"
        val localOnly = ProviderChain(listOf(ProviderChainEntry(ProviderKind.LOCAL, "local")))
        val cloudOnly = ProviderChain(listOf(ProviderChainEntry(ProviderKind.OPENAI, "gpt-4o-mini")))

        // Diplomatic (STYLED) requires cloud and is rejected on local-only.
        val diplomaticCloud = RecordingTransport(mutableListOf(okCloud("stub-diplomatic")))
        val diplomaticCloudResult = runChain(
            text = registerTranscript,
            prompt = PostProcessor.DIPLOMATIC_PROMPT,
            chain = cloudOnly,
            styleIntent = PostProcessor.styleIntent(CleanupPersonas.DIPLOMATIC.key, PostProcessor.DIPLOMATIC_PROMPT),
            transport = diplomaticCloud,
        )
        assertEquals("stub-diplomatic", diplomaticCloudResult.text)
        assertTrue(diplomaticCloud.bodies.single().contains(registerTranscript))

        val diplomaticLocal = RecordingLocalInference()
        val diplomaticLocalResult = runChainWithLocalInference(
            text = registerTranscript,
            prompt = PostProcessor.DIPLOMATIC_PROMPT,
            chain = localOnly,
            styleIntent = PostProcessor.styleIntent(CleanupPersonas.DIPLOMATIC.key, PostProcessor.DIPLOMATIC_PROMPT),
            localInference = diplomaticLocal,
        )
        assertNull(diplomaticLocalResult.text)
        assertTrue(diplomaticLocalResult.isStyleUnavailable)
        assertEquals(0, diplomaticLocal.calls.size)

        // Explicit opt-in TRANSLATION routes to cloud and is rejected on local-only.
        val translationCloud = RecordingTransport(mutableListOf(okCloud("stub-translation")))
        val translationCloudResult = runChain(
            text = registerTranscript,
            prompt = "Translate the user transcript into French.",
            chain = cloudOnly,
            styleIntent = CleanupStyleIntent.TRANSLATION,
            transport = translationCloud,
        )
        assertEquals("stub-translation", translationCloudResult.text)
        assertTrue(translationCloud.bodies.single().contains(registerTranscript))

        val translationLocal = RecordingLocalInference()
        val translationLocalResult = runChainWithLocalInference(
            text = registerTranscript,
            prompt = "Translate the user transcript into French.",
            chain = localOnly,
            styleIntent = CleanupStyleIntent.TRANSLATION,
            localInference = translationLocal,
        )
        assertNull(translationLocalResult.text)
        assertTrue(translationLocalResult.isStyleUnavailable)
        assertEquals(0, translationLocal.calls.size)
    }
}
