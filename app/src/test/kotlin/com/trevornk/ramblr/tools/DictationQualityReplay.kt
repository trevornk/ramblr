package com.trevornk.ramblr.tools

import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.io.IOException
import java.io.PrintStream
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.util.Locale

object DictationQualityReplay {
    private const val RESOURCE_DIR = "/transcription_eval"
    private val sha256 = Regex("[0-9a-f]{64}")
    private val identifier = Regex("[A-Za-z0-9][A-Za-z0-9._/-]*")
    private val clauseBreak = Regex("[.!?;\\r\\n]+")
    private val wholeHour = Regex("\\b([0-9]{1,2}):00 (?=[AP]M\\b)")

    private data class FixtureCase(
        val id: String,
        val rawReference: String?,
        val acceptedFinal: List<String>,
        val required: List<String>,
        val forbidden: List<String>,
        val criticalLabel: String,
    )

    private data class Observation(val raw: String?, val final: String?, val editSeconds: Double?)

    data class CaseReport(
        val id: String,
        val usable: Boolean,
        val criticalChanges: List<String>,
        val formatOnly: Boolean = false,
    )

    data class RouteReport(
        val rawScoredCount: Int,
        val rawWer: Double,
        val rawCer: Double,
        val editSecondsTotal: Double?,
        val editSecondsCount: Int,
        val cases: List<CaseReport>,
    ) {
        val caseCount: Int get() = cases.size
        val usableCount: Int get() = cases.count { it.usable }
        val criticalChanges: Map<String, List<String>> get() = cases.filter { it.criticalChanges.isNotEmpty() }
            .associate { it.id to it.criticalChanges }
    }

    data class Report(val fixtureSha256: String, val routes: Map<String, RouteReport>) {
        val passed: Boolean get() = routes.values.all { route -> route.cases.all { it.usable } }
    }

    fun evaluate(
        fixtures: ByteArray,
        checksum: String,
        observations: String,
        expectedRoutes: Set<String>,
    ): Report {
        require(sha256.matches(checksum)) { "Expected checksum must be lowercase hex SHA-256" }
        val actualSha256 = MessageDigest.getInstance("SHA-256").digest(fixtures)
            .joinToString("") { "%02x".format(it) }
        require(actualSha256 == checksum) { "Fixture SHA-256 mismatch" }
        require(expectedRoutes.isNotEmpty() && expectedRoutes.all(identifier::matches)) { "Invalid expected routes" }

        val cases = parseFixtures(decodeUtf8(fixtures, "fixtures"))
        val root = parseJson(observations, "observations").apply {
            requireKeys("observations", "version", "fixtureSha256", "observations")
            require(opt("version") == 1) { "Unsupported observations version" }
            require(opt("fixtureSha256") == checksum) { "Observation fixture SHA-256 mismatch" }
        }
        val byRoute = expectedRoutes.sorted().associateWith { mutableMapOf<String, Observation>() }
        val caseIds = cases.map { it.id }.toSet()
        for ((index, row) in root.objects("observations").withIndex()) {
            val context = "Observation row ${index + 1}"
            row.requireKeys(context, "route", "id", "raw", "final", "editSeconds")
            val route = row.opt("route") as? String
            val rows = route?.let(byRoute::get) ?: throw IllegalArgumentException("$context has an unexpected route")
            val id = row.opt("id") as? String
            require(id != null && id in caseIds) { "$context has an unknown case ID" }
            val entry = Observation(
                row.nullableString("raw", context),
                row.nullableString("final", context),
                row.editSeconds(context),
            )
            require(rows.put(id, entry) == null) { "Duplicate observation for $route / $id" }
        }

        return Report(actualSha256, byRoute.mapValues { (route, rows) ->
            val missing = caseIds - rows.keys
            require(missing.isEmpty()) { "Route $route is missing case IDs: ${missing.joinToString()}" }
            val scores = cases.mapNotNull { case ->
                case.rawReference?.let { TranscriptionMetrics.score(it, rows.getValue(case.id).raw.orEmpty()) }
            }
            val aggregate = TranscriptionMetrics.aggregate(scores)
            val timings = cases.mapNotNull { rows.getValue(it.id).editSeconds }
            val total = timings.sum()
            require(total.isFinite()) { "Edit seconds total for route $route is out of range" }
            val reports = cases.map { case ->
                val observation = rows.getValue(case.id)
                val critical = criticalChanges(case, observation)
                val accepted = case.rawReference == null || (observation.final != null && observation.final in case.acceptedFinal)
                val formatOnly = !accepted && critical.isEmpty() && isFormatOnly(observation.final, case.acceptedFinal)
                CaseReport(case.id, accepted && critical.isEmpty(), critical, formatOnly)
            }
            RouteReport(
                scores.size, aggregate.microWer, aggregate.microCer,
                total.takeIf { timings.isNotEmpty() }, timings.size, reports,
            )
        })
    }

    fun requirePass(report: Report) {
        require(report.passed) {
            val failures = report.routes.flatMap { (route, result) ->
                result.cases.filterNot { it.usable }.map { "$route / ${it.id}" }
            }
            "Quality gate failed for ${failures.joinToString()}"
        }
    }

    fun formatReport(report: Report): String = buildString {
        appendLine("Dictation Quality Replay")
        appendLine("Fixture SHA-256: ${report.fixtureSha256}")
        appendLine("Status: ${if (report.passed) "PASS" else "FAIL"}")
        for ((route, result) in report.routes) {
            appendLine("Route: $route")
            appendLine("  usable: ${result.usableCount}/${result.caseCount}")
            appendLine("  rawScored: ${result.rawScoredCount}")
            appendLine(String.format(Locale.ROOT, "  rawWer: %.6f  rawCer: %.6f", result.rawWer, result.rawCer))
            appendLine("  editSeconds: ${result.editSecondsTotal ?: "n/a"} (${result.editSecondsCount} timed)")
            for (case in result.cases) {
                val status = when {
                    case.usable -> "usable"
                    case.criticalChanges.isNotEmpty() -> case.criticalChanges.joinToString()
                    case.formatOnly -> "format-only"
                    else -> "unapproved-wording"
                }
                appendLine("  ${case.id}: $status")
            }
        }
    }

    private fun isFormatOnly(finalText: String?, acceptedFinals: List<String>): Boolean {
        // Ignore only trailing full stops and ellipses. Keep punctuation within the text literal.
        val text = finalText?.trimEnd('.', '…') ?: return false
        return text.isNotBlank() && acceptedFinals.any { it.trimEnd('.', '…') == text }
    }

    fun runCli(args: List<String>, out: PrintStream = System.out, err: PrintStream = System.err): Int {
        val report = try {
            require(args.size == 4 && args[0] == "--observations" && args[1].isNotBlank() && args[2] == "--routes") {
                "Usage: --offline-quality --observations <file> --routes <route[,route...]>"
            }
            val routes = args[3].split(',')
            require(routes.size == routes.toSet().size && routes.all(identifier::matches)) { "Invalid expected routes" }
            evaluate(
                resource("quality-v1.json"),
                decodeUtf8(resource("quality-v1.sha256"), "fixture checksum").trim(),
                decodeUtf8(Files.readAllBytes(Path.of(args[1])), "observations"),
                routes.toSet(),
            )
        } catch (e: java.nio.file.InvalidPathException) {
            err.println("Input error: invalid observations path")
            return 2
        } catch (e: IOException) {
            err.println("Input error: could not read replay inputs")
            return 2
        } catch (e: IllegalArgumentException) {
            err.println("Input error: ${e.message}")
            return 2
        }
        out.print(formatReport(report))
        return if (report.passed) 0 else 1
    }

    private fun resource(name: String): ByteArray =
        requireNotNull(javaClass.getResourceAsStream("$RESOURCE_DIR/$name")) { "Missing bundled replay resource $name" }
            .use { it.readBytes() }

    private fun decodeUtf8(bytes: ByteArray, label: String): String =
        try {
            Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString()
        } catch (_: CharacterCodingException) {
            throw IllegalArgumentException("Invalid UTF-8 in $label")
        }

    private fun parseFixtures(text: String): List<FixtureCase> {
        val root = parseJson(text, "fixtures")
        root.requireKeys("fixtures", "version", "cases")
        require(root.opt("version") == 1) { "Unsupported fixtures version" }
        val seen = mutableSetOf<String>()
        return root.objects("cases").mapIndexed { index, row ->
            val context = "Fixture row ${index + 1}"
            row.requireKeys(context, "id", "scenario", "rawReference", "acceptedFinal", "required", "forbidden", "criticalLabel")
            val id = row.tag("id", context)
            require(seen.add(id)) { "Duplicate fixture ID $id" }
            row.tag("scenario", context)
            val reference = row.nullableString("rawReference", context)
            val accepted = row.strings("acceptedFinal", context)
            val required = row.strings("required", context)
            val case = FixtureCase(id, reference, accepted, required, row.strings("forbidden", context), row.tag("criticalLabel", context))
            if (reference == null) {
                require(accepted.isEmpty() && required.isEmpty()) { "Silence case $id has final-text constraints" }
            } else {
                require(reference.isNotBlank() && accepted.isNotEmpty() && accepted.distinct() == accepted &&
                    required.none { it.isBlank() }) { "Invalid reference or constraints for case $id" }
                require(accepted.all { criticalChanges(case, Observation(null, it, null)).isEmpty() }) {
                    "Accepted final violates constraints for case $id"
                }
            }
            case
        }.also { require(it.isNotEmpty()) { "No fixture cases" } }
    }

    private fun JSONObject.requireKeys(context: String, vararg keys: String) {
        require(this.keys().asSequence().toSet() == keys.toSet()) { "$context has missing or unexpected fields" }
    }

    private fun JSONObject.items(key: String): List<Any> {
        val array = opt(key) as? JSONArray ?: throw IllegalArgumentException("$key must be an array")
        return List(array.length()) { array.get(it) }
    }

    private fun JSONObject.objects(key: String): List<JSONObject> =
        items(key).map { it as? JSONObject ?: throw IllegalArgumentException("$key must contain objects") }

    private fun JSONObject.strings(key: String, context: String): List<String> =
        items(key).map {
            require(it is String && it.isNotEmpty()) { "$context.$key must contain nonempty strings" }
            it
        }

    private fun JSONObject.tag(key: String, context: String): String {
        val value = opt(key)
        require(value is String && identifier.matches(value)) { "$context.$key must be an identifier" }
        return value
    }

    private fun JSONObject.nullableString(key: String, context: String): String? {
        val value = opt(key)
        if (value === JSONObject.NULL) return null
        require(value is String) { "$context.$key must be a string or null" }
        return value
    }

    private fun JSONObject.editSeconds(context: String): Double? {
        val value = opt("editSeconds")
        if (value === JSONObject.NULL) return null
        val seconds = (value as? Number)?.toDouble()
        require(seconds != null && seconds.isFinite() && seconds >= 0) {
            "$context.editSeconds must be a finite nonnegative number or null"
        }
        return seconds
    }

    private fun criticalChanges(case: FixtureCase, observation: Observation): List<String> = buildList {
        val label = case.criticalLabel
        val final = observation.final
        if (case.rawReference == null) {
            if (!observation.raw.isNullOrEmpty()) add("$label:non-empty-raw")
            if (!final.isNullOrEmpty()) add("$label:non-empty-final")
            return@buildList
        }
        if (final.isNullOrBlank()) {
            add("$label:missing-final")
            return@buildList
        }

        // Treat a whole hour written with minutes as the same time for required phrases.
        val requiredText = wholeHour.replace(final, "\$1 ")
        var cursor = 0
        for (required in case.required) {
            val index = findBoundedMatch(requiredText, required, cursor)
            if (index < 0) {
                add("$label:missing-or-reordered-required")
                break
            }
            cursor = index + required.length
        }
        if (case.forbidden.any { findBoundedMatch(final, it, ignoreCase = true) >= 0 }) {
            add("$label:forbidden-match")
        }
        if (hasDuplicatedMaterial(final)) add("$label:duplicated-material")
    }

    private fun findBoundedMatch(text: String, phrase: String, start: Int = 0, ignoreCase: Boolean = false): Int {
        var index = text.indexOf(phrase, start, ignoreCase)
        while (index >= 0) {
            val end = index + phrase.length
            val leftOk = !phrase.first().isLetterOrDigit() || text.getOrNull(index - 1)?.isLetterOrDigit() != true
            val right = text.getOrNull(end)
            val decimalSuffix = phrase.last().isDigit() && (right == '.' || right == ',') &&
                text.getOrNull(end + 1)?.isDigit() == true
            val rightOk = !phrase.last().isLetterOrDigit() || (right?.isLetterOrDigit() != true && !decimalSuffix)
            if (leftOk && rightOk) return index
            index = text.indexOf(phrase, index + 1, ignoreCase)
        }
        return -1
    }

    private fun hasDuplicatedMaterial(text: String): Boolean {
        fun words(value: String) = TranscriptionMetrics.normalize(value, TranscriptionMetrics.Normalization.NORMALIZED)
            .split(' ')
        val tokens = words(text)
        val trigrams = tokens.windowed(3)
        if (trigrams.size != trigrams.toSet().size) return true
        if (tokens.windowed(4).any { it[0] == it[2] && it[1] == it[3] }) return true
        val clauses = text.split(clauseBreak).map(::words).filter { it.size >= 2 }
        return clauses.size != clauses.toSet().size
    }

    private fun parseJson(text: String, label: String): JSONObject {
        val invalid = "Invalid $label JSON"
        require(StrictJsonSyntax(text).isObject()) { invalid }
        return try {
            JSONObject(text)
        } catch (_: JSONException) {
            // JSON-java includes input fragments in some parser exceptions.
            throw IllegalArgumentException(invalid)
        }
    }

    // JSON-java 20240303 checks duplicate keys but has no strict mode for its permissive grammar.
    private class StrictJsonSyntax(text: String) {
        private companion object {
            val token = Regex(
                """[ \t\r\n]*("(?:[^"\\\x00-\x1F]|\\(?:["\\/bfnrt]|u[0-9a-fA-F]{4}))*+"|""" +
                    """-?(?:0|[1-9][0-9]*)(?:\.[0-9]+)?(?:[eE][+-]?[0-9]+)?|true|false|null|[{}\[\]:,])""",
            ).toPattern()
        }

        private val input = text.trimEnd(' ', '\t', '\r', '\n')
        private val matcher = token.matcher(input)
        private var offset = 0
        private var next = read()

        private fun read(): String? {
            matcher.region(offset, input.length)
            if (!matcher.lookingAt()) return null
            offset = matcher.end()
            return matcher.group(1)
        }

        private fun take(expected: String): Boolean {
            if (next != expected) return false
            next = read()
            return true
        }

        fun isObject(): Boolean = take("{") && entries(objectKeys = true, depth = 1) &&
            next == null && offset == input.length

        private fun entries(objectKeys: Boolean, depth: Int): Boolean {
            val end = if (objectKeys) "}" else "]"
            if (take(end)) return true
            do {
                if (objectKeys && (next?.startsWith('"') != true || !take(next.orEmpty()) || !take(":"))) return false
                if (!value(depth)) return false
            } while (take(","))
            return take(end)
        }

        private fun value(depth: Int): Boolean {
            if (depth > 64) return false
            return when (val current = next) {
                "{" -> take(current) && entries(objectKeys = true, depth = depth + 1)
                "[" -> take(current) && entries(objectKeys = false, depth = depth + 1)
                null, "}", "]", ":", "," -> false
                else -> take(current)
            }
        }
    }
}
