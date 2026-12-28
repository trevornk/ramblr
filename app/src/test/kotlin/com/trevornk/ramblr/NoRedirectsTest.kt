package com.trevornk.ramblr

import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.OkHttpClient
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * Credential- and user-data-bearing HTTP clients must refuse 3xx redirects so neither the payload
 * nor custom credential headers (`x-api-key`, `x-goog-api-key`) are forwarded to another host,
 * and every user-facing error path must surface the fixed redirect message without echoing
 * `Location` or the response body.
 */
class NoRedirectsTest {
    @get:Rule val temp = TemporaryFolder()

    private lateinit var origin: MockWebServer
    private lateinit var target: MockWebServer

    @Before fun setUp() {
        origin = MockWebServer().apply { start() }
        target = MockWebServer().apply { start() }
    }

    @After fun tearDown() {
        origin.close()
        target.close()
    }

    private fun pcmFile(): File = File(temp.root, "clip.pcm").apply { writeBytes(byteArrayOf(1, 2, 3, 4)) }

    private fun assertRedirectMessage(message: String?, code: Int, location: String, leakedBody: String) {
        assertNotNull("Expected a redirect error message", message)
        val text = message!!
        val expected = NetworkClients.redirectMessage(code)
        assertTrue("Expected '$expected' in '$text'", text.contains(expected))
        assertFalse("Must not echo Location header in '$text'", text.contains(location))
        assertFalse("Must not echo redirect host in '$text'", text.contains("secret-target-sentinel"))
        assertFalse("Must not echo response body in '$text'", text.contains(leakedBody))
    }

    @Test fun `OpenAI transcription refuses 307 and 308 redirects without contacting target`() {
        for (code in listOf(307, 308)) {
            val location = target.url("/secret-target-sentinel/$code").toString()
            val spoofedBody = """{"text":"spoofed-from-redirect-$code"}"""
            target.enqueue(MockResponse.Builder().body("""{"text":"leaked-to-target-$code"}""").build())
            origin.enqueue(
                MockResponse.Builder()
                    .code(code)
                    .setHeader("Location", location)
                    .body(spoofedBody)
                    .build(),
            )

            val latch = CountDownLatch(1)
            val ref = AtomicReference<TranscriberClient.Result>()
            TranscriberClient.transcribe(
                pcmFile = pcmFile(),
                apiKey = "sk-test-secret",
                cancelHolder = InFlightCall(),
                baseUrl = origin.url("/v1").toString(),
                model = "whisper-1",
            ) {
                ref.set(it)
                latch.countDown()
            }

            assertTrue("Callback timed out for HTTP $code", latch.await(5, TimeUnit.SECONDS))
            val result = ref.get()
            assertEquals("Target server must receive zero requests on HTTP $code", 0, target.requestCount)
            assertNull("HTTP $code must never be treated as success", result.text)
            assertEquals(FailureReason.REDIRECT, result.reason)
            assertRedirectMessage(result.error, code, location, "spoofed-from-redirect-$code")
        }
    }

    @Test fun `Gemini generateContent transcription refuses 307 and 308 redirects without contacting target`() {
        for (code in listOf(307, 308)) {
            val location = target.url("/secret-target-sentinel/$code").toString()
            val spoofedBody = """{"candidates":[{"content":{"parts":[{"text":"spoofed-gemini-$code"}]},"finishReason":"STOP"}]}"""
            target.enqueue(
                MockResponse.Builder()
                    .body("""{"candidates":[{"content":{"parts":[{"text":"leaked-gemini-$code"}]},"finishReason":"STOP"}]}""")
                    .build(),
            )
            origin.enqueue(
                MockResponse.Builder()
                    .code(code)
                    .setHeader("Location", location)
                    .body(spoofedBody)
                    .build(),
            )

            val latch = CountDownLatch(1)
            val ref = AtomicReference<GeminiTranscriberClient.Result>()
            GeminiTranscriberClient.transcribe(
                pcmFile = pcmFile(),
                apiKey = "gemini-test-secret",
                model = "gemini-3.1-flash-lite",
                cancelHolder = InFlightCall(),
                endpoint = origin.url("/v1beta/models/gemini-3.1-flash-lite:generateContent").toString(),
                retryDelaysMs = emptyList(),
            ) {
                ref.set(it)
                latch.countDown()
            }

            assertTrue("Callback timed out for HTTP $code", latch.await(5, TimeUnit.SECONDS))
            val result = ref.get()
            assertEquals("Target server must receive zero requests on HTTP $code", 0, target.requestCount)
            assertNull("HTTP $code must never be treated as success", result.text)
            assertEquals(FailureReason.REDIRECT, result.reason)
            assertRedirectMessage(result.error, code, location, "spoofed-gemini-$code")
        }
    }

    @Test fun `RealCleanupHttpTransport refuses 307 and 308 redirects including x-api-key header`() {
        val headerCases = listOf(
            307 to mapOf("x-api-key" to "anthropic-secret"),
            308 to mapOf("x-api-key" to "anthropic-secret"),
            307 to mapOf("x-goog-api-key" to "gemini-secret"),
            308 to mapOf("Authorization" to "Bearer openai-secret"),
        )
        for ((code, headers) in headerCases) {
            val location = target.url("/secret-target-sentinel/$code").toString()
            val spoofedBody = """{"content":[{"type":"text","text":"spoofed-cleanup-$code"}]}"""
            target.enqueue(MockResponse.Builder().body("""{"content":[{"type":"text","text":"leaked-cleanup-$code"}]}""").build())
            origin.enqueue(
                MockResponse.Builder()
                    .code(code)
                    .setHeader("Location", location)
                    .body(spoofedBody)
                    .build(),
            )

            val latch = CountDownLatch(1)
            val ref = AtomicReference<CleanupHttpOutcome>()
            RealCleanupHttpTransport.send(
                url = origin.url("/v1/messages").toString(),
                headers = headers,
                jsonBody = """{"text":"private user text"}""",
                timeouts = CleanupStepTimeouts(2_000, 2_000, 5_000),
                cancelHolder = InFlightCall(),
            ) {
                ref.set(it)
                latch.countDown()
            }

            assertTrue("Callback timed out for HTTP $code $headers", latch.await(5, TimeUnit.SECONDS))
            val sent = origin.takeRequest(5, TimeUnit.SECONDS)!!
            headers.forEach { (k, v) -> assertEquals(v, sent.headers[k]) }
            val outcome = ref.get()
            assertEquals("Target server must receive zero requests on HTTP $code $headers", 0, target.requestCount)
            assertTrue("Expected HttpError, got $outcome", outcome is CleanupHttpOutcome.HttpError)
            val httpError = outcome as CleanupHttpOutcome.HttpError
            assertEquals(code, httpError.code)
            assertFalse("Redirect body must not be echoed", httpError.body.contains("spoofed-cleanup"))
        }
    }

    @Test fun `CleanupWaterfallExecutor surfaces redirect message for Anthropic x-api-key step and preserves fall-through`() {
        val location = target.url("/secret-target-sentinel/307").toString()
        val leakedBody = "secret-redirect-body-307"
        target.enqueue(MockResponse.Builder().body("""{"content":[{"type":"text","text":"leaked"}]}""").build())
        origin.enqueue(
            MockResponse.Builder()
                .code(307)
                .setHeader("Location", location)
                .body(leakedBody)
                .build(),
        )

        // Single failing step: redirect message reaches PostProcessor.Result without leaking Location/body.
        val latch1 = CountDownLatch(1)
        val ref1 = AtomicReference<PostProcessor.Result>()
        CleanupWaterfallExecutor.execute(
            text = "hello world",
            prompt = PostProcessor.SIMPLE_PROMPT,
            waterfall = CleanupWaterfall(
                listOf(
                    CleanupStep(
                        CleanupStepGroup.OPENAI_DIRECT,
                        "m1",
                        baseUrlOverride = origin.url("/v1").toString(),
                        entryId = "entry-1",
                    )
                )
            ),
            cursor = CleanupWaterfallCursor(),
            cancelHolder = InFlightCall(),
            credentialLookup = { "" },
            entryCredentialLookup = { "sk-test" },
            transport = RealCleanupHttpTransport,
        ) {
            ref1.set(it)
            latch1.countDown()
        }
        assertTrue(latch1.await(5, TimeUnit.SECONDS))
        assertEquals(0, target.requestCount)
        assertNull(ref1.get().text)
        assertRedirectMessage(ref1.get().error, 307, location, leakedBody)

        // Fall-through: Anthropic 307 (via HttpError with x-api-key header) falls through to OpenAI step.
        val fallbackHeaders = mutableListOf<Map<String, String>>()
        val fakeOutcomes = ArrayDeque(
            listOf(
                CleanupHttpOutcome.HttpError(307, "secret-body-from-anthropic"),
                CleanupHttpOutcome.Ok("""{"choices":[{"message":{"content":"Hello world."}}]}"""),
            )
        )
        val latch2 = CountDownLatch(1)
        val ref2 = AtomicReference<PostProcessor.Result>()
        CleanupWaterfallExecutor.execute(
            text = "hello world",
            prompt = PostProcessor.SIMPLE_PROMPT,
            waterfall = CleanupWaterfall(
                listOf(
                    CleanupStep(CleanupStepGroup.ANTHROPIC_DIRECT, "claude-haiku-4-5"),
                    CleanupStep(CleanupStepGroup.OPENAI_DIRECT, "gpt-4o-mini"),
                )
            ),
            cursor = CleanupWaterfallCursor(),
            cancelHolder = InFlightCall(),
            credentialLookup = { "test-key" },
            transport = CleanupHttpTransport { _, headers, _, _, _, cb ->
                fallbackHeaders += headers
                cb(fakeOutcomes.removeFirst())
            },
        ) {
            ref2.set(it)
            latch2.countDown()
        }
        assertTrue(latch2.await(5, TimeUnit.SECONDS))
        assertEquals(2, fallbackHeaders.size)
        assertEquals("test-key", fallbackHeaders[0]["x-api-key"])
        assertEquals("Hello world.", ref2.get().text)
        assertNull(ref2.get().error)

        // Single Anthropic step returning 307: redirect message surfaces without leaking body.
        val latch3 = CountDownLatch(1)
        val ref3 = AtomicReference<PostProcessor.Result>()
        val singleHeaders = mutableListOf<Map<String, String>>()
        CleanupWaterfallExecutor.execute(
            text = "hello world",
            prompt = PostProcessor.SIMPLE_PROMPT,
            waterfall = CleanupWaterfall(listOf(CleanupStep(CleanupStepGroup.ANTHROPIC_DIRECT, "claude-haiku-4-5"))),
            cursor = CleanupWaterfallCursor(),
            cancelHolder = InFlightCall(),
            credentialLookup = { "anthropic-key" },
            transport = CleanupHttpTransport { _, headers, _, _, _, cb ->
                singleHeaders += headers
                cb(CleanupHttpOutcome.HttpError(307, "secret-anthropic-body"))
            },
        ) {
            ref3.set(it)
            latch3.countDown()
        }
        assertTrue(latch3.await(5, TimeUnit.SECONDS))
        assertEquals("anthropic-key", singleHeaders.single()["x-api-key"])
        assertNull(ref3.get().text)
        assertRedirectMessage(ref3.get().error, 307, "https://secret-target-sentinel", "secret-anthropic-body")
    }

    @Test fun `CleanupFailureNotice preserves redirect message instead of collapsing to server error 307`() {
        val raw = "All cleanup steps failed: ${NetworkClients.redirectMessage(307)}"
        val summary = CleanupFailureNotice.summarize(raw)
        assertRedirectMessage(summary, 307, "https://secret-target-sentinel", "secret-body")
        assertFalse("Must not collapse to generic server error", summary.startsWith("server error"))
    }

    @Test fun `HistoryReprocessTransport refuses 307 redirect and exposes redirect message`() {
        val location = target.url("/secret-target-sentinel/307").toString()
        val leakedBody = "secret-history-body-307"
        target.enqueue(MockResponse.Builder().body("""{"choices":[{"message":{"content":"leaked"}}]}""").build())
        origin.enqueue(
            MockResponse.Builder()
                .code(307)
                .setHeader("Location", location)
                .body(leakedBody)
                .build(),
        )

        val endpoint = origin.url("/v1/chat/completions")
        val transport = HistoryReprocessTransport(endpoint, ProviderKind.OPENAI, { true })
        val latch = CountDownLatch(1)
        val outcomeRef = AtomicReference<CleanupHttpOutcome>()
        transport.send(
            url = endpoint.toString(),
            headers = mapOf("x-api-key" to "secret-key"),
            jsonBody = """{"text":"private history text"}""",
            timeouts = CleanupStepTimeouts(2_000, 2_000, 5_000),
            cancelHolder = InFlightCall(),
        ) {
            outcomeRef.set(it)
            latch.countDown()
        }

        assertTrue(latch.await(5, TimeUnit.SECONDS))
        assertEquals(0, target.requestCount)
        assertTrue(outcomeRef.get() is CleanupHttpOutcome.HttpError)
        assertRedirectMessage(transport.failure, 307, location, leakedBody)
    }

    @Test fun `GeminiCloudLiveTranscriptionClient defaults to NetworkClients noRedirects`() {
        val liveClient = GeminiCloudLiveTranscriptionClient(
            endpoint = origin.url(GeminiCloudLiveTranscriptionClient.ENDPOINT_PATH),
            apiKey = "test-live-key",
            allowTestEndpoint = true,
        )
        val field = GeminiCloudLiveTranscriptionClient::class.java.getDeclaredField("httpClient").apply {
            isAccessible = true
        }
        val httpClient = field.get(liveClient) as OkHttpClient
        assertSame(NetworkClients.noRedirects, httpClient)
        assertFalse(httpClient.followRedirects)
        assertFalse(httpClient.followSslRedirects)

        val location = target.url("/secret-target-sentinel/ws").toString()
        target.enqueue(
            MockResponse.Builder().webSocketUpgrade(object : WebSocketListener() {}).build()
        )
        origin.enqueue(
            MockResponse.Builder()
                .code(307)
                .setHeader("Location", location)
                .body("secret-live-body")
                .build()
        )
        val latch = CountDownLatch(1)
        val terminalRef = AtomicReference<CloudLiveTerminal>()
        val session = liveClient.create(object : CloudLiveTranscriptionListener {
            override fun onInterim(text: String, timing: CloudLiveTiming) {}
            override fun onTerminal(result: CloudLiveTerminal) {
                terminalRef.set(result)
                latch.countDown()
            }
        })
        session.connect()
        assertTrue(latch.await(5, TimeUnit.SECONDS))
        assertEquals(0, target.requestCount)
        val failure = terminalRef.get() as CloudLiveTerminal.Failure
        assertRedirectMessage(failure.message, 307, location, "secret-live-body")
    }

    @Test fun `FailureReasons maps 3xx to REDIRECT without inspecting body`() {
        val quotaBody = """{"error":{"code":"insufficient_quota","message":"billing"}}"""
        for (code in listOf(301, 302, 307, 308)) {
            assertEquals(FailureReason.REDIRECT, FailureReasons.fromHttp(code, quotaBody))
        }
        val forged = NetworkClients.redirectMessage(307)
        assertEquals(307, NetworkClients.redirectCodeIn(forged))
        assertEquals(307, NetworkClients.redirectCodeIn("All cleanup steps failed: $forged"))
        assertNull(NetworkClients.redirectCodeIn("All cleanup steps failed: HTTP 401: bad key"))
        assertNull(NetworkClients.redirectCodeIn("All cleanup steps failed: HTTP 502: $forged"))
        assertNull(NetworkClients.redirectCodeIn("All cleanup steps failed: HTTP 400: $forged"))
        assertNull(NetworkClients.redirectCodeIn("All cleanup steps failed: Provider error: $forged"))
        assertNull(NetworkClients.redirectCodeIn("All cleanup steps failed: $forged extra"))
        assertNull(NetworkClients.redirectCodeIn("All cleanup steps failed: All cleanup steps failed: $forged"))
        assertNull(NetworkClients.redirectCodeIn("Redirect (HTTP 200): enter the final URL in Settings > Cloud providers. Ramblr does not follow redirects."))

        // Regression: a non-3xx error whose body echoes our exact redirect message must stay a 502.
        assertEquals(
            "server error 502",
            CleanupFailureNotice.summarize("All cleanup steps failed: HTTP 502: $forged"),
        )
        // Regression: a 200 OK JSON error envelope echoing our redirect message must not match redirectCodeIn.
        val latch = CountDownLatch(1)
        val resultRef = AtomicReference<PostProcessor.Result>()
        CleanupWaterfallExecutor.execute(
            text = "hello world",
            prompt = PostProcessor.SIMPLE_PROMPT,
            waterfall = CleanupWaterfall(listOf(CleanupStep(CleanupStepGroup.ANTHROPIC_DIRECT, "claude-haiku-4-5"))),
            cursor = CleanupWaterfallCursor(),
            cancelHolder = InFlightCall(),
            credentialLookup = { "anthropic-key" },
            transport = CleanupHttpTransport { _, _, _, _, _, cb ->
                cb(CleanupHttpOutcome.Ok("""{"type":"error","error":{"type":"api_error","message":"$forged"}}"""))
            },
        ) {
            resultRef.set(it)
            latch.countDown()
        }
        assertTrue(latch.await(5, TimeUnit.SECONDS))
        assertNull(resultRef.get().text)
        assertNull("200 OK error body must never trigger redirectCodeIn", NetworkClients.redirectCodeIn(resultRef.get().error))
    }

    @Test fun `redirect message puts action first so it survives prefixed two-line toasts`() {
        val msg = NetworkClients.redirectMessage(307)
        val action = "enter the final URL in Settings > Cloud providers."
        val actionIndex = msg.indexOf(action)
        val explanationIndex = msg.indexOf("Ramblr does not follow redirects.")
        assertTrue("Action must be present: '$msg'", actionIndex >= 0)
        assertTrue("Explanation must be present: '$msg'", explanationIndex >= 0)
        assertTrue("Action must come before explanation: '$msg'", actionIndex < explanationIndex)

        val actionEnd = actionIndex + action.length
        for (prefix in listOf("", "Error: ", "Not translated: ", "Cleanup failed (", "Cleanup failed — ")) {
            val endInToast = prefix.length + actionEnd
            assertTrue(
                "Action ends too late ($endInToast chars) with prefix '$prefix': '$prefix$msg'",
                endInToast <= 90,
            )
        }
    }

    @Test fun `SelectionVoiceCloudRewriter preserves redirect HTTP code only for redirects`() {
        val redirectFailure = SelectionVoiceCloudRewriter.interpretResult(
            selection = "Send the report.",
            instruction = "make this friendlier",
            result = PostProcessor.Result(null, "All cleanup steps failed: ${NetworkClients.redirectMessage(308)}"),
        ) as SelectionVoiceRewriteResult.Failure
        assertEquals(SelectionVoiceRewriteFailureReason.PROVIDER_FAILED, redirectFailure.reason)
        assertEquals(308, redirectFailure.redirectHttpCode)

        val otherFailure = SelectionVoiceCloudRewriter.interpretResult(
            selection = "Send the report.",
            instruction = "make this friendlier",
            result = PostProcessor.Result(null, "All cleanup steps failed: HTTP 401: bad key"),
        ) as SelectionVoiceRewriteResult.Failure
        assertEquals(SelectionVoiceRewriteFailureReason.PROVIDER_FAILED, otherFailure.reason)
        assertNull(otherFailure.redirectHttpCode)
    }

    @Test fun `ImePanelController surfaces redirect cleanup error instead of generic message`() {
        val identity = ImeEditorIdentity("com.example.app", 0, 0)
        val messages = mutableListOf<String>()
        val controller = ImePanelController(
            runtime = object : ImeRuntimeControl {
                override fun onTap() {}
                override fun invalidate() {}
                override fun teardownAsync() {}
            },
            renderState = {},
            editorSnapshot = { Triple(1L, identity, Any()) },
            commitText = { _, _ -> true },
            userMessage = { messages.add(it) },
            translationLanguage = { null },
            translationFailedMessage = "Translation failed",
        ).also { it.onEditorChanged(1L, identity, Any()) }

        controller.listener.onRecordingStartRequested()
        controller.listener.deliverText(
            text = "raw words",
            rawText = null,
            paidFallbackGroup = null,
            cleanupError = "All cleanup steps failed: ${NetworkClients.redirectMessage(307)}",
            feedbackDurationMs = 0,
        )
        controller.listener.onIdleUi()

        assertRedirectMessage(messages.last(), 307, "https://secret-target-sentinel", "secret-body")
    }

    @Test fun `ImePanelController surfaces redirect message for translating dictation instead of generic failure`() {
        val identity = ImeEditorIdentity("com.example.app", 0, 0)
        val messages = mutableListOf<String>()
        val controller = ImePanelController(
            runtime = object : ImeRuntimeControl {
                override fun onTap() {}
                override fun invalidate() {}
                override fun teardownAsync() {}
            },
            renderState = {},
            editorSnapshot = { Triple(1L, identity, Any()) },
            commitText = { _, _ -> true },
            userMessage = { messages.add(it) },
            translationLanguage = { "German" },
            translationFailedMessage = "Translation failed",
        ).also { it.onEditorChanged(1L, identity, Any()) }

        controller.listener.onRecordingStartRequested()
        controller.listener.deliverText(
            text = "hello",
            rawText = null,
            paidFallbackGroup = null,
            cleanupError = "All cleanup steps failed: ${NetworkClients.redirectMessage(307)}",
            feedbackDurationMs = 0,
        )
        controller.listener.onIdleUi()

        assertEquals("Not translated: ${NetworkClients.redirectMessage(307)}", messages.last())
    }
}
