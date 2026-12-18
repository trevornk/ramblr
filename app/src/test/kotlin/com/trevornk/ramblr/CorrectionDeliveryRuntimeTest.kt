package com.trevornk.ramblr

import android.Manifest
import android.app.Application
import android.content.ClipboardManager
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.view.accessibility.AccessibilityNodeInfo
import android.view.inputmethod.EditorInfo
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class CorrectionDeliveryRuntimeTest {
    private lateinit var app: Application
    private lateinit var store: CorrectionMemoryStore

    @Before fun setUp() {
        app = RuntimeEnvironment.getApplication()
        shadowOf(app).grantPermissions(Manifest.permission.RECORD_AUDIO)
        store = CorrectionMemoryStore.forContext(app)
    }

    private class FakeRecordingEngine(
        cacheDir: File,
        private val stateMachine: RecordingStateMachine,
    ) : RecordingEngine(cacheDir, stateMachine) {
        private lateinit var finish: (Result) -> Unit

        override fun start(onFinished: (Result) -> Unit, onChunk: (ByteArray, Int) -> Unit): Boolean {
            finish = onFinished
            return stateMachine.tryStartRecording()
        }

        fun finishWith(pcm: File) {
            finish(Result(pcmFile = pcm, bytesRecorded = pcm.length(), discarded = false, stopReason = StopReason.USER))
        }
    }

    private inner class ImeHarness(
        inputType: Int = InputType.TYPE_CLASS_TEXT,
        imeOptions: Int = 0,
        translation: String? = null,
    ) {
        val commits = mutableListOf<String>()
        val notices = mutableListOf<String>()
        val clipboard = mutableListOf<String>()
        val history = mutableListOf<DictationHistoryEntry>()
        val pendingHistory = mutableListOf<() -> Unit>()
        var excluded = false
        private var generation = 0L
        private var editorIdentity = ImeEditorIdentity(null, 0, 0)
        private var connection = Any()
        private val runtime: DictationRuntime
        val controller = ImePanelController(
            runtime = object : ImeRuntimeControl {
                override fun onTap() = runtime.onTap()
                override fun invalidate() = runtime.beginShutdown()
                override fun teardownAsync() = Unit
            },
            renderState = {},
            userMessage = { notices += it },
            translationLanguage = { translation },
            editorSnapshot = { Triple(generation, editorIdentity, connection) },
            commitText = { _, text -> commits += text; true },
            recordHistory = { history += it; true },
            runHistoryWrite = { pendingHistory += it },
            postToMain = { Handler(Looper.getMainLooper()).post(it) },
            isPackageExcluded = { excluded },
            backgroundSink = BackgroundResultSink({ clipboard += it }, {}),
        )

        init {
            runtime = runtimeFor(controller.listener)
            editor("com.example.notes", inputType, imeOptions)
        }

        fun editor(pkg: String?, inputType: Int = InputType.TYPE_CLASS_TEXT, imeOptions: Int = 0) {
            generation++
            editorIdentity = ImeEditorIdentity(pkg, 1, inputType, imeOptions)
            connection = Any()
            controller.onEditorChanged(generation, editorIdentity, connection)
        }

        fun start() {
            runtime.onTap()
            runtime.onTap()
        }

        // Fakes the ASR result, after the real runtime has acquired the lease and minted its token.
        fun asrResult(text: String) {
            runtime.handleTranscriptionResult(text, token = 1)
            idle()
        }

        fun finishHistory() {
            pendingHistory.single().invoke()
            idle()
        }
    }

    private fun runtimeFor(listener: RuntimeListener) =
        DictationRuntime(app, listener, InMemoryDictationSessionLeaseRegistry(), engineFactory = ::FakeRecordingEngine)

    private fun idle() = shadowOf(Looper.getMainLooper()).idle()

    private fun saveRules() {
        assertTrue(store.confirm("ram bler", "Ramblr") is CorrectionSaveResult.Saved)
        assertTrue(store.confirm("kubernetis", "Kubernetes", "com.example.notes") is CorrectionSaveResult.Saved)
    }

    @Test fun guidedVerbatimBypassesFinalEditsAndDictationTranslationUntilExactRestore() {
        val prefs = app.getSharedPreferences("ramblr", Context.MODE_PRIVATE)
        prefs.edit().putString("post_processing_prompt", "Synthetic manual prompt").apply()
        store.confirm("ram bler", "Ramblr", "com.example.notes")
        SnippetsStore.save(app, listOf(SnippetEntry("email", "my email", "me@example.com")))
        SnippetsToggle.setEnabled(app, true)
        val before = prefs.all
        val presets = DictationPresetStore(app)
        val preset = DictationPreset(PresetRouting.FAST, PresetStyle.VERBATIM)
        val readiness = PresetReadiness(localTranscription = LocalModelReadiness.READY)
        val preview = (presets.previewApply(preset, readiness) as PresetPreview.Ready).change
        val restore = (preview.confirm(allowDisclosure = true) as PresetResult.Completed).value
        val raw = "ram bler my email."
        val ime = ImeHarness(translation = "Spanish")
        ime.start()
        ime.asrResult(raw)
        ime.finishHistory()
        assertEquals(listOf(raw), ime.commits)
        assertEquals(listOf(DictationHistoryEntry(ime.history.single().timestamp, raw, null)), ime.history)
        assertTrue(ime.notices.any { it.contains("Verbatim skips translation") })
        assertTrue(ime.clipboard.isEmpty())
        assertEquals("Synthetic manual prompt", prefs.getString("post_processing_prompt", null))
        assertTrue((restore.preview() as PresetPreview.Ready).change.confirm(allowDisclosure = true) is PresetResult.Completed)
        assertEquals(before, prefs.all)

        val legacyIme = ImeHarness()
        legacyIme.start()
        legacyIme.asrResult(raw)
        legacyIme.finishHistory()
        assertEquals(listOf("Ramblr me@example.com."), legacyIme.commits)
    }

    @Test fun perAppStyleWinsOverGuidedVerbatimWithAnActiveTranslationTarget() {
        val presets = DictationPresetStore(app)
        val preset = DictationPreset(PresetRouting.FAST, PresetStyle.VERBATIM)
        val readiness = PresetReadiness(localTranscription = LocalModelReadiness.READY)
        PerAppPersonaStore.record(app, "com.example.notes", CleanupPersonas.NATURAL)
        store.confirm("ram bler", "Ramblr", "com.example.notes")
        val preview = (presets.previewApply(preset, readiness) as PresetPreview.Ready).change
        assertTrue(preview.confirm(allowDisclosure = true) is PresetResult.Completed)

        val ime = ImeHarness(translation = "Spanish")
        ime.start()
        ime.asrResult("ram bler.")
        ime.finishHistory()
        assertEquals(listOf("Ramblr"), ime.commits)
        assertTrue(ime.notices.none { it.contains("Verbatim skips translation") })
    }

    @Test fun pendingHistoryFreezesRulesAndAuthoredSnippetsForTheVerifiedEditor() {
        store.confirm("ram bler", "Ramblr", "com.example.notes")
        store.confirm("sincerely", "rewritten", "com.example.notes")
        SnippetsStore.save(app, listOf(SnippetEntry("signoff", "sign off", "Sincerely.")))
        SnippetsToggle.setEnabled(app, true)
        val ime = ImeHarness()
        ime.start()
        ime.asrResult("ram bler sign off")
        SnippetsStore.save(app, listOf(SnippetEntry("signoff", "sign off", "Updated")))
        ime.finishHistory()

        assertEquals(listOf("Ramblr Sincerely."), ime.commits)
        assertEquals(listOf("ram bler Sincerely."), ime.history.map { it.rawText })
        assertTrue(ime.clipboard.isEmpty())
    }

    @Test fun matchingImeTicketAppliesGlobalAndScopedRulesThroughActualCommit() {
        saveRules()
        val ime = ImeHarness()
        ime.start()
        ime.asrResult("ram bler runs kubernetis.")
        ime.finishHistory()

        assertEquals(listOf("Ramblr runs Kubernetes."), ime.commits)
        assertEquals(listOf("Ramblr runs kubernetis."), ime.history.map { it.rawText })
        assertTrue(ime.clipboard.isEmpty())
    }

    @Test fun awayAndBackUsesOnlyGlobalRulesForBackgroundDelivery() {
        saveRules()
        val ime = ImeHarness()
        ime.start()
        ime.editor("com.example.chat")
        ime.editor("com.example.notes")
        ime.asrResult("ram bler runs kubernetis.")
        ime.finishHistory()

        assertTrue(ime.commits.isEmpty())
        assertEquals(listOf("Ramblr runs kubernetis."), ime.clipboard)
    }

    @Test fun editorSwitchWhileHistoryIsPendingNeverMakesScopedTextAvailable() {
        saveRules()
        val ime = ImeHarness()
        ime.start()
        ime.asrResult("ram bler runs kubernetis.")
        ime.editor("com.example.chat")
        ime.finishHistory()

        assertTrue(ime.commits.isEmpty())
        assertEquals(listOf("Ramblr runs kubernetis."), ime.clipboard)
        assertEquals(listOf("Ramblr runs kubernetis."), ime.history.map { it.rawText })
    }

    @Test fun noLearningEditorUsesGlobalRulesWithoutWritingHistory() {
        saveRules()
        val ime = ImeHarness(imeOptions = EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING)
        ime.start()
        ime.asrResult("ram bler runs kubernetis.")

        assertEquals(listOf("Ramblr runs kubernetis."), ime.commits)
        assertTrue(ime.pendingHistory.isEmpty())
    }

    @Test fun exclusionAtDeliverySuppressesInsertionAndUsesGlobalRulesInHistory() {
        saveRules()
        val ime = ImeHarness()
        ime.start()
        ime.excluded = true
        ime.asrResult("ram bler runs kubernetis.")
        ime.finishHistory()

        assertTrue(ime.commits.isEmpty())
        assertTrue(ime.clipboard.isEmpty())
        assertEquals(listOf("Ramblr runs kubernetis."), ime.history.map { it.rawText })
    }

    @Test fun preservesOriginalSnippetsAndNeverInventsSnippetTriggers() {
        store.confirm("send", "my email")
        SnippetsStore.save(app, listOf(SnippetEntry("email", "my email", "me@example.com")))
        SnippetsToggle.setEnabled(app, true)
        val ime = ImeHarness()
        ime.start()
        ime.asrResult("send my email")
        ime.finishHistory()

        assertEquals(listOf("my email me@example.com"), ime.commits)
    }

    @Test fun corruptStoreFailsClosedWithoutBreakingDelivery() {
        File(app.noBackupFilesDir, CorrectionMemoryStore.FILE_NAME).writeText("{not valid json")
        val ime = ImeHarness()
        ime.start()
        ime.asrResult("hello world.")
        ime.finishHistory()

        assertEquals(listOf("hello world"), ime.commits)
    }

    @Test fun noSpeechDoesNotDeliverCorrections() {
        saveRules()
        val ime = ImeHarness()
        ime.start()
        ime.asrResult("   ")

        assertTrue(ime.commits.isEmpty())
        assertTrue(ime.pendingHistory.isEmpty())
        assertTrue(ime.clipboard.isEmpty())
    }

    class OverlayService : WhisperAccessibilityService() {
        var foreground = "com.example.notes"
        @Suppress("DEPRECATION")
        override fun readCaptureTarget(): Pair<String, AccessibilityNodeInfo?> =
            "com.example.notes" to AccessibilityNodeInfo.obtain()

        override fun readDeliveryProbe(capturedPackage: String, capturedNode: AccessibilityNodeInfo?) =
            DeliveryProbe(
                capturedPackage, foreground, foreground, deviceLocked = false,
                fieldState = if (capturedPackage == foreground) CapturedFieldState.FOCUSED else CapturedFieldState.MOVED_AWAY,
            )
    }

    @Test fun overlayEmptyScanRetryReroutesOnlyGlobalText() {
        saveRules()
        val service = Robolectric.buildService(OverlayService::class.java).create().get()
        val runtime = runtimeFor(service.runtimeListener)
        runtime.onTap()
        runtime.onTap()
        runtime.handleTranscriptionResult("ram bler runs kubernetis.", token = 1)
        idle()

        service.foreground = "com.example.chat"
        shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(400))

        val clipboard = app.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        assertEquals("Ramblr runs kubernetis.", clipboard.primaryClip?.getItemAt(0)?.text?.toString())
    }

    @Test fun localBatchAndCleanupFallbackCorrectOnlyTheDeliveryCandidate() {
        saveRules()
        val ime = ImeHarness()
        val prefs = app.getSharedPreferences("ramblr", Context.MODE_PRIVATE)
        prefs.edit().putBoolean("use_local", true).putString("model_name", "test-local").commit()
        PostProcessingToggle.setEnabled(app, true)
        CloudFeatureToggle.setCleanupEnabled(app, false)
        ProviderChainStore.save(app, ProviderChain(listOf(ProviderChainEntry(ProviderKind.LOCAL, "test-cleanup"))))
        // A marker suppresses VAD provisioning; an absent VAD file skips native VAD initialization.
        val vadDir = ModelDownloader.modelDir(app, SILERO_VAD_MODEL).apply { mkdirs() }
        ModelDownloader.completeMarker(vadDir).createNewFile()

        val raw = "ram bler runs kubernetis at eight thirty"
        lateinit var engine: FakeRecordingEngine
        val runtime = DictationRuntime(
            app, ime.controller.listener, InMemoryDictationSessionLeaseRegistry(),
            transcriberHooks = TranscriberHooks(
                createLocal = { _, _ -> fakeLocalTranscriber() },
                releaseLocal = {},
                decodeLocal = { _, _, _ -> raw },
                runOffMain = { it() },
            ),
            engineFactory = { cache, state -> FakeRecordingEngine(cache, state).also { engine = it } },
        )
        runtime.initLocalModel()
        runtime.onTap()
        runtime.onTap()
        engine.finishWith(testPcm())
        awaitHistory(ime)
        ime.finishHistory()

        assertEquals(listOf("Ramblr runs Kubernetes at 8:30"), ime.commits)
        assertEquals(raw, ime.history.single().rawText)
        assertEquals("Ramblr runs kubernetis at 8:30", ime.history.single().cleanedText)
    }

    private fun fakeLocalTranscriber(): LocalTranscriber {
        val type = Class.forName("sun.misc.Unsafe")
        val unsafe = type.getDeclaredField("theUnsafe").apply { isAccessible = true }.get(null)
        return type.getMethod("allocateInstance", Class::class.java)
            .invoke(unsafe, LocalTranscriber::class.java) as LocalTranscriber
    }

    private fun testPcm(): File =
        File.createTempFile("correction", ".pcm", app.cacheDir).apply { writeBytes(ByteArray(32000)) }

    private fun awaitHistory(ime: ImeHarness) {
        val deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(5)
        while (ime.pendingHistory.isEmpty() && System.nanoTime() < deadline) {
            idle()
            Thread.sleep(10)
        }
    }

    @Test fun authoritativeCloudLiveFinalReachesTheImeCommitWithCorrections() {
        saveRules()
        val ime = ImeHarness()
        lateinit var engine: FakeRecordingEngine
        lateinit var cloudListener: CloudLiveTranscriptionListener
        val factory = CloudLiveTranscriptionSessionFactory { listener ->
            cloudListener = listener
            object : CloudLiveTranscriptionSession {
                override fun connect() = Unit
                override fun startActivity() = true
                override fun sendPcm(buffer: ByteArray, length: Int) = true
                override fun endActivity() = true
                override fun cancel() = Unit
                override fun close() = Unit
            }
        }
        val runtime = DictationRuntime(
            app, ime.controller.listener, InMemoryDictationSessionLeaseRegistry(),
            cloudLiveFactory = { factory },
        ) { cache, state -> FakeRecordingEngine(cache, state).also { engine = it } }

        runtime.onTap()
        runtime.onTap()
        engine.finishWith(testPcm())
        cloudListener.onTerminal(CloudLiveTerminal.Success("ram bler runs kubernetis.", CloudLiveTiming(1, finalAtMs = 2)))
        awaitHistory(ime)
        ime.finishHistory()

        assertEquals(listOf("Ramblr runs Kubernetes."), ime.commits)
    }
}
