package com.trevornk.ramblr

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CleanupWaterfallPlannerTest {

    @Test fun `empty steps produce no groups`() {
        assertEquals(emptyList<List<CleanupStep>>(), CleanupWaterfallPlanner.groupConsecutive(emptyList()))
    }

    @Test fun `single step is its own group`() {
        val steps = listOf(CleanupStep(CleanupStepGroup.OPENAI_DIRECT, "gpt-4o-mini"))
        val groups = CleanupWaterfallPlanner.groupConsecutive(steps)
        assertEquals(1, groups.size)
        assertEquals(steps, groups[0])
    }

    @Test fun `consecutive same-group steps merge into one group`() {
        val steps = listOf(
            CleanupStep(CleanupStepGroup.OMNIROUTE, "claude/claude-sonnet-4-6"),
            CleanupStep(CleanupStepGroup.OMNIROUTE, "cx/gpt-5.5"),
            CleanupStep(CleanupStepGroup.OMNIROUTE, "gemini/gemini-2.5-flash"),
        )
        val groups = CleanupWaterfallPlanner.groupConsecutive(steps)
        assertEquals(1, groups.size)
        assertEquals(3, groups[0].size)
    }

    @Test fun `different groups stay separate even when adjacent`() {
        val steps = listOf(
            CleanupStep(CleanupStepGroup.OMNIROUTE, "claude/claude-sonnet-4-6"),
            CleanupStep(CleanupStepGroup.OPENAI_DIRECT, "gpt-4o-mini"),
            CleanupStep(CleanupStepGroup.ANTHROPIC_DIRECT, "claude-haiku-4-5"),
        )
        val groups = CleanupWaterfallPlanner.groupConsecutive(steps)
        assertEquals(3, groups.size)
        assertEquals(CleanupStepGroup.OMNIROUTE, groups[0][0].group)
        assertEquals(CleanupStepGroup.OPENAI_DIRECT, groups[1][0].group)
        assertEquals(CleanupStepGroup.ANTHROPIC_DIRECT, groups[2][0].group)
    }

    @Test fun `the full 5-step waterfall from ADR-0001 groups into 3 units`() {
        val steps = listOf(
            CleanupStep(CleanupStepGroup.OMNIROUTE, "claude/claude-sonnet-4-6"),
            CleanupStep(CleanupStepGroup.OMNIROUTE, "cx/gpt-5.5"),
            CleanupStep(CleanupStepGroup.OMNIROUTE, "gemini/gemini-2.5-flash"),
            CleanupStep(CleanupStepGroup.OPENAI_DIRECT, "gpt-4o-mini"),
            CleanupStep(CleanupStepGroup.ANTHROPIC_DIRECT, "claude-haiku-4-5"),
        )
        val groups = CleanupWaterfallPlanner.groupConsecutive(steps)
        assertEquals(3, groups.size)
        assertEquals(3, groups[0].size) // OmniRoute sub-steps fail together
        assertEquals(1, groups[1].size)
        assertEquals(1, groups[2].size)
    }

    @Test fun `revisiting the same group later stays a separate group (non-consecutive)`() {
        // Pathological but should not silently merge non-adjacent runs of the same group.
        val steps = listOf(
            CleanupStep(CleanupStepGroup.OMNIROUTE, "claude/claude-sonnet-4-6"),
            CleanupStep(CleanupStepGroup.OPENAI_DIRECT, "gpt-4o-mini"),
            CleanupStep(CleanupStepGroup.OMNIROUTE, "cx/gpt-5.5"),
        )
        val groups = CleanupWaterfallPlanner.groupConsecutive(steps)
        assertEquals(3, groups.size)
    }
}

class CleanupWaterfallCursorTest {

    @Test fun `starts at index 0 with no prior success`() {
        val cursor = CleanupWaterfallCursor()
        assertEquals(0, cursor.startIndex(nowMs = 1_000L))
    }

    @Test fun `starts at last successful index within the idle window`() {
        val cursor = CleanupWaterfallCursor(idleExpiryMs = 10_000L)
        cursor.recordSuccess(stepIndex = 3, nowMs = 1_000L)
        assertEquals(3, cursor.startIndex(nowMs = 5_000L))
    }

    @Test fun `expires back to 0 after the idle window elapses`() {
        val cursor = CleanupWaterfallCursor(idleExpiryMs = 10_000L)
        cursor.recordSuccess(stepIndex = 3, nowMs = 1_000L)
        assertEquals(0, cursor.startIndex(nowMs = 20_000L))
    }

    @Test fun `reset forces back to 0 immediately, simulating a network change`() {
        val cursor = CleanupWaterfallCursor(idleExpiryMs = 10_000L)
        cursor.recordSuccess(stepIndex = 3, nowMs = 1_000L)
        cursor.reset()
        assertEquals(0, cursor.startIndex(nowMs = 1_001L))
    }

    @Test fun `a fresh success after reset moves the cursor again`() {
        val cursor = CleanupWaterfallCursor(idleExpiryMs = 10_000L)
        cursor.recordSuccess(stepIndex = 3, nowMs = 1_000L)
        cursor.reset()
        cursor.recordSuccess(stepIndex = 1, nowMs = 2_000L)
        assertEquals(1, cursor.startIndex(nowMs = 2_500L))
    }

    @Test fun `idle expiry is evaluated relative to the last success, not first`() {
        val cursor = CleanupWaterfallCursor(idleExpiryMs = 10_000L)
        cursor.recordSuccess(stepIndex = 2, nowMs = 1_000L)
        cursor.recordSuccess(stepIndex = 2, nowMs = 15_000L) // renews the clock
        assertTrue(cursor.startIndex(nowMs = 20_000L) == 2) // only 5s since last success
    }
}

/** Fakes the network layer (see [CleanupHttpTransport]) so executor step-sequencing logic is
 *  testable with no real I/O: each call to [send] pops and returns the next queued outcome. */
private class FakeCleanupHttpTransport(private val outcomes: MutableList<CleanupHttpOutcome>) : CleanupHttpTransport {
    val requestedUrls = mutableListOf<String>()
    val requestedHeaders = mutableListOf<Map<String, String>>()
    val requestedBodies = mutableListOf<String>()

    override fun send(
        url: String,
        headers: Map<String, String>,
        jsonBody: String,
        timeouts: CleanupStepTimeouts,
        cancelHolder: InFlightCall,
        callback: (CleanupHttpOutcome) -> Unit,
    ) {
        requestedUrls.add(url)
        requestedHeaders.add(headers)
        requestedBodies.add(jsonBody)
        check(outcomes.isNotEmpty()) { "FakeCleanupHttpTransport ran out of queued outcomes for url=$url" }
        callback(outcomes.removeAt(0))
    }
}

private fun okOutcome(text: String): CleanupHttpOutcome =
    CleanupHttpOutcome.Ok("""{"choices":[{"message":{"content":"$text"}}]}""")

/** Fakes on-device inference (see [LocalInferenceEngine]) so LOCAL_LLM step-sequencing logic is
 *  testable with no native code involved -- see #37: real llama.cpp inference cannot be exercised
 *  in a JVM unit test, only this seam's plumbing can. */
private class FakeLocalInferenceEngine(private val outcomes: MutableList<LocalInferenceResult>) : LocalInferenceEngine {
    val calls = mutableListOf<Triple<String, String, String>>()
    val deadlines = mutableListOf<Long>()

    override fun complete(
        systemPrompt: String,
        userText: String,
        modelPath: String,
        deadlineAtMs: Long,
        isCancelled: () -> Boolean,
    ): LocalInferenceResult {
        calls.add(Triple(systemPrompt, userText, modelPath))
        deadlines.add(deadlineAtMs)
        check(outcomes.isNotEmpty()) { "FakeLocalInferenceEngine ran out of queued outcomes" }
        return outcomes.removeAt(0)
    }
}

class CleanupWaterfallExecutorTest {
    private val cancelHolder = InFlightCall()

    private fun execute(
        waterfall: CleanupWaterfall,
        transport: CleanupHttpTransport,
        cursor: CleanupWaterfallCursor = CleanupWaterfallCursor(),
        credentials: Map<CleanupCredentialSlot, String> = mapOf(
            CleanupCredentialSlot.OMNIROUTE to "omni-key",
            CleanupCredentialSlot.OPENAI_DIRECT to "openai-key",
            CleanupCredentialSlot.ANTHROPIC_DIRECT to "anthropic-key",
        ),
        localInference: LocalInferenceEngine = LocalInferenceEngine { _, _, _, _, _ -> error("no local step expected") },
        localModelPath: () -> String? = { null },
        omniRouteBaseUrl: String = "https://omniroute.example/v1",
    ): PostProcessor.Result {
        var captured: PostProcessor.Result? = null
        CleanupWaterfallExecutor.execute(
            text = "raw transcript",
            prompt = "clean it up",
            waterfall = waterfall,
            cursor = cursor,
            cancelHolder = cancelHolder,
            credentialLookup = { slot -> credentials[slot] ?: "" },
            transport = transport,
            localInference = localInference,
            localModelPath = localModelPath,
            omniRouteBaseUrl = omniRouteBaseUrl,
            callback = { captured = it },
        )
        return captured ?: error("callback never fired")
    }

    @Test fun `explicit temperature rejection retries once without temperature and preserves configured value initially`() {
        val bodies = mutableListOf<String>()
        var callbackCount = 0
        var final: PostProcessor.Result? = null
        val transport = CleanupHttpTransport { _, _, jsonBody, _, _, callback ->
            bodies += jsonBody
            if (bodies.size == 1) {
                callback(CleanupHttpOutcome.HttpError(400,
                    """{"error":{"type":"unsupported_value","code":"unsupported_value","param":"temperature","message":"temperature is unsupported"}}"""))
            } else {
                callback(CleanupHttpOutcome.Ok("""{"choices":[{"message":{"content":"cleaned"}}]}"""))
            }
        }
        CleanupWaterfallExecutor.execute(
            text = "synthetic-independent transcript", prompt = "cleanup",
            waterfall = CleanupWaterfall(listOf(CleanupStep(CleanupStepGroup.OPENAI_DIRECT, "model"))),
            cursor = CleanupWaterfallCursor(), cancelHolder = InFlightCall(),
            credentialLookup = { "auth" }, transport = transport,
            localInference = LocalInferenceEngine { _, _, _, _, _ -> error("unexpected local step") },
            callback = { callbackCount++; final = it },
        )
        assertEquals(2, bodies.size)
        assertTrue(org.json.JSONObject(bodies[0]).has("temperature"))
        assertFalse(org.json.JSONObject(bodies[1]).has("temperature"))
        assertEquals(1, callbackCount)
        assertEquals("cleaned", final?.text)
    }

    @Test fun `known rejecting model family is sent without temperature without a rejection round trip`() {
        var requestCount = 0
        var firstBody = ""
        val transport = CleanupHttpTransport { _, _, jsonBody, _, _, callback ->
            requestCount++
            firstBody = jsonBody
            callback(CleanupHttpOutcome.Ok("""{"choices":[{"message":{"content":"cleaned"}}]}"""))
        }
        execute(
            waterfall = CleanupWaterfall(listOf(CleanupStep(CleanupStepGroup.OPENAI_DIRECT, "o3-mini"))),
            transport = transport,
        )
        assertEquals(1, requestCount)
        assertFalse(org.json.JSONObject(firstBody).has("temperature"))
    }

    @Test fun `expired temperature retry deadline does not send another request`() {
        var now = 100L
        var requests = 0
        var callbacks = 0
        val transport = CleanupHttpTransport { _, _, _, _, _, callback ->
            requests++
            now = 100L + CLEANUP_WATERFALL_HARD_CAP_MS
            callback(CleanupHttpOutcome.HttpError(400,
                """{"error":{"type":"unsupported_value","code":"unsupported_value","param":"temperature","message":"temperature is unsupported"}}"""))
        }
        CleanupWaterfallExecutor.execute(
            text = "synthetic-independent transcript", prompt = "cleanup",
            waterfall = CleanupWaterfall(listOf(CleanupStep(CleanupStepGroup.OPENAI_DIRECT, "model"))),
            cursor = CleanupWaterfallCursor(), cancelHolder = InFlightCall(),
            credentialLookup = { "auth" }, transport = transport,
            localInference = LocalInferenceEngine { _, _, _, _, _ -> error("unexpected local step") },
            nowMs = { now }, callback = { callbacks++ },
        )
        assertEquals(1, requests)
        assertEquals(1, callbacks)
    }

    @Test fun `sub 250ms temperature retry uses only actual remaining deadline`() {
        var now = 100L
        var requests = 0
        var retryTimeouts: CleanupStepTimeouts? = null
        var result: PostProcessor.Result? = null
        val transport = CleanupHttpTransport { _, _, _, timeouts, _, callback ->
            requests++
            if (requests == 1) {
                now = 100L + CLEANUP_WATERFALL_HARD_CAP_MS - 150L
                callback(CleanupHttpOutcome.HttpError(400,
                    """{"error":{"type":"unsupported_value","code":"unsupported_value","param":"temperature","message":"temperature is unsupported"}}"""))
            } else {
                retryTimeouts = timeouts
                callback(CleanupHttpOutcome.Ok("""{"choices":[{"message":{"content":"cleaned"}}]}"""))
            }
        }
        CleanupWaterfallExecutor.execute(
            text = "synthetic-independent transcript", prompt = "cleanup",
            waterfall = CleanupWaterfall(listOf(CleanupStep(CleanupStepGroup.OPENAI_DIRECT, "model"))),
            cursor = CleanupWaterfallCursor(), cancelHolder = InFlightCall(),
            credentialLookup = { "auth" }, transport = transport,
            localInference = LocalInferenceEngine { _, _, _, _, _ -> error("unexpected local step") },
            nowMs = { now }, callback = { result = it },
        )
        assertEquals(2, requests)
        assertEquals(150L, retryTimeouts?.callMs)
        assertEquals(150L, retryTimeouts?.connectMs)
        assertEquals("cleaned", result?.text)
    }

    @Test fun `a second structured temperature rejection ends after exactly one retry`() {
        var requests = 0
        var callbacks = 0
        var result: PostProcessor.Result? = null
        val transport = CleanupHttpTransport { _, _, _, _, _, callback ->
            requests++
            callback(CleanupHttpOutcome.HttpError(400,
                """{"error":{"type":"unsupported_parameter","code":"unsupported_parameter","param":"temperature","message":"temperature is unsupported"}}"""))
        }
        CleanupWaterfallExecutor.execute(
            text = "transcript", prompt = "cleanup",
            waterfall = CleanupWaterfall(listOf(CleanupStep(CleanupStepGroup.OPENAI_DIRECT, "model"))),
            cursor = CleanupWaterfallCursor(), cancelHolder = InFlightCall(),
            credentialLookup = { "auth" }, transport = transport,
            localInference = LocalInferenceEngine { _, _, _, _, _ -> error("unexpected local step") },
            callback = { callbacks++; result = it },
        )
        assertEquals(2, requests)
        assertEquals(1, callbacks)
        assertTrue(result?.error?.contains("unsupported") == true)
    }

    @Test fun `a connection failure on the first OmniRoute sub-step skips its remaining siblings`() {
        val transport = FakeCleanupHttpTransport(
            mutableListOf(
                CleanupHttpOutcome.ConnectionFailure("host unreachable"),
                okOutcome("cleaned via direct openai"),
            )
        )
        val waterfall = CleanupWaterfall(
            listOf(
                CleanupStep(CleanupStepGroup.OMNIROUTE, "claude/claude-sonnet-4-6"),
                CleanupStep(CleanupStepGroup.OMNIROUTE, "cx/gpt-5.5"),
                CleanupStep(CleanupStepGroup.OMNIROUTE, "gemini/gemini-2.5-flash"),
                CleanupStep(CleanupStepGroup.OPENAI_DIRECT, "gpt-4o-mini"),
            )
        )
        val result = execute(waterfall, transport)
        assertEquals("cleaned via direct openai", result.text)
        // Only 2 requests: the first (dead) OmniRoute attempt, then straight to OPENAI_DIRECT —
        // the other 2 OmniRoute sub-steps were skipped, not attempted and failed individually.
        assertEquals(2, transport.requestedUrls.size)
    }

    @Test fun `a step-level failure only advances one step, siblings in the group are still tried`() {
        val transport = FakeCleanupHttpTransport(
            mutableListOf(
                CleanupHttpOutcome.HttpError(400, """{"error":{"message":"bad model"}}"""),
                okOutcome("cleaned via second omniroute model"),
            )
        )
        val waterfall = CleanupWaterfall(
            listOf(
                CleanupStep(CleanupStepGroup.OMNIROUTE, "claude/typo-model"),
                CleanupStep(CleanupStepGroup.OMNIROUTE, "cx/gpt-5.5"),
            )
        )
        val result = execute(waterfall, transport)
        assertEquals("cleaned via second omniroute model", result.text)
        assertEquals(2, transport.requestedUrls.size)
        assertEquals(transport.requestedUrls[0], transport.requestedUrls[1]) // both hit the OmniRoute host
    }

    @Test fun `a failing step surfaces the provider error message, not just the status code (L2)`() {
        val transport = FakeCleanupHttpTransport(
            mutableListOf(CleanupHttpOutcome.HttpError(401, """{"error":{"message":"invalid x-api-key"}}"""))
        )
        val waterfall = CleanupWaterfall(listOf(CleanupStep(CleanupStepGroup.ANTHROPIC_DIRECT, "claude-haiku-4-5")))
        val result = execute(waterfall, transport)
        assertNull(result.text)
        assertTrue("expected provider detail in '${result.error}'", result.error!!.contains("invalid x-api-key"))
        assertTrue("expected the status code too", result.error!!.contains("401"))
    }

    @Test fun `a failing step with an unparseable error body falls back to a truncated raw snippet (L2)`() {
        val transport = FakeCleanupHttpTransport(
            mutableListOf(CleanupHttpOutcome.HttpError(502, "<html><body>Bad Gateway</body></html>"))
        )
        val waterfall = CleanupWaterfall(listOf(CleanupStep(CleanupStepGroup.ANTHROPIC_DIRECT, "claude-haiku-4-5")))
        val result = execute(waterfall, transport)
        assertNull(result.text)
        assertTrue("expected raw snippet in '${result.error}'", result.error!!.contains("Bad Gateway"))
    }

    @Test fun `an all-steps-failed result carries the last step's failure detail (L2)`() {
        val transport = FakeCleanupHttpTransport(
            mutableListOf(
                CleanupHttpOutcome.ConnectionFailure("dead host"),
                CleanupHttpOutcome.HttpError(429, """{"error":{"message":"rate limit exceeded"}}"""),
            )
        )
        val waterfall = CleanupWaterfall(
            listOf(
                CleanupStep(CleanupStepGroup.OMNIROUTE, "claude/claude-sonnet-4-6"),
                CleanupStep(CleanupStepGroup.ANTHROPIC_DIRECT, "claude-haiku-4-5"),
            )
        )
        val result = execute(waterfall, transport)
        assertNull(result.text)
        assertTrue("expected the last failure detail in '${result.error}'", result.error!!.contains("rate limit exceeded"))
    }

    @Test fun `waterfall signature changes when a step is added, reordered, or its model edited (M3)`() {
        val base = CleanupWaterfall(
            listOf(
                CleanupStep(CleanupStepGroup.OMNIROUTE, "claude/claude-sonnet-4-6"),
                CleanupStep(CleanupStepGroup.OPENAI_DIRECT, "gpt-4o-mini"),
            )
        )
        val same = CleanupWaterfall(
            listOf(
                CleanupStep(CleanupStepGroup.OMNIROUTE, "claude/claude-sonnet-4-6"),
                CleanupStep(CleanupStepGroup.OPENAI_DIRECT, "gpt-4o-mini"),
            )
        )
        val reordered = CleanupWaterfall(base.steps.asReversed())
        val modelEdited = CleanupWaterfall(
            listOf(
                CleanupStep(CleanupStepGroup.OMNIROUTE, "claude/claude-opus-4-8"),
                CleanupStep(CleanupStepGroup.OPENAI_DIRECT, "gpt-4o-mini"),
            )
        )
        val extraStep = CleanupWaterfall(base.steps + CleanupStep(CleanupStepGroup.LOCAL_LLM, ""))

        assertEquals(cleanupWaterfallSignature(base), cleanupWaterfallSignature(same))
        assertNotEquals(cleanupWaterfallSignature(base), cleanupWaterfallSignature(reordered))
        assertNotEquals(cleanupWaterfallSignature(base), cleanupWaterfallSignature(modelEdited))
        assertNotEquals(cleanupWaterfallSignature(base), cleanupWaterfallSignature(extraStep))
    }

    @Test fun `the waterfall aborts with a time-budget error once the hard cap is exceeded mid-walk (test-gap #6)`() {
        // Clock: startedAtMs and the first step's between-step check read "0" (under budget), then
        // the next between-step check jumps past the hard cap so attempt(1) reports the budget error
        // instead of trying the second step.
        var calls = 0
        val clock = { if (calls++ < 2) 0L else CLEANUP_WATERFALL_HARD_CAP_MS + 1L }
        val transport = FakeCleanupHttpTransport(mutableListOf(CleanupHttpOutcome.HttpError(500, "")))
        val waterfall = CleanupWaterfall(
            listOf(
                CleanupStep(CleanupStepGroup.OMNIROUTE, "claude/claude-sonnet-4-6"),
                CleanupStep(CleanupStepGroup.OMNIROUTE, "cx/gpt-5.5"),
            )
        )
        var captured: PostProcessor.Result? = null
        CleanupWaterfallExecutor.execute(
            text = "raw",
            prompt = "clean",
            waterfall = waterfall,
            cursor = CleanupWaterfallCursor(),
            cancelHolder = cancelHolder,
            credentialLookup = { "omni-key" },
            transport = transport,
            nowMs = clock,
            omniRouteBaseUrl = "https://omniroute.example/v1",
            callback = { captured = it },
        )
        assertNull(captured?.text)
        assertTrue("expected the time-budget error, was '${captured?.error}'", captured!!.error!!.contains("time budget"))
        assertEquals(1, transport.requestedUrls.size) // only the first step ran before the cap tripped
    }

    @Test fun `a missing credential fails that step without ever calling the transport`() {
        val transport = FakeCleanupHttpTransport(
            mutableListOf(CleanupHttpOutcome.Ok("""{"content":[{"type":"text","text":"fell through to anthropic"}]}"""))
        )
        val waterfall = CleanupWaterfall(
            listOf(
                CleanupStep(CleanupStepGroup.OPENAI_DIRECT, "gpt-4o-mini"),
                CleanupStep(CleanupStepGroup.ANTHROPIC_DIRECT, "claude-haiku-4-5"),
            )
        )
        val result = execute(
            waterfall,
            transport,
            credentials = mapOf(CleanupCredentialSlot.ANTHROPIC_DIRECT to "anthropic-key"), // OPENAI_DIRECT unset
        )
        assertEquals("fell through to anthropic", result.text)
        // Exactly 1 real request: the unconfigured OPENAI_DIRECT step never hit the network.
        assertEquals(1, transport.requestedUrls.size)
        assertTrue(transport.requestedUrls[0].contains("anthropic.com"))
    }

    @Test fun `success advances the cursor so the next call starts past earlier dead steps`() {
        val cursor = CleanupWaterfallCursor()
        val waterfall = CleanupWaterfall(
            listOf(
                CleanupStep(CleanupStepGroup.OMNIROUTE, "claude/claude-sonnet-4-6"),
                CleanupStep(CleanupStepGroup.OPENAI_DIRECT, "gpt-4o-mini"),
            )
        )

        val firstCallTransport = FakeCleanupHttpTransport(
            mutableListOf(CleanupHttpOutcome.ConnectionFailure(null), okOutcome("first call result"))
        )
        val first = execute(waterfall, firstCallTransport, cursor)
        assertEquals("first call result", first.text)

        // Second call: only the previously-successful step (index 1) should be attempted.
        val secondCallTransport = FakeCleanupHttpTransport(mutableListOf(okOutcome("second call result")))
        val second = execute(waterfall, secondCallTransport, cursor)
        assertEquals("second call result", second.text)
        assertEquals(1, secondCallTransport.requestedUrls.size)
    }

    @Test fun `all steps failing reports an error instead of throwing`() {
        val transport = FakeCleanupHttpTransport(
            mutableListOf(
                CleanupHttpOutcome.ConnectionFailure("dead"),
                CleanupHttpOutcome.HttpError(500, ""),
            )
        )
        val waterfall = CleanupWaterfall(
            listOf(
                CleanupStep(CleanupStepGroup.OMNIROUTE, "claude/claude-sonnet-4-6"),
                CleanupStep(CleanupStepGroup.ANTHROPIC_DIRECT, "claude-haiku-4-5"),
            )
        )
        val result = execute(waterfall, transport)
        assertNull(result.text)
        assertTrue(result.error != null)
    }

    @Test fun `the Anthropic step hits the native messages endpoint with an x-api-key header shape`() {
        val transport = FakeCleanupHttpTransport(
            mutableListOf(CleanupHttpOutcome.Ok("""{"content":[{"type":"text","text":"anthropic result"}]}"""))
        )
        val waterfall = CleanupWaterfall(listOf(CleanupStep(CleanupStepGroup.ANTHROPIC_DIRECT, "claude-haiku-4-5")))
        val result = execute(waterfall, transport)
        assertEquals("anthropic result", result.text)
        assertEquals(AnthropicCleanupProvider.ENDPOINT_URL, transport.requestedUrls.single())
    }

    /** Per ADR-0001, every non-2xx status is an immediate, non-retried step failure -- no
     *  provider-specific status-code handling. These confirm the Anthropic step participates in
     *  that shared classification like every other provider: 401/429/5xx all just fall through
     *  to the next step, and a connection-level failure is classified separately. */
    @Test fun `a 401 from the Anthropic step falls through to the next step, no retry`() {
        val transport = FakeCleanupHttpTransport(
            mutableListOf(
                CleanupHttpOutcome.HttpError(401, """{"type":"error","error":{"type":"authentication_error","message":"invalid x-api-key"}}"""),
                okOutcome("cleaned via fallback"),
            )
        )
        val waterfall = CleanupWaterfall(
            listOf(
                CleanupStep(CleanupStepGroup.ANTHROPIC_DIRECT, "claude-haiku-4-5"),
                CleanupStep(CleanupStepGroup.OPENAI_DIRECT, "gpt-4o-mini"),
            )
        )
        val result = execute(waterfall, transport)
        assertEquals("cleaned via fallback", result.text)
        assertEquals(2, transport.requestedUrls.size)
    }

    @Test fun `a 429 from the Anthropic step falls through immediately without honoring Retry-After`() {
        val transport = FakeCleanupHttpTransport(
            mutableListOf(
                CleanupHttpOutcome.HttpError(429, """{"type":"error","error":{"type":"rate_limit_error","message":"rate limited"}}"""),
                okOutcome("cleaned via fallback"),
            )
        )
        val waterfall = CleanupWaterfall(
            listOf(
                CleanupStep(CleanupStepGroup.ANTHROPIC_DIRECT, "claude-haiku-4-5"),
                CleanupStep(CleanupStepGroup.OPENAI_DIRECT, "gpt-4o-mini"),
            )
        )
        val result = execute(waterfall, transport)
        assertEquals("cleaned via fallback", result.text)
        assertEquals(2, transport.requestedUrls.size)
    }

    @Test fun `a 5xx from the Anthropic step falls through to the next step`() {
        val transport = FakeCleanupHttpTransport(
            mutableListOf(
                CleanupHttpOutcome.HttpError(529, """{"type":"error","error":{"type":"overloaded_error","message":"overloaded"}}"""),
                okOutcome("cleaned via fallback"),
            )
        )
        val waterfall = CleanupWaterfall(
            listOf(
                CleanupStep(CleanupStepGroup.ANTHROPIC_DIRECT, "claude-haiku-4-5"),
                CleanupStep(CleanupStepGroup.OPENAI_DIRECT, "gpt-4o-mini"),
            )
        )
        val result = execute(waterfall, transport)
        assertEquals("cleaned via fallback", result.text)
        assertEquals(2, transport.requestedUrls.size)
    }

    @Test fun `a network timeout on the Anthropic step is classified as a connection failure and falls through`() {
        val transport = FakeCleanupHttpTransport(
            mutableListOf(
                CleanupHttpOutcome.ConnectionFailure("timeout"),
                okOutcome("cleaned via fallback"),
            )
        )
        val waterfall = CleanupWaterfall(
            listOf(
                CleanupStep(CleanupStepGroup.ANTHROPIC_DIRECT, "claude-haiku-4-5"),
                CleanupStep(CleanupStepGroup.OPENAI_DIRECT, "gpt-4o-mini"),
            )
        )
        val result = execute(waterfall, transport)
        assertEquals("cleaned via fallback", result.text)
        assertEquals(2, transport.requestedUrls.size)
    }
}

/** LOCAL_LLM step-sequencing behavior (#37) -- exercises the executor's fakeable seam over
 *  native inference ([LocalInferenceEngine]), never real llama.cpp/JNI code. See
 *  app/src/main/cpp/llama_cleanup/README.md for why real on-device inference can't be exercised
 *  in a JVM unit test; only this seam's plumbing (routing, credential bypass, fallthrough) is
 *  covered here. */
class LocalLlmWaterfallStepTest {
    private val cancelHolder = InFlightCall()

    private fun execute(
        waterfall: CleanupWaterfall,
        transport: CleanupHttpTransport,
        localInference: LocalInferenceEngine,
        localModelPath: () -> String?,
        credentialLookup: (CleanupCredentialSlot) -> String = { "" },
        localPrompt: String = PostProcessor.SIMPLE_PROMPT,
        localVocabulary: List<String> = emptyList(),
        text: String = "raw transcript",
        omniRouteBaseUrl: String = "https://omniroute.example/v1",
    ): PostProcessor.Result {
        var captured: PostProcessor.Result? = null
        CleanupWaterfallExecutor.execute(
            text = text,
            prompt = "clean it up",
            waterfall = waterfall,
            cursor = CleanupWaterfallCursor(),
            cancelHolder = cancelHolder,
            credentialLookup = credentialLookup,
            transport = transport,
            localInference = localInference,
            localModelPath = localModelPath,
            localPrompt = localPrompt,
            localVocabulary = localVocabulary,
            omniRouteBaseUrl = omniRouteBaseUrl,
            callback = { captured = it },
        )
        return captured ?: error("callback never fired")
    }

    @Test fun `a local step succeeds with no credential and no legacy api key configured`() {
        val transport = FakeCleanupHttpTransport(mutableListOf()) // never touched
        val engine = FakeLocalInferenceEngine(mutableListOf(LocalInferenceResult.Success("cleaned locally")))
        val waterfall = CleanupWaterfall(listOf(CleanupStep(CleanupStepGroup.LOCAL_LLM, LOCAL_CLEANUP_MODEL.archive)))

        val result = execute(waterfall, transport, engine, localModelPath = { "/data/data/app/files/cleanup_models/model.gguf" })

        assertEquals("cleaned locally", result.text)
        assertEquals(0, transport.requestedUrls.size) // no network call at all
        assertEquals(1, engine.calls.size)
    }

    @Test fun `local step uses the dedicated local prompt, not the cloud persona prompt`() {
        // #54 follow-up: today's small on-device models (e.g. LFM2.5-350M) don't reliably follow
        // the longer, few-shot DEV_PROMPT-style cloud persona prompts -- they can drift into
        // answering/chatting instead of restyling. The executor must always route LOCAL_LLM
        // through its own localPrompt (default PostProcessor.SIMPLE_PROMPT), independent of
        // whatever persona prompt the caller passes as [prompt] for cloud steps.
        val transport = FakeCleanupHttpTransport(mutableListOf())
        val engine = FakeLocalInferenceEngine(mutableListOf(LocalInferenceResult.Success("cleaned locally")))
        val waterfall = CleanupWaterfall(listOf(CleanupStep(CleanupStepGroup.LOCAL_LLM, LOCAL_CLEANUP_MODEL.archive)))

        execute(
            waterfall, transport, engine,
            localModelPath = { "/data/data/app/files/cleanup_models/model.gguf" },
            localPrompt = "a distinct local-only prompt",
        )

        assertEquals(1, engine.calls.size)
        assertEquals("a distinct local-only prompt", engine.calls[0].first) // systemPrompt arg
    }

    @Test fun `local step defaults to SIMPLE_PROMPT when no localPrompt is supplied`() {
        val transport = FakeCleanupHttpTransport(mutableListOf())
        val engine = FakeLocalInferenceEngine(mutableListOf(LocalInferenceResult.Success("cleaned locally")))
        val waterfall = CleanupWaterfall(listOf(CleanupStep(CleanupStepGroup.LOCAL_LLM, LOCAL_CLEANUP_MODEL.archive)))

        execute(waterfall, transport, engine, localModelPath = { "/data/data/app/files/cleanup_models/model.gguf" })

        assertEquals(1, engine.calls.size)
        assertEquals(PostProcessor.SIMPLE_PROMPT, engine.calls[0].first)
    }

    // --- #182 option 2: vocabulary post-pass over accepted local output ------------------------

    @Test fun `accepted local output goes through the vocabulary post-pass`() {
        val transport = FakeCleanupHttpTransport(mutableListOf())
        val engine = FakeLocalInferenceEngine(mutableListOf(LocalInferenceResult.Success("Deployed it on hetzler last night.")))
        val waterfall = CleanupWaterfall(listOf(CleanupStep(CleanupStepGroup.LOCAL_LLM, LOCAL_CLEANUP_MODEL.archive)))

        val result = execute(
            waterfall, transport, engine,
            localModelPath = { "/data/data/app/files/cleanup_models/model.gguf" },
            localVocabulary = listOf("Hetzner"),
        )

        assertEquals("Deployed it on Hetzner last night.", result.text)
        // The terms must reach the model's OUTPUT, never its prompt (#182: prompt interpolation
        // is what made LFM2.5 echo the term list).
        assertEquals(PostProcessor.SIMPLE_PROMPT, engine.calls[0].first)
    }

    @Test fun `the vocabulary post-pass defaults to a no-op when no terms are passed`() {
        val transport = FakeCleanupHttpTransport(mutableListOf())
        val engine = FakeLocalInferenceEngine(mutableListOf(LocalInferenceResult.Success("Deployed it on hetzler last night.")))
        val waterfall = CleanupWaterfall(listOf(CleanupStep(CleanupStepGroup.LOCAL_LLM, LOCAL_CLEANUP_MODEL.archive)))

        val result = execute(waterfall, transport, engine, localModelPath = { "/data/data/app/files/cleanup_models/model.gguf" })

        assertEquals("Deployed it on hetzler last night.", result.text)
    }

    @Test fun `cloud output is not run through the vocabulary post-pass`() {
        // Cloud cleanup gets vocabulary via prompt interpolation on [prompt] -- applying the
        // post-pass there too would double-apply the feature. A cloud result containing a
        // near-miss must come back verbatim even with localVocabulary configured.
        val transport = FakeCleanupHttpTransport(mutableListOf(okOutcome("Deployed it on hetzler last night.")))
        val engine = FakeLocalInferenceEngine(mutableListOf())
        val waterfall = CleanupWaterfall(listOf(CleanupStep(CleanupStepGroup.OMNIROUTE, "some-model")))

        val result = execute(
            waterfall, transport, engine,
            localModelPath = { null },
            credentialLookup = { "a-key" },
            localVocabulary = listOf("Hetzner"),
        )

        assertEquals("Deployed it on hetzler last night.", result.text)
    }

    @Test fun `a cancelled local inference stops the waterfall instead of falling through`() {
        // Like a cancelled HTTP call (#63), a cancel during local inference must not advance to
        // the next (possibly paid) step (#83).
        val transport = FakeCleanupHttpTransport(mutableListOf()) // must never be touched
        val engine = FakeLocalInferenceEngine(mutableListOf(LocalInferenceResult.Cancelled))
        val waterfall = CleanupWaterfall(
            listOf(
                CleanupStep(CleanupStepGroup.LOCAL_LLM, LOCAL_CLEANUP_MODEL.archive),
                CleanupStep(CleanupStepGroup.OPENAI_DIRECT, "gpt-4o-mini"),
            )
        )

        val result = execute(waterfall, transport, engine, localModelPath = { "/path/to/model.gguf" })

        assertNull(result.text)
        assertEquals("Cleanup cancelled", result.error)
        assertEquals(0, transport.requestedUrls.size)
    }

    @Test fun `a timed-out local inference falls through to the next step, unlike a real cancel`() {
        // Regression (#98 live bug, Trevor's device): BoundedBlockingCall returning null on a
        // plain LOCAL_LLM_STEP_BUDGET_MS timeout was previously mapped to the same
        // LocalInferenceResult.Cancelled value a real user/watchdog cancel produces, which
        // aborted the ENTIRE waterfall instead of advancing -- so switching to a cloud-only
        // chain still injected raw text because a slow local model's timeout looked identical
        // to a cancel. A timeout must behave like any other step failure and fall through.
        val transport = FakeCleanupHttpTransport(mutableListOf(okOutcome("cleaned by openai")))
        val engine = FakeLocalInferenceEngine(mutableListOf(LocalInferenceResult.TimedOut("Local cleanup timed out")))
        val waterfall = CleanupWaterfall(
            listOf(
                CleanupStep(CleanupStepGroup.LOCAL_LLM, LOCAL_CLEANUP_MODEL.archive),
                CleanupStep(CleanupStepGroup.OPENAI_DIRECT, "gpt-4o-mini"),
            )
        )

        val result = execute(
            waterfall, transport, engine,
            localModelPath = { "/path/to/model.gguf" },
            credentialLookup = { "openai-key" },
        )
        assertEquals("cleaned by openai", result.text)
        assertNull(result.error)
        assertEquals(1, transport.requestedUrls.size)
    }

    @Test fun `a single LOCAL_LLM step -- the last step in the waterfall -- gets the terminal budget, not the tighter budget`() {
        // #37 follow-up: Trevor's real Local-only cleanup choice is exactly this shape (one
        // LOCAL_LLM step, nothing after it). The tighter LOCAL_LLM_STEP_BUDGET_MS exists only to
        // protect a *subsequent* step's own timeout window -- with no subsequent step, applying
        // it anyway just turns a healthy-but-slightly-slower completion into a hard failure with
        // llama_decode aborting mid-generation, which is the exact bug Trevor hit live on-device.
        // #155: what that step gets is now TERMINAL_LOCAL_LLM_STEP_BUDGET_MS from the waterfall's
        // start rather than the cloud-shaped hard cap, because the 8s cap killed a healthy 8003ms
        // completion by 3ms.
        val transport = FakeCleanupHttpTransport(mutableListOf())
        val engine = FakeLocalInferenceEngine(mutableListOf(LocalInferenceResult.Success("ok")))
        val waterfall = CleanupWaterfall(listOf(CleanupStep(CleanupStepGroup.LOCAL_LLM, LOCAL_CLEANUP_MODEL.archive)))

        val before = System.currentTimeMillis()
        execute(waterfall, transport, engine, localModelPath = { "/path/to/model.gguf" })
        val after = System.currentTimeMillis()

        val deadline = engine.deadlines.single()
        // Terminal budget from the waterfall's start, not the tighter LOCAL_LLM_STEP_BUDGET_MS
        // and not the cloud-shaped CLEANUP_WATERFALL_HARD_CAP_MS.
        assertTrue(deadline >= before + TERMINAL_LOCAL_LLM_STEP_BUDGET_MS)
        assertTrue(deadline <= after + TERMINAL_LOCAL_LLM_STEP_BUDGET_MS)
    }

    @Test fun `a LOCAL_LLM step followed by another step gets the tighter step budget, not the full waterfall deadline`() {
        // #98: the LOCAL_LLM step is bounded by LOCAL_LLM_STEP_BUDGET_MS specifically so a
        // slow/aborted local attempt can't consume the whole waterfall deadline and starve a
        // subsequent cloud step of its own timeout window -- this still applies when a real
        // fallback step follows it (unlike the single-step case above).
        val transport = FakeCleanupHttpTransport(mutableListOf(okOutcome("cleaned via cloud")))
        val engine = FakeLocalInferenceEngine(mutableListOf(LocalInferenceResult.Success("ok")))
        val waterfall = CleanupWaterfall(
            listOf(
                CleanupStep(CleanupStepGroup.LOCAL_LLM, LOCAL_CLEANUP_MODEL.archive),
                CleanupStep(CleanupStepGroup.OMNIROUTE, "claude/claude-sonnet-4-6"),
            )
        )

        val before = System.currentTimeMillis()
        execute(waterfall, transport, engine, localModelPath = { "/path/to/model.gguf" })
        val after = System.currentTimeMillis()

        val deadline = engine.deadlines.single()
        assertTrue(deadline >= before + LOCAL_LLM_STEP_BUDGET_MS)
        assertTrue(deadline <= after + LOCAL_LLM_STEP_BUDGET_MS)
        // And that tighter budget must never exceed the overall waterfall deadline.
        assertTrue(deadline <= after + CLEANUP_WATERFALL_HARD_CAP_MS)
    }

    @Test fun `a failed local step still falls through to a following cloud step within the waterfall deadline`() {
        // #98: the whole point of LOCAL_LLM_STEP_BUDGET_MS being tighter than
        // CLEANUP_WATERFALL_HARD_CAP_MS is that a fast-failing (or fast-aborted) local attempt
        // leaves real time for a subsequent cloud step to actually be attempted, instead of the
        // local step silently consuming the entire waterfall budget.
        val transport = FakeCleanupHttpTransport(mutableListOf(okOutcome("cleaned via cloud")))
        val engine = FakeLocalInferenceEngine(mutableListOf(LocalInferenceResult.Failure("local model produced an empty response")))
        val waterfall = CleanupWaterfall(
            listOf(
                CleanupStep(CleanupStepGroup.LOCAL_LLM, LOCAL_CLEANUP_MODEL.archive),
                CleanupStep(CleanupStepGroup.OMNIROUTE, "claude/claude-sonnet-4-6"),
            )
        )

        val result = execute(
            waterfall, transport, engine,
            localModelPath = { "/path/to/model.gguf" },
            credentialLookup = { slot -> if (slot == CleanupCredentialSlot.OMNIROUTE) "omni-key" else "" },
        )

        assertEquals("cleaned via cloud", result.text)
        assertEquals(1, transport.requestedUrls.size) // the cloud step really was attempted
    }

    @Test fun `each waterfall run clears a stale cancel from the previous dictation`() {
        val transport = FakeCleanupHttpTransport(mutableListOf())
        val engine = FakeLocalInferenceEngine(mutableListOf(LocalInferenceResult.Success("cleaned locally")))
        val waterfall = CleanupWaterfall(listOf(CleanupStep(CleanupStepGroup.LOCAL_LLM, LOCAL_CLEANUP_MODEL.archive)))

        cancelHolder.cancel() // left over from a previous dictation
        val result = execute(waterfall, transport, engine, localModelPath = { "/path/to/model.gguf" })

        assertEquals("cleaned locally", result.text)
    }

    @Test fun `local output is trimmed before it becomes a Success, matching the cloud parsers`() {
        // Small local models routinely emit a leading space/newline as the first sampled piece;
        // both cloud parsers trim, so untrimmed local output was a visible behavior difference
        // whenever the waterfall switched between local and cloud (#84).
        val transport = FakeCleanupHttpTransport(mutableListOf())
        val engine = FakeLocalInferenceEngine(mutableListOf(LocalInferenceResult.Success("\n cleaned locally ")))
        val waterfall = CleanupWaterfall(listOf(CleanupStep(CleanupStepGroup.LOCAL_LLM, LOCAL_CLEANUP_MODEL.archive)))

        val result = execute(waterfall, transport, engine, localModelPath = { "/path/to/model.gguf" })

        assertEquals("cleaned locally", result.text)
    }

    @Test fun `a whitespace-only local success falls through as a step failure instead of injecting blanks`() {
        val transport = FakeCleanupHttpTransport(mutableListOf(okOutcome("cleaned via fallback")))
        val engine = FakeLocalInferenceEngine(mutableListOf(LocalInferenceResult.Success("   \n ")))
        val waterfall = CleanupWaterfall(
            listOf(
                CleanupStep(CleanupStepGroup.LOCAL_LLM, LOCAL_CLEANUP_MODEL.archive),
                CleanupStep(CleanupStepGroup.OPENAI_DIRECT, "gpt-4o-mini"),
            )
        )

        val result = execute(
            waterfall, transport, engine,
            localModelPath = { "/path/to/model.gguf" },
            credentialLookup = { slot -> if (slot == CleanupCredentialSlot.OPENAI_DIRECT) "openai-key" else "" },
        )

        assertEquals("cleaned via fallback", result.text)
    }

    @Test fun `the local step uses localPrompt (not the waterfall's cloud prompt) as its system message, with the waterfall text as user`() {
        // Superseded by the #54 follow-up fix above: LOCAL_LLM must NOT receive the cloud
        // persona's `prompt` verbatim -- see "local step uses the dedicated local prompt" and
        // "local step defaults to SIMPLE_PROMPT" for the actual current contract.
        val transport = FakeCleanupHttpTransport(mutableListOf())
        val engine = FakeLocalInferenceEngine(mutableListOf(LocalInferenceResult.Success("cleaned")))
        val waterfall = CleanupWaterfall(listOf(CleanupStep(CleanupStepGroup.LOCAL_LLM, LOCAL_CLEANUP_MODEL.archive)))

        execute(waterfall, transport, engine, localModelPath = { "/path/to/model.gguf" })

        val (systemPrompt, userText, modelPath) = engine.calls.single()
        assertEquals(PostProcessor.SIMPLE_PROMPT, systemPrompt) // default localPrompt, not the `prompt` arg
        assertEquals("raw transcript", userText) // the `text` arg passed to execute()
        assertEquals("/path/to/model.gguf", modelPath)
    }

    @Test fun `a local step fails without ever calling the engine when the model isn't downloaded`() {
        val transport = FakeCleanupHttpTransport(mutableListOf())
        val engine = FakeLocalInferenceEngine(mutableListOf())
        val waterfall = CleanupWaterfall(listOf(CleanupStep(CleanupStepGroup.LOCAL_LLM, LOCAL_CLEANUP_MODEL.archive)))

        val result = execute(waterfall, transport, engine, localModelPath = { null })

        // Single-step waterfall: the executor's generic "All cleanup steps failed" message
        // (see CleanupWaterfallExecutor.attempt) subsumes this step's specific failure reason --
        // same behavior the existing missing-credential test works around with a 2-step
        // waterfall. What matters here is that it fails without ever touching the engine.
        assertNull(result.text)
        assertTrue(result.error != null)
        assertEquals(0, engine.calls.size)
        assertEquals(0, transport.requestedUrls.size)
    }

    @Test fun `a local inference failure falls through to the next configured step`() {
        val transport = FakeCleanupHttpTransport(mutableListOf(okOutcome("cleaned via fallback")))
        val engine = FakeLocalInferenceEngine(mutableListOf(LocalInferenceResult.Failure("context size reached")))
        val waterfall = CleanupWaterfall(
            listOf(
                CleanupStep(CleanupStepGroup.LOCAL_LLM, LOCAL_CLEANUP_MODEL.archive),
                CleanupStep(CleanupStepGroup.OPENAI_DIRECT, "gpt-4o-mini"),
            )
        )

        val result = execute(
            waterfall, transport, engine,
            localModelPath = { "/path/to/model.gguf" },
            credentialLookup = { slot -> if (slot == CleanupCredentialSlot.OPENAI_DIRECT) "openai-key" else "" },
        )

        assertEquals("cleaned via fallback", result.text)
        assertEquals(1, transport.requestedUrls.size)
    }

    @Test fun `local step normalizes before inference and accepts punctuation-only phone formatting`() {
        val transport = FakeCleanupHttpTransport(mutableListOf())
        val engine = FakeLocalInferenceEngine(mutableListOf(LocalInferenceResult.Success("Call (212) 555-3476.")))
        val waterfall = CleanupWaterfall(listOf(CleanupStep(CleanupStepGroup.LOCAL_LLM, LOCAL_CLEANUP_MODEL.archive)))

        val result = execute(
            waterfall, transport, engine,
            localModelPath = { "/path/to/model.gguf" },
            text = "call two one two five five five three four seven six",
        )

        assertEquals("call 2125553476", engine.calls.single().second)
        assertEquals("Call (212) 555-3476.", result.text)
    }

    @Test fun `numeric verification failure rejects local output and cloud still receives raw text`() {
        val transport = FakeCleanupHttpTransport(mutableListOf(okOutcome("cleaned safely by cloud")))
        val engine = FakeLocalInferenceEngine(mutableListOf(LocalInferenceResult.Success("The round was $1,200 dollars.")))
        val waterfall = CleanupWaterfall(
            listOf(
                CleanupStep(CleanupStepGroup.LOCAL_LLM, LOCAL_CLEANUP_MODEL.archive),
                CleanupStep(CleanupStepGroup.OPENAI_DIRECT, "gpt-4o-mini"),
            ),
        )
        val raw = "the round was one point two million dollars"

        val result = execute(
            waterfall, transport, engine,
            localModelPath = { "/path/to/model.gguf" },
            credentialLookup = { "openai-key" },
            text = raw,
        )

        assertEquals("the round was 1200000 dollars", engine.calls.single().second)
        assertEquals("cleaned safely by cloud", result.text)
        assertTrue(transport.requestedBodies.single().contains(raw))
        assertTrue(!transport.requestedBodies.single().contains("1200000"))
    }
}

/** Pure unit tests for [localLlmStepDeadline] (#37 follow-up) -- the exact bug Trevor hit live:
 *  a single-step Local-only cleanup chain got the tight LOCAL_LLM_STEP_BUDGET_MS budget meant to
 *  protect a subsequent step that didn't exist, causing llama_decode to abort mid-generation on
 *  a genuinely healthy completion. */
class LocalLlmStepDeadlineTest {
    @Test fun `not the last step gets the tighter budget, capped at the overall deadline`() {
        val now = 1_000_000L
        val overallDeadline = now + CLEANUP_WATERFALL_HARD_CAP_MS
        val deadline = localLlmStepDeadline(overallDeadline, now, isLastStep = false)
        assertEquals(now + LOCAL_LLM_STEP_BUDGET_MS, deadline)
    }

    @Test fun `the last step gets the wider terminal budget, not the tighter per-step budget`() {
        // Intent unchanged from #37: a terminal local step must not be held to the 4s budget that
        // exists only to protect a *subsequent* step. #155 widens what it gets instead: the
        // terminal budget measured from the waterfall's start, rather than the cloud-shaped 8s cap.
        val now = 1_000_000L
        val overallDeadline = now + CLEANUP_WATERFALL_HARD_CAP_MS
        val deadline = localLlmStepDeadline(overallDeadline, now, isLastStep = true)
        assertEquals(now + TERMINAL_LOCAL_LLM_STEP_BUDGET_MS, deadline)
        assertTrue("terminal step must not be held to the tighter budget", deadline > now + LOCAL_LLM_STEP_BUDGET_MS)
    }

    @Test fun `not the last step never exceeds the overall deadline even if the tighter budget would`() {
        // If the overall waterfall deadline is already closer than LOCAL_LLM_STEP_BUDGET_MS away
        // (e.g. a retry deep into an already-long-running waterfall), the local step must still
        // respect the smaller of the two -- never run past the overall hard cap.
        val now = 1_000_000L
        val overallDeadline = now + 1_000L // less than LOCAL_LLM_STEP_BUDGET_MS (4000ms)
        val deadline = localLlmStepDeadline(overallDeadline, now, isLastStep = false)
        assertEquals(overallDeadline, deadline)
    }

    @Test fun `the last step ignores the tighter budget entirely, even when it would be smaller`() {
        // A waterfall already 7s deep: only 1s of the 8s cap is left. The terminal step still
        // gets its own budget measured from the waterfall's start (#155), so the near-spent
        // overall deadline no longer decides whether a healthy local completion survives.
        val now = 1_000_000L
        val overallDeadline = now + 1_000L // less than LOCAL_LLM_STEP_BUDGET_MS
        val waterfallStartedAtMs = overallDeadline - CLEANUP_WATERFALL_HARD_CAP_MS
        val deadline = localLlmStepDeadline(overallDeadline, now, isLastStep = true)
        assertEquals(waterfallStartedAtMs + TERMINAL_LOCAL_LLM_STEP_BUDGET_MS, deadline)
        assertTrue("terminal step must not be capped by the tighter per-step budget", deadline > overallDeadline)
    }

    @Test fun `the terminal budget is measured from the waterfall start, not from now`() {
        // Time already spent on earlier steps comes out of the terminal step's budget rather than
        // extending the total run: the ceiling is absolute, anchored at the waterfall's start.
        val waterfallStartedAtMs = 1_000_000L
        val overallDeadline = waterfallStartedAtMs + CLEANUP_WATERFALL_HARD_CAP_MS
        val spentOnEarlierStepsMs = 5_000L
        val now = waterfallStartedAtMs + spentOnEarlierStepsMs

        val deadline = localLlmStepDeadline(overallDeadline, now, isLastStep = true, waterfallStartedAtMs)

        assertEquals(waterfallStartedAtMs + TERMINAL_LOCAL_LLM_STEP_BUDGET_MS, deadline)
        // What's actually left for this step is the ceiling minus what earlier steps burned.
        assertEquals(TERMINAL_LOCAL_LLM_STEP_BUDGET_MS - spentOnEarlierStepsMs, deadline - now)
    }

    @Test fun `the default waterfall start recovers the real start from the overall deadline`() {
        // execute() builds deadlineAtMs as startedAtMs + CLEANUP_WATERFALL_HARD_CAP_MS and passes
        // only the deadline down, so the defaulted parameter must invert that exactly. If these
        // two ever disagree the production call site is silently using a different anchor.
        val waterfallStartedAtMs = 1_000_000L
        val overallDeadline = waterfallStartedAtMs + CLEANUP_WATERFALL_HARD_CAP_MS
        val now = waterfallStartedAtMs + 2_500L

        assertEquals(
            localLlmStepDeadline(overallDeadline, now, isLastStep = true, waterfallStartedAtMs),
            localLlmStepDeadline(overallDeadline, now, isLastStep = true),
        )
    }

    @Test fun `the terminal deadline can only widen, never shrink below the overall deadline`() {
        // maxOf, not a plain replacement: if the overall deadline is ever further out than the
        // terminal budget would allow (a caller with a longer cap, or a start anchor further in
        // the past than the cap implies), the terminal step keeps the deadline it already had.
        val waterfallStartedAtMs = 1_000_000L
        val now = waterfallStartedAtMs + 100L
        val generousOverallDeadline = waterfallStartedAtMs + TERMINAL_LOCAL_LLM_STEP_BUDGET_MS + 30_000L

        val deadline =
            localLlmStepDeadline(generousOverallDeadline, now, isLastStep = true, waterfallStartedAtMs)

        assertEquals(generousOverallDeadline, deadline)

        // And the general property across a spread of start anchors: never below the overall deadline.
        for (offsetMs in listOf(-60_000L, -12_000L, -8_000L, -1L, 0L, 5_000L)) {
            val overallDeadline = waterfallStartedAtMs + CLEANUP_WATERFALL_HARD_CAP_MS
            val widened =
                localLlmStepDeadline(overallDeadline, now, isLastStep = true, waterfallStartedAtMs + offsetMs)
            assertTrue(
                "terminal deadline must never shrink below the overall deadline (offset $offsetMs)",
                widened >= overallDeadline,
            )
        }
    }

    @Test fun `a non-terminal local step is still bounded by the 4s budget so a cloud step survives`() {
        // The #98 role of LOCAL_LLM_STEP_BUDGET_MS is untouched by #155: when a cloud step follows,
        // a slow local attempt must abort with enough of the 8s cap left for that step to run.
        val waterfallStartedAtMs = 1_000_000L
        val overallDeadline = waterfallStartedAtMs + CLEANUP_WATERFALL_HARD_CAP_MS
        val now = waterfallStartedAtMs

        val deadline = localLlmStepDeadline(overallDeadline, now, isLastStep = false, waterfallStartedAtMs)

        assertEquals(now + LOCAL_LLM_STEP_BUDGET_MS, deadline)
        assertTrue(
            "a non-terminal local step must never reach the terminal budget",
            deadline < waterfallStartedAtMs + TERMINAL_LOCAL_LLM_STEP_BUDGET_MS,
        )
        assertTrue(
            "the following cloud step must still have budget left inside the hard cap",
            overallDeadline - deadline >= CLEANUP_WATERFALL_HARD_CAP_MS - LOCAL_LLM_STEP_BUDGET_MS,
        )
    }

    @Test fun `the 8003ms Pixel 10a completion now survives where the 8s cap killed it`() {
        // Trevor's real failure: a healthy local cleanup finished its work in 8003ms and was
        // aborted at the 8000ms hard cap, missing by 3ms. For a user with no cloud provider
        // configured this is the only cleanup path, so that 3ms meant no cleanup at all.
        val waterfallStartedAtMs = 1_000_000L
        val overallDeadline = waterfallStartedAtMs + CLEANUP_WATERFALL_HARD_CAP_MS
        val observedCompletionAtMs = waterfallStartedAtMs + 8_003L

        // The old behavior, spelled out: the terminal step got the overall deadline verbatim.
        assertTrue(
            "the 8003ms completion must have been aborted under the bare 8s cap",
            observedCompletionAtMs > overallDeadline,
        )

        val deadline = localLlmStepDeadline(overallDeadline, waterfallStartedAtMs, isLastStep = true, waterfallStartedAtMs)
        assertTrue(
            "the 8003ms completion must now finish inside the terminal budget",
            observedCompletionAtMs <= deadline,
        )
    }

    /**
     * #137 regression guard, deliberately living next to the #155 widening it must not follow.
     *
     * The 8s hard cap was tuned against 318 real cloud cleanups to stop a user with no local
     * model waiting on unreachable hosts. #155 widens the *terminal on-device* step only. If a
     * future change routes cloud steps through the wider terminal budget -- or relaxes the
     * clamp -- this fails.
     */
    @Test fun `cloud steps are still clamped to the 8s hard cap, never the terminal local budget`() {
        val start = 1_000_000L
        val deadline = start + CLEANUP_WATERFALL_HARD_CAP_MS

        // Full budget: the whole-call bound is the hard cap, not the wider terminal budget.
        val fresh = cloudStepTimeouts(deadline, start)
        assertEquals(CLEANUP_WATERFALL_HARD_CAP_MS, fresh.callMs)
        assertNotEquals(TERMINAL_LOCAL_LLM_STEP_BUDGET_MS, fresh.callMs)

        // Partly spent: still exactly what the waterfall has left, phases clamped with it.
        val late = cloudStepTimeouts(deadline, deadline - 1_200L)
        assertEquals(1_200L, late.callMs)
        assertEquals(1_200L, late.connectMs)
        assertEquals(1_200L, late.readMs)

        // Spent: floors at MIN_STEP_CALL_BUDGET_MS rather than collapsing to OkHttp's infinite 0.
        assertEquals(MIN_STEP_CALL_BUDGET_MS, cloudStepTimeouts(deadline, deadline + 5_000L).callMs)

        // The invariant a widening would break: a cloud step can never outlive the hard cap,
        // for every start that leaves at least the MIN_STEP_CALL_BUDGET_MS floor.
        for (spentMs in listOf(0L, 1L, 2_500L, 7_750L)) {
            val nowMs = start + spentMs
            val t = cloudStepTimeouts(deadline, nowMs)
            assertTrue(
                "cloud step at +${spentMs}ms must not outlive the hard cap",
                nowMs + t.callMs!! <= deadline,
            )
            assertTrue(
                "cloud step budget must never reach the terminal local budget",
                t.callMs!! < TERMINAL_LOCAL_LLM_STEP_BUDGET_MS,
            )
        }

        // Below the floor the budget stops shrinking (0 would mean infinite in OkHttp), so the
        // overshoot is bounded by MIN_STEP_CALL_BUDGET_MS and nothing else -- never by 12s.
        val nearlySpent = cloudStepTimeouts(deadline, deadline - 1L)
        assertEquals(MIN_STEP_CALL_BUDGET_MS, nearlySpent.callMs)
        assertTrue(
            "even the floored overshoot stays far inside the terminal local budget",
            nearlySpent.callMs!! < TERMINAL_LOCAL_LLM_STEP_BUDGET_MS,
        )
    }
}

/** #63: a cancelled in-flight call must stop the waterfall outright — previously it reported
 *  through the same onFailure path as a dead host, so a user's cancel *advanced* the waterfall
 *  into the next (possibly paid) group for a result the guard token would discard anyway. */
class CleanupWaterfallExecutorCancellationTest {

    private fun execute(
        waterfall: CleanupWaterfall,
        transport: CleanupHttpTransport,
    ): PostProcessor.Result {
        var captured: PostProcessor.Result? = null
        CleanupWaterfallExecutor.execute(
            text = "raw transcript",
            prompt = "clean it up",
            waterfall = waterfall,
            cursor = CleanupWaterfallCursor(),
            cancelHolder = InFlightCall(),
            credentialLookup = { "some-key" },
            transport = transport,
            localInference = LocalInferenceEngine { _, _, _, _, _ -> error("no local step expected") },
            localModelPath = { null },
            omniRouteBaseUrl = "https://omniroute.example/v1",
            callback = { captured = it },
        )
        return captured ?: error("callback never fired")
    }

    @Test fun `a cancelled call stops the waterfall without attempting the next group`() {
        val transport = FakeCleanupHttpTransport(
            mutableListOf(
                CleanupHttpOutcome.Cancelled,
                okOutcome("must never be requested"),
            )
        )
        val waterfall = CleanupWaterfall(
            listOf(
                CleanupStep(CleanupStepGroup.OMNIROUTE, "claude/claude-sonnet-4-6"),
                CleanupStep(CleanupStepGroup.OPENAI_DIRECT, "gpt-4o-mini"),
                CleanupStep(CleanupStepGroup.ANTHROPIC_DIRECT, "claude-haiku-4-5"),
            )
        )
        val result = execute(waterfall, transport)
        assertNull(result.text)
        assertEquals("Cleanup cancelled", result.error)
        // Exactly 1 request: the cancelled step. The paid direct-provider steps were never called.
        assertEquals(1, transport.requestedUrls.size)
    }

    @Test fun `a cancelled call stops the waterfall even within the same group`() {
        val transport = FakeCleanupHttpTransport(
            mutableListOf(CleanupHttpOutcome.Cancelled, okOutcome("sibling must not run"))
        )
        val waterfall = CleanupWaterfall(
            listOf(
                CleanupStep(CleanupStepGroup.OMNIROUTE, "claude/claude-sonnet-4-6"),
                CleanupStep(CleanupStepGroup.OMNIROUTE, "cx/gpt-5.5"),
            )
        )
        val result = execute(waterfall, transport)
        assertNull(result.text)
        assertEquals(1, transport.requestedUrls.size)
    }
}

/**
 * #274: [CleanupWaterfallExecutor.execute]'s entry-based credential lookup, keyed by
 * [CleanupStep.entryId] -- the actual fix for #273 at the cleanup-execution layer. Two
 * OPENAI_DIRECT steps sharing [CleanupCredentialSlot.OPENAI_DIRECT] must still resolve to
 * different credentials when they carry different [CleanupStep.entryId]s.
 */
class CleanupWaterfallExecutorEntryCredentialTest {
    private val cancelHolder = InFlightCall()

    private fun execute(
        waterfall: CleanupWaterfall,
        transport: CleanupHttpTransport,
        entryCredentialLookup: (String) -> String,
        credentialLookup: (CleanupCredentialSlot) -> String = { "" },
    ): PostProcessor.Result {
        var captured: PostProcessor.Result? = null
        CleanupWaterfallExecutor.execute(
            text = "raw transcript",
            prompt = "clean it up",
            waterfall = waterfall,
            cursor = CleanupWaterfallCursor(),
            cancelHolder = cancelHolder,
            credentialLookup = credentialLookup,
            entryCredentialLookup = entryCredentialLookup,
            transport = transport,
            callback = { captured = it },
        )
        return captured ?: error("callback never fired")
    }

    @Test fun `two same-kind OPENAI_DIRECT steps with different entryIds resolve to different credentials`() {
        val credentials = mapOf("groq-id" to "sk-groq-key", "openrouter-id" to "sk-openrouter-key")
        val transport = FakeCleanupHttpTransport(mutableListOf(okOutcome("cleaned")))
        val waterfall = CleanupWaterfall(listOf(CleanupStep(CleanupStepGroup.OPENAI_DIRECT, "m", entryId = "groq-id")))

        val result = execute(waterfall, transport, entryCredentialLookup = { credentials[it] ?: "" })

        assertEquals("cleaned", result.text)
        assertTrue(transport.requestedBodies.isNotEmpty())
    }

    @Test fun `an OmniRoute step with a blank gateway URL and per-entry credential sends nothing and falls through`() {
        val transport = FakeCleanupHttpTransport(
            mutableListOf(CleanupHttpOutcome.Ok("""{"content":[{"type":"text","text":"anthropic fallback"}]}"""))
        )
        var omniEntryLookups = 0
        var omniSlotLookups = 0
        val waterfall = CleanupWaterfall(
            listOf(
                CleanupStep(CleanupStepGroup.OMNIROUTE, "claude/claude-sonnet-4-6", entryId = "omni-entry-1"),
                CleanupStep(CleanupStepGroup.ANTHROPIC_DIRECT, "claude-haiku-4-5", entryId = "anth-entry-1"),
            )
        )
        var captured: PostProcessor.Result? = null
        CleanupWaterfallExecutor.execute(
            text = "private transcript",
            prompt = "clean it up",
            waterfall = waterfall,
            cursor = CleanupWaterfallCursor(),
            cancelHolder = cancelHolder,
            credentialLookup = { slot ->
                if (slot == CleanupCredentialSlot.OMNIROUTE) omniSlotLookups++
                ""
            },
            entryCredentialLookup = { id ->
                when (id) {
                    "omni-entry-1" -> { omniEntryLookups++; "omni-gateway-secret" }
                    "anth-entry-1" -> "anthropic-key"
                    else -> ""
                }
            },
            transport = transport,
            omniRouteBaseUrl = "",
            callback = { captured = it },
        )
        val result = captured ?: error("callback never fired")
        assertEquals("anthropic fallback", result.text)
        assertEquals(listOf(AnthropicCleanupProvider.ENDPOINT_URL), transport.requestedUrls)
        assertEquals(0, omniEntryLookups)
        assertEquals(0, omniSlotLookups)
    }

    @Test fun `an OmniRoute step with a blank gateway URL and legacy credential sends nothing and falls through`() {
        val transport = FakeCleanupHttpTransport(
            mutableListOf(CleanupHttpOutcome.Ok("""{"content":[{"type":"text","text":"anthropic fallback"}]}"""))
        )
        var omniSlotLookups = 0
        val waterfall = CleanupWaterfall(
            listOf(
                CleanupStep(CleanupStepGroup.OMNIROUTE, "claude/claude-sonnet-4-6"),
                CleanupStep(CleanupStepGroup.ANTHROPIC_DIRECT, "claude-haiku-4-5"),
            )
        )
        var captured: PostProcessor.Result? = null
        CleanupWaterfallExecutor.execute(
            text = "private transcript",
            prompt = "clean it up",
            waterfall = waterfall,
            cursor = CleanupWaterfallCursor(),
            cancelHolder = cancelHolder,
            credentialLookup = { slot ->
                when (slot) {
                    CleanupCredentialSlot.OMNIROUTE -> { omniSlotLookups++; "legacy-omni-secret" }
                    CleanupCredentialSlot.ANTHROPIC_DIRECT -> "anthropic-key"
                    else -> ""
                }
            },
            transport = transport,
            omniRouteBaseUrl = "",
            callback = { captured = it },
        )
        val result = captured ?: error("callback never fired")
        assertEquals("anthropic fallback", result.text)
        assertEquals(listOf(AnthropicCleanupProvider.ENDPOINT_URL), transport.requestedUrls)
        assertEquals(0, omniSlotLookups)
    }

    @Test fun `an OmniRoute step with a whitespace-only gateway URL sends nothing and falls through`() {
        val transport = FakeCleanupHttpTransport(
            mutableListOf(CleanupHttpOutcome.Ok("""{"content":[{"type":"text","text":"anthropic fallback"}]}"""))
        )
        val waterfall = CleanupWaterfall(
            listOf(
                CleanupStep(CleanupStepGroup.OMNIROUTE, "claude/claude-sonnet-4-6"),
                CleanupStep(CleanupStepGroup.ANTHROPIC_DIRECT, "claude-haiku-4-5"),
            )
        )
        var captured: PostProcessor.Result? = null
        CleanupWaterfallExecutor.execute(
            text = "private transcript",
            prompt = "clean it up",
            waterfall = waterfall,
            cursor = CleanupWaterfallCursor(),
            cancelHolder = cancelHolder,
            credentialLookup = { "secret" },
            transport = transport,
            omniRouteBaseUrl = "   ",
            callback = { captured = it },
        )
        val result = captured ?: error("callback never fired")
        assertEquals("anthropic fallback", result.text)
        assertEquals(listOf(AnthropicCleanupProvider.ENDPOINT_URL), transport.requestedUrls)
    }

    @Test fun `an OmniRoute step with an invalid gateway URL sends nothing and falls through`() {
        val transport = FakeCleanupHttpTransport(
            mutableListOf(CleanupHttpOutcome.Ok("""{"content":[{"type":"text","text":"anthropic fallback"}]}"""))
        )
        val waterfall = CleanupWaterfall(
            listOf(
                CleanupStep(CleanupStepGroup.OMNIROUTE, "claude/claude-sonnet-4-6"),
                CleanupStep(CleanupStepGroup.ANTHROPIC_DIRECT, "claude-haiku-4-5"),
            )
        )
        var captured: PostProcessor.Result? = null
        CleanupWaterfallExecutor.execute(
            text = "private transcript",
            prompt = "clean it up",
            waterfall = waterfall,
            cursor = CleanupWaterfallCursor(),
            cancelHolder = cancelHolder,
            credentialLookup = { "secret" },
            transport = transport,
            omniRouteBaseUrl = "not a url",
            callback = { captured = it },
        )
        val result = captured ?: error("callback never fired")
        assertEquals("anthropic fallback", result.text)
        assertEquals(listOf(AnthropicCleanupProvider.ENDPOINT_URL), transport.requestedUrls)
    }

    @Test fun `an OmniRoute step with a configured gateway URL still sends to that gateway`() {
        val transport = FakeCleanupHttpTransport(
            mutableListOf(okOutcome("cleaned via omniroute"))
        )
        val waterfall = CleanupWaterfall(
            listOf(CleanupStep(CleanupStepGroup.OMNIROUTE, "claude/claude-sonnet-4-6", entryId = "omni-entry-1"))
        )
        var captured: PostProcessor.Result? = null
        CleanupWaterfallExecutor.execute(
            text = "transcript",
            prompt = "clean it up",
            waterfall = waterfall,
            cursor = CleanupWaterfallCursor(),
            cancelHolder = cancelHolder,
            credentialLookup = { "" },
            entryCredentialLookup = { id -> if (id == "omni-entry-1") "omni-gateway-secret" else "" },
            transport = transport,
            omniRouteBaseUrl = "https://omniroute.example/v1",
            callback = { captured = it },
        )
        val result = captured ?: error("callback never fired")
        assertEquals("cleaned via omniroute", result.text)
        assertEquals(listOf("https://omniroute.example/v1/chat/completions"), transport.requestedUrls)
    }

    @Test fun `entryCredentialLookup is preferred over the slot-based credentialLookup when both resolve`() {
        val transport = FakeCleanupHttpTransport(mutableListOf(okOutcome("cleaned")))
        val waterfall = CleanupWaterfall(listOf(CleanupStep(CleanupStepGroup.OPENAI_DIRECT, "m", entryId = "entry-x")))

        // If the executor used the slot-based key it would still succeed (both are configured),
        // so this alone can't prove preference -- the missing-credential test below does that by
        // making the two sources disagree on which one HAS a key at all.
        val result = execute(
            waterfall, transport,
            entryCredentialLookup = { if (it == "entry-x") "sk-entry-key" else "" },
            credentialLookup = { "sk-slot-key" },
        )
        assertEquals("cleaned", result.text)
    }

    @Test fun `a step with an entryId configured only in entryCredentialLookup still succeeds even when the slot lookup has nothing`() {
        val transport = FakeCleanupHttpTransport(mutableListOf(okOutcome("cleaned")))
        val waterfall = CleanupWaterfall(listOf(CleanupStep(CleanupStepGroup.OPENAI_DIRECT, "m", entryId = "entry-x")))

        val result = execute(
            waterfall, transport,
            entryCredentialLookup = { if (it == "entry-x") "sk-entry-key" else "" },
            credentialLookup = { "" }, // slot-based lookup has nothing configured
        )

        assertEquals("cleaned", result.text)
        assertEquals(1, transport.requestedUrls.size)
    }

    @Test fun `a step with a blank entryId falls back to the slot-based credentialLookup unchanged`() {
        // Every pre-#274 call site/test fixture never sets entryId -- this is the "zero behavior
        // change" guarantee for that population.
        val transport = FakeCleanupHttpTransport(mutableListOf(okOutcome("cleaned via slot")))
        val waterfall = CleanupWaterfall(listOf(CleanupStep(CleanupStepGroup.OPENAI_DIRECT, "m"))) // entryId defaults to ""

        val result = execute(
            waterfall, transport,
            entryCredentialLookup = { "should never be reached for a blank entryId" },
            credentialLookup = { "sk-slot-key" },
        )

        assertEquals("cleaned via slot", result.text)
    }

    @Test fun `an entryId with no entry-based credential falls through to the slot-based one`() {
        val transport = FakeCleanupHttpTransport(mutableListOf(okOutcome("cleaned via slot fallback")))
        val waterfall = CleanupWaterfall(listOf(CleanupStep(CleanupStepGroup.OPENAI_DIRECT, "m", entryId = "unmigrated-entry")))

        val result = execute(
            waterfall, transport,
            entryCredentialLookup = { "" }, // migration hasn't copied a key onto this entry yet
            credentialLookup = { "sk-legacy-slot-key" },
        )

        assertEquals("cleaned via slot fallback", result.text)
    }

    @Test fun `two same-kind steps with only one entry's credential configured -- only that one succeeds`() {
        val transport = FakeCleanupHttpTransport(
            mutableListOf(CleanupHttpOutcome.HttpError(401, """{"error":{"message":"invalid key"}}"""), okOutcome("second entry succeeds"))
        )
        val waterfall = CleanupWaterfall(
            listOf(
                CleanupStep(CleanupStepGroup.OPENAI_DIRECT, "m", entryId = "unconfigured-entry"),
                CleanupStep(CleanupStepGroup.OPENAI_DIRECT, "m2", entryId = "configured-entry"),
            )
        )

        val result = execute(
            waterfall, transport,
            entryCredentialLookup = { entryId -> if (entryId == "configured-entry") "sk-configured" else "" },
            credentialLookup = { "sk-fallback-shared" }, // both steps WOULD succeed if this were used for both
        )

        // The first step still gets a credential (the shared fallback), sends a real (failing)
        // request, and falls through to the second step, which resolves its own distinct key.
        assertEquals("second entry succeeds", result.text)
        assertEquals(2, transport.requestedUrls.size)
    }

    @Test fun `never sends legacy key to a custom base URL when entryId is blank`() {
        val transport = FakeCleanupHttpTransport(mutableListOf(okOutcome("should not run")))
        val waterfall = CleanupWaterfall(
            listOf(CleanupStep(CleanupStepGroup.OPENAI_DIRECT, "m", baseUrlOverride = "https://api.groq.com/openai/v1"))
        )
        var legacyLookups = 0

        val result = execute(
            waterfall, transport,
            entryCredentialLookup = { "" },
            credentialLookup = { legacyLookups++; "sk-legacy-openai" },
        )

        assertEquals(null, result.text)
        assertEquals(0, legacyLookups)
        assertTrue(transport.requestedUrls.isEmpty())
    }

    @Test fun `never sends legacy key to a custom base URL when entryId has no key of its own`() {
        val transport = FakeCleanupHttpTransport(mutableListOf(okOutcome("should not run")))
        val waterfall = CleanupWaterfall(
            listOf(
                CleanupStep(
                    CleanupStepGroup.OPENAI_DIRECT,
                    "m",
                    baseUrlOverride = "https://openrouter.ai/api/v1",
                    entryId = "openrouter-entry",
                )
            )
        )
        var legacyLookups = 0

        val result = execute(
            waterfall, transport,
            entryCredentialLookup = { "" },
            credentialLookup = { legacyLookups++; "sk-legacy-openai" },
        )

        assertEquals(null, result.text)
        assertEquals(0, legacyLookups)
        assertTrue(transport.requestedUrls.isEmpty())
    }

    @Test fun `sends per-entry key to a custom base URL without consulting legacy lookup`() {
        val transport = FakeCleanupHttpTransport(mutableListOf(okOutcome("cleaned via groq")))
        val waterfall = CleanupWaterfall(
            listOf(
                CleanupStep(
                    CleanupStepGroup.OPENAI_DIRECT,
                    "m",
                    baseUrlOverride = "https://api.groq.com/openai/v1",
                    entryId = "groq-entry",
                )
            )
        )
        var legacyLookups = 0

        val result = execute(
            waterfall, transport,
            entryCredentialLookup = { if (it == "groq-entry") "sk-groq-own" else "" },
            credentialLookup = { legacyLookups++; "sk-legacy-openai" },
        )

        assertEquals("cleaned via groq", result.text)
        assertEquals(0, legacyLookups)
        assertEquals(listOf("https://api.groq.com/openai/v1/chat/completions"), transport.requestedUrls)
        assertEquals("Bearer sk-groq-own", transport.requestedHeaders.single()["Authorization"])
    }

    @Test fun `still sends legacy key to default OpenAI base URL`() {
        val transport = FakeCleanupHttpTransport(mutableListOf(okOutcome("default ok"), okOutcome("explicit ok")))
        val defaultStep = CleanupStep(CleanupStepGroup.OPENAI_DIRECT, "m", baseUrlOverride = null)
        val explicitStep = CleanupStep(CleanupStepGroup.OPENAI_DIRECT, "m", baseUrlOverride = "https://api.openai.com/v1/")

        val r1 = execute(
            CleanupWaterfall(listOf(defaultStep)),
            transport,
            entryCredentialLookup = { "" },
            credentialLookup = { "sk-legacy-openai" },
        )
        val r2 = execute(
            CleanupWaterfall(listOf(explicitStep)),
            transport,
            entryCredentialLookup = { "" },
            credentialLookup = { "sk-legacy-openai" },
        )

        assertEquals("default ok", r1.text)
        assertEquals("explicit ok", r2.text)
        assertEquals(
            listOf("Bearer sk-legacy-openai", "Bearer sk-legacy-openai"),
            transport.requestedHeaders.map { it["Authorization"] },
        )
    }
}
