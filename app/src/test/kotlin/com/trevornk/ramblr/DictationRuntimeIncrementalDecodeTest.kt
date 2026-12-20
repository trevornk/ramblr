package com.trevornk.ramblr

import android.Manifest
import android.app.Application
import android.content.ComponentCallbacks2
import android.content.Context
import android.os.Looper
import androidx.work.Configuration
import androidx.work.WorkManager
import java.io.File
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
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
 * End-to-end Robolectric integration tests for production incremental completed-segment local
 * transcription (#440) inside [DictationRuntime]:
 *  - Production default enabled with no prefs on both overlay and IME routes (no bench telemetry)
 *  - Mid-recording cancellation (discardRecording, shutdown) & post-stop cancelTranscription
 *  - Stale / replaced session isolation (old session results never inserted)
 *  - Stop while a segment is actively decoding
 *  - Last segment and tail audio near end of recording (including 900 ms pre-roll)
 *  - Mid-recording speculative decode failure falling back to whole-file post-stop decode
 *  - No duplicate insertion on either committed or fallback paths
 *  - Route eligibility: cloud, cloud-live, streaming preview, and silence auto-stop stay unchanged
 *  - Model not loaded / not installed (skips incremental, runs normal path)
 *  - Low-memory trim (onTrimMemory) during recording (clean fallback, no crash, no insertion loss)
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class DictationRuntimeIncrementalDecodeTest {

    private lateinit var app: Application
    private lateinit var listener: TestListener
    private lateinit var leaseRegistry: InMemoryDictationSessionLeaseRegistry
    private lateinit var batchServer: MockWebServer
    private var runtime: DictationRuntime? = null
    private val engines = mutableListOf<FakeRecordingEngine>()
    private val tempFiles = mutableListOf<File>()

    private class TestListener(
        var route: DeliveryRoute? = DeliveryRoute.OVERLAY,
    ) : RuntimeListener {
        val delivered = Collections.synchronizedList(mutableListOf<String>())
        val partials = Collections.synchronizedList(mutableListOf<String>())

        override fun onRecordingStartRequested() {}
        override fun onRecordingStartFailed() {}
        override fun onRecordingStarted() {}
        override fun onEnterTranscribingUi() {}
        override fun onIdleUi() {}
        override fun onStreamingTeardown() {}
        override fun onStreamingPartial(text: String) { partials += text }
        override fun onCloudLiveInterim(text: String) {}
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
        override fun deliveryRoute(): DeliveryRoute? = route
    }

    private class FakeRecordingEngine(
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

        fun streamChunks(pcm: ByteArray, fromByte: Int = 0, toByte: Int = pcm.size, chunkSize: Int = 1280) {
            var pos = fromByte
            while (pos < toByte) {
                val len = minOf(chunkSize, toByte - pos)
                val slice = pcm.copyOfRange(pos, pos + len)
                onChunk!!(slice, len)
                pos += len
            }
        }

        fun finishRecording(
            pcmFile: File?,
            stopReason: StopReason = StopReason.USER,
            superseded: Boolean = false,
        ) {
            if (RecorderHandoff.shouldClaimTranscribing(superseded)) stateMachine.tryStartTranscribing()
            val discarded = RecorderHandoff.discarded(superseded, stateMachine.current())
            onFinished!!(
                Result(
                    pcmFile = if (!discarded) pcmFile else null,
                    bytesRecorded = pcmFile?.length() ?: 0L,
                    discarded = discarded,
                    stopReason = stopReason,
                ),
            )
        }
    }

    private class ScriptedVad(
        private val scriptedSegments: List<SegmentSpec> = emptyList(),
        private val flushSpec: SegmentSpec? = null,
        private val onClose: (() -> Unit)? = null,
    ) : ClosableVadHandle {
        data class SegmentSpec(val emitAfterWindow: Int, val startSample: Int, val lengthSamples: Int)

        val closeCount = AtomicInteger(0)
        private val allSamples = mutableListOf<Float>()
        private val queue = ArrayDeque<VadSegment>()
        private var windowCount = 0

        override fun acceptWaveform(samples: FloatArray) {
            for (s in samples) allSamples += s
            val idx = windowCount++
            for (spec in scriptedSegments) {
                if (spec.emitAfterWindow == idx) {
                    queue.addLast(slice(spec))
                }
            }
        }

        override fun isEmpty(): Boolean = queue.isEmpty()
        override fun front(): VadSegment = queue.first()
        override fun pop() { queue.removeFirst() }
        override fun flush() {
            flushSpec?.let { queue.addLast(slice(it)) }
        }
        override fun close() {
            closeCount.incrementAndGet()
            onClose?.invoke()
        }

        private fun slice(spec: SegmentSpec): VadSegment {
            val end = minOf(spec.startSample + spec.lengthSamples, allSamples.size)
            val arr = FloatArray((end - spec.startSample).coerceAtLeast(0)) { i ->
                allSamples[spec.startSample + i]
            }
            return VadSegment(spec.startSample, arr)
        }
    }

    private class FakeSilenceAutoStop : SilenceAutoStopHandle {
        val chunksReceived = AtomicInteger(0)
        val releaseCount = AtomicInteger(0)
        override fun onChunk(buf: ByteArray, len: Int) { chunksReceived.incrementAndGet() }
        override fun release() { releaseCount.incrementAndGet() }
    }

    private class FakeCloudLiveFactory : CloudLiveTranscriptionSessionFactory {
        val sessions = mutableListOf<FakeCloudLiveSession>()
        override fun create(listener: CloudLiveTranscriptionListener): CloudLiveTranscriptionSession =
            FakeCloudLiveSession(listener).also { sessions += it }
    }

    private class FakeCloudLiveSession(
        private val listener: CloudLiveTranscriptionListener,
    ) : CloudLiveTranscriptionSession {
        override fun connect() {}
        override fun startActivity(): Boolean = true
        override fun sendPcm(buffer: ByteArray, length: Int): Boolean = true
        override fun endActivity(): Boolean = true
        override fun cancel() {}
        override fun close() {}
        fun succeed(text: String) = listener.onTerminal(CloudLiveTerminal.Success(text, CloudLiveTiming(1, finalAtMs = 2)))
    }

    @Suppress("UNCHECKED_CAST")
    private fun <T> allocateWithoutConstructor(type: Class<T>): T {
        val field = Class.forName("sun.misc.Unsafe").getDeclaredField("theUnsafe").apply { isAccessible = true }
        val unsafe = field.get(null)
        return unsafe.javaClass.getMethod("allocateInstance", Class::class.java).invoke(unsafe, type) as T
    }

    @Before
    fun setUp() {
        app = RuntimeEnvironment.getApplication()
        shadowOf(app).grantPermissions(Manifest.permission.RECORD_AUDIO)
        RobolectricNativeSqliteWarmup.ensureLoaded()
        if (!WorkManager.isInitialized()) {
            WorkManager.initialize(app, Configuration.Builder().build())
        }
        BenchmarkLogger.logFile(app).delete()
        listener = TestListener()
        leaseRegistry = InMemoryDictationSessionLeaseRegistry()
        batchServer = MockWebServer().apply { start() }
        engines.clear()
        tempFiles.clear()
    }

    @After
    fun tearDown() {
        runtime?.shutdown()
        runtime = null
        batchServer.close()
        tempFiles.forEach { it.delete() }
    }

    private fun idleMainLooper() = shadowOf(Looper.getMainLooper()).idle()

    private fun awaitIdle(rt: DictationRuntime = runtime!!) {
        val deadline = System.currentTimeMillis() + 8_000
        while (System.currentTimeMillis() < deadline && rt.currentState() != RecordingStateMachine.State.IDLE) {
            idleMainLooper()
            Thread.sleep(10)
        }
        assertEquals(RecordingStateMachine.State.IDLE, rt.currentState())
    }

    private fun awaitDeliveryCount(expected: Int) {
        val deadline = System.currentTimeMillis() + 8_000
        while (System.currentTimeMillis() < deadline && listener.delivered.size < expected) {
            idleMainLooper()
            Thread.sleep(10)
        }
        assertEquals(expected, listener.delivered.size)
    }

    private fun awaitBenchmarkLines(expectedCount: Int): List<JSONObject> {
        val file = BenchmarkLogger.logFile(app)
        val deadline = System.currentTimeMillis() + 5_000
        while (System.currentTimeMillis() < deadline) {
            if (file.exists()) {
                val lines = file.readLines().filter { it.isNotBlank() }
                if (lines.size >= expectedCount) {
                    return lines.map { JSONObject(it) }
                }
            }
            Thread.sleep(10)
        }
        val lines = if (file.exists()) file.readLines().filter { it.isNotBlank() } else emptyList()
        return lines.map { JSONObject(it) }
    }

    private fun installLocalModel(name: String = "fake-local-model") {
        val dir = File(app.filesDir, "models/$name").apply { mkdirs() }
        ModelDownloader.completeMarker(dir).writeText("")
    }

    private fun installVadModel() {
        val dir = ModelDownloader.modelDir(app, SILERO_VAD_MODEL).apply { mkdirs() }
        ModelDownloader.completeMarker(dir).writeText("")
        File(dir, SILERO_VAD_MODEL.fileName!!).writeText("fake-vad")
    }

    private fun installStreamingModel() {
        val dir = ModelDownloader.modelDir(app, STREAMING_MODEL).apply { mkdirs() }
        ModelDownloader.completeMarker(dir).writeText("")
    }

    private fun pcmBytes(sampleCount: Int): ByteArray {
        val bytes = ByteArray(sampleCount * 2)
        for (i in 0 until sampleCount) {
            val s = (((i % 40) - 20) * 15).toShort().toInt()
            bytes[i * 2] = (s and 0xFF).toByte()
            bytes[i * 2 + 1] = ((s shr 8) and 0xFF).toByte()
        }
        return bytes
    }

    private fun writePcmFile(pcm: ByteArray): File =
        File.createTempFile("inc_rt_", ".pcm", app.cacheDir).apply {
            writeBytes(pcm)
            tempFiles += this
        }

    // --- 1. Production default enabled with no prefs (both overlay and IME) + no bench telemetry ---

    @Test
    fun `production default with no prefs engages incremental decode on overlay and ime without localBench telemetry`() {
        installLocalModel()
        installVadModel()
        // Deliberately write ZERO SharedPreferences keys: production default must engage incremental.
        val vadCreates = AtomicInteger(0)
        val seg0DecodedPreStop = AtomicReference(CountDownLatch(1))
        val decodeCall = AtomicInteger(0)

        val hooks = TranscriberHooks(
            createLocal = { _, _ -> allocateWithoutConstructor(LocalTranscriber::class.java) },
            releaseLocal = {},
            decodeLocal = { _, _, _ ->
                when (decodeCall.getAndIncrement()) {
                    0 -> "overlay first".also { seg0DecodedPreStop.get().countDown() }
                    1 -> "overlay second"
                    2 -> "ime first".also { seg0DecodedPreStop.get().countDown() }
                    else -> "ime second"
                }
            },
            createVad = {
                vadCreates.incrementAndGet()
                ScriptedVad(
                    scriptedSegments = listOf(ScriptedVad.SegmentSpec(emitAfterWindow = 10, startSample = 1_024, lengthSamples = 2_048)),
                    flushSpec = ScriptedVad.SegmentSpec(emitAfterWindow = -1, startSample = 16_000, lengthSamples = 4_000),
                )
            },
        )
        // Use default incrementalLocalDecodeEnabled and default benchCaptureInstrumentationEnabled!
        val rt = DictationRuntime(
            app,
            listener,
            leaseRegistry,
            transcriberHooks = hooks,
            engineFactory = { cacheDir, stateMachine ->
                FakeRecordingEngine(cacheDir, stateMachine).also { engines += it }
            },
        ).also { runtime = it }
        rt.initLocalModel()

        // 1) Floating overlay / bubble route
        listener.route = DeliveryRoute.OVERLAY
        val pcm1 = pcmBytes(24_000)
        val file1 = writePcmFile(pcm1)
        rt.onTap()
        engines.last().streamChunks(pcm1, fromByte = 0, toByte = 14 * 512 * 2)
        assertTrue("overlay pre-stop segment must decode during recording", seg0DecodedPreStop.get().await(5, TimeUnit.SECONDS))
        engines.last().streamChunks(pcm1, fromByte = 14 * 512 * 2, toByte = pcm1.size)
        rt.onTap()
        engines.last().finishRecording(file1)
        awaitDeliveryCount(1)
        awaitIdle(rt)

        assertEquals(listOf("overlay first overlay second"), listener.delivered.toList())
        assertEquals("only the incremental VAD should have been created (no fallback)", 1, vadCreates.get())

        // 2) Keyboard IME route
        listener.route = DeliveryRoute.IME
        seg0DecodedPreStop.set(CountDownLatch(1))
        val pcm2 = pcmBytes(24_000)
        val file2 = writePcmFile(pcm2)
        rt.onTap()
        engines.last().streamChunks(pcm2, fromByte = 0, toByte = 14 * 512 * 2)
        assertTrue("IME pre-stop segment must decode during recording", seg0DecodedPreStop.get().await(5, TimeUnit.SECONDS))
        engines.last().streamChunks(pcm2, fromByte = 14 * 512 * 2, toByte = pcm2.size)
        rt.onTap()
        engines.last().finishRecording(file2)
        awaitDeliveryCount(2)
        awaitIdle(rt)

        assertEquals(listOf("overlay first overlay second", "ime first ime second"), listener.delivered.toList())
        assertEquals("IME route must also commit incrementally without fallback", 2, vadCreates.get())

        // Verify production benchmark log lines contain NO localBench key
        val lines = awaitBenchmarkLines(2)
        assertTrue("expected benchmark lines written", lines.size >= 2)
        for (line in lines) {
            assertFalse("production benchmark line must not contain localBench: $line", line.has("localBench"))
        }
    }

    // --- 2. Cancel mid-recording (no insertion, no leaked decode/worker) ---

    @Test
    fun `cancel mid-recording via discardRecording suppresses insertion and does not leak worker`() {
        installLocalModel()
        installVadModel()
        val vads = Collections.synchronizedList(mutableListOf<ScriptedVad>())
        val seg0Done = CountDownLatch(1)
        val seg1Blocked = CountDownLatch(1)
        val releaseSeg1 = CountDownLatch(1)
        val decodeCall = AtomicInteger(0)

        val hooks = TranscriberHooks(
            createLocal = { _, _ -> allocateWithoutConstructor(LocalTranscriber::class.java) },
            releaseLocal = {},
            decodeLocal = { _, _, _ ->
                when (decodeCall.getAndIncrement()) {
                    0 -> "discarded-first".also { seg0Done.countDown() }
                    1 -> {
                        seg1Blocked.countDown()
                        releaseSeg1.await(5, TimeUnit.SECONDS)
                        "discarded-second"
                    }
                    else -> "next-recording-ok"
                }
            },
            createVad = {
                val vad = if (vads.isEmpty()) {
                    ScriptedVad(
                        scriptedSegments = listOf(
                            ScriptedVad.SegmentSpec(emitAfterWindow = 4, startSample = 0, lengthSamples = 2_048),
                            ScriptedVad.SegmentSpec(emitAfterWindow = 10, startSample = 3_072, lengthSamples = 2_048),
                        ),
                    )
                } else {
                    ScriptedVad(
                        flushSpec = ScriptedVad.SegmentSpec(emitAfterWindow = -1, startSample = 1_024, lengthSamples = 4_096),
                    )
                }
                vads += vad
                vad
            },
        )
        val rt = DictationRuntime(
            app,
            listener,
            leaseRegistry,
            transcriberHooks = hooks,
            engineFactory = { cacheDir, stateMachine ->
                FakeRecordingEngine(cacheDir, stateMachine).also { engines += it }
            },
        ).also { runtime = it }
        rt.initLocalModel()

        val pcm1 = pcmBytes(20_000)
        val file1 = writePcmFile(pcm1)
        rt.onTap()
        val recordingId = rt.currentRecordingId()
        assertNotNull(recordingId)
        engines.last().streamChunks(pcm1, fromByte = 0, toByte = 12 * 512 * 2)
        assertTrue(seg0Done.await(5, TimeUnit.SECONDS))
        assertTrue(seg1Blocked.await(5, TimeUnit.SECONDS))

        // Cancel mid-recording
        assertTrue(rt.discardRecording(recordingId))
        idleMainLooper()
        assertEquals(RecordingStateMachine.State.IDLE, rt.currentState())

        // Unblock the cancelled worker decode and finish the discarded engine
        releaseSeg1.countDown()
        engines.last().finishRecording(file1)
        idleMainLooper()

        val deadline = System.currentTimeMillis() + 3_000
        while (vads[0].closeCount.get() == 0 && System.currentTimeMillis() < deadline) Thread.sleep(10)
        assertEquals("cancelled session VAD must be closed", 1, vads[0].closeCount.get())
        assertTrue("cancelled recording must never insert text", listener.delivered.isEmpty())

        // Prove the serial worker is healthy (not leaked/wedged) by running a full follow-up dictation
        val pcm2 = pcmBytes(20_000)
        val file2 = writePcmFile(pcm2)
        rt.onTap()
        engines.last().streamChunks(pcm2)
        rt.onTap()
        engines.last().finishRecording(file2)
        awaitDeliveryCount(1)
        awaitIdle(rt)

        assertEquals(listOf("next-recording-ok"), listener.delivered.toList())
        assertEquals(1, vads[1].closeCount.get())
    }

    @Test
    fun `cancel mid-recording via shutdown aborts incremental decode with no insertion and closes VAD`() {
        installLocalModel()
        installVadModel()
        val vads = Collections.synchronizedList(mutableListOf<ScriptedVad>())
        val seg0Done = CountDownLatch(1)

        val hooks = TranscriberHooks(
            createLocal = { _, _ -> allocateWithoutConstructor(LocalTranscriber::class.java) },
            releaseLocal = {},
            decodeLocal = { _, _, _ ->
                seg0Done.countDown()
                "shutdown-discarded"
            },
            createVad = {
                ScriptedVad(
                    scriptedSegments = listOf(ScriptedVad.SegmentSpec(emitAfterWindow = 4, startSample = 0, lengthSamples = 2_048)),
                ).also { vads += it }
            },
        )
        val rt = DictationRuntime(
            app,
            listener,
            leaseRegistry,
            transcriberHooks = hooks,
            engineFactory = { cacheDir, stateMachine ->
                FakeRecordingEngine(cacheDir, stateMachine).also { engines += it }
            },
        ).also { runtime = it }
        rt.initLocalModel()

        val pcm = pcmBytes(20_000)
        val file = writePcmFile(pcm)
        rt.onTap()
        engines.last().streamChunks(pcm, fromByte = 0, toByte = 6 * 512 * 2)
        assertTrue(seg0Done.await(5, TimeUnit.SECONDS))

        rt.shutdown()
        engines.last().finishRecording(file)
        idleMainLooper()

        val deadline = System.currentTimeMillis() + 3_000
        while (vads[0].closeCount.get() == 0 && System.currentTimeMillis() < deadline) Thread.sleep(10)
        assertEquals(RecordingStateMachine.State.IDLE, rt.currentState())
        assertEquals(1, vads[0].closeCount.get())
        assertTrue(listener.delivered.isEmpty())
    }

    @Test
    fun `cancelTranscription while incremental reconciliation is waiting suppresses insertion and fallback`() {
        installLocalModel()
        installVadModel()
        val vads = Collections.synchronizedList(mutableListOf<ScriptedVad>())
        val segStarted = CountDownLatch(1)
        val releaseSeg = CountDownLatch(1)

        val hooks = TranscriberHooks(
            createLocal = { _, _ -> allocateWithoutConstructor(LocalTranscriber::class.java) },
            releaseLocal = {},
            decodeLocal = { _, _, _ ->
                segStarted.countDown()
                releaseSeg.await(5, TimeUnit.SECONDS)
                "cancelled-post-stop"
            },
            createVad = {
                ScriptedVad(
                    scriptedSegments = listOf(ScriptedVad.SegmentSpec(emitAfterWindow = 4, startSample = 0, lengthSamples = 2_048)),
                ).also { vads += it }
            },
        )
        val rt = DictationRuntime(
            app,
            listener,
            leaseRegistry,
            transcriberHooks = hooks,
            engineFactory = { cacheDir, stateMachine ->
                FakeRecordingEngine(cacheDir, stateMachine).also { engines += it }
            },
        ).also { runtime = it }
        rt.initLocalModel()

        val pcm = pcmBytes(20_000)
        val file = writePcmFile(pcm)
        rt.onTap()
        engines.last().streamChunks(pcm)
        assertTrue(segStarted.await(5, TimeUnit.SECONDS))

        rt.onTap() // TRANSCRIBING
        engines.last().finishRecording(file)
        Thread.sleep(50) // allow transcribeLocal to enter awaitReconciled

        rt.cancelTranscription()
        idleMainLooper()
        releaseSeg.countDown()

        val deadline = System.currentTimeMillis() + 3_000
        while ((vads[0].closeCount.get() == 0 || file.exists()) && System.currentTimeMillis() < deadline) {
            idleMainLooper()
            Thread.sleep(10)
        }
        assertEquals(RecordingStateMachine.State.IDLE, rt.currentState())
        assertEquals("must not spawn fallback VAD on explicit cancel", 1, vads.size)
        assertEquals(1, vads[0].closeCount.get())
        assertFalse("cancelled PCM must be deleted", file.exists())
        assertTrue("cancelled dictation must never deliver text", listener.delivered.isEmpty())
    }

    // --- 3. Stale or replaced session (old session's results never inserted) ---

    @Test
    fun `stale or replaced session results are never inserted after a new recording starts`() {
        installLocalModel()
        installVadModel()
        val vads = Collections.synchronizedList(mutableListOf<ScriptedVad>())
        val oldSegStarted = CountDownLatch(1)
        val releaseOldSeg = CountDownLatch(1)
        val decodeCall = AtomicInteger(0)

        val hooks = TranscriberHooks(
            createLocal = { _, _ -> allocateWithoutConstructor(LocalTranscriber::class.java) },
            releaseLocal = {},
            decodeLocal = { _, _, _ ->
                when (decodeCall.getAndIncrement()) {
                    0 -> {
                        oldSegStarted.countDown()
                        releaseOldSeg.await(5, TimeUnit.SECONDS)
                        "stale-old-session"
                    }
                    else -> "fresh-new-session"
                }
            },
            createVad = {
                val vad = if (vads.isEmpty()) {
                    ScriptedVad(
                        scriptedSegments = listOf(ScriptedVad.SegmentSpec(emitAfterWindow = 4, startSample = 0, lengthSamples = 2_048)),
                    )
                } else {
                    ScriptedVad(
                        flushSpec = ScriptedVad.SegmentSpec(emitAfterWindow = -1, startSample = 1_024, lengthSamples = 4_096),
                    )
                }
                vads += vad
                vad
            },
        )
        val rt = DictationRuntime(
            app,
            listener,
            leaseRegistry,
            transcriberHooks = hooks,
            engineFactory = { cacheDir, stateMachine ->
                FakeRecordingEngine(cacheDir, stateMachine).also { engines += it }
            },
        ).also { runtime = it }
        rt.initLocalModel()

        // Session 1 starts and enters decode, then is cancelled and superseded
        val pcm1 = pcmBytes(20_000)
        val file1 = writePcmFile(pcm1)
        rt.onTap()
        val engine1 = engines.last()
        engine1.streamChunks(pcm1)
        assertTrue(oldSegStarted.await(5, TimeUnit.SECONDS))
        rt.onTap() // TRANSCRIBING (token 1)
        rt.cancelTranscription()
        idleMainLooper()

        // Session 2 starts immediately on the same runtime
        val pcm2 = pcmBytes(20_000)
        val file2 = writePcmFile(pcm2)
        rt.onTap()
        val engine2 = engines.last()
        engine2.streamChunks(pcm2)

        // Now Session 1's blocked decode AND stale superseded engine finish arrive while Session 2 is live
        releaseOldSeg.countDown()
        engine1.finishRecording(file1, superseded = true)
        idleMainLooper()

        // Stop Session 2 and verify ONLY Session 2's transcript is delivered
        rt.onTap()
        engine2.finishRecording(file2)
        awaitDeliveryCount(1)
        awaitIdle(rt)

        assertEquals(listOf("fresh-new-session"), listener.delivered.toList())
        assertEquals(1, vads[0].closeCount.get())
        assertEquals(1, vads[1].closeCount.get())
    }

    // --- 4. Stop while a segment is actively decoding ---

    @Test
    fun `stop while a segment is decoding reconciles cleanly and inserts once`() {
        installLocalModel()
        installVadModel()
        val vadCreates = AtomicInteger(0)
        val seg0Done = CountDownLatch(1)
        val seg1InFlight = CountDownLatch(1)
        val releaseSeg1 = CountDownLatch(1)
        val decodeCall = AtomicInteger(0)

        val hooks = TranscriberHooks(
            createLocal = { _, _ -> allocateWithoutConstructor(LocalTranscriber::class.java) },
            releaseLocal = {},
            decodeLocal = { _, _, _ ->
                when (decodeCall.getAndIncrement()) {
                    0 -> "part one".also { seg0Done.countDown() }
                    1 -> {
                        seg1InFlight.countDown()
                        assertTrue(releaseSeg1.await(5, TimeUnit.SECONDS))
                        "part two"
                    }
                    else -> "part three"
                }
            },
            createVad = {
                vadCreates.incrementAndGet()
                ScriptedVad(
                    scriptedSegments = listOf(
                        ScriptedVad.SegmentSpec(emitAfterWindow = 4, startSample = 0, lengthSamples = 2_048),
                        ScriptedVad.SegmentSpec(emitAfterWindow = 14, startSample = 4_096, lengthSamples = 2_048),
                    ),
                    flushSpec = ScriptedVad.SegmentSpec(emitAfterWindow = -1, startSample = 16_384, lengthSamples = 4_096),
                )
            },
        )
        val rt = DictationRuntime(
            app,
            listener,
            leaseRegistry,
            transcriberHooks = hooks,
            engineFactory = { cacheDir, stateMachine ->
                FakeRecordingEngine(cacheDir, stateMachine).also { engines += it }
            },
        ).also { runtime = it }
        rt.initLocalModel()

        val pcm = pcmBytes(24_000)
        val file = writePcmFile(pcm)
        rt.onTap()
        val splitBytes = 16 * 512 * 2
        engines.last().streamChunks(pcm, fromByte = 0, toByte = splitBytes)
        assertTrue(seg0Done.await(5, TimeUnit.SECONDS))
        assertTrue(seg1InFlight.await(5, TimeUnit.SECONDS))

        // Tap Stop while seg 1 is mid-decode, drain remaining audio, then finish recording
        rt.onTap()
        engines.last().streamChunks(pcm, fromByte = splitBytes, toByte = pcm.size)
        engines.last().finishRecording(file)

        // Complete seg 1 after Stop has already entered reconcile
        thread {
            Thread.sleep(60)
            releaseSeg1.countDown()
        }

        awaitDeliveryCount(1)
        awaitIdle(rt)

        assertEquals(listOf("part one part two part three"), listener.delivered.toList())
        assertEquals("in-flight segment at stop must reconcile without fallback", 1, vadCreates.get())
        assertFalse(file.exists())
    }

    // --- 5. Last segment and tail edits near the end of audio (with 900 ms pre-roll) ---

    @Test
    fun `last segment and tail audio drained after stop preserve 900ms pre-roll and deliver once`() {
        installLocalModel()
        installVadModel()
        val seg0Done = CountDownLatch(1)
        val decodedLengths = Collections.synchronizedList(mutableListOf<Int>())

        val hooks = TranscriberHooks(
            createLocal = { _, _ -> allocateWithoutConstructor(LocalTranscriber::class.java) },
            releaseLocal = {},
            isParakeetLocal = { true },
            decodeLocal = { _, samples, _ ->
                val idx = decodedLengths.size
                decodedLengths += samples.size
                if (idx == 0) seg0Done.countDown()
                if (idx == 0) "opening sentence" else "final tail edit"
            },
            createVad = {
                ScriptedVad(
                    // Seg 0 starts at 16_000 (1.0s) -> receives full 900ms (14_400) pre-roll
                    scriptedSegments = listOf(ScriptedVad.SegmentSpec(emitAfterWindow = 39, startSample = 16_000, lengthSamples = 4_000)),
                    // Final tail segment at very end of recording (partial final window + EOS flush)
                    flushSpec = ScriptedVad.SegmentSpec(emitAfterWindow = -1, startSample = 23_000, lengthSamples = 2_777),
                )
            },
        )
        val rt = DictationRuntime(
            app,
            listener,
            leaseRegistry,
            transcriberHooks = hooks,
            engineFactory = { cacheDir, stateMachine ->
                FakeRecordingEngine(cacheDir, stateMachine).also { engines += it }
            },
        ).also { runtime = it }
        rt.initLocalModel()

        // 25_777 samples = 50 full 512-sample windows + 177 partial tail samples
        val pcm = pcmBytes(25_777)
        val file = writePcmFile(pcm)
        rt.onTap()
        val preStopBytes = 42 * 512 * 2
        engines.last().streamChunks(pcm, fromByte = 0, toByte = preStopBytes)
        assertTrue(seg0Done.await(5, TimeUnit.SECONDS))

        // Stop tap arrives; final audio chunks containing the tail edit drain right after stop
        rt.onTap()
        engines.last().streamChunks(pcm, fromByte = preStopBytes, toByte = pcm.size, chunkSize = 777)
        engines.last().finishRecording(file)

        awaitDeliveryCount(1)
        awaitIdle(rt)

        assertEquals(listOf("opening sentence final tail edit"), listener.delivered.toList())
        assertEquals(2, decodedLengths.size)
        assertEquals("900ms pre-roll (14_400) + 4_000 segment", 14_400 + 4_000, decodedLengths[0])
        assertEquals("clamped pre-roll [20_000..23_000) + 2_777 tail", 3_000 + 2_777, decodedLengths[1])
    }

    // --- 6. Decode failure mid-recording falls back to whole-file decode (no duplicate insertion) ---

    @Test
    fun `decode failure mid-recording falls back to whole-file decode with no duplicate insertion`() {
        installLocalModel()
        installVadModel()
        val vads = Collections.synchronizedList(mutableListOf<ScriptedVad>())
        val seg1Failed = CountDownLatch(1)
        val decodeCall = AtomicInteger(0)

        val hooks = TranscriberHooks(
            createLocal = { _, _ -> allocateWithoutConstructor(LocalTranscriber::class.java) },
            releaseLocal = {},
            decodeLocal = { _, _, _ ->
                when (decodeCall.getAndIncrement()) {
                    0 -> "speculative-prefix-discarded"
                    1 -> {
                        seg1Failed.countDown()
                        throw RuntimeException("simulated mid-recording decode error")
                    }
                    2 -> "whole-file first"
                    else -> "whole-file second"
                }
            },
            createVad = {
                ScriptedVad(
                    scriptedSegments = listOf(
                        ScriptedVad.SegmentSpec(emitAfterWindow = 4, startSample = 0, lengthSamples = 2_048),
                        ScriptedVad.SegmentSpec(emitAfterWindow = 10, startSample = 4_096, lengthSamples = 2_048),
                    ),
                ).also { vads += it }
            },
        )
        val rt = DictationRuntime(
            app,
            listener,
            leaseRegistry,
            transcriberHooks = hooks,
            engineFactory = { cacheDir, stateMachine ->
                FakeRecordingEngine(cacheDir, stateMachine).also { engines += it }
            },
        ).also { runtime = it }
        rt.initLocalModel()

        val pcm = pcmBytes(20_000)
        val file = writePcmFile(pcm)
        rt.onTap()
        engines.last().streamChunks(pcm)
        assertTrue("speculative failure must happen mid-recording", seg1Failed.await(5, TimeUnit.SECONDS))

        rt.onTap()
        engines.last().finishRecording(file)
        awaitDeliveryCount(1)
        awaitIdle(rt)

        // Delivered ONCE from the untouched whole-file fallback; speculative prefix never duplicated
        assertEquals(listOf("whole-file first whole-file second"), listener.delivered.toList())
        assertEquals("expected incremental VAD + fallback VAD", 2, vads.size)
        assertEquals(1, vads[0].closeCount.get())
        assertEquals(1, vads[1].closeCount.get())
        assertFalse(file.exists())
    }

    // --- 7. Ineligible routes unchanged (cloud, cloud-live, streaming preview, silence auto-stop) ---

    @Test
    fun `cloud route does not engage incremental decode and delivers via normal cloud batch path`() {
        installLocalModel()
        installVadModel()
        val base = batchServer.url("/v1").toString().trimEnd('/')
        ProviderChainStore.save(
            app,
            ProviderChain(
                listOf(
                    ProviderChainEntry(
                        ProviderKind.OPENAI,
                        "gpt-5.4-mini",
                        baseUrlOverride = base,
                        transcriptionModel = "gpt-transcribe",
                    ),
                ),
            ),
        )
        ProviderCredentialStore.setLegacyByKind(app, ProviderKind.OPENAI, "test-key")
        batchServer.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse =
                MockResponse.Builder().body(JSONObject().put("text", "cloud batch transcript").toString()).build()
        }
        app.getSharedPreferences("ramblr", Context.MODE_PRIVATE).edit()
            .putBoolean("use_local", false)
            .commit()
        PostProcessingToggle.setEnabled(app, false)

        val vadCreates = AtomicInteger(0)
        val hooks = TranscriberHooks(
            createLocal = { _, _ -> allocateWithoutConstructor(LocalTranscriber::class.java) },
            releaseLocal = {},
            createVad = {
                vadCreates.incrementAndGet()
                ScriptedVad()
            },
        )
        val rt = DictationRuntime(
            app,
            listener,
            leaseRegistry,
            transcriberHooks = hooks,
            engineFactory = { cacheDir, stateMachine ->
                FakeRecordingEngine(cacheDir, stateMachine).also { engines += it }
            },
        ).also { runtime = it }

        val pcm = pcmBytes(20_000)
        val file = writePcmFile(pcm)
        rt.onTap()
        engines.last().streamChunks(pcm)
        rt.onTap()
        engines.last().finishRecording(file)
        awaitDeliveryCount(1)
        awaitIdle(rt)

        assertEquals(listOf("cloud batch transcript"), listener.delivered.toList())
        assertEquals("cloud route must never instantiate incremental VAD", 0, vadCreates.get())
    }

    @Test
    fun `cloud-live route does not engage incremental decode`() {
        installLocalModel()
        installVadModel()
        val liveFactory = FakeCloudLiveFactory()
        val vadCreates = AtomicInteger(0)
        val hooks = TranscriberHooks(
            createLocal = { _, _ -> allocateWithoutConstructor(LocalTranscriber::class.java) },
            releaseLocal = {},
            createVad = {
                vadCreates.incrementAndGet()
                ScriptedVad()
            },
        )
        val rt = DictationRuntime(
            app,
            listener,
            leaseRegistry,
            cloudLiveFactory = { liveFactory },
            transcriberHooks = hooks,
            engineFactory = { cacheDir, stateMachine ->
                FakeRecordingEngine(cacheDir, stateMachine).also { engines += it }
            },
        ).also { runtime = it }
        rt.initLocalModel()

        val pcm = pcmBytes(20_000)
        val file = writePcmFile(pcm)
        rt.onTap()
        engines.last().streamChunks(pcm)
        assertEquals("cloud-live route must not start incremental VAD during recording", 0, vadCreates.get())
        rt.onTap()
        engines.last().finishRecording(file)
        liveFactory.sessions.single().succeed("live transcript")
        awaitDeliveryCount(1)
        awaitIdle(rt)

        assertEquals(listOf("live transcript"), listener.delivered.toList())
        assertEquals(0, vadCreates.get())
    }

    @Test
    fun `streaming-preview route does not engage incremental decode and runs normal post-stop decode`() {
        installLocalModel()
        installVadModel()
        installStreamingModel()
        app.getSharedPreferences("ramblr", Context.MODE_PRIVATE).edit()
            .putBoolean("use_local", true)
            .putBoolean("streaming_preview_enabled", true)
            .commit()

        val vadCreates = AtomicInteger(0)
        val streamingChunks = AtomicInteger(0)
        val hooks = TranscriberHooks(
            createLocal = { _, _ -> allocateWithoutConstructor(LocalTranscriber::class.java) },
            releaseLocal = {},
            decodeLocal = { _, _, _ -> "post-stop with preview" },
            createStreaming = { _, _ -> allocateWithoutConstructor(StreamingTranscriber::class.java) },
            releaseStreaming = {},
            beginStreamingSession = {},
            acceptStreamingChunk = { _, _, _ ->
                streamingChunks.incrementAndGet()
                "live partial"
            },
            endStreamingSession = {},
            createVad = {
                vadCreates.incrementAndGet()
                ScriptedVad(
                    flushSpec = ScriptedVad.SegmentSpec(emitAfterWindow = -1, startSample = 1_024, lengthSamples = 4_096),
                )
            },
        )
        val rt = DictationRuntime(
            app,
            listener,
            leaseRegistry,
            transcriberHooks = hooks,
            engineFactory = { cacheDir, stateMachine ->
                FakeRecordingEngine(cacheDir, stateMachine).also { engines += it }
            },
        ).also { runtime = it }
        rt.initLocalModel()
        rt.initStreamingModel()

        val pcm = pcmBytes(20_000)
        val file = writePcmFile(pcm)
        rt.onTap()
        engines.last().streamChunks(pcm)
        assertTrue("streaming preview must receive chunks", streamingChunks.get() > 0)
        assertEquals("streaming-preview route must not create incremental VAD during recording", 0, vadCreates.get())

        rt.onTap()
        engines.last().finishRecording(file)
        awaitDeliveryCount(1)
        awaitIdle(rt)

        assertEquals(listOf("post-stop with preview"), listener.delivered.toList())
        assertEquals("only post-stop VAD should be created", 1, vadCreates.get())
    }

    @Test
    fun `silence-auto-stop route does not engage incremental decode and runs normal post-stop decode`() {
        installLocalModel()
        installVadModel()
        SilenceAutoStopToggle.setEnabled(app, true)

        val vadCreates = AtomicInteger(0)
        val fakeAutoStop = FakeSilenceAutoStop()
        val hooks = TranscriberHooks(
            createLocal = { _, _ -> allocateWithoutConstructor(LocalTranscriber::class.java) },
            releaseLocal = {},
            decodeLocal = { _, _, _ -> "post-stop silence route" },
            createVad = {
                vadCreates.incrementAndGet()
                ScriptedVad(
                    flushSpec = ScriptedVad.SegmentSpec(emitAfterWindow = -1, startSample = 1_024, lengthSamples = 4_096),
                )
            },
            createSilenceAutoStop = { _, _, _ -> fakeAutoStop },
        )
        val rt = DictationRuntime(
            app,
            listener,
            leaseRegistry,
            transcriberHooks = hooks,
            engineFactory = { cacheDir, stateMachine ->
                FakeRecordingEngine(cacheDir, stateMachine).also { engines += it }
            },
        ).also { runtime = it }
        rt.initLocalModel()

        val pcm = pcmBytes(20_000)
        val file = writePcmFile(pcm)
        rt.onTap()
        engines.last().streamChunks(pcm)
        assertTrue("silence auto-stop must receive chunks", fakeAutoStop.chunksReceived.get() > 0)
        assertEquals("silence-auto-stop route must not create incremental VAD during recording", 0, vadCreates.get())

        rt.onTap()
        engines.last().finishRecording(file)
        awaitDeliveryCount(1)
        awaitIdle(rt)

        assertEquals(listOf("post-stop silence route"), listener.delivered.toList())
        assertEquals(1, fakeAutoStop.releaseCount.get())
        assertEquals("only post-stop VAD should be created", 1, vadCreates.get())
    }

    // --- 8. Model not loaded / still downloading (skips incremental, normal path) ---

    @Test
    fun `model installed but not loaded at recording start skips incremental and loads on demand at stop`() {
        installLocalModel()
        installVadModel()
        val vadCreates = AtomicInteger(0)
        val localCreates = AtomicInteger(0)

        val hooks = TranscriberHooks(
            createLocal = { _, _ ->
                localCreates.incrementAndGet()
                allocateWithoutConstructor(LocalTranscriber::class.java)
            },
            releaseLocal = {},
            decodeLocal = { _, _, _ -> "loaded on demand" },
            createVad = {
                vadCreates.incrementAndGet()
                ScriptedVad(
                    flushSpec = ScriptedVad.SegmentSpec(emitAfterWindow = -1, startSample = 1_024, lengthSamples = 4_096),
                )
            },
        )
        val rt = DictationRuntime(
            app,
            listener,
            leaseRegistry,
            transcriberHooks = hooks,
            engineFactory = { cacheDir, stateMachine ->
                FakeRecordingEngine(cacheDir, stateMachine).also { engines += it }
            },
        ).also { runtime = it }
        // Deliberately do NOT call rt.initLocalModel() before recording starts.

        val pcm = pcmBytes(20_000)
        val file = writePcmFile(pcm)
        rt.onTap()
        engines.last().streamChunks(pcm)
        assertEquals("must skip incremental when model is not loaded yet", 0, vadCreates.get())

        rt.onTap()
        engines.last().finishRecording(file)
        awaitDeliveryCount(1)
        awaitIdle(rt)

        assertEquals(listOf("loaded on demand"), listener.delivered.toList())
        assertEquals(1, localCreates.get())
        assertEquals("normal post-stop segmented decode ran", 1, vadCreates.get())
    }

    @Test
    fun `model not installed or still downloading skips incremental and runs normal unavailable path`() {
        // No local model installed; VAD is present so the missing local model is the sole reason to skip.
        installVadModel()
        val vadCreates = AtomicInteger(0)

        val hooks = TranscriberHooks(
            createLocal = { _, _ -> null },
            releaseLocal = {},
            createVad = {
                vadCreates.incrementAndGet()
                ScriptedVad()
            },
        )
        val rt = DictationRuntime(
            app,
            listener,
            leaseRegistry,
            transcriberHooks = hooks,
            engineFactory = { cacheDir, stateMachine ->
                FakeRecordingEngine(cacheDir, stateMachine).also { engines += it }
            },
        ).also { runtime = it }

        val pcm = pcmBytes(20_000)
        val file = writePcmFile(pcm)
        rt.onTap()
        engines.last().streamChunks(pcm)
        assertEquals("must not start incremental decode when model is unavailable", 0, vadCreates.get())

        rt.onTap()
        engines.last().finishRecording(file)
        awaitIdle(rt)

        assertTrue(listener.delivered.isEmpty())
        assertEquals(0, vadCreates.get())
        assertFalse(file.exists())
        assertEquals(JobStatus.FAILED, AudioJobs.store(app).all().single().status)
        assertEquals(
            FinishedDictation.savedWithReason(LocalModelUnavailability.NOT_INSTALLED),
            ShadowToast.getTextOfLatestToast(),
        )
    }

    // --- 9. Low-memory trim (onTrimMemory) during recording ---

    @Test
    fun `onTrimMemory during recording aborts incremental, reloads on stop, and delivers via whole-file fallback`() {
        installLocalModel()
        installVadModel()
        val localCreated = Collections.synchronizedList(mutableListOf<LocalTranscriber>())
        val localReleased = Collections.synchronizedList(mutableListOf<LocalTranscriber>())
        val vads = Collections.synchronizedList(mutableListOf<ScriptedVad>())
        val seg0PreStopDone = CountDownLatch(1)
        val trimReleaseDone = CountDownLatch(1)
        val decodedBy = Collections.synchronizedList(mutableListOf<LocalTranscriber>())

        val hooks = TranscriberHooks(
            createLocal = { _, _ ->
                allocateWithoutConstructor(LocalTranscriber::class.java).also { localCreated += it }
            },
            releaseLocal = {
                localReleased += it
                trimReleaseDone.countDown()
            },
            decodeLocal = { transcriber, _, _ ->
                decodedBy += transcriber
                if (transcriber === localCreated.first()) {
                    seg0PreStopDone.countDown()
                    "pre-trim-speculative"
                } else {
                    "post-trim-fallback"
                }
            },
            createVad = {
                ScriptedVad(
                    scriptedSegments = listOf(ScriptedVad.SegmentSpec(emitAfterWindow = 4, startSample = 0, lengthSamples = 2_048)),
                ).also { vads += it }
            },
        )
        val rt = DictationRuntime(
            app,
            listener,
            leaseRegistry,
            transcriberHooks = hooks,
            engineFactory = { cacheDir, stateMachine ->
                FakeRecordingEngine(cacheDir, stateMachine).also { engines += it }
            },
        ).also { runtime = it }
        rt.initLocalModel()
        assertEquals(1, localCreated.size)

        val pcm = pcmBytes(20_000)
        val file = writePcmFile(pcm)
        rt.onTap()
        val splitBytes = 6 * 512 * 2
        engines.last().streamChunks(pcm, fromByte = 0, toByte = splitBytes)
        assertTrue("seg 0 should decode before trim", seg0PreStopDone.await(5, TimeUnit.SECONDS))

        // Low-memory trim hits mid-recording
        rt.onTrimMemory(ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW)
        assertTrue("trim must release the old recognizer off-main", trimReleaseDone.await(5, TimeUnit.SECONDS))
        assertEquals(1, localReleased.size)
        val vadCloseDeadline = System.currentTimeMillis() + 3_000
        while (vads[0].closeCount.get() == 0 && System.currentTimeMillis() < vadCloseDeadline) Thread.sleep(10)
        assertEquals("speculative VAD must close promptly on trim", 1, vads[0].closeCount.get())

        // Recording continues and stops cleanly
        engines.last().streamChunks(pcm, fromByte = splitBytes, toByte = pcm.size)
        rt.onTap()
        engines.last().finishRecording(file)
        awaitDeliveryCount(1)
        awaitIdle(rt)

        assertEquals(listOf("post-trim-fallback"), listener.delivered.toList())
        assertEquals("model must reload for whole-file fallback", 2, localCreated.size)
        assertEquals("fallback must run with the freshly reloaded recognizer", localCreated.last(), decodedBy.last())
        assertEquals(2, vads.size)
        assertEquals(1, vads[0].closeCount.get())
        assertEquals(1, vads[1].closeCount.get())
    }

    @Test
    fun `onTrimMemory release racing after stop still reloads and delivers without crashing`() {
        installLocalModel()
        installVadModel()
        val localCreated = Collections.synchronizedList(mutableListOf<LocalTranscriber>())
        val localReleased = Collections.synchronizedList(mutableListOf<LocalTranscriber>())
        val pendingOffMain = Collections.synchronizedList(mutableListOf<() -> Unit>())
        val vadCreates = AtomicInteger(0)
        val incrementalVadCreated = CountDownLatch(1)
        val racedReleaseTriggered = AtomicBoolean(false)

        val hooks = TranscriberHooks(
            createLocal = { _, _ ->
                allocateWithoutConstructor(LocalTranscriber::class.java).also { localCreated += it }
            },
            releaseLocal = { localReleased += it },
            decodeLocal = { transcriber, _, _ ->
                if (transcriber === localCreated.first()) "old-model" else "race-recovered-fallback"
            },
            // Hold off-main trim release so we can run it at the exact worst-case race point
            // (after awaitLocalTranscriber saw the old model, right before fallback decode uses it).
            runOffMain = { work -> pendingOffMain += work },
            createVad = {
                val count = vadCreates.incrementAndGet()
                if (count == 1) {
                    incrementalVadCreated.countDown()
                } else if (count == 2 && racedReleaseTriggered.compareAndSet(false, true)) {
                    while (pendingOffMain.isNotEmpty()) {
                        pendingOffMain.removeAt(0)()
                    }
                }
                ScriptedVad(
                    flushSpec = ScriptedVad.SegmentSpec(emitAfterWindow = -1, startSample = 1_024, lengthSamples = 4_096),
                )
            },
        )
        val rt = DictationRuntime(
            app,
            listener,
            leaseRegistry,
            transcriberHooks = hooks,
            engineFactory = { cacheDir, stateMachine ->
                FakeRecordingEngine(cacheDir, stateMachine).also { engines += it }
            },
        ).also { runtime = it }
        rt.initLocalModel()

        val pcm = pcmBytes(20_000)
        val file = writePcmFile(pcm)
        rt.onTap()
        assertTrue("incremental worker must create its VAD before trim", incrementalVadCreated.await(5, TimeUnit.SECONDS))
        engines.last().streamChunks(pcm, fromByte = 0, toByte = 4 * 512 * 2)

        // Trim fires mid-recording, but its off-main release is delayed until fallback VAD setup
        rt.onTrimMemory(ComponentCallbacks2.TRIM_MEMORY_BACKGROUND)
        assertEquals(1, pendingOffMain.size)

        engines.last().streamChunks(pcm, fromByte = 4 * 512 * 2, toByte = pcm.size)
        rt.onTap()
        engines.last().finishRecording(file)
        awaitDeliveryCount(1)
        awaitIdle(rt)

        assertTrue("raced release must have executed right before fallback decode", racedReleaseTriggered.get())
        assertEquals(1, localReleased.size)
        assertEquals(2, localCreated.size)
        assertEquals(listOf("race-recovered-fallback"), listener.delivered.toList())
    }

    @Test
    fun `onTrimMemory UI_HIDDEN during recording does not abort incremental decode`() {
        installLocalModel()
        installVadModel()
        val vadCreates = AtomicInteger(0)
        val localReleased = AtomicInteger(0)

        val hooks = TranscriberHooks(
            createLocal = { _, _ -> allocateWithoutConstructor(LocalTranscriber::class.java) },
            releaseLocal = { localReleased.incrementAndGet() },
            decodeLocal = { _, _, _ -> "still incremental" },
            createVad = {
                vadCreates.incrementAndGet()
                ScriptedVad(
                    flushSpec = ScriptedVad.SegmentSpec(emitAfterWindow = -1, startSample = 1_024, lengthSamples = 4_096),
                )
            },
        )
        val rt = DictationRuntime(
            app,
            listener,
            leaseRegistry,
            transcriberHooks = hooks,
            engineFactory = { cacheDir, stateMachine ->
                FakeRecordingEngine(cacheDir, stateMachine).also { engines += it }
            },
        ).also { runtime = it }
        rt.initLocalModel()

        val pcm = pcmBytes(20_000)
        val file = writePcmFile(pcm)
        rt.onTap()
        engines.last().streamChunks(pcm, fromByte = 0, toByte = 4 * 512 * 2)

        rt.onTrimMemory(ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN)

        engines.last().streamChunks(pcm, fromByte = 4 * 512 * 2, toByte = pcm.size)
        rt.onTap()
        engines.last().finishRecording(file)
        awaitDeliveryCount(1)
        awaitIdle(rt)

        assertEquals(0, localReleased.get())
        assertEquals("UI_HIDDEN must not force fallback", 1, vadCreates.get())
        assertEquals(listOf("still incremental"), listener.delivered.toList())
    }

    @Test
    fun `VAD init failure fallback records non-negative localPcmAndVadMs in pipeline benchmark`() {
        installLocalModel()
        installVadModel()
        val vadCreates = AtomicInteger(0)
        val incrementalVadAttempted = CountDownLatch(1)

        val hooks = TranscriberHooks(
            createLocal = { _, _ -> allocateWithoutConstructor(LocalTranscriber::class.java) },
            releaseLocal = {},
            decodeLocal = { _, _, _ ->
                android.os.SystemClock.sleep(25)
                "unsegmented fallback ok"
            },
            createVad = {
                if (vadCreates.incrementAndGet() == 1) incrementalVadAttempted.countDown()
                null
            },
        )
        val rt = DictationRuntime(
            app,
            listener,
            leaseRegistry,
            transcriberHooks = hooks,
            engineFactory = { cacheDir, stateMachine ->
                FakeRecordingEngine(cacheDir, stateMachine).also { engines += it }
            },
        ).also { runtime = it }
        rt.initLocalModel()

        val pcm = pcmBytes(20_000)
        val file = writePcmFile(pcm)
        rt.onTap()
        assertTrue("incremental worker must attempt VAD init before stop", incrementalVadAttempted.await(5, TimeUnit.SECONDS))
        engines.last().streamChunks(pcm)
        rt.onTap()
        engines.last().finishRecording(file)
        awaitDeliveryCount(1)
        awaitIdle(rt)

        assertEquals(listOf("unsegmented fallback ok"), listener.delivered.toList())
        assertEquals("expected incremental VAD attempt + fallback VAD attempt", 2, vadCreates.get())

        val lines = awaitBenchmarkLines(2)
        val pipelineLine = lines.firstOrNull { !it.isNull("pipeline") }
        assertNotNull("expected a pipeline benchmark line", pipelineLine)
        val pipeline = pipelineLine!!.getJSONObject("pipeline")
        assertFalse("expected localDecodeMs on unsegmented fallback", pipeline.isNull("localDecodeMs"))
        assertTrue("expected positive localDecodeMs", pipeline.getLong("localDecodeMs") >= 25L)
        assertFalse("expected localPcmAndVadMs on unsegmented fallback", pipeline.isNull("localPcmAndVadMs"))
        assertTrue(
            "localPcmAndVadMs must be non-negative on FALLBACK_VAD_INIT_FAILED, got ${pipeline.getLong("localPcmAndVadMs")}",
            pipeline.getLong("localPcmAndVadMs") >= 0L,
        )
    }

    @Test
    fun `onTrimMemory during reconciliation after onFinished aborts incremental session and falls back`() {
        installLocalModel()
        installVadModel()
        val localCreated = Collections.synchronizedList(mutableListOf<LocalTranscriber>())
        val localReleased = Collections.synchronizedList(mutableListOf<LocalTranscriber>())
        val pendingOffMain = Collections.synchronizedList(mutableListOf<() -> Unit>())
        val offMainSubmissions = AtomicInteger(0)
        val trimReleaseQueued = CountDownLatch(1)
        val vads = Collections.synchronizedList(mutableListOf<ScriptedVad>())
        val seg0Started = CountDownLatch(1)
        val releaseSeg0 = CountDownLatch(1)
        val vad0Closed = CountDownLatch(1)
        val oldModelUnexpectedDecodes = AtomicInteger(0)
        val oldModelDecodeCalls = AtomicInteger(0)
        val trimReleaseRan = AtomicBoolean(false)

        val hooks = TranscriberHooks(
            createLocal = { _, _ ->
                allocateWithoutConstructor(LocalTranscriber::class.java).also { localCreated += it }
            },
            releaseLocal = { localReleased += it },
            decodeLocal = { transcriber, _, _ ->
                if (transcriber === localCreated.first()) {
                    if (oldModelDecodeCalls.getAndIncrement() == 0) {
                        seg0Started.countDown()
                        assertTrue(releaseSeg0.await(5, TimeUnit.SECONDS))
                        "old-seg-0"
                    } else {
                        oldModelUnexpectedDecodes.incrementAndGet()
                        "unexpected-old-eos-seg"
                    }
                } else {
                    "post-reconcile-trim-fallback"
                }
            },
            runOffMain = { work ->
                offMainSubmissions.incrementAndGet()
                pendingOffMain += work
                trimReleaseQueued.countDown()
            },
            createVad = {
                val vad = if (vads.isEmpty()) {
                    ScriptedVad(
                        scriptedSegments = listOf(ScriptedVad.SegmentSpec(emitAfterWindow = 4, startSample = 0, lengthSamples = 2_048)),
                        flushSpec = ScriptedVad.SegmentSpec(emitAfterWindow = -1, startSample = 8_192, lengthSamples = 2_048),
                        onClose = { vad0Closed.countDown() },
                    )
                } else {
                    ScriptedVad(
                        flushSpec = ScriptedVad.SegmentSpec(emitAfterWindow = -1, startSample = 8_192, lengthSamples = 2_048),
                    )
                }
                vads += vad
                if (vads.size == 2 && trimReleaseRan.compareAndSet(false, true)) {
                    assertTrue("trim release must be queued before fallback runs", trimReleaseQueued.await(5, TimeUnit.SECONDS))
                    while (pendingOffMain.isNotEmpty()) {
                        pendingOffMain.removeAt(0)()
                    }
                }
                vad
            },
        )
        val rt = DictationRuntime(
            app,
            listener,
            leaseRegistry,
            transcriberHooks = hooks,
            engineFactory = { cacheDir, stateMachine ->
                FakeRecordingEngine(cacheDir, stateMachine).also { engines += it }
            },
        ).also { runtime = it }
        rt.initLocalModel()

        val pcm = pcmBytes(20_000)
        val file = writePcmFile(pcm)
        rt.onTap()
        engines.last().streamChunks(pcm)
        assertTrue("seg 0 must be in flight before stop", seg0Started.await(5, TimeUnit.SECONDS))

        // Stop and finish recording so onFinished has already run and reconciliation is active.
        rt.onTap()
        engines.last().finishRecording(file)

        // Trim fires during reconciliation (after onFinished) while the off-main model release is
        // still deferred; only keeping activeIncrementalSession set past onFinished aborts here.
        rt.onTrimMemory(ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW)
        assertEquals(1, offMainSubmissions.get())

        releaseSeg0.countDown()
        awaitDeliveryCount(1)
        awaitIdle(rt)

        assertTrue("aborted incremental VAD must close", vad0Closed.await(5, TimeUnit.SECONDS))
        assertTrue("deferred trim release must have run for fallback", trimReleaseRan.get())
        assertEquals("aborted incremental session must not decode EOS segment on old model", 0, oldModelUnexpectedDecodes.get())
        assertEquals(1, localReleased.size)
        assertEquals(2, localCreated.size)
        assertEquals(2, vads.size)
        assertEquals(1, vads[0].closeCount.get())
        assertEquals(1, vads[1].closeCount.get())
        assertEquals(listOf("post-reconcile-trim-fallback"), listener.delivered.toList())
    }
}
