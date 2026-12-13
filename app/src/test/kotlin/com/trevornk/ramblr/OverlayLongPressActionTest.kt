package com.trevornk.ramblr

import org.junit.Assert.assertEquals
import org.junit.Test

class OverlayLongPressActionTest {

    @Test fun `transcribing always cancels, regardless of pending injection`() {
        assertEquals(
            OverlayLongPressAction.CANCEL_TRANSCRIPTION,
            overlayLongPressActionFor(RecordingStateMachine.State.TRANSCRIBING, hasPendingInjection = false)
        )
        assertEquals(
            OverlayLongPressAction.CANCEL_TRANSCRIPTION,
            overlayLongPressActionFor(RecordingStateMachine.State.TRANSCRIBING, hasPendingInjection = true)
        )
    }

    @Test fun `idle with a pending injection undoes it`() {
        assertEquals(
            OverlayLongPressAction.UNDO_INJECTION,
            overlayLongPressActionFor(RecordingStateMachine.State.IDLE, hasPendingInjection = true)
        )
    }

    @Test fun `idle with nothing pending opens the style menu`() {
        assertEquals(
            OverlayLongPressAction.SHOW_STYLE_MENU,
            overlayLongPressActionFor(RecordingStateMachine.State.IDLE, hasPendingInjection = false)
        )
    }

    // With the #415 recording-menu setting off, recording gets no long-press action (pre-#415 main).
    @Test fun `recording never gets a long-press action when the recording menu is off`() {
        assertEquals(
            OverlayLongPressAction.NONE,
            overlayLongPressActionFor(RecordingStateMachine.State.RECORDING, hasPendingInjection = false, recordingMenuEnabled = false)
        )
        assertEquals(
            OverlayLongPressAction.NONE,
            overlayLongPressActionFor(RecordingStateMachine.State.RECORDING, hasPendingInjection = true, recordingMenuEnabled = false)
        )
    }

    // #361: the full state x pending-injection x setting matrix. With the setting on (the default)
    // nothing changes from the pre-#361 map; with it off both destructive actions disappear.
    @Test fun `full state by setting matrix`() {
        data class Case(
            val state: RecordingStateMachine.State,
            val pending: Boolean,
            val enabled: Boolean,
            val expected: OverlayLongPressAction,
        )
        val transcribing = RecordingStateMachine.State.TRANSCRIBING
        val idle = RecordingStateMachine.State.IDLE
        val recording = RecordingStateMachine.State.RECORDING
        val cases = listOf(
            Case(transcribing, pending = false, enabled = true, expected = OverlayLongPressAction.CANCEL_TRANSCRIPTION),
            Case(transcribing, pending = true, enabled = true, expected = OverlayLongPressAction.CANCEL_TRANSCRIPTION),
            Case(transcribing, pending = false, enabled = false, expected = OverlayLongPressAction.NONE),
            Case(transcribing, pending = true, enabled = false, expected = OverlayLongPressAction.NONE),
            Case(idle, pending = true, enabled = true, expected = OverlayLongPressAction.UNDO_INJECTION),
            Case(idle, pending = false, enabled = true, expected = OverlayLongPressAction.SHOW_STYLE_MENU),
            Case(idle, pending = true, enabled = false, expected = OverlayLongPressAction.SHOW_STYLE_MENU),
            Case(idle, pending = false, enabled = false, expected = OverlayLongPressAction.SHOW_STYLE_MENU),
            Case(recording, pending = false, enabled = true, expected = OverlayLongPressAction.NONE),
            Case(recording, pending = true, enabled = true, expected = OverlayLongPressAction.NONE),
            Case(recording, pending = false, enabled = false, expected = OverlayLongPressAction.NONE),
            Case(recording, pending = true, enabled = false, expected = OverlayLongPressAction.NONE),
        )
        for (c in cases) {
            assertEquals(
                "state=${c.state} pending=${c.pending} enabled=${c.enabled}",
                c.expected,
                overlayLongPressActionFor(
                    c.state, hasPendingInjection = c.pending, cancelAndUndoEnabled = c.enabled,
                    recordingMenuEnabled = false, // #415: the recording rows below pin the menu-off map
                )
            )
        }
    }

    @Test fun `setting defaults to enabled when omitted`() {
        assertEquals(
            OverlayLongPressAction.CANCEL_TRANSCRIPTION,
            overlayLongPressActionFor(RecordingStateMachine.State.TRANSCRIBING, hasPendingInjection = false)
        )
    }

    // #415: recording menu on (default) -> RECORDING opens it; off -> NONE (pre-#415 main).
    @Test fun `recording menu defaults on for RECORDING`() {
        assertEquals(
            OverlayLongPressAction.SHOW_RECORDING_MENU,
            overlayLongPressActionFor(RecordingStateMachine.State.RECORDING, hasPendingInjection = false),
        )
    }

    @Test fun `recording menu matrix across state, cancelAndUndo and menu setting`() {
        for (state in RecordingStateMachine.State.values()) for (pending in listOf(false, true))
            for (cu in listOf(false, true)) for (menu in listOf(false, true)) {
                val expected = when (state) {
                    RecordingStateMachine.State.RECORDING ->
                        if (menu) OverlayLongPressAction.SHOW_RECORDING_MENU else OverlayLongPressAction.NONE
                    RecordingStateMachine.State.TRANSCRIBING ->
                        if (cu) OverlayLongPressAction.CANCEL_TRANSCRIPTION else OverlayLongPressAction.NONE
                    RecordingStateMachine.State.IDLE ->
                        if (pending && cu) OverlayLongPressAction.UNDO_INJECTION else OverlayLongPressAction.SHOW_STYLE_MENU
                }
                assertEquals(
                    "$state pending=$pending cu=$cu menu=$menu", expected,
                    overlayLongPressActionFor(state, pending, cu, menu),
                )
            }
    }
}
