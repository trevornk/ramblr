package com.trevornk.ramblr

import android.app.Application
import android.content.Context
import android.graphics.drawable.GradientDrawable
import android.os.Looper
import android.widget.ImageView
import java.time.Duration
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** #414: the floating icon's terminal-failure state: shown, accessible, auto-clearing, cancellable. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class OverlayFailureStateTest {
    private lateinit var app: Application

    @Before fun setUp() {
        app = RuntimeEnvironment.getApplication()
        app.getSharedPreferences("ramblr", Context.MODE_PRIVATE).edit().clear().apply()
    }

    @After fun tearDown() { app.getSharedPreferences("ramblr", Context.MODE_PRIVATE).edit().clear().apply() }

    private fun build(): WhisperAccessibilityService {
        val s = Robolectric.buildService(WhisperAccessibilityService::class.java, null).create().get()
        WhisperAccessibilityService::class.java.getDeclaredMethod("showOverlay").apply { isAccessible = true }.invoke(s)
        idle()
        return s
    }

    private fun listenerOf(s: WhisperAccessibilityService) =
        WhisperAccessibilityService::class.java.getDeclaredField("runtimeListener")
            .apply { isAccessible = true }.get(s) as RuntimeListener

    private fun buttonOf(s: WhisperAccessibilityService) =
        WhisperAccessibilityService::class.java.getDeclaredField("button")
            .apply { isAccessible = true }.get(s) as ImageView

    private fun idle() = shadowOf(Looper.getMainLooper()).idle()
    private fun fill(b: ImageView) = (b.background as GradientDrawable).color!!.defaultColor

    @Test fun `failure shows a red button with a glyph and a description, then returns to idle`() {
        val s = build(); val l = listenerOf(s); val b = buttonOf(s)
        val idleDesc = b.contentDescription
        val idleFill = fill(b)

        l.onIdleUi(); l.onDictationFailed(DictationFailure(FailureReason.QUOTA_EXHAUSTED, saved = true)); idle()
        assertNotNull(s.failureUi)
        assertEquals(0xFFB3261E.toInt(), fill(b))
        assertNotNull("non-color cue: a '!' glyph replaces the mic", b.drawable)
        assertTrue(b.contentDescription.toString().contains(FailureReason.QUOTA_EXHAUSTED.label))
        assertTrue(b.contentDescription.toString().contains("saved to Audio files"))
        assertFalse(b.contentDescription.toString().contains("not saved"))

        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(WhisperAccessibilityService.FAILURE_UI_MS - 1500)) // the 400 ms shake advances the virtual clock too
        assertNotNull("still showing just before the timeout", s.failureUi)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(2000))
        assertNull(s.failureUi)
        assertEquals(idleFill, fill(b))
        assertEquals(idleDesc, b.contentDescription)
    }

    @Test fun `not-saved failure says so truthfully`() {
        val s = build(); val l = listenerOf(s); val b = buttonOf(s)
        l.onDictationFailed(DictationFailure(FailureReason.OFFLINE, saved = false)); idle()
        assertTrue(b.contentDescription.toString().contains("Recording not saved"))
        assertFalse(b.contentDescription.toString().contains("saved to Audio files"))
    }

    @Test fun `a new recording clears the failure immediately and shows recording`() {
        val s = build(); val l = listenerOf(s); val b = buttonOf(s)
        l.onDictationFailed(DictationFailure(FailureReason.AUTH, saved = true)); idle()
        assertNotNull(s.failureUi)

        l.onRecordingStarted(); idle()
        assertNull(s.failureUi)
        assertEquals(0xDDEF4444.toInt(), fill(b))

        // The old auto-clear timer must not fire against the new recording's look.
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(WhisperAccessibilityService.FAILURE_UI_MS + 500))
        assertEquals(0xDDEF4444.toInt(), fill(b))
    }

    @Test fun `entering transcribing also clears a lingering failure`() {
        val s = build(); val l = listenerOf(s)
        l.onDictationFailed(DictationFailure(FailureReason.TIMEOUT, saved = true)); idle()
        l.onEnterTranscribingUi(); idle()
        assertNull(s.failureUi)
        assertEquals(0xDD6B6B6B.toInt(), fill(buttonOf(s)))
    }
}
