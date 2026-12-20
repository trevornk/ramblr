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

    @Test fun bareNegationWordsInInstructionDoNotBypassNegationCheck() {
        assertEquals(
            Rejected(NEGATION_CHANGED),
            SelectionVoiceRewriteGuard.check(
                selection = "I cannot attend the meeting tomorrow.",
                instruction = "shorten this, don't change the meaning",
                output = "I can attend tomorrow.",
            ),
        )
        assertEquals(
            Rejected(NEGATION_CHANGED),
            SelectionVoiceRewriteGuard.check(
                selection = "We will not renew the contract.",
                instruction = "make this friendlier, not rude, and never alter the facts",
                output = "We will renew the contract!",
            ),
        )
        assertEquals(
            Rejected(NEGATION_CHANGED),
            SelectionVoiceRewriteGuard.check(
                selection = "I cannot attend tomorrow.",
                instruction = "reverse the order of the phrasing",
                output = "Tomorrow I can attend.",
            ),
        )
        assertEquals(
            Rejected(NEGATION_CHANGED),
            SelectionVoiceRewriteGuard.check(
                selection = "I cannot attend tomorrow.",
                instruction = "shorten this, don't flip the meaning",
                output = "I can attend tomorrow.",
            ),
        )
    }

    @Test fun explicitPolarityFlipInstructionsAllowNegationChanges() {
        for (instruction in listOf(
            "negate this",
            "reverse the meaning",
            "flip the meaning",
            "say I can't attend",
            "say I won't be able to attend",
            "say I don't want to attend",
        )) {
            assertEquals(
                "expected '$instruction' to allow polarity flip",
                Ok(emptySet()),
                SelectionVoiceRewriteGuard.check(
                    selection = "The team can attend the meeting tomorrow.",
                    instruction = instruction,
                    output = "The team cannot attend the meeting tomorrow.",
                ),
            )
        }
    }

    @Test fun negatedRemovalAndKeepDatesInstructionsDoNotDowngradeDroppedNumber() {
        val selection =
            "The meeting is on 2027-01-12 and your reply is due by 2027-01-15."
        val dropped = "Meeting 2027-01-12; please reply soon."

        for (instruction in listOf(
            "shorten this, don't drop the second date",
            "shorten this, do not remove or cut any numbers",
            "shorten this without losing the dates",
            "shorten this without dropping the second date",
            "shorten this without removing the deadline",
            "cut the fluff and keep both dates",
            "remove filler words, keep both dates",
        )) {
            assertEquals(
                "expected '$instruction' to reject DROPPED_NUMBER",
                Rejected(DROPPED_NUMBER),
                SelectionVoiceRewriteGuard.check(selection, instruction, dropped),
            )
        }

        // Genuine "without <noun>" removal still downgrades to warning.
        assertEquals(
            Ok(setOf(SelectionVoiceRewriteWarning.DROPPED_NUMBER)),
            SelectionVoiceRewriteGuard.check(
                selection = selection,
                instruction = "rewrite without the second date",
                output = dropped,
            ),
        )
    }

    @Test fun droppedNameRequiresWholeTokenMatchAllowingPossessive() {
        // "Tim" must NOT be satisfied by substring "time".
        assertEquals(
            Ok(setOf(SelectionVoiceRewriteWarning.NAME_DROPPED)),
            SelectionVoiceRewriteGuard.check(
                selection = "Please tell Tim about the plan.",
                instruction = "shorten this",
                output = "Let's discuss the plan next time.",
            ),
        )
        // Possessive forms satisfy the whole-token check.
        assertEquals(
            Ok(emptySet()),
            SelectionVoiceRewriteGuard.check(
                selection = "Please tell Tim about the plan.",
                instruction = "shorten this",
                output = "Tim's plan needs review.",
            ),
        )
        assertEquals(
            Ok(emptySet()),
            SelectionVoiceRewriteGuard.check(
                selection = "Please tell Tim\u2019s manager about the plan.",
                instruction = "shorten this",
                output = "Tell Tim about the plan.",
            ),
        )
    }

    @Test fun sentenceInitialModalMayQuestionIsNotTreatedAsDate() {
        assertEquals(
            Ok(emptySet()),
            SelectionVoiceRewriteGuard.check(
                selection = "May the team reschedule?",
                instruction = "make this friendlier",
                output = "Could the team reschedule?",
            ),
        )
        assertEquals(
            Ok(emptySet()),
            SelectionVoiceRewriteGuard.check(
                selection = "Hello. May our group join?",
                instruction = "make this friendlier",
                output = "Hello. Could our group join?",
            ),
        )
        // Real month "May" is still protected.
        assertEquals(
            Rejected(DROPPED_NUMBER),
            SelectionVoiceRewriteGuard.check(
                selection = "May 12 is the deadline?",
                instruction = "make this shorter",
                output = "Is that the deadline?",
            ),
        )
        assertEquals(
            Rejected(DROPPED_NUMBER),
            SelectionVoiceRewriteGuard.check(
                selection = "Does May work for you?",
                instruction = "make this shorter",
                output = "Does next month work for you?",
            ),
        )
        assertEquals(
            Rejected(DROPPED_NUMBER),
            SelectionVoiceRewriteGuard.check(
                selection = "May works for me.",
                instruction = "make this shorter",
                output = "That month works for me.",
            ),
        )
    }

    @Test fun monthAbbreviationsAndThousandsGroupingMatchEquivalently() {
        assertEquals(
            Ok(emptySet()),
            SelectionVoiceRewriteGuard.check(
                selection = "The deadline is January 3.",
                instruction = "shorten this",
                output = "Due Jan 3.",
            ),
        )
        assertEquals(
            Ok(emptySet()),
            SelectionVoiceRewriteGuard.check(
                selection = "Meetings on September 15 and December 2.",
                instruction = "shorten this",
                output = "Meet Sept. 15 and Dec 2.",
            ),
        )
        assertEquals(
            Ok(emptySet()),
            SelectionVoiceRewriteGuard.check(
                selection = "The meeting is on Sep 15.",
                instruction = "spell it out",
                output = "The meeting is on September 15.",
            ),
        )
        assertEquals(
            Ok(emptySet()),
            SelectionVoiceRewriteGuard.check(
                selection = "The invoice total is $1,000 for February 10.",
                instruction = "shorten this",
                output = "Invoice: $1000, Feb 10.",
            ),
        )
        assertEquals(
            Ok(emptySet()),
            SelectionVoiceRewriteGuard.check(
                selection = "Budget is 1000 dollars.",
                instruction = "format cleanly",
                output = "Budget: $1,000.",
            ),
        )
        // Changed or dropped month/number still blocks.
        assertEquals(
            Rejected(INVENTED_NUMBER),
            SelectionVoiceRewriteGuard.check(
                selection = "The deadline is January 3.",
                instruction = "shorten this",
                output = "Due Feb 3.",
            ),
        )
        assertEquals(
            Rejected(DROPPED_NUMBER),
            SelectionVoiceRewriteGuard.check(
                selection = "The deadline is Jan 3.",
                instruction = "shorten this",
                output = "Due soon.",
            ),
        )
        assertEquals(
            Rejected(INVENTED_NUMBER),
            SelectionVoiceRewriteGuard.check(
                selection = "The invoice total is $1,000.",
                instruction = "shorten this",
                output = "Invoice: $100.",
            ),
        )
    }
}
