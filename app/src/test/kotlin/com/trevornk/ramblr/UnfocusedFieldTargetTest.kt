package com.trevornk.ramblr

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class UnfocusedFieldTargetTest {
    private val own = "com.trevornk.ramblr"
    private val app = "com.example.chat"

    private fun field(
        pkg: String? = app,
        textField: Boolean = true,
        enabled: Boolean = true,
        visible: Boolean = true,
        password: Boolean = false,
        focused: Boolean = false,
    ) = FieldFacts(pkg, textField, enabled, visible, password, focused)

    private fun pick(fields: List<FieldFacts>, window: String? = app, expected: String? = app) =
        soleUnfocusedFieldIndex(window, expected, own, fields)

    @Test fun `a single unfocused field is chosen`() {
        assertEquals(1, pick(listOf(field(textField = false), field())))
    }

    @Test fun `several plausible fields are ambiguous`() {
        assertNull(pick(listOf(field(), field())))
    }

    @Test fun `invisible and disabled fields do not count toward ambiguity`() {
        assertEquals(2, pick(listOf(field(visible = false), field(enabled = false), field())))
    }

    @Test fun `a lone disabled or invisible field is never chosen`() {
        assertNull(pick(listOf(field(enabled = false))))
        assertNull(pick(listOf(field(visible = false))))
    }

    @Test fun `a password field is never chosen`() {
        assertNull(pick(listOf(field(password = true))))
    }

    @Test fun `a visible password field next to a lone other field is not guessed past`() {
        assertNull(pick(listOf(field(), field(password = true))))
    }

    @Test fun `an already focused field leaves target choice unchanged`() {
        assertNull(pick(listOf(field(focused = true))))
        assertNull(pick(listOf(field(focused = true), field())))
    }

    @Test fun `a window from another package than the one recording started in is refused`() {
        assertNull(pick(listOf(field(pkg = "com.other")), window = "com.other", expected = app))
    }

    @Test fun `Ramblr's own window is refused`() {
        assertNull(pick(listOf(field(pkg = own)), window = own, expected = null))
    }

    @Test fun `fields from a different package than the window are ignored`() {
        assertNull(pick(listOf(field(pkg = "com.other"))))
    }

    @Test fun `unknown window package is refused but unknown expected package is allowed`() {
        assertNull(pick(listOf(field()), window = null))
        assertEquals(0, pick(listOf(field()), expected = null))
    }

    @Test fun `no fields at all`() {
        assertNull(pick(emptyList()))
    }
}
