package com.trevornk.ramblr

/**
 * Joins per-segment transcription results (#132) back into one dictation string.
 *
 * Kept separate from [SpeechSegmenter] so the text-assembly rules are unit-testable on their own:
 * a segmented decode produces one result per speech segment, and silence-only segments or a
 * model that returns nothing for a segment must not introduce stray whitespace into the text the
 * user gets injected.
 */
object SegmentedTranscript {
    /**
     * Joins [segments] with single spaces, dropping blank/whitespace-only results and the period a
     * mid-sentence pause leaves behind ("to return." + "the French press").
     */
    fun join(segments: List<String>): String {
        val parts = segments.map { it.trim() }.filter { it.isNotEmpty() }
        return parts.mapIndexed { i, part ->
            if (i < parts.lastIndex && isPausePeriod(part, parts[i + 1])) part.dropLast(1) else part
        }.joinToString(" ")
    }

    /**
     * The model closes every segment like a finished sentence, so a period before a lowercase word
     * marks a pause, not a sentence end. An ellipsis, a period belonging to a number or an
     * abbreviation, and a next word with a capital inside it ("iPhone") are left alone.
     */
    private fun isPausePeriod(segment: String, next: String): Boolean {
        if (!segment.endsWith('.') || segment.endsWith("..")) return false
        val lastWord = segment.split(WHITESPACE).last()
        if (lastWord.dropLast(1).lastOrNull()?.isDigit() == true) return false
        if (ShortUtterancePunctuation.isAbbreviation(lastWord)) return false
        val nextWord = next.split(WHITESPACE, limit = 2).first()
        return nextWord.first().isLowerCase() && nextWord.none { it.isUpperCase() }
    }

    private val WHITESPACE = Regex("\\s+")
}
