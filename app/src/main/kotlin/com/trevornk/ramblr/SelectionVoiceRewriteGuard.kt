package com.trevornk.ramblr

import java.util.Locale

enum class SelectionVoiceRewriteViolation {
    EMPTY,
    UNCHANGED,
    META_REPLY,
    EXPANSION_RUNAWAY,
    INVENTED_NUMBER,
    DROPPED_NUMBER,
    NEGATION_CHANGED,
}

enum class SelectionVoiceRewriteWarning {
    DROPPED_NUMBER,
    NAME_DROPPED,
}

sealed class SelectionVoiceRewriteVerdict {
    data class Ok(val warnings: Set<SelectionVoiceRewriteWarning> = emptySet()) : SelectionVoiceRewriteVerdict()
    data class Rejected(val violation: SelectionVoiceRewriteViolation) : SelectionVoiceRewriteVerdict()
}

/**
 * Rewrite-aware deterministic guard for cloud selection voice edits (#429).
 *
 * Unlike [CloudCleanupFidelityGuard], which enforces verbatim-dictation length and insertion bounds
 * (and would wrongly reject legitimate shortening or rephrasing), this guard allows free-form
 * rewrites while catching silent damage: empty/no-op replies, assistant chatter, runaway expansion,
 * invented or unexpectedly dropped numbers/dates, and unintended negation flips.
 *
 * Pure Kotlin, no Android dependency. Never logs or returns user or model text.
 */
object SelectionVoiceRewriteGuard {

    private val META_PREFIXES = listOf(
        "i'm sorry", "i am sorry", "i apologize",
        "i can't", "i cannot", "i'm unable", "i am unable",
        "as an ai", "here is", "here's",
        "sure", "certainly", "of course",
        "please provide", "please paste", "could you provide", "could you please provide",
    )

    private val META_CONTRACTIONS = listOf(
        Regex("\\bi am sorry\\b") to "i'm sorry",
        Regex("\\bi can ?not\\b") to "i can't",
        Regex("\\bi am unable\\b") to "i'm unable",
        Regex("\\bhere is\\b") to "here's",
    )

    // Digit groups with embedded separators (2027-01-12, 3/4, 1,000.50, 10:30); ordinals like
    // "3rd" naturally tokenize to "3" because letters terminate the digit group.
    private val DIGIT_GROUP = Regex("\\d+(?:[-/:,.]\\d+)*")

    private val UNAMBIGUOUS_MONTH_OR_WEEKDAY = Regex(
        "\\b(?:january|february|march|april|june|july|august|september|october|november|december|" +
            "monday|tuesday|wednesday|thursday|friday|saturday|sunday)\\b",
        RegexOption.IGNORE_CASE,
    )

    // "May" can be a modal verb ("you may confirm") as well as a month ("May 12", "in may").
    // Treat capitalized "May" (unless clearly modal "May I/we/you") or date-contextual "may" as
    // a month token to avoid false rejections when shortening sentences containing modal "may".
    private val MONTH_MAY_CONTEXT = Regex(
        "\\b(?:in|on|by|until|before|after|during|next|last|this|of|for|from|through|thru|to)\\s+may\\b|" +
            "\\bmay\\s+(?:\\d+|first|second|third|fourth|fifth)\\b",
        RegexOption.IGNORE_CASE,
    )
    private val CAPITALIZED_MAY = Regex("\\bMay\\b(?!\\s+(?:I|we|you|he|she|they|it|there)\\b)")

    private val MONTH_AND_WEEKDAY_WORDS = setOf(
        "january", "february", "march", "april", "may", "june",
        "july", "august", "september", "october", "november", "december",
        "monday", "tuesday", "wednesday", "thursday", "friday", "saturday", "sunday",
    )

    private val REMOVAL_WORD = Regex(
        "\\b(?:remov(?:e|es|ed|ing)|delet(?:e|es|ed|ing)|drop(?:s|ped|ping)?|cut(?:s|ting)?|" +
            "omit(?:s|ted|ting)?|without|tak(?:e|es|ing)\\s+out|leav(?:e|es|ing)\\s+out|get(?:s|ting)?\\s+rid)\\b",
        RegexOption.IGNORE_CASE,
    )

    private val NEGATION_INSTRUCTION = Regex(
        "\\b(?:opposite|negat(?:e|ive|ion)|reverse|not|don['\u2019]?t|can['\u2019]?t|cannot|won['\u2019]?t|never|no longer)\\b",
        RegexOption.IGNORE_CASE,
    )

    private val ENTITY_WORD = Regex("[\\p{L}\\p{N}]+(?:['.\\-][\\p{L}\\p{N}]+)*")
    private val SENTENCE_SPLIT = Regex("(?<=[.!?])\\s+|\\n+")
    private val FIRST_PERSON = setOf("i", "im", "ill", "ive", "id")

    fun check(selection: String, instruction: String, output: String): SelectionVoiceRewriteVerdict {
        val sel = selection.trim()
        val out = output.trim()

        if (out.isEmpty()) {
            return SelectionVoiceRewriteVerdict.Rejected(SelectionVoiceRewriteViolation.EMPTY)
        }
        if (out == sel) {
            return SelectionVoiceRewriteVerdict.Rejected(SelectionVoiceRewriteViolation.UNCHANGED)
        }
        if (isMetaReply(sel, out)) {
            return SelectionVoiceRewriteVerdict.Rejected(SelectionVoiceRewriteViolation.META_REPLY)
        }
        if (out.length > sel.length * 4 + 200) {
            return SelectionVoiceRewriteVerdict.Rejected(SelectionVoiceRewriteViolation.EXPANSION_RUNAWAY)
        }

        val warnings = linkedSetOf<SelectionVoiceRewriteWarning>()

        val selQuantities = quantityTokenCounts(sel)
        val instQuantities = quantityTokenCounts(instruction)
        val outQuantities = quantityTokenCounts(out)

        for (token in outQuantities.keys) {
            if (token !in selQuantities && token !in instQuantities) {
                return SelectionVoiceRewriteVerdict.Rejected(SelectionVoiceRewriteViolation.INVENTED_NUMBER)
            }
        }

        val droppedQuantity = selQuantities.any { (token, selCount) ->
            (outQuantities[token] ?: 0) < selCount
        }
        if (droppedQuantity) {
            if (REMOVAL_WORD.containsMatchIn(instruction)) {
                warnings += SelectionVoiceRewriteWarning.DROPPED_NUMBER
            } else {
                return SelectionVoiceRewriteVerdict.Rejected(SelectionVoiceRewriteViolation.DROPPED_NUMBER)
            }
        }

        if (!NEGATION_INSTRUCTION.containsMatchIn(instruction) &&
            CleanupSemanticFidelity.changesNegation(sel, out)
        ) {
            return SelectionVoiceRewriteVerdict.Rejected(SelectionVoiceRewriteViolation.NEGATION_CHANGED)
        }

        if (hasDroppedName(sel, out)) {
            warnings += SelectionVoiceRewriteWarning.NAME_DROPPED
        }

        return SelectionVoiceRewriteVerdict.Ok(warnings)
    }

    internal fun quantityTokens(text: String): List<String> {
        val tokens = mutableListOf<String>()
        for (match in DIGIT_GROUP.findAll(text)) {
            tokens += match.value
        }
        for (match in UNAMBIGUOUS_MONTH_OR_WEEKDAY.findAll(text)) {
            tokens += match.value.lowercase(Locale.ROOT)
        }
        val mayRanges = mutableSetOf<IntRange>()
        for (match in MONTH_MAY_CONTEXT.findAll(text)) {
            val mayStart = match.value.lowercase(Locale.ROOT).indexOf("may")
            if (mayStart >= 0) {
                val start = match.range.first + mayStart
                mayRanges += start until (start + 3)
            }
        }
        for (match in CAPITALIZED_MAY.findAll(text)) {
            mayRanges += match.range
        }
        repeat(mayRanges.size) {
            tokens += "may"
        }
        return tokens
    }

    private fun quantityTokenCounts(text: String): Map<String, Int> =
        quantityTokens(text).groupingBy { it }.eachCount()

    private fun normalizeApostrophes(s: String): String =
        s.replace('\u2019', '\'').replace('\u2018', '\'')

    private fun normalizeMetaPhrases(s: String): String =
        META_CONTRACTIONS.fold(normalizeApostrophes(s).lowercase(Locale.ROOT)) { text, (pattern, replacement) ->
            pattern.replace(text, replacement)
        }

    private fun startsWithPhrase(normalizedText: String, phrase: String): Boolean {
        val head = normalizedText.trimStart { !it.isLetterOrDigit() }
        return head.startsWith(phrase) && !head.getOrElse(phrase.length) { ' ' }.isLetterOrDigit()
    }

    private fun isMetaReply(selection: String, output: String): Boolean {
        val selNorm = normalizeMetaPhrases(selection)
        val outNorm = normalizeMetaPhrases(output)
        return META_PREFIXES.any { phrase ->
            startsWithPhrase(outNorm, phrase) && !startsWithPhrase(selNorm, phrase)
        }
    }

    private fun comparable(word: String): String =
        normalizeApostrophes(word).lowercase(Locale.ROOT).replace("'", "").replace("-", "").trimEnd('.')

    private fun capitalizedMidSentenceWords(text: String): Set<String> {
        val found = linkedSetOf<String>()
        for (sentence in text.split(SENTENCE_SPLIT)) {
            val words = ENTITY_WORD.findAll(sentence).map { it.value }.toList()
            for (word in words.drop(1)) {
                if (!word.first().isUpperCase()) continue
                val lower = comparable(word)
                if (lower in FIRST_PERSON || lower in MONTH_AND_WEEKDAY_WORDS || lower.length < 2) continue
                found += lower
            }
        }
        return found
    }

    private fun hasDroppedName(selection: String, output: String): Boolean {
        val names = capitalizedMidSentenceWords(selection)
        if (names.isEmpty()) return false
        val outWords = ENTITY_WORD.findAll(output).map { comparable(it.value) }.toSet()
        val outCompact = comparable(output).filter { it.isLetterOrDigit() }
        return names.any { name ->
            name !in outWords && !(name.length >= 3 && outCompact.contains(name.filter { it.isLetterOrDigit() }))
        }
    }
}
