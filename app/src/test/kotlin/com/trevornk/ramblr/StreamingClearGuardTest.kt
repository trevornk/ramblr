package com.trevornk.ramblr

import android.app.Activity
import android.content.ClipboardManager
import android.content.Context
import android.os.Looper
import android.text.InputType
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import java.time.Duration
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.android.controller.ServiceController
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowAccessibilityNodeInfo
import org.robolectric.shadows.ShadowAccessibilityService
import org.robolectric.shadows.ShadowToast

/**
 * #489: end-to-end host checks on [WhisperAccessibilityService] for Send / manual clear while
 * streaming live preview is active.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], shadows = [StreamingClearGuardTest.LiveNodeShadow::class])
class StreamingClearGuardTest {
    @Implements(AccessibilityNodeInfo::class)
    class LiveNodeShadow : ShadowAccessibilityNodeInfo() {
        var inputFocus: (() -> AccessibilityNodeInfo)? = null
        var onRefresh: (() -> Boolean)? = null

        @Implementation
        fun findFocus(kind: Int): AccessibilityNodeInfo? =
            if (kind == AccessibilityNodeInfo.FOCUS_INPUT) inputFocus?.invoke() else null

        @Implementation
        override fun refresh(): Boolean = onRefresh?.invoke() ?: true
    }

    private val app get() = RuntimeEnvironment.getApplication()
    private lateinit var editorHost: ActivityController<Activity>
    private lateinit var editors: LinearLayout
    private lateinit var controller: ServiceController<WhisperAccessibilityService>
    private lateinit var service: WhisperAccessibilityService
    private val listener get() = service.runtimeListener
    private val main get() = shadowOf(Looper.getMainLooper())
    private val writes = mutableListOf<String>()
    private val caretMoves = mutableListOf<Int>()
    private var refreshSucceeds = true
    private var stickWrites = true
    private var syncReadsFromField = true

    @Before fun setUp() {
        ShadowToast.reset()
        RobolectricNativeSqliteWarmup.ensureLoaded()
        editorHost = Robolectric.buildActivity(Activity::class.java).setup()
        editors = LinearLayout(editorHost.get()).apply { orientation = LinearLayout.VERTICAL }
        editorHost.get().setContentView(editors)
        app.getSharedPreferences("ramblr", Context.MODE_PRIVATE).edit()
            .clear()
            .putBoolean("streaming_preview_enabled", true)
            .putBoolean("dictation_history_enabled", true)
            .commit()
        controller = Robolectric.buildService(WhisperAccessibilityService::class.java).create()
        service = controller.get()
        WhisperAccessibilityService::class.java.getDeclaredMethod("showOverlay")
            .apply { isAccessible = true }.invoke(service)
        ClipboardUtil.copy(app, PRIOR_CLIP)
        main.idle()
    }

    @After fun tearDown() {
        try {
            controller.destroy()
        } finally {
            editorHost.close()
        }
    }

    @Test fun `throttled or unchanged partial after Send consumes dictation without rewriting or overwriting clipboard`() {
        val field = editor("")
        showFocus(field)
        listener.onRecordingStartRequested()

        service.maybeInjectPartial("hello", requireRecording = false)
        assertEquals("Hello", field.text.toString())

        // Delayed caret nudge observes "Hello" landing (observedLanded = true).
        main.idleFor(Duration.ofMillis(160))
        assertEquals(listOf(5), caretMoves)

        // User taps Send: field empties.
        field.setText("")
        writes.clear()

        // Same text (would normally be dropped by shouldInjectPartial before refresh!).
        service.maybeInjectPartial("hello", requireRecording = false)
        main.idle()

        assertTrue("Consumed dictation must not write back", writes.isEmpty())
        assertEquals("", field.text.toString())
        assertTrue(serviceField("streamingFieldConsumed") as Boolean)
        assertEquals(service.getString(R.string.dictation_stopped_text_cleared), noticeText())

        // Late partial and final delivery both write nothing and leave clipboard untouched.
        service.maybeInjectPartial("hello world", requireRecording = false)
        listener.deliverText("Hello world.", rawText = null, paidFallbackGroup = null, cleanupError = null, feedbackDurationMs = 2_000)

        assertTrue("No late partial or final write allowed", writes.isEmpty())
        assertEquals("", field.text.toString())
        assertEquals(PRIOR_CLIP, clipboardText())
        assertTrue(awaitHistoryContains("Hello world."))
    }

    @Test fun `caret nudge after Send consumes dictation immediately without a new partial`() {
        val field = editor("")
        showFocus(field)
        listener.onRecordingStartRequested()

        service.maybeInjectPartial("hello", requireRecording = false)
        main.idleFor(Duration.ofMillis(160)) // first write observed to land
        field.setText("")
        writes.clear()
        caretMoves.clear()

        // Next partial lands, scheduling a new caret nudge; Send happens before that nudge runs.
        advancePartialThrottle()
        field.setText("Hello")
        service.maybeInjectPartial("hello world", requireRecording = false)
        assertEquals("Hello world", field.text.toString())
        field.setText("")
        writes.clear()
        caretMoves.clear()

        main.idleFor(Duration.ofMillis(160))
        main.idle()

        assertTrue(serviceField("streamingFieldConsumed") as Boolean)
        assertTrue(caretMoves.isEmpty())
        assertTrue(writes.isEmpty())
        assertEquals(service.getString(R.string.dictation_stopped_text_cleared), noticeText())
    }

    @Test fun `finalization right after Send with no new partial writes nothing and keeps history`() {
        val field = editor("")
        showFocus(field)
        listener.onRecordingStartRequested()

        service.maybeInjectPartial("hello", requireRecording = false)
        main.idleFor(Duration.ofMillis(160)) // observedLanded = true
        field.setText("")
        writes.clear()

        listener.onEnterTranscribingUi()
        listener.deliverText("Hello there.", rawText = null, paidFallbackGroup = null, cleanupError = null, feedbackDurationMs = 2_000)
        main.idle()

        assertTrue(writes.isEmpty())
        assertEquals("", field.text.toString())
        assertEquals(PRIOR_CLIP, clipboardText())
        assertTrue(serviceField("streamingFieldConsumed") as Boolean)
        assertEquals(service.getString(R.string.dictation_stopped_text_cleared), noticeText())
        assertTrue(awaitHistoryContains("Hello there."))
    }

    @Test fun `first write that never stuck does not falsely consume dictation`() {
        val field = editor("")
        showFocus(field)
        listener.onRecordingStartRequested()

        stickWrites = false
        service.maybeInjectPartial("hello", requireRecording = false)
        assertEquals("", field.text.toString())

        // Still empty on next partial because ACTION_SET_TEXT was not kept.
        advancePartialThrottle()
        stickWrites = true
        service.maybeInjectPartial("hello world", requireRecording = false)

        assertFalse(serviceField("streamingFieldConsumed") as Boolean)
        assertEquals("Hello world", field.text.toString())
    }

    @Test fun `refresh failure ends the streaming session without a later partial opening a new one`() {
        val field = editor("")
        showFocus(field)
        listener.onRecordingStartRequested()

        service.maybeInjectPartial("hello", requireRecording = false)
        assertEquals("Hello", field.text.toString())

        // Simulate app recreating the editor on Send: old node fails refresh, new focused box is empty.
        refreshSucceeds = false
        val recreated = editor("")
        showFocus(recreated)
        writes.clear()

        advancePartialThrottle()
        service.maybeInjectPartial("hello again", requireRecording = false)
        assertNull(serviceField("streamingSession"))
        assertTrue(serviceField("streamingSessionClosedForRecording") as Boolean)

        // A subsequent partial in the same recording must NOT start a fresh session and re-insert.
        refreshSucceeds = true
        service.maybeInjectPartial("hello again everyone", requireRecording = false)
        assertTrue(writes.isEmpty())
        assertEquals("", recreated.text.toString())

        // Next dictation starts fresh.
        listener.onRecordingStartRequested()
        assertFalse(serviceField("streamingSessionClosedForRecording") as Boolean)
        service.maybeInjectPartial("fresh start", requireRecording = false)
        assertEquals("Fresh start", recreated.text.toString())
    }

    @Test fun `focus moving away while old field keeps preview text is not treated as cleared`() {
        val firstField = editor("")
        val secondField = editor("")
        showFocus(firstField)
        listener.onRecordingStartRequested()

        service.maybeInjectPartial("hello", requireRecording = false)
        main.idleFor(Duration.ofMillis(160))
        assertEquals("Hello", firstField.text.toString())

        // User stops while firstField is focused, then moves focus to another empty box before delivery.
        listener.onEnterTranscribingUi()
        showFocus(secondField)
        assertFalse(serviceField("streamingFieldConsumed") as Boolean)

        // Focus-move path still delivers to background (clipboard) and reverts firstField.
        syncReadsFromField = true
        listener.deliverText("Hello world.", rawText = null, paidFallbackGroup = null, cleanupError = null, feedbackDurationMs = 2_000)

        assertFalse(serviceField("streamingFieldConsumed") as Boolean)
        assertEquals("", firstField.text.toString())
        assertEquals("", secondField.text.toString())
        assertEquals("Hello world.", clipboardText())
    }

    @Test fun `history off skips saving consumed transcript`() {
        app.getSharedPreferences("ramblr", Context.MODE_PRIVATE).edit()
            .putBoolean("dictation_history_enabled", false)
            .commit()
        val store = DictationHistoryStore.forContext(app)
        store.clear()

        val field = editor("")
        showFocus(field)
        listener.onRecordingStartRequested()
        service.maybeInjectPartial("hello", requireRecording = false)
        main.idleFor(Duration.ofMillis(160))
        field.setText("")

        listener.onEnterTranscribingUi()
        listener.deliverText("Secret sent text.", rawText = null, paidFallbackGroup = null, cleanupError = null, feedbackDurationMs = 2_000)
        main.idle()

        assertTrue(serviceField("streamingFieldConsumed") as Boolean)
        assertEquals(PRIOR_CLIP, clipboardText())
        assertTrue(store.all().none { it.rawText == "Secret sent text." })
    }

    private fun advancePartialThrottle() {
        val session = serviceField("streamingSession") ?: return
        val field = session.javaClass.getDeclaredField("lastInjectedAtMs").apply { isAccessible = true }
        field.setLong(session, field.getLong(session) - 500L)
    }

    private fun editor(initial: String): EditText = EditText(editors.context).apply {
        id = android.R.id.edit
        inputType = InputType.TYPE_CLASS_TEXT
        editors.addView(this)
        setText(initial)
        setSelection(initial.length)
    }

    private fun showFocus(field: EditText) {
        if (!field.isFocused) field.requestFocus()
        val root = AccessibilityNodeInfo.obtain().apply {
            packageName = app.packageName
            className = "android.widget.LinearLayout"
        }
        Shadow.extract<LiveNodeShadow>(root).inputFocus = { snapshot(field) }
        Shadow.extract<ShadowAccessibilityService>(service).setRootInActiveWindow(root)
    }

    private fun snapshot(field: EditText): AccessibilityNodeInfo =
        AccessibilityNodeInfo.obtain(field).apply {
            packageName = app.packageName
            className = "android.widget.EditText"
            viewIdResourceName = "android:id/edit"
            inputType = field.inputType
            isFocused = field.isFocused
            isEditable = true
            isEnabled = true
            isVisibleToUser = true
            text = field.text.toString()
            setTextSelection(field.selectionStart, field.selectionEnd)
            val node = this
            val shadow = Shadow.extract<LiveNodeShadow>(node)
            shadow.onRefresh = {
                if (!refreshSucceeds) {
                    false
                } else {
                    if (syncReadsFromField) {
                        node.text = field.text.toString()
                        node.setTextSelection(field.selectionStart, field.selectionEnd)
                        node.isFocused = field.isFocused
                    }
                    true
                }
            }
            shadow.setOnPerformActionListener { action, args ->
                when (action) {
                    AccessibilityNodeInfo.ACTION_SET_TEXT -> {
                        val value = args?.getCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE)?.toString().orEmpty()
                        writes += value
                        if (stickWrites) {
                            field.setText(value)
                            field.setSelection(value.length)
                            node.text = value
                            node.setTextSelection(value.length, value.length)
                        }
                        true
                    }
                    AccessibilityNodeInfo.ACTION_SET_SELECTION -> {
                        caretMoves += args?.getInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, -1) ?: -1
                        true
                    }
                    else -> false
                }
            }
        }

    private fun noticeText(): String? {
        val bubble = serviceField("feedbackView") as? TextView
        return bubble?.takeIf { it.alpha > 0f }?.text?.toString() ?: ShadowToast.getTextOfLatestToast()
    }

    private fun clipboardText(): String? =
        app.getSystemService(ClipboardManager::class.java).primaryClip?.getItemAt(0)?.text?.toString()

    private fun awaitHistoryContains(expected: String): Boolean {
        val store = DictationHistoryStore.forContext(app)
        val deadline = System.currentTimeMillis() + 3_000L
        while (System.currentTimeMillis() < deadline) {
            if (store.all().any { it.rawText == expected || it.cleanedText == expected }) return true
            Thread.sleep(25)
        }
        return false
    }

    private fun serviceField(name: String): Any? =
        WhisperAccessibilityService::class.java.getDeclaredField(name).apply { isAccessible = true }.get(service)

    private companion object {
        const val PRIOR_CLIP = "prior clipboard content"
    }
}
