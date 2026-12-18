package com.trevornk.ramblr

import android.Manifest
import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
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

    @Test fun protectsReadOnlyAndUnknownSelections() = withHost { host, _ ->
        for (readOnly in listOf(true, null)) {
            withSelection(host, readOnly) { activity ->
                instrumentation.waitForIdleSync()
                assertFalse("Voice action shown for read-only or unknown selection", visible("Edit by voice"))
                // With no cleanup plan, the existing failure path may finish immediately.
                if (!activity.isFinishing) tap("Cancel")
            }
        }
    }

    @Test fun missingModelLeavesSelectionAndClipboardAlone() = withHost { host, editor ->
        requireMicPermission()
        val prefs = context.getSharedPreferences("ramblr", Context.MODE_PRIVATE)
        val selected = prefs.getString("model_name", null)
        check(prefs.edit().putString("model_name", "missing-selection-voice-test-model").commit())
        try {
            seedClipboard()
            withSelection(host, false) {
                tap("Edit by voice")
                tap("Start mic")
                node("Install and select an on-device speech model")
                assertFalse(visible("Apply (copy)"))
                tap("Cancel")
            }
            assertHost(host, editor, ORIGINAL, CLIPBOARD_SENTINEL)
        } finally {
            check(prefs.edit().putString("model_name", selected).commit())
        }
    }

    @Test fun heldDictationLeaseBlocksVoiceCapture() = withHost { host, editor ->
        requireMicPermission()
        requireInstalledModel()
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
            assertHost(host, editor, ORIGINAL, CLIPBOARD_SENTINEL)
        } finally {
            ProcessDictationSessionLeaseRegistry.release(lease)
        }
    }

    @Test fun realAsrPreviewCancelAndApply() = withHost { host, editor ->
        assumeTrue(InstrumentationRegistry.getArguments().getString("feedMic") == "true")
        requireMicPermission()
        requireInstalledModel()
        seedClipboard()
        for (apply in listOf(false, true)) {
            withSelection(host, false) {
                tap("Edit by voice")
                tap("Start mic")
                node("Listening for an edit")
                // The dedicated emulator's external driver feeds “Shorten this” into the mic.
                Log.i(TAG, if (apply) "FEED_APPLY" else "FEED_CANCEL")
                node("Review voice edit", 45_000)
                val preview = node(PROPOSED).text.toString()
                assertTrue(preview.contains("Original\n" + ORIGINAL))
                assertTrue(preview.contains("Proposed\n" + PROPOSED))
                Log.i(TAG, "Original and proposal verified, both dates preserved")
                tap(if (apply) "Apply (copy)" else "Cancel")
            }
            assertHost(host, editor, ORIGINAL, if (apply) PROPOSED else CLIPBOARD_SENTINEL, apply)
        }
        instrumentation.runOnMainSync {
            editor.selectAll()
            assertTrue(editor.onTextContextMenuItem(android.R.id.paste))
            assertEquals(PROPOSED, editor.text.toString())
            assertTrue(editor.onTextContextMenuItem(android.R.id.undo))
            assertEquals(ORIGINAL, editor.text.toString())
        }
    }

    @Test fun offlinePcmReplayPreviewCancelAndApply() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("replayPcm") == "true")
        check(BuildConfig.DEBUG) { "Offline PCM replay requires a debug target" }
        requireMicPermission()
        val instruction = transcribeOfflineFixture()

        withHost { host, editor ->
            node(ORIGINAL)
            saveHostScreenshot("selection-voice-offline-original.png")
            seedClipboard()

            withOfflinePreview(host, editor, instruction) {
                tap("Cancel")
            }
            assertHost(host, editor, ORIGINAL, CLIPBOARD_SENTINEL)
            Log.i(TAG, "OFFLINE_PCM_REPLAY Cancel preserved editor and clipboard")

            withOfflinePreview(host, editor, instruction) {
                // Simulate a caller changing its text and selected range while the preview is open.
                instrumentation.runOnMainSync {
                    editor.setText(STALE_EDITOR)
                    editor.setSelection(0, STALE_SELECTION_END)
                }
                tap("Apply (copy)")
            }
            assertHost(host, editor, STALE_EDITOR, PROPOSED, sensitive = true)
            instrumentation.runOnMainSync {
                assertEquals(0, editor.selectionStart)
                assertEquals(STALE_SELECTION_END, editor.selectionEnd)
                editor.setText(ORIGINAL)
            }
            Log.i(TAG, "OFFLINE_PCM_REPLAY Apply preserved changed editor text and range, copied reviewed snapshot")

            seedClipboard()
            withOfflinePreview(host, editor, instruction) {
                tap("Apply (copy)")
            }
            assertHost(host, editor, ORIGINAL, PROPOSED, sensitive = true)
            instrumentation.runOnMainSync {
                editor.selectAll()
                assertTrue(editor.onTextContextMenuItem(android.R.id.paste))
                assertEquals(PROPOSED, editor.text.toString())
                assertTrue(editor.onTextContextMenuItem(android.R.id.undo))
                assertEquals(ORIGINAL, editor.text.toString())
                editor.setSelection(editor.length())
            }
            saveHostScreenshot("selection-voice-offline-undone.png")
            Log.i(TAG, "OFFLINE_PCM_REPLAY Apply copied sensitive text, native paste and Undo verified")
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
            "sampleRate=$REPLAY_SAMPLE_RATE transcript=\"$instruction\" source=staged_pcm")
        return instruction
    }

    private fun withOfflinePreview(host: Activity, editor: EditText, instruction: String, block: () -> Unit) {
        instrumentation.runOnMainSync { editor.selectAll() }
        withSelection(host, false) { activity ->
            tap("Edit by voice")
            node("Start mic", clickable = true)
            node("You’ll review the proposed text before copying it")
            assertFalse(visible("Listening for an edit"))
            assertFalse(visible("Apply (copy)"))
            // Enter through the production picker. Substitute the decoded instruction only at the
            // capture-completion boundary of the actual dialog owned by this activity.
            val voiceField = ProcessTextActivity::class.java.getDeclaredField("voice").apply { isAccessible = true }
            val showProposal = voiceField.type.getDeclaredMethod("showProposal", String::class.java)
                .apply { isAccessible = true }
            instrumentation.runOnMainSync {
                showProposal.invoke(checkNotNull(voiceField.get(activity)), instruction)
            }
            node("Review voice edit")
            val preview = node(PROPOSED).text.toString()
            assertTrue(preview.contains("Original\n$ORIGINAL"))
            assertTrue(preview.contains("Proposed\n$PROPOSED"))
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
        seedClipboard()
        try {
            withSelection(host, false) { activity ->
                tap("Edit by voice")
                tap("Start mic")
                node("Listening for an edit")
                assertTrue(automation.setRotation(Surface.ROTATION_90))
                assertHost(host, editor, ORIGINAL, CLIPBOARD_SENTINEL)
                assertTrue(activity.isFinishing || activity.isDestroyed)
                assertFalse(visible("Review voice edit"))
            }
        } finally {
            automation.setRotation(android.app.UiAutomation.ROTATION_UNFREEZE)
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
            Intent(context, SnippetManagerActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        )
        lateinit var editor: EditText
        try {
            instrumentation.runOnMainSync {
                editor = EditText(host).apply {
                    setText(ORIGINAL)
                    showSoftInputOnFocus = false
                    requestFocus()
                }
                host.setContentView(editor)
            }
            block(host, editor)
        } finally {
            instrumentation.runOnMainSync { host.finish() }
        }
    }

    private fun withSelection(host: Activity, readOnly: Boolean?, block: (Activity) -> Unit) {
        val monitor = instrumentation.addMonitor(ProcessTextActivity::class.java.name, null, false)
        try {
            instrumentation.runOnMainSync {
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

    private fun visible(text: String): Boolean = findNode(automation.rootInActiveWindow, text) != null

    private fun node(text: String, timeoutMs: Long = 5_000, clickable: Boolean = false): AccessibilityNodeInfo {
        val deadline = SystemClock.elapsedRealtime() + timeoutMs
        do {
            findNode(automation.rootInActiveWindow, text, clickable)?.let { return it }
            SystemClock.sleep(50)
        } while (SystemClock.elapsedRealtime() < deadline)
        throw AssertionError("Missing visible text: $text")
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
            "Please note that the meeting will take place on 2027-01-12 and that your reply is due by 2027-01-15."
        const val PROPOSED =
            "Note that the meeting will take place on 2027-01-12 and that your reply is due by 2027-01-15."
        const val CLIPBOARD_SENTINEL = "Selection voice synthetic clipboard sentinel"
        const val REPLAY_SAMPLE_RATE = 16_000
        const val STALE_EDITOR = "Another synthetic sentence now occupies the editor."
        const val STALE_SELECTION_END = 7
    }
}
