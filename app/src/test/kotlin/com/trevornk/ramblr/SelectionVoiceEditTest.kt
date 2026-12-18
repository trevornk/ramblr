package com.trevornk.ramblr

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SelectionVoiceEditTest {
    private val selection =
        "Please note that the meeting will take place on 2027-01-12 and that your reply is due by 2027-01-15."

    @Test fun shortensTheSelectionAndPreservesBothExactDates() {
        assertEquals(
            "Note that the meeting will take place on 2027-01-12 and that your reply is due by 2027-01-15.",
            SelectionVoiceEdit.shorten(selection, "Shorten this."),
        )
    }

    @Test fun acceptsTheExplicitRequestToKeepBothDates() {
        assertEquals(
            "Note that the meeting will take place on 2027-01-12 and that your reply is due by 2027-01-15.",
            SelectionVoiceEdit.shorten(selection, "Make it shorter, but keep both dates."),
        )
    }

    @Test fun rejectsUnsupportedCommandsAndSelectionsWithoutSupportedFiller() {
        assertNull(SelectionVoiceEdit.shorten(selection, "Shorten this and drop the second date"))
        assertNull(SelectionVoiceEdit.shorten(selection, "Do not shorten this"))
        assertNull(SelectionVoiceEdit.shorten(selection, "Send this"))
        assertNull(SelectionVoiceEdit.shorten(selection, ""))
        assertNull(SelectionVoiceEdit.shorten("Meet on 2027-01-12.", "Shorten this"))
        assertNull(SelectionVoiceEdit.shorten("Please note that \"draft\" is a label.", "Shorten this"))
    }

    @Test fun requiresAResultCallerAndAnExplicitEditableDeclaration() {
        assertTrue(SelectionVoiceEdit.isEligible(true, false, false, 100))
        assertFalse(SelectionVoiceEdit.isEligible(false, false, false, 100))
        assertFalse(SelectionVoiceEdit.isEligible(true, null, false, 100))
        assertFalse(SelectionVoiceEdit.isEligible(true, true, false, 100))
        assertFalse(SelectionVoiceEdit.isEligible(true, false, true, 100))
        assertFalse(SelectionVoiceEdit.isEligible(true, false, false, 0))
        assertFalse(SelectionVoiceEdit.isEligible(true, false, false, 1001))
    }
}
