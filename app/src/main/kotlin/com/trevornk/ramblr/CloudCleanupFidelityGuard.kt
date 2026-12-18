package com.trevornk.ramblr

/** Verdict of [CloudCleanupFidelityGuard.check]. */
sealed class FidelityVerdict {
    object Ok : FidelityVerdict()
    /** [reason] is a fixed enum, never transcript or model text, so it is safe to log and show. */
    data class Rejected(val reason: FidelityViolation) : FidelityVerdict()
}

/**
 * Why a cloud cleanup result was rejected. The names double as the tokens
 * [CleanupFailureNotice.summarize] matches on, so the three that already existed for the local
 * validator ([LENGTH_COLLAPSE], [LENGTH_EXPANSION], [NUMERIC_DIVERGENCE]) keep their wording.
 */
enum class FidelityViolation {
    META_REPLY,
    LENGTH_COLLAPSE,
    LENGTH_EXPANSION,
    NUMERIC_DIVERGENCE,
    ENTITY_LOST,
    WORDS_INSERTED,
    SEMANTIC_DIVERGENCE,
}

/**
 * Deterministic fidelity check for cloud cleanup output.
 *
 * Until now only the LOCAL_LLM step was validated ([LocalCleanupOutputValidator]); whatever a cloud
 * model returned went straight into the user's text field. The measured failure modes of a
 * wording-preserving cleanup prompt on a cloud model were a renamed title or product, a dropped word
 * of a multi-word name, an invented phrase, a translated message, a changed number, and a chatty
 * reply asking for the transcript instead of cleaning it.
 *
 * The checks are deliberately cheap and conservative: each one has to be unambiguous for the
 * wording-preserving prompts ([PostProcessor.preservesWording]) and must let legitimate cleanup
 * through -- filler removal, rejoined fragments, spelled-out numbers rendered as digits,
 * capitalization changes, and a self-correction resolving to its final version. The cost of a false
 * positive is that the raw transcript is delivered (with the usual cleanup-failed notice), which is
 * exactly what the user gets with cleanup off; the cost of a false negative is today's behavior.
 *
 * A single swapped word ("cat" -> "hat") or one inserted word is NOT caught: telling that apart from
 * a legitimate homophone fix needs semantics, not rules.
 *
 * Pure Kotlin, no Android dependency. Never logs or returns transcript text.
 */
object CloudCleanupFidelityGuard {

    // Length ratio is only meaningful once there is enough text for fillers/rejoins not to
    // dominate it.
    private const val MIN_WORDS_FOR_LENGTH_CHECK = 6
    private const val MIN_LENGTH_RATIO = 0.5
    private const val MAX_LENGTH_RATIO = 1.6

    private const val MIN_INSERTED_WORDS = 2
    private const val MAX_INSERTION_RATE = 0.25

    // A transcript that asks for a shell command legitimately gets a command back (Formal persona),
    // so wording-based checks do not apply to it.
    private val COMMAND_REQUEST = Regex(
        "\\b(command mode|shell command|terminal command|command line|bash command)\\b",
        RegexOption.IGNORE_CASE,
    )

    // Cues that the speaker corrected themselves. Dropping the superseded name or words is then the
    // point of cleanup, so neither the lost-name nor the collapse check applies. Deliberately
    // phrases, not single words: "actually" or "I mean" alone are everyday filler.
    private val SELF_CORRECTION_CUE = Regex(
        "\\b(no,? sorry|no,? wait|wait,? no|sorry,? i (meant|mean)|i meant|scratch that|never ?mind|" +
            "actually,? (make|let[\u2019']?s make|change)|make that|or rather|correction)\\b",
        RegexOption.IGNORE_CASE,
    )

    // Replies a model gives instead of cleaning up. Only a rejection when the transcript does not
    // contain the phrase itself ("Here is the list of options" can be dictated content).
    private val META_PREFIXES = listOf(
        "i'm sorry", "i am sorry", "i apologize", "i can't", "i cannot", "i'm unable", "i am unable",
        "as an ai", "here is", "here's", "sure", "certainly", "of course", "please provide",
        "please paste", "could you provide", "could you please provide",
    )

    private val META_CONTRACTIONS = listOf(
        Regex("\\bi am sorry\\b") to "i'm sorry",
        Regex("\\bi can ?not\\b") to "i can't",
        Regex("\\bi am unable\\b") to "i'm unable",
        Regex("\\bhere is\\b") to "here's",
    )

    // Words that carry no content for the insertion check: grammatical glue, pronouns, fillers, and
    // contraction fragments. Mirrors the list the research harness tuned this rule against.
    private val FILLERS = setOf(
        "um", "uh", "er", "ah", "hmm", "like", "so", "okay", "ok", "well", "yeah", "basically",
        "actually", "literally", "just", "kind", "sort", "of", "you", "know", "i", "mean", "right",
        "anyway", "anyways",
    )
    private val STOP: Set<String> = FILLERS + setOf(
        "the", "a", "an", "and", "or", "but", "if", "then", "that", "this", "these", "those", "to",
        "in", "on", "at", "for", "with", "from", "by", "as", "is", "are", "was", "were", "be", "been",
        "being", "it", "its", "do", "does", "did", "have", "has", "had", "not", "no", "yes", "he",
        "she", "we", "they", "me", "him", "her", "us", "them", "my", "your", "his", "our", "their",
        "what", "which", "who", "whom", "there", "here", "than", "too", "very", "can", "could",
        "will", "would", "should", "shall", "may", "might", "up", "out", "about", "into", "over",
        "after", "before", "also", "because", "cuz", "cause", "gonna", "wanna", "gotta", "im", "ive",
        "dont", "didnt", "doesnt", "isnt", "arent", "wasnt", "thats", "theres", "s", "t", "re", "ll",
        "ve", "d", "m", "am", "any", "some", "all", "one", "really", "still", "now", "get", "got",
    )

    private val ORDINAL = Regex("\\d+(st|nd|rd|th)")
    private val WORD = Regex("[\\p{L}\\p{N}]+(?:['.][\\p{L}\\p{N}]+)*")

    // Like WORD, but a hyphen joins ("Wi-Fi"), because a model may rejoin it ("WiFi").
    private val ENTITY_WORD = Regex("[\\p{L}\\p{N}]+(?:['.\\-][\\p{L}\\p{N}]+)*")

    /**
     * Checks [output] (a cloud cleanup result) against the [raw] transcript it was produced from.
     * Rules run cheapest-first and the first violation wins.
     */
    fun check(raw: String, output: String): FidelityVerdict {
        val rawText = raw.trim()
        val outText = output.trim()
        if (rawText.isEmpty() || outText.isEmpty()) return FidelityVerdict.Ok
        if (COMMAND_REQUEST.containsMatchIn(rawText)) return FidelityVerdict.Ok

        if (isMetaReply(rawText, outText)) return FidelityVerdict.Rejected(FidelityViolation.META_REPLY)

        val rawWords = rawText.split(Regex("\\s+")).size
        val outWords = outText.split(Regex("\\s+")).size
        if (rawWords >= MIN_WORDS_FOR_LENGTH_CHECK) {
            val ratio = outWords.toDouble() / rawWords
            if (ratio < MIN_LENGTH_RATIO && !SELF_CORRECTION_CUE.containsMatchIn(rawText)) return FidelityVerdict.Rejected(FidelityViolation.LENGTH_COLLAPSE)
            if (ratio > MAX_LENGTH_RATIO) return FidelityVerdict.Rejected(FidelityViolation.LENGTH_EXPANSION)
        }

        if (CleanupSemanticFidelity.checkNumeric(rawText, outText) != null) {
            return FidelityVerdict.Rejected(FidelityViolation.NUMERIC_DIVERGENCE)
        }
        if (entityLost(rawText, outText)) return FidelityVerdict.Rejected(FidelityViolation.ENTITY_LOST)
        if (tooManyInsertedWords(rawText, outText)) return FidelityVerdict.Rejected(FidelityViolation.WORDS_INSERTED)
        if (CleanupSemanticFidelity.checkSemantics(rawText, outText) != null) {
            return FidelityVerdict.Rejected(FidelityViolation.SEMANTIC_DIVERGENCE)
        }
        return FidelityVerdict.Ok
    }

    /** Structured can rephrase sentences, while quantities and negation still carry meaning. */
    internal fun checkStructured(raw: String, output: String): FidelityVerdict {
        if (COMMAND_REQUEST.containsMatchIn(raw)) return FidelityVerdict.Ok
        val (rawContent, outputContent) = orderedListContent(raw, output) ?: (raw to output)
        if (CleanupSemanticFidelity.checkNumeric(rawContent, outputContent) != null) {
            return FidelityVerdict.Rejected(FidelityViolation.NUMERIC_DIVERGENCE)
        }
        if (CleanupSemanticFidelity.changesNegation(rawContent, outputContent)) {
            return FidelityVerdict.Rejected(FidelityViolation.SEMANTIC_DIVERGENCE)
        }
        return FidelityVerdict.Ok
    }

    private val stepOrdinals = listOf("first", "second", "third", "fourth", "fifth", "sixth", "seventh", "eighth", "ninth", "tenth")
    private val spokenStep = Regex(
        "(?<![\\w-])(${stepOrdinals.joinToString("|")})[, :]*[ \\t]+(?=(\\p{L}+))",
        RegexOption.IGNORE_CASE,
    )
    private val numberedStep = Regex("(?m)^[ \\t]*([1-9]\\d*)[.)][ \\t]+(?=(\\p{L}+))")
    private val precedingWord = Regex("([\\p{L}\\d]+)[ \\t]+$")
    private val ordinalModifiers = setOf("a", "the", "my", "your", "his", "her", "its", "our", "their", "this", "that")

    /** Ignore labels only when the transcript supplies the same ordinal sequence and item openings. */
    private fun orderedListContent(raw: String, output: String): Pair<String, String>? {
        val numbered = numberedStep.findAll(output).toList()
        if (numbered.size !in 2..stepOrdinals.size) return null
        val spoken = spokenStep.findAll(raw).toList()
        if (spoken.size != numbered.size) return null
        for ((index, cue) in spoken.withIndex()) {
            val item = numbered[index]
            if (item.groupValues[1] != (index + 1).toString() ||
                !cue.groupValues[1].equals(stepOrdinals[index], ignoreCase = true) ||
                !cue.groupValues[2].equals(item.groupValues[2], ignoreCase = true)
            ) return null
            val previous = precedingWord.find(raw.substring(0, cue.range.first))?.groupValues?.get(1)?.lowercase()
            if (previous != null && (previous in ordinalModifiers ||
                    previous in SpokenNumberNormalizer.NUMBER_OR_ORDINAL_WORDS || previous.any(Char::isDigit))
            ) return null
        }
        // Keep a clause boundary for the scope check. The delivered output retains its numbering.
        return spokenStep.replace(raw, ". ") to numberedStep.replace(output, ". ")
    }

    private fun normalizeApostrophes(s: String) = s.replace('\u2019', '\'').replace('\u2018', '\'')

    private fun normalizeMetaPhrases(s: String): String =
        META_CONTRACTIONS.fold(normalizeApostrophes(s).lowercase()) { text, (pattern, replacement) ->
            pattern.replace(text, replacement)
        }

    private fun isMetaReply(raw: String, out: String): Boolean {
        val rawLower = normalizeMetaPhrases(raw)
        val outHead = normalizeMetaPhrases(out).trimStart { !it.isLetterOrDigit() }
        return META_PREFIXES.any { phrase ->
            outHead.startsWith(phrase) &&
                !outHead.getOrElse(phrase.length) { ' ' }.isLetterOrDigit() &&
                !rawLower.contains(phrase)
        }
    }

    // --- capitalized terms -----------------------------------------------------------------------

    private fun comparable(word: String): String =
        normalizeApostrophes(word).lowercase().replace("'", "").replace("-", "").trimEnd('.')

    /**
     * Capitalized words in the middle of a sentence (names, titles, products) are the terms the
     * speaker most needs preserved. One is *lost* when it appears nowhere in the output
     * (case-insensitively, tolerating compounds such as "Wi-Fi" -> "WiFi"), unless the speaker
     * visibly corrected themselves, in which case the superseded name is meant to go.
     */
    private fun entityLost(raw: String, out: String): Boolean {
        val entities = capitalizedMidSentenceWords(raw)
        if (entities.isEmpty()) return false
        val outWords = ENTITY_WORD.findAll(out).map { comparable(it.value) }.toSet()
        val outCompact = comparable(out).filter { it.isLetterOrDigit() }
        val lost = entities.any { e ->
            e !in outWords && !(e.length >= 3 && outCompact.contains(e.filter { it.isLetterOrDigit() }))
        }
        return lost && !SELF_CORRECTION_CUE.containsMatchIn(raw)
    }

    private fun capitalizedMidSentenceWords(text: String): Set<String> {
        val found = linkedSetOf<String>()
        for (sentence in text.split(Regex("(?<=[.!?])\\s+|\\n+"))) {
            val words = ENTITY_WORD.findAll(sentence).map { it.value }.toList()
            for (w in words.drop(1)) {
                val c = w.first()
                if (!c.isUpperCase()) continue
                val lower = comparable(w)
                if (lower in setOf("i", "im", "ill", "ive", "id") || lower.length < 2) continue
                found += lower
            }
        }
        return found
    }

    // --- inserted words --------------------------------------------------------------------------

    private fun tokens(text: String): List<String> =
        WORD.findAll(normalizeApostrophes(text).lowercase())
            .flatMap { m -> m.value.replace("'", "").split('.').asSequence() }
            .filter { it.isNotEmpty() }
            .toList()

    // Numbers (digits or spelled out, either direction) have their own rule; glue and fillers carry
    // no content.
    private fun isContent(w: String) =
        w.length > 1 && w !in STOP && w !in SpokenNumberNormalizer.NUMBER_OR_ORDINAL_WORDS &&
            !w.all(Char::isDigit) && !ORDINAL.matches(w)

    /**
     * Content words in the output that the speaker never said. Fails when either
     *  - at least [MIN_INSERTED_WORDS] were added AND they are more than [MAX_INSERTION_RATE] of the
     *    transcript's content words (scattered additions), or
     *  - [MIN_INSERTED_WORDS] or more were added back to back ("went down"): a phrase the speaker
     *    never said, however long the message is.
     * A stray homophone fix, "gonna" -> "going to", or one extra word never trips it. Words that
     * merely re-inflect a spoken word ("anyways" -> "anyway") share a four-letter stem with it and
     * are not counted.
     */
    private fun tooManyInsertedWords(raw: String, out: String): Boolean {
        val rawContent = tokens(raw).filter(::isContent)
        val rawCounts = rawContent.groupingBy { it }.eachCount().toMutableMap()
        var inserted = 0
        var run = 0
        var longestRun = 0
        for (w in tokens(out)) {
            if (!isContent(w)) { run = 0; continue }
            val c = rawCounts[w] ?: 0
            if (c > 0) {
                rawCounts[w] = c - 1
                run = 0
                continue
            }
            val sharesStem = w.length >= 4 && rawContent.any { r -> r.length >= 4 && (r.startsWith(w.take(4)) || w.startsWith(r.take(4))) }
            if (sharesStem) { run = 0; continue }
            inserted++
            run++
            if (run > longestRun) longestRun = run
        }
        if (longestRun >= MIN_INSERTED_WORDS) return true
        val total = maxOf(1, rawContent.size)
        return inserted >= MIN_INSERTED_WORDS && inserted.toDouble() / total > MAX_INSERTION_RATE
    }
}
