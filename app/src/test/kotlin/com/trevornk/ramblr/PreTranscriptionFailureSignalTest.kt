package com.trevornk.ramblr

import android.Manifest
import android.app.Application
import android.content.Context
import android.os.Looper
import java.io.File
import java.util.Collections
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

/** #414/#475/#476: failures before transcription starts take the typed failure path, not a bare toast. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class PreTranscriptionFailureSignalTest {
    private lateinit var app: Application
    private lateinit var runtime: DictationRuntime
    private val engines = mutableListOf<Engine>()
    private val listener = Listener()

    private class Listener : RuntimeListener {
        var showsInline = false
        val order: MutableList<String> = Collections.synchronizedList(mutableListOf<String>())
        val inline = mutableListOf<String>()
        val messages: MutableList<String> = Collections.synchronizedList(mutableListOf<String>())
        val failures = mutableListOf<DictationFailure>()
        override fun onUserMessage(message: String) { messages += message }
        override fun showFailureMessage(message: String): Boolean {
            order += "show"
            return showsInline.also { if (it) inline += message }
        }
        override fun onDictationFailed(failure: DictationFailure) { order += "failed"; failures += failure }
        override fun onRecordingStartRequested() {}
        override fun onRecordingStartFailed() {}
        override fun onRecordingStarted() {}
        override fun onEnterTranscribingUi() {}
        override fun onIdleUi() { order += "idle" }
        override fun onStreamingTeardown() {}
        override fun onStreamingPartial(text: String) {}
        override fun onCloudLiveInterim(text: String) {}
        override fun deliverText(text: String, rawText: String?, paidFallbackGroup: CleanupStepGroup?, cleanupError: String?, feedbackDurationMs: Long) {}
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
        fun finish(pcm: File?, stopReason: StopReason = StopReason.USER, error: String? = null) {
            sm.tryStartTranscribing()
            onFinished!!(Result(pcmFile = pcm, bytesRecorded = pcm?.length() ?: 0, discarded = false, stopReason = stopReason, errorMessage = error))
        }
    }

    @Before fun setUp() {
        app = RuntimeEnvironment.getApplication()
        shadowOf(app).grantPermissions(Manifest.permission.RECORD_AUDIO)
        RobolectricNativeSqliteWarmup.ensureLoaded()
        if (!androidx.work.WorkManager.isInitialized()) {
            androidx.work.WorkManager.initialize(app, androidx.work.Configuration.Builder().build())
        }
        // Local mode, no model installed, no cloud fallback: the "model not ready" branch.
        app.getSharedPreferences("ramblr", Context.MODE_PRIVATE).edit()
            .putBoolean("use_local", true)
            .remove("model_name")
            .commit()
        runtime = DictationRuntime(
            app,
            listener,
            InMemoryDictationSessionLeaseRegistry(),
            engineFactory = { cacheDir, sm -> Engine(cacheDir, sm).also { engines += it } },
        )
    }

    @After fun tearDown() { runtime.shutdown() }

    private fun pcm(bytes: Int) = File.createTempFile("rec_", ".pcm", app.cacheDir).apply { writeBytes(ByteArray(bytes) { 1 }) }

    private fun settle(done: () -> Boolean) {
        val deadline = System.currentTimeMillis() + 8_000
        while (System.currentTimeMillis() < deadline && !(done() && runtime.currentState() == RecordingStateMachine.State.IDLE)) {
            shadowOf(Looper.getMainLooper()).idle(); Thread.sleep(10)
        }
        Thread.sleep(200); shadowOf(Looper.getMainLooper()).idle()
        assertEquals(RecordingStateMachine.State.IDLE, runtime.currentState())
    }

    /** Normal stop-tap path: record, tap to stop (mints the token), engine hands back [finish]. */
    private fun dictate(finish: (Engine) -> Unit) {
        runtime.onTap(); runtime.onTap(); finish(engines.single())
        settle { listener.messages.isNotEmpty() }
    }

    private fun assertTyped(saved: Boolean, status: String, inline: Boolean) {
        assertEquals(listOf(DictationFailure(FailureReason.UNKNOWN, saved)), listener.failures)
        assertEquals(listOf(status), listener.messages)
        if (inline) {
            assertEquals(listOf(status), listener.inline)
            assertEquals(0, ShadowToast.shownToastCount())
        } else {
            assertEquals(1, ShadowToast.shownToastCount())
            assertEquals(status, ShadowToast.getTextOfLatestToast())
        }
    }

    private fun localUnavailable(saved: Boolean): String {
        val reason = LocalModelUnavailability.message(installed = false, downloadInFlight = false)
        return if (saved) FinishedDictation.savedWithReason(reason) else reason
    }

    private fun check(inline: Boolean, status: String, saved: Boolean, finish: (Engine) -> Unit) {
        listener.showsInline = inline
        dictate(finish)
        assertTyped(saved, status, inline)
    }

    // 1. local model not ready, no cloud fallback
    @Test fun `local model not ready shown inline is not toasted`() =
        check(true, localUnavailable(true), true) { it.finish(pcm(32_000)) }

    @Test fun `local model not ready the host cannot show is toasted once`() =
        check(false, localUnavailable(true), true) { it.finish(pcm(32_000)) }

    // 2. no audio captured
    @Test fun `no audio captured shown inline is not toasted`() =
        check(true, "No audio captured", false) { it.finish(null) }

    @Test fun `no audio captured the host cannot show is toasted once`() =
        check(false, "No audio captured", false) { it.finish(null) }

    // 3. below minimum duration, silenced by another app
    private fun silenced() = app.getString(R.string.dictation_silenced_by_other_app)

    @Test fun `short silenced recording shown inline is not toasted`() =
        check(true, silenced(), false) { it.finish(pcm(100), RecordingEngine.StopReason.SILENCED) }

    @Test fun `short silenced recording the host cannot show is toasted once`() =
        check(false, silenced(), false) { it.finish(pcm(100), RecordingEngine.StopReason.SILENCED) }

    @Test fun `short no-speech recording stays an untyped notice`() {
        dictate { it.finish(pcm(100)) }
        assertTrue(listener.failures.toString(), listener.failures.isEmpty())
        assertTrue(listener.inline.isEmpty())
        assertEquals(listOf("No speech detected"), listener.messages)
        assertEquals(1, ShadowToast.shownToastCount())
        assertEquals("No speech detected", ShadowToast.getTextOfLatestToast())
        assertTrue(listener.order.toString(), "show" !in listener.order && "failed" !in listener.order)
    }

    // 4. mic error mid-recording: no stop tap, so no token (lease-bound reset)
    private fun micError(inline: Boolean) {
        listener.showsInline = inline
        runtime.onTap()
        engines.single().finish(null, error = "AudioRecord.read returned -3")
        settle { listener.messages.isNotEmpty() }
        assertTyped(false, "Recording error: AudioRecord.read returned -3", inline)
        val tail = listener.order.takeLastWhile { it != "idle" }
        assertEquals(listener.order.toString(), listOf("failed", "show"), tail)
    }

    @Test fun `mic error shown inline is not toasted`() = micError(true)

    @Test fun `mic error the host cannot show is toasted once`() = micError(false)
}
