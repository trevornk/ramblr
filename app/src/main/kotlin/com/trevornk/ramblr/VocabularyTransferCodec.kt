package com.trevornk.ramblr

import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction

// Same serialized width as a generated correction ID.
private const val SIZING_ID = "00000000-0000-0000-0000-000000000000"

internal data class PortableCorrectionRule(
    val heard: String,
    val intended: String,
    val targetPackage: String? = null,
) {
    fun asMapping(id: String) = CorrectionMapping(id, heard, intended, targetPackage)
}

internal data class VocabularyTransferDocument(
    val version: Int = VocabularyTransferCodec.FORMAT_VERSION,
    val terms: List<String>,
    val corrections: List<PortableCorrectionRule>,
)

internal data class TransferLimits(
    val maxPayloadBytes: Int = DEFAULT_MAX_PAYLOAD_BYTES,
    val maxTerms: Int = DEFAULT_MAX_TERMS,
    val maxTermLength: Int = DEFAULT_MAX_TERM_LENGTH,
    val maxTermsBytes: Int = DEFAULT_MAX_TERMS_BYTES,
    val maxCorrections: Int = CorrectionMappingValidation.MAX_ENTRIES,
    val maxCorrectionBytes: Int = DEFAULT_MAX_CORRECTION_BYTES,
) {
    init {
        require(maxPayloadBytes > 0)
        require(maxTerms >= 0)
        require(maxTermLength > 0)
        require(maxTermsBytes >= 0)
        require(maxCorrections in 1..CorrectionMappingValidation.MAX_ENTRIES)
        require(maxCorrectionBytes > 0)
    }

    companion object {
        const val DEFAULT_MAX_PAYLOAD_BYTES = 512 * 1024
        const val DEFAULT_MAX_TERMS = 1_000
        const val DEFAULT_MAX_TERM_LENGTH = 120
        const val DEFAULT_MAX_TERMS_BYTES = 128 * 1024
        const val DEFAULT_MAX_CORRECTION_BYTES = 512 * 1024
        val DEFAULT = TransferLimits()
    }
}

internal enum class TransferCodecError {
    PAYLOAD_TOO_LARGE,
    INVALID_UTF8,
    MALFORMED_JSON,
    DUPLICATE_KEY,
    UNKNOWN_FIELD,
    MISSING_FIELD,
    INVALID_TYPE,
    UNSUPPORTED_VERSION,
    INVALID_TERM,
    INVALID_SCOPE,
    INVALID_CORRECTION,
    OVER_LIMIT,
}

internal sealed interface TransferDecodeResult {
    data class Valid(val document: VocabularyTransferDocument) : TransferDecodeResult
    data class Invalid(
        val error: TransferCodecError,
        val detail: String,
        val validationError: CorrectionValidationError? = null,
    ) : TransferDecodeResult
}

internal sealed interface TransferEncodeResult {
    data class Encoded(val bytes: ByteArray) : TransferEncodeResult {
        override fun equals(other: Any?): Boolean =
            this === other || (other is Encoded && bytes.contentEquals(other.bytes))
        override fun hashCode(): Int = bytes.contentHashCode()
    }

    data class Failed(val error: TransferCodecError, val detail: String) : TransferEncodeResult
}

/**
 * Strict, bounded JSON v1 codec for portable vocabulary terms and confirmed correction rules.
 * Internal rule IDs are never serialized or accepted on disk.
 */
internal object VocabularyTransferCodec {
    const val FORMAT_VERSION = 1
    private const val MAX_JSON_DEPTH = 8

    private const val KEY_VERSION = "version"
    private const val KEY_TERMS = "terms"
    private const val KEY_CORRECTIONS = "corrections"
    private const val KEY_HEARD = "heard"
    private const val KEY_INTENDED = "intended"
    private const val KEY_TARGET_PACKAGE = "targetPackage"

    private val TOP_LEVEL_KEYS = setOf(KEY_VERSION, KEY_TERMS, KEY_CORRECTIONS)
    private val CORRECTION_KEYS = setOf(KEY_HEARD, KEY_INTENDED, KEY_TARGET_PACKAGE)

    fun encode(
        terms: List<String>,
        corrections: List<CorrectionMapping>,
        limits: TransferLimits = TransferLimits.DEFAULT,
    ): TransferEncodeResult {
        if (terms.size > limits.maxTerms) {
            return TransferEncodeResult.Failed(TransferCodecError.OVER_LIMIT, "Too many terms")
        }
        val canonicalTerms = ArrayList<String>(terms.size)
        val seenTerms = HashSet<String>()
        for (raw in terms) {
            val validated = validateTerm(raw, limits.maxTermLength)
                ?: return TransferEncodeResult.Failed(TransferCodecError.INVALID_TERM, "Invalid term")
            if (seenTerms.add(validated.lowercase())) {
                canonicalTerms += validated
            }
        }
        if (VocabularyTerms.serialize(canonicalTerms).toByteArray(Charsets.UTF_8).size > limits.maxTermsBytes) {
            return TransferEncodeResult.Failed(TransferCodecError.OVER_LIMIT, "Terms exceed size limit")
        }

        if (corrections.size > limits.maxCorrections) {
            return TransferEncodeResult.Failed(TransferCodecError.OVER_LIMIT, "Too many corrections")
        }
        val portableRules = ArrayList<PortableCorrectionRule>(corrections.size)
        for (rule in corrections) {
            val validated = validateRule(rule.heard, rule.intended, rule.targetPackage)
            if (validated is RuleValidation.Invalid) {
                return TransferEncodeResult.Failed(validated.error, validated.detail)
            }
            portableRules += (validated as RuleValidation.Valid).rule
        }

        if (correctionBytes(portableRules) > limits.maxCorrectionBytes) {
            return TransferEncodeResult.Failed(TransferCodecError.OVER_LIMIT, "Corrections exceed size limit")
        }
        val json = buildString {
            append("{\"version\":")
            append(FORMAT_VERSION)
            append(",\"terms\":[")
            canonicalTerms.forEachIndexed { index, term ->
                if (index > 0) append(',')
                appendJsonString(term)
            }
            append("],\"corrections\":[")
            portableRules.forEachIndexed { index, rule ->
                if (index > 0) append(',')
                append("{\"heard\":")
                appendJsonString(rule.heard)
                append(",\"intended\":")
                appendJsonString(rule.intended)
                append(",\"targetPackage\":")
                if (rule.targetPackage == null) append("null") else appendJsonString(rule.targetPackage)
                append('}')
            }
            append("]}")
        }
        val bytes = json.toByteArray(Charsets.UTF_8)
        if (bytes.size > limits.maxPayloadBytes) {
            return TransferEncodeResult.Failed(TransferCodecError.PAYLOAD_TOO_LARGE, "Payload exceeds size limit")
        }
        return TransferEncodeResult.Encoded(bytes)
    }

    fun decode(
        bytes: ByteArray,
        limits: TransferLimits = TransferLimits.DEFAULT,
    ): TransferDecodeResult {
        if (bytes.size > limits.maxPayloadBytes) {
            return TransferDecodeResult.Invalid(
                TransferCodecError.PAYLOAD_TOO_LARGE,
                "Payload exceeds ${limits.maxPayloadBytes} bytes",
            )
        }
        val text = try {
            Charsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(bytes))
                .toString()
        } catch (_: CharacterCodingException) {
            return TransferDecodeResult.Invalid(TransferCodecError.INVALID_UTF8, "Input is not valid UTF-8")
        }

        val root = try {
            StrictJsonParser(text, MAX_JSON_DEPTH).parseRoot()
        } catch (e: StrictJsonException) {
            return TransferDecodeResult.Invalid(e.error, e.message ?: "Malformed JSON")
        }

        val rootObj = root as? JsonValue.Obj
            ?: return TransferDecodeResult.Invalid(TransferCodecError.INVALID_TYPE, "Root must be a JSON object")

        validateKeys(rootObj.entries.keys, TOP_LEVEL_KEYS)?.let { return it }

        val versionVal = rootObj.entries[KEY_VERSION]
        if (versionVal !is JsonValue.IntNum) {
            return TransferDecodeResult.Invalid(TransferCodecError.INVALID_TYPE, "'version' must be an integer")
        }
        if (versionVal.value != FORMAT_VERSION) {
            return TransferDecodeResult.Invalid(
                TransferCodecError.UNSUPPORTED_VERSION,
                "Unsupported version: ${versionVal.value}",
            )
        }

        val termsArr = rootObj.entries[KEY_TERMS] as? JsonValue.Arr
            ?: return TransferDecodeResult.Invalid(TransferCodecError.INVALID_TYPE, "'terms' must be an array")
        if (termsArr.items.size > limits.maxTerms) {
            return TransferDecodeResult.Invalid(TransferCodecError.OVER_LIMIT, "Too many terms")
        }
        val terms = ArrayList<String>(termsArr.items.size)
        for ((index, item) in termsArr.items.withIndex()) {
            val raw = (item as? JsonValue.Str)?.value
                ?: return TransferDecodeResult.Invalid(
                    TransferCodecError.INVALID_TYPE,
                    "terms[$index] must be a string",
                )
            val canonical = validateTerm(raw, limits.maxTermLength)
                ?: return TransferDecodeResult.Invalid(
                    if (raw.length > limits.maxTermLength) TransferCodecError.OVER_LIMIT else TransferCodecError.INVALID_TERM,
                    "Invalid term at index $index",
                )
            terms += canonical
        }
        if (VocabularyTerms.serialize(terms).toByteArray(Charsets.UTF_8).size > limits.maxTermsBytes) {
            return TransferDecodeResult.Invalid(TransferCodecError.OVER_LIMIT, "Terms exceed size limit")
        }

        val correctionsArr = rootObj.entries[KEY_CORRECTIONS] as? JsonValue.Arr
            ?: return TransferDecodeResult.Invalid(TransferCodecError.INVALID_TYPE, "'corrections' must be an array")
        if (correctionsArr.items.size > limits.maxCorrections) {
            return TransferDecodeResult.Invalid(TransferCodecError.OVER_LIMIT, "Too many corrections")
        }
        val corrections = ArrayList<PortableCorrectionRule>(correctionsArr.items.size)
        for ((index, item) in correctionsArr.items.withIndex()) {
            val obj = item as? JsonValue.Obj
                ?: return TransferDecodeResult.Invalid(
                    TransferCodecError.INVALID_TYPE,
                    "corrections[$index] must be an object",
                )
            validateKeys(obj.entries.keys, CORRECTION_KEYS)?.let { return it }

            val heard = (obj.entries[KEY_HEARD] as? JsonValue.Str)?.value
                ?: return TransferDecodeResult.Invalid(
                    TransferCodecError.INVALID_TYPE,
                    "corrections[$index].heard must be a string",
                )
            val intended = (obj.entries[KEY_INTENDED] as? JsonValue.Str)?.value
                ?: return TransferDecodeResult.Invalid(
                    TransferCodecError.INVALID_TYPE,
                    "corrections[$index].intended must be a string",
                )
            val targetPackage = when (val scopeVal = obj.entries[KEY_TARGET_PACKAGE]) {
                is JsonValue.Null -> null
                is JsonValue.Str -> scopeVal.value
                else -> return TransferDecodeResult.Invalid(
                    TransferCodecError.INVALID_TYPE,
                    "corrections[$index].targetPackage must be a string or null",
                )
            }
            when (val validated = validateRule(heard, intended, targetPackage)) {
                is RuleValidation.Invalid -> return TransferDecodeResult.Invalid(
                    validated.error,
                    "corrections[$index]: ${validated.detail}",
                    validated.validationError,
                )
                is RuleValidation.Valid -> corrections += validated.rule
            }
        }

        if (correctionBytes(corrections) > limits.maxCorrectionBytes) {
            return TransferDecodeResult.Invalid(TransferCodecError.OVER_LIMIT, "Corrections exceed size limit")
        }
        return TransferDecodeResult.Valid(
            VocabularyTransferDocument(
                version = FORMAT_VERSION,
                terms = terms,
                corrections = corrections,
            ),
        )
    }

    private fun correctionBytes(rules: List<PortableCorrectionRule>): Int =
        VocabularyTransferPlanner.estimateStoreJsonlBytes(rules.map { it.asMapping(SIZING_ID) })

    private fun validateTerm(raw: String, maxLength: Int = TransferLimits.DEFAULT_MAX_TERM_LENGTH): String? {
        if (raw.length > maxLength) return null
        if (!isSingleLineUtf8(raw)) return null
        val trimmed = raw.trim()
        return trimmed.takeIf(String::isNotEmpty)
    }

    private sealed interface RuleValidation {
        data class Valid(val rule: PortableCorrectionRule) : RuleValidation
        data class Invalid(
            val error: TransferCodecError,
            val detail: String,
            val validationError: CorrectionValidationError? = null,
        ) : RuleValidation
    }

    private fun validateRule(
        heard: String,
        intended: String,
        targetPackage: String?,
    ): RuleValidation {
        // Scope must be null or an exact syntactically valid Android package; never broaden empty/padded strings to null.
        if (targetPackage != null && (targetPackage.isEmpty() || targetPackage != targetPackage.trim())) {
            return RuleValidation.Invalid(
                TransferCodecError.INVALID_SCOPE,
                "Invalid targetPackage",
                CorrectionValidationError.INVALID_TARGET_PACKAGE,
            )
        }
        return when (val check = CorrectionMappingValidation.validate(heard, intended, targetPackage)) {
            is CorrectionValidationResult.Invalid -> {
                val codecError = if (check.error == CorrectionValidationError.INVALID_TARGET_PACKAGE) {
                    TransferCodecError.INVALID_SCOPE
                } else {
                    TransferCodecError.INVALID_CORRECTION
                }
                RuleValidation.Invalid(codecError, check.error.name, check.error)
            }
            is CorrectionValidationResult.Valid ->
                RuleValidation.Valid(PortableCorrectionRule(check.heard, check.intended, check.targetPackage))
        }
    }

    private fun validateKeys(actual: Set<String>, expected: Set<String>): TransferDecodeResult.Invalid? {
        for (key in actual) {
            if (key !in expected) {
                return TransferDecodeResult.Invalid(TransferCodecError.UNKNOWN_FIELD, "Unknown field")
            }
        }
        for (key in expected) {
            if (key !in actual) {
                return TransferDecodeResult.Invalid(TransferCodecError.MISSING_FIELD, "Missing field '$key'")
            }
        }
        return null
    }

    private fun isSingleLineUtf8(text: String): Boolean =
        text.none { it.isISOControl() || it == '\u2028' || it == '\u2029' } &&
            Charsets.UTF_8.newEncoder().canEncode(text)

    private fun StringBuilder.appendJsonString(value: String) {
        append('"')
        for (ch in value) {
            when (ch) {
                '"' -> append("\\\"")
                '\\' -> append("\\\\")
                '\b' -> append("\\b")
                '\u000C' -> append("\\f")
                '\n' -> append("\\n")
                '\r' -> append("\\r")
                '\t' -> append("\\t")
                else -> if (ch.code < 0x20) {
                    append("\\u")
                    append(ch.code.toString(16).padStart(4, '0'))
                } else {
                    append(ch)
                }
            }
        }
        append('"')
    }
}

private sealed interface JsonValue {
    data class Obj(val entries: LinkedHashMap<String, JsonValue>) : JsonValue
    data class Arr(val items: List<JsonValue>) : JsonValue
    data class Str(val value: String) : JsonValue
    data class IntNum(val value: Int) : JsonValue
    data object OtherNum : JsonValue
    data object Bool : JsonValue
    data object Null : JsonValue
}

private class StrictJsonException(val error: TransferCodecError, message: String) : RuntimeException(message)

/** Minimal RFC 8259 parser enforcing explicit types, depth bounds, valid surrogates, and duplicate-key rejection. */
private class StrictJsonParser(
    private val input: String,
    private val maxDepth: Int,
) {
    private var pos = 0

    fun parseRoot(): JsonValue {
        skipWs()
        if (pos >= input.length) throw StrictJsonException(TransferCodecError.MALFORMED_JSON, "Empty JSON")
        val value = parseValue(0)
        skipWs()
        if (pos != input.length) throw StrictJsonException(TransferCodecError.MALFORMED_JSON, "Trailing data")
        return value
    }

    private fun parseValue(depth: Int): JsonValue {
        if (depth > maxDepth) throw StrictJsonException(TransferCodecError.MALFORMED_JSON, "Nesting too deep")
        skipWs()
        if (pos >= input.length) throw StrictJsonException(TransferCodecError.MALFORMED_JSON, "Unexpected EOF")
        return when (input[pos]) {
            '{' -> parseObject(depth + 1)
            '[' -> parseArray(depth + 1)
            '"' -> JsonValue.Str(parseString())
            't' -> expectLiteral("true", JsonValue.Bool)
            'f' -> expectLiteral("false", JsonValue.Bool)
            'n' -> expectLiteral("null", JsonValue.Null)
            '-', in '0'..'9' -> parseNumber()
            else -> throw StrictJsonException(TransferCodecError.MALFORMED_JSON, "Unexpected token at $pos")
        }
    }

    private fun parseObject(depth: Int): JsonValue.Obj {
        pos++ // '{'
        skipWs()
        val map = LinkedHashMap<String, JsonValue>()
        if (pos < input.length && input[pos] == '}') {
            pos++
            return JsonValue.Obj(map)
        }
        while (true) {
            skipWs()
            if (pos >= input.length || input[pos] != '"') {
                throw StrictJsonException(TransferCodecError.MALFORMED_JSON, "Expected string key at $pos")
            }
            val key = parseString()
            if (map.containsKey(key)) {
                throw StrictJsonException(TransferCodecError.DUPLICATE_KEY, "Duplicate key")
            }
            skipWs()
            if (pos >= input.length || input[pos] != ':') {
                throw StrictJsonException(TransferCodecError.MALFORMED_JSON, "Expected ':' at $pos")
            }
            pos++
            map[key] = parseValue(depth)
            skipWs()
            if (pos >= input.length) throw StrictJsonException(TransferCodecError.MALFORMED_JSON, "Unterminated object")
            when (input[pos]) {
                ',' -> pos++
                '}' -> {
                    pos++
                    return JsonValue.Obj(map)
                }
                else -> throw StrictJsonException(TransferCodecError.MALFORMED_JSON, "Expected ',' or '}' at $pos")
            }
        }
    }

    private fun parseArray(depth: Int): JsonValue.Arr {
        pos++ // '['
        skipWs()
        val list = ArrayList<JsonValue>()
        if (pos < input.length && input[pos] == ']') {
            pos++
            return JsonValue.Arr(list)
        }
        while (true) {
            list += parseValue(depth)
            skipWs()
            if (pos >= input.length) throw StrictJsonException(TransferCodecError.MALFORMED_JSON, "Unterminated array")
            when (input[pos]) {
                ',' -> pos++
                ']' -> {
                    pos++
                    return JsonValue.Arr(list)
                }
                else -> throw StrictJsonException(TransferCodecError.MALFORMED_JSON, "Expected ',' or ']' at $pos")
            }
        }
    }

    private fun parseString(): String {
        pos++ // '"'
        val sb = StringBuilder()
        while (pos < input.length) {
            val ch = input[pos++]
            when {
                ch == '"' -> return sb.toString()
                ch == '\\' -> {
                    if (pos >= input.length) throw StrictJsonException(TransferCodecError.MALFORMED_JSON, "Unterminated escape")
                    when (val esc = input[pos++]) {
                        '"' -> sb.append('"')
                        '\\' -> sb.append('\\')
                        '/' -> sb.append('/')
                        'b' -> sb.append('\b')
                        'f' -> sb.append('\u000C')
                        'n' -> sb.append('\n')
                        'r' -> sb.append('\r')
                        't' -> sb.append('\t')
                        'u' -> {
                            val code = readHex4()
                            if (code in 0xD800..0xDBFF) {
                                if (pos + 1 >= input.length || input[pos] != '\\' || input[pos + 1] != 'u') {
                                    throw StrictJsonException(TransferCodecError.MALFORMED_JSON, "Unpaired high surrogate")
                                }
                                pos += 2
                                val low = readHex4()
                                if (low !in 0xDC00..0xDFFF) {
                                    throw StrictJsonException(TransferCodecError.MALFORMED_JSON, "Invalid low surrogate")
                                }
                                sb.append(code.toChar()).append(low.toChar())
                            } else if (code in 0xDC00..0xDFFF) {
                                throw StrictJsonException(TransferCodecError.MALFORMED_JSON, "Unpaired low surrogate")
                            } else {
                                sb.append(code.toChar())
                            }
                        }
                        else -> throw StrictJsonException(TransferCodecError.MALFORMED_JSON, "Invalid escape '\\$esc'")
                    }
                }
                ch.code < 0x20 -> throw StrictJsonException(TransferCodecError.MALFORMED_JSON, "Unescaped control char")
                else -> sb.append(ch)
            }
        }
        throw StrictJsonException(TransferCodecError.MALFORMED_JSON, "Unterminated string")
    }

    private fun readHex4(): Int {
        if (pos + 4 > input.length) throw StrictJsonException(TransferCodecError.MALFORMED_JSON, "Truncated \\u escape")
        var value = 0
        repeat(4) {
            val digit = when (val ch = input[pos++]) {
                in '0'..'9' -> ch - '0'
                in 'a'..'f' -> ch - 'a' + 10
                in 'A'..'F' -> ch - 'A' + 10
                else -> throw StrictJsonException(TransferCodecError.MALFORMED_JSON, "Invalid hex digit")
            }
            value = (value shl 4) or digit
        }
        return value
    }

    private fun parseNumber(): JsonValue {
        val start = pos
        if (input[pos] == '-') pos++
        if (pos >= input.length) throw StrictJsonException(TransferCodecError.MALFORMED_JSON, "Invalid number")
        if (input[pos] == '0') {
            pos++
        } else if (input[pos] in '1'..'9') {
            while (pos < input.length && input[pos] in '0'..'9') pos++
        } else {
            throw StrictJsonException(TransferCodecError.MALFORMED_JSON, "Invalid number")
        }
        var isFloat = false
        if (pos < input.length && input[pos] == '.') {
            isFloat = true
            pos++
            if (pos >= input.length || input[pos] !in '0'..'9') {
                throw StrictJsonException(TransferCodecError.MALFORMED_JSON, "Invalid fraction")
            }
            while (pos < input.length && input[pos] in '0'..'9') pos++
        }
        if (pos < input.length && (input[pos] == 'e' || input[pos] == 'E')) {
            isFloat = true
            pos++
            if (pos < input.length && (input[pos] == '+' || input[pos] == '-')) pos++
            if (pos >= input.length || input[pos] !in '0'..'9') {
                throw StrictJsonException(TransferCodecError.MALFORMED_JSON, "Invalid exponent")
            }
            while (pos < input.length && input[pos] in '0'..'9') pos++
        }
        val raw = input.substring(start, pos)
        if (!isFloat) {
            raw.toIntOrNull()?.let { return JsonValue.IntNum(it) }
        }
        return JsonValue.OtherNum
    }

    private fun expectLiteral(literal: String, value: JsonValue): JsonValue {
        if (!input.startsWith(literal, pos)) {
            throw StrictJsonException(TransferCodecError.MALFORMED_JSON, "Expected '$literal' at $pos")
        }
        pos += literal.length
        return value
    }

    private fun skipWs() {
        while (pos < input.length) {
            when (input[pos]) {
                ' ', '\t', '\r', '\n' -> pos++
                else -> return
            }
        }
    }
}
