package com.trevornk.ramblr

import okhttp3.Call
import okhttp3.Callback
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException

class HistoryReprocessTransportTest {
    private val entry = ProviderChainEntry(ProviderKind.OPENAI, "test-model", "https://synthetic.example/v1", id = "synthetic-entry")
    private val url = checkNotNull(historyReprocessEndpoint(entry))
    private val timeouts = CleanupStepTimeouts(1_000, 1_000)
    private val raw = "Synthetic transcript used for testing."

    @Test
    fun dedicatedClientDisablesRedirectsRetriesAndFastFallback() {
        val client = historyReprocessClient(timeouts) { true }
        assertFalse(client.followRedirects)
        assertFalse(client.followSslRedirects)
        assertFalse(client.retryOnConnectionFailure)
        assertFalse(client.fastFallback)
    }

    @Test
    fun oneShotTransportRefusesSecondSendAndSecondWrite() {
        val calls = FakeCalls()
        val holder = InFlightCall()
        val transport = HistoryReprocessTransport(url, entry.kind, { true }) { _, _ -> calls }
        transport.send(url.toString(), emptyMap(), raw, timeouts, holder) { }
        val body = calls.call.request().body!!
        assertTrue(body.isOneShot())
        val sink = Buffer()
        body.writeTo(sink)
        assertEquals(raw, sink.readUtf8())
        assertThrows(IOException::class.java) { body.writeTo(Buffer()) }

        var retry: CleanupHttpOutcome? = null
        transport.send(url.toString(), emptyMap(), raw, timeouts, holder) { retry = it }
        assertTrue(retry is CleanupHttpOutcome.ConnectionFailure)
        assertEquals(1, calls.created)
    }

    @Test
    fun wrongEndpointAndClosedSessionCannotReachDelegateEvenAfterHolderReset() {
        val calls = FakeCalls()
        val holder = InFlightCall()
        var active = false
        var outcome: CleanupHttpOutcome? = null
        fun transport() = HistoryReprocessTransport(url, entry.kind, { active }) { _, _ -> calls }

        transport().send("https://other.example/", emptyMap(), raw, timeouts, holder) { outcome = it }
        assertTrue(outcome is CleanupHttpOutcome.ConnectionFailure)
        holder.cancel()
        holder.beginWork()
        transport().send(url.toString(), emptyMap(), raw, timeouts, holder) { outcome = it }
        assertEquals(CleanupHttpOutcome.Cancelled, outcome)
        assertEquals(0, calls.created)

        active = true
        transport().send(url.toString(), emptyMap(), raw, timeouts, holder) { outcome = it }
        active = false
        val body = calls.call.request().body!!
        assertThrows(IOException::class.java) { body.writeTo(Buffer()) }
    }

    @Test
    fun realCleanupExecutorCannotRetryTemperatureOrSendSecondProvider() {
        val calls = FakeCalls()
        val transport = HistoryReprocessTransport(url, entry.kind, { true }) { _, _ -> calls }
        var result: PostProcessor.Result? = null
        PostProcessor.processProviderChain(
            text = raw,
            prompt = PostProcessor.SIMPLE_PROMPT,
            chain = ProviderChain(listOf(entry)),
            cursor = CleanupWaterfallCursor(),
            cancelHolder = InFlightCall(),
            credentialLookup = { "synthetic-key" },
            entryCredentialLookup = { "synthetic-key" },
            transport = transport,
            styleIntent = CleanupStyleIntent.CASUAL,
        ) { result = it }
        val sink = Buffer()
        calls.call.request().body!!.writeTo(sink)
        val requestBody = sink.readUtf8()
        assertTrue(requestBody.contains(raw))
        assertTrue(requestBody.contains("temperature"))

        calls.respond(400, """{"error":{"message":"Unsupported parameter: 'temperature'; $raw","param":"temperature"}}""")
        assertEquals(1, calls.created)
        val failure = checkNotNull(result)
        assertNull(failure.text)
        assertFalse(checkNotNull(failure.error).contains(raw))
        assertEquals("Provider returned HTTP 400.", transport.failure)
    }

    @Test
    fun singleLocalStepReceivesRawAndNeverContactsCloud() {
        var result: PostProcessor.Result? = null
        val routes = ProviderChain(listOf(ProviderChainEntry(ProviderKind.LOCAL, "synthetic")))
        PostProcessor.processProviderChain(
            text = raw,
            prompt = PostProcessor.SIMPLE_PROMPT,
            chain = routes,
            cursor = CleanupWaterfallCursor(),
            cancelHolder = InFlightCall(),
            credentialLookup = { error("Cloud credential lookup for local") },
            localModelPath = { "/synthetic/model.gguf" },
            transport = CleanupHttpTransport { _, _, _, _, _, _ -> error("Network call for local") },
            styleIntent = CleanupStyleIntent.CASUAL,
            localInference = LocalInferenceEngine { _, text, _, _, _ ->
                assertEquals(raw, text)
                LocalInferenceResult.Success("Synthetic transcript for testing.")
            },
        ) { result = it }
        val candidate = checkNotNull(result)
        assertEquals(CleanupStepGroup.LOCAL_LLM, candidate.processing?.stepGroup)
        assertEquals("Synthetic transcript for testing.", candidate.text)
    }

    private class FakeCalls : Call.Factory {
        var created = 0
        lateinit var call: Call
        private lateinit var callback: Callback

        override fun newCall(request: Request): Call {
            created++
            val stub = OkHttpClient().newCall(request)
            return object : Call by stub {
                override fun enqueue(responseCallback: Callback) { callback = responseCallback }
                override fun execute(): Response = error("Unexpected synchronous network call")
                override fun clone(): Call = error("Unexpected extra call")
            }.also { call = it }
        }

        fun respond(code: Int, body: String) {
            callback.onResponse(call, Response.Builder()
                .request(call.request())
                .protocol(Protocol.HTTP_1_1)
                .message("Synthetic response")
                .code(code)
                .body(body.toResponseBody())
                .build())
        }
    }
}
