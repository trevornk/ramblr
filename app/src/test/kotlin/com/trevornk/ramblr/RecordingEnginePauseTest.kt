package com.trevornk.ramblr

import android.media.AudioRecord
import java.io.ByteArrayOutputStream
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowAudioRecord

/** #474: pause releases the microphone; resume appends to the same recording. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class RecordingEnginePauseTest {
    private val mic = PausableMic()
    private val sm = RecordingStateMachine()
    private lateinit var engine: RecordingEngine
    private val results = LinkedBlockingQueue<RecordingEngine.Result>()
    private val paused = LinkedBlockingQueue<String>()
    private val teed = ByteArrayOutputStream()

    @Before fun setUp() {
        mic.install()
        engine = mic.engine(RuntimeEnvironment.getApplication().cacheDir, sm)
    }

    @After fun tearDown() {
        sm.reset()
        engine.awaitTeardown()
        ShadowAudioRecord.clearSource()
    }

    private fun start() {
        assertTrue(engine.start(onFinished = { results.put(it) }, onChunk = { b, n -> synchronized(teed) { teed.write(b, 0, n) } }))
        mic.awaitReads()
    }

    private fun requestPause() = engine.requestPause { paused.put(it ?: "") }
    private fun awaitPaused(): String = paused.poll(5, TimeUnit.SECONDS)!!
    private fun pause() {
        assertTrue(requestPause())
        assertEquals("", awaitPaused())
    }
    private fun finish(): RecordingEngine.Result = results.poll(5, TimeUnit.SECONDS)!!
    private fun stop(): RecordingEngine.Result { assertTrue(sm.tryStartTranscribing()); return finish() }
    private fun RecordingEngine.Result.bytes() = pcmFile!!.readBytes()

    @Test fun `pause releases the recorder and nothing is read while paused`() {
        start()
        pause()
        assertTrue(engine.isPaused())
        assertEquals(AudioRecord.STATE_UNINITIALIZED, mic.recorders.single().state)
        val reads = mic.reads.get()
        mic.marker = 2
        Thread.sleep(200)
        assertEquals(reads, mic.reads.get())
        assertEquals(RecordingStateMachine.State.RECORDING, sm.current())
        assertTrue("reader still owns the recording", engine.isReaderTeardownPending())
        assertTrue(results.isEmpty())
    }

    @Test fun `output is exactly pre-pause audio, its buffered tail, then post-resume audio`() {
        start()
        mic.bufferedTail = 9
        pause()
        mic.marker = 2 // the pause: must never be recorded
        Thread.sleep(100)
        mic.marker = 3
        assertTrue(engine.resume())
        assertFalse(engine.isPaused())
        mic.awaitReads()
        val result = stop()
        val bytes = result.bytes()
        assertEquals(listOf(1, 9, 3), bytes.markers())
        assertEquals(bytes.size.toLong(), result.bytesRecorded)
        assertArrayEquals("tees (VAD, AAC, incremental) see the same stream as the file", bytes, teed.toByteArray())
        assertFalse(result.stoppedWhilePaused)
        assertEquals(2, mic.recorders.size)
    }

    @Test fun `stop while paused hands over the recorded audio`() {
        start(); pause()
        val result = stop()
        assertFalse(result.discarded)
        assertTrue(result.stoppedWhilePaused)
        assertEquals(RecordingEngine.StopReason.USER, result.stopReason)
        assertEquals(listOf(1), result.bytes().markers())
    }

    @Test fun `discard while paused keeps nothing`() {
        start(); pause()
        sm.reset()
        val result = finish()
        assertTrue(result.discarded)
        assertNull(result.pcmFile)
        assertTrue(engine.awaitTeardown())
    }

    @Test fun `a failed re-acquisition stays paused and keeps the audio`() {
        start(); pause()
        mic.failOpen = true
        assertFalse(engine.resume())
        assertTrue(engine.isPaused())
        assertEquals(listOf(1), stop().bytes().markers())
    }

    @Test fun `a resumed recorder that fails falls back to paused with the audio intact`() {
        start(); pause()
        mic.readError = AudioRecord.ERROR_DEAD_OBJECT
        assertTrue(engine.resume())
        assertNotNull(awaitPaused().takeIf { it.isNotEmpty() })
        assertTrue(engine.isPaused())
        assertEquals(AudioRecord.STATE_UNINITIALIZED, mic.recorders.last().state)
        val result = stop()
        assertEquals(RecordingEngine.StopReason.USER, result.stopReason)
        assertEquals(listOf(1), result.bytes().markers())
    }

    @Test fun `pause and resume only act from the matching phase`() {
        assertFalse(requestPause()) // nothing recording
        assertFalse(engine.resume())
        start()
        assertFalse(engine.resume()) // live
        pause()
        assertFalse(requestPause()) // already paused
        assertTrue(engine.resume())
        assertFalse(engine.resume()) // double tap
        assertEquals(2, mic.recorders.size)
        stop()
        assertFalse(requestPause())
        assertFalse(engine.resume())
    }

    @Test fun `stop racing a pause request never reports paused afterwards`() {
        start()
        requestPause()
        val result = stop()
        assertFalse(result.discarded)
        assertFalse(engine.isPaused())
        assertFalse(engine.resume())
    }

    @Test fun `the duration cap counts captured time only`() {
        start()
        mic.clockMs.addAndGet(RecordingEngine.MAX_DURATION_MS - 60_000)
        mic.awaitReads()
        pause()
        mic.clockMs.addAndGet(60 * 60_000L) // an hour paused
        assertTrue(engine.resume())
        mic.awaitReads(10)
        assertTrue("still recording", results.isEmpty())
        mic.clockMs.addAndGet(60_000)
        assertEquals(RecordingEngine.StopReason.MAX_DURATION, finish().stopReason)
    }
}
