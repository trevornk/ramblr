package com.trevornk.ramblr

import org.junit.Assert.assertEquals
import org.junit.Test

/** #415: the recording menu's pure decision -- an action only acts on the recording it was opened for. */
class RecordingMenuActionTest {
    private val rec = RecordingStateMachine.State.RECORDING

    @Test fun `discard and stop act when RECORDING and the identity matches`() {
        assertEquals(RecordingMenuEffect.DISCARD, recordingMenuEffectFor(RecordingMenuAction.DISCARD, rec, 7L, 7L))
        assertEquals(
            RecordingMenuEffect.STOP_AND_TRANSCRIBE,
            recordingMenuEffectFor(RecordingMenuAction.STOP_AND_TRANSCRIBE, rec, 7L, 7L),
        )
    }

    @Test fun `a later recording's identity makes discard and stop no-ops`() {
        for (a in listOf(RecordingMenuAction.DISCARD, RecordingMenuAction.STOP_AND_TRANSCRIBE))
            assertEquals(RecordingMenuEffect.NONE, recordingMenuEffectFor(a, rec, 7L, 8L))
    }

    @Test fun `no current recording id makes every action a no-op`() {
        for (a in RecordingMenuAction.values())
            assertEquals(RecordingMenuEffect.NONE, recordingMenuEffectFor(a, rec, 7L, null))
    }

    @Test fun `non-RECORDING states make every action a no-op even with a matching identity`() {
        for (s in RecordingStateMachine.State.values()) if (s != rec) for (a in RecordingMenuAction.values())
            assertEquals("$s $a", RecordingMenuEffect.NONE, recordingMenuEffectFor(a, s, 7L, 7L))
    }

    @Test fun `continue never has an effect`() {
        assertEquals(
            RecordingMenuEffect.NONE,
            recordingMenuEffectFor(RecordingMenuAction.CONTINUE_RECORDING, rec, 7L, 7L),
        )
    }

    // ---- pause / resume (#474) ----

    @Test fun `pause acts only on a live recording and resume only on a paused one`() {
        val pause = RecordingMenuAction.PAUSE
        val resume = RecordingMenuAction.RESUME
        assertEquals(RecordingMenuEffect.PAUSE, recordingMenuEffectFor(pause, rec, 7L, 7L, paused = false))
        assertEquals(RecordingMenuEffect.NONE, recordingMenuEffectFor(pause, rec, 7L, 7L, paused = true))
        assertEquals(RecordingMenuEffect.RESUME, recordingMenuEffectFor(resume, rec, 7L, 7L, paused = true))
        assertEquals(RecordingMenuEffect.NONE, recordingMenuEffectFor(resume, rec, 7L, 7L, paused = false))
        for (a in listOf(pause, resume)) for (p in listOf(true, false))
            assertEquals(RecordingMenuEffect.NONE, recordingMenuEffectFor(a, rec, 7L, 8L, paused = p))
    }

    @Test fun `stop and discard act while paused`() {
        for ((a, e) in listOf(
            RecordingMenuAction.STOP_AND_TRANSCRIBE to RecordingMenuEffect.STOP_AND_TRANSCRIBE,
            RecordingMenuAction.DISCARD to RecordingMenuEffect.DISCARD,
        )) assertEquals(e, recordingMenuEffectFor(a, rec, 7L, 7L, paused = true))
    }

    @Test fun `rows offer pause only where supported and resume when paused`() {
        val live = RecordingMenuAction.CONTINUE_RECORDING
        val stop = RecordingMenuAction.STOP_AND_TRANSCRIBE
        val discard = RecordingMenuAction.DISCARD
        assertEquals(listOf(live, RecordingMenuAction.PAUSE, stop, discard), recordingMenuActionsFor(false, true))
        assertEquals(listOf(live, stop, discard), recordingMenuActionsFor(false, false))
        assertEquals(listOf(RecordingMenuAction.RESUME, stop, discard), recordingMenuActionsFor(true, false))
    }

    @Test fun `a paused icon resumes and the rest of that double tap is ignored`() {
        assertEquals(RingTapAction.RESUME, ringTapActionFor(true, Long.MAX_VALUE, 300))
        assertEquals(RingTapAction.IGNORE, ringTapActionFor(false, 100, 300))
        assertEquals(RingTapAction.TOGGLE, ringTapActionFor(false, 300, 300))
        assertEquals(RingTapAction.TOGGLE, ringTapActionFor(false, Long.MAX_VALUE, 300))
    }
}
