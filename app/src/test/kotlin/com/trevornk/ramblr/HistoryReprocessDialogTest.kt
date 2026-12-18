package com.trevornk.ramblr

import android.app.Activity
import android.app.AlertDialog
import android.app.Application
import android.content.DialogInterface
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.TextView
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowAlertDialog

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE, application = Application::class)
class HistoryReprocessDialogTest {
    private val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
    private val saved = DictationHistoryEntry(1, "Synthetic raw note.", "Saved synthetic note.")
    private val copied = mutableListOf<String>()
    private var stored: DictationHistoryEntry? = saved
    private var attempt: HistoryReprocessSession.Attempt? = null
    private var deliver: ((HistoryReprocessResult) -> Unit)? = null
    private var closed = false
    private var saving = true

    private fun show(entry: DictationHistoryEntry, cloud: Boolean): AlertDialog {
        stored = entry
        val provider = if (cloud) {
            ProviderChainEntry(ProviderKind.OPENAI, "synthetic", "https://synthetic.example:8443/v1")
        } else {
            ProviderChainEntry(ProviderKind.LOCAL, "")
        }
        val environment = HistoryReprocessEnvironment(
            savedAccessDenial = { null },
            retentionEnabled = { saving },
            contains = { stored == it },
            entries = { listOf(provider) },
            cloudEnabled = { cloud },
            consentMissing = { false },
            credential = { "synthetic-key" },
            localModel = { HistoryLocalModel("/synthetic/model.gguf", "Test model", PostProcessor.SIMPLE_PROMPT) },
            actionCurrent = { true },
        )
        assertTrue(HistoryReprocessDialog(
            activity = activity,
            source = entry,
            environment = environment,
            title = "Synthetic entry",
            savedRoute = null,
            showDeleteConfirmation = { dismiss ->
                AlertDialog.Builder(activity).setMessage("Delete synthetic entry?")
                    .setPositiveButton("Delete") { _, _ ->
                        dismiss()
                        stored = null
                    }.show()
            },
            onClosed = { closed = true },
            copy = { copied.add(it) },
            run = { _, _, request, callback ->
                attempt = request
                deliver = callback
            },
        ).show())
        return latest()
    }

    @Test
    fun keptTranscriptCanBeComparedCopiedAndDeletedWithSavingOff() {
        val store = DictationHistoryStore.forContext(activity)
        store.add(saved)
        var retentionEnabled = false
        val environment = historyReprocessEnvironment(activity, store, { retentionEnabled })

        fun open(): AlertDialog {
            assertTrue("A retained transcript should open regardless of the saving setting", HistoryReprocessDialog(
                activity = activity,
                source = saved,
                environment = environment,
                title = "Synthetic entry",
                savedRoute = null,
                showDeleteConfirmation = { dismiss ->
                    AlertDialog.Builder(activity).setTitle("Delete synthetic entry?")
                        .setPositiveButton("Delete") { _, _ ->
                            dismiss()
                            store.delete(saved.timestamp)
                        }.show()
                },
                onClosed = {},
                copy = { copied.add(it) },
                run = { _, _, _, _ -> fail("Unexpected reprocessing") },
            ).show())
            return latest()
        }

        val dialog = open()
        assertTrue(dialog.hasText(saved.rawText))
        assertTrue(dialog.hasText(saved.cleanedText!!))
        assertFalse(dialog.button("Rerun cleanup").isEnabled)
        assertFalse(dialog.button("Translate").isEnabled)
        assertTrue(dialog.hasText("Reprocessing is unavailable while Save dictation history is off."))
        dialog.button("Copy raw").performClick()
        dialog.button("Copy cleaned").performClick()
        assertEquals(listOf(saved.rawText, saved.cleanedText), copied)
        dialog.button("Delete transcript").performClick()
        latest().getButton(DialogInterface.BUTTON_POSITIVE).performClick()
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(store.all().isEmpty())

        store.add(saved)
        retentionEnabled = true
        val enabledDialog = open()
        assertTrue(enabledDialog.button("Rerun cleanup").isEnabled)
        assertTrue(enabledDialog.button("Translate").isEnabled)
        enabledDialog.button("Rerun cleanup").performClick()
        assertTrue(latest().hasText("Choose cleanup style"))
    }

    @Test
    fun legacyComparisonRequiresExplicitCopyAndDisablesReprocessing() {
        val dialog = show(saved.copy(rawText = ""), cloud = false)
        assertTrue(dialog.hasText("Raw transcript unavailable."))
        assertTrue(dialog.hasText(saved.cleanedText!!))
        assertTrue(copied.isEmpty())
        assertFalse(dialog.button("Rerun cleanup").isEnabled)
        assertFalse(dialog.button("Translate").isEnabled)
        dialog.button("Copy cleaned").performClick()
        assertEquals(listOf(saved.cleanedText), copied)
    }

    @Test
    fun cloudDeclineNeverStartsWorkAndDisclosesExecutableHost() {
        val dialog = show(saved, cloud = true)
        chooseCasual(dialog)
        val confirmation = latest()
        assertTrue(confirmation.hasTextPart("https://synthetic.example:8443"))
        confirmation.getButton(DialogInterface.BUTTON_NEGATIVE).performClick()
        shadowOf(Looper.getMainLooper()).idle()
        assertNull(attempt)
        assertTrue(copied.isEmpty())
        assertTrue(dialog.hasText("Send declined."))
        assertTrue(dialog.button("Rerun cleanup").isEnabled)
        chooseCasual(dialog)
        latest().getButton(DialogInterface.BUTTON_POSITIVE).performClick()
        shadowOf(Looper.getMainLooper()).idle()
        assertNotNull(attempt)
    }

    @Test
    fun cancellationAndAccessibleDeleteDropLateResults() {
        val dialog = show(saved, cloud = false)
        chooseCasual(dialog)
        assertFalse(dialog.button("Rerun cleanup").isEnabled)
        dialog.button("Cancel reprocessing").performClick()
        deliver!!(HistoryReprocessResult.Candidate("Late synthetic result", null))
        assertTrue(dialog.hasText("Reprocessing cancelled."))
        assertFalse(dialog.hasText("Late synthetic result"))
        assertEquals(saved, stored)

        chooseCasual(dialog)
        dialog.button("Delete transcript").performClick()
        latest().getButton(DialogInterface.BUTTON_POSITIVE).performClick()
        shadowOf(Looper.getMainLooper()).idle()
        deliver!!(HistoryReprocessResult.Candidate("Late synthetic result", null))
        assertNull(stored)
        assertTrue(closed)
        assertFalse(dialog.hasText("Late synthetic result"))
        assertTrue(copied.isEmpty())
    }

    @Test
    fun turningSavingOffBlocksPendingCloudSendAndLateResults() {
        val dialog = show(saved, cloud = true)
        chooseCasual(dialog)
        saving = false
        latest().getButton(DialogInterface.BUTTON_POSITIVE).performClick()
        shadowOf(Looper.getMainLooper()).idle()
        assertNull(attempt)

        saving = true
        dialog.dismiss()
        shadowOf(Looper.getMainLooper()).idle()
        val reopened = show(saved, cloud = true)
        chooseCasual(reopened)
        latest().getButton(DialogInterface.BUTTON_POSITIVE).performClick()
        shadowOf(Looper.getMainLooper()).idle()
        assertNotNull(attempt)

        saving = false
        deliver!!(HistoryReprocessResult.Candidate("Late synthetic result", null))
        assertFalse(reopened.hasText("Late synthetic result"))
        assertFalse(reopened.button("Translate").isEnabled)
        assertTrue(reopened.hasText(saved.rawText))
    }

    @Test
    fun partialCandidateShowsActualRouteAndIsOnlyCopiedOnTap() {
        val dialog = show(saved, cloud = false)
        chooseCasual(dialog)
        val candidate = "Partial synthetic output."
        deliver!!(HistoryReprocessResult.Candidate(candidate, PartialCleanup(1, 2)))
        assertTrue(dialog.hasTextPart("On-device · Test model"))
        assertTrue(dialog.hasText("Partial result · 1 of 2 sections processed"))
        assertTrue(dialog.hasText(saved.rawText))
        assertTrue(dialog.hasText(saved.cleanedText!!))
        assertEquals(saved, stored)
        assertTrue(copied.isEmpty())
        dialog.button("Copy result").performClick()
        assertEquals(listOf(candidate), copied)
    }

    private fun chooseCasual(dialog: AlertDialog) {
        dialog.button("Rerun cleanup").performClick()
        latest().listView.performItemClick(null, CleanupPersonas.BUILT_IN.indexOf(CleanupPersonas.CASUAL), 0)
        latest().listView.performItemClick(null, 0, 0)
        shadowOf(Looper.getMainLooper()).idle()
    }

    private fun latest(): AlertDialog = ShadowAlertDialog.getLatestAlertDialog()
    private fun AlertDialog.button(label: String) =
        window!!.decorView.descendants().filterIsInstance<Button>().first { it.text.toString() == label }
    private fun AlertDialog.hasText(label: String) =
        window!!.decorView.descendants().filterIsInstance<TextView>().any { it.text.toString() == label }
    private fun AlertDialog.hasTextPart(label: String) =
        window!!.decorView.descendants().filterIsInstance<TextView>().any { label in it.text.toString() }

    private fun View.descendants(): Sequence<View> = sequence {
        yield(this@descendants)
        if (this@descendants is ViewGroup) {
            for (index in 0 until childCount) yieldAll(getChildAt(index).descendants())
        }
    }
}
