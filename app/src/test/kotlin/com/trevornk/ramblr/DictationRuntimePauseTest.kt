package com.trevornk.ramblr

import android.Manifest
import android.app.Application
import android.content.Context
import android.os.Looper
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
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
import org.robolectric.shadows.ShadowAudioRecord
import org.robolectric.shadows.ShadowToast

/** #474: pause / resume / stop / discard through [DictationRuntime] and the real engine. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class DictationRuntimePauseTest {
    private lateinit var app: Application
    private lateinit var server: MockWebServer
    private val leaseRegistry = InMemoryDictationSessionLeaseRegistry()
    private val mic = PausableMic()
    private val delivered = mutableListOf<String>()
    private val events = mutableListOf<String>()
    private var runtime: DictationRuntime? = null

    private val listener = object : RuntimeListener {
        override fun onRecordingStartRequested() {}
        override fun onRecordingStartFailed() {}
        override fun onRecordingStarted() { events += "started" }
        override fun onRecordingPaused() { events += "paused" }
        override fun onRecordingResumed() { events += "resumed" }
        override fun onEnterTranscribingUi() { events += "transcribing" }
        override fun onIdleUi() { events += "idle" }
        override fun onStreamingTeardown() {}
        override fun onStreamingPartial(text: String) {}
        override fun deliverText(text: String, rawText: String?, paidFallbackGroup: CleanupStepGroup?, cleanupError: String?, feedbackDurationMs: Long) {
            delivered += text
        }
        override fun foregroundPackageName(): String? = null
    }

    @Before fun setUp() {
        app = RuntimeEnvironment.getApplication()
        shadowOf(app).grantPermissions(Manifest.permission.RECORD_AUDIO)
        RobolectricNativeSqliteWarmup.ensureLoaded()
        mic.install()
        server = MockWebServer().apply { start() }
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse =
                MockResponse.Builder().body(JSONObject().put("text", "hello world").toString()).build()
        }
        val base = server.url("/v1").toString().trimEnd('/')
        val entry = ProviderChainEntry(ProviderKind.OPENAI, "gpt-5.4-mini", baseUrlOverride = base, transcriptionModel = "gpt-transcribe", id = "test-cloud")
        ProviderChainStore.save(app, ProviderChain(listOf(entry)))
        ProviderCredentialStore.set(app, entry, "test-key")
        app.getSharedPreferences("ramblr", Context.MODE_PRIVATE).edit().putBoolean("use_local", false).apply()
        PostProcessingToggle.setEnabled(app, false)
    }

    @After fun tearDown() {
        runtime?.shutdown()
        server.close()
        ShadowAudioRecord.clearSource()
    }

    private fun create(
        hooks: TranscriberHooks = TranscriberHooks(),
        liveFactory: CloudLiveTranscriptionSessionFactory? = null,
        engineFactory: (File, RecordingStateMachine) -> RecordingEngine = { dir, sm -> mic.engine(dir, sm) },
    ): DictationRuntime = DictationRuntime(
        app, listener, leaseRegistry,
        cloudLiveFactory = { liveFactory },
        transcriberHooks = hooks,
        engineFactory = engineFactory,
    ).also { runtime = it }

    private fun leaseFree(): Boolean = leaseRegistry.runIfIdle {}

    private fun until(cond: () -> Boolean): Boolean {
        val deadline = System.currentTimeMillis() + 8_000
        while (System.currentTimeMillis() < deadline && !cond()) {
            shadowOf(Looper.getMainLooper()).idle(); Thread.sleep(5)
        }
        return cond()
    }

    private fun DictationRuntime.record(): Long {
        onTap()
        mic.awaitReads(30) // comfortably past the 300 ms minimum-duration floor
        return currentRecordingId()!!
    }

    private fun DictationRuntime.pauseAndWait(id: Long) {
        assertTrue(pauseRecording(id))
        assertTrue(until { isPaused() })
    }

    private fun <T> allocateWithoutConstructor(type: Class<T>): T {
        val field = Class.forName("sun.misc.Unsafe").getDeclaredField("theUnsafe").apply { isAccessible = true }
        val unsafe = field.get(null)
        return unsafe.javaClass.getMethod("allocateInstance", Class::class.java).invoke(unsafe, type) as T
    }

    private fun recTemps() = app.cacheDir.listFiles { f -> f.name.startsWith("rec_") }.orEmpty().toList()

    @Test fun `pause, resume and stop transcribes one recording with one id`() {
        val rt = create()
        val id = rt.record()
        rt.pauseAndWait(id)
        assertEquals(id, rt.currentRecordingId())
        assertEquals(RecordingStateMachine.State.RECORDING, rt.currentState())
        assertTrue(rt.resumeRecording(id))
        assertFalse(rt.isPaused())
        assertEquals(id, rt.currentRecordingId())
        mic.awaitReads()
        assertTrue(rt.stopRecording(id))
        assertTrue(until { delivered == listOf("hello world") })
        assertEquals(1, server.requestCount)
        assertEquals(listOf("started", "paused", "resumed", "transcribing", "idle"), events)
    }

    @Test fun `stop while paused transcribes what was recorded, from the menu or an external toggle`() {
        val rt = create()
        rt.pauseAndWait(rt.record())
        rt.onTap() // tile / accessibility button: a second toggle still means stop, never resume
        assertEquals(RecordingStateMachine.State.TRANSCRIBING, rt.currentState())
        assertFalse(rt.isPaused())
        assertTrue(until { delivered == listOf("hello world") })
        assertEquals(1, mic.recorders.size)
    }

    @Test fun `discard while paused keeps and sends nothing`() {
        val rt = create()
        val id = rt.record()
        rt.pauseAndWait(id)
        assertTrue(rt.discardRecording(id))
        assertFalse(rt.isPaused())
        assertTrue(until { recTemps().isEmpty() })
        assertEquals(0, server.requestCount)
        assertTrue(delivered.isEmpty())
        assertTrue(AudioJobs.store(app).all().isEmpty())
    }

    @Test fun `discard holds lease until reader onFinished handoff completes`() {
        val handOffReached = CountDownLatch(1)
        val releaseHandOff = CountDownLatch(1)
        val gateFirst = AtomicBoolean(true)
        val rt = create(
            engineFactory = { dir, sm ->
                val gate: (() -> Unit)? = if (gateFirst.compareAndSet(true, false)) {
                    {
                        handOffReached.countDown()
                        releaseHandOff.await(5, TimeUnit.SECONDS)
                    }
                } else null
                mic.engine(dir, sm, onBeforeFinished = gate)
            },
        )
        try {
            val first = rt.record()
            rt.pauseAndWait(first)
            assertTrue(rt.discardRecording(first))
            assertTrue(handOffReached.await(5, TimeUnit.SECONDS))
            assertTrue(until { recTemps().isEmpty() })
            assertFalse(leaseFree())

            rt.onTap()
            assertNull(rt.currentRecordingId())
            assertTrue(until { ShadowToast.getTextOfLatestToast() == DictationRuntime.BUSY_MESSAGE })

            releaseHandOff.countDown()
            assertTrue(until { leaseFree() })
            val next = rt.record()
            assertTrue(next != first)
        } finally {
            releaseHandOff.countDown()
        }
    }

    @Test fun `stale and repeated actions are no-ops`() {
        val rt = create()
        val old = rt.record()
        assertFalse(rt.resumeRecording(old)) // not paused
        assertTrue(rt.pauseRecording(old))
        assertFalse(rt.pauseRecording(old)) // double tap while pausing
        assertTrue(until { rt.isPaused() })
        assertFalse(rt.pauseRecording(old))
        assertTrue(rt.discardRecording(old))
        assertFalse(rt.resumeRecording(old))
        assertTrue(until { recTemps().isEmpty() && leaseFree() })
        val next = rt.record()
        rt.pauseAndWait(next)
        assertFalse(rt.resumeRecording(old))
        assertFalse(rt.pauseRecording(old))
        assertFalse(rt.discardRecording(old))
        assertFalse(rt.stopRecording(old))
        assertTrue(rt.isPaused())
        assertEquals(next, rt.currentRecordingId())
    }

    @Test fun `a pause that loses the race with stop never shows paused`() {
        val rt = create()
        val id = rt.record()
        assertTrue(rt.pauseRecording(id))
        assertTrue(rt.stopRecording(id))
        assertTrue(until { delivered == listOf("hello world") })
        assertFalse("paused" in events)
    }

    @Test fun `a resume that cannot get the mic says so and the audio can still be transcribed`() {
        val rt = create()
        val id = rt.record()
        rt.pauseAndWait(id)
        mic.failOpen = true
        assertFalse(rt.resumeRecording(id))
        assertTrue(rt.isPaused())
        assertFalse("resumed" in events)
        assertTrue(until { ShadowToast.getTextOfLatestToast() == app.getString(R.string.recording_resume_failed) })
        assertTrue(rt.stopRecording(id))
        assertTrue(until { delivered == listOf("hello world") })
    }

    @Test fun `service teardown while paused releases everything and sends nothing`() {
        val rt = create()
        val id = rt.record()
        rt.pauseAndWait(id)
        rt.shutdown()
        assertFalse(rt.isPaused())
        assertFalse(rt.resumeRecording(id))
        assertTrue(until { recTemps().isEmpty() })
        assertEquals(0, server.requestCount)
    }

    @Test fun `cloud-live recordings cannot be paused`() {
        val session = object : CloudLiveTranscriptionSession {
            override fun connect() {}
            override fun startActivity() = true
            override fun sendPcm(buffer: ByteArray, length: Int) = true
            override fun endActivity() = true
            override fun cancel() {}
            override fun close() {}
        }
        val rt = create(liveFactory = { session })
        val id = rt.record()
        assertFalse(rt.canPause())
        assertFalse(rt.pauseRecording(id))
        mic.awaitReads()
        assertFalse(rt.isPaused())
    }

    @Test fun `streaming-preview recordings cannot be paused`() {
        val dir = ModelDownloader.modelDir(app, STREAMING_MODEL).apply { mkdirs() }
        ModelDownloader.completeMarker(dir).writeText("")
        app.getSharedPreferences("ramblr", Context.MODE_PRIVATE).edit()
            .putBoolean("streaming_preview_enabled", true).commit()
        val rt = create(
            hooks = TranscriberHooks(
                createStreaming = { _, _ -> allocateWithoutConstructor(StreamingTranscriber::class.java) },
                releaseStreaming = {},
                beginStreamingSession = {},
                acceptStreamingChunk = { _, _, _ -> null },
                endStreamingSession = {},
            ),
        )
        rt.initStreamingModel()
        val id = rt.record()
        assertFalse(rt.canPause())
        assertFalse(rt.pauseRecording(id))
    }

    @Test fun `silence auto-stop gets a fresh window on resume and is not fed while paused`() {
        val dir = ModelDownloader.modelDir(app, SILERO_VAD_MODEL).apply { mkdirs() }
        ModelDownloader.completeMarker(dir).writeText("")
        File(dir, SILERO_VAD_MODEL.fileName!!).writeText("fake-vad")
        SilenceAutoStopToggle.setEnabled(app, true)
        val chunks = AtomicInteger(0)
        val resumes = AtomicInteger(0)
        var fire: () -> Unit = {}
        val rt = create(
            hooks = TranscriberHooks(createSilenceAutoStop = { _, _, onExceeded ->
                fire = onExceeded
                object : SilenceAutoStopHandle {
                    override fun onChunk(buf: ByteArray, len: Int) { chunks.incrementAndGet() }
                    override fun release() {}
                    override fun onResume() { resumes.incrementAndGet() }
                }
            }),
        )
        val id = rt.record()
        rt.pauseAndWait(id)
        val fed = chunks.get()
        fire() // a stale trigger must not end a paused recording
        shadowOf(Looper.getMainLooper()).idle()
        Thread.sleep(100)
        assertTrue(rt.isPaused())
        assertEquals(fed, chunks.get())
        assertTrue(rt.resumeRecording(id))
        assertEquals(1, resumes.get())
    }
}
