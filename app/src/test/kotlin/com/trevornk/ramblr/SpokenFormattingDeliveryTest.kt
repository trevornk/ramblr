package com.trevornk.ramblr

import android.Manifest
import android.app.Application
import android.content.Context
import android.os.Looper
import java.io.File
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SpokenFormattingDeliveryTest {
    private lateinit var app: Application
    private lateinit var server: MockWebServer
    private lateinit var listener: Listener

    private class Listener : RuntimeListener {
        var target: String? = null
        var translationUnavailable = false
        val deliveries = mutableListOf<Pair<String, String?>>()
        override fun onRecordingStartRequested() {}
        override fun onRecordingStartFailed() {}
        override fun onRecordingStarted() {}
        override fun onEnterTranscribingUi() {}
        override fun onIdleUi() {}
        override fun onStreamingTeardown() {}
        override fun onStreamingPartial(text: String) {}
        override fun onCloudLiveInterim(text: String) {}
        override fun onUserMessage(message: String) {}
        override fun foregroundPackageName(): String? = null
        override fun translationTarget(): String? = target
        override fun onTranslationUnavailable(consentMissing: Boolean): Boolean {
            translationUnavailable = true
            return true
        }
        override fun deliverText(
            text: String, rawText: String?, paidFallbackGroup: CleanupStepGroup?,
            cleanupError: String?, feedbackDurationMs: Long,
        ) {
            deliveries += text to rawText
        }
    }

    private class FakeRecorder(dir: File, private val state: RecordingStateMachine) : RecordingEngine(dir, state) {
        override fun start(onFinished: (Result) -> Unit, onChunk: (ByteArray, Int) -> Unit): Boolean =
            state.tryStartRecording()
    }

    @Before fun setUp() {
        app = RuntimeEnvironment.getApplication()
        shadowOf(app).grantPermissions(Manifest.permission.RECORD_AUDIO)
        listener = Listener()
        server = MockWebServer().apply { start() }
        ProviderChainStore.save(app, ProviderChain(listOf(
            ProviderChainEntry(ProviderKind.OPENAI, "fake", baseUrlOverride = server.url("/v1").toString()),
        )))
        ProviderCredentialStore.setLegacyByKind(app, ProviderKind.OPENAI, "test-key")
        app.getSharedPreferences("ramblr", Context.MODE_PRIVATE).edit().putBoolean("use_local", false).apply()
        PostProcessingToggle.setEnabled(app, true)
    }

    @After fun tearDown() {
        server.close()
        ProviderCredentialStore.clearLegacyByKind(app, ProviderKind.OPENAI)
    }

    private fun dictate(raw: String, accepted: String, language: String? = "en"): Pair<String, String?> {
        DictationLanguage.setLanguage(app, language)
        server.enqueue(MockResponse.Builder().body(
            """{"choices":[{"message":{"content":${JSONObject.quote(accepted)}}}]}""",
        ).build())
        val runtime = DictationRuntime(app, listener, InMemoryDictationSessionLeaseRegistry()) { dir, state ->
            FakeRecorder(dir, state)
        }
        runtime.onTap()
        runtime.onTap()
        runtime.handleTranscriptionResult(raw, token = 1, spokenLanguage = language)
        val deadline = System.nanoTime() + 5_000_000_000L
        while (listener.deliveries.isEmpty() && System.nanoTime() < deadline) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(10)
        }
        return listener.deliveries.single()
    }

    @Test fun `terminal questions align across accepted cleanup and preserve raw undo`() {
        val raw = "Um are we clear to proceed question mark"
        assertEquals("Are we clear to proceed?" to raw, dictate(raw, "Are we clear to proceed, question mark."))
    }

    @Test fun `a critical question mark mention stays literal`() {
        val raw = "Do we need to retain the original question mark"
        val accepted = "Do we need to retain the original question mark?"
        assertEquals(accepted to raw, dictate(raw, accepted))
    }

    @Test fun `an intentional short period survives finalization`() {
        val raw = "Works for me period"
        assertEquals("Works for me." to raw, dictate(raw, "Works for me, period."))
    }

    @Test fun `a period already rendered by cleanup survives finalization`() {
        val raw = "Sounds good period"
        assertEquals("Sounds good." to raw, dictate(raw, "Sounds good."))
    }

    @Test fun `the automatic short period rule still trims an unrequested period`() {
        val raw = "Sounds good"
        assertEquals(raw to raw, dictate(raw, "Sounds good."))
    }

    @Test fun `a quoted period command and a provider terminal period remain literal`() {
        val raw = "Use the words \"works for me period\""
        val accepted = "$raw."
        assertEquals(accepted to raw, dictate(raw, accepted))
    }

    @Test fun `auto requires an identifiable English clause around an inline comma`() {
        val raw = "after lunch comma we review the PR"
        assertEquals("After lunch, we review the PR." to raw, dictate(raw, "After lunch, comma we review the PR.", null))
    }

    @Test fun `auto leaves a code switched clause literal`() {
        val raw = "despues del almuerzo comma we review the PR"
        val accepted = "Despues del almuerzo, comma we review the PR."
        assertEquals(accepted to raw, dictate(raw, accepted, null))
    }

    @Test fun `explicit non English bypasses the English grammar`() {
        val raw = "Are we clear to proceed question mark"
        val accepted = "Are we clear to proceed, question mark."
        assertEquals(accepted to raw, dictate(raw, accepted, "fr"))
    }

    @Test fun `snippets expand after formatting and retain command words in authored bodies`() {
        val raw = "After lunch comma we send my signature"
        val authored = "Are we ready question mark"
        SnippetsStore.save(app, listOf(SnippetEntry("signature", "my signature", authored)))
        SnippetsToggle.setEnabled(app, true)
        assertEquals("After lunch, we send $authored." to raw, dictate(raw, "After lunch, comma we send my signature."))
    }

    @Test fun `a requested but unavailable translation bypasses even legacy formatting`() {
        listener.target = "French"
        app.getSharedPreferences("ramblr", Context.MODE_PRIVATE).edit()
            .putBoolean("use_local", true)
            .putBoolean(KeyboardTranslationReadiness.KEY_CONSENT, false)
            .apply()
        val raw = "The draft is ready. New paragraph. We can ship it."
        assertEquals(raw to raw, dictate(raw, raw))
        assertTrue(listener.translationUnavailable)
        assertEquals(1, server.requestCount)
    }

    @Test fun `cleanup off stays on the raw delivery route`() {
        PostProcessingToggle.setEnabled(app, false)
        val raw = "Are we clear to proceed question mark"
        assertEquals(raw to null, dictate(raw, raw))
        assertEquals(0, server.requestCount)
    }
}
