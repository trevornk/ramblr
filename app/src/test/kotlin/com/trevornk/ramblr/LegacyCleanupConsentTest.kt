package com.trevornk.ramblr

import android.Manifest
import android.app.Application
import android.content.Context
import android.os.Looper
import java.io.File
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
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
import org.robolectric.shadows.ShadowToast

/**
 * Regression tests for legacy installs (`use_local=true`, AI cleanup on, cloud cleanup on,
 * `local_cleanup_consent_seen` unset): cloud cleanup must never receive the transcript at send
 * time until consent is recorded, LOCAL steps remain eligible, and cloud mode with on-device
 * fallback still runs cloud cleanup without a new prompt.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class LegacyCleanupConsentTest {

    private lateinit var app: Application
    private lateinit var server: MockWebServer
    private lateinit var listener: Listener
    private lateinit var runtime: DictationRuntime
    private val requests = mutableListOf<RecordedRequest>()

    private class Listener : RuntimeListener {
        var target: String? = null
        var handleNoticeInline = false
        val delivered = mutableListOf<Pair<String, String?>>() // text, cleanupError
        val messages = mutableListOf<String>()
        val notices = mutableListOf<String>()
        override fun onRecordingStartRequested() {}
        override fun onRecordingStartFailed() {}
        override fun onRecordingStarted() {}
        override fun onEnterTranscribingUi() {}
        override fun onIdleUi() {}
        override fun onStreamingTeardown() {}
        override fun onStreamingPartial(text: String) {}
        override fun onCloudLiveInterim(text: String) {}
        override fun onUserMessage(message: String) { messages += message }
        override fun showNoticeMessage(message: String): Boolean {
            notices += message
            return handleNoticeInline
        }
        override fun deliverText(
            text: String,
            rawText: String?,
            paidFallbackGroup: CleanupStepGroup?,
            cleanupError: String?,
            feedbackDurationMs: Long,
        ) {
            delivered += text to cleanupError
        }
        override fun foregroundPackageName(): String? = null
        override fun translationTarget(): String? = target
    }

    private class Engine(cacheDir: File, private val sm: RecordingStateMachine) : RecordingEngine(cacheDir, sm) {
        override fun start(onFinished: (Result) -> Unit, onChunk: (ByteArray, Int) -> Unit): Boolean = sm.tryStartRecording()
        override fun awaitTeardown(timeoutMs: Long): Boolean = true
        override fun isReaderTeardownPending(): Boolean = false
    }

    private var responseText = "Raw transcript."

    @Before fun setUp() {
        app = RuntimeEnvironment.getApplication()
        shadowOf(app).grantPermissions(Manifest.permission.RECORD_AUDIO)
        ShadowToast.reset()
        requests.clear()
        responseText = "Raw transcript."
        server = MockWebServer().apply {
            dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    requests += request
                    return MockResponse.Builder()
                        .body("""{"choices":[{"message":{"content":"$responseText"}}]}""")
                        .build()
                }
            }
            start()
        }
        app.getSharedPreferences("ramblr", Context.MODE_PRIVATE).edit().clear()
            .putString("cleanup_style", "natural")
            .apply()
        ProviderKind.values().forEach { ProviderCredentialStore.clearLegacyByKind(app, it) }
        PostProcessingToggle.setEnabled(app, true)
        CloudFeatureToggle.setCleanupEnabled(app, true)
        DictationModeToggle.setAllowLocalFallback(app, true)
        listener = Listener()
        runtime = DictationRuntime(app, listener, InMemoryDictationSessionLeaseRegistry()) { dir, sm -> Engine(dir, sm) }
    }

    @After fun tearDown() {
        server.close()
        ProviderKind.values().forEach { ProviderCredentialStore.clearLegacyByKind(app, it) }
    }

    private fun base() = server.url("/v1").toString().trimEnd('/')

    private fun configureCloudEntry(useForTranscription: Boolean = true): ProviderChainEntry {
        val entry = ProviderChainEntry(
            kind = ProviderKind.OPENAI,
            model = "gpt-4o-mini",
            baseUrlOverride = base(),
            useForTranscription = useForTranscription,
            useForCleanup = true,
            id = "test-openai-legacy",
        )
        ProviderCredentialStore.set(app, entry, "sk-test")
        return entry
    }

    private fun setPrefs(useLocal: Boolean, consented: Boolean) {
        app.getSharedPreferences("ramblr", Context.MODE_PRIVATE).edit()
            .putBoolean("use_local", useLocal)
            .putBoolean(KeyboardTranslationReadiness.KEY_CONSENT, consented)
            .apply()
    }

    private fun dictate(text: String) {
        runtime.onTap()
        runtime.onTap()
        runtime.handleTranscriptionResult(text, token = 1)
        val deadline = System.currentTimeMillis() + 5_000
        while (System.currentTimeMillis() < deadline && listener.delivered.isEmpty()) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(10)
        }
        shadowOf(Looper.getMainLooper()).idle()
    }

    private fun newRunner(): AudioJobRunner {
        val store = AudioJobStore(File(app.filesDir, "legacy-consent-jobs.jsonl"))
        return AudioJobRunner(app, store, { false }, {})
    }

    // ---- Shared helper ----

    @Test fun `effectiveCleanupChain strips cloud when local mode lacks consent and keeps LOCAL even if local fallback is off`() {
        val cloud = ProviderChainEntry(ProviderKind.OPENAI, "gpt-4o-mini", baseUrlOverride = base(), id = "c1")
        val local = ProviderChainEntry(ProviderKind.LOCAL, "on-device")
        val mixed = ProviderChain(listOf(cloud, local))

        val strippedOnly = KeyboardTranslationReadiness.effectiveCleanupChain(
            chain = ProviderChain(listOf(cloud)),
            useLocal = true,
            cloudCleanupEnabled = true,
            allowLocalFallback = true,
            hasConsented = false,
        )
        assertTrue(strippedOnly.cloudSkippedForConsent)
        assertTrue(strippedOnly.chain.entries.isEmpty())

        val keptLocalFallbackOn = KeyboardTranslationReadiness.effectiveCleanupChain(
            chain = mixed,
            useLocal = true,
            cloudCleanupEnabled = true,
            allowLocalFallback = true,
            hasConsented = false,
        )
        assertTrue(keptLocalFallbackOn.cloudSkippedForConsent)
        assertEquals(listOf(local), keptLocalFallbackOn.chain.entries)

        val keptLocalFallbackOff = KeyboardTranslationReadiness.effectiveCleanupChain(
            chain = mixed,
            useLocal = true,
            cloudCleanupEnabled = true,
            allowLocalFallback = false,
            hasConsented = false,
        )
        assertTrue(keptLocalFallbackOff.cloudSkippedForConsent)
        assertEquals(listOf(local), keptLocalFallbackOff.chain.entries)

        val disabledCloud = KeyboardTranslationReadiness.effectiveCleanupChain(
            chain = ProviderChain(listOf(cloud.copy(enabled = false), local)),
            useLocal = true,
            cloudCleanupEnabled = true,
            allowLocalFallback = true,
            hasConsented = false,
        )
        assertFalse(disabledCloud.cloudSkippedForConsent)
        assertEquals(listOf(local), disabledCloud.chain.capableEntriesFor(needsTranscription = false))

        val keylessCloud = KeyboardTranslationReadiness.effectiveCleanupChain(
            chain = mixed,
            useLocal = true,
            cloudCleanupEnabled = true,
            allowLocalFallback = true,
            hasConsented = false,
            hasCredential = { false },
        )
        assertFalse(keylessCloud.cloudSkippedForConsent)
        assertEquals(mixed, keylessCloud.chain)
    }

    @Test fun `live dictation legacy state with keyless cloud and LOCAL step emits no consent notice`() {
        setPrefs(useLocal = true, consented = false)
        val keyless = ProviderChainEntry(ProviderKind.OPENAI, "gpt-4o-mini", baseUrlOverride = base(), id = "keyless-local")
        val local = ProviderChainEntry(ProviderKind.LOCAL, "on-device")
        ProviderChainStore.save(app, ProviderChain(listOf(keyless, local)))
        listener.handleNoticeInline = true

        dictate("raw local transcript")

        assertEquals(0, requests.size)
        assertEquals("raw local transcript", listener.delivered.single().first)
        assertTrue(listener.messages.isEmpty())
        assertTrue(listener.notices.isEmpty())
    }

    @Test fun `live dictation legacy state with keyless cloud only makes no request and emits no consent notice`() {
        setPrefs(useLocal = true, consented = false)
        val keyless = ProviderChainEntry(ProviderKind.OPENAI, "gpt-4o-mini", baseUrlOverride = base(), id = "keyless-only")
        ProviderChainStore.save(app, ProviderChain(listOf(keyless)))
        listener.handleNoticeInline = true

        dictate("raw local transcript")

        assertEquals(0, requests.size)
        assertEquals("raw local transcript", listener.delivered.single().first)
        assertFalse(listener.messages.contains(app.getString(R.string.cleanup_skipped_consent_notice)))
        assertFalse(listener.notices.contains(app.getString(R.string.cleanup_skipped_consent_notice)))
    }

    @Test fun `effectiveCleanupChain allows cloud when consented or when cloud transcription is selected`() {
        val cleanupOnlyCloud = ProviderChainEntry(
            ProviderKind.OPENAI, "gpt-4o-mini", baseUrlOverride = base(), useForTranscription = false, id = "c2",
        )
        val local = ProviderChainEntry(ProviderKind.LOCAL, "on-device")
        val chain = ProviderChain(listOf(cleanupOnlyCloud, local))

        val consented = KeyboardTranslationReadiness.effectiveCleanupChain(
            chain = chain,
            useLocal = true,
            cloudCleanupEnabled = true,
            allowLocalFallback = true,
            hasConsented = true,
        )
        assertFalse(consented.cloudSkippedForConsent)
        assertEquals(chain, consented.chain)

        val cloudMode = KeyboardTranslationReadiness.effectiveCleanupChain(
            chain = chain,
            useLocal = false,
            cloudCleanupEnabled = true,
            allowLocalFallback = true,
            hasConsented = false,
        )
        assertFalse(cloudMode.cloudSkippedForConsent)
        assertEquals(chain, cloudMode.chain)
    }

    // ---- Live dictation (DictationRuntime) ----

    @Test fun `live dictation legacy state skips cloud cleanup, delivers raw, and notifies user`() {
        setPrefs(useLocal = true, consented = false)
        ProviderChainStore.save(app, ProviderChain(listOf(configureCloudEntry())))
        listener.handleNoticeInline = true

        dictate("raw local transcript")

        assertEquals(0, requests.size)
        assertEquals("raw local transcript", listener.delivered.single().first)
        assertNull(listener.delivered.single().second)
        val expected = app.getString(R.string.cleanup_skipped_consent_notice)
        assertEquals(listOf(expected), listener.messages)
        assertEquals(listOf(expected), listener.notices)
        assertEquals(0, ShadowToast.shownToastCount())
    }

    @Test fun `live dictation legacy state with toast fallback skips cloud cleanup and shows toast`() {
        setPrefs(useLocal = true, consented = false)
        ProviderChainStore.save(app, ProviderChain(listOf(configureCloudEntry())))
        listener.handleNoticeInline = false

        dictate("raw local transcript")

        assertEquals(0, requests.size)
        assertEquals("raw local transcript", listener.delivered.single().first)
        assertEquals(app.getString(R.string.cleanup_skipped_consent_notice), ShadowToast.getTextOfLatestToast())
    }

    @Test fun `live dictation legacy state with consent recorded runs cloud cleanup`() {
        setPrefs(useLocal = true, consented = true)
        ProviderChainStore.save(app, ProviderChain(listOf(configureCloudEntry())))
        responseText = "Hello everyone, this local transcript works."

        dictate("um hello everyone this local transcript works")

        assertEquals(1, requests.size)
        assertEquals("Hello everyone, this local transcript works.", listener.delivered.single().first)
        assertTrue(listener.messages.isEmpty())
    }

    @Test fun `live dictation legacy state with LOCAL step keeps LOCAL eligible and never contacts cloud`() {
        setPrefs(useLocal = true, consented = false)
        ProviderChainStore.save(
            app,
            ProviderChain(listOf(configureCloudEntry(), ProviderChainEntry(ProviderKind.LOCAL, "on-device"))),
        )
        listener.handleNoticeInline = true

        dictate("raw local transcript")

        assertEquals(0, requests.size)
        assertEquals("raw local transcript", listener.delivered.single().first)
        assertEquals(listOf(app.getString(R.string.cleanup_skipped_consent_notice)), listener.notices)
    }

    @Test fun `live dictation cloud mode with on-device fallback and no consent still runs cloud cleanup`() {
        setPrefs(useLocal = false, consented = false)
        ProviderChainStore.save(
            app,
            ProviderChain(
                listOf(
                    configureCloudEntry(useForTranscription = false),
                    ProviderChainEntry(ProviderKind.LOCAL, "on-device"),
                )
            ),
        )
        responseText = "Raw transcript recognized on device."

        dictate("um raw transcript recognized on device")

        assertEquals(1, requests.size)
        assertEquals("Raw transcript recognized on device.", listener.delivered.single().first)
        assertTrue(listener.messages.isEmpty())
    }

    @Test fun `live dictation legacy state with translation target does not emit duplicate consent notice`() {
        setPrefs(useLocal = true, consented = false)
        ProviderChainStore.save(app, ProviderChain(listOf(configureCloudEntry())))
        listener.target = "German"

        dictate("raw local transcript")

        assertEquals(0, requests.size)
        assertEquals("raw local transcript", listener.delivered.single().first)
        assertEquals(listOf(app.getString(R.string.ime_translate_unavailable_consent)), listener.messages)
    }

    // ---- File jobs (AudioJobRunner) ----

    @Test fun `audio job legacy state skips cloud cleanup and marks consent skipped`() {
        setPrefs(useLocal = true, consented = false)
        ProviderChainStore.save(app, ProviderChain(listOf(configureCloudEntry())))

        val outcome = newRunner().cleanUp("j1", "raw file transcript", spokenLanguage = null)

        assertEquals(0, requests.size)
        assertNull(outcome.cleaned)
        assertFalse(outcome.failed)
        assertTrue(outcome.consentSkipped)
    }

    @Test fun `audio job legacy state with consent recorded runs cloud cleanup`() {
        setPrefs(useLocal = true, consented = true)
        ProviderChainStore.save(app, ProviderChain(listOf(configureCloudEntry())))
        responseText = "Raw file transcript."

        val outcome = newRunner().cleanUp("j2", "um raw file transcript", spokenLanguage = null)

        assertEquals(1, requests.size)
        assertEquals("Raw file transcript.", outcome.cleaned)
        assertFalse(outcome.failed)
        assertFalse(outcome.consentSkipped)
    }

    @Test fun `audio job legacy state with LOCAL step never contacts cloud`() {
        setPrefs(useLocal = true, consented = false)
        ProviderChainStore.save(
            app,
            ProviderChain(listOf(configureCloudEntry(), ProviderChainEntry(ProviderKind.LOCAL, "on-device"))),
        )

        val outcome = newRunner().cleanUp("j3", "raw file transcript", spokenLanguage = null)

        assertEquals(0, requests.size)
        assertNull(outcome.cleaned)
        assertTrue(outcome.consentSkipped)
    }

    @Test fun `audio job cloud mode with on-device fallback and no consent still runs cloud cleanup`() {
        setPrefs(useLocal = false, consented = false)
        ProviderChainStore.save(
            app,
            ProviderChain(
                listOf(
                    configureCloudEntry(useForTranscription = false),
                    ProviderChainEntry(ProviderKind.LOCAL, "on-device"),
                )
            ),
        )
        responseText = "Raw transcript recognized on device."

        val outcome = newRunner().cleanUp("j4", "um raw transcript recognized on device", spokenLanguage = null)

        assertEquals(1, requests.size)
        assertEquals("Raw transcript recognized on device.", outcome.cleaned)
        assertFalse(outcome.failed)
        assertFalse(outcome.consentSkipped)
    }

    // ---- AudioJob status & notification ----

    @Test fun `audio job consent skipped flag persists and formats status and notification`() {
        val file = File(app.filesDir, "consent-notice-jobs.jsonl")
        val store = AudioJobStore(file)
        val initial = AudioJob("j-consent", "note.m4a", JobKind.IMPORTED, JobStatus.TRANSCRIBING, createdAt = 1L)
        store.upsert(initial)
        val done = store.update(
            "j-consent",
            JobEvent.Completed(historyTimestamp = 42L, cleanupFailed = false, copied = false, cleanupConsentMissing = true),
        )!!
        assertTrue(done.cleanupConsentMissing)
        assertTrue(AudioJobStore(file).get("j-consent")!!.cleanupConsentMissing)
        assertEquals(AudioNoticeKind.DONE_CLEANUP_CONSENT, audioNoticeFor(done))
        assertEquals(
            app.getString(R.string.audio_status_done_cleanup_consent),
            AudioFilesActivity.statusText(app, done),
        )
        val notif = AudioJobNotifications.result(app, done, AudioNoticeKind.DONE_CLEANUP_CONSENT)
        assertEquals(
            app.getString(R.string.audio_notif_done_text_cleanup_consent),
            notif.extras.getCharSequence(android.app.Notification.EXTRA_TEXT).toString(),
        )
    }
}
