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
    private lateinit var listener: Listener
    private lateinit var server: MockWebServer

    private class Listener(val delivered: MutableList<String>) : RuntimeListener {
        val failures = mutableListOf<DictationFailure>()
        override fun onDictationFailed(failure: DictationFailure) { failures += failure }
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
        /** The real reader self-claims RECORDING -> TRANSCRIBING at the duration cap, then reports. */
        fun finishMaxDurationSelfClaimed(pcm: File) {
            sm.tryStartTranscribing()
            finishMaxDuration(pcm)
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
        listener = Listener(delivered)
        runtime = DictationRuntime(app, listener,InMemoryDictationSessionLeaseRegistry()) { cacheDir, sm ->
            Engine(cacheDir, sm).also { engines += it }
        }
    }

    @After fun tearDown() { server.close() }

    // --- helpers ---

    private fun pcm(): File = File.createTempFile("rec_", ".pcm", app.cacheDir).apply { writeBytes(ByteArray(32_000) { 1 }) }

    private fun configureCloud(dispatcher: Dispatcher, withLocalFallback: Boolean = false) {
        val base = server.url("/v1").toString().trimEnd('/')
        val cloud = ProviderChainEntry(ProviderKind.OPENAI, "gpt-5.4-mini", baseUrlOverride = base, transcriptionModel = "gpt-transcribe", id = "test-cloud")
        val entries = mutableListOf(cloud)
        if (withLocalFallback) entries += ProviderChainEntry(ProviderKind.LOCAL, "")
        ProviderChainStore.save(app, ProviderChain(entries))
        ProviderCredentialStore.set(app, cloud, "test-key")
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

    @Test fun `discarding a recording is a cancel and never reports a dictation failure (#414)`() {
        configureCloud(okCloud)
        runtime.onTap()
        runtime.discardRecording()
        val p = pcm()
        engines.single().finishDiscarded(p)
        p.delete()
        assertTrue(listener.failures.isEmpty())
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

    // ---- recording menu identity fencing (#415 follow-up) ----

    @Test fun `recording id exists only while RECORDING and differs per recording`() {
        configureCloud(okCloud)
        assertEquals(null, runtime.currentRecordingId())
        runtime.onTap()
        val first = runtime.currentRecordingId()!!
        runtime.discardRecording(first)
        assertEquals(null, runtime.currentRecordingId())
        engines[0].finishDiscarded(null)
        assertTrue(idle())
        runtime.onTap()
        assertTrue(runtime.currentRecordingId()!! != first)
    }

    @Test fun `discard bound to the recording acts, leaves nothing, and the next recording is clean`() {
        configureCloud(okCloud)
        runtime.onTap()
        val id = runtime.currentRecordingId()!!
        assertTrue(runtime.discardRecording(id))
        engines[0].finishDiscarded(null)
        assertNothingKept()
        assertTrue(idle())
        val p = pcm()
        runtime.onTap(); runtime.onTap()
        engines[1].finish(p)
        assertTrue(until { delivered == listOf("hello world") })
        assertEquals(1, server.requestCount)
        assertTrue(jobs().isEmpty())
    }

    @Test fun `stale menu identity cannot discard or stop a later recording`() {
        configureCloud(okCloud)
        runtime.onTap()
        val stale = runtime.currentRecordingId()!!
        runtime.discardRecording(stale)
        engines[0].finishDiscarded(null)
        assertTrue(idle())
        runtime.onTap() // a later recording
        val later = runtime.currentRecordingId()!!
        assertTrue(later != stale)
        assertEquals(false, runtime.discardRecording(stale))
        assertEquals(false, runtime.stopRecording(stale))
        assertEquals(RecordingStateMachine.State.RECORDING, runtime.currentState())
        assertEquals(later, runtime.currentRecordingId())
        runtime.onTap() // still records and stops normally afterwards
        engines[1].finish(pcm())
        assertTrue(until { delivered == listOf("hello world") })
    }

    @Test fun `stop via the menu is the tap stop path`() {
        configureCloud(okCloud)
        runtime.onTap()
        val id = runtime.currentRecordingId()!!
        assertTrue(runtime.stopRecording(id))
        assertEquals(RecordingStateMachine.State.TRANSCRIBING, runtime.currentState())
        engines.single().finish(pcm())
        assertTrue(until { delivered == listOf("hello world") })
        assertEquals(1, server.requestCount)
    }

    @Test fun `menu actions are no-ops once the recording auto-stopped and its transcription proceeds`() {
        configureCloud(okCloud)
        runtime.onTap()
        val id = runtime.currentRecordingId()!!
        engines.single().finishMaxDurationSelfClaimed(pcm()) // max-duration auto-stop while the menu is open
        assertTrue(until { runtime.currentState() != RecordingStateMachine.State.RECORDING })
        assertEquals(false, runtime.discardRecording(id))
        assertEquals(false, runtime.stopRecording(id))
        assertTrue(until { delivered == listOf("hello world") })
        assertEquals(1, server.requestCount)
        assertTrue(jobs().isEmpty())
    }

    @Test fun `a normal tap still stops and transcribes`() {
        configureCloud(okCloud)
        val p = pcm(); dictate(p)
        assertTrue(until { delivered == listOf("hello world") })
    }
}
