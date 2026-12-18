package com.trevornk.ramblr

import android.app.Activity
import android.content.ClipboardManager
import android.content.Context
import android.os.Looper
import android.text.InputType
import android.view.accessibility.AccessibilityNodeInfo
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.LinearLayout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotSame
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
import java.time.Duration

/** The real overlay delivery listener and retry, with the accessibility tree simulated locally. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], shadows = [AccessibilityNativeDeliveryTest.NodeShadow::class])
class AccessibilityNativeDeliveryTest {
    @Implements(AccessibilityNodeInfo::class)
    class NodeShadow : ShadowAccessibilityNodeInfo() {
        var inputFocus: (() -> AccessibilityNodeInfo)? = null

        @Implementation
        fun findFocus(kind: Int): AccessibilityNodeInfo? =
            if (kind == AccessibilityNodeInfo.FOCUS_INPUT) inputFocus?.invoke() else null
    }

    private val app get() = RuntimeEnvironment.getApplication()
    private lateinit var editorHost: ActivityController<Activity>
    private lateinit var editors: LinearLayout
    private lateinit var controller: ServiceController<WhisperAccessibilityService>
    private lateinit var service: WhisperAccessibilityService
    private val listener get() = service.runtimeListener
    private val main get() = shadowOf(Looper.getMainLooper())
    private val attemptedWrites = mutableListOf<EditText>()

    @Before fun setUp() {
        editorHost = Robolectric.buildActivity(Activity::class.java).setup()
        val activity = editorHost.get()
        editors = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
        }
        activity.setContentView(editors)

        app.getSharedPreferences("ramblr", Context.MODE_PRIVATE).edit()
            .putBoolean("dictation_history_enabled", false).commit()
        controller = Robolectric.buildService(WhisperAccessibilityService::class.java).create()
        service = controller.get()
        WhisperAccessibilityService::class.java.getDeclaredMethod("showOverlay")
            .apply { isAccessible = true }.invoke(service)
        ClipboardUtil.copy(app, PRIOR_CLIP)
    }

    @After fun tearDown() {
        try {
            controller.destroy()
        } finally {
            editorHost.close()
        }
    }

    @Test fun nativeEditTextDeliversBeforeFirstAccessibilityInputCallback() {
        val original = editor()
        showFocus(original)
        assertEquals(0L, inputEpoch())

        listener.onEnterTranscribingUi()
        assertEquals(0L, service.dictationTarget?.inputEpoch)
        listener.deliverText(PAYLOAD, null, null, null, 2_000)

        assertEquals("Direct merge before any input callback", MERGED, original.text.toString())
        assertEquals(listOf(original), attemptedWrites)
        assertEquals(PRIOR_CLIP, clipboardText())
    }

    @Test fun emptyScanRetryMergesIntoTheSameNodeAfterInputRestarts() {
        val original = editor()
        val input = service.onCreateInputMethod()
        input.onStartInput(editorInfo(original), false)
        val capturedEpoch = inputEpoch()
        scheduleRetry(original)

        input.onFinishInput()
        showFocus(original)
        input.onStartInput(editorInfo(original), false)
        assertTrue(inputEpoch() > capturedEpoch)
        runRetry()

        assertEquals("Retry must merge into the original native editor", MERGED, original.text.toString())
        assertEquals(listOf(original), attemptedWrites)
        assertEquals(PRIOR_CLIP, clipboardText())
    }

    @Test fun emptyScanRetryRejectsSamePackageSiblingEvenWhenInputEpochIsUnchanged() {
        val original = editor()
        val sibling = editor()
        service.onCreateInputMethod().onStartInput(editorInfo(original), false)
        val capturedEpoch = inputEpoch()
        scheduleRetry(original)

        assertEquals(original.id, sibling.id)
        val originalNode = snapshot(original)
        val siblingNode = snapshot(sibling)
        try {
            assertNotEquals("Same view ID must not stand in for exact node identity", originalNode, siblingNode)
        } finally {
            originalNode.recycle()
            siblingNode.recycle()
        }
        showFocus(sibling)
        assertEquals(capturedEpoch, inputEpoch())
        runRetry()

        assertEquals(BEFORE, original.text.toString())
        assertEquals(BEFORE, sibling.text.toString())
        assertTrue("Retry attempted a write after focus moved", attemptedWrites.isEmpty())
    }

    @Test fun emptyScanRetryRejectsAnEditorThatBecomesPasswordProtected() {
        val original = editor()
        val input = service.onCreateInputMethod()
        input.onStartInput(editorInfo(original), false)
        scheduleRetry(original)

        input.onFinishInput()
        original.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        showFocus(original)
        input.onStartInput(editorInfo(original), false)
        runRetry()

        assertEquals(BEFORE, original.text.toString())
        assertTrue("Retry attempted a write into the protected editor", attemptedWrites.isEmpty())
        assertEquals(PRIOR_CLIP, clipboardText())
    }

    private fun scheduleRetry(original: EditText) {
        showFocus(original)
        listener.onEnterTranscribingUi()
        val captured = checkNotNull(service.dictationTarget?.node)
        val sameNode = snapshot(original)
        try {
            assertNotSame(captured, sameNode)
            assertEquals(captured, sameNode)
        } finally {
            sameNode.recycle()
        }
        showFocus(null)
        listener.deliverText(PAYLOAD, null, null, null, 2_000)
        assertTrue("No empty-scan retry was scheduled", serviceField("pendingInjectionRetry") is Runnable)
        assertTrue(attemptedWrites.isEmpty())
        listener.onIdleUi()
        assertNull("The host must dispose of its captured target before retry", service.dictationTarget)
    }

    private fun runRetry() {
        main.idleFor(Duration.ofMillis(200))
        assertNull("The scheduled retry did not run", serviceField("pendingInjectionRetry"))
    }

    private fun showFocus(field: EditText?) {
        // An empty scan hides the editor from accessibility while retaining its selection.
        if (field != null && !field.isFocused) {
            val start = field.selectionStart
            val end = field.selectionEnd
            check(field.requestFocus())
            if (start >= 0 && end >= 0) field.setSelection(start, end)
        }
        val root = AccessibilityNodeInfo.obtain().apply {
            packageName = app.packageName
            className = "android.widget.LinearLayout"
        }
        Shadow.extract<NodeShadow>(root).inputFocus = field?.let { { snapshot(it) } }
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
            Shadow.extract<NodeShadow>(node).setOnPerformActionListener { action, args ->
                if (action == AccessibilityNodeInfo.ACTION_SET_TEXT || action == AccessibilityNodeInfo.ACTION_PASTE) {
                    attemptedWrites += field
                }
                val accepted = field.performAccessibilityAction(action, args)
                if (accepted) {
                    node.text = field.text.toString()
                    node.setTextSelection(field.selectionStart, field.selectionEnd)
                }
                accepted
            }
        }

    private fun editor(): EditText = EditText(editors.context).apply {
        id = android.R.id.edit
        inputType = InputType.TYPE_CLASS_TEXT
        editors.addView(this)
        check(isAttachedToWindow)
        setText(BEFORE)
        setSelection(7, 13)
    }

    private fun editorInfo(editor: EditText) = EditorInfo().apply {
        packageName = app.packageName
        fieldId = editor.id
        inputType = editor.inputType
    }

    private fun clipboardText(): String? =
        app.getSystemService(ClipboardManager::class.java).primaryClip?.getItemAt(0)?.text?.toString()

    private fun inputEpoch(): Long = serviceField("inputEpoch") as Long

    private fun serviceField(name: String): Any? =
        WhisperAccessibilityService::class.java.getDeclaredField(name).apply { isAccessible = true }.get(service)

    private companion object {
        const val PRIOR_CLIP = "prior fixture clip"
        const val BEFORE = "prefix remove suffix"
        const val PAYLOAD = "dictated text"
        const val MERGED = "prefix dictated text suffix"
    }
}
