package com.trevornk.ramblr

import org.junit.Assert.*
import org.junit.Test

/**
 * #132: a segmented decode produces one result per speech segment, so the join has to behave when
 * a segment transcribes to nothing (silence the VAD passed through, or a model that returned an
 * empty result) -- otherwise the user gets leading/doubled spaces injected into their text.
 */
class SegmentedTranscriptTest {

    @Test fun `joins segments with a single space`() {
        assertEquals("hello world", SegmentedTranscript.join(listOf("hello", "world")))
    }

    @Test fun `drops empty and whitespace-only segments`() {
        assertEquals("hello world", SegmentedTranscript.join(listOf("hello", "", "   ", "world")))
    }

    @Test fun `trims per-segment whitespace rather than concatenating it`() {
        assertEquals("hello world", SegmentedTranscript.join(listOf("  hello ", " world  ")))
    }

    @Test fun `an all-empty list joins to an empty string`() {
        assertEquals("", SegmentedTranscript.join(listOf("", "  ")))
    }

    @Test fun `an empty list joins to an empty string`() {
        assertEquals("", SegmentedTranscript.join(emptyList()))
    }

    @Test fun `a single segment is returned trimmed and unchanged otherwise`() {
        assertEquals("just one", SegmentedTranscript.join(listOf(" just one ")))
    }

    @Test fun `preserves interior spacing within a segment`() {
        assertEquals("a  b c", SegmentedTranscript.join(listOf("a  b", "c")))
    }

    // A pause mid-sentence ends a segment, and the model closes every segment like a finished
    // sentence. A lowercase continuation means it was not one.
    @Test fun `drops the period a mid-sentence pause leaves before a lowercase continuation`() {
        assertEquals(
            "I wanted to go to Wegmans to return the French press on the way to get you.",
            SegmentedTranscript.join(
                listOf("I wanted to go to Wegmans to return.", "the French press on the way to get you."),
            ),
        )
    }

    @Test fun `drops the stray period at every pause and across an empty segment`() {
        assertEquals("we should leave around six", SegmentedTranscript.join(listOf("we should.", " ", "leave.", "around six")))
    }

    @Test fun `keeps the period when the next segment starts a new sentence`() {
        assertEquals("I went home. Then I slept.", SegmentedTranscript.join(listOf("I went home.", "Then I slept.")))
        assertEquals("I went home. 3 people came.", SegmentedTranscript.join(listOf("I went home.", "3 people came.")))
    }

    @Test fun `keeps the period before a name that starts lowercase`() {
        assertEquals("I sold it. iPhone prices fell.", SegmentedTranscript.join(listOf("I sold it.", "iPhone prices fell.")))
        assertEquals("I sold it. eBay took a cut.", SegmentedTranscript.join(listOf("I sold it.", "eBay took a cut.")))
    }

    @Test fun `keeps other closing punctuation before a lowercase continuation`() {
        for (end in listOf("?", "!", "...", "\u2026", ",")) {
            assertEquals("wait$end what", SegmentedTranscript.join(listOf("wait$end", "what")))
        }
    }

    @Test fun `keeps a period that belongs to a number or an abbreviation`() {
        assertEquals("step 3. open it", SegmentedTranscript.join(listOf("step 3.", "open it")))
        assertEquals("at 5 p.m. we left", SegmentedTranscript.join(listOf("at 5 p.m.", "we left")))
        assertEquals("ask Dr. about it", SegmentedTranscript.join(listOf("ask Dr.", "about it")))
    }

    @Test fun `keeps the final period`() {
        assertEquals("we left.", SegmentedTranscript.join(listOf("we.", "left.")))
    }
}
