package com.trevornk.ramblr

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.nio.ByteBuffer
import java.nio.ByteOrder

class LocalSegmentedDecodeTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun `prerecorded live decode gets 900 ms of captured prefix clamped to the previous end`() {
        val pcm = ShortArray(30_000) { (8192 + it % 127).toShort() }
        val segments = listOf(20_000 to 1024, 27_024 to 512)

        val input = decodeInputs(pcm, segments, prerecordedLive = true, isParakeet = false)

        assertEquals(2, input.size)
        assertArrayEquals(pcm.floats(5600, 21_024), input[0], 0f)
        assertArrayEquals(pcm.floats(21_024, 27_536), input[1], 0f)
    }

    @Test fun `Parakeet boosts low RMS once per segment with bounded peak headroom`() {
        val pcm = ShortArray(6 * 4096) { index ->
            val level = when (index / 4096) {
                0 -> 32
                1 -> if (index % 4096 == 0) 8192 else 32
                2 -> if (index % 4096 == 0) 31_744 else 32
                3 -> 8192
                4 -> 1
                else -> 0
            }
            (if (index % 2 == 0) -level else level).toShort()
        }
        val segments = List(6) { it * 4096 to 4096 }

        val input = decodeInputs(pcm, segments, prerecordedLive = true, isParakeet = true)

        assertEquals(segments.size, input.size)
        assertArrayEquals(pcm.floats(0, 4096).apply { for (i in indices) this[i] *= 8f }, input[0], 0f)
        val peakLimited = pcm.floats(4096, 8192).apply {
            for (i in indices) this[i] *= 0.9f / 0.25f
        }
        assertArrayEquals(peakLimited, input[1], 0f)
        for (i in 2 until segments.size) {
            assertArrayEquals(pcm.floats(i * 4096, (i + 1) * 4096), input[i], 0f)
        }
    }

    @Test fun `other segmented routes keep default prefix and unity gain for Parakeet`() {
        val pcm = ShortArray(21_024) { (32 + it % 7).toShort() }

        val input = decodeInputs(pcm, listOf(20_000 to 1024), prerecordedLive = false, isParakeet = true)

        assertArrayEquals(pcm.floats(16_000, 21_024), input.single(), 0f)
    }

    @Test fun `prerecorded live decode leaves low RMS samples at unity for other models`() {
        val pcm = ShortArray(4096) { 32 }

        val input = decodeInputs(pcm, listOf(0 to pcm.size), prerecordedLive = true, isParakeet = false)

        assertArrayEquals(pcm.floats(), input.single(), 0f)
    }

    private fun decodeInputs(
        pcm: ShortArray,
        segments: List<Pair<Int, Int>>,
        prerecordedLive: Boolean,
        isParakeet: Boolean,
    ): List<FloatArray> {
        val file = temp.newFile()
        val bytes = ByteBuffer.allocate(pcm.size * 2).order(ByteOrder.LITTLE_ENDIAN)
        pcm.forEach { bytes.putShort(it) }
        file.writeBytes(bytes.array())

        val samples = pcm.floats()
        val vad = object : VadHandle {
            private val pending = ArrayDeque(segments)
            private var samplesFed = 0

            override fun acceptWaveform(samples: FloatArray) {
                samples.forEachIndexed { i, sample ->
                    val expected = pcm.getOrElse(samplesFed + i) { 0 } / 32768f
                    assertEquals(expected, sample, 0f)
                }
                samplesFed += samples.size
            }

            override fun isEmpty(): Boolean = pending.firstOrNull()?.let { (start, count) ->
                start + count > samplesFed
            } ?: true

            override fun front(): VadSegment {
                val (start, count) = pending.first()
                return VadSegment(start, samples.copyOfRange(start, start + count))
            }

            override fun pop() { pending.removeFirst() }
            override fun flush() = Unit
        }

        val inputs = mutableListOf<FloatArray>()
        LocalTranscriber.decodeSegments(file, vad, 16_000, 3000, prerecordedLive, isParakeet) {
            inputs += it
            "decoded"
        }
        return inputs
    }

    private fun ShortArray.floats(from: Int = 0, to: Int = size): FloatArray =
        FloatArray(to - from) { this[from + it] / 32768f }
}
