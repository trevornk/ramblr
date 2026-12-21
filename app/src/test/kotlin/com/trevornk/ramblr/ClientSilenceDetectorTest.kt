package com.trevornk.ramblr

import com.trevornk.ramblr.ClientSilenceDetector.State
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ClientSilenceDetectorTest {
    private val d = ClientSilenceDetector()
    private val chunkMs = 40L

    @Test fun `no silence stays clear`() {
        for (i in 0 until 200) {
            assertEquals(State.CLEAR, d.update(i * chunkMs, false, false, chunkMs))
        }
        val d2 = ClientSilenceDetector()
        for (i in 0 until 200) {
            assertEquals(State.CLEAR, d2.update(i * chunkMs, null, false, chunkMs))
        }
    }

    @Test fun `brief callback silence that clears never triggers`() {
        var t = 0L
        assertEquals(State.PENDING, d.update(t, true, false, chunkMs))
        t += 1_900
        assertEquals(State.PENDING, d.update(t, true, false, chunkMs))
        t += chunkMs
        assertEquals(State.CLEAR, d.update(t, false, false, chunkMs))
        // A new silencing episode starts its own window rather than inheriting the old one.
        t += chunkMs
        assertEquals(State.PENDING, d.update(t, true, false, chunkMs))
        t += 1_900
        assertEquals(State.PENDING, d.update(t, true, false, chunkMs))
    }

    @Test fun `sustained callback silence triggers once and latches`() {
        assertEquals(State.PENDING, d.update(0, true, true, chunkMs))
        assertEquals(State.PENDING, d.update(1_999, true, true, chunkMs))
        assertEquals(State.SILENCED, d.update(2_000, true, true, chunkMs))
        // Latched even if the platform later reports unsilenced: the decision was made.
        assertEquals(State.SILENCED, d.update(2_100, false, false, chunkMs))
    }

    @Test fun `callback silence triggers even when chunks are non-zero`() {
        d.update(0, true, false, chunkMs)
        assertEquals(State.SILENCED, d.update(2_000, true, false, chunkMs))
    }

    @Test fun `zero chunk fallback triggers only after audio time threshold`() {
        var audioMs = 0L
        // Wall clock is irrelevant for the fallback: pass a frozen nowMs.
        while (audioMs < ClientSilenceDetector.ZERO_RUN_SUSTAIN_AUDIO_MS - chunkMs) {
            assertEquals(State.PENDING, d.update(0L, null, true, chunkMs))
            audioMs += chunkMs
        }
        assertEquals(State.SILENCED, d.update(0L, null, true, chunkMs))
    }

    @Test fun `zero fallback is not triggered by wall time alone`() {
        // Few chunks over a long wall time = starved reader, not 2s of audio.
        assertEquals(State.PENDING, d.update(0, null, true, chunkMs))
        assertEquals(State.PENDING, d.update(60_000, null, true, chunkMs))
    }

    @Test fun `non zero chunk resets the zero run`() {
        var audioMs = 0L
        while (audioMs < 1_800) { d.update(0, null, true, chunkMs); audioMs += chunkMs }
        assertEquals(State.CLEAR, d.update(0, null, false, chunkMs))
        audioMs = 0
        while (audioMs < 1_800) {
            assertEquals(State.PENDING, d.update(0, null, true, chunkMs))
            audioMs += chunkMs
        }
    }

    @Test fun `explicit callback unsilenced overrides the zero fallback`() {
        // Hardware mic-mute / privacy toggle yields zeros but is not client silencing.
        for (i in 0 until 500) {
            assertEquals(State.CLEAR, d.update(i * chunkMs, false, true, chunkMs))
        }
    }

    @Test fun `recovery resets pending state`() {
        d.update(0, null, true, 1_000)
        assertTrue(d.isPending)
        d.update(1_000, null, false, chunkMs)
        assertFalse(d.isPending)
    }

    @Test fun `isAllZero scans correctly`() {
        assertTrue(ClientSilenceDetector.isAllZero(ByteArray(64), 64))
        assertFalse(ClientSilenceDetector.isAllZero(ByteArray(0), 0))
        val b = ByteArray(64)
        b[63] = 1
        assertFalse(ClientSilenceDetector.isAllZero(b, 64))
        assertTrue("bytes past len are ignored", ClientSilenceDetector.isAllZero(b, 63))
    }

    @Test fun `trimSilencedTail keeps only pre onset bytes`() {
        val f = File.createTempFile("trim_", ".pcm")
        try {
            f.writeBytes(ByteArray(10_000) { 1 })
            val r = RecordingEngine.Result(f, 10_000L, false, RecordingEngine.StopReason.SILENCED)
            val out = RecordingEngine.trimSilencedTail(r, f, 6_001L)
            assertEquals(6_000L, out.bytesRecorded)
            assertEquals(6_000L, f.length())
            assertEquals(f, out.pcmFile)
        } finally {
            f.delete()
        }
    }

    @Test fun `trimSilencedTail with onset at zero yields no pcm and other reasons untouched`() {
        val f = File.createTempFile("trim_", ".pcm")
        try {
            f.writeBytes(ByteArray(10_000))
            val r = RecordingEngine.Result(f, 10_000L, false, RecordingEngine.StopReason.SILENCED)
            assertNull(RecordingEngine.trimSilencedTail(r, f, 0L).pcmFile)
            val user = r.copy(stopReason = RecordingEngine.StopReason.USER)
            assertEquals(user, RecordingEngine.trimSilencedTail(user, f, 0L))
        } finally {
            f.delete()
        }
    }
}
