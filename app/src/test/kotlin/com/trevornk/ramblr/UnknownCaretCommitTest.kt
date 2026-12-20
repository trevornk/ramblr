package com.trevornk.ramblr

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Native editor that hides its selection (#452): Claude / WhatsApp report -1/-1, so only an insert at
 * the editor's own caret is safe. The fake exposes raw text separately from [readText] because the
 * real node's [readText] blanks a focused editable at -1/-1 (#140).
 */
private class HiddenCaretDestination(
    var raw: String = "",
    private val before: String? = "",
    private val handsOver: Boolean = true,
    /** Raw reads (after the write) that still show the old value before the commit "lands"; MAX = never. */
    private val landsAfterRawReads: Int = 0,
    private val staleAfterWrite: Boolean = false,
    private val pasteWorks: Boolean = true,
) : TextDestination {
    val commits = mutableListOf<String>()
    var pastes = mutableListOf<String>()
    var replaceAllCalls = 0
    var placeCaretCalls = 0
    private var pendingText: String? = null
    private var readsSinceCommit = 0

    override fun acceptsDirectWrite() = true
    override fun refresh(): Boolean = !(staleAfterWrite && commits.isNotEmpty())
    private var plain = ""
    override fun readText() = plain
    override fun selectionStart() = -1
    override fun selectionEnd() = -1
    override fun prepareForWrite() {}
    override fun replaceAllText(text: String): Boolean { replaceAllCalls++; plain = text; return true }
    override fun placeCaret(position: Int) { placeCaretCalls++ }
    override fun wholeFieldWriteIsLossy() = false
    override fun pasteFromClipboard(payload: String): Boolean { pastes += payload; return pasteWorks }
    override fun commitViaInputConnection(text: String): Boolean {
        commits += text
        if (!handsOver) return false
        pendingText = text
        readsSinceCommit = 0
        return true
    }
    override fun textBeforeCaret(maxChars: Int) = before
    override fun readRawText(): String {
        pendingText?.let {
            if (landsAfterRawReads != Int.MAX_VALUE && readsSinceCommit >= landsAfterRawReads) {
                raw += it
                pendingText = null
            } else readsSinceCommit++
        }
        return raw
    }
}

private val NO_SLEEP = WritePause { }

class UnknownCaretCommitTest {
    private fun run(d: TextDestination, snap: MergeSnapshot, text: String = "world") =
        DictationTextWriter.commit(d, text, refreshMergeSnapshot = { snap }, pause = NO_SLEEP)

    // --- classifier ---
    @Test fun hintIsReady() =
        assertEquals(MergeSnapshot.READY, classifyMergeSnapshot(true, true, 7, -1, -1))
    @Test fun inRangeIsReady() {
        assertEquals(MergeSnapshot.READY, classifyMergeSnapshot(true, false, 5, 5, 5))
        assertEquals(MergeSnapshot.READY, classifyMergeSnapshot(true, false, 5, 0, 5))
        assertEquals(MergeSnapshot.READY, classifyMergeSnapshot(true, false, 0, 0, 0))
    }
    @Test fun unreportedSelectionIsCursorOnly() {
        assertEquals(MergeSnapshot.CURSOR_ONLY, classifyMergeSnapshot(true, false, 7, -1, -1))
        assertEquals(MergeSnapshot.CURSOR_ONLY, classifyMergeSnapshot(true, false, 0, -1, -1))
    }
    @Test fun mixedOrOutOfRangeIsRefused() {
        assertEquals(MergeSnapshot.REFUSED, classifyMergeSnapshot(true, false, 5, -1, 3))
        assertEquals(MergeSnapshot.REFUSED, classifyMergeSnapshot(true, false, 5, 3, -1))
        assertEquals(MergeSnapshot.REFUSED, classifyMergeSnapshot(true, false, 5, 6, 6))
        assertEquals(MergeSnapshot.REFUSED, classifyMergeSnapshot(true, false, 5, 2, 9))
    }
    @Test fun ineligibleIsRefusedWhateverTheSelection() {
        assertEquals(MergeSnapshot.REFUSED, classifyMergeSnapshot(false, false, 5, -1, -1))
        assertEquals(MergeSnapshot.REFUSED, classifyMergeSnapshot(false, true, 5, 2, 2))
        assertEquals(MergeSnapshot.REFUSED, classifyMergeSnapshot(false, false, 5, 2, 2))
    }

    // --- surrounding text extraction ---
    @Test fun beforeCaretUsesSelectionStart() {
        assertEquals("Hello", textBeforeCaretFrom("Hello world", 5, 3))
        assertEquals("Hello", textBeforeCaretFrom("Hello world", 5, 0))
        assertEquals("", textBeforeCaretFrom("", 0, 0))
        assertEquals("", textBeforeCaretFrom("", 0, -1))
        assertEquals("ab", textBeforeCaretFrom("ab", 2, 10))
    }
    @Test fun beforeCaretRejectsGarbage() {
        assertNull(textBeforeCaretFrom(null, 0, 0))
        assertNull(textBeforeCaretFrom("abc", -1, 0))
        assertNull(textBeforeCaretFrom("abc", 4, 0))
        assertNull(textBeforeCaretFrom("abc", 1, -5))
        // Window starts mid-field with nothing before the caret: the previous character is unknown.
        assertNull(textBeforeCaretFrom("abc", 0, 12))
    }

    // --- writer ---
    @Test fun emptyFieldInsertsExactTextOnce() {
        for (raw in listOf("", "Message")) {
            val d = HiddenCaretDestination(raw = raw, before = "")
            val r = run(d, MergeSnapshot.CURSOR_ONLY)
            assertEquals(InjectMethod.DIRECT, r.method)
            assertNull(r.priorText)
            assertFalse(r.mergeSnapshotUnavailable)
            assertEquals(listOf("world"), d.commits)
            assertEquals(0, d.replaceAllCalls); assertEquals(0, d.placeCaretCalls); assertTrue(d.pastes.isEmpty())
        }
    }

    @Test fun separatorFollowsTextBeforeCaret() {
        fun payload(before: String?): String {
            val d = HiddenCaretDestination(raw = "x", before = before)
            run(d, MergeSnapshot.CURSOR_ONLY)
            return d.commits.single()
        }
        assertEquals(" world", payload("Hello"))
        assertEquals("world", payload("Hello "))
        assertEquals("world", payload("Hello\n"))
        assertEquals("world", payload(null))
    }

    @Test fun delayedLandStillSingleInsertion() {
        val d = HiddenCaretDestination(raw = "", before = "", landsAfterRawReads = 3)
        val r = run(d, MergeSnapshot.CURSOR_ONLY)
        assertEquals(InjectMethod.DIRECT, r.method)
        assertEquals(1, d.commits.size)
        assertTrue(d.pastes.isEmpty())
    }

    @Test fun ambiguousWriteStopsWithoutPasteOrRetry() {
        val d = HiddenCaretDestination(raw = "", landsAfterRawReads = Int.MAX_VALUE)
        val notes = mutableListOf<String>()
        DictationTextWriter.diagnostic = { notes += it }
        try {
            val r = run(d, MergeSnapshot.CURSOR_ONLY)
            assertEquals(InjectMethod.NONE, r.method)
            assertTrue(r.mergeSnapshotUnavailable)
        } finally { DictationTextWriter.diagnostic = {} }
        assertEquals(1, d.commits.size)
        assertTrue(d.pastes.isEmpty()); assertEquals(0, d.replaceAllCalls)
        assertEquals(1, notes.size)
    }

    @Test fun staleDuringConfirmationIsAmbiguousNotLanded() {
        val d = HiddenCaretDestination(raw = "", staleAfterWrite = true)
        val r = run(d, MergeSnapshot.CURSOR_ONLY)
        assertEquals(InjectMethod.NONE, r.method)
        assertTrue(r.mergeSnapshotUnavailable)
        assertTrue(d.pastes.isEmpty())
    }

    @Test fun notHandedOverPastesOnce() {
        val d = HiddenCaretDestination(before = "Hi", handsOver = false)
        val r = run(d, MergeSnapshot.CURSOR_ONLY)
        assertEquals(InjectMethod.FROM_CLIPBOARD, r.method)
        assertEquals(listOf(" world"), d.pastes)
        assertEquals(0, d.replaceAllCalls)
    }

    @Test fun neitherChannelWorksIsNone() {
        val d = HiddenCaretDestination(handsOver = false, pasteWorks = false)
        val r = run(d, MergeSnapshot.CURSOR_ONLY)
        assertEquals(InjectMethod.NONE, r.method)
        assertFalse(r.mergeSnapshotUnavailable)
        assertEquals(1, d.pastes.size)
    }

    @Test fun refusedWritesNothing() {
        val d = HiddenCaretDestination()
        val r = run(d, MergeSnapshot.REFUSED)
        assertEquals(InjectMethod.NONE, r.method)
        assertTrue(r.mergeSnapshotUnavailable)
        assertTrue(d.commits.isEmpty() && d.pastes.isEmpty())
        assertEquals(0, d.replaceAllCalls); assertEquals(0, d.placeCaretCalls)
    }

    @Test fun readyKeepsWholeFieldMerge() {
        val d = HiddenCaretDestination()
        val r = run(d, MergeSnapshot.READY)
        // Unchanged path: composes from readText()/selection and rewrites the field.
        assertEquals(InjectMethod.DIRECT, r.method)
        assertEquals("", r.priorText)
        assertEquals(1, d.replaceAllCalls)
        assertTrue(d.commits.isEmpty())
    }
}
