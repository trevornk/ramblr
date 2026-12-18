package com.trevornk.ramblr

/**
 * Implicit commands at dictation delivery. Raw and cleaned text each have to identify a command.
 * Only the cleaned command's range is edited, using its spelling and punctuation for operands.
 */
internal object SpokenFormattingNatural {
    private const val MAX_TEXT = 12_000
    private const val SUBJECT = """(?:i|you|he|she|it|we|they|this|that)"""
    private const val AUXILIARY = """(?:am|are|is|was|were|can|could|do|does|did|have|has|will|would|should)"""
    private const val ACTION = """(?:add|bring|call|check|close|email|file|fix|move|open|read|restart|review|run|send|ship|test|update|write)"""
    private const val ATOM = """[a-z][a-z0-9]{0,23}"""
    private const val DOMAIN = """$ATOM(?: dot $ATOM){0,2} dot (?:com|org|net|edu|gov|io|dev|app)"""
    private val cues = english("""\b(question mark|period|comma|new paragraph)\b""")
    private val word = Regex("""[\p{L}\p{N}_]+""")
    private val sentenceBreak = Regex("""[.!?][ \t]+|\n""")
    private val space = Regex("[ \t]+")
    private val quoteOrWrapper = Regex("""["“”«»`()\[\]{}<>]|(?<!\p{L})['‘]|['’](?!\p{L})""")
    private val reported = english(
        """\b(?:quote|unquote|quotation|said|says?|saying|literal(?:ly)?|word|phrase|symbol|punctuation|character|icon|means|mention(?:s|ed)?|type|insert|spell|actually|sorry|scratch that|or rather)\b""",
    )
    private val foreignAuto = english(
        """[^\x00-\x7F’]|\b(?:bonjour|merci|avec|pour|dans|nous|vous|votre|notre|le|la|les|des|une|est-ce|hola|gracias|para|pero|porque|el|del|las|los|una|esta|esto|despues|manana|puedes|por favor)\b""",
    )
    private val question = english(
        """(?:um )?(?:(?:who|what|when|where|why|how) )?$AUXILIARY $SUBJECT [a-z].*|(?:who|what) (?:called|happened|changed|broke|worked)(?: .+)?""",
    )
    private val autoQuestion = english(
        """(?:um )?(?:(?:are|is|was|were) $SUBJECT (?:ready|done|late|early|clear|all set)(?: (?:to $ACTION|to proceed|yet|now|here|there))?|will $SUBJECT be (?:here|there)|(?:can|could|will|would|should|did|do|does) $SUBJECT $ACTION(?: (?:it|this|that|them|now|today|tomorrow|(?:the|a) [a-z]+))?|(?:who|what) (?:called|happened|changed|broke|worked))""",
    )
    private val literalQuestion = english(
        """\b(?:(?:use|retain|keep|add|put|remove|forget|include|discuss|discussing|about)(?: [a-z]+){0,2}|a|an|the|that|this|original|missing|extra|actual|final|with|without|need|want|remember|is|are)\z""",
    )
    private val period = english(
        """(?:um )?(?:sounds (?:good|great|fine)|that works|works for (?:me|us)|looks (?:good|great|fine)|all (?:set|done)|thank you|(?:please )?$ACTION .+ (?:today|tomorrow|now|later|here|there)|$SUBJECT $AUXILIARY (?:ready|done|set|finished|good))""",
    )
    private val commaIntro = english(
        """(?:after|before) (?:lunch|breakfast|dinner|work|the (?:call|meeting|break))|(?:for now|in the meantime|as a reminder)""",
    )
    private val clauseStart = english(
        """(?:$SUBJECT (?:$AUXILIARY|$ACTION|need|expect|want|plan|start|finish)\b|(?:please )?$ACTION\b)""",
    )
    private val paragraphStart = english(
        """(?:${clauseStart.pattern}|the [a-z]+(?: [a-z]+){0,2} $AUXILIARY\b|(?:moving on|moving to|next up|that wraps up)\b)""",
    )
    private val literalParagraph = english("""\b(?:a|an|the|this|that|another|each|my|your|add|start|make|write|about)\z""")
    private val bullet = english("""\bbullet point(?=[ \t]+[a-z])""")
    private val bulletItem = english("""(?:please )?(?:$ACTION|save) +[a-z][a-z0-9 ’',-]{0,75}[.!?]?""")
    private val technical = english(
        """\A[ \t]*(?:(?:open|check|use|visit|email|read) +)?((?:https? colon slash slash $DOMAIN(?: slash $ATOM){0,5})|(?:$ATOM(?:(?: dot | underscore )$ATOM){0,2} at $DOMAIN)|(?:$ATOM(?: slash $ATOM){2,5})|(?:$ATOM(?: underscore $ATOM){1,4}))(?=\.?[ \t]*\z)""",
    )
    private val technicalSeparator = english(" (colon slash slash|slash|underscore|at|dot) ")
    private val reservedOperand = english(
        """\b(?:a|an|the|this|that|and|or|with|without|yes|no|underscore|slash|dot|at|colon|period|before|after|open|check|use|visit|email|read|meet|stay|work)\b""",
    )

    private data class Edit(val range: IntRange, val text: String)
    private data class Command(val kind: String, val anchors: List<List<String>>, val edits: List<Edit>)

    fun apply(raw: String, accepted: String, auto: Boolean): SpokenFormatting.Result? {
        if (!eligible(raw, auto) || !eligible(accepted, auto)) return null
        val source = commands(raw, auto)
        if (source.isEmpty()) return null
        val candidates = commands(accepted, auto).filter { candidate ->
            source.singleOrNull { it.kind == candidate.kind }?.anchors == candidate.anchors
        }
        val edits = candidates.flatMap(Command::edits).sortedBy { it.range.first }
        if (edits.isEmpty()) {
            // An exact reconstruction (apart from case and outer whitespace) is evidence for
            // protecting a period already rendered by cleanup. A suffix match alone is not.
            val explicitPeriod = source.singleOrNull()?.takeIf { it.kind == "period" }?.edits?.single()
            return if (explicitPeriod != null &&
                raw.replaceRange(explicitPeriod.range, ".").trim().equals(accepted.trim(), ignoreCase = true)
            ) SpokenFormatting.Result(accepted, true) else null
        }
        if (edits.zipWithNext().any { (a, b) -> a.range.last >= b.range.first }) return null
        val formatted = StringBuilder(accepted)
        for (edit in edits.asReversed()) formatted.replace(edit.range.first, edit.range.last + 1, edit.text)
        val output = formatted.toString()
        if (CleanupSemanticFidelity.checkNumeric(accepted, output) != null ||
            CleanupSemanticFidelity.checkSemantics(accepted, output) != null
        ) return null
        return SpokenFormatting.Result(output, candidates.any { it.kind == "period" })
    }

    private fun eligible(text: String, auto: Boolean): Boolean =
        text.length <= MAX_TEXT && !quoteOrWrapper.containsMatchIn(text) &&
            !reported.containsMatchIn(text) && (!auto || !foreignAuto.containsMatchIn(text))

    private fun commands(text: String, auto: Boolean): List<Command> = buildList {
        for ((kind, matches) in cues.findAll(text).groupBy { it.value.lowercase() }) {
            val match = matches.singleOrNull() ?: continue
            boundary(text, kind, match.range, auto)?.let(::add)
        }
        bulletList(text)?.let(::add)
        operand(text, auto)?.let(::add)
    }

    private fun boundary(text: String, kind: String, cue: IntRange, auto: Boolean): Command? {
        val before = text.substring(0, cue.first)
        val after = text.substring(cue.last + 1)
        // Require separation from operands and never consume authored ?, !, ellipses, etc.
        if (before.lastOrNull() !in listOf(' ', '\t')) return null
        var left = before.trimEnd(' ', '\t')
        val gap = if (kind == "new paragraph" && after.startsWith(',')) after.drop(1) else after.removePrefix(".")
        val right = gap.trimStart(' ', '\t')
        if (left.endsWith(',') && kind != "new paragraph") left = left.dropLast(1).trimEnd()
        val clauseStartIndex = sentenceBreak.findAll(left).lastOrNull()?.range?.last?.plus(1) ?: 0
        val previousClause = space.replace(left.substring(clauseStartIndex), " ").trimStart()
        val edit = when (kind) {
            "question mark" -> {
                if (!left.lastOrNull().isAsciiLetter() || right.isNotBlank() ||
                    !(if (auto) autoQuestion else question).matches(previousClause) ||
                    literalQuestion.containsMatchIn(previousClause)
                ) return null
                Edit(left.length until text.trimEnd().length, "?")
            }
            "period" -> {
                if (right.isNotBlank() || !period.matches(previousClause) || !left.lastOrNull().isAsciiLetter()) return null
                Edit(left.length until text.trimEnd().length, ".")
            }
            "comma" -> {
                if (!left.lastOrNull().isAsciiLetter() || after.firstOrNull() !in listOf(' ', '\t') ||
                    !commaIntro.matches(previousClause) || !clauseStart.matchesAt(right, 0)
                ) return null
                Edit(left.length until (text.length - right.length), ", ")
            }
            else -> {
                val hasBoundary = left.lastOrNull()?.let { it.isLetterOrDigit() || it in ".!?" } == true
                if (gap.firstOrNull() !in listOf(' ', '\t') ||
                    !paragraphStart.matchesAt(right, 0) || !hasBoundary ||
                    previousClause.count { it == ' ' } < 2 ||
                    literalParagraph.containsMatchIn(previousClause.trimEnd('.', '!', '?')) ||
                    ((left.last() !in ".!?" || auto) && !paragraphStart.matchesAt(previousClause, 0))
                ) return null
                Edit(left.length until (text.length - right.length), "\n\n")
            }
        }
        return Command(kind, anchors(before, after), listOf(edit))
    }

    private fun bulletList(text: String): Command? {
        val marks = bullet.findAll(text).toList()
        if (marks.size !in 2..6 || text.take(marks.first().range.first).isNotBlank()) return null
        val edits = marks.mapIndexed { index, mark ->
            val start = mark.range.last + 1
            val item = text.substring(start, marks.getOrNull(index + 1)?.range?.first ?: text.length).trim()
            if (!bulletItem.matches(item)) return null
            val nextWord = start + text.substring(start).takeWhile { it == ' ' || it == '\t' }.length
            val previousWordEnd = text.substring(0, mark.range.first).trimEnd().length
            Edit(previousWordEnd until nextWord, if (index == 0) "- " else "\n- ")
        }
        return Command("bullet list", marks.flatMap { mark ->
            anchors(text.substring(0, mark.range.first), text.substring(mark.range.last + 1))
        }, edits)
    }

    private fun operand(text: String, auto: Boolean): Command? {
        val match = technical.matchAt(text, 0) ?: return null
        val payload = match.groups[1] ?: return null
        val prefix = text.substring(0, payload.range.first).trim()
        val parts = technicalSeparator.split(payload.value)
        if (parts.any(reservedOperand::matches) || auto && prefix.isEmpty()) return null
        val rendered = technicalSeparator.replace(payload.value) {
            when (it.groupValues[1].lowercase()) {
                "colon slash slash" -> "://"
                "slash" -> "/"
                "underscore" -> "_"
                "at" -> "@"
                else -> "."
            }
        }
        return Command("operand", listOf(words(payload.value), words(prefix)), listOf(Edit(payload.range, rendered)))
    }

    private fun anchors(before: String, after: String): List<List<String>> =
        listOf(words(before.takeLast(64)).takeLast(2), words(after.take(64)).take(2))

    private fun words(text: String): List<String> = word.findAll(text).map { it.value.lowercase() }.toList()

    private fun Char?.isAsciiLetter(): Boolean = this != null && (this in 'a'..'z' || this in 'A'..'Z')

    private fun english(pattern: String) = Regex(pattern, RegexOption.IGNORE_CASE)
}
