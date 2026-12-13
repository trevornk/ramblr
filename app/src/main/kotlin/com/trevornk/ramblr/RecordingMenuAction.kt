package com.trevornk.ramblr

/** The three choices on the recording-in-progress menu (#415). */
enum class RecordingMenuAction { DISCARD, CONTINUE_RECORDING, STOP_AND_TRANSCRIBE }

/** What the host must do for a [RecordingMenuAction]; the menu itself always closes. */
enum class RecordingMenuEffect { DISCARD, STOP_AND_TRANSCRIBE, NONE }

/**
 * Pure decision (#415): a menu choice only takes effect when the recording it was opened for is
 * still the one in progress. [boundRecordingId] is captured when the menu opens;
 * [currentRecordingId] is [DictationRuntime.currentRecordingId] now (null unless RECORDING). A
 * recording that auto-stopped, was ended elsewhere, or was replaced by a later one makes every
 * choice a no-op, so a menu can never act on a different recording. Continue never has an effect.
 */
fun recordingMenuEffectFor(
    action: RecordingMenuAction,
    state: RecordingStateMachine.State,
    boundRecordingId: Long,
    currentRecordingId: Long?,
): RecordingMenuEffect {
    if (action == RecordingMenuAction.CONTINUE_RECORDING) return RecordingMenuEffect.NONE
    if (state != RecordingStateMachine.State.RECORDING) return RecordingMenuEffect.NONE
    if (currentRecordingId == null || currentRecordingId != boundRecordingId) return RecordingMenuEffect.NONE
    return when (action) {
        RecordingMenuAction.DISCARD -> RecordingMenuEffect.DISCARD
        RecordingMenuAction.STOP_AND_TRANSCRIBE -> RecordingMenuEffect.STOP_AND_TRANSCRIBE
        RecordingMenuAction.CONTINUE_RECORDING -> RecordingMenuEffect.NONE
    }
}
