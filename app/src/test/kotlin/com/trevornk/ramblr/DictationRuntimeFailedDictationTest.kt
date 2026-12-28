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
 * #408 regression coverage THROUGH [DictationRuntime]: a finished recording whose transcription
 * ends in an error is kept as exactly one retryable FAILED job; an explicit cancel and a success
 * leave nothing behind. Same fake-engine + MockWebServer setup as [DictationRuntimeTest].
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class DictationRuntimeFailedDictationTest {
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
        fun finish(pcm: File) {
            sm.tryStartTranscribing()
            onFinished!!(Result(pcmFile = pcm, bytesRecorded = pcm.length(), discarded = false, stopReason = RecordingEngine.StopReason.USER))
        }
    }

    @Before fun setUp() {
        app = RuntimeEnvironment.getApplication()
        shadowOf(app).grantPermissions(Manifest.permission.RECORD_AUDIO)
        RobolectricNativeSqliteWarmup.ensureLoaded()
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

    // --- 1 + 7: provider unreachable, then restart ---

    @Test fun `cloud-only provider unreachable saves one retryable job and a saved status`() {
        configureCloud(respond { MockResponse.Builder().build() })
        server.close() // connection refused
        val pcm = pcm()
        dictate(pcm)

        assertSavedOnce(pcm)
        assertTrue(until { ShadowToast.getTextOfLatestToast() == FinishedDictation.statusFor(true, FailureReason.OFFLINE) })

        // 7: the job the runtime wrote survives a "restart" and Try again is legal.
        val restarted = AudioJobStore(File(app.filesDir, "audio_jobs.jsonl"))
        val job = restarted.all().single()
        assertEquals(JobStatus.FAILED, job.status)
        assertTrue(AudioJobMachine.canRetry(job))
        assertEquals(JobStatus.QUEUED, AudioJobMachine.apply(job, JobEvent.Retry).status)
    }

    // --- 2: provider errors ---

    @Test fun `HTTP 500 saves one job`() {
        configureCloud(respond { MockResponse.Builder().code(500).body("{}").build() })
        val pcm = pcm(); dictate(pcm)
        assertSavedOnce(pcm)
        assertTrue(until { ShadowToast.getTextOfLatestToast() == FinishedDictation.statusFor(true, FailureReason.SERVER_ERROR) })
    }

    @Test fun `HTTP 429 saves one job`() {
        configureCloud(respond { MockResponse.Builder().code(429).body("{}").build() })
        val pcm = pcm(); dictate(pcm)
        assertSavedOnce(pcm)
    }

    // --- 3: exhausted chain with on-device fallback that can't run ---

    @Test fun `exhausted chain with unavailable on-device fallback saves one job`() {
        configureCloud(respond { MockResponse.Builder().code(500).body("{}").build() }, withLocalFallback = true)
        val pcm = pcm(); dictate(pcm)
        assertSavedOnce(pcm)
        assertTrue(server.requestCount >= 1)
    }

    // --- 4: explicit cancel during an in-flight request ---

    @Test fun `cancel during an in-flight request discards the audio and creates no job`() {
        configureCloud(respond { MockResponse.Builder().body("""{"text":"late"}""").headersDelay(5, TimeUnit.SECONDS).build() })
        val pcm = pcm(); dictate(pcm)
        assertTrue("request reached the server", until { server.requestCount == 1 })

        runtime.cancelTranscription()

        assertTrue(until { !pcm.exists() })
        assertTrue(until { runtime.currentState() == RecordingStateMachine.State.IDLE })
        Thread.sleep(300); shadowOf(Looper.getMainLooper()).idle()
        assertTrue(jobs().isEmpty())
        assertTrue(jobAudio().isEmpty())
        assertTrue(recTemps().isEmpty())
        assertTrue(delivered.isEmpty())
    }

    // --- 5: success ---

    @Test fun `success injects the transcript and leaves no job or residue`() {
        configureCloud(respond { MockResponse.Builder().body(JSONObject().put("text", "hello world").toString()).build() })
        val pcm = pcm(); dictate(pcm)
        assertTrue(until { delivered.isNotEmpty() })
        assertTrue(until { runtime.currentState() == RecordingStateMachine.State.IDLE })
        assertEquals(listOf("hello world"), delivered)
        assertTrue(until { !pcm.exists() })
        assertTrue(jobs().isEmpty())
        assertTrue(jobAudio().isEmpty())
        assertTrue(recTemps().isEmpty())
    }

    // --- 6: watchdog, then the cancelled call's failure callback ---

    @Test fun `watchdog timeout then the cancelled call's callback saves exactly one TIMED_OUT job`() {
        configureCloud(respond { MockResponse.Builder().body("""{"text":"late"}""").headersDelay(30, TimeUnit.SECONDS).build() })
        val pcm = pcm(); dictate(pcm)
        assertTrue("request reached the server", until { server.requestCount == 1 })
        assertTrue("watchdog must not have deleted the audio yet", pcm.exists())

        // Fire the 400 s watchdog on the paused main looper (virtual time).
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(400_001))

        assertTrue(until { jobs().size == 1 })
        assertTrue(until { !pcm.exists() })
        Thread.sleep(300); shadowOf(Looper.getMainLooper()).idle()
        val job = jobs().single()
        assertEquals(JobFailure.TIMED_OUT, job.failure)
        assertEquals(JobStatus.FAILED, job.status)
        assertEquals(1, jobAudio().size)
        assertTrue(recTemps().isEmpty())
        assertTrue(delivered.isEmpty())
    }
}
