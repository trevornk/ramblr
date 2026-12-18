package com.trevornk.ramblr

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test

class CleanupSemanticRoutingWaterfallTest {
    private class QueueTransport(vararg outcomes: CleanupHttpOutcome) : CleanupHttpTransport {
        private val pending = ArrayDeque(outcomes.toList())
        val models = mutableListOf<String>()

        override fun send(
            url: String,
            headers: Map<String, String>,
            jsonBody: String,
            timeouts: CleanupStepTimeouts,
            cancelHolder: InFlightCall,
            callback: (CleanupHttpOutcome) -> Unit,
        ) {
            models += JSONObject(jsonBody).getString("model")
            callback(pending.removeFirst())
        }
    }

    private fun ok(text: String) =
        CleanupHttpOutcome.Ok("""{"choices":[{"message":{"content":${JSONObject.quote(text)}}}]}""")

    private val firstCloud = ProviderChainEntry(ProviderKind.OPENAI, "gpt-4o-mini")
    private val secondCloud = ProviderChainEntry(ProviderKind.OPENAI, "gpt-5.4-mini")
    private val local = ProviderChainEntry(ProviderKind.LOCAL, "local")
    private val structuredPrompt = PostProcessor.withKeepLanguage(
        PostProcessor.interpolateVocabulary(PostProcessor.STRUCTURED_PROMPT, listOf("Maya")),
    )
    private val structured = PostProcessor.styleIntent(CleanupPersonas.NOTES.key, PostProcessor.STRUCTURED_PROMPT)

    private fun run(
        raw: String,
        prompt: String,
        intent: CleanupStyleIntent,
        providers: List<ProviderChainEntry>,
        transport: QueueTransport,
        cursor: CleanupWaterfallCursor = CleanupWaterfallCursor(),
        localInference: LocalInferenceEngine = RealLocalInferenceEngine,
        localModelPath: () -> String? = { error("incompatible local route must not resolve a model") },
    ): PostProcessor.Result {
        var result: PostProcessor.Result? = null
        PostProcessor.processProviderChain(
            text = raw,
            prompt = prompt,
            chain = ProviderChain(providers),
            cursor = cursor,
            cancelHolder = InFlightCall(),
            credentialLookup = { "test-key" },
            localInference = localInference,
            localModelPath = localModelPath,
            transport = transport,
            styleIntent = intent,
            callback = { result = it },
        )
        return checkNotNull(result)
    }

    @Test fun `Structured rejects changed units and skips local before a compatible success`() {
        val safe = "- Before bed, take 5 mg.\n- Do not skip the morning dose."
        val transport = QueueTransport(ok(safe.replace("5 mg", "5 g")), ok(safe))
        val cursor = CleanupWaterfallCursor()

        val result = run(
            "take 5 mg before bed and do not skip the morning dose",
            structuredPrompt, structured, listOf(firstCloud, local, secondCloud), transport, cursor,
        )

        assertEquals(safe, result.text)
        assertNull(result.error)
        assertEquals(listOf("gpt-4o-mini", "gpt-5.4-mini"), transport.models)
        assertEquals(2, result.processing?.stepIndex)
        assertEquals(CleanupStepGroup.OPENAI_DIRECT, result.processing?.stepGroup)
        assertEquals(CleanupProcessingProfile.CLOUD_PROMPT, result.processing?.profile)
        assertEquals(2, cursor.startIndex(System.currentTimeMillis()))
    }

    @Test fun `negation refusal survives skipped and failing routes for the raw notice`() {
        val raw = "do not deploy the billing change before 3 pm"
        val cursor = CleanupWaterfallCursor()
        val unavailableCloud = ProviderChainEntry(ProviderKind.OPENAI, "unavailable")
        val transport = QueueTransport(
            CleanupHttpOutcome.HttpError(503, "unavailable"),
            ok("- Deploy the billing change before 3 PM."),
            CleanupHttpOutcome.HttpError(503, "unavailable"),
        )

        val result = run(
            raw, structuredPrompt, structured, listOf(unavailableCloud, firstCloud, local, secondCloud), transport, cursor,
        )

        assertNull(result.text)
        assertNull(result.processing)
        assertFalse(result.isStyleUnavailable)
        assertEquals(
            "Cleanup failed (model changed the meaning) — inserted raw text",
            CleanupFailureNotice.messageFor(InjectMethod.DIRECT, result.error),
        )
        assertEquals(listOf("unavailable", "gpt-4o-mini", "gpt-5.4-mini"), transport.models)
        assertEquals(0, cursor.startIndex(System.currentTimeMillis()))
    }

    @Test fun `Structured checks a leading quantity even when the output resembles a list`() {
        val raw = "2. That is the final count."
        val transport = QueueTransport(ok("1. That is the final count."), ok(raw))

        val result = run(raw, structuredPrompt, structured, listOf(firstCloud, secondCloud), transport)

        assertEquals(raw, result.text)
        assertEquals(1, result.processing?.stepIndex)
    }

    @Test fun `Structured accepts spoken enumeration rendered as a numbered list`() {
        val raw = "okay here's what i need done before we ship first bump the version code in the build file " +
            "second update the changelog with the new features and third make sure the release apk is signed"
        val list = "Before we ship:\n1. Bump the version code in the build file.\n" +
            "2. Update the changelog with the new features.\n3. Make sure the release APK is signed."
        val result = run(raw, structuredPrompt, structured, listOf(firstCloud), QueueTransport(ok(list)))

        assertEquals(list, result.text)
        assertNull(result.error)
    }

    @Test fun `Structured ordered-list formatting still checks payload quantities and negation`() {
        val raw = "first add 5 mg second do not skip the morning dose"
        val list = "1. Add 5 mg.\n2. Do not skip the morning dose."
        for (unsafe in listOf(list.replace("5 mg", "5 g"), list.replace("Do not skip", "Do skip"))) {
            val transport = QueueTransport(ok(unsafe), ok(list))
            val result = run(raw, structuredPrompt, structured, listOf(firstCloud, secondCloud), transport)

            assertEquals(list, result.text)
            assertEquals(1, result.processing?.stepIndex)
        }
    }

    @Test fun `Structured retains negation refusal when only an incompatible local route remains`() {
        val transport = QueueTransport(ok("- Ship the order."))
        val result = run("do not ship the order", structuredPrompt, structured, listOf(firstCloud, local), transport)

        assertNull(result.text)
        assertFalse(result.isStyleUnavailable)
        assertEquals("model changed the meaning", CleanupFailureNotice.summarize(result.error))
        assertEquals(listOf("gpt-4o-mini"), transport.models)
    }

    @Test fun `local quantity refusal survives an unavailable cloud fallback`() {
        val raw = "send fifty dollars to Maya"
        val transport = QueueTransport(CleanupHttpOutcome.HttpError(503, "unavailable"))
        val result = run(
            raw, PostProcessor.NATURAL_PROMPT, CleanupStyleIntent.NATURAL, listOf(local, firstCloud), transport,
            localInference = LocalInferenceEngine { _, _, _, _, _ -> LocalInferenceResult.Success("Send $500 to Maya.") },
            localModelPath = { "/fake/local-model.gguf" },
        )

        assertNull(result.text)
        assertNull(result.processing)
        assertEquals("model changed a number", CleanupFailureNotice.summarize(result.error))
        assertEquals(listOf("gpt-4o-mini"), transport.models)
    }

    @Test fun `summarizing and caller-authored rewrites retain their output contracts`() {
        val raw = "save five examples and do not include the draft"
        val short = "Save the examples."
        for ((key, prompt) in listOf(
            CleanupPersonas.CONCISE.key to PostProcessor.CONCISE_PROMPT,
            "custom_persona_1" to (PostProcessor.STRUCTURED_PROMPT + "\nOmit details."),
        )) {
            val transport = QueueTransport(ok(short))
            val result = run(
                raw, PostProcessor.withKeepLanguage(prompt), PostProcessor.styleIntent(key, prompt),
                listOf(firstCloud), transport,
            )
            assertEquals(short, result.text)
            assertNull(result.error)
        }
    }

    @Test fun `Natural rejects changed quantity and credits the compatible fallback`() {
        val raw = "send fifty dollars to Maya and do not cancel the order"
        val safe = "Send $50 to Maya and do not cancel the order."
        val transport = QueueTransport(ok(safe.replace("$50", "$500")), ok(safe))
        val cursor = CleanupWaterfallCursor()

        val result = run(
            raw, PostProcessor.withKeepLanguage(PostProcessor.NATURAL_PROMPT), CleanupStyleIntent.NATURAL,
            listOf(firstCloud, secondCloud), transport, cursor,
        )

        assertEquals(safe, result.text)
        assertNull(result.error)
        assertEquals(listOf("gpt-4o-mini", "gpt-5.4-mini"), transport.models)
        assertEquals(1, result.processing?.stepIndex)
        assertEquals(1, cursor.startIndex(System.currentTimeMillis()))
    }

    @Test fun `explicit translation accepts the translated words and quantities`() {
        val spanish = "No envíes cinco cajas todavía. Quizás espera hasta el martes."
        val transport = QueueTransport(ok(spanish))

        val result = run(
            "do not send five boxes yet maybe wait until Tuesday",
            PostProcessor.withTranslation(PostProcessor.NATURAL_PROMPT, "Spanish"), CleanupStyleIntent.TRANSLATION,
            listOf(local, firstCloud), transport,
        )

        assertEquals(spanish, result.text)
        assertNull(result.error)
        assertEquals(listOf("gpt-4o-mini"), transport.models)
        assertEquals(1, result.processing?.stepIndex)
    }

    @Test fun `explicit Verbatim bypasses both guard and providers`() {
        val raw = "uh do not send fifty dollars yet"
        val transport = QueueTransport()

        val result = run(
            raw, PostProcessor.NATURAL_PROMPT, CleanupStyleIntent.VERBATIM,
            listOf(firstCloud, local), transport,
        )

        assertEquals(raw, result.text)
        assertNull(result.error)
        assertEquals(CleanupProcessingProfile.VERBATIM_BYPASS, result.processing?.profile)
        assertEquals(emptyList<String>(), transport.models)
    }
}
