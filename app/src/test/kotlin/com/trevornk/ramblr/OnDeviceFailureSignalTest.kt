package com.trevornk.ramblr

import android.Manifest
import android.app.Application
import android.content.Context
import android.os.Looper
import java.io.File
import java.util.Collections
import kotlin.concurrent.thread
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

/** #414: a failed pure on-device transcription takes the same typed failure path as cloud ones. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class OnDeviceFailureSignalTest {
    private lateinit var app: Application
    private lateinit var runtime: DictationRuntime
    private val engines = mutableListOf<Engine>()
    private val listener = Listener()

    private class Listener : RuntimeListener {
        var showsInline = false
        val inline = mutableListOf<String>()
        val messages: MutableList<String> = Collections.synchronizedList(mutableListOf<String>())
        val failures = mutableListOf<DictationFailure>()
        val delivered = mutableListOf<String>()
        override fun onUserMessage(message: String) { messages += message }
        override fun showFailureMessage(message: String): Boolean = showsInline.also { if (it) inline += message }
        override fun onDictationFailed(failure: DictationFailure) { failures += failure }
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

    @Suppress("UNCHECKED_CAST")
    private fun fakeTranscriber(): LocalTranscriber {
        val field = Class.forName("sun.misc.Unsafe").getDeclaredField("theUnsafe").apply { isAccessible = true }
        val unsafe = field.get(null)
        return unsafe.javaClass.getMethod("allocateInstance", Class::class.java)
            .invoke(unsafe, LocalTranscriber::class.java) as LocalTranscriber
    }

    @Before fun setUp() {
        app = RuntimeEnvironment.getApplication()
        shadowOf(app).grantPermissions(Manifest.permission.RECORD_AUDIO)
        RobolectricNativeSqliteWarmup.ensureLoaded()
        // transcribeLocal enqueues the optional VAD model download (#139); WorkManager must exist.
        if (!androidx.work.WorkManager.isInitialized()) {
            androidx.work.WorkManager.initialize(app, androidx.work.Configuration.Builder().build())
        }
        app.getSharedPreferences("ramblr", Context.MODE_PRIVATE).edit()
            .putBoolean("use_local", true)
            .putString("model_name", "fake-model")
            .commit()
        File(app.filesDir, "models/fake-model").apply { mkdirs() }.also { ModelDownloader.completeMarker(it).writeText("") }
        runtime = DictationRuntime(
            app,
            listener,
            InMemoryDictationSessionLeaseRegistry(),
            transcriberHooks = TranscriberHooks(
                createLocal = { _, _ -> fakeTranscriber() },
                releaseLocal = {},
                decodeLocal = { _, _, _ -> throw IllegalStateException(SECRET) },
                runOffMain = { thread { it() } },
            ),
            engineFactory = { cacheDir, sm -> Engine(cacheDir, sm).also { engines += it } },
        )
    }

    @After fun tearDown() { runtime.shutdown() }

    private fun dictateAndAwaitFailure() {
        val pcm = File.createTempFile("rec_", ".pcm", app.cacheDir).apply { writeBytes(ByteArray(32_000) { 1 }) }
        runtime.onTap(); runtime.onTap(); engines.single().finish(pcm)
        val deadline = System.currentTimeMillis() + 8_000
        while (System.currentTimeMillis() < deadline &&
            (listener.failures.isEmpty() || runtime.currentState() != RecordingStateMachine.State.IDLE)
        ) {
            shadowOf(Looper.getMainLooper()).idle(); Thread.sleep(10)
        }
        Thread.sleep(200); shadowOf(Looper.getMainLooper()).idle()
        assertEquals(RecordingStateMachine.State.IDLE, runtime.currentState())
        assertTrue(listener.delivered.isEmpty())
        assertFalse(pcm.exists())
    }

    /** Retention cannot create its directory when a plain file already sits at that path. */
    private fun breakRetention() = File(app.filesDir, "audio_jobs").writeText("not a directory")

    private fun assertNoExceptionText() {
        val shown = listener.messages + listener.inline + listOfNotNull(ShadowToast.getTextOfLatestToast())
        assertFalse(shown.toString(), shown.any { SECRET in it })
    }

    private fun assertFailure(saved: Boolean, status: String, inline: Boolean) {
        listener.showsInline = inline
        dictateAndAwaitFailure()
        assertEquals(listOf(DictationFailure(FailureReason.UNKNOWN, saved)), listener.failures)
        assertEquals(if (saved) 1 else 0, AudioJobs.store(app).all().size)
        if (inline) {
            assertEquals(listOf(status), listener.inline)
            assertEquals(0, ShadowToast.shownToastCount())
        } else {
            assertEquals(1, ShadowToast.shownToastCount())
            assertEquals(status, ShadowToast.getTextOfLatestToast())
        }
        assertNoExceptionText()
    }

    @Test fun `saved failure shown inline is not toasted`() =
        assertFailure(saved = true, status = FinishedDictation.SAVED_STATUS, inline = true)

    @Test fun `saved failure the host cannot show is toasted once`() =
        assertFailure(saved = true, status = FinishedDictation.SAVED_STATUS, inline = false)

    @Test fun `unsaved failure shown inline says the recording was not saved`() {
        breakRetention()
        assertFailure(saved = false, status = FinishedDictation.NOT_SAVED_STATUS, inline = true)
    }

    @Test fun `unsaved failure the host cannot show is toasted once`() {
        breakRetention()
        assertFailure(saved = false, status = FinishedDictation.NOT_SAVED_STATUS, inline = false)
    }

    private companion object {
        const val SECRET = "SECRET-native-decoder-detail"
    }
}
