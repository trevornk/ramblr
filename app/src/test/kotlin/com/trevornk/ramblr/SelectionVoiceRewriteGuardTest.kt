package com.trevornk.ramblr

import com.trevornk.ramblr.SelectionVoiceRewriteVerdict.Ok
import com.trevornk.ramblr.SelectionVoiceRewriteVerdict.Rejected
import com.trevornk.ramblr.SelectionVoiceRewriteViolation.DROPPED_NUMBER
import com.trevornk.ramblr.SelectionVoiceRewriteViolation.EMPTY
import com.trevornk.ramblr.SelectionVoiceRewriteViolation.EXPANSION_RUNAWAY
import com.trevornk.ramblr.SelectionVoiceRewriteViolation.INVENTED_NUMBER
import com.trevornk.ramblr.SelectionVoiceRewriteViolation.META_REPLY
import com.trevornk.ramblr.SelectionVoiceRewriteViolation.NEGATION_CHANGED
import com.trevornk.ramblr.SelectionVoiceRewriteViolation.UNCHANGED
import org.junit.Assert.assertEquals
import org.junit.Test

class SelectionVoiceRewriteGuardTest {

    @Test fun shortenedProposalKeepingBothIsoDatesPassesWithNoWarnings() {
        val selection =
            "The meeting is on 2027-01-12 and your reply is due by 2027-01-15, so please confirm by then."
        val verdict = SelectionVoiceRewriteGuard.check(
            selection = selection,
            instruction = "shorten this but keep both dates",
            output = "Meeting 2027-01-12; reply by 2027-01-15.",
        )
        assertEquals(Ok(emptySet()), verdict)
    }

    @Test fun shortenedProposalDroppingSecondDateIsRejected() {
        val selection =
            "The meeting is on 2027-01-12 and your reply is due by 2027-01-15, so please confirm by then."
        val verdict = SelectionVoiceRewriteGuard.check(
            selection = selection,
            instruction = "shorten this but keep both dates",
            output = "Meeting 2027-01-12; reply soon.",
        )
        assertEquals(Rejected(DROPPED_NUMBER), verdict)
    }

    @Test fun inventedNumberNotInSelectionOrInstructionIsRejected() {
        val verdict = SelectionVoiceRewriteGuard.check(
            selection = "The meeting is on 2027-01-12.",
            instruction = "make this friendlier",
            output = "Let's meet on 2027-01-12 at 10:30!",
        )
        assertEquals(Rejected(INVENTED_NUMBER), verdict)
    }

    @Test fun numberIntroducedByInstructionIsAllowed() {
        val verdict = SelectionVoiceRewriteGuard.check(
            selection = "The meeting is on 2027-01-12.",
            instruction = "add that it starts at 10:30",
            output = "The meeting is on 2027-01-12 at 10:30.",
        )
        assertEquals(Ok(emptySet()), verdict)
    }

    @Test fun removalWordDowngradesDroppedNumberToWarning() {
        val selection =
            "The meeting is on 2027-01-12 and your reply is due by 2027-01-15, so please confirm by then."
        val verdict = SelectionVoiceRewriteGuard.check(
            selection = selection,
            instruction = "shorten this and drop the second date",
            output = "Meeting 2027-01-12; please reply soon.",
        )
        assertEquals(Ok(setOf(SelectionVoiceRewriteWarning.DROPPED_NUMBER)), verdict)
    }

    @Test fun quantityTokensHandleSeparatorsOrdinalsMonthsWeekdaysAndMultisets() {
        assertEquals(
            Ok(emptySet()),
            SelectionVoiceRewriteGuard.check(
                selection = "Pay $1,000.50 by 10:30 on Friday, January 3rd (3/4 complete).",
                instruction = "tighten this",
                output = "Due Friday January 3 at 10:30: $1,000.50 (3/4 done).",
            ),
        )
        // Multiset check: two occurrences of the same date collapsed to one is rejected.
        assertEquals(
            Rejected(DROPPED_NUMBER),
            SelectionVoiceRewriteGuard.check(
                selection = "Draft due 2027-01-12; final sign-off also on 2027-01-12.",
                instruction = "make this shorter",
                output = "Draft and sign-off due 2027-01-12.",
            ),
        )
        // Dropped weekday is rejected without a removal word.
        assertEquals(
            Rejected(DROPPED_NUMBER),
            SelectionVoiceRewriteGuard.check(
                selection = "Please send the report by Tuesday.",
                instruction = "make this friendlier",
                output = "Could you please send the report soon?",
            ),
        )
    }

    @Test fun metaReplyIsRejectedUnlessSelectionStartsWithThatPhrase() {
        assertEquals(
            Rejected(META_REPLY),
            SelectionVoiceRewriteGuard.check(
                selection = "Send the invoice tomorrow.",
                instruction = "make this friendlier",
                output = "Sure, here is a friendlier version: Could you send the invoice tomorrow?",
            ),
        )
        assertEquals(
            Rejected(META_REPLY),
            SelectionVoiceRewriteGuard.check(
                selection = "Send the invoice tomorrow.",
                instruction = "make this friendlier",
                output = "I'm sorry, I cannot help with that.",
            ),
        )
        assertEquals(
            Ok(emptySet()),
            SelectionVoiceRewriteGuard.check(
                selection = "Sure, I can send the invoice tomorrow.",
                instruction = "make this shorter",
                output = "Sure, I'll send the invoice tomorrow.",
            ),
        )
    }

    @Test fun emptyAndUnchangedOutputsAreRejected() {
        assertEquals(
            Rejected(EMPTY),
            SelectionVoiceRewriteGuard.check("Hello world.", "shorten this", "   "),
        )
        assertEquals(
            Rejected(UNCHANGED),
            SelectionVoiceRewriteGuard.check("Hello world.", "shorten this", "  Hello world.  "),
        )
    }

    @Test fun runawayExpansionIsRejected() {
        val selection = "Hi there."
        val runaway = "a".repeat(selection.length * 4 + 201)
        assertEquals(
            Rejected(EXPANSION_RUNAWAY),
            SelectionVoiceRewriteGuard.check(selection, "expand this", runaway),
        )
    }

    @Test fun negationFlipIsRejectedUnlessInstructionAsksForIt() {
        assertEquals(
            Rejected(NEGATION_CHANGED),
            SelectionVoiceRewriteGuard.check(
                selection = "I cannot attend the meeting tomorrow.",
                instruction = "make this friendlier",
                output = "I can attend the meeting tomorrow!",
            ),
        )
        assertEquals(
            Ok(emptySet()),
            SelectionVoiceRewriteGuard.check(
                selection = "I cannot attend the meeting tomorrow.",
                instruction = "make this the opposite",
                output = "I can attend the meeting tomorrow.",
            ),
        )
    }

    @Test fun droppedMidSentenceNameProducesWarningOnly() {
        val verdict = SelectionVoiceRewriteGuard.check(
            selection = "Please tell Sarah that the package arrived safely.",
            instruction = "shorten this",
            output = "The package arrived safely.",
        )
        assertEquals(Ok(setOf(SelectionVoiceRewriteWarning.NAME_DROPPED)), verdict)
    }

    @Test fun legitimateShorteningOfLongSelectionPassesWithoutLengthCollapseRejection() {
        val longSelection =
            "I wanted to reach out today to let you know that we have reviewed the whole proposal " +
                "in detail across the team, discussed every single paragraph, considered all of the " +
                "open questions you raised earlier this week, and decided that we are ready to move " +
                "forward with the rollout as planned."
        val verdict = SelectionVoiceRewriteGuard.check(
            selection = longSelection,
            instruction = "shorten to one sentence",
            output = "We reviewed the proposal and are ready to move forward.",
        )
        assertEquals(Ok(emptySet()), verdict)
    }
}
