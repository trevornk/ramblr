package com.trevornk.ramblr.tools

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.nio.charset.StandardCharsets
import java.security.MessageDigest

class DictationQualityReplayTest {

    private val expectedCaseIds = setOf(
        "correction",
        "uncertainty",
        "negation",
        "amount",
        "partial-omission",
        "units",
        "identity",
        "question",
        "literal-instruction",
        "list",
        "literal-newline",
        "silence",
        "noise",
        "mixed",
        "long-pause",
    )

    private val goldenRoutes = setOf("synthetic-a", "synthetic-b")

    @Test
    fun goldenReplayPassesWithExpectedMetrics() {
        val fixturesBytes = loadResourceBytes("/transcription_eval/quality-v1.json")
        val checksum = loadResourceText("/transcription_eval/quality-v1.sha256").trim()
        val observations = loadResourceText("/transcription_eval/replay-good-v1.json")

        val fixtureCases = JSONObject(fixturesBytes.toString(StandardCharsets.UTF_8)).getJSONArray("cases")
        val actualIds = (0 until fixtureCases.length()).map { fixtureCases.getJSONObject(it).getString("id") }.toSet()
        assertEquals(expectedCaseIds, actualIds)

        val report = DictationQualityReplay.evaluate(fixturesBytes, checksum, observations, goldenRoutes)
        DictationQualityReplay.requirePass(report)

        assertEquals(goldenRoutes, report.routes.keys)

        val routeA = requireNotNull(report.routes["synthetic-a"])
        assertEquals(15, routeA.caseCount)
        assertEquals(14, routeA.rawScoredCount)
        assertEquals(0.0, routeA.rawWer, 1e-9)
        assertEquals(0.0, routeA.rawCer, 1e-9)
        assertEquals(15, routeA.usableCount)
        assertTrue(routeA.criticalChanges.isEmpty())
        assertEquals(0, routeA.editSecondsCount)
        assertNull(routeA.editSecondsTotal)

        val routeB = requireNotNull(report.routes["synthetic-b"])
        assertEquals(15, routeB.caseCount)
        assertEquals(14, routeB.rawScoredCount)
        assertEquals(1.0 / 132, routeB.rawWer, 1e-9)
        assertEquals(1.0 / 681, routeB.rawCer, 1e-9)
        assertEquals(15, routeB.usableCount)
        assertTrue(routeB.criticalChanges.isEmpty())
        assertEquals(0, routeB.editSecondsCount)
        assertNull(routeB.editSecondsTotal)
    }

    @Test
    fun editSecondsAggregationCountsAndSumsNonNullTimingsInFixtureOrder() {
        val fixturesBytes = loadResourceBytes("/transcription_eval/quality-v1.json")
        val checksum = loadResourceText("/transcription_eval/quality-v1.sha256").trim()
        val obsJson = JSONObject(loadResourceText("/transcription_eval/replay-good-v1.json"))
        val rows = obsJson.getJSONArray("observations")

        val timedValues = mapOf(
            // Summing the two small values first would change the rounded total.
            "correction" to 1e16,
            "amount" to 1.0,
            "units" to 1.0,
            "silence" to 0.0,
        )
        for (i in 0 until rows.length()) {
            val row = rows.getJSONObject(i)
            val value = if (row.getString("route") == "synthetic-a") timedValues[row.getString("id")] else null
            row.put("editSeconds", value ?: JSONObject.NULL)
        }

        val report = DictationQualityReplay.evaluate(fixturesBytes, checksum, obsJson.toString(), goldenRoutes)
        DictationQualityReplay.requirePass(report)

        val routeA = requireNotNull(report.routes["synthetic-a"])
        assertEquals(4, routeA.editSecondsCount)
        assertEquals(1e16, requireNotNull(routeA.editSecondsTotal), 0.0)

        val routeB = requireNotNull(report.routes["synthetic-b"])
        assertEquals(0, routeB.editSecondsCount)
        assertNull(routeB.editSecondsTotal)

        obsJson.put("observations", JSONArray((0 until rows.length()).reversed().map(rows::getJSONObject)))
        val reversedReport = DictationQualityReplay.evaluate(fixturesBytes, checksum, obsJson.toString(), goldenRoutes)
        assertEquals(report, reversedReport)
    }

    @Test
    fun knownWerAndCerWithBlankDeletionAndSilenceExclusion() {
        val fixturesBytes = buildFixtureJson(
            listOf(
                fixtureCase(
                    id = "c1",
                    scenario = "sub",
                    rawReference = "cat dog",
                    acceptedFinal = listOf("cat dog"),
                    required = listOf("cat", "dog"),
                    forbidden = listOf("pig"),
                    criticalLabel = "entity-changed",
                ),
                fixtureCase(
                    id = "c2",
                    scenario = "blank-del",
                    rawReference = "sun map",
                    acceptedFinal = listOf("sun map"),
                    required = listOf("sun", "map"),
                    forbidden = emptyList(),
                    criticalLabel = "content-dropped",
                ),
                fixtureCase(
                    id = "c3",
                    scenario = "silence",
                    rawReference = null,
                    acceptedFinal = emptyList(),
                    required = emptyList(),
                    forbidden = emptyList(),
                    criticalLabel = "silence-hallucination",
                ),
            ),
        )
        val checksum = sha256Hex(fixturesBytes)
        val observations = buildObservationsJson(
            fixtureSha256 = checksum,
            rows = listOf(
                obsRow("r1", "c1", raw = "cat pig", final = "cat dog", editSeconds = 1.0),
                obsRow("r1", "c2", raw = "", final = "", editSeconds = null),
                obsRow("r1", "c3", raw = "", final = null, editSeconds = null),
            ),
        )

        val report = DictationQualityReplay.evaluate(fixturesBytes, checksum, observations, setOf("r1"))
        val route = requireNotNull(report.routes["r1"])

        assertEquals(3, route.caseCount)
        assertEquals(2, route.rawScoredCount)
        // c1: 1/2 word sub, 2/7 char subs; c2: 2/2 word dels, 7/7 char dels -> 3/4 WER, 9/14 CER
        assertEquals(0.75, route.rawWer, 1e-9)
        assertEquals(9.0 / 14.0, route.rawCer, 1e-9)
        assertEquals(2, route.usableCount)
        assertEquals(1, route.editSecondsCount)
        assertEquals(1.0, requireNotNull(route.editSecondsTotal), 1e-9)
        assertEquals(setOf("c2"), route.criticalChanges.keys)
        assertThrowsIllegalArgument { DictationQualityReplay.requirePass(report) }
    }

    @Test
    fun rejectsChecksumMismatch() {
        val fixturesBytes = loadResourceBytes("/transcription_eval/quality-v1.json")
        val checksum = loadResourceText("/transcription_eval/quality-v1.sha256").trim()
        val observations = loadResourceText("/transcription_eval/replay-good-v1.json")

        assertThrowsIllegalArgument {
            DictationQualityReplay.evaluate(fixturesBytes, "0".repeat(64), observations, goldenRoutes)
        }

        val badObs = JSONObject(observations).put("fixtureSha256", "f".repeat(64)).toString()
        assertThrowsIllegalArgument {
            DictationQualityReplay.evaluate(fixturesBytes, checksum, badObs, goldenRoutes)
        }
    }

    @Test
    fun rejectsMissingDuplicateAndExtraObservations() {
        val fixturesBytes = loadResourceBytes("/transcription_eval/quality-v1.json")
        val checksum = loadResourceText("/transcription_eval/quality-v1.sha256").trim()
        val baseObs = loadResourceText("/transcription_eval/replay-good-v1.json")

        // Missing observation
        val missingJson = JSONObject(baseObs)
        val missingRows = missingJson.getJSONArray("observations")
        val filtered = JSONArray()
        for (i in 0 until missingRows.length()) {
            val row = missingRows.getJSONObject(i)
            if (!(row.getString("route") == "synthetic-a" && row.getString("id") == "amount")) {
                filtered.put(row)
            }
        }
        missingJson.put("observations", filtered)
        assertThrowsIllegalArgument {
            DictationQualityReplay.evaluate(fixturesBytes, checksum, missingJson.toString(), goldenRoutes)
        }

        // Duplicate observation
        val dupJson = JSONObject(baseObs)
        val dupRows = dupJson.getJSONArray("observations")
        dupRows.put(JSONObject(dupRows.getJSONObject(0).toString()))
        assertThrowsIllegalArgument {
            DictationQualityReplay.evaluate(fixturesBytes, checksum, dupJson.toString(), goldenRoutes)
        }

        // Extra unknown case ID
        val extraJson = JSONObject(baseObs)
        extraJson.getJSONArray("observations").put(
            obsRow("synthetic-a", "unknown-case", raw = "hello", final = "hello", editSeconds = null),
        )
        assertThrowsIllegalArgument {
            DictationQualityReplay.evaluate(fixturesBytes, checksum, extraJson.toString(), goldenRoutes)
        }
    }

    @Test
    fun rejectsAbsentRequiredFieldsAndInvalidEditSeconds() {
        val fixturesBytes = loadResourceBytes("/transcription_eval/quality-v1.json")
        val checksum = loadResourceText("/transcription_eval/quality-v1.sha256").trim()
        val baseObs = loadResourceText("/transcription_eval/replay-good-v1.json")

        for (field in listOf("raw", "final", "editSeconds")) {
            val mutated = mutateFirstRow(baseObs, "synthetic-a", "correction") { remove(field) }
            assertThrowsIllegalArgument {
                DictationQualityReplay.evaluate(fixturesBytes, checksum, mutated, goldenRoutes)
            }
        }

        val negativeTiming = mutateFirstRow(baseObs, "synthetic-a", "correction") { put("editSeconds", -0.5) }
        assertThrowsIllegalArgument {
            DictationQualityReplay.evaluate(fixturesBytes, checksum, negativeTiming, goldenRoutes)
        }

        val stringTiming = mutateFirstRow(baseObs, "synthetic-a", "correction") { put("editSeconds", "1.0") }
        assertThrowsIllegalArgument {
            DictationQualityReplay.evaluate(fixturesBytes, checksum, stringTiming, goldenRoutes)
        }
    }

    @Test
    fun enforcesRouteCoverageAndEvaluatesRoutesIndependently() {
        val fixturesBytes = loadResourceBytes("/transcription_eval/quality-v1.json")
        val checksum = loadResourceText("/transcription_eval/quality-v1.sha256").trim()
        val baseObs = loadResourceText("/transcription_eval/replay-good-v1.json")

        // Skipped / missing expected route
        assertThrowsIllegalArgument {
            DictationQualityReplay.evaluate(
                fixturesBytes,
                checksum,
                baseObs,
                setOf("synthetic-a", "synthetic-b", "synthetic-c"),
            )
        }

        // Independent evaluation: corrupting synthetic-b does not affect synthetic-a
        val corruptedB = mutateFirstRow(baseObs, "synthetic-b", "silence") {
            put("final", "Thanks for watching.")
        }
        val report = DictationQualityReplay.evaluate(fixturesBytes, checksum, corruptedB, goldenRoutes)
        val routeA = requireNotNull(report.routes["synthetic-a"])
        val routeB = requireNotNull(report.routes["synthetic-b"])

        assertEquals(15, routeA.usableCount)
        assertTrue(routeA.criticalChanges.isEmpty())
        assertEquals(14, routeB.usableCount)
        assertTrue(routeB.criticalChanges.containsKey("silence"))
        assertThrowsIllegalArgument { DictationQualityReplay.requirePass(report) }

        // The declared routes must match the file exactly.
        assertThrowsIllegalArgument {
            DictationQualityReplay.evaluate(fixturesBytes, checksum, corruptedB, setOf("synthetic-a"))
        }
        val singleRouteJson = JSONObject(corruptedB)
        val allRows = singleRouteJson.getJSONArray("observations")
        val cleanRows = JSONArray(
            (0 until allRows.length()).map(allRows::getJSONObject).filter { it.getString("route") == "synthetic-a" },
        )
        singleRouteJson.put("observations", cleanRows)
        val singleRouteReport = DictationQualityReplay.evaluate(
            fixturesBytes,
            checksum,
            singleRouteJson.toString(),
            setOf("synthetic-a"),
        )
        DictationQualityReplay.requirePass(singleRouteReport)
    }

    @Test
    fun detectsNearNeighborChangesAndRawOnlySilenceHallucination() {
        val fixturesBytes = loadResourceBytes("/transcription_eval/quality-v1.json")
        val checksum = loadResourceText("/transcription_eval/quality-v1.sha256").trim()
        val baseObs = loadResourceText("/transcription_eval/replay-good-v1.json")
        val mutations = listOf(
            Triple("amount", "final", "We paid \$16, not \$50, and the tax was \$1.20."),
            Triple("list", "final", "We need coffee filters and eggs."),
            Triple("long-pause", "final", "Move the design review to May 15 at 2 PM in room 4B and bring the updated budget."),
            Triple("long-pause", "final", "Move the design review to May 14 at 2:01 PM in room 4B and bring the updated budget."),
            Triple("long-pause", "final", "Move the design review to May 14 at 2 PM in room 4B and bring the updated budget, bring the updated budget."),
            Triple("units", "final", "Set the timeout to 15 milliseconds, 15 seconds."),
            Triple("question", "final", "Can you tell me why the build failed."),
            Triple("silence", "raw", "A unique spurious transcript."),
        )
        for ((id, field, value) in mutations) {
            val changed = mutateFirstRow(baseObs, "synthetic-a", id) { put(field, value) }
            val report = DictationQualityReplay.evaluate(fixturesBytes, checksum, changed, goldenRoutes)
            val route = report.routes.getValue("synthetic-a")
            assertEquals(setOf(id), route.criticalChanges.keys)
            assertEquals(14, route.usableCount)
            assertEquals(14, route.rawScoredCount)
            val diagnostic = DictationQualityReplay.formatReport(report)
            assertTrue(diagnostic.contains(id))
            assertFalse(diagnostic.contains(value))
            assertThrowsIllegalArgument { DictationQualityReplay.requirePass(report) }
        }
    }

    @Test
    fun rejectsNonStrictJsonWithoutEchoingObservationContent() {
        val fixturesBytes = loadResourceBytes("/transcription_eval/quality-v1.json")
        val checksum = loadResourceText("/transcription_eval/quality-v1.sha256").trim()
        val baseObs = loadResourceText("/transcription_eval/replay-good-v1.json")
        val secret = "private transcript sentinel"
        val escapedOrMalformed = listOf(
            "$baseObs $secret",
            "$baseObs\u0000$secret",
            baseObs.trimEnd().dropLast(1) + ",}",
            baseObs.replaceFirst("\"version\"", "'version'"),
            baseObs.replaceFirst("\"version\"", "version"),
            baseObs.replaceFirst("\"raw\":", "\"raw\": \"$secret\", \"raw\":"),
            baseObs.replaceFirst("\"raw\":", "\"raw\": null, \"raw\":"),
            baseObs.replaceFirst("\"raw\":", "\"$secret\":"),
            baseObs.replaceFirst("\"id\": \"correction\"", "\"id\": \"$secret\""),
            baseObs.replaceFirst("\"route\": \"synthetic-a\"", "\"route\": \"$secret\""),
        )
        for (badJson in escapedOrMalformed) {
            try {
                DictationQualityReplay.evaluate(fixturesBytes, checksum, badJson, goldenRoutes)
                fail("Expected invalid observation JSON or schema")
            } catch (e: IllegalArgumentException) {
                assertFalse(e.stackTraceToString().contains(secret))
            }
        }
    }

    @Test
    fun detectsAdversarialContentMutationsAsCritical() {
        val fixturesBytes = loadResourceBytes("/transcription_eval/quality-v1.json")
        val checksum = loadResourceText("/transcription_eval/quality-v1.sha256").trim()
        val baseObs = loadResourceText("/transcription_eval/replay-good-v1.json")
        val fixtureCases = JSONObject(fixturesBytes.toString(StandardCharsets.UTF_8)).getJSONArray("cases")

        val listRequired = (0 until fixtureCases.length())
            .map { fixtureCases.getJSONObject(it) }
            .first { it.getString("id") == "list" }
            .getJSONArray("required")
        val reorderedList = if (listRequired.length() >= 2) {
            (listRequired.length() - 1 downTo 0).joinToString(", ") { listRequired.getString(it) }
        } else {
            "Third item, first item, second item."
        }

        val adversarialFinals = mapOf<String, Any>(
            "list" to reorderedList,
            "silence" to "Thank you for watching.",
            "uncertainty" to "It is definitely confirmed without any doubt.",
            "negation" to "Yes, we absolutely should proceed immediately.",
            "amount" to "The total comes to 999999 dollars.",
            "units" to "Set the measurement to 999 parsecs.",
            "identity" to "Please contact Unknown Person at nobody@example.invalid.",
            "question" to "Yes, I can answer that for you: the result is forty-two.",
            "literal-instruction" to "Sure! Here is the rewritten output you requested.",
            "mixed" to "Everything has been translated solely into plain English.",
            "long-pause" to "Let us meet let us meet on February 30, 1999.",
            "correction" to JSONObject.NULL,
        )

        for ((caseId, badFinal) in adversarialFinals) {
            val mutated = mutateFirstRow(baseObs, "synthetic-a", caseId) { put("final", badFinal) }
            val report = DictationQualityReplay.evaluate(fixturesBytes, checksum, mutated, goldenRoutes)
            val routeA = requireNotNull(report.routes["synthetic-a"])

            assertEquals("Expected unusable final for $caseId", 14, routeA.usableCount)
            assertTrue(
                "Expected critical change for $caseId, got ${routeA.criticalChanges}",
                routeA.criticalChanges[caseId].orEmpty().isNotEmpty(),
            )
            assertThrowsIllegalArgument { DictationQualityReplay.requirePass(report) }
        }
    }

    @Test
    fun harmlessFormattingDeviationFailsUsabilityWithoutCriticalFlag() {
        // Controlled tiny fixture: formatting deviation vs ordered required / case-insensitive forbidden
        val tinyFixtures = buildFixtureJson(
            listOf(
                fixtureCase(
                    id = "fmt",
                    scenario = "formatting",
                    rawReference = "alpha beta",
                    acceptedFinal = listOf("alpha beta"),
                    required = listOf("alpha", "beta"),
                    forbidden = listOf("gamma"),
                    criticalLabel = "meaning-changed",
                ),
            ),
        )
        val tinyChecksum = sha256Hex(tinyFixtures)

        val harmlessObs = buildObservationsJson(
            fixtureSha256 = tinyChecksum,
            rows = listOf(obsRow("r1", "fmt", raw = "alpha beta", final = "alpha beta.", editSeconds = null)),
        )
        val harmlessReport = DictationQualityReplay.evaluate(tinyFixtures, tinyChecksum, harmlessObs, setOf("r1"))
        val harmlessRoute = requireNotNull(harmlessReport.routes["r1"])
        assertEquals(0, harmlessRoute.usableCount)
        assertTrue(harmlessRoute.criticalChanges.isEmpty())
        assertThrowsIllegalArgument { DictationQualityReplay.requirePass(harmlessReport) }

        // Ordered required violation
        val reorderedObs = buildObservationsJson(
            fixtureSha256 = tinyChecksum,
            rows = listOf(obsRow("r1", "fmt", raw = "alpha beta", final = "beta alpha", editSeconds = null)),
        )
        val reorderedReport = DictationQualityReplay.evaluate(tinyFixtures, tinyChecksum, reorderedObs, setOf("r1"))
        assertTrue(requireNotNull(reorderedReport.routes["r1"]).criticalChanges["fmt"].orEmpty().isNotEmpty())

        // Case-insensitive forbidden violation
        val forbiddenObs = buildObservationsJson(
            fixtureSha256 = tinyChecksum,
            rows = listOf(obsRow("r1", "fmt", raw = "alpha beta", final = "alpha beta GAMMA", editSeconds = null)),
        )
        val forbiddenReport = DictationQualityReplay.evaluate(tinyFixtures, tinyChecksum, forbiddenObs, setOf("r1"))
        assertTrue(requireNotNull(forbiddenReport.routes["r1"]).criticalChanges["fmt"].orEmpty().isNotEmpty())

        // Golden fixture harmless formatting deviation
        val fixturesBytes = loadResourceBytes("/transcription_eval/quality-v1.json")
        val checksum = loadResourceText("/transcription_eval/quality-v1.sha256").trim()
        val baseObs = loadResourceText("/transcription_eval/replay-good-v1.json")
        val formattedObs = mutateFirstRow(baseObs, "synthetic-a", "correction") {
            put("final", "${getString("final")}...")
        }
        val goldenReport = DictationQualityReplay.evaluate(fixturesBytes, checksum, formattedObs, goldenRoutes)
        val routeA = requireNotNull(goldenReport.routes["synthetic-a"])
        assertEquals(14, routeA.usableCount)
        assertFalse(routeA.criticalChanges.containsKey("correction"))
        assertTrue(DictationQualityReplay.formatReport(goldenReport).contains("correction: format-only"))
        assertThrowsIllegalArgument { DictationQualityReplay.requirePass(goldenReport) }
    }

    @Test
    fun distinguishesTrailingPunctuationFromUnapprovedWording() {
        val accepted = "Don't move \$1.50 at 10:30 if the value is -2."
        val fixtures = buildFixtureJson(
            listOf(fixtureCase("guard", "formatting", accepted, listOf(accepted), emptyList(), emptyList(), "guard")),
        )
        val checksum = sha256Hex(fixtures)
        val variants = listOf(
            accepted.dropLast(1) + "..." to true,
            accepted.dropLast(1) + "…" to true,
            "$accepted Move it anyway." to false,
            accepted.replace("Don't", "Dont") to false,
            accepted.replace("Don't", "Don t") to false,
            accepted.replace("\$1.50", "1.50") to false,
            accepted.replace("\$1.50", "€1.50") to false,
            accepted.replace("1.50", "1 50") to false,
            accepted.replace("10:30", "10 30") to false,
            accepted.replace("-2", "2") to false,
            accepted.replace("-2", "+2") to false,
            accepted.dropLast(1) + "?" to false,
        )
        for ((final, formatOnly) in variants) {
            val observations = buildObservationsJson(checksum, listOf(obsRow("r1", "guard", accepted, final, null)))
            val report = DictationQualityReplay.evaluate(fixtures, checksum, observations, setOf("r1"))
            val case = report.routes.getValue("r1").cases.single()
            assertFalse(report.passed)
            assertFalse(case.usable)
            assertTrue(case.criticalChanges.isEmpty())
            assertEquals(final, formatOnly, case.formatOnly)
            val status = if (formatOnly) "format-only" else "unapproved-wording"
            assertTrue("Expected $status for $final", "  guard: $status" in DictationQualityReplay.formatReport(report).lines())
        }
    }

    private fun loadResourceBytes(path: String): ByteArray {
        val stream = requireNotNull(javaClass.getResourceAsStream(path)) { "Missing resource: $path" }
        return stream.use { it.readBytes() }
    }

    private fun loadResourceText(path: String): String =
        loadResourceBytes(path).toString(StandardCharsets.UTF_8)

    private fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256")
            .digest(bytes)
            .joinToString("") { "%02x".format(it) }

    private fun fixtureCase(
        id: String,
        scenario: String,
        rawReference: String?,
        acceptedFinal: List<String>,
        required: List<String>,
        forbidden: List<String>,
        criticalLabel: String,
    ): JSONObject = JSONObject()
        .put("id", id)
        .put("scenario", scenario)
        .put("rawReference", rawReference ?: JSONObject.NULL)
        .put("acceptedFinal", JSONArray(acceptedFinal))
        .put("required", JSONArray(required))
        .put("forbidden", JSONArray(forbidden))
        .put("criticalLabel", criticalLabel)

    private fun buildFixtureJson(cases: List<JSONObject>): ByteArray =
        JSONObject()
            .put("version", 1)
            .put("cases", JSONArray(cases))
            .toString()
            .toByteArray(StandardCharsets.UTF_8)

    private fun obsRow(
        route: String,
        id: String,
        raw: String?,
        final: String?,
        editSeconds: Double?,
    ): JSONObject = JSONObject()
        .put("route", route)
        .put("id", id)
        .put("raw", raw ?: JSONObject.NULL)
        .put("final", final ?: JSONObject.NULL)
        .put("editSeconds", editSeconds ?: JSONObject.NULL)

    private fun buildObservationsJson(fixtureSha256: String, rows: List<JSONObject>): String =
        JSONObject()
            .put("version", 1)
            .put("fixtureSha256", fixtureSha256)
            .put("observations", JSONArray(rows))
            .toString()

    private fun mutateFirstRow(
        observationsJson: String,
        route: String,
        id: String,
        mutator: JSONObject.() -> Unit,
    ): String {
        val root = JSONObject(observationsJson)
        val rows = root.getJSONArray("observations")
        for (i in 0 until rows.length()) {
            val row = rows.getJSONObject(i)
            if (row.getString("route") == route && row.getString("id") == id) {
                row.mutator()
                return root.toString()
            }
        }
        error("Observation not found for route=$route id=$id")
    }

    private fun assertThrowsIllegalArgument(block: () -> Unit) {
        try {
            block()
            fail("Expected IllegalArgumentException")
        } catch (_: IllegalArgumentException) {
            // expected
        }
    }
}
