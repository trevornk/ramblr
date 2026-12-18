package com.trevornk.ramblr

/** Shared deterministic quantity and wording checks for cloud and local cleanup (#432). */
internal object CleanupSemanticFidelity {
    fun checkNumeric(raw: String, output: String, allowDigitGrouping: Boolean = false): String? {
        val rawText = SpokenNumberNormalizer.normalize(normalizeApostrophes(raw)).text
        val outText = SpokenNumberNormalizer.normalize(normalizeApostrophes(output)).text
        val rawMentions = extractQuantities(rawText, allowDigitGrouping)
        val outMentions = extractQuantities(outText, allowDigitGrouping)

        if (rawMentions.isEmpty()) {
            if (outMentions.isEmpty()) return null
            // The normalizer leaves an ambiguous bare "one" in words.
            if (outMentions.size == 1 && outMentions[0].values == listOf("1") &&
                outMentions[0].unit == null && outMentions[0].operator == null && BARE_ONE.containsMatchIn(rawText)
            ) return null
            return "unexpected numeric value introduced in output"
        }
        if (outMentions.isEmpty()) return "spoken numeric value missing from output"

        val chains = buildCorrectionChains(rawText, rawMentions)
        // Each correction chain may appear verbatim or resolve to its final quantity. Retain a
        // path per output offset so multiple ambiguous chains do not cause exponential retries.
        var paths: Map<Int, Match?> = mapOf(0 to null)
        for (chain in chains) {
            val next = mutableMapOf<Int, Match?>()
            for ((offset, path) in paths) {
                val end = offset + chain.size
                if (end <= outMentions.size && chain.indices.all { chain[it].matches(outMentions[offset + it]) }) {
                    next.putIfAbsent(end, chain.indices.fold(path) { previous, i ->
                        Match(chain[i], outMentions[offset + i], previous)
                    })
                }
                if (chain.size > 1 && offset < outMentions.size) {
                    val final = chain.last()
                    val corrected = final.copy(unit = final.unit ?: chain.lastOrNull { it.unit != null }?.unit)
                    if (corrected.matches(outMentions[offset])) {
                        next.putIfAbsent(offset + 1, Match(final, outMentions[offset], path))
                    }
                }
            }
            if (next.isEmpty()) return "numeric sequence, multiplicity, or unit diverged"
            paths = next
        }
        val matched = paths[outMentions.size] ?: return "numeric sequence, multiplicity, or unit diverged"
        if (hasOperandSwap(matched)) return "numeric operand association swapped"
        return null
    }

    fun checkSemantics(raw: String, output: String): String? {
        val rawText = normalizeApostrophes(raw).lowercase()
        val outText = normalizeApostrophes(output).lowercase()
        if (hasNegationViolation(rawText, outText)) return "negation polarity or scope changed"
        if (hasUncertaintyViolation(rawText, outText)) return "uncertainty marker or alternative lost"
        return null
    }

    fun changesNegation(raw: String, output: String): Boolean =
        hasNegationViolation(normalizeApostrophes(raw).lowercase(), normalizeApostrophes(output).lowercase())

    private data class Quantity(
        val start: Int,
        val end: Int,
        val values: List<String>,
        val unit: String?,
        val operator: String?,
        val operand: String?,
        val singleDigit: Boolean,
    ) {
        fun matches(other: Quantity): Boolean =
            values == other.values && operator == other.operator && unitsCompatible(unit, other.unit)
    }

    private data class Match(val raw: Quantity, val output: Quantity, val previous: Match?)

    private fun extractQuantities(text: String, allowDigitGrouping: Boolean): List<Quantity> {
        val quantities = mutableListOf<Quantity>()
        for (match in QUANTITY.findAll(text)) {
            val token = match.value
            val start = match.range.first
            var end = match.range.last + 1
            val phone = token.any { !it.isDigit() } && NumericValueExtractor.isPhone(token)
            val clock = CLOCK.matchEntire(token)
            var operator = if (phone) null else precedingOperator(text, start)
            val values: List<String>
            var unit: String? = null

            if (phone) {
                values = listOf(token.filter(Char::isDigit))
            } else if (clock != null) {
                values = clock.groupValues.subList(1, 4).filter(String::isNotEmpty).map(::canonicalDigits)
                unit = UNIT_ALIASES[clock.groupValues[4].lowercase()]
            } else {
                var body = token
                if (body.startsWith('-') || body.startsWith('−')) {
                    operator = "neg"
                    body = body.drop(1)
                }
                CURRENCY_SYMBOLS[body.firstOrNull()]?.let {
                    unit = it
                    body = body.drop(1)
                }
                val number = NUMBER_BODY.find(body)?.value ?: continue
                unit = unit ?: UNIT_ALIASES[body.drop(number.length).lowercase()]
                values = listOf(canonicalDigits(number.replace(",", "")))
            }
            if (unit == null && !phone) {
                val after = AFTER_WORD.matchAt(text, end)
                unit = UNIT_ALIASES[after?.groupValues?.get(1)?.lowercase()?.trimEnd('.')]
                if (unit != null && after != null) {
                    end = after.range.last + 1
                    if (unit == "deg") {
                        val scale = AFTER_WORD.matchAt(text, end)
                        if (scale != null) {
                            TEMP_SCALES[scale.groupValues[1].lowercase()]?.let {
                                unit = it
                                end = scale.range.last + 1
                            }
                        }
                    }
                }
            }
            val operand = if (phone) null else extractOperand(text, start, end)
            quantities += Quantity(start, end, values, unit, operator, operand, token.length == 1 && token[0].isDigit())
        }
        return if (allowDigitGrouping) groupSpacedDigits(text, quantities) else quantities
    }

    private fun groupSpacedDigits(text: String, quantities: List<Quantity>): List<Quantity> = buildList {
        var index = 0
        while (index < quantities.size) {
            val first = quantities[index++]
            if (!first.singleDigit || first.unit != null) {
                add(first)
                continue
            }
            var last = first
            val digits = StringBuilder(first.values.single())
            while (index < quantities.size && last.unit == null) {
                val next = quantities[index]
                if (!next.singleDigit || next.operator != null ||
                    !text.substring(last.end, next.start).all(Char::isWhitespace)
                ) break
                digits.append(next.values.single())
                last = next
                index++
            }
            add(first.copy(end = last.end, values = listOf(canonicalDigits(digits.toString())),
                unit = last.unit, operand = last.operand))
        }
    }

    private fun buildCorrectionChains(text: String, quantities: List<Quantity>): List<List<Quantity>> {
        val chains = mutableListOf<MutableList<Quantity>>()
        for (quantity in quantities) {
            val previous = chains.lastOrNull()?.last()
            if (previous != null && isCorrectionBridge(text.substring(previous.end, quantity.start))) {
                chains.last() += quantity
            } else {
                chains += mutableListOf(quantity)
            }
        }
        return chains
    }

    private fun isCorrectionBridge(gap: String): Boolean {
        val parts = NUMERIC_CORRECTION_CUE.split(gap.lowercase())
        if (parts.size < 2 || !isCorrectionGlue(parts.first()) || !isCorrectionGlue(parts.last())) return false
        // A clock after "make it" can stay in words. Accept it as an intermediate reading only
        // between two explicit correction cues.
        return parts.subList(1, parts.lastIndex).all { part ->
            val words = WORD.findAll(part).map { it.value }.dropWhile { it in CORRECTION_GLUE }.toList()
            words.isEmpty() || CLOCK.matches(
                SpokenNumberNormalizer.normalize("at " + words.joinToString(" ")).text.removePrefix("at "),
            )
        }
    }

    private fun isCorrectionGlue(text: String): Boolean = WORD.findAll(text).all { it.value in CORRECTION_GLUE }

    private fun unitsCompatible(a: String?, b: String?): Boolean = when {
        a == b -> true
        a == "pound" && (b == "gbp" || b == "lb") -> true
        b == "pound" && (a == "gbp" || a == "lb") -> true
        else -> false
    }

    private fun hasOperandSwap(matched: Match): Boolean {
        val pairs = generateSequence(matched) { it.previous }.filter {
            it.raw.operand != null && it.output.operand != null && !stemsMatch(it.raw.operand, it.output.operand)
        }.toList()
        return pairs.any { changed ->
            generateSequence(matched) { it.previous }.any { other ->
                val otherOperand = other.raw.operand
                other !== changed && otherOperand != null && stemsMatch(otherOperand, changed.output.operand!!) &&
                    !stemsMatch(otherOperand, changed.raw.operand!!)
            }
        }
    }

    private fun hasNegationViolation(raw: String, output: String): Boolean {
        val (rawScopes, rawAll) = extractNegationScopes(SELF_CORRECTION_NEG_CUE.replace(raw, " "))
        val (outScopes, outAll) = extractNegationScopes(SELF_CORRECTION_NEG_CUE.replace(output, " "))
        if (rawScopes.size != outScopes.size) return true
        if (rawScopes.isEmpty()) return false

        val rawNegative = rawScopes.flatten().toSet()
        val outNegative = outScopes.flatten().toSet()
        if (rawScopes.any { scope -> scope.any { word -> outAll.any { stemsMatch(it, word) } } &&
                outScopes.none { candidate -> scope.any { word -> candidate.any { stemsMatch(it, word) } } }
            }
        ) return true

        val escaped = rawNegative.any { word ->
            outAll.any { stemsMatch(it, word) } && outNegative.none { stemsMatch(it, word) }
        }
        val entered = outNegative.any { word ->
            rawAll.any { stemsMatch(it, word) } && rawNegative.none { stemsMatch(it, word) }
        }
        return escaped && entered
    }

    private fun extractNegationScopes(text: String): Pair<List<Set<String>>, Set<String>> {
        val tokens = CLAUSE_OR_WORD.findAll(text).map { it.value }.toList()
        val scopes = mutableListOf<Set<String>>()
        val allContent = tokens.filter { isContentWord(it) && !isNegationToken(it) }.toSet()
        for (index in tokens.indices) {
            if (!isNegationToken(tokens[index])) continue
            val after = tokens.asSequence().drop(index + 1).takeWhile { !isClauseBreak(it) }
                .filter { isContentWord(it) && !isNegationToken(it) }.take(5).toSet()
            scopes += after.ifEmpty {
                (index - 1 downTo 0).asSequence().map { tokens[it] }.takeWhile { !isClauseBreak(it) }
                    .filter { isContentWord(it) && !isNegationToken(it) }.take(2).toSet()
            }
        }
        return scopes to allContent
    }

    private fun hasUncertaintyViolation(raw: String, output: String): Boolean {
        if (hasUncertaintyMarker(raw) && !hasUncertaintyMarker(output) && '~' !in output) return true
        val rawNorm = SpokenNumberNormalizer.normalize(raw).text
        val outNorm = SpokenNumberNormalizer.normalize(output).text
        val alternatives = extractAlternatives(SELF_CORRECTION_NEG_CUE.replace(rawNorm, " "))
        if (alternatives.isEmpty()) return false
        val outTokens = WORD_OR_NUM.findAll(outNorm).map { it.value }.toSet()
        val hasDisjunction = DISJUNCTION_MARKER.containsMatchIn(outNorm) ||
            UNCERTAINTY_WORD.findAll(output).count() >= 2
        return !hasDisjunction || alternatives.any { (left, right) ->
            outTokens.none { tokenMatch(it, left) } || outTokens.none { tokenMatch(it, right) }
        }
    }

    private fun hasUncertaintyMarker(text: String): Boolean =
        UNCERTAINTY_WORD.containsMatchIn(text) ||
            UNCERTAINTY_PHRASE.containsMatchIn(text) ||
            APPROX_NUMBER.containsMatchIn(text) ||
            MODAL_MAY.containsMatchIn(MONTH_MAY.replace(text, " "))

    private fun extractAlternatives(text: String): List<Pair<String, String>> {
        val tokens = CLAUSE_OR_WORD.findAll(text).map { it.value }.toList()
        return buildList {
            for (i in 1 until tokens.lastIndex) {
                if (tokens[i] != "or" || tokens[i + 1] in NON_ALT_AFTER_OR) continue
                val left = (i - 1 downTo maxOf(0, i - 3)).asSequence().map { tokens[it] }
                    .takeWhile { !isClauseBreak(it) }.firstOrNull(::isAltToken)
                val right = (i + 1..minOf(tokens.lastIndex, i + 3)).asSequence().map { tokens[it] }
                    .takeWhile { !isClauseBreak(it) }.firstOrNull(::isAltToken)
                if (left != null && right != null && !tokenMatch(left, right)) add(left to right)
            }
        }
    }

    private fun normalizeApostrophes(text: String): String = text.replace('’', '\'').replace('‘', '\'')

    private fun canonicalDigits(raw: String): String {
        val stripped = raw.trimStart('0')
        return when {
            stripped.isEmpty() -> "0"
            stripped.startsWith(".") -> "0$stripped"
            else -> stripped
        }
    }

    private fun precedingOperator(text: String, start: Int): String? {
        val prefix = text.substring(maxOf(0, start - 24), start).trimEnd().lowercase()
        return OPERATORS.firstOrNull { (pattern, _) -> pattern.containsMatchIn(prefix) }?.second
    }

    private fun extractOperand(text: String, start: Int, end: Int): String? {
        val after = text.substring(end, minOf(text.length, end + 32)).takeWhile { it !in ",.;:!?\n" }
        val afterWords = WORD.findAll(after.lowercase()).map { it.value }.take(2)
        val following = afterWords.takeWhile { it !in CLAUSE_BREAK_WORDS && it !in PREPOSITIONS }
            .firstOrNull { it !in OPERAND_STOP && it !in UNIT_ALIASES }
        if (following != null) return following
        val before = text.substring(maxOf(0, start - 32), start).takeLastWhile { it !in ",.;:!?\n" }
        return WORD.findAll(before.lowercase()).map { it.value }.toList().asReversed().take(3)
            .takeWhile { it !in CLAUSE_BREAK_WORDS }
            .firstOrNull { it !in OPERAND_STOP && it !in PREPOSITIONS && it !in UNIT_ALIASES }
    }

    private fun isNegationToken(word: String): Boolean =
        word in NEGATION_WORDS || word.endsWith("n't") || word in APOSTROPHE_LESS_NEG

    private fun isClauseBreak(token: String): Boolean =
        token in CLAUSE_BREAK_WORDS || token.all { !it.isLetterOrDigit() }

    private fun isContentWord(token: String): Boolean =
        token.length > 1 && token[0].isLetter() && token !in STOP_WORDS

    private fun isAltToken(token: String): Boolean =
        (token.any(Char::isDigit) || isContentWord(token)) &&
            token !in NON_ALT_AFTER_OR && !UNCERTAINTY_WORD.matches(token)

    private fun stemsMatch(a: String, b: String): Boolean =
        a == b || (a.length >= 4 && b.length >= 4 && a.take(4) == b.take(4))

    private fun tokenMatch(a: String, b: String): Boolean =
        if (a.any(Char::isDigit) && b.any(Char::isDigit)) canonicalDigits(a) == canonicalDigits(b) else stemsMatch(a, b)

    private const val CLOCK_BODY = "(\\d{1,2}):(\\d{2})(?::(\\d{2}))?(am|pm)?"
    private val CLOCK = Regex(CLOCK_BODY, RegexOption.IGNORE_CASE)
    private val NUMBER_BODY = Regex("\\d+(?:,\\d{3})*(?:\\.\\d+)?")
    private val QUANTITY = Regex(
        "(?<![\\p{L}\\d+(−\\$€£¥-])${NumericValueExtractor.PHONE_BODY}(?![\\p{L}\\d%,]|\\.\\d)|" +
            "(?<![\\p{L}\\d])$CLOCK_BODY(?![\\p{L}\\d])|" +
            "(?<![\\p{L}\\d])[-−]?[\$€£¥]?\\d+(?:,\\d{3})*(?:\\.\\d+)?" +
            "(?:(?:st|nd|rd|th)|°[cfk]|%|¢|" +
            "(?:msecs?|secs?|mins?|hrs?|km/h|km|cm|mm|kg|mg|ft|mi|yds?|lbs?|oz|ml|kb|mb|gb|tb|" +
            "kbps|mbps|gbps|khz|mhz|ghz|hz|px|am|pm|mph|kph|fps|rpm|ns|us|µs|μs|ms|s|m|g|l|h|b))?(?![\\p{L}\\d])",
        RegexOption.IGNORE_CASE,
    )
    private val AFTER_WORD = Regex("\\s+([a-zµμ°%¢]+(?:\\.[a-z]+\\.?|/h)?)", RegexOption.IGNORE_CASE)
    private val BARE_ONE = Regex("\\bone\\b", RegexOption.IGNORE_CASE)
    private val WORD = Regex("[a-z]+(?:'[a-z]+)?")
    private val WORD_OR_NUM = Regex("[a-z0-9]+(?:\\.[0-9]+)?")
    private val CLAUSE_OR_WORD = Regex("[a-z0-9]+(?:'[a-z]+)?|[,.;:!?—]")

    private val OPERATORS = listOf(
        Regex("(?:\\bat least|>=|≥)$") to "ge",
        Regex("(?:\\bat most|<=|≤)$") to "le",
        Regex("(?:\\b(?:more than|greater than|over|above)|>)$") to "gt",
        Regex("(?:\\b(?:less than|fewer than|under|below)|<)$") to "lt",
        Regex("(?:\\b(?:minus|negative)|[−-])$") to "neg",
        Regex("(?:\\bplus|\\+)$") to "pos",
    )
    private val SELF_CORRECTION_NEG_CUE = Regex(
        "\\b(no,?\\s+sorry|no,?\\s+wait|wait,?\\s+no|sorry,?\\s+no|scratch that|never ?mind|or rather)\\b",
    )
    private val NUMERIC_CORRECTION_CUE = Regex(
        "${SELF_CORRECTION_NEG_CUE.pattern}|\\b(sorry,? (?:i )?mean[t]?|i meant|" +
            "actually,? (?:make|let'?s make|change)|make (?:that|it)|correction)\\b|" +
            "(?:^|[,.;:!?]\\s*)(?:no|sorry|wait)(?=\\s*[,.;:!?]|\\s*$)",
    )
    private val CORRECTION_GLUE = setOf("at", "to", "the", "it", "is", "about", "around", "um", "uh")
    private val UNCERTAINTY_WORD = Regex(
        "\\b(maybe|perhaps|probably|possibly|likely|unlikely|might|unsure|uncertain|roughly|" +
            "approximately|approx|presumably|supposedly|apparently|potentially|tentatively|whether)\\b",
    )
    private val UNCERTAINTY_PHRASE = Regex(
        "\\b(not sure|not certain|i think|i guess|i suppose|i believe|hard to say|or so|could be|may be|might be)\\b",
    )
    private val APPROX_NUMBER = Regex(
        "\\b(around|about)\\s+(?:[\$€£¥]?\\d+|one|two|three|four|five|six|seven|eight|nine|ten|" +
            "eleven|twelve|fifteen|twenty|thirty|forty|fifty|sixty|seventy|eighty|ninety|hundred|thousand|million|noon|midnight)\\b",
    )
    private val MODAL_MAY = Regex("\\bmay\\b")
    private val MONTH_MAY = Regex(
        "\\b(in|on|by|until|before|after|during|next|last|of)\\s+may\\b|" +
            "\\bmay\\s+(?:\\d+|first|second|third|fourth|fifth)\\b",
    )
    private val DISJUNCTION_MARKER = Regex("\\bor\\b|/|\\bvs\\.?\\b|\\bversus\\b")

    private val CURRENCY_SYMBOLS = mapOf('$' to "usd", '€' to "eur", '£' to "gbp", '¥' to "jpy")
    private val TEMP_SCALES = mapOf("celsius" to "c", "fahrenheit" to "f", "kelvin" to "k")
    private val UNIT_ALIASES = mapOf(
        "dollar" to "usd", "dollars" to "usd", "usd" to "usd", "buck" to "usd", "bucks" to "usd",
        "cent" to "cent", "cents" to "cent", "¢" to "cent",
        "euro" to "eur", "euros" to "eur", "eur" to "eur",
        "gbp" to "gbp", "pound" to "pound", "pounds" to "pound", "yen" to "jpy", "jpy" to "jpy",
        "%" to "pct", "percent" to "pct", "percentage" to "pct", "percentages" to "pct",
        "ns" to "ns", "nanosecond" to "ns", "nanoseconds" to "ns",
        "us" to "us", "µs" to "us", "μs" to "us", "microsecond" to "us", "microseconds" to "us",
        "ms" to "ms", "msec" to "ms", "msecs" to "ms", "millisecond" to "ms", "milliseconds" to "ms",
        "s" to "s", "sec" to "s", "secs" to "s", "second" to "s", "seconds" to "s",
        "min" to "min", "mins" to "min", "minute" to "min", "minutes" to "min",
        "h" to "hr", "hr" to "hr", "hrs" to "hr", "hour" to "hr", "hours" to "hr",
        "day" to "day", "days" to "day", "wk" to "wk", "wks" to "wk", "week" to "wk", "weeks" to "wk",
        "mo" to "mo", "mos" to "mo", "month" to "mo", "months" to "mo", "yr" to "yr", "yrs" to "yr",
        "year" to "yr", "years" to "yr", "am" to "am", "a.m" to "am", "pm" to "pm", "p.m" to "pm",
        "b" to "byte", "byte" to "byte", "bytes" to "byte",
        "kb" to "kb", "kilobyte" to "kb", "kilobytes" to "kb",
        "mb" to "mb", "megabyte" to "mb", "megabytes" to "mb",
        "gb" to "gb", "gigabyte" to "gb", "gigabytes" to "gb",
        "tb" to "tb", "terabyte" to "tb", "terabytes" to "tb",
        "kbps" to "kbps", "mbps" to "mbps", "gbps" to "gbps",
        "hz" to "hz", "hertz" to "hz", "khz" to "khz", "mhz" to "mhz", "ghz" to "ghz",
        "mm" to "mm", "millimeter" to "mm", "millimeters" to "mm", "millimetre" to "mm", "millimetres" to "mm",
        "cm" to "cm", "centimeter" to "cm", "centimeters" to "cm", "centimetre" to "cm", "centimetres" to "cm",
        "m" to "m", "meter" to "m", "meters" to "m", "metre" to "m", "metres" to "m",
        "km" to "km", "kilometer" to "km", "kilometers" to "km", "kilometre" to "km", "kilometres" to "km",
        "inch" to "in", "inches" to "in", "ft" to "ft", "foot" to "ft", "feet" to "ft",
        "yd" to "yd", "yds" to "yd", "yard" to "yd", "yards" to "yd", "mi" to "mi", "mile" to "mi", "miles" to "mi",
        "mg" to "mg", "milligram" to "mg", "milligrams" to "mg", "g" to "g", "gram" to "g", "grams" to "g",
        "kg" to "kg", "kilogram" to "kg", "kilograms" to "kg", "kilo" to "kg", "kilos" to "kg",
        "oz" to "oz", "ounce" to "oz", "ounces" to "oz", "lb" to "lb", "lbs" to "lb",
        "ml" to "ml", "milliliter" to "ml", "milliliters" to "ml", "millilitre" to "ml", "millilitres" to "ml",
        "l" to "l", "liter" to "l", "liters" to "l", "litre" to "l", "litres" to "l",
        "gal" to "gal", "gallon" to "gal", "gallons" to "gal",
        "°" to "deg", "deg" to "deg", "degree" to "deg", "degrees" to "deg",
        "°c" to "c", "celsius" to "c", "°f" to "f", "fahrenheit" to "f", "°k" to "k", "kelvin" to "k",
        "px" to "px", "pixel" to "px", "pixels" to "px",
        "mph" to "mph", "kph" to "kph", "km/h" to "kph", "fps" to "fps", "rpm" to "rpm",
    )
    private val NEGATION_WORDS = setOf(
        "not", "no", "never", "none", "nothing", "nobody", "nowhere", "neither", "nor", "cannot", "without",
    )
    private val APOSTROPHE_LESS_NEG = setOf(
        "dont", "doesnt", "didnt", "cant", "wont", "wouldnt", "couldnt", "shouldnt",
        "isnt", "arent", "wasnt", "werent", "havent", "hasnt", "hadnt", "mustnt", "aint",
    )
    private val CLAUSE_BREAK_WORDS = setOf(
        "but", "however", "although", "though", "whereas", "while", "yet", "and", "or", "so", "because", "if", "when", "then",
    )
    private val PREPOSITIONS = setOf(
        "in", "at", "on", "to", "for", "by", "with", "from", "of", "into", "over", "under", "about", "around",
    )
    private val OPERAND_STOP = setOf(
        "the", "a", "an", "is", "are", "was", "were", "be", "been", "this", "that", "these", "those",
        "my", "your", "his", "her", "our", "their", "its", "more", "less", "than", "least", "most",
        "only", "just", "all", "some", "any", "each", "every", "other", "another",
    )
    private val NON_ALT_AFTER_OR = setOf("so", "something", "anything", "whatever", "else", "not", "rather")
    private val STOP_WORDS = OPERAND_STOP + PREPOSITIONS + CLAUSE_BREAK_WORDS + setOf(
        "i", "you", "he", "she", "we", "they", "me", "him", "us", "them", "it", "do", "does", "did",
        "have", "has", "had", "can", "could", "will", "would", "should", "shall", "may", "might", "must",
        "am", "im", "ive", "ill", "id", "youre", "weve", "theyre", "thats", "theres", "here", "there",
        "very", "really", "too", "also", "um", "uh", "er", "ah", "hmm", "like", "okay", "ok", "well", "yeah", "actually",
    )
}
