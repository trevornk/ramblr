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
}
