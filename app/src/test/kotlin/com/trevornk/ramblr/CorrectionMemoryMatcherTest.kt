package com.trevornk.ramblr

import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class CorrectionMemoryMatcherTest {

    private fun rule(
        heard: String,
        intended: String,
        targetPackage: String? = null,
        id: String = "id_${heard.hashCode()}_${intended.hashCode()}_${targetPackage.hashCode()}",
    ) = CorrectionMapping(
        id = id,
        heard = heard,
        intended = intended,
        targetPackage = targetPackage,
    )

    @Test
    fun returnsOriginalTextUnchangedWhenDisabledOrNoRulesOrEmpty() {
        val rules = listOf(rule("hetzner", "Hetzner"))
        val input = "deploy to hetzner"

        assertSame(input, CorrectionMemoryMatcher.apply(input, rules, enabled = false))
        assertSame(input, CorrectionMemoryMatcher.apply(input, emptyList()))
        assertSame("", CorrectionMemoryMatcher.apply("", rules))
        assertSame("   ", CorrectionMemoryMatcher.apply("   ", rules))
        assertSame("nothing matches here", CorrectionMemoryMatcher.apply("nothing matches here", rules))
    }

    @Test
    fun appliesExactIntendedSpellingAndCapsPreservingSurroundingPunctuation() {
        val rules = listOf(
            rule("fast ai", "fast.ai"),
            rule("answer ai", "Answer.AI"),
            rule("nb dev", "nbdev"),
        )

        val result = CorrectionMemoryMatcher.apply(
            text = "Check (FAST AI), Answer AI; and NB DEV!",
            mappings = rules,
        )

        assertEquals("Check (fast.ai), Answer.AI; and nbdev!", result)
    }

    @Test
    fun enforcesWholeWordAndWhitespaceAdjacencyBoundaries() {
        val rules = listOf(
            rule("cat", "CAT"),
            rule("claude code", "Claude Code"),
        )

        assertEquals(
            "category scatter CAT",
            CorrectionMemoryMatcher.apply("category scatter cat", rules),
        )
        // Sentence boundary or punctuation between words must not match multi-word phrase.
        assertEquals(
            "Ask claude. code now; claude, code later.",
            CorrectionMemoryMatcher.apply("Ask claude. code now; claude, code later.", rules),
        )
    }

    @Test
    fun prefersLongestPhraseDeterministicallyRegardlessOfRuleOrder() {
        val shortFirst = listOf(
            rule("open ai", "OpenAI"),
            rule("open ai api", "OpenAI API"),
        )
        val longFirst = shortFirst.reversed()
        val input = "Use open ai api with open ai today."

        val expected = "Use OpenAI API with OpenAI today."
        assertEquals(expected, CorrectionMemoryMatcher.apply(input, shortFirst))
        assertEquals(expected, CorrectionMemoryMatcher.apply(input, longFirst))
    }

    @Test
    fun abstainsOnAmbiguousGlobalMappings() {
        val ambiguous = listOf(
            rule("hetzner", "Hetzner", id = "r1"),
            rule("hetzner", "Hetzner Cloud", id = "r2"),
        )
        val input = "deploy to hetzner"

        assertSame(input, CorrectionMemoryMatcher.apply(input, ambiguous))
    }

    @Test
    fun abstainsOnAmbiguousScopedMappingsForSamePackage() {
        val ambiguous = listOf(
            rule("ops", "Ops", targetPackage = "com.slack", id = "r1"),
            rule("ops", "DevOps", targetPackage = "com.slack", id = "r2"),
        )
        val input = "ping ops"

        assertSame(input, CorrectionMemoryMatcher.apply(input, ambiguous, targetPackage = "com.slack"))
    }

    @Test
    fun ambiguousLongerPhraseAbstainsWithoutFallingBackToShorterPrefix() {
        val rules = listOf(
            rule("open", "OPEN", id = "short"),
            rule("open ai", "OpenAI", id = "amb1"),
            rule("open ai", "Open AI", id = "amb2"),
        )

        assertEquals(
            "use open ai and OPEN now",
            CorrectionMemoryMatcher.apply("use open ai and open now", rules),
        )
    }

    @Test
    fun identicalDuplicateRulesAreNotAmbiguous() {
        val rules = listOf(
            rule("hetzner", "Hetzner", id = "r1"),
            rule("hetzner", "Hetzner", id = "r2"),
        )

        assertEquals("use Hetzner", CorrectionMemoryMatcher.apply("use hetzner", rules))
    }

    @Test
    fun enforcesOptionalExactTargetPackageAndUnknownTargetNeverMatchesScoped() {
        val rules = listOf(
            rule("codex", "Codex", targetPackage = null),
            rule("codex", "CodeX", targetPackage = "com.slack"),
            rule("standup", "Daily Standup", targetPackage = "com.slack"),
        )

        // Unknown (null or empty) target: global applies, scoped never matches.
        assertEquals(
            "Codex standup",
            CorrectionMemoryMatcher.apply("codex standup", rules, targetPackage = null),
        )
        assertEquals(
            "Codex standup",
            CorrectionMemoryMatcher.apply("codex standup", rules, targetPackage = ""),
        )

        // Exact package match: scoped rule applies and takes precedence over global for same phrase.
        assertEquals(
            "CodeX Daily Standup",
            CorrectionMemoryMatcher.apply("codex standup", rules, targetPackage = "com.slack"),
        )

        // Non-exact package (prefix, suffix, different case): scoped never matches.
        assertEquals(
            "Codex standup",
            CorrectionMemoryMatcher.apply("codex standup", rules, targetPackage = "com.slack.beta"),
        )
        assertEquals(
            "Codex standup",
            CorrectionMemoryMatcher.apply("codex standup", rules, targetPackage = "COM.SLACK"),
        )
    }

    @Test
    fun executesSinglePassNonCascading() {
        val rules = listOf(
            rule("alpha", "beta"),
            rule("beta", "gamma"),
            rule("ai", "open ai"),
            rule("open ai", "OpenAI"),
        )

        assertEquals(
            "beta and gamma; open ai",
            CorrectionMemoryMatcher.apply("alpha and beta; ai", rules),
        )
    }

    @Test
    fun preservesSnippetsAndDoesNotTriggerExpansionFromCorrectionOutput() {
        val snippets = listOf(
            SnippetEntry("address", "my address", "123 main st"),
            SnippetEntry("signature", "my signature", "Regards"),
        )
        val rules = listOf(
            rule("my address", "Changed"),
            rule("send my", "Changed"),
            rule("123 main st", "Changed"),
            rule("sign off", "my signature"),
            rule("standup", "Daily Standup", "com.example.notes"),
        )
        val text = "send my address, then sign off after standup"
        assertEquals(
            "send 123 main st, then my signature after Daily Standup",
            CorrectionDelivery.apply(text, rules, "com.example.notes", snippets),
        )
        assertEquals(
            "send 123 main st, then my signature after standup",
            CorrectionDelivery.apply(text, rules, null, snippets),
        )
        assertEquals(
            SnippetExpander.expand(text, snippets),
            CorrectionDelivery.apply(text, emptyList(), null, snippets),
        )
    }

    @Test
    fun preservesSymbolsAndWordBoundaries() {
        val rules = listOf(rule("c", "C"), rule("c++", "CPP"), rule("fast.ai", "Fast.AI"),
            rule("tag", "TAG"), rule("cat", "CAT"))
        assertEquals(
            "C CPP, C# c++17 fastai Fast.AI! @tag #tag TAG, cat_name cat-like ns::cat CAT",
            CorrectionMemoryMatcher.apply("c c++, C# c++17 fastai fast.ai! @tag #tag tag, cat_name cat-like ns::cat cat", rules),
        )
        assertEquals("claude\ncode", CorrectionMemoryMatcher.apply("claude\ncode", listOf(rule("claude code", "Claude Code"))))
    }

    @Test
    fun preservesPreviouslyExpandedOutputRanges() {
        val input = "send 123 main st to hetzner"
        val rules = listOf(rule("123 main st", "Changed"), rule("hetzner", "Hetzner"))
        assertEquals("send 123 main st to Hetzner", CorrectionMemoryMatcher.apply(
            input, rules, protectedRanges = listOf(5 until 16),
        ))
    }

    @Test
    fun validationEnforcesBoundsFormatUniquenessAndCapacity() {
        assertEquals(
            CorrectionValidationResult.Invalid(CorrectionValidationError.HEARD_BLANK),
            CorrectionMappingValidation.validate("   ", "OpenAI", null),
        )
        assertEquals(
            CorrectionValidationResult.Invalid(CorrectionValidationError.HEARD_NO_WORDS),
            CorrectionMappingValidation.validate("...?!", "OpenAI", null),
        )
        assertEquals(
            CorrectionValidationResult.Invalid(CorrectionValidationError.HEARD_TOO_MANY_WORDS),
            CorrectionMappingValidation.validate("one two three four five six seven eight nine", "Short", null),
        )
        assertEquals(
            CorrectionValidationResult.Invalid(CorrectionValidationError.HEARD_TOO_LONG),
            CorrectionMappingValidation.validate("a".repeat(CorrectionMappingValidation.MAX_HEARD_LENGTH + 1), "B", null),
        )
        assertEquals(
            CorrectionValidationResult.Invalid(CorrectionValidationError.HEARD_INVALID_CHARS),
            CorrectionMappingValidation.validate("line one\nline two", "Fixed", null),
        )
        assertEquals(
            CorrectionValidationResult.Invalid(CorrectionValidationError.INTENDED_INVALID_CHARS),
            CorrectionMappingValidation.validate("heard", "line one\nline two", null),
        )
        assertEquals(
            CorrectionValidationResult.Invalid(CorrectionValidationError.NO_OP_MAPPING),
            CorrectionMappingValidation.validate("OpenAI", "OpenAI", null),
        )
        assertEquals(
            CorrectionValidationResult.Invalid(CorrectionValidationError.INVALID_TARGET_PACKAGE),
            CorrectionMappingValidation.validate("codex", "Codex", "not_a_package"),
        )

        val existing = listOf(rule("open ai", "OpenAI", targetPackage = null, id = "e1"))
        // Duplicate in same scope rejected
        assertEquals(
            CorrectionValidationResult.Invalid(CorrectionValidationError.DUPLICATE_MAPPING),
            CorrectionMappingValidation.validate("Open AI", "OpenAI", null, existing = existing),
        )
        // Same heard in a different scope allowed
        assertTrue(
            CorrectionMappingValidation.validate("open ai", "OpenAI", "com.slack", existing = existing)
                is CorrectionValidationResult.Valid,
        )
        // Self-edit excluding own id allowed
        assertTrue(
            CorrectionMappingValidation.validate("open ai", "OpenAI Inc", null, existing = existing, excludingId = "e1")
                is CorrectionValidationResult.Valid,
        )
        // Capacity reached rejected for new entries
        assertEquals(
            CorrectionValidationResult.Invalid(CorrectionValidationError.CAPACITY_REACHED),
            CorrectionMappingValidation.validate("hetzner", "Hetzner", null, existing = existing, maxEntries = 1),
        )
    }
}
