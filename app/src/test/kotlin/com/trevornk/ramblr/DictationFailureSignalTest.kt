package com.trevornk.ramblr

import android.Manifest
import android.app.Application
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import java.io.File
import java.time.Duration
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
class DictationFailureSignalTest {
    private lateinit var app: Application
    private lateinit var delivered: MutableList<String>
    private lateinit var engines: MutableList<Engine>
    private lateinit var runtime: DictationRuntime
    private lateinit var server: MockWebServer
    private lateinit var listener: Listener
    private val events = mutableListOf<String>()

    private class Listener(val delivered: MutableList<String>, val events: MutableList<String>) : RuntimeListener {
        var showsInline = false
        val inline = mutableListOf<String>()
        override fun showFailureMessage(message: String): Boolean = showsInline.also { if (it) inline += message }
        override fun onRecordingStartRequested() {}
        override fun onRecordingStartFailed() {}
        override fun onRecordingStarted() { events += "recording" }
        override fun onEnterTranscribingUi() {}
        override fun onIdleUi() { events += "idle" }
        override fun onDictationFailed(failure: DictationFailure) { events += "failed:${failure.reason}:${failure.saved}" }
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
        listener = Listener(delivered, events)
        runtime = DictationRuntime(app, listener, InMemoryDictationSessionLeaseRegistry()) { cacheDir, sm ->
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

    private fun failures() = events.filter { it.startsWith("failed:") }

    private fun failWith(response: MockResponse.Builder.() -> MockResponse.Builder): String {
        configureCloud(respond { MockResponse.Builder().response().build() })
        val pcm = pcm(); dictate(pcm)
        assertTrue(until { failures().isNotEmpty() })
        Thread.sleep(200); shadowOf(Looper.getMainLooper()).idle()
        assertEquals("exactly one terminal signal", 1, failures().size)
        return failures().single()
    }

    @Test fun `insufficient_quota 429 signals QUOTA_EXHAUSTED saved, after idle`() {
        val body = """{"error":{"message":"You exceeded your current quota, secret-echo-123","type":"insufficient_quota","code":"insufficient_quota"}}"""
        assertEquals("failed:QUOTA_EXHAUSTED:true", failWith { code(429).body(body) })
        assertTrue("idle precedes the failure overlay", events.indexOf("idle") < events.indexOfFirst { it.startsWith("failed:") })
        val job = jobs().single()
        assertEquals(FailureReason.QUOTA_EXHAUSTED, job.failureReason)
        assertEquals(JobFailure.TRANSCRIPTION_FAILED, job.failure)
        assertTrue(until { ShadowToast.getTextOfLatestToast() == FinishedDictation.statusFor(true, FailureReason.QUOTA_EXHAUSTED) })
    }

    @Test fun `plain 429 signals RATE_LIMITED`() {
        assertEquals("failed:RATE_LIMITED:true", failWith { code(429).body("{}") })
    }

    @Test fun `401 signals AUTH`() {
        assertEquals("failed:AUTH:true", failWith { code(401).body("""{"error":{"message":"bad key sk-LEAK","code":"invalid_api_key"}}""") })
    }

    @Test fun `500 signals SERVER_ERROR and the reason survives a failing on-device floor`() {
        configureCloud(respond { MockResponse.Builder().code(500).body("{}").build() }, withLocalFallback = true)
        val pcm = pcm(); dictate(pcm)
        assertTrue(until { failures().isNotEmpty() })
        Thread.sleep(200); shadowOf(Looper.getMainLooper()).idle()
        assertEquals(listOf("failed:SERVER_ERROR:true"), failures())
        assertEquals(FailureReason.SERVER_ERROR, jobs().single().failureReason)
    }

    @Test fun `unreachable provider signals OFFLINE`() {
        configureCloud(respond { MockResponse.Builder().build() })
        server.close()
        val pcm = pcm(); dictate(pcm)
        assertTrue(until { failures().isNotEmpty() })
        assertEquals(listOf("failed:OFFLINE:true"), failures())
    }

    @Test fun `unclassifiable error signals UNKNOWN with the unchanged saved wording`() {
        assertEquals("failed:UNKNOWN:true", failWith { code(400).body("{}") })
        assertTrue(until { ShadowToast.getTextOfLatestToast() == FinishedDictation.SAVED_STATUS })
    }

    @Test fun `no raw provider text reaches the toast, the job or the notification`() {
        val body = """{"error":{"message":"SECRET-PROVIDER-TEXT sk-abc echo of user words","type":"insufficient_quota"}}"""
        failWith { code(429).body(body) }
        val job = jobs().single()
        val shown = listOf(
            ShadowToast.getTextOfLatestToast(),
            job.toString(),
            AudioJobNotifications.failureLabel(app, job.failure, job.failureReason),
            File(app.filesDir, "audio_jobs.jsonl").takeIf { it.exists() }?.readText().orEmpty(),
        )
        shown.forEach {
            assertFalse(it, it.contains("SECRET-PROVIDER-TEXT") || it.contains("sk-abc") || it.contains("echo of user"))
        }
        assertFalse(job.displayName.contains("audio_jobs"))
    }

    @Test fun `explicit cancel emits no failure signal`() {
        configureCloud(respond { MockResponse.Builder().body("""{"text":"late"}""").headersDelay(5, TimeUnit.SECONDS).build() })
        val pcm = pcm(); dictate(pcm)
        assertTrue(until { server.requestCount == 1 })
        runtime.cancelTranscription()
        assertTrue(until { !pcm.exists() })
        Thread.sleep(300); shadowOf(Looper.getMainLooper()).idle()
        assertTrue(failures().isEmpty())
    }

    @Test fun `success emits no failure signal`() {
        configureCloud(respond { MockResponse.Builder().body(JSONObject().put("text", "hello").toString()).build() })
        val pcm = pcm(); dictate(pcm)
        assertTrue(until { delivered.isNotEmpty() })
        Thread.sleep(200); shadowOf(Looper.getMainLooper()).idle()
        assertTrue(failures().isEmpty())
    }

    @Test fun `a failed first candidate that falls back to a successful second emits nothing`() {
        val base = server.url("/v1").toString().trimEnd('/')
        val first = ProviderChainEntry(ProviderKind.OPENAI, "gpt-5.4-mini", baseUrlOverride = base, transcriptionModel = "gpt-transcribe", id = "test-cloud-1")
        val second = ProviderChainEntry(ProviderKind.OPENAI, "gpt-5.4-mini", baseUrlOverride = base, transcriptionModel = "gpt-transcribe", id = "test-cloud-2")
        ProviderChainStore.save(app, ProviderChain(listOf(first, second)))
        ProviderCredentialStore.set(app, first, "test-key")
        ProviderCredentialStore.set(app, second, "test-key")
        app.getSharedPreferences("ramblr", Context.MODE_PRIVATE).edit().putBoolean("use_local", false).apply()
        PostProcessingToggle.setEnabled(app, false)
        val n = java.util.concurrent.atomic.AtomicInteger()
        server.dispatcher = respond {
            if (n.getAndIncrement() == 0) MockResponse.Builder().code(500).body("{}").build()
            else MockResponse.Builder().body(JSONObject().put("text", "second try").toString()).build()
        }
        val pcm = pcm(); dictate(pcm)
        assertTrue(until { delivered.isNotEmpty() || failures().isNotEmpty() })
        Thread.sleep(200); shadowOf(Looper.getMainLooper()).idle()
        assertEquals(listOf("second try"), delivered)
        assertTrue(failures().isEmpty())
        assertTrue(jobs().isEmpty())
    }

    @Test fun `watchdog timeout emits exactly one TIMEOUT for the current session, late callback adds none`() {
        configureCloud(respond { MockResponse.Builder().body("""{"text":"late"}""").headersDelay(30, TimeUnit.SECONDS).build() })
        val pcm = pcm(); dictate(pcm)
        assertTrue(until { server.requestCount == 1 })
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(400_001))
        assertTrue(until { failures().isNotEmpty() })
        Thread.sleep(500); shadowOf(Looper.getMainLooper()).idle()
        assertEquals(listOf("failed:TIMEOUT:true"), failures())
        val job = jobs().single()
        assertEquals(JobFailure.TIMED_OUT, job.failure)
        assertEquals(FailureReason.TIMEOUT, job.failureReason)
        assertTrue("idle precedes the overlay", events.indexOf("idle") < events.indexOfFirst { it.startsWith("failed:") })
    }

    @Test fun `watchdog timeout is not signalled if a new recording already started`() {
        configureCloud(respond { MockResponse.Builder().body("""{"text":"late"}""").headersDelay(30, TimeUnit.SECONDS).build() })
        val pcm = pcm(); dictate(pcm)
        assertTrue(until { server.requestCount == 1 })
        // Deterministic ordering: the watchdog (armed at now+400_000) is already queued, so a task
        // queued for the same virtual instant runs right after it on the main looper. The retention
        // thread's delivery is posted only once the watchdog has run, i.e. strictly behind this
        // task (same `when`, later insertion). The new recording therefore always starts before the
        // stale session's emission can be delivered, however slow the runner is.
        val tappedAfterWatchdog = java.util.concurrent.atomic.AtomicBoolean(false)
        Handler(Looper.getMainLooper()).postAtTime(
            {
                assertEquals(RecordingStateMachine.State.IDLE, runtime.currentState())
                runtime.onTap()
                tappedAfterWatchdog.set(true)
            },
            SystemClock.uptimeMillis() + 400_000,
        )
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(400_001))
        assertTrue("new recording started right after the watchdog reset", tappedAfterWatchdog.get())
        assertEquals(RecordingStateMachine.State.RECORDING, runtime.currentState())
        Thread.sleep(500); shadowOf(Looper.getMainLooper()).idle()
        assertTrue("stale session emitted nothing", failures().isEmpty())
        assertEquals(RecordingStateMachine.State.RECORDING, runtime.currentState())
        assertEquals("recording", events.last())
    }

    @Test fun `no provider configured emits one NO_PROVIDER signal and a saved status`() {
        ProviderChainStore.save(app, ProviderChain(emptyList()))
        app.getSharedPreferences("ramblr", Context.MODE_PRIVATE).edit().putBoolean("use_local", false).apply()
        DictationModeToggle.setAllowLocalFallback(app, false)
        PostProcessingToggle.setEnabled(app, false)
        val pcm = pcm(); dictate(pcm)
        assertTrue(until { failures().isNotEmpty() })
        Thread.sleep(200); shadowOf(Looper.getMainLooper()).idle()
        assertEquals(listOf("failed:NO_PROVIDER:true"), failures())
        assertEquals(FailureReason.NO_PROVIDER, jobs().single().failureReason)
        assertEquals(JobFailure.NO_PROVIDER, jobs().single().failure)
        assertTrue(until { ShadowToast.getTextOfLatestToast() == FinishedDictation.statusFor(true, FailureReason.NO_PROVIDER) })
    }

    @Test fun `credential-less chain entry also ends as one NO_PROVIDER signal`() {
        val base = server.url("/v1").toString().trimEnd('/')
        ProviderChainStore.save(app, ProviderChain(listOf(ProviderChainEntry(ProviderKind.OPENAI, "m", baseUrlOverride = base, transcriptionModel = "gpt-transcribe"))))
        ProviderCredentialStore.setLegacyByKind(app, ProviderKind.OPENAI, "")
        app.getSharedPreferences("ramblr", Context.MODE_PRIVATE).edit().putBoolean("use_local", false).apply()
        DictationModeToggle.setAllowLocalFallback(app, false)
        PostProcessingToggle.setEnabled(app, false)
        val pcm = pcm(); dictate(pcm)
        assertTrue(until { failures().isNotEmpty() })
        Thread.sleep(200); shadowOf(Looper.getMainLooper()).idle()
        assertEquals(listOf("failed:NO_PROVIDER:true"), failures())
        assertEquals(0, server.requestCount)
    }

    @Test fun `a reason the host shows inline is not also toasted`() {
        listener.showsInline = true
        failWith { code(401).body("{}") }
        assertEquals(listOf(FinishedDictation.statusFor(true, FailureReason.AUTH)), listener.inline)
        assertEquals(0, ShadowToast.shownToastCount())
    }

    @Test fun `a reason the host cannot show is toasted exactly once`() {
        failWith { code(401).body("{}") }
        assertEquals(1, ShadowToast.shownToastCount())
    }

    @Test fun `watchdog timeout shown inline is not also toasted`() {
        listener.showsInline = true
        configureCloud(respond { MockResponse.Builder().body("""{"text":"late"}""").headersDelay(30, TimeUnit.SECONDS).build() })
        dictate(pcm())
        assertTrue(until { server.requestCount == 1 })
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(400_001))
        assertTrue(until { listener.inline.isNotEmpty() })
        Thread.sleep(300); shadowOf(Looper.getMainLooper()).idle()
        assertEquals(listOf(FinishedDictation.statusFor(true, FailureReason.TIMEOUT)), listener.inline)
        assertEquals(0, ShadowToast.shownToastCount())
    }

    @Test fun `retry from Audio files is unchanged by the reason`() {
        failWith { code(429).body("""{"error":{"type":"insufficient_quota"}}""") }
        val job = jobs().single()
        assertTrue(AudioJobMachine.canRetry(job))
        val retried = AudioJobMachine.apply(job, JobEvent.Retry)
        assertEquals(JobStatus.QUEUED, retried.status)
        assertEquals(null, retried.failureReason)
        assertTrue(AudioJobFiles.sourceFile(app.filesDir, job.id).exists())
    }
}
