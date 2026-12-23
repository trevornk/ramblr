package com.trevornk.ramblr

/** The choices on the recording-in-progress menu (#415, pause/resume #474). */
enum class RecordingMenuAction { DISCARD, CONTINUE_RECORDING, PAUSE, RESUME, STOP_AND_TRANSCRIBE }

/** What the host must do for a [RecordingMenuAction]; the menu itself always closes. */
enum class RecordingMenuEffect { DISCARD, PAUSE, RESUME, STOP_AND_TRANSCRIBE, NONE }

/** The rows to show, top to bottom. Pause is left out where the recording can't be paused. */
fun recordingMenuActionsFor(paused: Boolean, canPause: Boolean): List<RecordingMenuAction> = listOfNotNull(
    if (paused) RecordingMenuAction.RESUME else RecordingMenuAction.CONTINUE_RECORDING,
    RecordingMenuAction.PAUSE.takeIf { canPause && !paused },
    RecordingMenuAction.STOP_AND_TRANSCRIBE,
    RecordingMenuAction.DISCARD,
)

/**
 * Pure decision (#415): a menu choice only takes effect when the recording it was opened for is
 * still the one in progress. [boundRecordingId] is captured when the menu opens;
 * [currentRecordingId] is [DictationRuntime.currentRecordingId] now (null unless RECORDING, which
 * includes paused). A recording that auto-stopped, was ended elsewhere, or was replaced by a later
 * one makes every choice a no-op, so a menu can never act on a different recording. Pause only acts
 * on a live recording and Resume only on a paused one. Continue never has an effect.
 */
fun recordingMenuEffectFor(
    action: RecordingMenuAction,
    state: RecordingStateMachine.State,
    boundRecordingId: Long,
    currentRecordingId: Long?,
    paused: Boolean = false,
): RecordingMenuEffect {
    if (action == RecordingMenuAction.CONTINUE_RECORDING) return RecordingMenuEffect.NONE
    if (state != RecordingStateMachine.State.RECORDING) return RecordingMenuEffect.NONE
    if (currentRecordingId == null || currentRecordingId != boundRecordingId) return RecordingMenuEffect.NONE
    return when (action) {
        RecordingMenuAction.DISCARD -> RecordingMenuEffect.DISCARD
        RecordingMenuAction.STOP_AND_TRANSCRIBE -> RecordingMenuEffect.STOP_AND_TRANSCRIBE
        RecordingMenuAction.PAUSE -> if (paused) RecordingMenuEffect.NONE else RecordingMenuEffect.PAUSE
        RecordingMenuAction.RESUME -> if (paused) RecordingMenuEffect.RESUME else RecordingMenuEffect.NONE
        RecordingMenuAction.CONTINUE_RECORDING -> RecordingMenuEffect.NONE
    }
}

/** What a tap on the floating icon does (#474). */
enum class RingTapAction { TOGGLE, RESUME, IGNORE }

/** A paused icon resumes. The second half of a double tap that just resumed is ignored, so it
 *  can't stop the recording it restarted. */
fun ringTapActionFor(paused: Boolean, msSinceResumeTap: Long, doubleTapTimeoutMs: Long): RingTapAction = when {
    paused -> RingTapAction.RESUME
    msSinceResumeTap < doubleTapTimeoutMs -> RingTapAction.IGNORE
    else -> RingTapAction.TOGGLE
}
