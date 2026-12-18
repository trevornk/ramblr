package com.trevornk.ramblr

/**
 * Formats explicit English command windows after cleanup validation. The same command and its
 * adjacent words must survive in the accepted result. All edits use ranges in that result so
 * spelling, capitalization, and cleanup outside a proven window are preserved.
 */
internal object SpokenFormatting {
    private const val MAX_TEXT = 12_000
    private const val UTTERANCE_END = """(?=\.?[ \t]*\z)"""
    private const val SENTENCE_START = """(?:^|(?<=\. ))"""
    private const val SENTENCE_END = """(?=\.[ \t]+(?-i:[A-Z])|\.?[ \t]*$)"""
    private const val ATOM = """[A-Za-z][A-Za-z0-9]{0,23}"""
    private const val TLD = """(?:com|org|net|edu|gov|io|dev|app)"""
    private const val DOMAIN = """$ATOM(?: dot $ATOM){0,2} dot $TLD"""
    private const val ITEM = """[A-Za-z][A-Za-z0-9 '’,-]{0,78}[.!?]"""
    private const val BULLET = """Bullet point $ITEM"""
    private val options = setOf(RegexOption.IGNORE_CASE, RegexOption.MULTILINE)

    private val paragraph = Regex("""(?<=[.!?])[ \t]+New paragraph\.[ \t]+(?=[A-Za-z])""", options)
    private val bullets = Regex("""^Start bullet list\. ($BULLET(?: $BULLET){1,5}) End bullet list\.$""", options)
    private val bulletItem = Regex("""Bullet point ($ITEM)""", options)
    private val punctuation = mapOf(
        "period" to ".", "comma" to ",", "colon" to ":", "semicolon" to ";",
        "question mark" to "?", "exclamation mark" to "!",
    )
    private val punctuationCue = Regex(
        """(?<=[\p{L}\p{N}]): insert punctuation (${punctuation.keys.joinToString("|")})\.?(?=[ \t]*\z)""",
        options,
    )
    private val parentheses = Regex(
        """\Aopen parenthesis ([A-Za-z]+(?: [A-Za-z]+){0,7}) close parenthesis$UTTERANCE_END""",
        options,
    )
    private val emoji = mapOf(
        "thumbs up" to "👍", "red heart" to "❤️", "smiling face" to "😊", "rocket" to "🚀",
    )
    private val emojiCommand = """insert emoji (${emoji.keys.joinToString("|")})"""
    private val emojiCue = Regex("""\A$emojiCommand$UTTERANCE_END""", options)
    private val embeddedEmojiCue = Regex("""$SENTENCE_START$emojiCommand end insert$SENTENCE_END""", options)
    private val wrappers = listOf('(' to ')', '[' to ']', '{' to '}')
    private val path = Regex("""\Ainsert path ($ATOM(?: slash $ATOM){1,5})$UTTERANCE_END""", options)
    private val identifier = Regex(
        """\Ainsert identifier ($ATOM(?:(?: underscore | dot )$ATOM){1,4})$UTTERANCE_END""",
        options,
    )
    private val email = Regex(
        """\Ainsert email ($ATOM(?:(?: dot | underscore )$ATOM){0,2}) at ($DOMAIN)$UTTERANCE_END""",
        options,
    )
    private val url = Regex(
        """\Ainsert URL (https?) colon slash slash ($DOMAIN(?: slash $ATOM){0,5})$UTTERANCE_END""",
        options,
    )
    private val separators = Regex(""" (dot|underscore|slash) """, RegexOption.IGNORE_CASE)
    private val quote = Regex("""["“”«»`]|(?<!\p{L})['‘]|['’](?!\p{L})""")
    private val unsafeContext = Regex(
        """\b(?:no|not|never|without|avoid|skip|omit|said|say|says|saying|called|literally|word|phrase|sorry|actually|correction|scratch that|or rather)\b|n['’]t\b""",
        RegexOption.IGNORE_CASE,
    )
    private const val ANCHOR_WORD = """[\p{L}\p{N}_]+"""
    private val leftAnchor = Regex("""(?:$ANCHOR_WORD[ \t]+)?$ANCHOR_WORD[^\p{L}\p{N}_]*$""")
    private val rightAnchor = Regex("""^[^\p{L}\p{N}_]*$ANCHOR_WORD(?:[ \t]+$ANCHOR_WORD)?""")
    private val whitespace = Regex("""[ \t]+""")
    private val sentenceBoundary = Regex("""[.!?](?: +|$)|\n""")

    private data class Window(val range: IntRange, val signature: List<String>, val replacement: String)

    data class Result(val text: String, val explicitTerminalPeriod: Boolean)

    fun apply(raw: String, accepted: String): Result? {
        if (raw.length > MAX_TEXT || accepted.length > MAX_TEXT ||
            quote.containsMatchIn(raw) || quote.containsMatchIn(accepted)
        ) return null

        val sourceWindows = windows(raw)
        if (sourceWindows.isEmpty()) return null
        val source = sourceWindows.groupingBy(Window::signature).eachCount()
        val result = windows(accepted).groupBy(Window::signature)
        val edits = result.values.mapNotNull { matches ->
            matches.singleOrNull()?.takeIf { source[it.signature] == 1 }
        }.sortedBy { it.range.first }
        if (edits.isEmpty()) {
            // Preserve a short dictated period when cleanup already rendered the exact command.
            val period = sourceWindows.singleOrNull()?.takeIf {
                it.replacement == "." && raw.substring(it.range.last + 1).isBlank()
            }
            return if (period != null && raw.replaceRange(period.range, ".").trim() == accepted) {
                Result(accepted, explicitTerminalPeriod = true)
            } else null
        }
        if (edits.zipWithNext().any { (a, b) -> a.range.last >= b.range.first }) return null

        val formatted = StringBuilder(accepted)
        for (edit in edits.asReversed()) {
            formatted.replace(edit.range.first, edit.range.last + 1, edit.replacement)
        }
        val output = formatted.toString()
        return if (CleanupSemanticFidelity.checkNumeric(accepted, output) == null &&
            CleanupSemanticFidelity.checkSemantics(accepted, output) == null
        ) {
            val last = edits.last()
            Result(output, last.replacement == "." && accepted.substring(last.range.last + 1).isBlank())
        } else null
    }

    private fun windows(text: String): List<Window> = buildList {
        fun collect(
            pattern: Regex,
            caseSensitivePayload: Boolean = false,
            inlineCommand: Boolean = false,
            render: (MatchResult) -> String?,
        ) {
            for (match in pattern.findAll(text)) {
                val start = match.range.first
                val end = match.range.last + 1
                val before = text.substring(0, start)
                val after = text.substring(end)
                if (inlineCommand) {
                    val clauseStart = sentenceBoundary.findAll(before).lastOrNull()?.range?.last?.plus(1) ?: 0
                    val clauseEnd = sentenceBoundary.find(after)?.range?.first ?: after.length
                    val clause = before.substring(clauseStart) + match.value + after.substring(0, clauseEnd)
                    if (unsafeContext.containsMatchIn(clause)) continue
                }

                val replacement = render(match) ?: continue
                val signature = listOf(
                    pattern.pattern,
                    whitespace.replace(match.value.lowercase(), " "),
                    leftAnchor.find(before.takeLast(64))?.value.orEmpty().trim().lowercase(),
                    rightAnchor.find(after.take(64))?.value.orEmpty().trim().lowercase(),
                    if (caseSensitivePayload) replacement else "",
                )
                add(Window(match.range, signature, replacement))
            }
        }

        collect(paragraph) { "\n\n" }
        collect(bullets) { match ->
            bulletItem.findAll(match.groupValues[1]).joinToString("\n") { "- ${it.groupValues[1]}" }
        }
        collect(punctuationCue, inlineCommand = true) { punctuation.getValue(it.groupValues[1].lowercase()) }
        collect(parentheses, inlineCommand = true) {
            val body = it.groupValues[1]
            if (body.contains("parenthesis", ignoreCase = true)) null else "($body)"
        }
        collect(emojiCue) { emoji.getValue(it.groupValues[1].lowercase()) }
        collect(embeddedEmojiCue) { match ->
            val before = text.substring(0, match.range.first)
            if (wrappers.any { (open, close) -> before.count { it == open } > before.count { it == close } }) {
                return@collect null
            }
            val symbol = emoji.getValue(match.groupValues[1].lowercase())
            val baseSymbol = symbol.removeSuffix("\uFE0F")
            val previous = before.trimEnd().trimEnd('.').trimEnd().removeSuffix("\uFE0F")
            val next = text.substring(match.range.last + 1).removePrefix(".").trimStart()
            if (previous.endsWith(baseSymbol) || next.startsWith(baseSymbol)) null else symbol
        }
        collect(path, caseSensitivePayload = true) { joinOperands(it.groupValues[1]) }
        collect(identifier, caseSensitivePayload = true) { joinOperands(it.groupValues[1]) }
        collect(email, caseSensitivePayload = true) {
            "${joinOperands(it.groupValues[1])}@${joinOperands(it.groupValues[2]).lowercase()}"
        }
        collect(url, caseSensitivePayload = true) {
            val address = joinOperands(it.groupValues[2])
            val host = address.substringBefore('/')
            "${it.groupValues[1].lowercase()}://${host.lowercase()}${address.removePrefix(host)}"
        }
    }

    private fun joinOperands(operand: String): String = separators.replace(operand) {
        when (it.groupValues[1].lowercase()) {
            "dot" -> "."
            "underscore" -> "_"
            else -> "/"
        }
    }
}
