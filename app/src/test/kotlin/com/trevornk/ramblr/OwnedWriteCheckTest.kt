package com.trevornk.ramblr

import org.junit.Assert.*
import org.junit.Test

class OwnedWriteCheckTest {
    @Test fun `only the armed attempt in the current epoch can prove a same length replacement`() {
        val check = OwnedWriteCheck("tok-2", 4)
        assertNull(check.preDraw(4, "xyz", 20_500))
        assertFalse(check.mutated("tok-1", 4, "abc", "xyz", "xyz", 20_505))
        assertFalse(check.mutated("tok-2", 3, "abc", "xyz", "xyz", 20_505))
        assertFalse(check.mutated("tok-2", 4, "abc", "xyz", "uvw", 20_505))
        assertTrue(check.mutated("tok-2", 4, "abc", "xyz", "xyz", 20_510))
        assertEquals(20_510L to 20_520L, check.preDraw(4, "xyz", 20_520))
        assertNull(check.preDraw(4, "xyz", 20_530))
    }

    @Test fun `pre draw requires the exact change to still be present and cancellation clears it`() {
        val check = OwnedWriteCheck("token", 2)
        assertFalse(check.mutated("token", 2, "same", "same", "same", 5_010))
        assertTrue(check.mutated("token", 2, "raw", "new", "new", 5_020))
        assertNull(check.preDraw(2, "unrelated", 5_036))
        assertNull(check.preDraw(2, "new", 5_040))

        val cancelled = OwnedWriteCheck("token", 2)
        assertTrue(cancelled.mutated("token", 2, "raw", "new", "new", 5_020))
        cancelled.clear()
        assertNull(cancelled.preDraw(2, "new", 5_036))
        assertFalse(cancelled.mutated("token", 2, "raw", "new", "new", 5_040))
    }
}
