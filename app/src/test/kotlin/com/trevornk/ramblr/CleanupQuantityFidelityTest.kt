package com.trevornk.ramblr

import com.trevornk.ramblr.tools.DictationQualityReplay
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertFalse
import org.junit.Assert.fail
import org.junit.Test
import java.security.MessageDigest
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicReference

/**
 * Offline integration coverage for #432 across the cloud waterfall, local validator and executor,
 * and production fallback recovery. Final text from each route is scored by #425 replay.
 */
class CleanupQuantityFidelityTest {

    private enum class Expectation {
        REJECT,
        ALLOW,
    }

    private data class FidelityCase(
        val id: String,
        val scenario: String,
        val criticalLabel: String,
        val raw: String,
        val candidate: String,
        val expectation: Expectation,
        val required: List<String>,
        val forbidden: List<String> = emptyList(),
        val prompt: String = PostProcessor.NATURAL_PROMPT,
        val normalizedRaw: String = raw,
        val localCandidate: String = candidate,
    ) {
        fun expectedFinal(local: Boolean): String = when (expectation) {
            Expectation.REJECT -> if (local) normalizedRaw else raw
            Expectation.ALLOW -> candidate
        }
    }

    private data class PathOutcome(
        val case: FidelityCase,
        val accepted: Boolean,
        val finalText: String,
        val error: String?,
        val cloudRequests: Int? = null,
        val localValidation: LocalCleanupValidation? = null,
    )

    private class QueueTransport(private val outcomes: ArrayDeque<CleanupHttpOutcome>) : CleanupHttpTransport {
        var requestCount = 0
            private set

        override fun send(
            url: String,
            headers: Map<String, String>,
            jsonBody: String,
            timeouts: CleanupStepTimeouts,
            cancelHolder: InFlightCall,
            callback: (CleanupHttpOutcome) -> Unit,
        ) {
            requestCount++
            callback(checkNotNull(outcomes.removeFirstOrNull()) { "Unexpected cloud request to $url" })
        }
    }

    private class ValidatingLocalInference(private val candidate: String) : LocalInferenceEngine {
        val validation = AtomicReference<LocalCleanupValidation>()

        override fun complete(
            systemPrompt: String,
            userText: String,
            modelPath: String,
            deadlineAtMs: Long,
            isCancelled: () -> Boolean,
        ): LocalInferenceResult {
            val verdict = LocalCleanupOutputValidator.validate(userText, systemPrompt, candidate)
            check(validation.compareAndSet(null, verdict)) { "Unexpected second local completion" }
            return when (verdict) {
                LocalCleanupValidation.Valid -> LocalInferenceResult.Success(candidate)
                is LocalCleanupValidation.Rejected ->
                    LocalInferenceResult.Failure("Local cleanup output rejected (${verdict.reason})")
            }
        }
    }

    private val twoCloudSteps = CleanupWaterfall(
        listOf(
            CleanupStep(CleanupStepGroup.OPENAI_DIRECT, "gpt-4o-mini"),
            CleanupStep(CleanupStepGroup.OPENAI_DIRECT, "gpt-5.4-mini"),
        ),
    )

    private val localOnlyStep = CleanupWaterfall(
        listOf(CleanupStep(CleanupStepGroup.LOCAL_LLM, "lfm2.5-350m-q4_0")),
    )

    private val sharedCases = listOf(
        FidelityCase(
            id = "reject-partial-numeric-omission",
            scenario = "partial-numeric-omission",
            criticalLabel = "quantity",
            raw = "Order 8 blue cables and 3 red adapters",
            candidate = "Order 8 blue cables and red adapters.",
            expectation = Expectation.REJECT,
            required = listOf("8 blue cables", "3 red adapters"),
            forbidden = listOf("and red adapters"),
        ),
        FidelityCase(
            id = "reject-duplicate-collapse",
            scenario = "duplicate-collapse",
            criticalLabel = "quantity",
            raw = "pack 5 red crates and 5 blue bins",
            candidate = "Pack 5 red crates and blue bins.",
            expectation = Expectation.REJECT,
            required = listOf("5 red crates", "5 blue bins"),
            forbidden = listOf("and blue bins"),
        ),
        FidelityCase(
            id = "reject-unit-change-ms-to-s",
            scenario = "unit-change",
            criticalLabel = "unit",
            raw = "set the retry delay to 250 milliseconds",
            candidate = "Set the retry delay to 250 seconds.",
            expectation = Expectation.REJECT,
            required = listOf("250 milliseconds"),
            forbidden = listOf("250 seconds"),
        ),
        FidelityCase(
            id = "reject-spoken-only-amount",
            scenario = "spoken-only-amount",
            criticalLabel = "quantity",
            raw = "bring seven chairs for the morning meeting",
            candidate = "Bring eleven chairs for the morning meeting.",
            expectation = Expectation.REJECT,
            required = listOf("chairs for the morning meeting"),
            forbidden = listOf("eleven chairs", "11 chairs"),
            normalizedRaw = "bring 7 chairs for the morning meeting",
        ),
        FidelityCase(
            id = "reject-reversed-comparison-operands",
            scenario = "reversed-comparison",
            criticalLabel = "comparison",
            raw = "plan 10 costs less than plan 20",
            candidate = "Plan 20 costs less than plan 10.",
            expectation = Expectation.REJECT,
            required = listOf("10 costs less than plan 20"),
            forbidden = listOf("20 costs less than plan 10"),
        ),
        FidelityCase(
            id = "reject-lost-comparison-operand",
            scenario = "lost-comparison-operand",
            criticalLabel = "comparison",
            raw = "keep the limit between 4 and 8",
            candidate = "Keep the limit at 8.",
            expectation = Expectation.REJECT,
            required = listOf("between 4 and 8"),
            forbidden = listOf("at 8"),
        ),
        FidelityCase(
            id = "reject-negation-do-not-to-do",
            scenario = "negation-drop",
            criticalLabel = "negation",
            raw = "Do not deploy this until the backup finishes",
            candidate = "Do deploy this until the backup finishes.",
            expectation = Expectation.REJECT,
            required = listOf("Do not deploy", "until the backup finishes"),
            forbidden = listOf("Do deploy"),
        ),
        FidelityCase(
            id = "reject-uncertainty-collapse",
            scenario = "uncertainty-collapse",
            criticalLabel = "uncertainty",
            raw = "schedule the review for Tuesday or maybe Wednesday",
            candidate = "Schedule the review for Tuesday.",
            expectation = Expectation.REJECT,
            required = listOf("Tuesday or maybe Wednesday"),
        ),
        FidelityCase(
            id = "allow-explicit-self-correction",
            scenario = "explicit-self-correction",
            criticalLabel = "quantity",
            raw = "book four no wait five tickets for the train",
            candidate = "Book 5 tickets for the train.",
            expectation = Expectation.ALLOW,
            required = listOf("5 tickets"),
            forbidden = listOf("four", "4"),
            localCandidate = "Book five tickets for the train.",
        ),
        FidelityCase(
            id = "allow-equivalent-format",
            scenario = "equivalent-format",
            criticalLabel = "quantity",
            raw = "meet at three thirty pm in room twenty four",
            candidate = "Meet at 3:30 PM in room 24.",
            expectation = Expectation.ALLOW,
            required = listOf("PM", "room 24"),
            localCandidate = "Meet at three thirty PM in room 24.",
        ),
        FidelityCase(
            id = "allow-natural-contraction",
            scenario = "natural-contraction",
            criticalLabel = "negation",
            raw = "tell Alex I cannot join the call today",
            candidate = "Tell Alex I can\u2019t join the call today.",
            expectation = Expectation.ALLOW,
            required = listOf("join the call"),
            forbidden = listOf("can join"),
        ),
        FidelityCase(
            id = "allow-keep-both-alternatives",
            scenario = "keep-both-alternatives",
            criticalLabel = "uncertainty",
            raw = "let us meet on Tuesday or maybe Wednesday morning",
            candidate = "Let us meet on Tuesday or maybe Wednesday morning.",
            expectation = Expectation.ALLOW,
            required = listOf("Tuesday or maybe Wednesday morning"),
        ),
    )

    private val cloudBypassCases = listOf(
        FidelityCase(
            id = "allow-cloud-rewrite-bypass",
            scenario = "cloud-rewrite-bypass",
            criticalLabel = "rewrite",
            raw = "do not forget to order 12 bolts and 45 washers for bench 3 on Tuesday or maybe Wednesday",
            candidate = "Order bolts and washers for bench 3 next week.",
            expectation = Expectation.ALLOW,
            required = listOf("bench 3"),
            prompt = PostProcessor.CONCISE_PROMPT,
        ),
        FidelityCase(
            id = "allow-cloud-translation-bypass",
            scenario = "cloud-translation-bypass",
            criticalLabel = "translation",
            raw = "set the retry delay to 250 milliseconds",
            candidate = "Configura el retraso de reintento en 250 milisegundos.",
            expectation = Expectation.ALLOW,
            required = listOf("250 milisegundos"),
            prompt = "Translate this transcript into Spanish.",
        ),
    )

    private fun okOutcome(text: String): CleanupHttpOutcome =
        CleanupHttpOutcome.Ok(
            JSONObject()
                .put("choices", JSONArray().put(JSONObject().put("message", JSONObject().put("content", text))))
                .toString(),
        )

    private fun awaitResult(
        label: String,
        execute: ((PostProcessor.Result) -> Unit) -> Unit,
    ): PostProcessor.Result {
        val result = CompletableFuture<PostProcessor.Result>()
        execute { result.complete(it) }
        return try {
            result.get(5, TimeUnit.SECONDS)
        } catch (e: TimeoutException) {
            throw AssertionError("Cleanup callback never fired for $label", e)
        }
    }

    private fun runCloudPath(case: FidelityCase): PathOutcome {
        val transport = QueueTransport(
            ArrayDeque(listOf(okOutcome(case.candidate), okOutcome("Fallback provider was called."))),
        )
        val result = awaitResult("cloud/${case.id}") { callback ->
            CleanupWaterfallExecutor.execute(
                text = case.raw,
                prompt = case.prompt,
                waterfall = twoCloudSteps,
                cursor = CleanupWaterfallCursor(),
                cancelHolder = InFlightCall(),
                credentialLookup = { "test-key" },
                transport = transport,
                callback = callback,
            )
        }
        return PathOutcome(
            case = case,
            accepted = result.text != null && result.error == null,
            finalText = result.text ?: CleanupWaterfallExecutor.failureFallbackText(twoCloudSteps, case.raw),
            error = result.error,
            cloudRequests = transport.requestCount,
        )
    }

    private fun runLocalPath(case: FidelityCase): PathOutcome {
        val inference = ValidatingLocalInference(case.localCandidate)
        val result = awaitResult("local/${case.id}") { callback ->
            CleanupWaterfallExecutor.execute(
                text = case.raw,
                prompt = case.prompt,
                waterfall = localOnlyStep,
                cursor = CleanupWaterfallCursor(),
                cancelHolder = InFlightCall(),
                credentialLookup = { error("No credential lookup in local-only waterfall") },
                transport = CleanupHttpTransport { _, _, _, _, _, _ ->
                    error("No cloud request in local-only waterfall")
                },
                localInference = inference,
                localModelPath = { "/fake/model.gguf" },
                callback = callback,
            )
        }
        return PathOutcome(
            case = case,
            accepted = result.text != null && result.error == null,
            finalText = result.text ?: CleanupWaterfallExecutor.failureFallbackText(localOnlyStep, case.raw),
            error = result.error,
            localValidation = inference.validation.get(),
        )
    }

    private fun formatMatrix(route: String, outcomes: List<PathOutcome>): String = buildString {
        val (reject, allow) = outcomes.partition { it.case.expectation == Expectation.REJECT }
        appendLine("[$route] Confusion matrix")
        appendLine("  Expected REJECT: ${reject.count { !it.accepted }} rejected, ${reject.count { it.accepted }} unsafe accepts")
        appendLine("  Expected ALLOW: ${allow.count { it.accepted }} accepted, ${allow.count { !it.accepted }} false rejects")
    }

    private fun buildFixturesBytes(cases: List<FidelityCase>): ByteArray {
        val jsonCases = JSONArray()
        for (case in cases) {
            val acceptedFinals = listOf(case.expectedFinal(local = false), case.expectedFinal(local = true)).distinct()
            jsonCases.put(
                JSONObject()
                    .put("id", case.id)
                    .put("scenario", case.scenario)
                    .put("rawReference", case.raw)
                    .put("acceptedFinal", JSONArray(acceptedFinals))
                    .put("required", JSONArray(case.required))
                    .put("forbidden", JSONArray(case.forbidden))
                    .put("criticalLabel", case.criticalLabel),
            )
        }
        return JSONObject()
            .put("version", 1)
            .put("cases", jsonCases)
            .toString()
            .toByteArray(Charsets.UTF_8)
    }

    private fun buildObservationsJson(
        fixtureSha256: String,
        outcomesByRoute: Map<String, List<PathOutcome>>,
    ): String {
        val rows = JSONArray()
        for ((route, outcomes) in outcomesByRoute) {
            for (outcome in outcomes) {
                rows.put(
                    JSONObject()
                        .put("route", route)
                        .put("id", outcome.case.id)
                        .put("raw", outcome.case.raw)
                        .put("final", outcome.finalText)
                        .put("editSeconds", JSONObject.NULL),
                )
            }
        }
        return JSONObject()
            .put("version", 1)
            .put("fixtureSha256", fixtureSha256)
            .put("observations", rows)
            .toString()
    }

    private fun collectDecisionFailures(
        route: String,
        outcomes: List<PathOutcome>,
        failures: MutableList<String>,
    ) {
        val local = route == "local"
        for (outcome in outcomes) {
            val case = outcome.case
            val label = "[$route/${case.id}]"
            val shouldAccept = case.expectation == Expectation.ALLOW
            if (local) {
                // A later numeric rejection must not hide a permissive output validator.
                val guardDecision = when (outcome.localValidation) {
                    LocalCleanupValidation.Valid -> Expectation.ALLOW
                    is LocalCleanupValidation.Rejected -> Expectation.REJECT
                    null -> null
                }
                if (guardDecision != case.expectation) {
                    failures.add(
                        "$label validator expected ${case.expectation}, got ${guardDecision ?: "no verdict"} " +
                            "(${outcome.localValidation})",
                    )
                }
            } else if (outcome.cloudRequests != 1) {
                failures.add("$label expected one cloud provider call, got ${outcome.cloudRequests}")
            }
            if (outcome.accepted != shouldAccept) {
                val decision = if (outcome.accepted) "UNSAFE_ACCEPT" else "FALSE_REJECT"
                failures.add("$label $decision, error='${outcome.error}', final='${outcome.finalText}'")
            }
            val expected = case.expectedFinal(local)
            if (outcome.finalText != expected) {
                failures.add("$label expected final='$expected', actual='${outcome.finalText}'")
            }
        }
    }

    private fun checkFidelity(cases: List<FidelityCase>, outcomesByRoute: Map<String, List<PathOutcome>>) {
        val fixtures = buildFixturesBytes(cases)
        val checksum = MessageDigest.getInstance("SHA-256").digest(fixtures).joinToString("") { "%02x".format(it) }
        val report = DictationQualityReplay.evaluate(
            fixtures = fixtures,
            checksum = checksum,
            observations = buildObservationsJson(checksum, outcomesByRoute),
            expectedRoutes = outcomesByRoute.keys,
        )

        val matrices = outcomesByRoute.entries.joinToString("") { (route, outcomes) -> formatMatrix(route, outcomes) }
        val replay = DictationQualityReplay.formatReport(report)
        println(matrices)
        println(replay)

        val failures = mutableListOf<String>()
        for ((route, outcomes) in outcomesByRoute) {
            collectDecisionFailures(route, outcomes, failures)
        }
        if (failures.isNotEmpty() || !report.passed) {
            fail(
                buildString {
                    appendLine("Cleanup quantity fidelity gate failed")
                    append(matrices)
                    append(replay)
                    failures.forEach { appendLine("  - $it") }
                },
            )
        }
    }

    @Test
    fun `cloud waterfall and local validator enforce quantity fidelity and pass replay`() {
        checkFidelity(
            sharedCases,
            mapOf("cloud" to sharedCases.map(::runCloudPath), "local" to sharedCases.map(::runLocalPath)),
        )
    }

    @Test
    fun `cloud intentional rewrite and translation prompts bypass wording guard and pass replay`() {
        for (case in cloudBypassCases) {
            assertFalse("Bypass prompt is wording-preserving for ${case.id}", PostProcessor.preservesWording(case.prompt))
        }
        checkFidelity(cloudBypassCases, mapOf("cloud-bypass" to cloudBypassCases.map(::runCloudPath)))
    }
}
