package com.trevornk.ramblr

import android.Manifest
import android.app.Application
import android.content.Context
import android.os.Looper
import java.io.File
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import org.json.JSONObject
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

/**
 * End-to-end Robolectric tests for [DictationRuntime] with bench-only incremental completed-segment
 * transcription:
 *  - Never publishes speculative text while recording
 *  - Commits reconciled multi-segment result matching 1.1.1 post-stop reference
 *  - Falls back cleanly to untouched 1.1.1 post-stop path on queue overflow, speculative decode
 *    failure, byte mismatch, and mid-recording model swap
 *  - Aborts and closes VAD cleanly on cancel/discard and below-floor short recordings
 *  - Stays dormant when opt-in is off or route is ineligible
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class DictationRuntimeIncrementalLocalTest {

    private lateinit var app: Application
    private lateinit var listener: CapturingListener
    private lateinit var leaseRegistry: InMemoryDictationSessionLeaseRegistry
    private var lastEngine: ScriptedRecordingEngine? = null

    private class CapturingListener : RuntimeListener {
        val delivered = Collections.synchronizedList(mutableListOf<String>())
        val partials = Collections.synchronizedList(mutableListOf<String>())
        val cloudInterims = Collections.synchronizedList(mutableListOf<String>())

        override fun onRecordingStartRequested() {}
        override fun onRecordingStartFailed() {}
        override fun onRecordingStarted() {}
        override fun onEnterTranscribingUi() {}
        override fun onIdleUi() {}
        override fun onStreamingTeardown() {}
        override fun onStreamingPartial(text: String) { partials += text }
        override fun onCloudLiveInterim(text: String) { cloudInterims += text }
        override fun deliverText(
            text: String,
            rawText: String?,
            paidFallbackGroup: CleanupStepGroup?,
            cleanupError: String?,
            feedbackDurationMs: Long,
        ) {
            delivered += text
        }
        override fun foregroundPackageName(): String? = null
        override fun deliveryRoute(): DeliveryRoute = DeliveryRoute.IME
    }

    private class ScriptedRecordingEngine(
        cacheDir: File,
        private val stateMachine: RecordingStateMachine,
    ) : RecordingEngine(cacheDir, stateMachine) {
        var onFinished: ((Result) -> Unit)? = null
        var onChunk: ((ByteArray, Int) -> Unit)? = null

        override fun start(onFinished: (Result) -> Unit, onChunk: (ByteArray, Int) -> Unit): Boolean {
            if (!stateMachine.tryStartRecording()) return false
            this.onFinished = onFinished
            this.onChunk = onChunk
            return true
        }

        override fun awaitTeardown(timeoutMs: Long): Boolean = true
        override fun isReaderTeardownPending(): Boolean = false

        fun finishWith(
            pcmFile: File?,
            bytesRecorded: Long = pcmFile?.length() ?: 0L,
            stopReason: StopReason = StopReason.USER,
            captureStats: CaptureStats? = null,
        ) {
            stateMachine.tryStartTranscribing()
            val discarded = RecorderHandoff.discarded(superseded = false, stateAfterClaim = stateMachine.current())
            onFinished!!(
                Result(
                    pcmFile = if (!discarded) pcmFile else null,
                    bytesRecorded = bytesRecorded,
                    discarded = discarded,
                    stopReason = stopReason,
                    captureStats = captureStats,
                ),
            )
        }
    }

    private class ScriptedVad(
        private val segmentsByWindow: Map<Int, Pair<Int, Int>>,
        private val flushSpec: Pair<Int, Int>? = null,
        private val onWindowAccepted: (Int) -> Unit = {},
    ) : ClosableVadHandle {
        private val allSamples = mutableListOf<Float>()
        private val queue = ArrayDeque<VadSegment>()
        private var windowsFed = 0
        val closeCount = AtomicInteger(0)

        override fun acceptWaveform(samples: FloatArray) {
            for (s in samples) allSamples += s
            val idx = windowsFed++
            segmentsByWindow[idx]?.let { (start, len) -> queue.addLast(slice(start, len)) }
            onWindowAccepted(idx)
        }

        override fun isEmpty(): Boolean = queue.isEmpty()
        override fun front(): VadSegment = queue.first()
        override fun pop() { queue.removeFirst() }
        override fun flush() { flushSpec?.let { (start, len) -> queue.addLast(slice(start, len)) } }
        override fun close() { closeCount.incrementAndGet() }

        private fun slice(start: Int, len: Int): VadSegment {
            val end = minOf(start + len, allSamples.size)
            val arr = FloatArray((end - start).coerceAtLeast(0)) { i -> allSamples[start + i] }
            return VadSegment(start, arr)
        }
    }

    @Suppress("UNCHECKED_CAST")
    private fun fakeLocalTranscriber(): LocalTranscriber {
        val field = Class.forName("sun.misc.Unsafe").getDeclaredField("theUnsafe").apply { isAccessible = true }
        val unsafe = field.get(null)
        return unsafe.javaClass.getMethod("allocateInstance", Class::class.java)
            .invoke(unsafe, LocalTranscriber::class.java) as LocalTranscriber
    }

    private fun installFakeVadFile() {
        val vadDir = ModelDownloader.modelDir(app, SILERO_VAD_MODEL).apply { mkdirs() }
        ModelDownloader.completeMarker(vadDir).writeText("ok")
        File(vadDir, SILERO_VAD_MODEL.fileName!!).writeBytes(byteArrayOf(1, 2, 3, 4))
    }

    private fun makePcm(samples: Int): Pair<File, ByteArray> {
        val bytes = ByteArray(samples * 2)
        for (i in 0 until samples) {
            val v = ((i % 60) - 30) * 10
            bytes[i * 2] = (v and 0xFF).toByte()
            bytes[i * 2 + 1] = ((v shr 8) and 0xFF).toByte()
        }
        val file = File.createTempFile("rt_inc_", ".pcm", app.cacheDir).apply { writeBytes(bytes) }
        return file to bytes
    }

    private fun idleMain() = shadowOf(Looper.getMainLooper()).idle()

    private fun awaitIdle(runtime: DictationRuntime) {
        val deadline = System.currentTimeMillis() + 5_000
        while (System.currentTimeMillis() < deadline && runtime.currentState() != RecordingStateMachine.State.IDLE) {
            idleMain()
            Thread.sleep(10)
        }
        idleMain()
        assertEquals(RecordingStateMachine.State.IDLE, runtime.currentState())
    }

    private fun awaitBenchmarkLocalBenchLine(): JSONObject {
        val logFile = BenchmarkLogger.logFile(app)
        val deadline = System.currentTimeMillis() + 5_000
        while (System.currentTimeMillis() < deadline) {
            if (logFile.exists()) {
                val match = logFile.readLines()
                    .filter { it.isNotBlank() }
                    .map { JSONObject(it) }
                    .lastOrNull { it.has("localBench") }
                if (match != null) return match
            }
            Thread.sleep(10)
        }
        throw AssertionError("Timed out waiting for localBench JSONL line in ${logFile.absolutePath}")
    }

    @Before
    fun setUp() {
        app = RuntimeEnvironment.getApplication()
        shadowOf(app).grantPermissions(Manifest.permission.RECORD_AUDIO)
        RobolectricNativeSqliteWarmup.ensureLoaded()
        BenchmarkLogger.logFile(app).delete()
        app.getSharedPreferences("ramblr", Context.MODE_PRIVATE).edit()
            .putBoolean("use_local", true)
            .putString("model_name", "sherpa-onnx-nemo-parakeet-tdt-0.6b-v3-int8")
            .putBoolean("post_processing_enabled", false)
            .commit()
        installFakeVadFile()
        listener = CapturingListener()
        leaseRegistry = InMemoryDictationSessionLeaseRegistry()
    }

    @Test
    fun `incremental commit never publishes speculative text before stop and logs bench metrics`() {
        val transcriber = fakeLocalTranscriber()
        val preStopAccounted = CountDownLatch(1)
        val vadInstances = Collections.synchronizedList(mutableListOf<ScriptedVad>())

        val hooks = TranscriberHooks(
            createLocal = { _, _ -> transcriber },
            releaseLocal = {},
            decodeLocal = { _, samples, _ ->
                if (samples.size < 16_000) {
                    "first part"
                } else {
                    "second part"
                }
            },
            isParakeetLocal = { true },
            createVad = {
                // Window 20 (sample 10_240): emit seg 0 [5_120..7_168) -> pre-roll clamped to [0..5_120), total 7_168 (< 16_000)
                // EOS flush: emit seg 1 [24_000..28_000) -> 900ms pre-roll (14_400), total 18_400 (>= 16_000)
                // Signal on window 21 rather than inside decodeLocal: the serial worker only accepts
                // the next window after handleEmittedSegment returns and classifies seg 0 as pre-stop.
                ScriptedVad(
                    segmentsByWindow = mapOf(20 to (5_120 to 2_048)),
                    flushSpec = 24_000 to 4_000,
                    onWindowAccepted = { idx -> if (idx == 21) preStopAccounted.countDown() },
                ).also { vadInstances += it }
            },
        )

        val runtime = DictationRuntime(
            context = app,
            listener = listener,
            leaseRegistry = leaseRegistry,
            transcriberHooks = hooks,
            benchCaptureInstrumentationEnabled = true,
            incrementalLocalDecodeEnabled = { true },
            engineFactory = { cacheDir, sm -> ScriptedRecordingEngine(cacheDir, sm).also { lastEngine = it } },
        )
        runtime.initLocalModel()
        idleMain()

        val (pcmFile, pcmBytes) = makePcm(samples = 30_000)
        runtime.onTap() // RECORDING
        val engine = lastEngine!!

        // Stream first half (enough to close seg 0 while recording)
        val split = 25_000 // bytes (12_500 samples > window 20)
        engine.onChunk!!(pcmBytes.copyOfRange(0, split), split)
        assertTrue("pre-stop segment must be fully accounted before stop", preStopAccounted.await(5, TimeUnit.SECONDS))
        idleMain()

        // CRITICAL: zero speculative text may be published before Stop!
        assertTrue("must never deliver speculative text while recording", listener.delivered.isEmpty())
        assertTrue("must never emit streaming partials", listener.partials.isEmpty())
        assertTrue("must never emit cloud interims", listener.cloudInterims.isEmpty())

        // Stream remaining bytes, then tap Stop and finish capture
        val tail = pcmBytes.copyOfRange(split, pcmBytes.size)
        engine.onChunk!!(tail, tail.size)
        runtime.onTap() // STOP -> TRANSCRIBING
        engine.finishWith(pcmFile)

        awaitIdle(runtime)

        assertEquals(listOf("first part second part"), listener.delivered)
        assertEquals("only the incremental VAD should have been created (no fallback VAD)", 1, vadInstances.size)
        assertEquals(1, vadInstances.single().closeCount.get())

        val line = awaitBenchmarkLocalBenchLine()
        val inc = line.getJSONObject("localBench").getJSONObject("incremental")
        assertEquals("COMMITTED", inc.getString("status"))
        assertTrue(inc.getBoolean("usedIncremental"))
        assertFalse(inc.getBoolean("fallbackTriggered"))
        assertEquals(1, inc.getInt("preStopDecodedSegments"))
        assertEquals(1, inc.getInt("postStopDecodedSegments"))
        assertEquals(2, inc.getInt("totalSegments"))
        assertFalse(line.getJSONObject("localBench").toString().contains("first part"))
    }

    @Test
    fun `queue overflow falls back to untouched post-stop path and delivers exact transcript`() {
        val transcriber = fakeLocalTranscriber()
        val specDecodeStarted = CountDownLatch(1)
        val allowSpecDecodeFinish = CountDownLatch(1)
        val decodeCalls = AtomicInteger(0)

        val hooks = TranscriberHooks(
            createLocal = { _, _ -> transcriber },
            releaseLocal = {},
            decodeLocal = { _, _, _ ->
                if (decodeCalls.incrementAndGet() == 1) {
                    specDecodeStarted.countDown()
                    allowSpecDecodeFinish.await(5, TimeUnit.SECONDS)
                    "stale speculative"
                } else {
                    "fallback exact"
                }
            },
            createVad = {
                ScriptedVad(
                    segmentsByWindow = mapOf(0 to (0 to 512)),
                    flushSpec = null,
                )
            },
        )

        val runtime = DictationRuntime(
            context = app,
            listener = listener,
            leaseRegistry = leaseRegistry,
            transcriberHooks = hooks,
            benchCaptureInstrumentationEnabled = true,
            incrementalLocalDecodeEnabled = { true },
            incrementalMaxQueuedChunks = 1,
            incrementalMaxQueuedBytes = 2048,
            engineFactory = { cacheDir, sm -> ScriptedRecordingEngine(cacheDir, sm).also { lastEngine = it } },
        )
        runtime.initLocalModel()
        idleMain()

        val (pcmFile, pcmBytes) = makePcm(samples = 8_000) // 16_000 bytes (> 300ms)
        runtime.onTap()
        val engine = lastEngine!!

        // Trigger seg 0 decode to block the worker, then push 2 chunks to overflow queue (cap 1)
        engine.onChunk!!(pcmBytes.copyOfRange(0, 1024), 1024)
        assertTrue(specDecodeStarted.await(5, TimeUnit.SECONDS))
        engine.onChunk!!(pcmBytes.copyOfRange(1024, 2048), 1024)
        engine.onChunk!!(pcmBytes.copyOfRange(2048, 3072), 1024) // overflows immediately without blocking

        allowSpecDecodeFinish.countDown()
        runtime.onTap()
        engine.finishWith(pcmFile)

        awaitIdle(runtime)

        assertEquals(listOf("fallback exact"), listener.delivered)
        val inc = awaitBenchmarkLocalBenchLine().getJSONObject("localBench").getJSONObject("incremental")
        assertEquals("FALLBACK_QUEUE_OVERFLOW", inc.getString("status"))
        assertFalse(inc.getBoolean("usedIncremental"))
        assertTrue(inc.getBoolean("fallbackTriggered"))
        assertEquals(1, inc.getInt("postStopDecodedSegments"))
    }

    @Test
    fun `speculative decode exception falls back cleanly to original post-stop path`() {
        val transcriber = fakeLocalTranscriber()
        val firstCall = AtomicBoolean(true)

        val hooks = TranscriberHooks(
            createLocal = { _, _ -> transcriber },
            releaseLocal = {},
            decodeLocal = { _, _, _ ->
                if (firstCall.compareAndSet(true, false)) throw IllegalStateException("speculative boom")
                "rescued by post-stop"
            },
            createVad = { ScriptedVad(segmentsByWindow = mapOf(0 to (0 to 512))) },
        )

        val runtime = DictationRuntime(
            context = app,
            listener = listener,
            leaseRegistry = leaseRegistry,
            transcriberHooks = hooks,
            benchCaptureInstrumentationEnabled = true,
            incrementalLocalDecodeEnabled = { true },
            engineFactory = { cacheDir, sm -> ScriptedRecordingEngine(cacheDir, sm).also { lastEngine = it } },
        )
        runtime.initLocalModel()
        idleMain()

        val (pcmFile, pcmBytes) = makePcm(samples = 8_000)
        runtime.onTap()
        lastEngine!!.onChunk!!(pcmBytes, pcmBytes.size)
        runtime.onTap()
        lastEngine!!.finishWith(pcmFile)

        awaitIdle(runtime)

        assertEquals(listOf("rescued by post-stop"), listener.delivered)
        val inc = awaitBenchmarkLocalBenchLine().getJSONObject("localBench").getJSONObject("incremental")
        assertEquals("FALLBACK_SPECULATIVE_ERROR", inc.getString("status"))
        assertTrue(inc.getBoolean("fallbackTriggered"))
        assertFalse(inc.getBoolean("usedIncremental"))
    }

    @Test
    fun `byte mismatch at stop falls back to original post-stop path`() {
        val transcriber = fakeLocalTranscriber()
        val hooks = TranscriberHooks(
            createLocal = { _, _ -> transcriber },
            releaseLocal = {},
            decodeLocal = { _, _, _ -> "post-stop truth" },
            createVad = { ScriptedVad(segmentsByWindow = emptyMap(), flushSpec = 0 to 1024) },
        )

        val runtime = DictationRuntime(
            context = app,
            listener = listener,
            leaseRegistry = leaseRegistry,
            transcriberHooks = hooks,
            benchCaptureInstrumentationEnabled = true,
            incrementalLocalDecodeEnabled = { true },
            engineFactory = { cacheDir, sm -> ScriptedRecordingEngine(cacheDir, sm).also { lastEngine = it } },
        )
        runtime.initLocalModel()
        idleMain()

        val (pcmFile, pcmBytes) = makePcm(samples = 8_000)
        runtime.onTap()
        // Only feed half the bytes to onChunk while pcmFile has full bytes -> inexact partition
        lastEngine!!.onChunk!!(pcmBytes.copyOfRange(0, pcmBytes.size / 2), pcmBytes.size / 2)
        runtime.onTap()
        lastEngine!!.finishWith(pcmFile)

        awaitIdle(runtime)

        assertEquals(listOf("post-stop truth"), listener.delivered)
        val inc = awaitBenchmarkLocalBenchLine().getJSONObject("localBench").getJSONObject("incremental")
        assertEquals("FALLBACK_BYTE_MISMATCH", inc.getString("status"))
        assertTrue(inc.getBoolean("fallbackTriggered"))
    }

    @Test
    fun `mid-recording model swap triggers FALLBACK_MODEL_CHANGED and uses replacement model`() {
        val firstModel = fakeLocalTranscriber()
        val secondModel = fakeLocalTranscriber()
        val createCount = AtomicInteger(0)

        val hooks = TranscriberHooks(
            createLocal = { _, _ -> if (createCount.incrementAndGet() == 1) firstModel else secondModel },
            releaseLocal = {},
            decodeLocal = { model, _, _ -> if (model === secondModel) "from new model" else "from old model" },
            createVad = { ScriptedVad(segmentsByWindow = emptyMap(), flushSpec = 0 to 1024) },
        )

        val runtime = DictationRuntime(
            context = app,
            listener = listener,
            leaseRegistry = leaseRegistry,
            transcriberHooks = hooks,
            benchCaptureInstrumentationEnabled = true,
            incrementalLocalDecodeEnabled = { true },
            engineFactory = { cacheDir, sm -> ScriptedRecordingEngine(cacheDir, sm).also { lastEngine = it } },
        )
        runtime.initLocalModel()
        idleMain()

        val (pcmFile, pcmBytes) = makePcm(samples = 8_000)
        runtime.onTap()
        lastEngine!!.onChunk!!(pcmBytes, pcmBytes.size)
        // Swap recognizer mid-recording
        runtime.initLocalModel()
        idleMain()

        runtime.onTap()
        lastEngine!!.finishWith(pcmFile)

        awaitIdle(runtime)

        assertEquals(listOf("from new model"), listener.delivered)
        val inc = awaitBenchmarkLocalBenchLine().getJSONObject("localBench").getJSONObject("incremental")
        assertEquals("FALLBACK_MODEL_CHANGED", inc.getString("status"))
        assertTrue(inc.getBoolean("fallbackTriggered"))
    }

    @Test
    fun `cancel and below-floor short recording abort speculative worker, close VAD, and publish nothing`() {
        val transcriber = fakeLocalTranscriber()
        val vadList = Collections.synchronizedList(mutableListOf<ScriptedVad>())
        val hooks = TranscriberHooks(
            createLocal = { _, _ -> transcriber },
            releaseLocal = {},
            decodeLocal = { _, _, _ -> "must not publish" },
            createVad = { ScriptedVad(segmentsByWindow = mapOf(0 to (0 to 512))).also { vadList += it } },
        )

        val runtime = DictationRuntime(
            context = app,
            listener = listener,
            leaseRegistry = leaseRegistry,
            transcriberHooks = hooks,
            benchCaptureInstrumentationEnabled = true,
            incrementalLocalDecodeEnabled = { true },
            engineFactory = { cacheDir, sm -> ScriptedRecordingEngine(cacheDir, sm).also { lastEngine = it } },
        )
        runtime.initLocalModel()
        idleMain()

        // 1. Discard mid-recording
        runtime.onTap()
        lastEngine!!.onChunk!!(ByteArray(2048), 2048)
        assertTrue(runtime.discardRecording())
        lastEngine!!.finishWith(null)
        awaitIdle(runtime)
        assertTrue(listener.delivered.isEmpty())

        // 2. Below-minimum-duration (< 300ms) short path
        val (tinyFile, tinyBytes) = makePcm(samples = 500) // ~31ms
        runtime.onTap()
        lastEngine!!.onChunk!!(tinyBytes, tinyBytes.size)
        runtime.onTap()
        lastEngine!!.finishWith(tinyFile)
        awaitIdle(runtime)

        assertTrue("short recording must not deliver", listener.delivered.isEmpty())
        assertFalse("short PCM must be deleted", tinyFile.exists())

        // Every created VAD handle must be closed cleanly
        val deadline = System.currentTimeMillis() + 3_000
        while (System.currentTimeMillis() < deadline && vadList.any { it.closeCount.get() == 0 }) {
            Thread.sleep(10)
        }
        assertTrue(vadList.all { it.closeCount.get() == 1 })
    }

    @Test
    fun `opt-in off never creates incremental session and uses baseline post-stop path`() {
        val transcriber = fakeLocalTranscriber()
        val vadCreates = AtomicInteger(0)
        val hooks = TranscriberHooks(
            createLocal = { _, _ -> transcriber },
            releaseLocal = {},
            decodeLocal = { _, _, _ -> "baseline" },
            createVad = {
                vadCreates.incrementAndGet()
                ScriptedVad(segmentsByWindow = emptyMap(), flushSpec = 0 to 1024)
            },
        )

        val runtime = DictationRuntime(
            context = app,
            listener = listener,
            leaseRegistry = leaseRegistry,
            transcriberHooks = hooks,
            benchCaptureInstrumentationEnabled = true,
            incrementalLocalDecodeEnabled = { false },
            engineFactory = { cacheDir, sm -> ScriptedRecordingEngine(cacheDir, sm).also { lastEngine = it } },
        )
        runtime.initLocalModel()
        idleMain()

        val (pcmFile, pcmBytes) = makePcm(samples = 8_000)
        runtime.onTap()
        lastEngine!!.onChunk!!(pcmBytes, pcmBytes.size)
        assertEquals("no VAD created during recording when opt-in is off", 0, vadCreates.get())

        runtime.onTap()
        lastEngine!!.finishWith(pcmFile)
        awaitIdle(runtime)

        assertEquals(listOf("baseline"), listener.delivered)
        assertEquals(1, vadCreates.get())
        val inc = awaitBenchmarkLocalBenchLine().getJSONObject("localBench").getJSONObject("incremental")
        assertEquals("DISABLED", inc.getString("status"))
        assertFalse(inc.getBoolean("enabled"))
        assertFalse(inc.getBoolean("usedIncremental"))
        assertFalse(inc.getBoolean("fallbackTriggered"))
    }
}
