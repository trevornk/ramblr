package com.trevornk.ramblr

import java.io.File
import java.nio.file.Files
import java.nio.file.StandardOpenOption
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class SpokenFormattingWave3Test {
    private fun accepted(
        text: String,
        profile: CleanupProcessingProfile = CleanupProcessingProfile.CLOUD_PROMPT,
        group: CleanupStepGroup = CleanupStepGroup.OPENAI_DIRECT,
    ) = PostProcessor.Result(text, null, processing = CleanupProcessing(profile, group))

    private fun format(raw: String, accepted: String, auto: Boolean = false): SpokenFormatting.Result =
        SpokenFormattingDelivery.apply(raw, accepted(accepted), CleanupStyleIntent.NATURAL,
            if (auto) null else "en", autoSelected = auto, requestedTranslation = null)
            ?: SpokenFormatting.Result(accepted, false)

    @Test fun `question boundary tolerates punctuation and preserves nearby cleanup`() {
        assertEquals(
            SpokenFormatting.Result("The build is clean. Are we clear to proceed?", false),
            format("Um the build looks clean. Are we clear to proceed question mark",
                "The build is clean. Are we clear to proceed, question mark."),
        )
        val literal = "Do we need to retain the original question mark?"
        assertEquals(SpokenFormatting.Result(literal, false), format(literal, literal))
    }

    @Test fun `a common short period is intentional but a billing period is prose`() {
        assertEquals(SpokenFormatting.Result("Works for me.", true),
            format("Works for me period", "Works for me, period."))
        val literal = "We need to extend the billing period."
        assertEquals(SpokenFormatting.Result(literal, false), format(literal, literal))
    }

    @Test fun `auto comma needs a coherent English introducer and clause`() {
        assertEquals(
            SpokenFormatting.Result("After lunch, we review the PR.", false),
            format("after lunch comma we review the PR", "After lunch, comma we review the PR.", auto = true),
        )
        val literal = "Despues del almuerzo, comma we review the PR."
        assertEquals(SpokenFormatting.Result(literal, false), format(literal, literal, auto = true))
    }

    @Test fun `that works takes a dictated period but a trial period stays literal`() {
        val literal = "That works during the trial period."
        assertEquals(SpokenFormatting.Result(literal, false), format("That works during the trial period", literal))
        assertEquals(SpokenFormatting.Result("That works.", true), format("That works period", "That works, period."))
        assertEquals(SpokenFormatting.Result("That works.", true), format("That works period", "That works."))
    }

    @Test fun `auto recognizes will we be there but leaves the mixed language question literal`() {
        val literal = "Will we be alla question mark."
        assertEquals(SpokenFormatting.Result(literal, false), format("Will we be alla question mark", literal, auto = true))
        assertEquals(
            SpokenFormatting.Result("Will we be there?", false),
            format("Will we be there question mark", "Will we be there, question mark.", auto = true),
        )
    }

    @Test fun `repeated check and save bullets format but prose and mixed language lists stay literal`() {
        val literal = "Check the notes about the bullet point. Save the draft about the bullet point."
        assertEquals(SpokenFormatting.Result(literal, false), format(literal, literal))
        val mixed = "Bullet point Check the notes. Bullet point Save le brouillon."
        assertEquals(SpokenFormatting.Result(mixed, false), format(mixed, mixed, auto = true))
        assertEquals(
            SpokenFormatting.Result("- Check the notes.\n- Save the draft.", false),
            format(
                "Bullet point Check the notes bullet point Save the draft",
                "Bullet point Check the notes. Bullet point Save the draft.",
                auto = true,
            ),
        )
    }

    @Test fun `authored question and period stay before literal formatting phrases`() {
        for ((raw, clean) in listOf(
            "Will we be there question mark icons are in the toolbar" to
                "Will we be there? Question mark icons are in the toolbar.",
            "That works period settings are in the menu" to
                "That works. Period settings are in the menu.",
            "Will we be there the new paragraph setting controls spacing" to
                "Will we be there? The new paragraph setting controls spacing.",
            "That works the bullet point style uses a dash" to
                "That works. The bullet point style uses a dash.",
        )) {
            assertEquals(SpokenFormatting.Result(clean, false), format(raw, clean, auto = true))
        }
    }

    @Test fun `ambiguity and altered anchors leave accepted text in place`() {
        for ((raw, clean) in listOf(
            "Are we ready question mark Are we ready question mark" to "Are we ready question mark.",
            "Are we ready question mark" to "Are you ready question mark.",
            "Are we ready question mark" to "Are we nearly ready question mark.",
            "Sounds good period" to "Sounds great.",
            "Are we ready question mark" to "Are we ready? Question mark.",
            "Are we ready question mark" to "Are we ready question mark?",
            "Are we ready question mark" to "Are we ready? Any comments?",
            "The guide has a new paragraph. We review the PR." to "The guide has a new paragraph. We review the PR.",
            " New paragraph. We can ship this." to " New paragraph. We can ship this.",
            "Quote are we ready question mark" to "Are we ready question mark.",
            "We have the quote. New paragraph. We will ship it." to "We have the quote. New paragraph. We will ship it.",
            "The manual (are we ready question mark)" to "The manual (are we ready question mark).",
            "After lunch comma we review the PR" to "After lunch; comma we review the PR.",
            "Open source slash folder slash file" to "Open source slash 2026 slash file.",
            "Are we listo question mark" to "Are we listo question mark.",
        )) assertEquals(raw, SpokenFormatting.Result(clean, false), format(raw, clean, auto = raw.contains("listo")))
    }

    @Test fun `paragraphs lists and operands retain accepted wording and casing`() {
        for ((raw, clean, output) in listOf(
            Triple("The build is ready new paragraph we can ship this",
                "The build is ready. New paragraph, we can ship this.", "The build is ready.\n\nwe can ship this."),
            Triple("bullet point check the queue bullet point restart the worker",
                "Bullet point Check the queue. Bullet point Restart the worker.",
                "- Check the queue.\n- Restart the worker."),
            Triple("open repo slash scripts slash Build", "Open repo slash scripts slash Build.", "Open repo/scripts/Build."),
            Triple("check API underscore key", "Check API underscore Key.", "Check API_Key."),
            Triple("email support at example dot org", "Email Support at example dot org.", "Email Support@example.org."),
            Triple("visit https colon slash slash docs dot example dot org slash Guide",
                "Visit HTTPS colon slash slash docs dot example dot org slash Guide.",
                "Visit HTTPS://docs.example.org/Guide."),
        )) assertEquals(raw, SpokenFormatting.Result(output, false), format(raw, clean))
    }

    @Test fun `complete natural and structured profiles share delivery eligibility`() {
        val raw = "Sounds good period"
        val clean = "Sounds good, period."
        val cloud = accepted(clean)
        val local = accepted(clean, CleanupProcessingProfile.LOCAL_GENERIC_SIMPLE, CleanupStepGroup.LOCAL_LLM)
        val expected = SpokenFormatting.Result("Sounds good.", true)
        fun apply(
            result: PostProcessor.Result = cloud,
            language: String? = "en",
            auto: Boolean = false,
            style: CleanupStyleIntent = CleanupStyleIntent.NATURAL,
            translation: String? = null,
        ) = SpokenFormattingDelivery.apply(raw, result, style, language, auto, translation)
        assertEquals(expected, apply())
        assertEquals(expected, apply(local))
        assertEquals(expected, apply(local.copy(sections = PartialCleanup(2, 2))))
        assertEquals(expected, apply(style = CleanupStyleIntent.STRUCTURED))
        assertEquals(expected, apply(language = null, auto = true))
        assertEquals(expected, apply(cloud.copy(text = "Sounds good.")))
        assertNull(apply(translation = "French"))
        assertNull(apply(style = CleanupStyleIntent.TRANSLATION))
        assertNull(apply(style = CleanupStyleIntent.VERBATIM))
        assertNull(apply(style = CleanupStyleIntent.CASUAL))
        assertNull(apply(style = CleanupStyleIntent.STYLED))
        assertNull(apply(language = "fr", auto = true))
        assertNull(apply(language = null))
        assertNull(apply(cloud.copy(error = "failed")))
        assertNull(apply(local.copy(partial = PartialCleanup(1, 2))))
        assertNull(apply(local.copy(processing = local.processing?.copy(partial = PartialCleanup(1, 2)))))
        assertNull(apply(PostProcessor.Result(clean, null)))
        assertNull(apply(PostProcessor.Result(null, "failed")))
        assertNull(apply(cloud.copy(text = "Sounds good.", explicitTerminalPeriod = true)))
    }

    private data class Row(
        val family: String,
        val raw: String,
        val accepted: String,
        val desired: String = accepted,
        val auto: Boolean = false,
    )

    // Advisory comparison rows were visible to the writer. Only the task's required
    // "After lunch" example doubles as a development case. Misses are reported by family.
    private val comparison = listOf(
        Row("question", "Are you ready question mark", "Are you ready, question mark.", "Are you ready?"),
        Row("question", "Did you forget a question mark", "Did you forget a question mark?"),
        Row("question", "Who called question mark Let me know", "Who called question mark. Let me know.",
            "Who called? Let me know.", auto = true),
        Row("question", "Wait? Question mark actually never mind", "Wait? Question mark, actually never mind."),
        Row("period", "Send the draft today period", "Send the draft today, period.", "Send the draft today."),
        Row("period", "We have a thirty day grace period", "We have a 30-day grace period."),
        Row("period", "Ship it now period We can patch later", "Ship it now, period. We can patch later.",
            "Ship it now. We can patch later.", auto = true),
        Row("period", "The trial period is 14 days", "The trial period is 14 days."),
        Row("comma", "After lunch comma we review the PR", "After lunch, comma we review the PR.",
            "After lunch, we review the PR.", auto = true),
        Row("comma", "Always use the Oxford comma before and", "Always use the Oxford comma before and."),
        Row("paragraph", "That wraps up Q1 new paragraph Moving to Q2", "That wraps up Q1. New paragraph. Moving to Q2.",
            "That wraps up Q1.\n\nMoving to Q2."),
        Row("paragraph", "Start a new paragraph after the intro", "Start a new paragraph after the intro."),
        Row("list", "Bullet point Check logs bullet point Restart node", "Bullet point Check logs. Bullet point Restart node.",
            "- Check logs.\n- Restart node."),
        Row("list", "Add a bullet point about latency", "Add a bullet point about latency."),
        Row("operand", "Check user underscore id at https colon slash slash api dot ramblr dot dev slash v1",
            "Check user underscore id at https colon slash slash api dot ramblr dot dev slash v1.",
            "Check user_id at https://api.ramblr.dev/v1."),
        Row("operand", "Send a yes slash no by 12 slash 17", "Send a yes slash no by 12 slash 17."),
        Row("operand", "Open app slash src slash main", "Open app slash src slash main.", "Open app/src/main.", auto = true),
        Row("operand", "Meet Dr. Dot at the dot com office", "Meet Dr. Dot at the dot com office."),
        Row("language", "¿Dónde está la comma aquí?", "¿Dónde está la comma aquí?", auto = true),
        Row("quote", "She said \"add a period\" then run my sig", "She said \"add a period\" then run my sig."),
    )

    @Test fun `compare legacy and delivery formatter on the advisory pairs`() {
        fun baseline(row: Row): String =
            (if (row.auto) null else SpokenFormatting.apply(row.raw, row.accepted))?.text ?: row.accepted
        fun candidate(row: Row): String = format(row.raw, row.accepted, row.auto).text

        for ((name, render) in listOf("base" to ::baseline, "candidate" to ::candidate)) {
            for ((family, rows) in comparison.groupBy(Row::family)) {
                val (positive, literal) = rows.partition { it.desired != it.accepted }
                val converted = positive.count { render(it) == it.desired }
                val wrongConversions = positive.count { render(it) != it.desired && render(it) != it.accepted }
                val falseConversions = literal.count { render(it) != it.accepted }
                println("$name $family converted=$converted/${positive.size} wrong=$wrongConversions " +
                    "false=$falseConversions/${literal.size}")
                if (name == "candidate") {
                    assertEquals("$family wrong conversions", 0, wrongConversions)
                    assertEquals("$family false conversions", 0, falseConversions)
                }
            }
            // Warm the JVM and consume the result. This is a cost report, with no threshold.
            var checksum = 0
            repeat(300) { for (row in comparison) checksum += render(row).length }
            val start = System.nanoTime()
            repeat(300) { for (row in comparison) checksum += render(row).length }
            val nsPerPair = (System.nanoTime() - start) / (300 * comparison.size)
            println("$name warmed ns/pair=$nsPerPair checksum=$checksum")
        }
    }

    @Test fun `format frozen quality observations before replay without changing the source fixture`() {
        val fixture = checkNotNull(javaClass.getResourceAsStream("/transcription_eval/replay-good-v1.json"))
        val observations = fixture.bufferedReader().use { JSONObject(it.readText()) }
        val rows = observations.getJSONArray("observations")
        var changed = 0
        for (i in 0 until rows.length()) {
            val row = rows.getJSONObject(i)
            if (row.isNull("raw") || row.isNull("final")) continue
            val raw = row.getString("raw")
            val final = row.getString("final")
            val output = format(raw, final, auto = row.getString("route") == "synthetic-b").text
            if (output != final) {
                changed++
                row.put("final", output)
            }
        }
        // The owner can rerun the real CLI against this fresh observation file.
        System.getenv("RAMBLR_FORMAT_REPLAY_OUTPUT")?.let { output ->
            Files.newBufferedWriter(
                File(output).toPath(), Charsets.UTF_8, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE,
            ).use { it.write(observations.toString(2)) }
        }
        assertEquals("formatter text changes across ${rows.length()} frozen observations", 0, changed)
    }
}
