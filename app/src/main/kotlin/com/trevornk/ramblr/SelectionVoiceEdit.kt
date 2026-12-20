package com.trevornk.ramblr

internal enum class VoiceDelivery {
    REPLACE_IN_HOST,
    CLIPBOARD_ONLY,
    CANCELED,
}

internal object SelectionVoiceEdit {
    const val MAX_SELECTION_CHARS = 1_000

    fun isEligible(hasResultCaller: Boolean, readOnly: Boolean?, locked: Boolean, length: Int): Boolean =
        hasResultCaller && readOnly == false && !locked && length in 1..MAX_SELECTION_CHARS

    fun deliveryFor(readOnly: Boolean, canApply: Boolean): VoiceDelivery = when {
        !canApply -> VoiceDelivery.CANCELED
        readOnly -> VoiceDelivery.CLIPBOARD_ONLY
        else -> VoiceDelivery.REPLACE_IN_HOST
    }
}
