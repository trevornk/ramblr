package com.trevornk.ramblr

import com.trevornk.ramblr.SelectionVoiceCloudPlan.Ready
import com.trevornk.ramblr.SelectionVoiceCloudPlan.Unavailable
import com.trevornk.ramblr.SelectionVoiceCloudUnavailableReason.CLOUD_DISABLED
import com.trevornk.ramblr.SelectionVoiceCloudUnavailableReason.NO_CLOUD_PROVIDER
import com.trevornk.ramblr.SelectionVoiceCloudUnavailableReason.NO_KEY
import com.trevornk.ramblr.SelectionVoiceRewriteFailureReason.BLOCKED_BY_GUARD
import com.trevornk.ramblr.SelectionVoiceRewriteFailureReason.CONSENT_REQUIRED
import com.trevornk.ramblr.SelectionVoiceRewriteFailureReason.NO_CHANGE
import com.trevornk.ramblr.SelectionVoiceRewriteFailureReason.NO_USABLE_REPLY
import com.trevornk.ramblr.SelectionVoiceRewriteFailureReason.PROVIDER_FAILED
import com.trevornk.ramblr.SelectionVoiceRewriteResult.Failure
import com.trevornk.ramblr.SelectionVoiceRewriteResult.Proposal
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.Executor

class SelectionVoiceCloudRewriterTest {

    private val local = ProviderChainEntry(ProviderKind.LOCAL, "mumble-cleanup", id = "l1")
    private val openai = ProviderChainEntry(ProviderKind.OPENAI, "gpt-5.4-mini", id = "o1")
    private val openai2 = ProviderChainEntry(ProviderKind.OPENAI, "gpt-4o-mini", id = "o2")
    private val gemini = ProviderChainEntry(ProviderKind.GEMINI, "gemini-2.5-flash-lite", id = "g1")

    private fun openAiOk(content: String): CleanupHttpOutcome =
        CleanupHttpOutcome.Ok("""{"choices":[{"message":{"content":${org.json.JSONObject.quote(content)}}}]}""")

    // --- plan() ---

    @Test fun planReturnsReadyWithNonLocalEnabledCleanupEntriesHavingKeysInOrder() {
        val disabled = gemini.copy(enabled = false)
        val noCleanup = openai2.copy(useForCleanup = false)
        val keyless = ProviderChainEntry(ProviderKind.ANTHROPIC, "claude-haiku", id = "a1")
        val plan = SelectionVoiceCloudRewriter.plan(
            chain = ProviderChain(listOf(local, disabled, noCleanup, keyless, openai, gemini)),
            cloudCleanupEnabled = true,
            hasCredential = { it.id in setOf("o1", "g1") },
        )
        assertEquals(Ready(ProviderChain(listOf(openai, gemini))), plan)
    }

    @Test fun planReturnsCloudDisabledWhenToggleIsOffAndCloudEntriesExist() {
        val plan = SelectionVoiceCloudRewriter.plan(
            chain = ProviderChain(listOf(openai, local)),
            cloudCleanupEnabled = false,
            hasCredential = { true },
        )
        assertEquals(Unavailable(CLOUD_DISABLED), plan)
    }

    @Test fun planReturnsNoCloudProviderWhenOnlyLocalOrDisabledEntriesExist() {
        assertEquals(
            Unavailable(NO_CLOUD_PROVIDER),
            SelectionVoiceCloudRewriter.plan(ProviderChain(listOf(local)), cloudCleanupEnabled = true, hasCredential = { true }),
        )
        assertEquals(
            Unavailable(NO_CLOUD_PROVIDER),
            SelectionVoiceCloudRewriter.plan(
                ProviderChain(listOf(openai.copy(enabled = false), local)),
                cloudCleanupEnabled = true,
                hasCredential = { true },
            ),
        )
        assertEquals(
            Unavailable(NO_CLOUD_PROVIDER),
            SelectionVoiceCloudRewriter.plan(
                ProviderChain(listOf(openai.copy(useForCleanup = false))),
                cloudCleanupEnabled = true,
                hasCredential = { true },
            ),
        )
    }

    @Test fun planReturnsNoKeyWhenCloudProvidersLackCredentials() {
        val plan = SelectionVoiceCloudRewriter.plan(
            chain = ProviderChain(listOf(openai, gemini)),
            cloudCleanupEnabled = true,
            hasCredential = { false },
        )
        assertEquals(Unavailable(NO_KEY), plan)
    }

    // --- rewrite() ---

    @Test fun rewriteParsesTaggedOpenAiResponseIntoProposal() {
        val capturedBodies = mutableListOf<String>()
        val transport = CleanupHttpTransport { _, _, jsonBody, _, _, callback ->
            capturedBodies += jsonBody
            callback(openAiOk("<rewrite>Meeting 2027-01-12; reply by 2027-01-15.</rewrite>"))
        }
        val results = mutableListOf<SelectionVoiceRewriteResult>()
        SelectionVoiceCloudRewriter.rewrite(
            selection = "The meeting is on 2027-01-12 and your reply is due by 2027-01-15.",
            instruction = "shorten this but keep both dates",
            chain = ProviderChain(listOf(openai)),
            consentGranted = { true },
            credentialLookup = { "" },
            entryCredentialLookup = { "sk-test" },
            transport = transport,
            onResult = results::add,
        )
        assertEquals(listOf(Proposal("Meeting 2027-01-12; reply by 2027-01-15.")), results)
        assertEquals(1, capturedBodies.size)
        val userContent = org.json.JSONObject(capturedBodies.single())
            .getJSONArray("messages").getJSONObject(1).getString("content")
        assertTrue(userContent.contains("<instruction>shorten this but keep both dates</instruction>"))
    }

    @Test fun rewriteFallsThroughToSecondCloudProviderOnHttpError() {
        val outcomes = ArrayDeque<CleanupHttpOutcome>(
            listOf(
                CleanupHttpOutcome.HttpError(500, """{"error":{"message":"upstream failure"}}"""),
                openAiOk("<rewrite>Could you please send the report?</rewrite>"),
            )
        )
        var calls = 0
        val transport = CleanupHttpTransport { _, _, _, _, _, callback ->
            calls++
            callback(outcomes.removeFirst())
        }
        val results = mutableListOf<SelectionVoiceRewriteResult>()
        SelectionVoiceCloudRewriter.rewrite(
            selection = "Send the report.",
            instruction = "make this friendlier",
            chain = ProviderChain(listOf(openai, openai2)),
            consentGranted = { true },
            credentialLookup = { "" },
            entryCredentialLookup = { "sk-test" },
            transport = transport,
            onResult = results::add,
        )
        assertEquals(2, calls)
        assertEquals(listOf(Proposal("Could you please send the report?")), results)
    }

    @Test fun rewriteMapsAllProviderFailuresToProviderFailed() {
        val transport = CleanupHttpTransport { _, _, _, _, _, callback ->
            callback(CleanupHttpOutcome.HttpError(401, """{"error":{"message":"invalid api key"}}"""))
        }
        val results = mutableListOf<SelectionVoiceRewriteResult>()
        SelectionVoiceCloudRewriter.rewrite(
            selection = "Send the report.",
            instruction = "make this friendlier",
            chain = ProviderChain(listOf(openai)),
            consentGranted = { true },
            credentialLookup = { "" },
            entryCredentialLookup = { "sk-test" },
            transport = transport,
            onResult = results::add,
        )
        assertEquals(listOf(Failure(PROVIDER_FAILED)), results)
    }

    @Test fun rewriteMapsMalformedMarkupToNoUsableReply() {
        val transport = CleanupHttpTransport { _, _, _, _, _, callback ->
            callback(openAiOk("<rewrite>Unclosed edit"))
        }
        val results = mutableListOf<SelectionVoiceRewriteResult>()
        SelectionVoiceCloudRewriter.rewrite(
            selection = "Send the report.",
            instruction = "make this friendlier",
            chain = ProviderChain(listOf(openai)),
            consentGranted = { true },
            credentialLookup = { "" },
            entryCredentialLookup = { "sk-test" },
            transport = transport,
            onResult = results::add,
        )
        assertEquals(listOf(Failure(NO_USABLE_REPLY)), results)
    }

    @Test fun rewriteSurfacesGuardRejectionAndNoChangeAsFailures() {
        val dropTransport = CleanupHttpTransport { _, _, _, _, _, callback ->
            callback(openAiOk("<rewrite>Meeting 2027-01-12; reply soon.</rewrite>"))
        }
        val dropResults = mutableListOf<SelectionVoiceRewriteResult>()
        SelectionVoiceCloudRewriter.rewrite(
            selection = "The meeting is on 2027-01-12 and your reply is due by 2027-01-15.",
            instruction = "shorten this but keep both dates",
            chain = ProviderChain(listOf(openai)),
            consentGranted = { true },
            credentialLookup = { "" },
            entryCredentialLookup = { "sk-test" },
            transport = dropTransport,
            onResult = dropResults::add,
        )
        assertEquals(listOf(Failure(BLOCKED_BY_GUARD, SelectionVoiceRewriteViolation.DROPPED_NUMBER)), dropResults)

        val sameTransport = CleanupHttpTransport { _, _, _, _, _, callback ->
            callback(openAiOk("<rewrite>Send the report.</rewrite>"))
        }
        val sameResults = mutableListOf<SelectionVoiceRewriteResult>()
        SelectionVoiceCloudRewriter.rewrite(
            selection = "Send the report.",
            instruction = "make this friendlier",
            chain = ProviderChain(listOf(openai)),
            consentGranted = { true },
            credentialLookup = { "" },
            entryCredentialLookup = { "sk-test" },
            transport = sameTransport,
            onResult = sameResults::add,
        )
        assertEquals(listOf(Failure(NO_CHANGE)), sameResults)
    }

    @Test fun rewriteRefusesNetworkCallWhenConsentNotGrantedBeforeEnqueue() {
        var transportCalls = 0
        val executor = PendingExecutor()
        val transport = CleanupHttpTransport { _, _, _, _, _, _ -> transportCalls++ }
        val results = mutableListOf<SelectionVoiceRewriteResult>()

        SelectionVoiceCloudRewriter.rewrite(
            selection = "Send the report.",
            instruction = "make this friendlier",
            chain = ProviderChain(listOf(openai)),
            consentGranted = { false },
            credentialLookup = { "" },
            entryCredentialLookup = { "sk-test" },
            transport = transport,
            executor = executor,
            onResult = results::add,
        )
        executor.runAll()

        assertEquals(0, transportCalls)
        assertEquals(listOf(Failure(CONSENT_REQUIRED)), results)
    }

    @Test fun rewriteRefusesNetworkCallWhenConsentRevokedBeforeExecutorRuns() {
        var consent = true
        var transportCalls = 0
        val executor = PendingExecutor()
        val transport = CleanupHttpTransport { _, _, _, _, _, _ -> transportCalls++ }
        val results = mutableListOf<SelectionVoiceRewriteResult>()

        SelectionVoiceCloudRewriter.rewrite(
            selection = "Send the report.",
            instruction = "make this friendlier",
            chain = ProviderChain(listOf(openai)),
            consentGranted = { consent },
            credentialLookup = { "" },
            entryCredentialLookup = { "sk-test" },
            transport = transport,
            executor = executor,
            onResult = results::add,
        )

        consent = false
        executor.runAll()

        assertEquals(0, transportCalls)
        assertEquals(listOf(Failure(CONSENT_REQUIRED)), results)
    }

    @Test fun rewriteDoesNotBorrowLegacyKeyForNonBlankIdEntry() {
        val groqNoKey = ProviderChainEntry(
            kind = ProviderKind.OPENAI,
            model = "llama-3.3-70b",
            baseUrlOverride = "https://api.groq.com/openai/v1",
            id = "groq-1",
        )
        var transportCalls = 0
        val transport = CleanupHttpTransport { _, _, _, _, _, _ -> transportCalls++ }
        val results = mutableListOf<SelectionVoiceRewriteResult>()

        SelectionVoiceCloudRewriter.rewrite(
            selection = "Send the report.",
            instruction = "make this friendlier",
            chain = ProviderChain(listOf(groqNoKey)),
            consentGranted = { true },
            credentialLookup = { "sk-legacy-openai" },
            entryCredentialLookup = { "" },
            transport = transport,
            onResult = results::add,
        )

        assertEquals(0, transportCalls)
        assertEquals(listOf(Failure(PROVIDER_FAILED)), results)
    }

    @Test fun rewriteUsesLegacyKeyOnlyForBlankIdEntryAndPerEntryKeyForIdEntry() {
        val groqNoKey = ProviderChainEntry(
            kind = ProviderKind.OPENAI,
            model = "llama-3.3-70b",
            baseUrlOverride = "https://api.groq.com/openai/v1",
            id = "groq-1",
        )
        val blankIdOpenAi = ProviderChainEntry(ProviderKind.OPENAI, "gpt-5.4-mini", id = "")
        val seenUrls = mutableListOf<String>()
        val seenAuthHeaders = mutableListOf<String?>()
        val transport = CleanupHttpTransport { url, headers, _, _, _, callback ->
            seenUrls += url
            seenAuthHeaders += headers["Authorization"]
            callback(openAiOk("<rewrite>Could you please send the report?</rewrite>"))
        }
        val results = mutableListOf<SelectionVoiceRewriteResult>()

        SelectionVoiceCloudRewriter.rewrite(
            selection = "Send the report.",
            instruction = "make this friendlier",
            chain = ProviderChain(listOf(groqNoKey, blankIdOpenAi)),
            consentGranted = { true },
            credentialLookup = { kind -> if (kind == ProviderKind.OPENAI) "sk-legacy-openai" else "" },
            entryCredentialLookup = { "" },
            transport = transport,
            onResult = results::add,
        )

        assertEquals(listOf(Proposal("Could you please send the report?")), results)
        assertEquals(1, seenUrls.size)
        assertTrue(seenUrls.single().contains("api.openai.com"))
        assertEquals(listOf("Bearer sk-legacy-openai"), seenAuthHeaders)
    }

    @Test fun cancelledRequestBeforeTransportRepliesDropsLateResult() {
        var heldCallback: ((CleanupHttpOutcome) -> Unit)? = null
        var heldCancel: InFlightCall? = null
        val transport = CleanupHttpTransport { _, _, _, _, cancelHolder, callback ->
            heldCancel = cancelHolder
            heldCallback = callback
        }
        val results = mutableListOf<SelectionVoiceRewriteResult>()
        val request = SelectionVoiceCloudRewriter.rewrite(
            selection = "Send the report.",
            instruction = "make this friendlier",
            chain = ProviderChain(listOf(openai)),
            consentGranted = { true },
            credentialLookup = { "" },
            entryCredentialLookup = { "sk-test" },
            transport = transport,
            onResult = results::add,
        )
        assertFalse(request.isCancelled())
        request.cancel()
        assertTrue(request.isCancelled())
        assertTrue(checkNotNull(heldCancel).isCancelled)

        // Late transport reply arrives after cancel: must be silently dropped.
        checkNotNull(heldCallback).invoke(openAiOk("<rewrite>Could you please send the report?</rewrite>"))
        assertTrue(results.isEmpty())
    }

    @Test fun cancelledRequestRightBeforeProcessProviderChainSurvivesBeginWorkAndMakesNoTransportCall() {
        val executor = PendingExecutor()
        var transportCalls = 0
        val transport = CleanupHttpTransport { _, _, _, _, _, _ -> transportCalls++ }
        val results = mutableListOf<SelectionVoiceRewriteResult>()
        var requestRef: SelectionVoiceRewriteRequest? = null
        var consentChecks = 0

        val request = SelectionVoiceCloudRewriter.rewrite(
            selection = "Send the report.",
            instruction = "make this friendlier",
            chain = ProviderChain(listOf(openai)),
            consentGranted = {
                consentChecks++
                // Cancel after the executor's initial isCancelled() check, right before
                // PostProcessor.processProviderChain -> CleanupWaterfallExecutor.execute -> beginWork().
                if (consentChecks == 2) requestRef?.cancel()
                true
            },
            credentialLookup = { "" },
            entryCredentialLookup = { "sk-test" },
            transport = transport,
            executor = executor,
            onResult = results::add,
        )
        requestRef = request
        executor.runAll()

        assertTrue(request.isCancelled())
        assertEquals(0, transportCalls)
        assertTrue(results.isEmpty())
    }

    @Test fun cancelledRequestAfterDeliveryQueuedRevokesPostedCallback() {
        val delivery = PendingExecutor()
        val transport = CleanupHttpTransport { _, _, _, _, _, callback ->
            callback(openAiOk("<rewrite>Could you please send the report?</rewrite>"))
        }
        val results = mutableListOf<SelectionVoiceRewriteResult>()
        val request = SelectionVoiceCloudRewriter.rewrite(
            selection = "Send the report.",
            instruction = "make this friendlier",
            chain = ProviderChain(listOf(openai)),
            consentGranted = { true },
            credentialLookup = { "" },
            entryCredentialLookup = { "sk-test" },
            transport = transport,
            delivery = delivery,
            onResult = results::add,
        )
        request.cancel()
        delivery.runAll()
        assertTrue(results.isEmpty())
    }

    private class PendingExecutor : Executor {
        private val tasks = ArrayDeque<Runnable>()
        override fun execute(command: Runnable) { tasks.addLast(command) }
        fun runAll() {
            while (tasks.isNotEmpty()) tasks.removeFirst().run()
        }
    }
}
