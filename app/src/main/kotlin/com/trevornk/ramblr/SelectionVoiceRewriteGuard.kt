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
    private val THOUSANDS_GROUPED_NUMBER = Regex("^\\d{1,3}(?:,\\d{3})+(?:\\.\\d+)?$")

    private val MONTH_ABBREV_TO_FULL = mapOf(
        "jan" to "january",
        "feb" to "february",
        "mar" to "march",
        "apr" to "april",
        "jun" to "june",
        "jul" to "july",
        "aug" to "august",
        "sep" to "september",
        "sept" to "september",
        "oct" to "october",
        "nov" to "november",
        "dec" to "december",
    )

    private val UNAMBIGUOUS_MONTH_OR_WEEKDAY = Regex(
        "\\b(?:january|february|march|april|june|july|august|september|october|november|december|" +
            "jan|feb|mar|apr|jun|jul|aug|sept?|oct|nov|dec|" +
            "monday|tuesday|wednesday|thursday|friday|saturday|sunday)\\b",
        RegexOption.IGNORE_CASE,
    )

    // "May" can be a modal verb ("you may confirm") as well as a month ("May 12", "in may").
    // Treat capitalized "May" (unless clearly modal "May I/we/you" or sentence-initial modal in
    // a question like "May the team reschedule?") or date-contextual "may" as a month token to
    // avoid false rejections when shortening sentences containing modal "may".
    private val MONTH_MAY_CONTEXT = Regex(
        "\\b(?:in|on|by|until|before|after|during|next|last|this|of|for|from|through|thru|to)\\s+may\\b|" +
            "\\bmay\\s+(?:\\d+|first|second|third|fourth|fifth)\\b",
        RegexOption.IGNORE_CASE,
    )
    private val CAPITALIZED_MAY = Regex("\\bMay\\b(?!\\s+(?:I|we|you|he|she|they|it|there)\\b)")
    private val FOLLOWED_BY_LOWERCASE_WORD = Regex("^\\s+\\p{Ll}")
    private val SENTENCE_END = Regex("[.!?](?=\\s|$|[)\"\u201D\u2019])|\\n")

    private val MONTH_AND_WEEKDAY_WORDS = setOf(
        "january", "february", "march", "april", "may", "june",
        "july", "august", "september", "october", "november", "december",
        "monday", "tuesday", "wednesday", "thursday", "friday", "saturday", "sunday",
    ) + MONTH_ABBREV_TO_FULL.keys

    private val REMOVAL_VERB = Regex(
        "\\b(?:remov(?:e|es|ed|ing)|delet(?:e|es|ed|ing)|drop(?:s|ped|ping)?|cut(?:s|ting)?|" +
            "omit(?:s|ted|ting)?|tak(?:e|es|ing)\\s+out|leav(?:e|es|ing)\\s+out|get(?:s|ting)?\\s+rid)\\b",
        RegexOption.IGNORE_CASE,
    )
    private val WITHOUT_WORD = Regex("\\bwithout\\b", RegexOption.IGNORE_CASE)
    private val FOLLOWING_GERUND = Regex("^\\s+(?:(?:ever|accidentally|silently)\\s+)?[a-z]+ing\\b", RegexOption.IGNORE_CASE)
    private val PRECEDING_NOT = Regex("\\bnot\\s+$", RegexOption.IGNORE_CASE)
    private val NEGATED_VERB_PREFIX = Regex(
        "(?:\\b(?:don't|do\\s+not|doesn't|does\\s+not|didn't|did\\s+not|won't|will\\s+not|" +
            "can't|cannot|shouldn't|should\\s+not|mustn't|must\\s+not|never|without|avoid(?:ing)?|stop)\\s+" +
            "(?:(?:ever|accidentally|silently|unintentionally|just|actually|simply|also|still)\\s+)*" +
            "(?:[a-z]+(?:\\s+out)?\\s*(?:,\\s*(?:or|nor|and)|,|\\bor\\b|\\bnor\\b|\\band\\b)\\s+){0,3}|" +
            "\\bnot\\s+(?:to\\s+)?(?:(?:ever|accidentally|silently|unintentionally)\\s+)*" +
            "(?:[a-z]+(?:\\s+out)?\\s*(?:,\\s*(?:or|nor)|\\bor\\b|\\bnor\\b)\\s+){0,3})$",
        RegexOption.IGNORE_CASE,
    )
    private val KEEP_QUANTITY_INSTRUCTION = Regex(
        "\\b(?:keep(?:ing)?|preserv(?:e|ing)|retain(?:ing)?|includ(?:e|ing))\\s+" +
            "(?:the\\s+|all\\s+|both\\s+|every\\s+|any\\s+|my\\s+|our\\s+|these\\s+|those\\s+|original\\s+|exact\\s+)*" +
            "(?:dates?|numbers?|times?|amounts?|prices?|figures?|digits?|deadlines?|days?|months?|years?|quantities|values?|details|facts)\\b|" +
            "\\b(?:keep(?:ing)?|preserv(?:e|ing)|retain(?:ing)?)\\s+(?:both|all)\\s+(?:of\\s+)?(?:them|those|these)\\b",
        RegexOption.IGNORE_CASE,
    )

    private val NEGATION_INSTRUCTION = Regex(
        "\\b(?:" +
            "opposite|" +
            "negat(?:e|es|ed|ing|ive|ion)|" +
            "invert(?:s|ed|ing)?|" +
            "revers(?:e|es|ed|ing)\\s+(?:the\\s+)?(?:meaning|polarity|answer|stance|decision|sentiment)|" +
            "flip(?:ping|ped|s)?\\s+(?:the\\s+)?(?:meaning|polarity|answer|stance|decision|sentiment|it|this)|" +
            "(?:make|turn|change)\\s+(?:(?:it|this)\\s+)?(?:into\\s+)?(?:a\\s+)?(?:affirmative|positive|negative|refusal|denial)|" +
            "(?:add|remove|drop|delete)\\s+(?:the\\s+)?(?:not|never|no|negation)|" +
            "(?:say|write|state|make\\s+(?:it|this)\\s+say|change\\s+(?:it|this)\\s+to)\\s+(?:that\\s+)?" +
                "(?:" +
                    "(?:i|we|you|he|she|they|it|there)'(?:m|re|s|ve|ll|d)\\s+(?:not|never|no\\s+longer)|" +
                    "(?:(?:i|we|you|he|she|they|it|there)\\s+)?" +
                    "(?:(?:am|are|is|was|were|will|would|could|should|do|does|did|have|has|had|can)\\s+(?:not|never|no\\s+longer)|" +
                    "(?:can|won|don|doesn|didn|isn|aren|wasn|weren|haven|hasn|hadn|wouldn|couldn|shouldn)'?t|" +
                    "cannot|never|no\\s+longer)" +
                ")|" +
            "change\\s+(?:can|will|do|does|did|is|are|was|were|have|has|had|would|could|should)\\s+to\\s+" +
                "(?:(?:can|won|don|doesn|didn|isn|aren|wasn|weren|haven|hasn|hadn|wouldn|couldn|shouldn)'?t|cannot|(?:can|will|do|does|did|is|are|was|were|have|has|had|would|could|should)\\s+not)|" +
            "change\\s+(?:(?:can|won|don|doesn|didn|isn|aren|wasn|weren|haven|hasn|hadn|wouldn|couldn|shouldn)'?t|cannot)\\s+to\\s+" +
                "(?:can|will|do|does|did|is|are|was|were|have|has|had|would|could|should)" +
        ")\\b",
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
            if (allowsDroppedNumber(instruction)) {
                warnings += SelectionVoiceRewriteWarning.DROPPED_NUMBER
            } else {
                return SelectionVoiceRewriteVerdict.Rejected(SelectionVoiceRewriteViolation.DROPPED_NUMBER)
            }
        }

        if (!allowsNegationFlip(instruction) &&
            CleanupSemanticFidelity.changesNegation(sel, out)
        ) {
            return SelectionVoiceRewriteVerdict.Rejected(SelectionVoiceRewriteViolation.NEGATION_CHANGED)
        }

        if (hasDroppedName(sel, out)) {
            warnings += SelectionVoiceRewriteWarning.NAME_DROPPED
        }

        return SelectionVoiceRewriteVerdict.Ok(warnings)
    }

    private fun allowsDroppedNumber(instruction: String): Boolean {
        val norm = normalizeApostrophes(instruction)
        if (KEEP_QUANTITY_INSTRUCTION.containsMatchIn(norm)) return false
        val hasPositiveRemovalVerb = REMOVAL_VERB.findAll(norm).any { match ->
            val prefix = norm.substring(0, match.range.first)
            !NEGATED_VERB_PREFIX.containsMatchIn(prefix)
        }
        if (hasPositiveRemovalVerb) return true
        return WITHOUT_WORD.findAll(norm).any { match ->
            val prefix = norm.substring(0, match.range.first)
            val suffix = norm.substring(match.range.last + 1)
            !PRECEDING_NOT.containsMatchIn(prefix) && !FOLLOWING_GERUND.containsMatchIn(suffix)
        }
    }

    private fun allowsNegationFlip(instruction: String): Boolean {
        val norm = normalizeApostrophes(instruction)
        return NEGATION_INSTRUCTION.findAll(norm).any { match ->
            val prefix = norm.substring(0, match.range.first)
            !NEGATED_VERB_PREFIX.containsMatchIn(prefix)
        }
    }

    private fun normalizeQuantityToken(token: String): String =
        if (THOUSANDS_GROUPED_NUMBER.matches(token)) token.replace(",", "") else token

    private fun isSentenceInitialModalMayQuestion(text: String, range: IntRange): Boolean {
        val before = text.substring(0, range.first).trimEnd { it.isWhitespace() || it in "\"'\u201C\u2018([" }
        if (before.isNotEmpty() && before.last() !in ".!?\n") return false
        val after = text.substring(range.last + 1)
        if (!FOLLOWED_BY_LOWERCASE_WORD.containsMatchIn(after)) return false
        return SENTENCE_END.find(after)?.value == "?"
    }

    internal fun quantityTokens(text: String): List<String> {
        val tokens = mutableListOf<String>()
        for (match in DIGIT_GROUP.findAll(text)) {
            tokens += normalizeQuantityToken(match.value)
        }
        for (match in UNAMBIGUOUS_MONTH_OR_WEEKDAY.findAll(text)) {
            val lower = match.value.lowercase(Locale.ROOT)
            tokens += MONTH_ABBREV_TO_FULL[lower] ?: lower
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
            if (!isSentenceInitialModalMayQuestion(text, match.range)) {
                mayRanges += match.range
            }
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

    private fun comparable(word: String): String {
        val normalized = normalizeApostrophes(word).lowercase(Locale.ROOT).trimEnd('.')
        val base = if (normalized.endsWith("'s") && normalized.length > 2) {
            normalized.dropLast(2)
        } else {
            normalized
        }
        return base.replace("'", "").replace("-", "")
    }

    private fun capitalizedMidSentenceWords(text: String): Set<String> {
        val found = linkedSetOf<String>()
        for (sentence in normalizeApostrophes(text).split(SENTENCE_SPLIT)) {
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
        val outWords = ENTITY_WORD.findAll(normalizeApostrophes(output)).map { comparable(it.value) }.toSet()
        return names.any { name -> name !in outWords }
    }
}
