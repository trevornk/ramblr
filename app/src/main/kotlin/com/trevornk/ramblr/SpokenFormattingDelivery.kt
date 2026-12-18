package com.trevornk.ramblr

/** Formatting for interactive dictation, after the provider waterfall has accepted its output. */
internal object SpokenFormattingDelivery {
    private val spokenQuote = Regex("""\b(?:quote|unquote|end quote|close quote)\b""", RegexOption.IGNORE_CASE)

    fun apply(
        raw: String,
        result: PostProcessor.Result,
        style: CleanupStyleIntent,
        spokenLanguage: String?,
        autoSelected: Boolean,
        requestedTranslation: String?,
    ): SpokenFormatting.Result? {
        val accepted = result.text?.takeIf { it.isNotBlank() } ?: return null
        val processing = result.processing ?: return null
        if (requestedTranslation != null || result.error != null || result.partial != null ||
            result.explicitTerminalPeriod || processing.partial != null || processing.stepGroup == null ||
            processing.profile == CleanupProcessingProfile.VERBATIM_BYPASS ||
            (style != CleanupStyleIntent.NATURAL && style != CleanupStyleIntent.STRUCTURED) ||
            spokenQuote.containsMatchIn(raw) || spokenQuote.containsMatchIn(accepted)
        ) return null

        return when {
            spokenLanguage == "en" -> SpokenFormatting.apply(raw, accepted)
                ?: SpokenFormattingNatural.apply(raw, accepted, auto = false)
            spokenLanguage == null && autoSelected -> SpokenFormattingNatural.apply(raw, accepted, auto = true)
            else -> null
        }
    }
}
