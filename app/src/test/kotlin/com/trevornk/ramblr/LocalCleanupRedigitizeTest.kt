package com.trevornk.ramblr

import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test

class LocalCleanupRedigitizeTest {
    @Test fun `numbers the model spelled back out are returned as digits`() {
        val input = SpokenNumberNormalizer.normalize("meet at eight thirty in twenty twenty six")
        assertEquals(
            "Meet at 8:30 in 2026.",
            CleanupWaterfallExecutor.redigitize(input, "Meet at eight thirty in twenty twenty six."),
        )
    }

    @Test fun `a spoken digit list the model spelled out comes back as digits`() {
        val input = SpokenNumberNormalizer.normalize("one, two, three, four, five, six")
        assertEquals("1, 2, 3, 4, 5, 6.", CleanupWaterfallExecutor.redigitize(input, "One, two, three, four, five, six."))
    }

    @Test fun `failed cleanup with a local step still converts numbers`() {
        val local = CleanupWaterfall(listOf(CleanupStep(CleanupStepGroup.LOCAL_LLM, model = "local")))
        assertEquals(
            "meet at 8:30 in 2026",
            CleanupWaterfallExecutor.failureFallbackText(local, "meet at eight thirty in twenty twenty six"),
        )
    }

    @Test fun `failed cleanup without a local step returns the raw transcript`() {
        val raw = "meet at eight thirty"
        assertSame(raw, CleanupWaterfallExecutor.failureFallbackText(CleanupWaterfall(emptyList()), raw))
    }

    @Test fun `output already in digits is unchanged`() {
        val input = SpokenNumberNormalizer.normalize("meet at eight thirty")
        val accepted = "Meet at 8:30."
        assertSame(accepted, CleanupWaterfallExecutor.redigitize(input, accepted))
    }

    @Test fun `output whose renormalized values differ from the input is kept as the model wrote it`() {
        // The model added a number word the input did not have; converting it would change values.
        val input = SpokenNumberNormalizer.normalize("send it at 8:30")
        val accepted = "Send it at 8:30, two copies."
        assertSame(accepted, CleanupWaterfallExecutor.redigitize(input, accepted))
    }
}
