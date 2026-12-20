package com.trevornk.ramblr

import android.Manifest
import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.os.SystemClock
import android.util.Log
import android.view.Surface
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.EditText
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.Locale

@RunWith(AndroidJUnit4::class)
class SelectionVoiceDeviceTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val automation = instrumentation.uiAutomation

    // Note: VoiceDelivery.CLIPBOARD_ONLY is not exercised end-to-end via the production picker
    // because read-only selections do not expose "Edit by voice" (verified below).
    @Test fun protectsReadOnlyAndUnknownSelections() = withHost { host, editor ->
        seedClipboard()
        for (readOnly in listOf(true, null)) {
            withSelection(host, readOnly) { activity ->
                instrumentation.waitForIdleSync()
                assertFalse("Voice action shown for read-only or unknown selection", visible("Edit by voice"))
                // With no cleanup plan, the existing failure path may finish immediately.
                if (!activity.isFinishing) tap("Cancel")
            }
            assertResult(host as ResultHostActivity, Activity.RESULT_CANCELED, null)
            assertHost(host, editor, ORIGINAL, CLIPBOARD_SENTINEL)
        }
    }

    @Test fun missingModelLeavesSelectionAndClipboardAlone() = withHost { host, editor ->
        requireMicPermission()
        withCloudReadyForVoiceEdit {
            val prefs = context.getSharedPreferences("ramblr", Context.MODE_PRIVATE)
            val selected = prefs.getString("model_name", null)
            check(prefs.edit().putString("model_name", "missing-selection-voice-test-model").commit())
            try {
                seedClipboard()
                withSelection(host, false) {
                    tap("Edit by voice")
                    tap("Start mic")
                    node("Install and select an on-device speech model")
                    assertFalse(visible("Apply"))
                    tap("Cancel")
                }
                assertResult(host as ResultHostActivity, Activity.RESULT_CANCELED, null)
                assertHost(host, editor, ORIGINAL, CLIPBOARD_SENTINEL)
            } finally {
                check(prefs.edit().putString("model_name", selected).commit())
            }
        }
    }

    @Test fun heldDictationLeaseBlocksVoiceCapture() = withHost { host, editor ->
        requireMicPermission()
        requireInstalledModel()
        withCloudReadyForVoiceEdit {
            val lease = checkNotNull(ProcessDictationSessionLeaseRegistry.tryAcquire())
            try {
                seedClipboard()
                withSelection(host, false) {
                    tap("Edit by voice")
                    tap("Start mic")
                    node("Ramblr is using the mic")
                    assertFalse(visible("Listening for an edit"))
                    tap("Cancel")
                }
                assertResult(host as ResultHostActivity, Activity.RESULT_CANCELED, null)
                assertHost(host, editor, ORIGINAL, CLIPBOARD_SENTINEL)
            } finally {
                ProcessDictationSessionLeaseRegistry.release(lease)
            }
        }
    }

    @Test fun realAsrPreviewCancelAndApply() = withHost { host, editor ->
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(args.getString("feedMic") == "true" && args.getString("cloudRewrite") == "true")
        requireMicPermission()
        requireInstalledModel()
        assertTrue(
            "Configure a cloud cleanup provider and API key on this device first",
            SelectionVoiceCloudRewriter.plan(context) is SelectionVoiceCloudPlan.Ready,
        )
        val previousConsent = SelectionVoiceCloudConsent.isGranted(context)
        SelectionVoiceCloudConsent.grant(context)
        try {
            seedClipboard()
            var appliedProposal = ""
            for (apply in listOf(false, true)) {
                withSelection(host, false) {
                    tap("Edit by voice")
                    tap("Start mic")
                    node("Listening for an edit")
                    // External driver feeds a spoken edit instruction into the mic.
                    Log.i(TAG, if (apply) "FEED_APPLY" else "FEED_CANCEL")
                    node("Review voice edit", 45_000)
                    assertEquals(ORIGINAL, nodeById("selection_voice_original_text").text.toString())
                    val proposalText = nodeById("selection_voice_proposed_text").text.toString()
                    assertTrue(proposalText.isNotBlank() && proposalText != ORIGINAL)
                    assertTrue(proposalText.contains("2027-01-12") && proposalText.contains("2027-01-15"))
                    if (apply) appliedProposal = proposalText
                    Log.i(TAG, "Original and cloud proposal verified, both dates preserved")
                    tap(if (apply) "Apply" else "Cancel")
                }
                if (apply) {
                    assertResult(host as ResultHostActivity, Activity.RESULT_OK, appliedProposal)
                    assertHost(host, editor, appliedProposal, appliedProposal, sensitive = true)
                } else {
                    assertResult(host as ResultHostActivity, Activity.RESULT_CANCELED, null)
                    assertHost(host, editor, ORIGINAL, CLIPBOARD_SENTINEL)
                }
            }
            instrumentation.runOnMainSync {
                assertTrue(editor.onTextContextMenuItem(android.R.id.undo))
                assertEquals(ORIGINAL, editor.text.toString())
            }
        } finally {
            if (previousConsent) SelectionVoiceCloudConsent.grant(context) else SelectionVoiceCloudConsent.revoke(context)
        }
    }

    @Test fun offlinePcmReplayPreviewCancelAndApply() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("replayPcm") == "true")
        check(BuildConfig.DEBUG) { "Offline PCM replay requires a debug target" }
        requireMicPermission()
        val instruction = transcribeOfflineFixture()
        assertTrue(instruction.isNotBlank())

        withCloudReadyForVoiceEdit {
            withHost { host, editor ->
                node(ORIGINAL)
                saveHostScreenshot("selection-voice-offline-original.png")
                seedClipboard()

                withInjectedPreview(host, editor) {
                    tap("Cancel")
                }
                assertResult(host as ResultHostActivity, Activity.RESULT_CANCELED, null)
                assertHost(host, editor, ORIGINAL, CLIPBOARD_SENTINEL)
                Log.i(TAG, "OFFLINE_PCM_REPLAY Cancel returned RESULT_CANCELED and preserved editor and clipboard")

                withInjectedPreview(host, editor) {
                    // Simulate a caller changing its text and selected range while the preview is open.
                    instrumentation.runOnMainSync {
                        editor.setText(STALE_EDITOR)
                        editor.setSelection(0, STALE_SELECTION_END)
                    }
                    tap("Apply")
                }
                assertResult(host as ResultHostActivity, Activity.RESULT_OK, SYNTHETIC_PROPOSED)
                assertHost(
                    host,
                    editor,
                    SYNTHETIC_PROPOSED + STALE_EDITOR.substring(STALE_SELECTION_END),
                    SYNTHETIC_PROPOSED,
                    sensitive = true,
                )
                instrumentation.runOnMainSync {
                    editor.setText(ORIGINAL)
                }
                Log.i(TAG, "OFFLINE_PCM_REPLAY Apply returned RESULT_OK, replaced current host selection, and copied sensitive clip")

                seedClipboard()
                withInjectedPreview(host, editor) {
                    tap("Apply")
                }
                assertResult(host as ResultHostActivity, Activity.RESULT_OK, SYNTHETIC_PROPOSED)
                assertHost(host, editor, SYNTHETIC_PROPOSED, SYNTHETIC_PROPOSED, sensitive = true)
                instrumentation.runOnMainSync {
                    assertTrue(editor.onTextContextMenuItem(android.R.id.undo))
                    assertEquals(ORIGINAL, editor.text.toString())
                    editor.setSelection(editor.length())
                }
                saveHostScreenshot("selection-voice-offline-undone.png")
                Log.i(TAG, "OFFLINE_PCM_REPLAY Apply returned RESULT_OK, replaced selection, copied sensitive clip, and Undo verified")
            }
        }
    }

    private fun transcribeOfflineFixture(): String {
        val model = context.getSharedPreferences("ramblr", Context.MODE_PRIVATE)
            .getString("model_name", "").orEmpty()
        assertTrue("Select an installed Parakeet model first",
            model.contains("parakeet", ignoreCase = true) && model in LocalTranscriber.availableModels(context))
        val fixture = File(context.filesDir, "selection-voice-fixture.pcm")
        val size = fixture.length()
        assertTrue("Stage raw mono 16 kHz PCM16LE at ${fixture.name}",
            fixture.isFile && size in (REPLAY_SAMPLE_RATE / 2L)..(REPLAY_SAMPLE_RATE * 16L) && size % 2L == 0L)
        val bytes = fixture.readBytes()
        val samples = try {
            assertFalse("Stage PCM data without the WAV header", bytes.decodeToString(0, 4) == "RIFF")
            PcmFileBuffer.bytesToFloatArray(bytes, bytes.size)
        } finally {
            bytes.fill(0)
        }
        val instruction = try {
            val transcriber = checkNotNull(LocalTranscriber.create(context, model)) {
                "Could not load selected Parakeet model"
            }
            try {
                transcriber.transcribe(samples, REPLAY_SAMPLE_RATE)
            } finally {
                transcriber.release()
            }
        } finally {
            samples.fill(0f)
        }
        assertEquals("Parakeet must recognize the synthetic utterance", "shorten this",
            instruction.trim().trimEnd('.', '!', '?').lowercase(Locale.ROOT))
        Log.i(TAG, "OFFLINE_PCM_REPLAY LocalTranscriber model=$model samples=${samples.size} " +
            "sampleRate=$REPLAY_SAMPLE_RATE source=staged_pcm")
        return instruction
    }

    /**
     * Pixel proof for the cloud edit pipeline. The mic and on-device ASR are bypassed by invoking the
     * production dialog's private `onInstructionRecognized` with a typed instruction, so consent,
     * the real configured provider chain, the rewrite guard, the preview and Apply all run as shipped.
     * Modes (`-e proofMode`): consentOff, apply, cancelTap, rotate, failure. `-e instruction "..."`.
     */
    @Test fun cloudProof() {
        val args = InstrumentationRegistry.getArguments()
        val mode = args.getString("proofMode") ?: return assumeTrue(false)
        val instruction = args.getString("instruction") ?: "Shorten this, but keep both dates"
        val previousConsent = SelectionVoiceCloudConsent.isGranted(context)
        if (mode == "consentOff") SelectionVoiceCloudConsent.revoke(context) else SelectionVoiceCloudConsent.grant(context)
        try {
            withHost { host, editor ->
                seedClipboard()
                var applied = ""
                try {
                    withSelection(host, false) { activity ->
                        tap("Edit by voice")
                        if (mode == "consentOff") {
                            node("Send selected text to")
                            Log.i(TAG, "CLOUD_PROOF consentOff prompt visible; declining")
                            tap("Not now")
                            return@withSelection
                        }
                        node("Start mic", clickable = true)
                        val voiceField = ProcessTextActivity::class.java.getDeclaredField("voice").apply { isAccessible = true }
                        val recognized = voiceField.type.getDeclaredMethod("onInstructionRecognized", String::class.java)
                            .apply { isAccessible = true }
                        instrumentation.runOnMainSync { recognized.invoke(checkNotNull(voiceField.get(activity)), instruction) }
                        node("Rewriting")
                        when (mode) {
                            "cancelTap" -> {
                                tap("Cancel")
                                Log.i(TAG, "CLOUD_PROOF cancelTap tapped Cancel during Rewriting")
                            }
                            "rotate" -> {
                                try {
                                    assertTrue(automation.setRotation(Surface.ROTATION_90))
                                    val deadline = SystemClock.elapsedRealtime() + 5_000
                                    while (!activity.isFinishing && !activity.isDestroyed &&
                                        SystemClock.elapsedRealtime() < deadline
                                    ) {
                                        SystemClock.sleep(100)
                                    }
                                    assertTrue(activity.isFinishing || activity.isDestroyed)
                                } finally {
                                    automation.setRotation(android.app.UiAutomation.ROTATION_UNFREEZE)
                                }
                                Log.i(TAG, "CLOUD_PROOF rotate closed the session during Rewriting")
                            }
                            "failure" -> {
                                node("Nothing was changed", 30_000)
                                Log.i(TAG, "CLOUD_PROOF failure message shown")
                                tap("Cancel")
                            }
                            else -> {
                                node("Review voice edit", 45_000)
                                val proposed = nodeById("selection_voice_proposed_text").text.toString()
                                Log.i(TAG, "CLOUD_PROOF proposal=[" + proposed + "]")
                                if (visible("Note:")) Log.i(TAG, "CLOUD_PROOF warning shown")
                                applied = proposed
                                tap("Apply")
                            }
                        }
                    }
                } finally {
                    automation.setRotation(android.app.UiAutomation.ROTATION_UNFREEZE)
                }
                if (mode == "cancelTap" || mode == "rotate") {
                    SystemClock.sleep(20_000)
                    assertFalse("late result must not surface", visible("Review voice edit"))
                    Log.i(TAG, "CLOUD_PROOF no late result after 20s")
                }
                if (mode == "apply") {
                    assertResult(host as ResultHostActivity, Activity.RESULT_OK, applied)
                    assertHost(host, editor, applied, applied, sensitive = true)
                    instrumentation.runOnMainSync {
                        assertTrue(editor.onTextContextMenuItem(android.R.id.undo))
                        assertEquals(ORIGINAL, editor.text.toString())
                    }
                    Log.i(TAG, "CLOUD_PROOF apply: RESULT_OK replacement, sensitive clip, and host Undo verified")
                } else {
                    assertResult(host as ResultHostActivity, Activity.RESULT_CANCELED, null)
                    assertHost(host, editor, ORIGINAL, CLIPBOARD_SENTINEL)
                    Log.i(TAG, "CLOUD_PROOF $mode: RESULT_CANCELED, editor and clipboard untouched")
                }
                saveHostScreenshot("cloud-proof-$mode.png")
            }
        } finally {
            if (previousConsent) SelectionVoiceCloudConsent.grant(context) else SelectionVoiceCloudConsent.revoke(context)
        }
    }

    private fun withInjectedPreview(host: Activity, editor: EditText, block: () -> Unit) {
        instrumentation.runOnMainSync { editor.selectAll() }
        withSelection(host, false) { activity ->
            tap("Edit by voice")
            node("Start mic", clickable = true)
            node("You’ll review the proposed text before applying it")
            assertFalse(visible("Listening for an edit"))
            assertFalse(visible("Apply"))
            // Enter through the production picker. Inject the synthetic proposal only at the
            // preview boundary of the actual dialog owned by this activity.
            val voiceField = ProcessTextActivity::class.java.getDeclaredField("voice").apply { isAccessible = true }
            val showPreview = voiceField.type.getDeclaredMethod("showPreview", String::class.java, Set::class.java)
                .apply { isAccessible = true }
            instrumentation.runOnMainSync {
                showPreview.invoke(
                    checkNotNull(voiceField.get(activity)),
                    SYNTHETIC_PROPOSED,
                    emptySet<SelectionVoiceRewriteWarning>(),
                )
            }
            node("Review voice edit")
            assertEquals(ORIGINAL, nodeById("selection_voice_original_text").text.toString())
            assertEquals(SYNTHETIC_PROPOSED, nodeById("selection_voice_proposed_text").text.toString())
            block()
        }
    }

    private fun saveHostScreenshot(name: String) {
        instrumentation.waitForIdleSync()
        val screenshot = checkNotNull(automation.takeScreenshot()) { "Could not capture $name" }
        try {
            File(context.filesDir, name).outputStream().use { output ->
                assertTrue("Write $name", screenshot.compress(Bitmap.CompressFormat.PNG, 100, output))
            }
        } finally {
            screenshot.recycle()
        }
        Log.i(TAG, "OFFLINE_PCM_REPLAY saved $name to target filesDir")
    }

    @Test fun rotationClosesAnActiveTakeWithoutCopying() = withHost { host, editor ->
        requireMicPermission()
        requireInstalledModel()
        withCloudReadyForVoiceEdit {
            seedClipboard()
            try {
                withSelection(host, false) { activity ->
                    tap("Edit by voice")
                    tap("Start mic")
                    node("Listening for an edit")
                    assertTrue(automation.setRotation(Surface.ROTATION_90))
                    assertResult(host as ResultHostActivity, Activity.RESULT_CANCELED, null)
                    assertHost(host, editor, ORIGINAL, CLIPBOARD_SENTINEL)
                    assertTrue(activity.isFinishing || activity.isDestroyed)
                    assertFalse(visible("Review voice edit"))
                }
            } finally {
                automation.setRotation(android.app.UiAutomation.ROTATION_UNFREEZE)
            }
        }
    }

    /**
     * Stages cloud-cleanup readiness + consent for offline tests that exercise pre-network steps
     * (missing ASR model, busy mic lease, rotation, or injected preview) and restores the exact
     * pre-test prefs and synthetic credential afterward. Never makes a network call.
     */
    private fun withCloudReadyForVoiceEdit(block: () -> Unit) {
        val prefs = context.getSharedPreferences("ramblr", Context.MODE_PRIVATE)
        val hadCloudToggle = prefs.contains(KEY_CLOUD_CLEANUP_ENABLED)
        val prevCloudToggle = prefs.getBoolean(KEY_CLOUD_CLEANUP_ENABLED, true)
        val hadConsent = prefs.contains(SelectionVoiceCloudConsent.KEY_CONSENT)
        val prevConsent = prefs.getBoolean(SelectionVoiceCloudConsent.KEY_CONSENT, false)
        val hadChain = prefs.contains(KEY_PROVIDER_CHAIN_ENTRIES)
        val prevChain = prefs.getString(KEY_PROVIDER_CHAIN_ENTRIES, null)

        val stagedSyntheticProvider = SelectionVoiceCloudRewriter.plan(context) !is SelectionVoiceCloudPlan.Ready
        if (stagedSyntheticProvider) {
            CloudFeatureToggle.setCleanupEnabled(context, true)
            ProviderCredentialStore.set(context, TEST_ENTRY_ID, "test-key-offline-only")
            ProviderChainStore.save(
                context,
                ProviderChain(listOf(ProviderChainEntry(ProviderKind.OPENAI, PostProcessor.DEFAULT_MODEL, id = TEST_ENTRY_ID))),
            )
        }
        SelectionVoiceCloudConsent.grant(context)
        try {
            block()
        } finally {
            if (stagedSyntheticProvider) {
                ProviderCredentialStore.clear(context, TEST_ENTRY_ID)
            }
            prefs.edit().apply {
                if (hadCloudToggle) putBoolean(KEY_CLOUD_CLEANUP_ENABLED, prevCloudToggle)
                else remove(KEY_CLOUD_CLEANUP_ENABLED)
                if (hadConsent) putBoolean(SelectionVoiceCloudConsent.KEY_CONSENT, prevConsent)
                else remove(SelectionVoiceCloudConsent.KEY_CONSENT)
                if (stagedSyntheticProvider) {
                    if (hadChain) putString(KEY_PROVIDER_CHAIN_ENTRIES, prevChain)
                    else remove(KEY_PROVIDER_CHAIN_ENTRIES)
                }
            }.commit()
        }
    }

    private fun requireMicPermission() {
        assertEquals(PackageManager.PERMISSION_GRANTED, context.checkSelfPermission(Manifest.permission.RECORD_AUDIO))
    }

    private fun requireInstalledModel() {
        val installed = LocalTranscriber.availableModels(context)
        val selected = context.getSharedPreferences("ramblr", Context.MODE_PRIVATE)
            .getString("model_name", "").orEmpty()
        assertTrue("Stage a selected, installed ASR model first", installed.isNotEmpty() &&
            (selected.isBlank() || selected in installed))
    }

    private fun withHost(block: (Activity, EditText) -> Unit) {
        val host = instrumentation.startActivitySync(
            Intent()
                .setComponent(ComponentName(context, ResultHostActivity::class.java))
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        ) as ResultHostActivity
        try {
            instrumentation.runOnMainSync {
                host.editor.apply {
                    setText(ORIGINAL)
                    showSoftInputOnFocus = false
                    requestFocus()
                }
            }
            block(host, host.editor)
        } finally {
            instrumentation.runOnMainSync { host.finish() }
        }
    }

    private fun withSelection(host: Activity, readOnly: Boolean?, block: (Activity) -> Unit) {
        val resultHost = host as ResultHostActivity
        val monitor = instrumentation.addMonitor(ProcessTextActivity::class.java.name, null, false)
        try {
            instrumentation.runOnMainSync {
                resultHost.resultCode = null
                resultHost.resultText = null
                resultHost.editor.selectAll()
                val request = Intent(Intent.ACTION_PROCESS_TEXT)
                    .setClass(context, ProcessTextActivity::class.java)
                    .setType("text/plain")
                    .putExtra(Intent.EXTRA_PROCESS_TEXT, ORIGINAL)
                if (readOnly != null) request.putExtra(Intent.EXTRA_PROCESS_TEXT_READONLY, readOnly)
                host.startActivityForResult(request, 429)
            }
            val selectionActivity = checkNotNull(instrumentation.waitForMonitorWithTimeout(monitor, 5_000))
            try {
                block(selectionActivity)
                instrumentation.waitForIdleSync()
                assertTrue("Selection activity closed", selectionActivity.isFinishing || selectionActivity.isDestroyed)
            } finally {
                instrumentation.runOnMainSync { selectionActivity.finish() }
            }
        } finally {
            instrumentation.removeMonitor(monitor)
        }
    }

    private fun assertResult(host: ResultHostActivity, code: Int, text: String?) {
        val deadline = SystemClock.elapsedRealtime() + 5_000
        while (host.resultCode == null && SystemClock.elapsedRealtime() < deadline) {
            SystemClock.sleep(50)
        }
        assertEquals(code, host.resultCode)
        assertEquals(text, host.resultText)
    }

    private fun seedClipboard() {
        node(ORIGINAL)
        instrumentation.runOnMainSync {
            context.getSystemService(ClipboardManager::class.java)
                .setPrimaryClip(ClipData.newPlainText("Synthetic fixture", CLIPBOARD_SENTINEL))
        }
    }

    private fun assertHost(host: Activity, editor: EditText, text: String, clip: String, sensitive: Boolean = false) {
        val deadline = SystemClock.elapsedRealtime() + 5_000
        var restored = false
        while (!restored && SystemClock.elapsedRealtime() < deadline) {
            instrumentation.runOnMainSync { restored = host.hasWindowFocus() }
            if (!restored) SystemClock.sleep(50)
        }
        assertTrue("The host regained focus", restored)
        instrumentation.runOnMainSync {
            assertEquals(text, editor.text.toString())
            val primary = context.getSystemService(ClipboardManager::class.java).primaryClip
            assertEquals(clip, primary?.getItemAt(0)?.text?.toString())
            if (sensitive) {
                assertTrue(primary?.description?.extras?.getBoolean("android.content.extra.IS_SENSITIVE") == true)
            }
        }
    }

    private fun nodeById(id: String, timeoutMs: Long = 5_000): AccessibilityNodeInfo {
        val fullId = "${context.packageName}:id/$id"
        val deadline = SystemClock.elapsedRealtime() + timeoutMs
        do {
            automation.rootInActiveWindow
                ?.findAccessibilityNodeInfosByViewId(fullId)
                ?.firstOrNull { it.isVisibleToUser }
                ?.let { return it }
            SystemClock.sleep(50)
        } while (SystemClock.elapsedRealtime() < deadline)
        throw AssertionError("Missing visible view: $fullId")
    }

    private fun texts(root: AccessibilityNodeInfo?): List<String> {
        if (root == null) return emptyList()
        val own = if (root.isVisibleToUser) listOfNotNull(root.text?.toString()) else emptyList()
        return own + (0 until root.childCount).flatMap { texts(root.getChild(it)) }
    }

    private fun visible(text: String): Boolean = findNode(automation.rootInActiveWindow, text) != null

    private fun node(text: String, timeoutMs: Long = 5_000, clickable: Boolean = false): AccessibilityNodeInfo {
        val deadline = SystemClock.elapsedRealtime() + timeoutMs
        do {
            findNode(automation.rootInActiveWindow, text, clickable)?.let { return it }
            SystemClock.sleep(50)
        } while (SystemClock.elapsedRealtime() < deadline)
        throw AssertionError("Missing visible text: $text; visible=" + texts(automation.rootInActiveWindow))
    }

    private fun findNode(root: AccessibilityNodeInfo?, text: String, clickable: Boolean = false): AccessibilityNodeInfo? {
        if (root == null) return null
        if (root.isVisibleToUser && root.text?.contains(text, ignoreCase = true) == true &&
            (!clickable || root.isClickable)
        ) return root
        for (index in 0 until root.childCount) {
            findNode(root.getChild(index), text, clickable)?.let { return it }
        }
        return null
    }

    private fun tap(text: String) {
        val button = node(text, clickable = true)
        assertTrue("Tap $text", button.performAction(AccessibilityNodeInfo.ACTION_CLICK))
    }

    private companion object {
        const val TAG = "SelectionVoiceDeviceTest"
        const val ORIGINAL =
            "The meeting is on 2027-01-12 and your reply is due by 2027-01-15, so please confirm by then."
        const val SYNTHETIC_PROPOSED = "Meeting 2027-01-12; reply by 2027-01-15."
        const val CLIPBOARD_SENTINEL = "Selection voice synthetic clipboard sentinel"
        const val REPLAY_SAMPLE_RATE = 16_000
        const val STALE_EDITOR = "Another synthetic sentence now occupies the editor."
        const val STALE_SELECTION_END = 7
        const val TEST_ENTRY_ID = "selection-voice-device-test-entry"
        const val KEY_CLOUD_CLEANUP_ENABLED = "provider_chain_cloud_cleanup_enabled"
        const val KEY_PROVIDER_CHAIN_ENTRIES = "provider_chain_entries"
    }
}
