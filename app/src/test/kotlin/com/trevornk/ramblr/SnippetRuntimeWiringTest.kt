package com.trevornk.ramblr

import android.Manifest
import android.app.Application
import android.os.Looper
import java.io.File
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * Real-wiring coverage for #248 Snippets through [DictationRuntime.handleTranscriptionResult] --
 * the actual production entry point every transcriber callback funnels into, not just
 * [SnippetExpander] in isolation. Proves the shared-path integration this task requires:
 * snippets are off by default (no behavior change for anyone who hasn't opted in), apply when
 * enabled, never touch `rawText`, and stay off when the toggle is off even with entries
 * configured -- mirroring [DictationRuntimeTest]'s own harness (RecordingListener capturing
 * `deliverText` calls, no real recorder/network involved).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SnippetRuntimeWiringTest {

    private lateinit var app: Application
    private lateinit var listener: RecordingListener
    private lateinit var leaseRegistry: InMemoryDictationSessionLeaseRegistry
    private lateinit var runtime: DictationRuntime
    private lateinit var cleanupServer: MockWebServer

    private class RecordingListener : RuntimeListener {
        val delivered = mutableListOf<Delivery>()
        data class Delivery(
            val text: String,
            val rawText: String?,
            val editorText: ((String) -> String)? = null,
        )
        override fun onRecordingStartRequested() {}
        override fun onRecordingStartFailed() {}
        override fun onRecordingStarted() {}
        override fun onEnterTranscribingUi() {}
        override fun onIdleUi() {}
        override fun onStreamingTeardown() {}
        override fun onStreamingPartial(text: String) {}
        override fun deliverText(
            text: String,
            rawText: String?,
            paidFallbackGroup: CleanupStepGroup?,
            cleanupError: String?,
            feedbackDurationMs: Long,
        ) {
            delivered += Delivery(text, rawText)
        }
        override fun deliverMeasuredText(
            text: String,
            rawText: String?,
            paidFallbackGroup: CleanupStepGroup?,
            cleanupError: String?,
            feedbackDurationMs: Long,
            timing: PipelineMeasurement?,
            editorText: ((String) -> String)?,
        ) {
            delivered += Delivery(text, rawText, editorText)
        }
        override fun foregroundPackageName(): String? = null
    }

    /** Minimal fake capture boundary, mirroring [DictationRuntimeTest]'s own -- claims the state
     *  machine synchronously in start() exactly as the real engine does, with no actual
     *  AudioRecord/reader thread involved. */
    private class FakeRecordingEngine(
        cacheDir: File,
        private val stateMachine: RecordingStateMachine,
    ) : RecordingEngine(cacheDir, stateMachine) {
        override fun start(onFinished: (Result) -> Unit, onChunk: (ByteArray, Int) -> Unit): Boolean =
            stateMachine.tryStartRecording()
    }

    @Before
    fun setUp() {
        app = RuntimeEnvironment.getApplication()
        shadowOf(app).grantPermissions(Manifest.permission.RECORD_AUDIO)
        listener = RecordingListener()
        leaseRegistry = InMemoryDictationSessionLeaseRegistry()
        cleanupServer = MockWebServer().apply { start() }
        runtime = DictationRuntime(app, listener, leaseRegistry) { cacheDir, stateMachine ->
            FakeRecordingEngine(cacheDir, stateMachine)
        }
    }

    @After
    fun tearDown() {
        cleanupServer.close()
    }

    private fun idleMainLooper() = shadowOf(Looper.getMainLooper()).idle()

    /** Runtime tests drive [DictationRuntime.handleTranscriptionResult] directly (the exact
     *  entry point every transcriber callback uses) rather than the full record/engine flow --
     *  same shortcut [DictationRuntimeTest] uses for its cleanup-focused tests. Mints token 1
     *  via a tap/tap pair, matching the guard's real token discipline. */
    private fun deliverTranscript(text: String): List<RecordingListener.Delivery> {
        runtime.onTap()
        runtime.onTap()
        runtime.handleTranscriptionResult(text, token = 1)
        idleMainLooper()
        return listener.delivered
    }

    @Test
    fun `snippets off by default -- configured entries never expand`() {
        SnippetsStore.save(app, listOf(SnippetEntry("k", "my address", "123 Main St")))
        // Toggle left at its default (false).
        val delivered = deliverTranscript("Please send it to my address today.")
        assertEquals("Please send it to my address today.", delivered.single().text)
    }

    @Test
    fun `enabled snippet expands in the real delivery path, raw dictation with cleanup off`() {
        SnippetsStore.save(app, listOf(SnippetEntry("k", "my address", "123 Main St")))
        SnippetsToggle.setEnabled(app, true)

        val delivered = deliverTranscript("Please send it to my address today.")

        assertEquals("Please send it to 123 Main St today.", delivered.single().text)
    }

    @Test
    fun `no configured entries with the toggle on is a no-op`() {
        SnippetsToggle.setEnabled(app, true)
        val delivered = deliverTranscript("Nothing configured, nothing to expand.")
        assertEquals("Nothing configured, nothing to expand.", delivered.single().text)
    }

    @Test
    fun `expansion runs on delivered text, is case and punctuation tolerant end to end`() {
        SnippetsStore.save(app, listOf(SnippetEntry("k", "my sig", "Best, Trevor")))
        SnippetsToggle.setEnabled(app, true)

        val delivered = deliverTranscript("Talk soon. MY SIG,")

        assertEquals("Talk soon. Best, Trevor,", delivered.single().text)
    }

    @Test
    fun `short utterance loses its trailing period in the real delivery path`() {
        assertEquals("Sounds good", deliverTranscript("Sounds good.").single().text)
    }

    @Test
    fun `longer utterance keeps its trailing period in the real delivery path`() {
        assertEquals("That sounds good to me.", deliverTranscript("That sounds good to me.").single().text)
    }

    @Test
    fun `snippet expansion output is exempt from trailing period stripping`() {
        SnippetsStore.save(app, listOf(SnippetEntry("k", "my sig", "Best.")))
        SnippetsToggle.setEnabled(app, true)
        // Trigger still matches (the transcript's own period is stripped before expansion), and the
        // user-authored expansion arrives verbatim, period included.
        assertEquals("Best.", deliverTranscript("My sig.").single().text)
    }

    @Test
    fun `literal ASR periods survive delivery with no scoped rules`() {
        PostProcessingToggle.setEnabled(app, false)
        val text = "That sounds good to me."
        val delivery = deliverTranscript(text).single()

        assertEquals(text, delivery.text)
        assertNull(delivery.rawText)
        assertNull(delivery.editorText)
    }

    @Test
    fun `final delivery preserves raw text and exact global and scoped snippet ordering`() {
        val chat = "com.synthetic.chat"
        val rules = CorrectionMemoryStore.forContext(app)
        assertTrue(rules.confirm("notify", "message") is CorrectionSaveResult.Saved)
        assertTrue(rules.confirm("notify", "ping", chat) is CorrectionSaveResult.Saved)
        assertTrue(rules.confirm("my team", "everyone", chat) is CorrectionSaveResult.Saved)
        SnippetsStore.save(app, listOf(SnippetEntry("team", "my team", "Core Team.")))
        SnippetsToggle.setEnabled(app, true)
        val raw = "please notify my team"

        runtime.deliverFinalText(
            "Please notify my team.  ", raw, paidFallbackGroup = null,
            cleanupError = null, feedbackDurationMs = 2000,
        )

        val delivery = listener.delivered.single()
        assertEquals(raw, delivery.rawText)
        assertEquals("Please message Core Team..  ", delivery.text)
        assertEquals("Please ping Core Team..  ", delivery.editorText?.invoke(chat))
    }

    @Test
    fun `short punctuation removal preserves the authored snippet period`() {
        SnippetsStore.save(app, listOf(SnippetEntry("sig", "my sig", "Best.")))
        SnippetsToggle.setEnabled(app, true)
        val raw = "my sig"
        val text = "My sig.  "

        runtime.deliverFinalText(
            text, raw, paidFallbackGroup = null, cleanupError = null,
            feedbackDurationMs = 2000,
        )

        val delivery = listener.delivered.single()
        assertEquals("Best.  ", delivery.text)
        assertEquals(raw, delivery.rawText)
        assertNull(delivery.editorText)
    }

    @Test
    fun `junk transcript path also runs through expansion (single call site covers every branch)`() {
        SnippetsStore.save(app, listOf(SnippetEntry("k", "hi", "hello there")))
        SnippetsToggle.setEnabled(app, true)
        // A junk transcript ("." alone) can't contain the trigger, but this proves the junk-gate
        // early-return branch still calls deliverFinalText rather than bypassing it -- the
        // no-op result confirms the call happened without crashing or otherwise diverging.
        val delivered = deliverTranscript(".")
        assertEquals(".", delivered.single().text)
    }

    @Test
    fun `snippet expands on real cloud cleanup output, not on the pre-cleanup raw transcript`() {
        // Proves the ordering contract end to end through the real cleanup waterfall (a live
        // MockWebServer standing in for the cloud provider, exactly as DictationRuntimeTest's
        // own cloud tests do) rather than only asserting it against SnippetExpander in isolation:
        // the trigger is absent from the raw ASR text and present only in the cleanup model's
        // (mocked) output, so a pass than ran BEFORE cleanup could never expand it.
        cleanupServer.enqueue(
            MockResponse.Builder().body(
                JSONObject().put(
                    "choices",
                    org.json.JSONArray().put(
                        JSONObject().put(
                            "message",
                            JSONObject().put("content", "Please send it to my home address."),
                        ),
                    ),
                ).toString()
            ).build()
        )
        val base = cleanupServer.url("/v1").toString().trimEnd('/')
        val entry = ProviderChainEntry(ProviderKind.OPENAI, "gpt-5.4-mini", baseUrlOverride = base, id = "test-openai")
        ProviderChainStore.save(app, ProviderChain(listOf(entry)))
        ProviderCredentialStore.set(app, entry, "test-key")
        app.getSharedPreferences("ramblr", android.content.Context.MODE_PRIVATE).edit()
            .putBoolean("use_post_processing", true)
            .putBoolean(KeyboardTranslationReadiness.KEY_CONSENT, true)
            .apply()

        SnippetsStore.save(app, listOf(SnippetEntry("k", "my home address", "123 Main St, Springfield")))
        SnippetsToggle.setEnabled(app, true)

        runtime.onTap()
        runtime.onTap()
        runtime.handleTranscriptionResult("please send it to my home address unclean", token = 1)
        val deadline = System.currentTimeMillis() + 5_000
        while (System.currentTimeMillis() < deadline && listener.delivered.isEmpty()) {
            idleMainLooper(); Thread.sleep(10)
        }

        val delivery = listener.delivered.single()
        assertEquals("Please send it to 123 Main St, Springfield.", delivery.text)
        // rawText carries the pre-cleanup transcript for the "tap to undo cleanup" bubble and
        // must stay literal/unexpanded -- see deliverFinalText's kdoc.
        assertEquals("please send it to my home address unclean", delivery.rawText)
    }

    @Test
    fun `confirmed formatting precedes snippet expansion and raw undo stays literal`() {
        val raw = "The draft is ready. New paragraph. Add my signature here."
        val authored = "Keep this wording. New paragraph. Include insert emoji rocket."
        cleanupServer.enqueue(MockResponse.Builder().body(
            """{"choices":[{"message":{"content":${JSONObject.quote(raw)}}}]}""",
        ).build())
        val base = cleanupServer.url("/v1").toString().trimEnd('/')
        val entry = ProviderChainEntry(ProviderKind.OPENAI, "fake", baseUrlOverride = base, id = "test-openai")
        ProviderChainStore.save(app, ProviderChain(listOf(entry)))
        ProviderCredentialStore.set(app, entry, "test-key")
        app.getSharedPreferences("ramblr", android.content.Context.MODE_PRIVATE).edit()
            .putBoolean("use_post_processing", true)
            .putBoolean(KeyboardTranslationReadiness.KEY_CONSENT, true)
            .apply()
        SnippetsStore.save(app, listOf(SnippetEntry("signature", "my signature", authored)))
        SnippetsToggle.setEnabled(app, true)

        runtime.onTap()
        runtime.onTap()
        runtime.handleTranscriptionResult(raw, token = 1, spokenLanguage = "en")
        val deadline = System.currentTimeMillis() + 5_000
        while (System.currentTimeMillis() < deadline && listener.delivered.isEmpty()) {
            idleMainLooper(); Thread.sleep(10)
        }

        val delivery = listener.delivered.single()
        val expected = "The draft is ready.\n\nAdd $authored here."
        assertEquals(expected, delivery.text)
        assertEquals(raw, delivery.rawText)
        assertNull(delivery.editorText)
        assertEquals("Sounds good.", runtime.finalizeForDelivery("Sounds good.", explicitTerminalPeriod = true))
    }

    @Test
    fun `real temperature rejection retries then a recreated runtime uses the per-entry negative cache`() {
        val base = cleanupServer.url("/v1").toString().trimEnd('/')
        val entry = ProviderChainEntry(ProviderKind.OPENAI, "gpt-5.4-mini", baseUrlOverride = base, id = "account-one")
        ProviderChainStore.save(app, ProviderChain(listOf(entry)))
        ProviderCredentialStore.set(app, entry, "entry-secret")
        app.getSharedPreferences("ramblr", android.content.Context.MODE_PRIVATE).edit()
            .putBoolean("use_post_processing", true)
            .putBoolean(KeyboardTranslationReadiness.KEY_CONSENT, true).apply()
        cleanupServer.enqueue(MockResponse.Builder().code(400).body(
            """{"error":{"type":"unsupported_value","code":"unsupported_value","param":"temperature","message":"temperature is unsupported"}}""",
        ).build())
        cleanupServer.enqueue(MockResponse.Builder().body(
            JSONObject().put("choices", org.json.JSONArray().put(JSONObject().put("message", JSONObject().put("content", "first cleanup")))).toString(),
        ).build())

        runtime.onTap(); runtime.onTap()
        runtime.handleTranscriptionResult("first raw", token = 1)
        val firstDeadline = System.currentTimeMillis() + 5_000
        while (System.currentTimeMillis() < firstDeadline && listener.delivered.isEmpty()) {
            idleMainLooper(); Thread.sleep(10)
        }
        assertEquals(listOf("first cleanup"), listener.delivered.map { it.text })
        val initial = cleanupServer.takeRequest()
        val retry = cleanupServer.takeRequest()
        assertTrue(initial.body!!.utf8().contains("temperature"))
        assertFalse(retry.body!!.utf8().contains("temperature"))
        assertEquals("Bearer entry-secret", initial.headers["Authorization"])
        assertEquals(initial.headers["Authorization"], retry.headers["Authorization"])

        // A fresh runtime/store wrapper reads the durable per-entry negative observation.
        runtime = DictationRuntime(app, listener, leaseRegistry) { cacheDir, stateMachine ->
            FakeRecordingEngine(cacheDir, stateMachine)
        }
        cleanupServer.enqueue(MockResponse.Builder().body(
            JSONObject().put("choices", org.json.JSONArray().put(JSONObject().put("message", JSONObject().put("content", "second cleanup")))).toString(),
        ).build())
        runtime.onTap(); runtime.onTap()
        runtime.handleTranscriptionResult("second raw", token = 1)
        val secondDeadline = System.currentTimeMillis() + 5_000
        while (System.currentTimeMillis() < secondDeadline && listener.delivered.size < 2) {
            idleMainLooper(); Thread.sleep(10)
        }
        assertEquals(listOf("first cleanup", "second cleanup"), listener.delivered.map { it.text })
        val cached = cleanupServer.takeRequest()
        assertFalse(cached.body!!.utf8().contains("temperature"))
        assertEquals("Bearer entry-secret", cached.headers["Authorization"])
        assertEquals(3, cleanupServer.requestCount)
    }
}
