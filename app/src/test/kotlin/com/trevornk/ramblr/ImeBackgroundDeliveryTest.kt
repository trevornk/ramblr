package com.trevornk.ramblr

import android.text.InputType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * #284, IME host: what [ImePanelController] does with a finished/failed dictation depending on
 * whether the editor it was started in is still the bound one. The first test group is the
 * protected daily-driver path: staying in the field must change nothing (no clipboard, no
 * notification).
 */
class ImeBackgroundDeliveryTest {

    private class Runtime : ImeRuntimeControl {
        override fun onTap() {}
        override fun invalidate() {}
        override fun teardownAsync() {}
    }

    private class Harness(
        excluded: Set<String> = emptySet(),
        retention: Boolean = true,
        historyOk: Boolean = true,
        clipboardOk: Boolean = true,
    ) {
        val clipboard = mutableListOf<String>()
        val notices = mutableListOf<BackgroundNotice>()
        val commits = mutableListOf<String>()
        val histories = mutableListOf<DictationHistoryEntry>()
        val messages = mutableListOf<String>()
        val states = mutableListOf<ImeUiState>()
        var connection: Any = Any()
        var identity = ImeEditorIdentity("com.chat", 7, InputType.TYPE_CLASS_TEXT, if (retention) 0 else android.view.inputmethod.EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING)
        var generation = 1L
        val controller = ImePanelController(
            runtime = Runtime(),
            renderState = { states += it },
            editorSnapshot = { Triple(generation, identity, connection) },
            commitText = { _, t -> commits += t; true },
            recordHistory = { histories += it; historyOk },
            userMessage = { messages += it },
            isPackageExcluded = { it in excluded },
            backgroundSink = BackgroundResultSink(
                { if (clipboardOk) clipboard += it else error("denied") },
                { notices += it },
            ),
        )

        init {
            controller.onEditorChanged(generation, identity, connection)
            controller.listener.onRecordingStartRequested()
        }

        /** The user moves to a different app's editor. */
        fun switchApps(pkg: String = "com.mail") {
            generation++
            identity = ImeEditorIdentity(pkg, 9, InputType.TYPE_CLASS_TEXT)
            connection = Any()
            controller.onEditorChanged(generation, identity, connection)
        }

        fun deliver(text: String = "dictated text", cleanupError: String? = null) =
            controller.listener.deliverText(text, null, null, cleanupError, 2000)
    }

    @Test fun `an acknowledged uninstrumented IME commit has no destination proof`() {
        val h = Harness()
        val rows = mutableListOf<PipelineStage>()
        val timing = PipelineMeasurement(DeliveryRoute.IME, StopOrigin.USER, 20_000, { 20_520 }, { rows += it })
        h.controller.listener.deliverMeasuredText("hello", null, null, null, 2000, timing)
        assertEquals(listOf("hello"), h.commits)
        val row = rows.single()
        assertEquals(DeliveryOutcome.UNKNOWN, row.outcome)
        assertEquals(520L, row.transportDoneMs)
        assertNull(row.destinationChangedMs)
        assertNull(row.destinationPreDrawMs)
    }

    @Test fun `owned proof arms with the scoped payload and the same payload is written once`() {
        val armed = mutableListOf<String>()
        val writes = mutableListOf<String>()
        val rows = mutableListOf<PipelineStage>()
        val history = mutableListOf<DictationHistoryEntry>()
        val clipboard = mutableListOf<String>()
        val identity = ImeEditorIdentity("com.synthetic.notes", 7, InputType.TYPE_CLASS_TEXT, privateImeOptions = "owner")
        val connection = Any()
        val timing = PipelineMeasurement(DeliveryRoute.IME, StopOrigin.USER, 100L, { 130L }, { rows += it })
        val editor = object : OwnedDeliveryEditor {
            override val packageName = "com.synthetic.notes"
            override val fieldId = 7
            override val qualifiedFieldId = "com.synthetic.notes:id/editor"
            override val editorKey = "owner"
            override fun activeEpoch() = 9L
            override fun cancel(route: DeliveryRoute) = Unit
            override fun arm(epoch: Long, route: DeliveryRoute, payload: String, timing: PipelineMeasurement): OwnedDeliveryAttempt {
                assertEquals(9L, epoch)
                assertEquals(DeliveryRoute.IME, route)
                armed += payload
                return object : OwnedDeliveryAttempt {
                    override val key = "synthetic-attempt"
                    override fun accepted() {
                        if (writes.single() == payload) timing.visible(this, 130L, 130L)
                    }
                    override fun discard() = Unit
                }
            }
        }
        val previous = OwnedDelivery.editor
        OwnedDelivery.editor = editor
        try {
            val controller = ImePanelController(
                runtime = Runtime(),
                renderState = {},
                editorSnapshot = { Triple(1L, identity, connection) },
                commitText = { _, _ -> error("The owned commit must carry the armed proof") },
                commitOwnedText = { actual, text, attempt ->
                    assertTrue(actual === connection)
                    assertEquals("synthetic-attempt", attempt.key)
                    writes += text
                    true
                },
                recordHistory = { history += it; true },
                backgroundSink = BackgroundResultSink({ clipboard += it }, {}),
            )
            controller.listener.onRecordingStartRequested()
            controller.listener.deliverMeasuredText("global result", "raw text", null, null, 2000, timing) { pkg ->
                assertEquals("com.synthetic.notes", pkg)
                "scoped result"
            }
        } finally {
            OwnedDelivery.editor = previous
        }
        assertEquals(listOf("scoped result"), armed)
        assertEquals(armed, writes)
        assertEquals(DeliveryOutcome.DELIVERED, rows.single().outcome)
        assertEquals("raw text", history.single().rawText)
        assertEquals("global result", history.single().cleanedText)
        assertTrue(clipboard.isEmpty())
    }

    @Test fun `stale editor timing distinguishes successful copy, denied copy and private suppression`() {
        val cases = listOf(
            Harness() to DeliveryOutcome.CLIPBOARD,
            Harness(clipboardOk = false) to DeliveryOutcome.FAILED,
            Harness(retention = false) to DeliveryOutcome.CANCELLED,
        )
        for ((h, expected) in cases) {
            val rows = mutableListOf<PipelineStage>()
            val timing = PipelineMeasurement(DeliveryRoute.IME, StopOrigin.USER, 30_000, { 30_235 }, { rows += it })
            h.switchApps()
            h.controller.listener.deliverMeasuredText("hello", null, null, null, 2000, timing)
            assertTrue(h.commits.isEmpty())
            assertEquals(expected, rows.single().outcome)
            assertNull(rows.single().destinationChangedMs)
            assertEquals(if (expected == DeliveryOutcome.CANCELLED) null else 235L, rows.single().transportDoneMs)
        }
    }

    // --- daily-driver path: nothing new ---

    @Test fun `staying in the field commits and adds no clipboard write or notification`() {
        val h = Harness()
        h.deliver("hello")
        assertEquals(listOf("hello"), h.commits)
        assertTrue(h.clipboard.isEmpty())
        assertTrue(h.notices.isEmpty())
        assertEquals(listOf("hello"), h.histories.map { it.rawText })
    }

    @Test fun `a failure while still in the field adds no notification`() {
        val h = Harness()
        h.controller.listener.onDictationFailed(BackgroundFailure.FAILED)
        h.controller.listener.onDictationFailed(BackgroundFailure.NO_SPEECH)
        h.controller.listener.onDictationFailed(BackgroundFailure.TIMED_OUT)
        assertTrue(h.notices.isEmpty())
    }

    // --- target gone ---

    @Test fun `switching apps mid-transcription never types into the new editor`() {
        val h = Harness()
        h.switchApps()
        h.deliver("secret dictation")
        assertTrue("must not commit into whatever is focused now", h.commits.isEmpty())
    }

    @Test fun `switching apps copies to clipboard, saves history once, and notifies once`() {
        val h = Harness()
        h.switchApps()
        h.deliver("keep me")
        assertEquals(listOf("keep me"), h.clipboard)
        assertEquals("history is saved exactly once, not re-saved by the fallback", 1, h.histories.size)
        assertEquals(1, h.notices.size)
        val n = h.notices.single()
        assertTrue(n.text.contains("clipboard") && n.text.contains("history"))
        assertTrue(n.opensHistory)
        assertFalse("no transcript in the notification", n.text.contains("keep me") || n.title.contains("keep me"))
    }

    @Test fun `target gone with history write failing does not claim history`() {
        val h = Harness(historyOk = false)
        h.switchApps()
        h.deliver("x")
        val n = h.notices.single()
        assertFalse(n.text.contains("history"))
        assertFalse(n.opensHistory)
        assertEquals(listOf("x"), h.clipboard)
    }

    @Test fun `target gone from a no-retention editor copies and saves nothing`() {
        val h = Harness(retention = false)
        h.switchApps()
        h.deliver("private")
        assertTrue(h.clipboard.isEmpty())
        assertTrue(h.histories.isEmpty())
        assertTrue(h.commits.isEmpty())
        assertEquals(1, h.notices.size)
        assertFalse(h.notices.single().text.contains("private"))
    }

    @Test fun `switching into an excluded app copies nothing but still notifies`() {
        // The exclusion follows the editor the user is in NOW (same as the accessibility host's
        // fresh foreground read): the clipboard is a hop into that app too.
        val h = Harness(excluded = setOf("com.bank"))
        h.switchApps("com.bank")
        h.deliver("bank stuff")
        assertTrue(h.clipboard.isEmpty())
        assertTrue(h.commits.isEmpty())
        assertEquals(1, h.notices.size)
        assertFalse(h.notices.single().text.contains("on the clipboard"))
        assertTrue("history still saved: it is a local record, not a write into the excluded app", h.histories.size == 1)
    }

    @Test fun `excluded app but dictation still bound adds no notification`() {
        // Mic is blocked in an excluded app, but if the exclusion list changed mid-dictation the
        // existing suppression applies and #284 adds nothing while the editor is still current.
        val h = Harness(excluded = setOf("com.chat"))
        h.deliver("bank stuff")
        assertTrue(h.notices.isEmpty())
        assertTrue(h.clipboard.isEmpty())
        assertTrue(h.commits.isEmpty())
    }

    @Test fun `cleanup failure is disclosed when the target is gone`() {
        val h = Harness()
        h.switchApps()
        h.deliver("raw text", cleanupError = "boom")
        assertTrue(h.notices.single().text.contains("raw transcript"))
    }

    @Test fun `a clipboard failure still posts the notification`() {
        val notices = mutableListOf<BackgroundNotice>()
        val controller = ImePanelController(
            runtime = Runtime(), renderState = {},
            editorSnapshot = { Triple(1L, ImeEditorIdentity("a", 1, 1), Any()) },
            commitText = { _, _ -> true }, recordHistory = { true },
            backgroundSink = BackgroundResultSink({ error("denied") }, { notices += it }),
        )
        controller.onEditorChanged(1L, ImeEditorIdentity("a", 1, 1), Any())
        controller.listener.onRecordingStartRequested()
        controller.onEditorChanged(2L, ImeEditorIdentity("b", 2, 1), Any())
        controller.listener.deliverText("t", null, null, null, 2000)
        assertEquals(1, notices.size)
    }

    // --- failures while gone ---

    @Test fun `failure after switching apps posts one failure notice`() {
        val h = Harness()
        h.switchApps()
        h.controller.listener.onDictationFailed(BackgroundFailure.FAILED)
        assertEquals(1, h.notices.size)
        assertEquals(failureNoticeFor(BackgroundFailure.FAILED), h.notices.single())
    }

    @Test fun `failure with no dictation ever bound posts nothing`() {
        val controller = ImePanelController(Runtime(), {}, backgroundSink = BackgroundResultSink({}, { error("must not post") }))
        controller.listener.onDictationFailed(BackgroundFailure.FAILED)
    }

    @Test fun `a controller whose lifecycle was torn down reports nothing`() {
        val h = Harness()
        h.controller.onLifecycleLost(ImeLifecycleLoss.DESTROYED)
        h.controller.listener.onDictationFailed(BackgroundFailure.FAILED)
        h.deliver("late")
        assertTrue(h.notices.isEmpty())
        assertTrue(h.clipboard.isEmpty())
    }

    // --- the guard ---

    @Test fun `isCurrent does not spend the ticket`() {
        val guard = ImeDestinationGuard()
        val id = ImeEditorIdentity("a", 1, 1)
        val conn = Any()
        guard.editorChanged(1, id, conn)
        val ticket = guard.bindDictation()
        assertTrue(guard.isCurrent(ticket))
        assertTrue(guard.isCurrent(ticket))
        assertEquals(ImeCommitResult.SUCCESS, guard.commitIfCurrent(ticket, "x") { _, _ -> true })
        guard.editorChanged(2, id, conn)
        assertFalse(guard.isCurrent(ticket))
        assertFalse(guard.isCurrent(null))
    }
}
