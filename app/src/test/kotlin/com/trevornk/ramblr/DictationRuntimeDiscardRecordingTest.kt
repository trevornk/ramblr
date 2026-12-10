package com.trevornk.ramblr

import android.Manifest
import android.app.Application
import android.content.Context
import android.os.Looper
import java.io.File
import java.time.Duration
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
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
import org.robolectric.shadows.ShadowToast
import java.util.concurrent.TimeUnit

/**
 * #415: discarding a recording in progress (opt-in ring hold) THROUGH [DictationRuntime]: no
 * transcription request, no delivery, no Audio-files job, and late reader/stop callbacks stay inert.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class DictationRuntimeDiscardRecordingTest {
    private lateinit var app: Application
    private lateinit var delivered: MutableList<String>
    private lateinit var engines: MutableList<Engine>
    private lateinit var runtime: DictationRuntime
    private lateinit var server: MockWebServer

    private class Listener(val delivered: MutableList<String>) : RuntimeListener {
        override fun onRecordingStartRequested() {}
        override fun onRecordingStartFailed() {}
        override fun onRecordingStarted() {}
        override fun onEnterTranscribingUi() {}
        override fun onIdleUi() {}
        override fun onStreamingTeardown() {}
        override fun onStreamingPartial(text: String) {}
        override fun onCloudLiveInterim(text: String) {}
        override fun deliverText(text: String, rawText: String?, paidFallbackGroup: CleanupStepGroup?, cleanupError: String?, feedbackDurationMs: Long) {
            delivered += text
        }
        override fun foregroundPackageName(): String? = null
    }

    private class Engine(cacheDir: File, private val sm: RecordingStateMachine) : RecordingEngine(cacheDir, sm) {
        var onFinished: ((Result) -> Unit)? = null
        override fun start(onFinished: (Result) -> Unit, onChunk: (ByteArray, Int) -> Unit): Boolean {
            if (!sm.tryStartRecording()) return false
            this.onFinished = onFinished
            return true
        }
        override fun awaitTeardown(timeoutMs: Long): Boolean = true
        override fun isReaderTeardownPending(): Boolean = false
        /** What the real reader reports once the state left RECORDING under it: discarded handoff. */
        fun finishDiscarded(pcm: File?) {
            sm.tryStartTranscribing() // no-op: state is IDLE
            val discarded = sm.current() != RecordingStateMachine.State.TRANSCRIBING
            onFinished!!(Result(pcmFile = if (discarded) null else pcm, bytesRecorded = pcm?.length() ?: 0L, discarded = discarded, stopReason = RecordingEngine.StopReason.USER))
        }
        /** A lying/late reader that claims a non-discarded result even after the discard. */
        fun finishNotDiscarded(pcm: File) {
            onFinished!!(Result(pcmFile = pcm, bytesRecorded = pcm.length(), discarded = false, stopReason = RecordingEngine.StopReason.USER))
        }
        fun finishMaxDuration(pcm: File) {
            onFinished!!(Result(pcmFile = pcm, bytesRecorded = pcm.length(), discarded = false, stopReason = RecordingEngine.StopReason.MAX_DURATION))
        }
        fun finish(pcm: File) {
            sm.tryStartTranscribing()
            onFinished!!(Result(pcmFile = pcm, bytesRecorded = pcm.length(), discarded = false, stopReason = RecordingEngine.StopReason.USER))
        }
    }

    @Before fun setUp() {
        app = RuntimeEnvironment.getApplication()
        shadowOf(app).grantPermissions(Manifest.permission.RECORD_AUDIO)
        RobolectricNativeSqliteWarmup.ensureLoaded()
        app.cacheDir.listFiles { f -> f.name.startsWith("rec_") }?.forEach { it.delete() } // shared across test classes
        delivered = mutableListOf()
        engines = mutableListOf()
        server = MockWebServer().apply { start() }
        runtime = DictationRuntime(app, Listener(delivered), InMemoryDictationSessionLeaseRegistry()) { cacheDir, sm ->
            Engine(cacheDir, sm).also { engines += it }
        }
    }

    @After fun tearDown() { server.close() }

    // --- helpers ---

    private fun pcm(): File = File.createTempFile("rec_", ".pcm", app.cacheDir).apply { writeBytes(ByteArray(32_000) { 1 }) }

    private fun configureCloud(dispatcher: Dispatcher, withLocalFallback: Boolean = false) {
        val base = server.url("/v1").toString().trimEnd('/')
        val entries = mutableListOf(ProviderChainEntry(ProviderKind.OPENAI, "gpt-5.4-mini", baseUrlOverride = base, transcriptionModel = "gpt-transcribe"))
        if (withLocalFallback) entries += ProviderChainEntry(ProviderKind.LOCAL, "")
        ProviderChainStore.save(app, ProviderChain(entries))
        ProviderCredentialStore.setLegacyByKind(app, ProviderKind.OPENAI, "test-key")
        server.dispatcher = dispatcher
        app.getSharedPreferences("ramblr", Context.MODE_PRIVATE).edit().putBoolean("use_local", false).apply()
        DictationModeToggle.setAllowLocalFallback(app, withLocalFallback)
        PostProcessingToggle.setEnabled(app, false)
    }

    private fun respond(f: () -> MockResponse) = object : Dispatcher() {
        override fun dispatch(request: RecordedRequest): MockResponse = f()
    }

    private fun until(timeoutMs: Long = 8_000, cond: () -> Boolean): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline && !cond()) {
            shadowOf(Looper.getMainLooper()).idle(); Thread.sleep(10)
        }
        return cond()
    }

    private fun dictate(pcm: File) { runtime.onTap(); runtime.onTap(); engines.single().finish(pcm) }

    private fun jobs() = AudioJobs.store(app).all()
    private fun recTemps() = app.cacheDir.listFiles { f -> f.name.startsWith("rec_") }!!.toList()
    private fun jobAudio() = File(app.filesDir, "audio_jobs").listFiles { f -> f.name.endsWith(".src") }.orEmpty().toList()

    private fun assertSavedOnce(pcm: File) {
        assertTrue("a job is persisted", until { jobs().size == 1 })
        assertTrue(until { runtime.currentState() == RecordingStateMachine.State.IDLE })
        assertTrue(until { !pcm.exists() })
        val job = jobs().single()
        assertEquals(JobStatus.FAILED, job.status)
        assertEquals(JobKind.RECORDED, job.kind)
        assertTrue(job.hasLocalAudio)
        assertEquals(1, jobAudio().size)
        assertTrue(AudioJobFiles.sourceFile(app.filesDir, job.id).length() > 32_000)
        assertTrue("no rec_ temp left", recTemps().isEmpty())
        assertTrue("nothing injected", delivered.isEmpty())
    }

    private fun idle() = until { runtime.currentState() == RecordingStateMachine.State.IDLE }
    private fun settle() { Thread.sleep(300); shadowOf(Looper.getMainLooper()).idle() }
    private fun assertNothingKept() {
        settle()
        assertEquals(0, server.requestCount)
        assertTrue(delivered.isEmpty())
        assertTrue(jobs().isEmpty())
        assertTrue(jobAudio().isEmpty())
        assertEquals(emptyList<File>(), recTemps())
    }
    private val okCloud get() = respond { MockResponse.Builder().body(JSONObject().put("text", "hello world").toString()).build() }

    @Test fun `discard while recording makes no request, delivers nothing and keeps no job`() {
        configureCloud(okCloud)
        runtime.onTap()
        assertEquals(RecordingStateMachine.State.RECORDING, runtime.currentState())
        runtime.discardRecording()
        assertEquals(RecordingStateMachine.State.IDLE, runtime.currentState())
        assertTrue(until { ShadowToast.getTextOfLatestToast() == "Recording discarded" })
        val p = pcm()
        engines.single().finishDiscarded(p) // real reader reports discarded=true with no PCM
        p.delete() // the real engine deletes its own temp file on a discarded handoff
        assertNothingKept()
    }

    @Test fun `reader finishing after discard with PCM but claiming not-discarded still does nothing`() {
        configureCloud(okCloud)
        runtime.onTap(); runtime.discardRecording()
        val p = pcm()
        engines.single().finishNotDiscarded(p)
        assertTrue(until { !p.exists() })
        assertTrue(idle())
        assertNothingKept()
    }

    @Test fun `stopAndTranscribe after discard is a no-op`() {
        configureCloud(okCloud)
        runtime.onTap(); runtime.discardRecording()
        runtime.stopAndTranscribe()
        assertEquals(RecordingStateMachine.State.IDLE, runtime.currentState())
        engines.single().finishDiscarded(null)
        assertNothingKept()
    }

    @Test fun `max-duration result arriving after discard is discarded`() {
        configureCloud(okCloud)
        runtime.onTap(); runtime.discardRecording()
        val p = pcm()
        engines.single().finishMaxDuration(p)
        assertTrue(until { !p.exists() })
        assertTrue(idle())
        assertNothingKept()
    }

    @Test fun `discard is ignored while transcribing and when idle`() {
        configureCloud(respond { MockResponse.Builder().body("""{"text":"late"}""").headersDelay(5, TimeUnit.SECONDS).build() })
        runtime.discardRecording() // idle: no-op
        assertEquals(RecordingStateMachine.State.IDLE, runtime.currentState())
        val p = pcm(); dictate(p)
        assertTrue(until { server.requestCount == 1 })
        runtime.discardRecording()
        assertEquals(RecordingStateMachine.State.TRANSCRIBING, runtime.currentState())
        runtime.cancelTranscription() // still the path out
        assertTrue(idle())
    }

    @Test fun `next recording after a discard transcribes normally`() {
        configureCloud(okCloud)
        runtime.onTap(); runtime.discardRecording()
        engines[0].finishDiscarded(null)
        assertTrue(idle())
        val p = pcm()
        runtime.onTap(); runtime.onTap()
        engines[1].finish(p)
        assertTrue(until { delivered.isNotEmpty() })
        assertEquals(listOf("hello world"), delivered)
        assertEquals(1, server.requestCount)
        assertTrue(jobs().isEmpty())
    }

    @Test fun `a normal tap still stops and transcribes`() {
        configureCloud(okCloud)
        val p = pcm(); dictate(p)
        assertTrue(until { delivered == listOf("hello world") })
    }
}
