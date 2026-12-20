package com.trevornk.ramblr

import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.SocketEffect
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/** Verifies [GeminiTranscriberClient.transcribe] routing between the Interactions API and generateContent. */
class GeminiTranscriberRoutingTest {
    @get:Rule val temp = TemporaryFolder()

    private lateinit var server: MockWebServer

    @Before fun setUp() {
        server = MockWebServer()
        server.start()
    }

    @After fun tearDown() = server.close()

    private fun testInteractionsClient(): GeminiInteractionsTranscriberClient =
        GeminiInteractionsTranscriberClient(
            httpClient = NetworkClients.noRedirects,
            uploadEndpoint = server.url("/upload/v1beta/files"),
            interactionsEndpoint = server.url("/v1beta/interactions"),
            filesEndpoint = server.url("/v1beta/files/"),
        )

    private fun enqueueSuccessfulUpload(mimeType: String = "audio/wav") {
        server.enqueue(
            MockResponse.Builder()
                .code(200)
                .addHeader("X-Goog-Upload-URL", server.url("/resumable/session-1"))
                .build(),
        )
        server.enqueue(
            MockResponse.Builder().body(
                """{"file":{"name":"files/file-123","uri":"https://files.example/file-123","mimeType":"$mimeType","state":"ACTIVE"}}""",
            ).build(),
        )
    }

    private fun pcmFile(bytes: ByteArray = byteArrayOf(10, 20, 30, 40)): File =
        File(temp.root, "clip.pcm").apply { writeBytes(bytes) }

    private fun tempWavFiles(): List<File> =
        temp.root.listFiles()?.filter { it.name.startsWith("gemini_transcribe_") && it.name.endsWith(".wav") }.orEmpty()

    @Test fun `gemini-transcribe-1 routes raw pcm through Interactions API as wav and deletes temp wav`() {
        val pcmBytes = byteArrayOf(1, 2, 3, 4, 5, 6)
        val pcm = pcmFile(pcmBytes)
        enqueueSuccessfulUpload("audio/wav")
        server.enqueue(
            MockResponse.Builder().body(
                """{"status":"completed","steps":[{"type":"model_output","content":[{"type":"text","text":"hello interactions"}]}]}""",
            ).build(),
        )
        server.enqueue(MockResponse.Builder().body("{}").build())

        val latch = CountDownLatch(1)
        val result = AtomicReference<GeminiTranscriberClient.Result>()
        GeminiTranscriberClient.transcribe(
            pcmFile = pcm,
            apiKey = "test-key",
            model = GeminiTranscriberClient.DEFAULT_MODEL,
            cancelHolder = InFlightCall(),
            vocabularyTerms = listOf("Ramblr", "Claude Code"),
            language = "en_US",
            interactionsClientFactory = ::testInteractionsClient,
        ) {
            result.set(it)
            latch.countDown()
        }

        assertTrue("callback timed out", latch.await(5, TimeUnit.SECONDS))
        assertEquals("hello interactions", result.get().text)
        assertNull(result.get().error)
        assertEquals("temp WAV must be deleted after callback", emptyList<File>(), tempWavFiles())

        val start = server.takeRequest(5, TimeUnit.SECONDS)!!
        assertEquals("/upload/v1beta/files", start.target)
        assertEquals("audio/wav", start.headers["X-Goog-Upload-Header-Content-Type"])
        assertEquals((44 + pcmBytes.size).toString(), start.headers["X-Goog-Upload-Header-Content-Length"])

        val upload = server.takeRequest(5, TimeUnit.SECONDS)!!
        assertEquals("/resumable/session-1", upload.target)
        val expectedWav = WavWriter.header(pcmBytes.size.toLong(), 16000, 1, 16) + pcmBytes
        assertArrayEquals(expectedWav, upload.body!!.toByteArray())

        val interaction = server.takeRequest(5, TimeUnit.SECONDS)!!
        assertEquals("/v1beta/interactions", interaction.target)
        val body = JSONObject(interaction.body!!.utf8())
        assertEquals("gemini-transcribe-1", body.getString("model"))
        val input = body.getJSONArray("input").getJSONObject(0)
        assertEquals("audio/wav", input.getString("mime_type"))
        val cfg = body.getJSONObject("generation_config").getJSONObject("transcription_config")
        assertEquals("verbatim", cfg.getJSONObject("mode").getString("type"))
        val vocab = cfg.getJSONArray("custom_vocabulary")
        assertEquals(listOf("Ramblr", "Claude Code"), (0 until vocab.length()).map { vocab.getString(it) })
        val langs = cfg.getJSONArray("language_codes")
        assertEquals(listOf("en-US"), (0 until langs.length()).map { langs.getString(it) })
    }

    @Test fun `gemini-transcribe-1 sends compressed m4a as audio mp4 without creating temp wav`() {
        val pcm = pcmFile()
        val m4aBytes = byteArrayOf(0, 0, 0, 24, 102, 116, 121, 112)
        val m4a = File(temp.root, "rec.m4a").apply { writeBytes(m4aBytes) }
        enqueueSuccessfulUpload("audio/mp4")
        server.enqueue(
            MockResponse.Builder().body(
                """{"status":"completed","steps":[{"type":"model_output","content":[{"type":"text","text":"compressed ok"}]}]}""",
            ).build(),
        )
        server.enqueue(MockResponse.Builder().body("{}").build())

        val latch = CountDownLatch(1)
        val result = AtomicReference<GeminiTranscriberClient.Result>()
        GeminiTranscriberClient.transcribe(
            pcmFile = pcm,
            apiKey = "test-key",
            model = "gemini-transcribe-1",
            cancelHolder = InFlightCall(),
            compressedFile = m4a,
            language = null,
            interactionsClientFactory = ::testInteractionsClient,
        ) {
            result.set(it)
            latch.countDown()
        }

        assertTrue("callback timed out", latch.await(5, TimeUnit.SECONDS))
        assertEquals("compressed ok", result.get().text)
        assertNull(result.get().error)
        assertTrue("caller-owned compressedFile must not be deleted", m4a.exists())
        assertEquals(emptyList<File>(), tempWavFiles())

        val start = server.takeRequest(5, TimeUnit.SECONDS)!!
        assertEquals("audio/mp4", start.headers["X-Goog-Upload-Header-Content-Type"])
        val upload = server.takeRequest(5, TimeUnit.SECONDS)!!
        assertArrayEquals(m4aBytes, upload.body!!.toByteArray())
        val interaction = server.takeRequest(5, TimeUnit.SECONDS)!!
        val body = JSONObject(interaction.body!!.utf8())
        assertEquals("audio/mp4", body.getJSONArray("input").getJSONObject(0).getString("mime_type"))
        val langs = body.getJSONObject("generation_config").getJSONObject("transcription_config").getJSONArray("language_codes")
        assertEquals(0, langs.length())
    }

    @Test fun `gemini-transcribe-1 maps silence response without text to empty no-speech result`() {
        val pcm = pcmFile()
        enqueueSuccessfulUpload()
        server.enqueue(MockResponse.Builder().body("""{"status":"completed","steps":[]}""").build())
        server.enqueue(MockResponse.Builder().body("{}").build())

        val latch = CountDownLatch(1)
        val result = AtomicReference<GeminiTranscriberClient.Result>()
        GeminiTranscriberClient.transcribe(
            pcmFile = pcm,
            apiKey = "test-key",
            model = "gemini-transcribe-1",
            cancelHolder = InFlightCall(),
            interactionsClientFactory = ::testInteractionsClient,
        ) {
            result.set(it)
            latch.countDown()
        }

        assertTrue("callback timed out", latch.await(5, TimeUnit.SECONDS))
        assertEquals("", result.get().text)
        assertNull(result.get().error)
        assertTrue(isNoSpeechTranscript(result.get().text, result.get().error))
        assertEquals(emptyList<File>(), tempWavFiles())
    }

    @Test fun `gemini-transcribe-1 reports HTTP error and still deletes temp wav`() {
        val pcm = pcmFile()
        enqueueSuccessfulUpload()
        server.enqueue(MockResponse.Builder().code(429).body("""{"error":{"message":"quota exceeded"}}""").build())
        server.enqueue(MockResponse.Builder().body("{}").build())

        val latch = CountDownLatch(1)
        val result = AtomicReference<GeminiTranscriberClient.Result>()
        GeminiTranscriberClient.transcribe(
            pcmFile = pcm,
            apiKey = "test-key",
            model = "gemini-transcribe-1",
            cancelHolder = InFlightCall(),
            interactionsClientFactory = ::testInteractionsClient,
        ) {
            result.set(it)
            latch.countDown()
        }

        assertTrue("callback timed out", latch.await(5, TimeUnit.SECONDS))
        assertNull(result.get().text)
        assertEquals("quota exceeded", result.get().error)
        assertEquals(FailureReason.RATE_LIMITED, result.get().reason)
        assertFalse(isNoSpeechTranscript(result.get().text, result.get().error))
        assertEquals(emptyList<File>(), tempWavFiles())
    }

    @Test fun `gemini-transcribe-1 cancellation aborts in-flight call and deletes temp wav`() {
        val pcm = pcmFile()
        enqueueSuccessfulUpload()
        server.enqueue(MockResponse.Builder().onResponseStart(SocketEffect.Stall).build())
        server.enqueue(MockResponse.Builder().body("{}").build())

        val holder = InFlightCall()
        val latch = CountDownLatch(1)
        val result = AtomicReference<GeminiTranscriberClient.Result>()
        GeminiTranscriberClient.transcribe(
            pcmFile = pcm,
            apiKey = "test-key",
            model = "gemini-transcribe-1",
            cancelHolder = holder,
            interactionsClientFactory = ::testInteractionsClient,
        ) {
            result.set(it)
            latch.countDown()
        }

        repeat(100) {
            if (server.requestCount >= 3) return@repeat
            Thread.sleep(10)
        }
        holder.cancel()

        assertTrue("cancel callback timed out", latch.await(5, TimeUnit.SECONDS))
        assertNull(result.get().text)
        assertTrue(result.get().error.orEmpty().contains("cancel", ignoreCase = true))
        assertEquals(emptyList<File>(), tempWavFiles())
    }

    @Test fun `gemini-3-1-flash-lite continues routing through generateContent instead of Interactions API`() {
        val pcm = pcmFile()
        server.enqueue(
            MockResponse.Builder().body(
                """{"candidates":[{"content":{"parts":[{"text":"legacy flash lite"}]},"finishReason":"STOP"}]}""",
            ).build(),
        )

        val latch = CountDownLatch(1)
        val result = AtomicReference<GeminiTranscriberClient.Result>()
        GeminiTranscriberClient.transcribe(
            pcmFile = pcm,
            apiKey = "test-key",
            model = "gemini-3.1-flash-lite",
            cancelHolder = InFlightCall(),
            endpoint = server.url("/v1beta/models/gemini-3.1-flash-lite:generateContent").toString(),
            retryDelaysMs = emptyList(),
            interactionsClientFactory = { throw AssertionError("Interactions client must not be used for 3.1-flash-lite") },
        ) {
            result.set(it)
            latch.countDown()
        }

        assertTrue("callback timed out", latch.await(5, TimeUnit.SECONDS))
        assertEquals("legacy flash lite", result.get().text)
        assertNull(result.get().error)
        assertEquals(1, server.requestCount)
        assertEquals("/v1beta/models/gemini-3.1-flash-lite:generateContent", server.takeRequest(5, TimeUnit.SECONDS)!!.target)
    }

    @Test fun `gemini-transcribe-1 short-circuits on a cancelled holder and proceeds after beginWork`() {
        val pcm = pcmFile()
        val holder = InFlightCall()
        holder.cancel()

        val cancelledLatch = CountDownLatch(1)
        val cancelledResult = AtomicReference<GeminiTranscriberClient.Result>()
        GeminiTranscriberClient.transcribe(
            pcmFile = pcm,
            apiKey = "test-key",
            model = "gemini-transcribe-1",
            cancelHolder = holder,
            interactionsClientFactory = ::testInteractionsClient,
        ) {
            cancelledResult.set(it)
            cancelledLatch.countDown()
        }

        assertTrue("cancelled callback timed out", cancelledLatch.await(5, TimeUnit.SECONDS))
        assertNull(cancelledResult.get().text)
        assertTrue(cancelledResult.get().error.orEmpty().contains("cancel", ignoreCase = true))
        assertNull(cancelledResult.get().reason)
        assertEquals(0, server.requestCount)
        assertEquals(emptyList<File>(), tempWavFiles())

        holder.beginWork()
        enqueueSuccessfulUpload("audio/wav")
        server.enqueue(
            MockResponse.Builder().body(
                """{"status":"completed","steps":[{"type":"model_output","content":[{"type":"text","text":"recovered after beginWork"}]}]}""",
            ).build(),
        )
        server.enqueue(MockResponse.Builder().body("{}").build())

        val retryLatch = CountDownLatch(1)
        val retryResult = AtomicReference<GeminiTranscriberClient.Result>()
        GeminiTranscriberClient.transcribe(
            pcmFile = pcm,
            apiKey = "test-key",
            model = "gemini-transcribe-1",
            cancelHolder = holder,
            interactionsClientFactory = ::testInteractionsClient,
        ) {
            retryResult.set(it)
            retryLatch.countDown()
        }

        assertTrue("retry callback timed out", retryLatch.await(5, TimeUnit.SECONDS))
        assertEquals("recovered after beginWork", retryResult.get().text)
        assertNull(retryResult.get().error)
        assertNull(retryResult.get().reason)
        assertEquals(emptyList<File>(), tempWavFiles())
    }
}
