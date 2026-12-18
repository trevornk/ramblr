package com.trevornk.ramblr

import java.util.Locale

internal object SelectionVoiceEdit {
    const val MAX_SELECTION_CHARS = 1_000

    fun isEligible(hasResultCaller: Boolean, readOnly: Boolean?, locked: Boolean, length: Int): Boolean =
        hasResultCaller && readOnly == false && !locked && length in 1..MAX_SELECTION_CHARS

    private val command = Regex(
        """(?:please )?(?:shorten (?:this|it)|make (?:this|it) shorter)(?: (?:but |and )?keep (?:both|the) dates)?"""
    )
    private val spacing = Regex("""[\s,]+""")
    private val leadIn = Regex(
        """^(\s*)(?:please note that|i am writing to let you know that)(?= [a-z])""",
        RegexOption.IGNORE_CASE,
    )

    fun supports(instruction: String): Boolean = command.matches(
        instruction.trim().trimEnd('.', '!', '?').lowercase(Locale.ROOT).replace(spacing, " ")
    )

    /** Change only the leading phrase. The entire rest of the selection stays byte-for-byte. */
    fun shorten(selection: String, instruction: String): String? {
        if (!supports(instruction) || selection.length !in 1..MAX_SELECTION_CHARS) return null
        val prefix = leadIn.find(selection) ?: return null
        return prefix.groupValues[1] + "Note that" + selection.substring(prefix.range.last + 1)
    }
}
