package com.trevornk.ramblr

import android.app.Application
import android.app.KeyguardManager
import android.content.Context
import android.os.Looper
import android.view.View
import android.view.WindowManager
import android.view.accessibility.AccessibilityWindowInfo
import android.widget.TextView
import java.time.Duration
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** #414 follow-up: the failure reason in the overlay bubble, which the keyboard can't cover. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class OverlayFailureBubbleTest {
    private lateinit var app: Application
    private val reason = FinishedDictation.statusFor(true, FailureReason.OFFLINE)

    @Before fun setUp() {
        app = RuntimeEnvironment.getApplication()
        prefs().edit().clear().apply()
        IconHiddenState.setHidden(app, false)
    }

    @After fun tearDown() {
        prefs().edit().clear().apply()
        IconHiddenState.setHidden(app, false)
    }

    private fun prefs() = app.getSharedPreferences("ramblr", Context.MODE_PRIVATE)
    private fun idle() = shadowOf(Looper.getMainLooper()).idle()
    private fun idleFor(ms: Long) = shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(ms))

    private fun build(showOverlay: Boolean = true): WhisperAccessibilityService {
        val s = Robolectric.buildService(WhisperAccessibilityService::class.java, null).create().get()
        if (showOverlay) {
            WhisperAccessibilityService::class.java.getDeclaredMethod("showOverlay").apply { isAccessible = true }.invoke(s)
            idle()
        }
        return s
    }

    private inline fun <reified T> field(s: WhisperAccessibilityService, name: String): T =
        WhisperAccessibilityService::class.java.getDeclaredField(name).apply { isAccessible = true }.get(s) as T

    private fun listenerOf(s: WhisperAccessibilityService) = field<RuntimeListener>(s, "runtimeListener")
    private fun bubble(s: WhisperAccessibilityService) = field<TextView>(s, "feedbackView")

    /** The same two calls, in the same order, as the runtime's terminal reset. */
    private fun fail(s: WhisperAccessibilityService): Boolean {
        listenerOf(s).onIdleUi()
        listenerOf(s).onDictationFailed(DictationFailure(FailureReason.OFFLINE, saved = true))
        return listenerOf(s).showFailureMessage(reason).also { idle() }
    }

    private fun showOtherBubble(s: WhisperAccessibilityService, text: String, durationMs: Long) {
        WhisperAccessibilityService::class.java.declaredMethods.single { it.name == "showFeedback\$default" }
            .apply { isAccessible = true }
            .invoke(null, s, text, durationMs, true, true, null, 0, null)
        idle()
    }

    private fun touchable(s: WhisperAccessibilityService) =
        (bubble(s).layoutParams as WindowManager.LayoutParams).flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE == 0

    @Test fun `the reason shows in a non-touchable bubble for longer than a short toast, then hides`() {
        val s = build()
        assertTrue(fail(s))
        assertEquals(reason, bubble(s).text.toString())
        assertFalse(touchable(s))
        idleFor(4_000)
        assertEquals(1f, bubble(s).alpha)
        idleFor(3_000)
        assertEquals(0f, bubble(s).alpha)
    }

    @Test fun `a new recording clears the reason at once`() {
        val s = build(); fail(s); idleFor(500)
        listenerOf(s).onRecordingStartRequested()
        listenerOf(s).onRecordingStarted()
        idleFor(500)
        assertEquals(0f, bubble(s).alpha)
    }

    @Test fun `the reason is still cleared by a new recording after the red glyph timed out`() {
        val s = build(); fail(s)
        idleFor(WhisperAccessibilityService.FAILURE_UI_MS + 100)
        listenerOf(s).onRecordingStarted()
        idleFor(400)
        assertEquals(0f, bubble(s).alpha)
    }

    @Test fun `neither the failure timer nor a new recording hides a later bubble`() {
        val s = build(); fail(s); idleFor(2_000)
        showOtherBubble(s, "tap to copy again", 20_000)
        idleFor(6_000) // past the failure bubble's own expiry
        assertEquals(1f, bubble(s).alpha)
        listenerOf(s).onRecordingStarted()
        idleFor(400)
        assertEquals("tap to copy again", bubble(s).text.toString())
        assertEquals(1f, bubble(s).alpha)
        assertTrue(touchable(s))
    }

    private fun assertLeftToToast(s: WhisperAccessibilityService) {
        assertFalse(fail(s))
        assertEquals("", bubble(s).text.toString())
    }

    @Test fun `a ring the user hid stays hidden and the toast reports`() {
        val s = build()
        IconHiddenState.setHidden(app, true)
        s.applyOverlayVisibility(); idle()
        assertLeftToToast(s)
        assertEquals(0f, field<View>(s, "overlayView").alpha)
    }

    @Test fun `a keyboard-only ring with no keyboard up is not forced back on screen`() {
        RingVisibilityMode.write(app, RingVisibilityMode.KEYBOARD)
        val s = build()
        val window = AccessibilityWindowInfo()
        shadowOf(window).setType(AccessibilityWindowInfo.TYPE_APPLICATION)
        shadowOf(s).setWindows(listOf(window))
        s.applyOverlayVisibility(); idle()
        assertLeftToToast(s)
        assertEquals(0f, field<View>(s, "overlayView").alpha)
    }

    @Test fun `a locked device gets the toast`() {
        val s = build()
        shadowOf(app.getSystemService(KeyguardManager::class.java)).setKeyguardLocked(true)
        assertLeftToToast(s)
    }

    @Test fun `without an overlay the toast reports`() {
        val s = build(showOverlay = false)
        assertFalse(fail(s))
    }

    // --- neutral "No speech detected" notice: same bubble, never a failure ---

    private fun notice(s: WhisperAccessibilityService): Boolean {
        listenerOf(s).onIdleUi()
        return listenerOf(s).showNoticeMessage("No speech detected").also { idle() }
    }

    @Test fun `the notice shows in the bubble with no failure state`() {
        val s = build()
        assertTrue(notice(s))
        assertEquals("No speech detected", bubble(s).text.toString())
        assertEquals(1f, bubble(s).alpha)
        assertFalse(touchable(s))
        assertEquals(null, s.failureUi)
        idleFor(4_000)
        assertEquals(0f, bubble(s).alpha)
    }

    @Test fun `a new recording clears the notice at once`() {
        val s = build(); notice(s); idleFor(500)
        listenerOf(s).onRecordingStartRequested()
        listenerOf(s).onRecordingStarted()
        idleFor(500)
        assertEquals(0f, bubble(s).alpha)
    }

    @Test fun `a new recording does not hide a later unrelated bubble`() {
        val s = build(); notice(s); idleFor(500)
        showOtherBubble(s, "tap to copy again", 20_000)
        listenerOf(s).onRecordingStarted()
        idleFor(400)
        assertEquals("tap to copy again", bubble(s).text.toString())
        assertEquals(1f, bubble(s).alpha)
    }

    @Test fun `the notice is left to the toast for a hidden ring, a locked device and no overlay`() {
        val hidden = build()
        IconHiddenState.setHidden(app, true)
        hidden.applyOverlayVisibility(); idle()
        assertFalse(notice(hidden))
        assertEquals("", bubble(hidden).text.toString())
        assertEquals(0f, field<View>(hidden, "overlayView").alpha)

        IconHiddenState.setHidden(app, false)
        val locked = build()
        shadowOf(app.getSystemService(KeyguardManager::class.java)).setKeyguardLocked(true)
        assertFalse(notice(locked))
        shadowOf(app.getSystemService(KeyguardManager::class.java)).setKeyguardLocked(false)

        assertFalse(notice(build(showOverlay = false)))
    }

    @Test fun `a peeked ring is slid out for the notice`() {
        val s = build()
        WhisperAccessibilityService::class.java.getDeclaredField("isPeeked").apply { isAccessible = true }.setBoolean(s, true)
        assertTrue(notice(s))
        assertFalse(field<Boolean>(s, "isPeeked"))
    }

    @Test fun `the bubble is a polite live region so TalkBack announces the notice`() {
        val s = build()
        assertTrue(notice(s))
        assertEquals(View.ACCESSIBILITY_LIVE_REGION_POLITE, bubble(s).accessibilityLiveRegion)
    }
}
