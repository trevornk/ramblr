package com.trevornk.ramblr

import android.content.SharedPreferences
import java.io.File
import java.io.StringReader
import java.io.StringWriter
import java.nio.file.Files
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.abs
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pure JVM unit tests for incremental completed-segment local transcription (#440):
 *  - Production default-on configuration (no prefs needed) and bench-only A/B override & telemetry gating
 *  - Exact 1.1.1 PCM byte-to-float, 512-sample VAD window, 900 ms pre-roll, quiet Parakeet gain,
 *    ordering, and SegmentedTranscript.join parity
 *  - Stop while a segment is actively decoding, last segment and tail audio near end of recording
 *  - Queue overflow, speculative failure, VAD init failure, model swap, byte mismatch, boundary
 *    invariant failure, and cancellation fallbacks
 *  - Short paths (silence-only, single EOS-flushed segment)
 *  - CaptureStatsAccumulator counters & BenchmarkLogger localBench JSONL schema
 */
class IncrementalLocalDecodeTest {

    // --- helpers ---

    private class FakeClosableVad(
        private val windowSize: Int = 512,
        /** Emits a segment of length `windowSize * lenWindows` starting at `startWindow * windowSize`
         *  immediately after window index `emitAfterWindow` is accepted. */
        private val scriptedSegments: List<ScriptedSegment> = emptyList(),
        private val flushSegmentSpec: ScriptedSegment? = null,
        private val onWindowAccepted: ((Int) -> Unit)? = null,
        private val onClosed: (() -> Unit)? = null,
    ) : ClosableVadHandle {
        data class ScriptedSegment(
            val emitAfterWindow: Int,
            val startSample: Int,
            val lengthSamples: Int,
        )

        val windows = mutableListOf<FloatArray>()
        val allSamples = mutableListOf<Float>()
        var flushed = false
            private set
        val closeCount = AtomicInteger(0)

        private val queue = ArrayDeque<VadSegment>()

        override fun acceptWaveform(samples: FloatArray) {
            val copy = samples.copyOf()
            windows += copy
            for (s in copy) allSamples += s
            val windowIndex = windows.size - 1
            for (spec in scriptedSegments) {
                if (spec.emitAfterWindow == windowIndex) {
                    queue.addLast(sliceSegment(spec))
                }
            }
            onWindowAccepted?.invoke(windowIndex)
        }

        override fun isEmpty(): Boolean = queue.isEmpty()
        override fun front(): VadSegment = queue.first()
        override fun pop() { queue.removeFirst() }

        override fun flush() {
            flushed = true
            flushSegmentSpec?.let { queue.addLast(sliceSegment(it)) }
        }

        override fun close() {
            closeCount.incrementAndGet()
            onClosed?.invoke()
        }

        private fun sliceSegment(spec: ScriptedSegment): VadSegment {
            val end = minOf(spec.startSample + spec.lengthSamples, allSamples.size)
            val arr = FloatArray((end - spec.startSample).coerceAtLeast(0)) { i ->
                allSamples[spec.startSample + i]
            }
            return VadSegment(spec.startSample, arr)
        }
    }

    @Suppress("UNCHECKED_CAST")
    private fun fakeLocalTranscriber(): LocalTranscriber {
        val field = Class.forName("sun.misc.Unsafe").getDeclaredField("theUnsafe").apply { isAccessible = true }
        val unsafe = field.get(null)
        return unsafe.javaClass.getMethod("allocateInstance", Class::class.java)
            .invoke(unsafe, LocalTranscriber::class.java) as LocalTranscriber
    }

    private fun fakePrefs(values: Map<String, Any?> = emptyMap()): SharedPreferences {
        val map = values.toMutableMap()
        return object : SharedPreferences {
            override fun getAll(): MutableMap<String, *> = map
            override fun getString(key: String?, defValue: String?): String? = map[key] as? String ?: defValue
            override fun getStringSet(key: String?, defValues: MutableSet<String>?): MutableSet<String>? = defValues
            override fun getInt(key: String?, defValue: Int): Int = map[key] as? Int ?: defValue
            override fun getLong(key: String?, defValue: Long): Long = map[key] as? Long ?: defValue
            override fun getFloat(key: String?, defValue: Float): Float = map[key] as? Float ?: defValue
            override fun getBoolean(key: String?, defValue: Boolean): Boolean = map[key] as? Boolean ?: defValue
            override fun contains(key: String?): Boolean = map.containsKey(key)
            override fun edit(): SharedPreferences.Editor = throw UnsupportedOperationException()
            override fun registerOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) {}
            override fun unregisterOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) {}
        }
    }

    private fun pcm16Bytes(samples: ShortArray): ByteArray {
        val bytes = ByteArray(samples.size * 2)
        for (i in samples.indices) {
            val s = samples[i].toInt()
            bytes[i * 2] = (s and 0xFF).toByte()
            bytes[i * 2 + 1] = ((s shr 8) and 0xFF).toByte()
        }
        return bytes
    }

    private fun withTempFile(block: (File) -> Unit) {
        val f = Files.createTempFile("inc-decode-test-", ".pcm").toFile()
        try { block(f) } finally { f.delete() }
    }

    // --- 1. Production default-on config & bench-only A/B + telemetry gating ---

    @Test
    fun `production builds enable incremental decode by default with no prefs and keep bench telemetry off`() {
        val emptyPrefs = fakePrefs()
        val prefsFalse = fakePrefs(mapOf(IncrementalLocalDecodeConfig.PREF_KEY to false))

        assertFalse(IncrementalLocalDecodeConfig.isBenchBuild(isDebug = false, isLocalBench440 = false))
        assertFalse(IncrementalLocalDecodeConfig.isBenchBuild(isDebug = true, isLocalBench440 = false))
        assertFalse(IncrementalLocalDecodeConfig.isBenchBuild(isDebug = false, isLocalBench440 = true))

        assertTrue(
            IncrementalLocalDecodeConfig.isEnabled(
                prefs = emptyPrefs,
                isDebug = false,
                isLocalBench440 = false,
            ),
        )
        assertTrue(
            IncrementalLocalDecodeConfig.isEnabled(
                prefs = emptyPrefs,
                isDebug = true,
                isLocalBench440 = false,
            ),
        )
        // Production builds ignore the bench A/B disable pref.
        assertTrue(
            IncrementalLocalDecodeConfig.isEnabled(
                prefs = prefsFalse,
                isDebug = false,
                isLocalBench440 = false,
            ),
        )
        assertTrue(
            IncrementalLocalDecodeConfig.isEnabled(
                prefs = prefsFalse,
                isDebug = true,
                isLocalBench440 = false,
            ),
        )
    }

    @Test
    fun `bench debug build defaults to enabled and honors explicit pref override for A B runs`() {
        val emptyPrefs = fakePrefs()
        val prefsFalse = fakePrefs(mapOf(IncrementalLocalDecodeConfig.PREF_KEY to false))
        val prefsTrue = fakePrefs(mapOf(IncrementalLocalDecodeConfig.PREF_KEY to true))

        assertTrue(IncrementalLocalDecodeConfig.isBenchBuild(isDebug = true, isLocalBench440 = true))
        assertTrue(IncrementalLocalDecodeConfig.isEnabled(emptyPrefs, isDebug = true, isLocalBench440 = true))
        assertFalse(IncrementalLocalDecodeConfig.isEnabled(prefsFalse, isDebug = true, isLocalBench440 = true))
        assertTrue(IncrementalLocalDecodeConfig.isEnabled(prefsTrue, isDebug = true, isLocalBench440 = true))
    }

    // --- 2. PCM byte-to-float parity (including odd-length chunks and trailing odd byte) ---

    @Test
    fun `Pcm16StreamDecoder matches PcmFileBuffer bit-for-bit across arbitrary and odd chunk boundaries`() {
        withTempFile { file ->
            val samples = ShortArray(20_123) { i -> ((i * 73 - 15000) % 32767).toShort() }
            val pcm = pcm16Bytes(samples) + byteArrayOf(0x5A) // include dangling odd byte at EOS
            file.writeBytes(pcm)

            val expected = PcmFileBuffer.readAsFloatArray(file)
            val fromForEach = mutableListOf<Float>()
            PcmFileBuffer.forEachChunk(file, LocalTranscriber.SEGMENT_READ_CHUNK_SAMPLES) { chunk ->
                for (f in chunk) fromForEach += f
            }

            // Feed through Pcm16StreamDecoder using prime and odd chunk sizes so 16-bit samples
            // regularly straddle chunk boundaries.
            val chunkSizes = intArrayOf(1, 3, 7, 15, 639, 1280, 1777, 3585, 2, 513)
            val decoder = Pcm16StreamDecoder()
            val streamed = mutableListOf<Float>()
            var offset = 0
            var step = 0
            while (offset < pcm.size) {
                val len = minOf(chunkSizes[step % chunkSizes.size], pcm.size - offset)
                val slice = pcm.copyOfRange(offset, offset + len)
                for (f in decoder.decode(slice)) streamed += f
                offset += len
                step++
            }

            assertEquals(pcm.size.toLong(), decoder.bytesDecoded)
            assertEquals(expected.size, streamed.size)
            assertArrayEquals(expected, streamed.toFloatArray(), 0f)
            assertArrayEquals(expected, fromForEach.toFloatArray(), 0f)
        }
    }

    // --- 3. Exact 1.1.1 parity: VAD windows, 900 ms pre-roll, quiet Parakeet gain, ordering & join ---

    @Test
    fun `incremental decode matches 1_1_1 post-stop decode bit-for-bit for 900ms pre-roll and quiet Parakeet gain`() {
        withTempFile { file ->
            // 3.5 seconds of quiet speech-like PCM (amplitude ~300/32768 -> RMS ~0.0065 < 0.04 target,
            // so bounded quiet Parakeet gain MUST boost each segment identically without mutating VAD history).
            val totalSamples = 56_000 // 109 full 512-sample windows + 192 trailing samples (zero-padded at EOS)
            val shorts = ShortArray(totalSamples) { i ->
                val v = ((i % 40) - 20) * 15 // peak 300, quiet RMS
                v.toShort()
            }
            val pcm = pcm16Bytes(shorts)
            file.writeBytes(pcm)

            // Script 3 segments:
            //  - Seg 0: starts at 16_000 (1.0s), len 4_000, closes at window 45 -> gets full 900ms (14_400) pre-roll [1600..16000)
            //  - Seg 1: starts at 24_000 (1.5s), len 6_000, closes at window 65 -> pre-roll clamped at Seg 0 end (20_000), i.e. [20000..24000)
            //  - Seg 2: starts at 48_000 (3.0s), len 8_000, flushed at EOS -> gets full 900ms (14_400) pre-roll [33600..48000)
            val scripted = listOf(
                FakeClosableVad.ScriptedSegment(emitAfterWindow = 45, startSample = 16_000, lengthSamples = 4_000),
                FakeClosableVad.ScriptedSegment(emitAfterWindow = 65, startSample = 24_000, lengthSamples = 6_000),
            )
            val flushSpec = FakeClosableVad.ScriptedSegment(emitAfterWindow = -1, startSample = 48_000, lengthSamples = 8_000)

            // Reference 1.1.1 post-stop path
            val refVad = FakeClosableVad(scriptedSegments = scripted, flushSegmentSpec = flushSpec)
            val refInputs = mutableListOf<FloatArray>()
            val refText = LocalTranscriber.decodeSegments(
                file = file,
                vad = refVad,
                sampleRate = 16_000,
                chunkSamples = LocalTranscriber.SEGMENT_READ_CHUNK_SAMPLES,
                prerecordedLive = true,
                isParakeet = true,
            ) { seg ->
                refInputs += seg.copyOf()
                "  seg-${refInputs.size - 1}-len${seg.size}  "
            }

            // Incremental completed-segment path with varied/odd AudioRecord-like chunk sizes
            // Wait on window 66 (the window right after seg 1's emission at window 65), not on the
            // decodeSegment callback: the pre-stop/in-flight classification happens in
            // handleEmittedSegment only after decodeSegment returns, so counting down inside the
            // callback races markStopRequested(). Window 66 is accepted only after the serial
            // worker has fully returned from handleEmittedSegment(seg 1) (seg 0 precedes it).
            val preStopTwoAccounted = CountDownLatch(1)
            val incVad = FakeClosableVad(
                scriptedSegments = scripted,
                flushSegmentSpec = flushSpec,
                onWindowAccepted = { idx -> if (idx == 66) preStopTwoAccounted.countDown() },
            )
            val incInputs = Collections.synchronizedList(mutableListOf<FloatArray>())
            val transcriber = fakeLocalTranscriber()
            val lease = DictationSessionLease(1L)
            val clock = AtomicLong(1_000L)
            val session = IncrementalLocalDecodeSession(
                lease = lease,
                expectedTranscriber = transcriber,
                prerecordedLive = true,
                isParakeet = true,
                sampleRate = 16_000,
                createVad = { incVad },
                decodeSegment = { seg, _ ->
                    val idx = incInputs.size
                    incInputs += seg.copyOf()
                    clock.addAndGet(15L)
                    "  seg-$idx-len${seg.size}  "
                },
                clockMs = { clock.get() },
            )

            val worker = IncrementalLocalDecodeWorker()
            assertTrue(worker.submit(Runnable { session.runWorker() }))
            try {
                // Stream first ~70% of audio (enough for seg 0 & seg 1 to close pre-stop) in uneven/odd chunks
                val splitByte = 75_001 // odd byte offset!
                val chunkSizes = intArrayOf(1280, 1777, 641, 3584)
                var pos = 0
                var step = 0
                while (pos < splitByte) {
                    val len = minOf(chunkSizes[step % chunkSizes.size], splitByte - pos)
                    val reusable = ByteArray(4096)
                    System.arraycopy(pcm, pos, reusable, 0, len)
                    session.offerPcm(reusable, len)
                    reusable.fill(0x7F) // prove capture buffer reuse cannot corrupt queued audio
                    pos += len
                    step++
                }

                // Wait for the 2 pre-stop segments to finish decoding while still "recording"
                assertTrue("pre-stop segments must be fully accounted before stop", preStopTwoAccounted.await(5, TimeUnit.SECONDS))

                // Feed remaining tail audio, then stop & reconcile
                while (pos < pcm.size) {
                    val len = minOf(chunkSizes[step % chunkSizes.size], pcm.size - pos)
                    val reusable = ByteArray(4096)
                    System.arraycopy(pcm, pos, reusable, 0, len)
                    session.offerPcm(reusable, len)
                    pos += len
                    step++
                }

                val result = session.awaitReconciled(
                    expectedPcmBytes = file.length(),
                    resultBytesRecorded = file.length(),
                    stopReason = RecordingEngine.StopReason.USER,
                    timing = null,
                )

                assertTrue("expected Committed, got $result", result is IncrementalReconcileResult.Committed)
                val committed = result as IncrementalReconcileResult.Committed

                // Exact text + join parity
                assertEquals(refText, committed.text)
                assertEquals(3, committed.stage.totalSegments)
                assertEquals(2, committed.stage.preStopDecodedSegments)
                assertEquals(0, committed.stage.inFlightAtStopSegments)
                assertEquals(1, committed.stage.postStopDecodedSegments)
                assertEquals(0, committed.stage.wastedPreStopDecodedSegments)
                assertTrue(committed.stage.usedIncremental)
                assertFalse(committed.stage.fallbackTriggered)
                assertEquals(IncrementalDecodeStatus.COMMITTED.name, committed.stage.status)
                assertEquals(1, incVad.closeCount.get())

                // Exact VAD window parity
                assertEquals(refVad.windows.size, incVad.windows.size)
                for (i in refVad.windows.indices) {
                    assertArrayEquals("VAD window $i mismatch", refVad.windows[i], incVad.windows[i], 0f)
                }

                // Exact segment input parity (including 900ms pre-roll & quiet Parakeet gain!)
                assertEquals(refInputs.size, incInputs.size)
                assertEquals(14_400 + 4_000, incInputs[0].size) // full 900ms pre-roll
                assertEquals(4_000 + 6_000, incInputs[1].size)  // clamped at seg 0 end (20_000)
                assertEquals(14_400 + 8_000, incInputs[2].size) // full 900ms pre-roll on EOS flush
                for (i in refInputs.indices) {
                    assertArrayEquals("Decoded segment $i mismatch", refInputs[i], incInputs[i], 0f)
                }

                // Confirm quiet Parakeet gain actually boosted the quiet signal (bounded <= 8x, peak <= 0.9)
                val rawPeak = 300f / 32768f
                val boostedPeak = incInputs[0].maxOf { abs(it) }
                assertTrue("expected quiet Parakeet boost ($boostedPeak > $rawPeak)", boostedPeak > rawPeak * 2f)
                assertTrue("boosted peak must respect 0.9 ceiling", boostedPeak <= 0.9001f)
            } finally {
                worker.shutdown()
            }
        }
    }

    // --- 4. Backpressure / queue overflow immediate fallback ---

    @Test
    fun `bounded queue overflow triggers immediate non-blocking fallback and closes VAD`() {
        val vad = FakeClosableVad(
            scriptedSegments = listOf(FakeClosableVad.ScriptedSegment(emitAfterWindow = 0, startSample = 0, lengthSamples = 512)),
        )
        val decodeStarted = CountDownLatch(1)
        val releaseDecode = CountDownLatch(1)
        val session = IncrementalLocalDecodeSession(
            lease = DictationSessionLease(2L),
            expectedTranscriber = fakeLocalTranscriber(),
            prerecordedLive = true,
            isParakeet = false,
            createVad = { vad },
            decodeSegment = { _, _ ->
                decodeStarted.countDown()
                releaseDecode.await(5, TimeUnit.SECONDS)
                "slow"
            },
            maxQueuedChunks = 2,
            maxQueuedBytes = 4096,
        )
        val worker = IncrementalLocalDecodeWorker()
        assertTrue(worker.submit(Runnable { session.runWorker() }))
        try {
            // Chunk 0 triggers segment 0 decode and blocks worker inside decodeSegment
            session.offerPcm(ByteArray(1024), 1024)
            assertTrue(decodeStarted.await(5, TimeUnit.SECONDS))

            // Fill bounded queue (2 chunks) then exceed on 3rd -> must abort immediately without blocking
            session.offerPcm(ByteArray(1024), 1024)
            session.offerPcm(ByteArray(1024), 1024)
            assertFalse(session.isAborted())
            session.offerPcm(ByteArray(1024), 1024)
            assertTrue("overflow must abort immediately on capture thread", session.isAborted())

            val result = session.awaitReconciled(
                expectedPcmBytes = 4096L,
                resultBytesRecorded = 4096L,
                stopReason = RecordingEngine.StopReason.USER,
                timing = null,
            )
            assertTrue(result is IncrementalReconcileResult.Fallback)
            assertEquals(
                IncrementalDecodeStatus.FALLBACK_QUEUE_OVERFLOW,
                (result as IncrementalReconcileResult.Fallback).status,
            )

            // Release blocked decode so worker finishes and closes VAD cleanly
            releaseDecode.countDown()
            val deadline = System.currentTimeMillis() + 3_000
            while (vad.closeCount.get() == 0 && System.currentTimeMillis() < deadline) Thread.sleep(10)
            assertEquals(1, vad.closeCount.get())
        } finally {
            releaseDecode.countDown()
            worker.shutdown()
        }
    }

    // --- 5. Speculative error, VAD init failure, model swap, byte mismatch, boundary invariant, cancel ---

    @Test
    fun `speculative decode exception falls back cleanly and closes VAD`() {
        val vad = FakeClosableVad(
            scriptedSegments = listOf(FakeClosableVad.ScriptedSegment(emitAfterWindow = 0, startSample = 0, lengthSamples = 512)),
        )
        val session = IncrementalLocalDecodeSession(
            lease = DictationSessionLease(3L),
            expectedTranscriber = fakeLocalTranscriber(),
            prerecordedLive = true,
            isParakeet = false,
            createVad = { vad },
            decodeSegment = { _, _ -> throw RuntimeException("simulated native decode error") },
        )
        val worker = IncrementalLocalDecodeWorker()
        assertTrue(worker.submit(Runnable { session.runWorker() }))
        try {
            session.offerPcm(ByteArray(1024), 1024)
            val result = session.awaitReconciled(1024L, 1024L, RecordingEngine.StopReason.USER, null)
            assertTrue(result is IncrementalReconcileResult.Fallback)
            assertEquals(
                IncrementalDecodeStatus.FALLBACK_SPECULATIVE_ERROR,
                (result as IncrementalReconcileResult.Fallback).status,
            )
            assertEquals(1, vad.closeCount.get())
        } finally {
            worker.shutdown()
        }
    }

    @Test
    fun `VAD init failure returns FALLBACK_VAD_INIT_FAILED`() {
        val session = IncrementalLocalDecodeSession(
            lease = DictationSessionLease(4L),
            expectedTranscriber = fakeLocalTranscriber(),
            prerecordedLive = true,
            isParakeet = false,
            createVad = { null },
            decodeSegment = { _, _ -> "unused" },
        )
        val worker = IncrementalLocalDecodeWorker()
        assertTrue(worker.submit(Runnable { session.runWorker() }))
        try {
            session.offerPcm(ByteArray(1024), 1024)
            val result = session.awaitReconciled(1024L, 1024L, RecordingEngine.StopReason.USER, null)
            assertTrue(result is IncrementalReconcileResult.Fallback)
            assertEquals(
                IncrementalDecodeStatus.FALLBACK_VAD_INIT_FAILED,
                (result as IncrementalReconcileResult.Fallback).status,
            )
        } finally {
            worker.shutdown()
        }
    }

    @Test
    fun `model swap mid-recording returns FALLBACK_MODEL_CHANGED`() {
        val vad = FakeClosableVad(
            scriptedSegments = listOf(FakeClosableVad.ScriptedSegment(emitAfterWindow = 0, startSample = 0, lengthSamples = 512)),
        )
        val session = IncrementalLocalDecodeSession(
            lease = DictationSessionLease(5L),
            expectedTranscriber = fakeLocalTranscriber(),
            prerecordedLive = true,
            isParakeet = false,
            createVad = { vad },
            decodeSegment = { _, _ -> null }, // simulates transcriberSlot holding a different instance
        )
        val worker = IncrementalLocalDecodeWorker()
        assertTrue(worker.submit(Runnable { session.runWorker() }))
        try {
            session.offerPcm(ByteArray(1024), 1024)
            val result = session.awaitReconciled(1024L, 1024L, RecordingEngine.StopReason.USER, null)
            assertTrue(result is IncrementalReconcileResult.Fallback)
            assertEquals(
                IncrementalDecodeStatus.FALLBACK_MODEL_CHANGED,
                (result as IncrementalReconcileResult.Fallback).status,
            )
            assertEquals(1, vad.closeCount.get())
        } finally {
            worker.shutdown()
        }
    }

    @Test
    fun `byte mismatch or ERROR stop returns FALLBACK_BYTE_MISMATCH`() {
        val vad = FakeClosableVad()
        val session = IncrementalLocalDecodeSession(
            lease = DictationSessionLease(6L),
            expectedTranscriber = fakeLocalTranscriber(),
            prerecordedLive = true,
            isParakeet = false,
            createVad = { vad },
            decodeSegment = { _, _ -> "ok" },
        )
        val worker = IncrementalLocalDecodeWorker()
        assertTrue(worker.submit(Runnable { session.runWorker() }))
        try {
            session.offerPcm(ByteArray(2048), 2048)
            // Simulate MAX_BYTES truncation: pcmFile has fewer bytes than onChunk saw
            val result = session.awaitReconciled(
                expectedPcmBytes = 1024L,
                resultBytesRecorded = 1024L,
                stopReason = RecordingEngine.StopReason.MAX_DURATION,
                timing = null,
            )
            assertTrue(result is IncrementalReconcileResult.Fallback)
            assertEquals(
                IncrementalDecodeStatus.FALLBACK_BYTE_MISMATCH,
                (result as IncrementalReconcileResult.Fallback).status,
            )
        } finally {
            worker.shutdown()
        }
    }

    @Test
    fun `StopReason ERROR with matching bytes returns FALLBACK_BYTE_MISMATCH`() {
        val vadCreated = CountDownLatch(1)
        val vadClosed = CountDownLatch(1)
        val vad = FakeClosableVad(
            scriptedSegments = listOf(FakeClosableVad.ScriptedSegment(emitAfterWindow = 0, startSample = 0, lengthSamples = 512)),
            onClosed = { vadClosed.countDown() },
        )
        val session = IncrementalLocalDecodeSession(
            lease = DictationSessionLease(12L),
            expectedTranscriber = fakeLocalTranscriber(),
            prerecordedLive = true,
            isParakeet = false,
            createVad = {
                vadCreated.countDown()
                vad
            },
            decodeSegment = { _, _ -> "ok" },
        )
        val worker = IncrementalLocalDecodeWorker()
        assertTrue(worker.submit(Runnable { session.runWorker() }))
        try {
            assertTrue("worker must create VAD before ERROR stop", vadCreated.await(5, TimeUnit.SECONDS))
            session.offerPcm(ByteArray(2048), 2048)
            val result = session.awaitReconciled(
                expectedPcmBytes = 2048L,
                resultBytesRecorded = 2048L,
                stopReason = RecordingEngine.StopReason.ERROR,
                timing = null,
            )
            assertTrue(result is IncrementalReconcileResult.Fallback)
            assertEquals(
                IncrementalDecodeStatus.FALLBACK_BYTE_MISMATCH,
                (result as IncrementalReconcileResult.Fallback).status,
            )
            assertTrue("created VAD must be closed after ERROR fallback", vadClosed.await(5, TimeUnit.SECONDS))
            assertEquals(1, vad.closeCount.get())
        } finally {
            worker.shutdown()
        }
    }

    @Test
    fun `verifySegmentPartition rejects overlapping, out-of-order, or out-of-bounds boundaries`() {
        assertTrue(
            verifySegmentPartition(
                listOf(
                    CachedDecodedSegment(0, preRollStart = 0, vadStart = 100, vadEnd = 500, text = "a"),
                    CachedDecodedSegment(1, preRollStart = 500, vadStart = 600, vadEnd = 1024, text = "b"),
                ),
                totalSamplesFed = 1024,
            ),
        )
        // Overlapping pre-roll with previous segment end
        assertFalse(
            verifySegmentPartition(
                listOf(
                    CachedDecodedSegment(0, preRollStart = 0, vadStart = 100, vadEnd = 500, text = "a"),
                    CachedDecodedSegment(1, preRollStart = 499, vadStart = 600, vadEnd = 1024, text = "b"),
                ),
                totalSamplesFed = 1024,
            ),
        )
        // Out of bounds past totalSamplesFed
        assertFalse(
            verifySegmentPartition(
                listOf(CachedDecodedSegment(0, preRollStart = 0, vadStart = 100, vadEnd = 1025, text = "a")),
                totalSamplesFed = 1024,
            ),
        )
        // Non-contiguous index
        assertFalse(
            verifySegmentPartition(
                listOf(CachedDecodedSegment(1, preRollStart = 0, vadStart = 100, vadEnd = 500, text = "a")),
                totalSamplesFed = 1024,
            ),
        )
    }

    @Test
    fun `short paths - silence only and single EOS-flushed segment commit cleanly`() {
        val worker = IncrementalLocalDecodeWorker()
        try {
            // Silence only (0 segments)
            val silentVad = FakeClosableVad()
            val silentSession = IncrementalLocalDecodeSession(
                lease = DictationSessionLease(7L),
                expectedTranscriber = fakeLocalTranscriber(),
                prerecordedLive = true,
                isParakeet = false,
                createVad = { silentVad },
                decodeSegment = { _, _ -> "never" },
            )
            assertTrue(worker.submit(Runnable { silentSession.runWorker() }))
            silentSession.offerPcm(ByteArray(16_000), 16_000)
            val silentRes = silentSession.awaitReconciled(16_000L, 16_000L, RecordingEngine.StopReason.USER, null)
            assertTrue(silentRes is IncrementalReconcileResult.Committed)
            val sc = silentRes as IncrementalReconcileResult.Committed
            assertEquals("", sc.text)
            assertEquals(0, sc.stage.totalSegments)
            assertEquals(0, sc.stage.preStopDecodedSegments)
            assertEquals(0, sc.stage.postStopDecodedSegments)
            assertEquals(1, silentVad.closeCount.get())

            // Single short utterance closed only on EOS flush
            val singleVad = FakeClosableVad(
                flushSegmentSpec = FakeClosableVad.ScriptedSegment(-1, startSample = 1024, lengthSamples = 2048),
            )
            val singleSession = IncrementalLocalDecodeSession(
                lease = DictationSessionLease(8L),
                expectedTranscriber = fakeLocalTranscriber(),
                prerecordedLive = true,
                isParakeet = false,
                createVad = { singleVad },
                decodeSegment = { _, _ -> "hello" },
            )
            assertTrue(worker.submit(Runnable { singleSession.runWorker() }))
            singleSession.offerPcm(ByteArray(16_000), 16_000)
            val singleRes = singleSession.awaitReconciled(16_000L, 16_000L, RecordingEngine.StopReason.USER, null)
            assertTrue(singleRes is IncrementalReconcileResult.Committed)
            val fc = singleRes as IncrementalReconcileResult.Committed
            assertEquals("hello", fc.text)
            assertEquals(0, fc.stage.preStopDecodedSegments)
            assertEquals(1, fc.stage.postStopDecodedSegments)
            assertEquals(1, fc.stage.totalSegments)
            assertEquals(1, singleVad.closeCount.get())
        } finally {
            worker.shutdown()
        }
    }

    @Test
    fun `stop while a segment is actively decoding reconciles in-flight and trailing segments cleanly`() {
        val totalSamples = 20_480 // 40 windows of 512 samples
        val pcm = pcm16Bytes(ShortArray(totalSamples) { i -> ((i % 32) * 100).toShort() })
        val vad = FakeClosableVad(
            scriptedSegments = listOf(
                FakeClosableVad.ScriptedSegment(emitAfterWindow = 4, startSample = 0, lengthSamples = 2048),
                FakeClosableVad.ScriptedSegment(emitAfterWindow = 14, startSample = 4096, lengthSamples = 2048),
            ),
            flushSegmentSpec = FakeClosableVad.ScriptedSegment(emitAfterWindow = -1, startSample = 16_384, lengthSamples = 3072),
        )
        val seg0Done = CountDownLatch(1)
        val seg1Started = CountDownLatch(1)
        val releaseSeg1 = CountDownLatch(1)
        val decodeCall = AtomicInteger(0)
        val session = IncrementalLocalDecodeSession(
            lease = DictationSessionLease(9L),
            expectedTranscriber = fakeLocalTranscriber(),
            prerecordedLive = true,
            isParakeet = false,
            createVad = { vad },
            decodeSegment = { _, _ ->
                when (decodeCall.getAndIncrement()) {
                    0 -> "first".also { seg0Done.countDown() }
                    1 -> {
                        seg1Started.countDown()
                        assertTrue(releaseSeg1.await(5, TimeUnit.SECONDS))
                        "in-flight"
                    }
                    else -> "tail"
                }
            },
        )
        val worker = IncrementalLocalDecodeWorker()
        assertTrue(worker.submit(Runnable { session.runWorker() }))
        try {
            // Stream enough audio to finish seg 0 and start seg 1
            val preStopBytes = 16 * 512 * 2
            session.offerPcm(pcm.copyOfRange(0, preStopBytes), preStopBytes)
            assertTrue("seg 0 must complete pre-stop", seg0Done.await(5, TimeUnit.SECONDS))
            assertTrue("seg 1 must be actively decoding when stop arrives", seg1Started.await(5, TimeUnit.SECONDS))

            // User taps Stop while seg 1 is mid-decode, and final tail audio drains after stop
            session.markStopRequested()
            val tailBytes = pcm.copyOfRange(preStopBytes, pcm.size)
            session.offerPcm(tailBytes, tailBytes.size)

            // Release seg 1 asynchronously while awaitReconciled is waiting
            val releaser = Thread {
                Thread.sleep(50)
                releaseSeg1.countDown()
            }.apply { start() }

            val result = session.awaitReconciled(
                expectedPcmBytes = pcm.size.toLong(),
                resultBytesRecorded = pcm.size.toLong(),
                stopReason = RecordingEngine.StopReason.USER,
                timing = null,
            )
            releaser.join(2000)

            assertTrue("expected Committed, got $result", result is IncrementalReconcileResult.Committed)
            val committed = result as IncrementalReconcileResult.Committed
            assertEquals("first in-flight tail", committed.text)
            assertEquals(1, committed.stage.preStopDecodedSegments)
            assertEquals(1, committed.stage.inFlightAtStopSegments)
            assertEquals(1, committed.stage.postStopDecodedSegments)
            assertEquals(3, committed.stage.totalSegments)
            assertEquals(1, vad.closeCount.get())
        } finally {
            releaseSeg1.countDown()
            worker.shutdown()
        }
    }

    @Test
    fun `last segment and tail audio arriving after stop match 1_1_1 post-stop decode bit-for-bit`() {
        withTempFile { file ->
            // Non-multiple of 512 samples + trailing odd byte to exercise zero-padded final window,
            // post-stop drained chunks, EOS flush, 900 ms pre-roll clamping, and quiet Parakeet boost.
            val totalSamples = 25_777 // 50 full windows + 177 partial tail samples
            val shorts = ShortArray(totalSamples) { i -> (((i % 50) - 25) * 12).toShort() }
            val pcm = pcm16Bytes(shorts) + byteArrayOf(0x33)
            file.writeBytes(pcm)

            // Seg 0 closes pre-stop; Seg 1 closes on the zero-padded partial tail window at EOS;
            // Seg 2 is flushed at EOS from the final spoken tail right at the end of audio.
            val scripted = listOf(
                FakeClosableVad.ScriptedSegment(emitAfterWindow = 30, startSample = 10_000, lengthSamples = 5_000),
                FakeClosableVad.ScriptedSegment(emitAfterWindow = 50, startSample = 18_000, lengthSamples = 4_000),
            )
            val flushSpec = FakeClosableVad.ScriptedSegment(emitAfterWindow = -1, startSample = 23_000, lengthSamples = 2_777)

            val refVad = FakeClosableVad(scriptedSegments = scripted, flushSegmentSpec = flushSpec)
            val refInputs = mutableListOf<FloatArray>()
            val refText = LocalTranscriber.decodeSegments(
                file = file,
                vad = refVad,
                sampleRate = 16_000,
                chunkSamples = LocalTranscriber.SEGMENT_READ_CHUNK_SAMPLES,
                prerecordedLive = true,
                isParakeet = true,
            ) { seg ->
                refInputs += seg.copyOf()
                "tail-${refInputs.size - 1}-${seg.size}"
            }

            // Wait for window 31 (the window immediately after seg 0's emission at window 30) so
            // handleEmittedSegment(seg 0) has strictly returned and updated preStopDecodedCount
            // on the serial worker thread before markStopRequested() is called.
            val seg0Accounted = CountDownLatch(1)
            val incVad = FakeClosableVad(
                scriptedSegments = scripted,
                flushSegmentSpec = flushSpec,
                onWindowAccepted = { idx -> if (idx == 31) seg0Accounted.countDown() },
            )
            val incInputs = Collections.synchronizedList(mutableListOf<FloatArray>())
            val session = IncrementalLocalDecodeSession(
                lease = DictationSessionLease(10L),
                expectedTranscriber = fakeLocalTranscriber(),
                prerecordedLive = true,
                isParakeet = true,
                createVad = { incVad },
                decodeSegment = { seg, _ ->
                    val idx = incInputs.size
                    incInputs += seg.copyOf()
                    "tail-$idx-${seg.size}"
                },
            )
            val worker = IncrementalLocalDecodeWorker()
            assertTrue(worker.submit(Runnable { session.runWorker() }))
            try {
                // Feed up past window 35 so seg 0 decodes pre-stop and window 31 is accepted
                val preStopBytes = 36 * 512 * 2
                session.offerPcm(pcm.copyOfRange(0, preStopBytes), preStopBytes)
                assertTrue("seg 0 must complete pre-stop", seg0Accounted.await(5, TimeUnit.SECONDS))

                // Mark stop requested, then deliver the final spoken tail chunks in uneven slices
                session.markStopRequested()
                var pos = preStopBytes
                val tailChunkSizes = intArrayOf(513, 1023, 2048, 777)
                var step = 0
                while (pos < pcm.size) {
                    val len = minOf(tailChunkSizes[step % tailChunkSizes.size], pcm.size - pos)
                    session.offerPcm(pcm.copyOfRange(pos, pos + len), len)
                    pos += len
                    step++
                }

                val res = session.awaitReconciled(
                    expectedPcmBytes = file.length(),
                    resultBytesRecorded = file.length(),
                    stopReason = RecordingEngine.StopReason.USER,
                    timing = null,
                )
                assertTrue("expected Committed, got $res", res is IncrementalReconcileResult.Committed)
                val committed = res as IncrementalReconcileResult.Committed
                assertEquals(refText, committed.text)
                assertEquals(1, committed.stage.preStopDecodedSegments)
                assertEquals(2, committed.stage.postStopDecodedSegments)
                assertEquals(3, committed.stage.totalSegments)
                assertEquals(refInputs.size, incInputs.size)
                for (i in refInputs.indices) {
                    assertArrayEquals("tail segment $i mismatch", refInputs[i], incInputs[i], 0f)
                }
            } finally {
                worker.shutdown()
            }
        }
    }

    @Test
    fun `abort mid-decode clears queue, closes VAD, and never commits speculative text`() {
        val vad = FakeClosableVad(
            scriptedSegments = listOf(FakeClosableVad.ScriptedSegment(emitAfterWindow = 0, startSample = 0, lengthSamples = 512)),
        )
        val decodeStarted = CountDownLatch(1)
        val releaseDecode = CountDownLatch(1)
        val session = IncrementalLocalDecodeSession(
            lease = DictationSessionLease(11L),
            expectedTranscriber = fakeLocalTranscriber(),
            prerecordedLive = true,
            isParakeet = false,
            createVad = { vad },
            decodeSegment = { _, _ ->
                decodeStarted.countDown()
                releaseDecode.await(5, TimeUnit.SECONDS)
                "should-never-commit"
            },
        )
        val worker = IncrementalLocalDecodeWorker()
        assertTrue(worker.submit(Runnable { session.runWorker() }))
        try {
            session.offerPcm(ByteArray(1024), 1024)
            assertTrue(decodeStarted.await(5, TimeUnit.SECONDS))
            session.offerPcm(ByteArray(1024), 1024)

            session.abort(IncrementalDecodeStatus.FALLBACK_CANCELLED)
            assertTrue(session.isAborted())

            val res = session.awaitReconciled(2048L, 2048L, RecordingEngine.StopReason.USER, null)
            assertTrue(res is IncrementalReconcileResult.Fallback)
            assertEquals(IncrementalDecodeStatus.FALLBACK_CANCELLED, (res as IncrementalReconcileResult.Fallback).status)

            releaseDecode.countDown()
            val deadline = System.currentTimeMillis() + 3_000
            while (vad.closeCount.get() == 0 && System.currentTimeMillis() < deadline) Thread.sleep(10)
            assertEquals(1, vad.closeCount.get())
        } finally {
            releaseDecode.countDown()
            worker.shutdown()
        }
    }

    // --- 6. CaptureStatsAccumulator ---

    @Test
    fun `CaptureStatsAccumulator records exact frame counts, short reads, errors, gaps, and callback latency`() {
        val acc = RecordingEngine.CaptureStatsAccumulator(sampleRateHz = 16_000, bufferSizeBytes = 1280)
        // 1280 bytes = 640 frames = 40 ms nominal buffer -> gapThreshold = max(80 ms, 100 ms) = 100 ms
        acc.onCaptureStarted(nowNs = 0L)

        // Read 1 at 40 ms: full read (1280 bytes = 640 frames)
        acc.onReadReturned(bytesRead = 1280, readEndNs = 40_000_000L)
        acc.onChunkCompleted(durationNs = 250_000L) // 250 us

        // Read 2 at 80 ms: short + odd read (641 bytes = 320 frames)
        acc.onReadReturned(bytesRead = 641, readEndNs = 80_000_000L)
        acc.onChunkCompleted(durationNs = 800_000L) // 800 us

        // Read 3 at 230 ms: 150 ms inter-read gap (> 100 ms threshold), full read
        acc.onReadReturned(bytesRead = 1280, readEndNs = 230_000_000L)
        acc.onChunkCompleted(durationNs = 120_000L)

        // Read 4: zero read; Read 5: error (-3)
        acc.onReadReturned(bytesRead = 0, readEndNs = 240_000_000L)
        acc.onReadReturned(bytesRead = -3, readEndNs = 250_000_000L)

        val stats = acc.finish(endNs = 260_000_000L, pcmBytesWritten = 3201L)
        assertEquals(16_000, stats.sampleRateHz)
        assertEquals(1280, stats.bufferSizeBytes)
        assertEquals(230L, stats.captureDurationMs) // anchored at last positive read
        assertEquals(40L, stats.captureToFirstReadMs)
        assertEquals(5L, stats.readCalls)
        assertEquals(640L + 320L + 640L, stats.framesRead)
        assertEquals(3680L, stats.expectedFrames) // 230ms * 16 frames/ms
        assertEquals(1L, stats.shortReads)
        assertEquals(1L, stats.oddByteReads)
        assertEquals(1L, stats.zeroReads)
        assertEquals(1L, stats.readErrors)
        assertEquals(-3, stats.lastReadErrorCode)
        assertEquals(1L, stats.readGaps)
        assertEquals(100L, stats.gapThresholdMs)
        assertEquals(150L, stats.maxInterReadMs)
        assertEquals(800L, stats.maxOnChunkUs)
        assertEquals(3201L, stats.pcmBytesWritten)
    }

    // --- 7. BenchmarkLogger schema & privacy ---

    @Test
    fun `BenchmarkLogger omits localBench in production and serializes schema cleanly in bench mode`() {
        val prodLine = BenchmarkLogger.buildLine(
            timestamp = 100L,
            correlationId = "tok-prod-1",
            transcription = null,
            cleanup = null,
            rawTextLength = null,
            cleanedTextLength = null,
        )
        val prodJson = JSONObject(prodLine)
        assertFalse("production JSONL must not include localBench key", prodJson.has("localBench"))
        assertEquals(
            setOf(
                "timestamp",
                "correlationId",
                "transcription",
                "cleanup",
                "rawTextLength",
                "cleanedTextLength",
                "pipeline",
                "cloudLive",
            ),
            prodJson.keys().asSequence().toSet(),
        )

        val capture = RecordingEngine.CaptureStats(
            sampleRateHz = 16_000,
            bufferSizeBytes = 1280,
            captureDurationMs = 5_000L,
            captureToFirstReadMs = 40L,
            readCalls = 125L,
            framesRead = 80_000L,
            expectedFrames = 80_000L,
            shortReads = 0L,
            oddByteReads = 0L,
            zeroReads = 0L,
            readErrors = 0L,
            lastReadErrorCode = null,
            readGaps = 0L,
            gapThresholdMs = 100L,
            maxInterReadMs = 42L,
            maxOnChunkUs = 180L,
            pcmBytesWritten = 160_000L,
        )
        val inc = IncrementalLocalStage(
            enabled = true,
            usedIncremental = true,
            status = IncrementalDecodeStatus.COMMITTED.name,
            fallbackTriggered = false,
            preStopDecodedSegments = 2,
            inFlightAtStopSegments = 0,
            postStopDecodedSegments = 1,
            totalSegments = 3,
            wastedPreStopDecodedSegments = 0,
            maxQueuedChunks = 6,
            maxQueuedBytes = 7680,
            preStopDecodeMs = 420L,
            reconcileWaitMs = 180L,
        )
        val benchLine = BenchmarkLogger.buildLine(
            timestamp = 200L,
            correlationId = "tok-bench-1",
            transcription = null,
            cleanup = null,
            rawTextLength = null,
            cleanedTextLength = null,
            localBench = LocalBenchStage(capture, inc),
        )
        val benchJson = JSONObject(benchLine)
        val lb = benchJson.getJSONObject("localBench")
        assertEquals(80_000L, lb.getJSONObject("capture").getLong("framesRead"))
        assertEquals(80_000L, lb.getJSONObject("capture").getLong("expectedFrames"))
        assertTrue(lb.getJSONObject("capture").isNull("lastReadErrorCode"))
        assertEquals("COMMITTED", lb.getJSONObject("incremental").getString("status"))
        assertEquals(2, lb.getJSONObject("incremental").getInt("preStopDecodedSegments"))
        assertEquals(1, lb.getJSONObject("incremental").getInt("postStopDecodedSegments"))
        assertFalse(lb.getJSONObject("incremental").getBoolean("fallbackTriggered"))

        // Export preserves localBench intact and contains no transcript/audio fields
        val out = StringWriter()
        BenchmarkLogger.writeExport(StringReader(benchLine + "\n").buffered(), out)
        val exported = JSONObject(out.toString().trim())
        assertEquals("COMMITTED", exported.getJSONObject("localBench").getJSONObject("incremental").getString("status"))
        assertFalse(exported.getJSONObject("localBench").toString().contains("rawText"))
    }
}
