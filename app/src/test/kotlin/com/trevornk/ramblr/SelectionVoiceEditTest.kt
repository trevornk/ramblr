package com.trevornk.ramblr

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SelectionVoiceEditTest {
    @Test fun requiresAResultCallerAndAnExplicitEditableDeclaration() {
        assertEquals(1_000, SelectionVoiceEdit.MAX_SELECTION_CHARS)
        assertTrue(SelectionVoiceEdit.isEligible(true, false, false, 1))
        assertTrue(SelectionVoiceEdit.isEligible(true, false, false, 100))
        assertTrue(SelectionVoiceEdit.isEligible(true, false, false, SelectionVoiceEdit.MAX_SELECTION_CHARS))
        assertFalse(SelectionVoiceEdit.isEligible(false, false, false, 100))
        assertFalse(SelectionVoiceEdit.isEligible(true, null, false, 100))
        assertFalse(SelectionVoiceEdit.isEligible(true, true, false, 100))
        assertFalse(SelectionVoiceEdit.isEligible(true, false, true, 100))
        assertFalse(SelectionVoiceEdit.isEligible(true, false, false, 0))
        assertFalse(SelectionVoiceEdit.isEligible(true, false, false, SelectionVoiceEdit.MAX_SELECTION_CHARS + 1))
    }
}
