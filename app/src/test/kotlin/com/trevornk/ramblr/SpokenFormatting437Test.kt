package com.trevornk.ramblr

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SpokenFormatting437Test {
    private fun cleanup(
        raw: String,
        output: String,
        provider: ProviderKind,
        style: CleanupStyleIntent = CleanupStyleIntent.NATURAL,
        language: String? = "en",
        localOutput: ((String) -> LocalInferenceResult)? = null,
    ): PostProcessor.Result {
        val transport = object : CleanupHttpTransport {
            override fun send(
                url: String,
                headers: Map<String, String>,
                jsonBody: String,
                timeouts: CleanupStepTimeouts,
                cancelHolder: InFlightCall,
                callback: (CleanupHttpOutcome) -> Unit,
            ) {
                callback(CleanupHttpOutcome.Ok(
                    """{"choices":[{"message":{"content":${JSONObject.quote(output)}}}]}""",
                ))
            }
        }
        val local = object : LocalInferenceEngine {
            override fun complete(
                systemPrompt: String,
                userText: String,
                modelPath: String,
                deadlineAtMs: Long,
                isCancelled: () -> Boolean,
            ): LocalInferenceResult {
                localOutput?.let { return it(userText) }
                return when (val validation = LocalCleanupOutputValidator.validate(userText, systemPrompt, output)) {
                    is LocalCleanupValidation.Valid -> LocalInferenceResult.Success(output)
                    is LocalCleanupValidation.Rejected ->
                        LocalInferenceResult.Failure("Local cleanup output rejected (${validation.reason})")
                }
            }
        }
        var result: PostProcessor.Result? = null
        PostProcessor.processProviderChain(
            text = raw,
            prompt = PostProcessor.withKeepLanguage(
                if (style == CleanupStyleIntent.STRUCTURED) PostProcessor.STRUCTURED_PROMPT
                else PostProcessor.NATURAL_PROMPT,
            ),
            chain = ProviderChain(listOf(ProviderChainEntry(provider, "fake"))),
            cursor = CleanupWaterfallCursor(),
            cancelHolder = InFlightCall(),
            credentialLookup = { "fake-key" },
            localModelPath = { "/fake/model.gguf" },
            transport = transport,
            localInference = local,
            styleIntent = style,
            spokenLanguage = language,
            callback = { result = it },
        )
        return checkNotNull(result)
    }

    @Test fun `cloud renders a deliberate paragraph`() {
        assertParagraph(ProviderKind.OPENAI)
    }

    @Test fun `local renders a deliberate paragraph`() {
        assertParagraph(ProviderKind.LOCAL)
    }

    private fun assertParagraph(provider: ProviderKind) {
        val raw = "The draft is ready. New paragraph. The appendix needs review."
        val result = cleanup(raw, raw, provider)
        assertNull(result.error)
        assertEquals("The draft is ready.\n\nThe appendix needs review.", result.text)
    }

    private data class Fixture(val spoken: String, val formatted: String, val literal: String)

    private val fixtures = listOf(
        Fixture(
            "The draft is ready. New paragraph. The appendix needs review.",
            "The draft is ready.\n\nThe appendix needs review.",
            "The new line of phones is ready. The appendix describes a new paragraph style.",
        ),
        Fixture(
            "Start bullet list. Bullet point Review the draft. Bullet point Send the appendix. End bullet list.",
            "- Review the draft.\n- Send the appendix.",
            "The bullet point icon appears beside the draft. Bullet point Send the appendix.",
        ),
        Fixture("Are we ready: insert punctuation question mark.", "Are we ready?", "The question mark icon is ready."),
        Fixture(
            "Open parenthesis working copy close parenthesis.",
            "(working copy).",
            "Press the open parenthesis key before editing the draft.",
        ),
        Fixture("Insert path read slash write.", "read/write.", "They plan to slash prices next quarter."),
        Fixture("Insert identifier user underscore ID.", "user_ID.", "This will underscore the main point."),
        Fixture("Insert emoji thumbs up.", "👍.", "Tap the thumbs up emoji icon."),
        Fixture(
            "Insert email Support dot Desk at example dot org.",
            "Support.Desk@example.org.",
            "Stay at home dot com is a joke phrase.",
        ),
        Fixture(
            "Insert URL https colon slash slash docs dot example dot org slash Guide.",
            "https://docs.example.org/Guide.",
            "The URL guide says https colon slash slash when describing a scheme.",
        ),
        Fixture("Insert identifier app dot config dot json.", "app.config.json.", "The filename guide says app dot config dot json."),
    )

    private val naturalRoutes = listOf(ProviderKind.OPENAI, ProviderKind.LOCAL)

    private fun assertLiteralOnNaturalRoutes(raw: String) {
        val results = naturalRoutes.map { cleanup(raw, raw, it, language = "en") }
        assertEquals(raw, listOf(null, null), results.map { it.error })
        assertEquals(raw, listOf(raw, raw), results.map { it.text })
    }

    @Test fun `an emoji how-to question stays literal`() =
        assertLiteralOnNaturalRoutes("How do I insert emoji rocket?")

    @Test fun `a suggestion about an emoji stays literal`() =
        assertLiteralOnNaturalRoutes("We should insert emoji rocket.")

    @Test fun `a parenthesis how-to question stays literal`() =
        assertLiteralOnNaturalRoutes("How do I open parenthesis alpha close parenthesis?")

    @Test fun `a reported parenthesis example stays literal`() =
        assertLiteralOnNaturalRoutes("The example read open parenthesis alpha close parenthesis.")

    @Test fun `a manual explaining punctuation stays literal`() =
        assertLiteralOnNaturalRoutes("The manual explains how to insert punctuation period.")

    @Test fun `sentence insert cues in questions wrappers and reported text stay literal`() {
        for (cue in listOf(
            "Insert path read slash write",
            "Insert email Support at example dot org",
            "Insert identifier user underscore ID",
            "Insert URL https colon slash slash example dot org",
            "Insert emoji rocket",
        )) {
            for (raw in listOf(
                "$cue?",
                "$cue! was the example in the guide.",
                "$cue. That's what the manual says.",
                "$cue.\nThat was the example in the guide.",
                "The manual shows: ($cue).",
                "The manual prints [$cue].",
                "She wrote: \"$cue.\"",
            )) {
                assertLiteralOnNaturalRoutes(raw)
            }
        }
    }

    @Test fun `all families agree across compatible routes and literal pairs stay literal`() {
        val routes = naturalRoutes.map { it to CleanupStyleIntent.NATURAL } +
            (ProviderKind.OPENAI to CleanupStyleIntent.STRUCTURED)
        for ((provider, style) in routes) {
            for ((raw, expected, literal) in fixtures) {
                val formatted = cleanup(raw, raw, provider, style)
                assertNull("$provider $style $raw", formatted.error)
                assertEquals("$provider $style $raw", expected, formatted.text)
                assertEquals("$provider $style $literal", literal, cleanup(literal, literal, provider, style).text)
            }
        }
    }

    @Test fun `existing representations do not double format and uncertain syntax stays literal`() {
        for (provider in naturalRoutes) {
            for ((_, formatted, _) in fixtures) {
                assertEquals(formatted, cleanup(formatted, formatted, provider).text)
            }
            val uncertain = listOf(
                "The draft is ready. New paragraph.\n\nThe appendix needs review.",
                "Start bullet list. Bullet point Review the draft. End bullet list.",
                "Start bullet list. Bullet point Review the draft. Bullet point Send the appendix.",
                "Review the draft. Bullet point Send the appendix. Bullet point Call the team.",
                "Ready?: insert punctuation question mark.",
                "Ready!: insert punctuation exclamation mark.",
                "The draft (open parenthesis working copy close parenthesis) needs review.",
                "The draft (  open parenthesis working copy close parenthesis  ) needs review.",
                "The draft open parenthesis working copy needs review.",
                "Insert emoji unknown.",
                "Insert path read/write slash close.",
                "Insert identifier user_ID.",
                "Insert email alice@example.org.",
                "Insert URL https://example.org.",
                "Insert identifier app dot config dot json for the guide.",
                "Insert email Support at example dot unknown.",
                "They wrote: \"The draft is ready. New paragraph. The appendix needs review.\"",
                "Do not insert emoji thumbs up.",
                "Do not delete the previous paragraph.",
            )
            for (raw in uncertain) {
                assertEquals("$provider $raw", raw, cleanup(raw, raw, provider).text)
            }
        }
    }

    @Test fun `source proof preserves unrelated cleanup and fails closed on disagreement`() {
        val raw = "Um, the draft is ready. New paragraph. The appendix needs review."
        val accepted = "The draft is ready. New paragraph. The appendix needs review."
        val droppedCue = "The draft is ready. The appendix needs review."
        val literalCue = "The draft is ready. New paragraph, the appendix needs review."
        val moved = "The draft is ready. The appendix needs review. New paragraph. The report is due."
        val withUnrelatedEdit = "The draft is ready.\n\nThe appendix needs review."
        for (provider in naturalRoutes) {
            assertEquals(withUnrelatedEdit, cleanup(raw, accepted, provider).text)
            assertEquals(droppedCue, cleanup(raw, droppedCue, provider).text)
            assertEquals(accepted, cleanup(literalCue, accepted, provider).text)
            assertEquals(moved, cleanup("$raw The report is due.", moved, provider).text)
            assertEquals(
                "Insert identifier User underscore ID.",
                cleanup("Insert identifier user underscore ID.", "Insert identifier User underscore ID.", provider).text,
            )
        }
        assertEquals(
            accepted,
            cleanup(droppedCue, accepted, ProviderKind.OPENAI, CleanupStyleIntent.STRUCTURED).text,
        )
    }

    @Test fun `explicit English spoken input is required and route compatibility still applies`() {
        val (raw, expected) = fixtures.first()
        for (provider in naturalRoutes) {
            assertEquals(expected, cleanup(raw, raw, provider, language = "en").text)
            for (language in listOf(null, "", "auto", "de", "es", "unknown")) {
                assertEquals("language=$language", raw, cleanup(raw, raw, provider, language = language).text)
            }
            val verbatim = cleanup(raw, "Should not be used.", provider, CleanupStyleIntent.VERBATIM)
            assertEquals(raw, verbatim.text)
            assertEquals(CleanupProcessingProfile.VERBATIM_BYPASS, verbatim.processing?.profile)
        }
        for (style in listOf(CleanupStyleIntent.CASUAL, CleanupStyleIntent.STYLED, CleanupStyleIntent.TRANSLATION)) {
            assertEquals(style.name, raw, cleanup(raw, raw, ProviderKind.OPENAI, style).text)
        }
        assertTrue(cleanup(raw, raw, ProviderKind.LOCAL, CleanupStyleIntent.STRUCTURED).isStyleUnavailable)
    }

    @Test fun `meaning violations fail before formatting and valid quantities still pass`() {
        val raw = "Take 5 mg at bedtime. New paragraph. Do not skip breakfast."
        for (provider in naturalRoutes) {
            val valid = cleanup(raw, raw, provider)
            assertEquals("Take 5 mg at bedtime.\n\nDo not skip breakfast.", valid.text)
            for (unsafe in listOf(raw.replace("5 mg", "50 mg"), raw.replace("Do not skip", "Do skip"))) {
                val invalid = cleanup(raw, unsafe, provider)
                assertNull(invalid.text)
                assertTrue(invalid.error.orEmpty().contains("DIVERGENCE"))
            }
        }
    }

    @Test fun `paired known good model outputs have exact baseline and candidate acceptance counts`() {
        val pairs = fixtures.flatMap { (raw, _, literal) -> listOf(raw to raw, literal to literal) } + listOf(
            "Um, please share the report tomorrow." to "Please share the report tomorrow.",
            "Please meet at 4 pm, no sorry, 5 pm outside the office." to "Please meet at 5 pm outside the office.",
            "Do not take 5 mg tonight." to "Do not take 5 mg tonight.",
            "Order milk and apples." to "Order milk and apples.",
        )
        val routes = naturalRoutes.map { it to CleanupStyleIntent.NATURAL } +
            (ProviderKind.OPENAI to CleanupStyleIntent.STRUCTURED)
        for ((provider, style) in routes) {
            val baseline = pairs.map { (raw, output) -> cleanup(raw, output, provider, style, language = null) }
            val candidate = pairs.map { (raw, output) -> cleanup(raw, output, provider, style, language = "en") }
            assertEquals("$provider $style baseline", 24, baseline.count { it.text != null && it.error == null })
            assertEquals("$provider $style candidate", 24, candidate.count { it.text != null && it.error == null })
            assertEquals(baseline.map { it.processing }, candidate.map { it.processing })
        }
    }

    @Test fun `an explicit terminal period is marked for delivery`() {
        val raw = "Sounds good: insert punctuation period."
        for (provider in naturalRoutes) {
            val result = cleanup(raw, raw, provider)
            assertEquals("Sounds good.", result.text)
            assertTrue(result.explicitTerminalPeriod)
        }
        val alreadyRendered = SpokenFormatting.apply(raw, "Sounds good.")
        assertEquals(SpokenFormatting.Result("Sounds good.", explicitTerminalPeriod = true), alreadyRendered)
    }

    @Test fun `the dictation formatter consumes accepted cloud and local cleanup`() {
        val raw = "Are we ready to proceed question mark"
        val clean = "Are we ready to proceed, question mark."
        for ((provider, style) in naturalRoutes.map { it to CleanupStyleIntent.NATURAL } +
            (ProviderKind.OPENAI to CleanupStyleIntent.STRUCTURED)
        ) {
            val accepted = cleanup(raw, clean, provider, style, language = null)
            assertEquals("$provider $style", clean, accepted.text)
            assertEquals(
                "$provider $style",
                SpokenFormatting.Result("Are we ready to proceed?", false),
                SpokenFormattingDelivery.apply(raw, accepted, style, "en", false, null),
            )
        }
    }

    @Test fun `delimited emoji preserves surrounding sentences and avoids duplicate symbols`() {
        val raw = "The draft is ready. Insert emoji thumbs up end insert. The appendix needs review."
        val expected = "The draft is ready. 👍. The appendix needs review."
        for (provider in naturalRoutes) {
            val result = cleanup(raw, raw, provider, language = "en")
            assertNull(result.error)
            assertEquals(expected, result.text)
        }
        for (literal in listOf(
            "The draft is ready 👍. Insert emoji thumbs up end insert.",
            "Looks good ❤. Insert emoji red heart end insert.",
            "Insert emoji rocket end insert.\n🚀",
            "Insert emoji rocket end insert?",
            "Insert emoji rocket end insert. was the example in the guide.",
            "The guide shows (Example. Insert emoji rocket end insert. Read on).",
        )) {
            assertLiteralOnNaturalRoutes(literal)
        }
    }

    @Test fun `bare commands in surrounding discussion and punctuation without a delimiter stay literal`() {
        for (literal in listOf(
            "The draft is ready. Insert emoji thumbs up. The appendix needs review.",
            "Open parenthesis alpha close parenthesis?",
            "Open parenthesis alpha close parenthesis. That was the example.",
            "Sounds good insert punctuation period.",
            "The manual explains: insert punctuation period?",
        )) {
            assertLiteralOnNaturalRoutes(literal)
        }
    }

    @Test fun `partly cleaned local delivery preserves the raw chunks and reports the tally`() {
        val prefix = "The draft is ready. New paragraph. The appendix needs review."
        val raw = prefix + " Please keep this section with the rest of the report.".repeat(28)
        val result = cleanup(raw, raw, ProviderKind.LOCAL, localOutput = {
            if (it.startsWith("The draft")) LocalInferenceResult.Success(it)
            else LocalInferenceResult.Failure("synthetic chunk failure")
        })
        assertEquals(raw, result.text)
        assertEquals(1, result.partial?.cleanedChunks)
        assertTrue((result.partial?.totalChunks ?: 0) > 1)
        assertEquals(result.partial, result.processing?.partial)
    }
}
