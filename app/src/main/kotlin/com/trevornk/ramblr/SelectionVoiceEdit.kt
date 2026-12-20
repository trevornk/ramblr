package com.trevornk.ramblr

internal object SelectionVoiceEdit {
    const val MAX_SELECTION_CHARS = 1_000

    fun isEligible(hasResultCaller: Boolean, readOnly: Boolean?, locked: Boolean, length: Int): Boolean =
        hasResultCaller && readOnly == false && !locked && length in 1..MAX_SELECTION_CHARS
}
