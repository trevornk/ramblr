package com.trevornk.ramblr

internal data class CorrectionMapping(
    val id: String,
    val heard: String,
    val intended: String,
    val targetPackage: String? = null,
)

internal enum class CorrectionValidationError {
    HEARD_BLANK,
    HEARD_NO_WORDS,
    HEARD_TOO_LONG,
    HEARD_TOO_MANY_WORDS,
    HEARD_INVALID_CHARS,
    INTENDED_BLANK,
    INTENDED_TOO_LONG,
    INTENDED_INVALID_CHARS,
    NO_OP_MAPPING,
    INVALID_TARGET_PACKAGE,
    DUPLICATE_MAPPING,
    CAPACITY_REACHED,
    NOT_FOUND,
}

internal sealed interface CorrectionValidationResult {
    data class Valid(val heard: String, val intended: String, val targetPackage: String?) : CorrectionValidationResult
    data class Invalid(val error: CorrectionValidationError) : CorrectionValidationResult
}

internal object CorrectionMappingValidation {
    const val MAX_ENTRIES = 200
    const val MAX_HEARD_WORDS = 8
    const val MAX_HEARD_LENGTH = 120
    const val MAX_INTENDED_LENGTH = 120
    const val MAX_PACKAGE_LENGTH = 128

    private val packageName = Regex("[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z][A-Za-z0-9_]*)+")

    fun validate(
        heard: String,
        intended: String,
        targetPackage: String?,
        existing: List<CorrectionMapping> = emptyList(),
        excludingId: String? = null,
        maxEntries: Int = MAX_ENTRIES,
    ): CorrectionValidationResult {
        val trimmedHeard = heard.trim()
        val trimmedIntended = intended.trim()
        val scope = targetPackage?.trim()?.takeIf(String::isNotEmpty)
        val words = if (heard.length <= MAX_HEARD_LENGTH) CorrectionMemoryMatcher.words(trimmedHeard) else null
        val error = when {
            heard.length > MAX_HEARD_LENGTH -> CorrectionValidationError.HEARD_TOO_LONG
            !isSingleLine(heard) -> CorrectionValidationError.HEARD_INVALID_CHARS
            trimmedHeard.isEmpty() -> CorrectionValidationError.HEARD_BLANK
            words == null -> CorrectionValidationError.HEARD_INVALID_CHARS
            words.isEmpty() -> CorrectionValidationError.HEARD_NO_WORDS
            words.size > MAX_HEARD_WORDS -> CorrectionValidationError.HEARD_TOO_MANY_WORDS
            intended.length > MAX_INTENDED_LENGTH -> CorrectionValidationError.INTENDED_TOO_LONG
            !isSingleLine(intended) -> CorrectionValidationError.INTENDED_INVALID_CHARS
            trimmedIntended.isEmpty() -> CorrectionValidationError.INTENDED_BLANK
            trimmedHeard == trimmedIntended -> CorrectionValidationError.NO_OP_MAPPING
            targetPackage != null && (targetPackage.length > MAX_PACKAGE_LENGTH || !isSingleLine(targetPackage)) ->
                CorrectionValidationError.INVALID_TARGET_PACKAGE
            scope != null && !packageName.matches(scope) -> CorrectionValidationError.INVALID_TARGET_PACKAGE
            excludingId == null && existing.size >= maxEntries -> CorrectionValidationError.CAPACITY_REACHED
            existing.any {
                it.id != excludingId && it.targetPackage == scope && CorrectionMemoryMatcher.words(it.heard) == words
            } -> CorrectionValidationError.DUPLICATE_MAPPING
            else -> return CorrectionValidationResult.Valid(trimmedHeard, trimmedIntended, scope)
        }
        return CorrectionValidationResult.Invalid(error)
    }

    /** The caller supplies a deliberate selection, with no fallback to the history row's text. */
    fun selectedPhrase(text: String?): String {
        if (text == null || text.length > MAX_HEARD_LENGTH || !isSingleLine(text)) return ""
        val phrase = text.trim()
        val words = CorrectionMemoryMatcher.words(phrase) ?: return ""
        return phrase.takeIf { words.size in 1..MAX_HEARD_WORDS }.orEmpty()
    }

    private fun isSingleLine(text: String): Boolean =
        text.none { it.isISOControl() || it == '\u2028' || it == '\u2029' } &&
            Charsets.UTF_8.newEncoder().canEncode(text)
}

/** Exact, case-insensitive phrase matching on the original text with verbatim replacement. */
internal object CorrectionMemoryMatcher {
    // Keep identifier punctuation significant, including C++, C#, fast.ai, handles and hashtags.
    // Separating prose punctuation stays outside the replacement span.
    private const val PART = "[\\p{L}\\p{M}\\p{N}_]+"
    private val token = Regex("[@#.$/]?$PART(?:(?:[.'’@/#$+\\-]+|::)$PART)*[+#]*")
    private val letterOrNumber = Regex("[\\p{L}\\p{N}]")

    fun apply(
        text: String,
        mappings: List<CorrectionMapping>,
        targetPackage: String? = null,
        enabled: Boolean = true,
        protectedRanges: Collection<IntRange> = emptyList(),
    ): String = if (enabled) {
        SnippetExpander.render(text, replacements(text, mappings, targetPackage, protectedRanges))
    } else {
        text
    }

    /** Null indicates punctuation outside a whole phrase. Empty indicates no words. */
    fun words(phrase: String): List<String>? {
        val matches = token.findAll(phrase).toList()
        if (matches.isEmpty() || !letterOrNumber.containsMatchIn(phrase)) return emptyList()
        if (matches.first().range.first != 0 || matches.last().range.last != phrase.lastIndex ||
            matches.zipWithNext().any { (first, second) -> !adjacent(phrase, first, second) }
        ) return null
        return matches.map { it.value.lowercase() }
    }

    fun replacements(
        text: String,
        mappings: List<CorrectionMapping>,
        targetPackage: String?,
        protectedRanges: Collection<IntRange>,
    ): List<SnippetExpander.Replacement> {
        if (mappings.isEmpty() || text.isBlank()) return emptyList()
        val rules = mappings.asSequence()
            .filter { it.targetPackage == null || it.targetPackage == targetPackage && !targetPackage.isNullOrEmpty() }
            .filter { it.heard.length <= CorrectionMappingValidation.MAX_HEARD_LENGTH && it.intended.isNotBlank() }
            .mapNotNull { rule ->
                words(rule.heard)?.takeIf { it.size in 1..CorrectionMappingValidation.MAX_HEARD_WORDS }
                    ?.let { it to rule }
            }
            .groupBy({ it.first }, { it.second })
        if (rules.isEmpty()) return emptyList()

        val tokens = token.findAll(text).toList()
        val normalized = tokens.map { it.value.lowercase() }
        val protected = protectedRanges.filterNot(IntRange::isEmpty).sortedBy(IntRange::first)
        val maxWords = rules.keys.maxOf(List<String>::size)
        val edits = mutableListOf<SnippetExpander.Replacement>()
        var rangeIndex = 0
        var first = 0
        while (first < tokens.size) {
            val start = tokens[first].range.first
            while (rangeIndex < protected.size && protected[rangeIndex].last < start) rangeIndex++
            val nextProtected = protected.getOrNull(rangeIndex)
            var winner: List<CorrectionMapping>? = null
            var lastMatch = first
            for (last in first until minOf(first + maxWords, tokens.size)) {
                if (nextProtected != null && tokens[last].range.last >= nextProtected.first) break
                if (last > first && !adjacent(text, tokens[last - 1], tokens[last])) break
                rules[normalized.subList(first, last + 1)]?.let {
                    winner = it
                    lastMatch = last
                }
            }
            winner?.let { matching ->
                val scoped = matching.filter { it.targetPackage != null }
                val intended = scoped.ifEmpty { matching }.map { it.intended }.distinct().singleOrNull()
                val end = tokens[lastMatch].range.last + 1
                if (intended != null && intended != text.substring(start, end)) {
                    edits += SnippetExpander.Replacement(start, end, intended)
                }
            }
            // Advance through ambiguous matches, including any shorter rules inside the span.
            first = lastMatch + 1
        }
        return edits
    }

    private fun adjacent(text: String, first: MatchResult, second: MatchResult): Boolean {
        val gap = first.range.last + 1 until second.range.first
        return !gap.isEmpty() && gap.all {
            val char = text[it]
            char == '\t' || (char.isWhitespace() && !char.isISOControl() && char != '\u2028' && char != '\u2029')
        }
    }
}

/**
 * Plans both passes against the same final text. The caller supplies the session-bound package
 * and active snippets. Pass null for an unknown destination and an empty list for disabled snippets.
 */
internal object CorrectionDelivery {
    fun apply(
        text: String,
        mappings: List<CorrectionMapping>,
        boundPackage: String?,
        activeSnippets: List<SnippetEntry>,
    ): String {
        val snippets = SnippetExpander.replacements(text, activeSnippets)
        val corrections = CorrectionMemoryMatcher.replacements(
            text, mappings, boundPackage, snippets.map { it.start until it.end },
        )
        return SnippetExpander.render(text, (snippets + corrections).sortedBy { it.start })
    }
}
