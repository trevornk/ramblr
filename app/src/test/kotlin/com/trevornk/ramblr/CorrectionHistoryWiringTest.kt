package com.trevornk.ramblr

import android.app.AlertDialog
import android.content.Intent
import android.os.Looper
import android.text.Selection
import android.text.Spannable
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.TextView
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowAlertDialog

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class CorrectionHistoryWiringTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private val store get() = CorrectionMemoryStore.forContext(app)

    @Test fun savedDetailsOfferReprocessingAndCorrectionWithoutEditingHistoryOnCancel() {
        val details = openSavedEntry()
        val history = DictationHistoryStore.forContext(app)
        val saved = history.all()
        val buttons = details.window!!.decorView.descendants().filterIsInstance<android.widget.Button>().toList()
        assertTrue(buttons.any { it.text == "Rerun cleanup" })
        assertTrue(buttons.any { it.text == "Copy raw" })
        buttons.single { it.tag == "history_correct_action" }.performClick()
        ShadowAlertDialog.getLatestAlertDialog().cancel()
        assertTrue(details.isShowing)
        assertEquals(saved, history.all())
        assertTrue(store.all().isEmpty())
    }

    private fun openHistory() {
        DictationHistoryStore.forContext(app).add(DictationHistoryEntry(1L, "send kubernetis today", null))
        val intent = Intent(app, DataLogsActivity::class.java).putExtra(DataLogsActivity.EXTRA_SHOW_HISTORY, true)
        Robolectric.buildActivity(DataLogsActivity::class.java, intent).setup()
    }

    private fun View.descendants(): Sequence<View> = sequence {
        yield(this@descendants)
        if (this@descendants is ViewGroup) {
            for (index in 0 until childCount) yieldAll(getChildAt(index).descendants())
        }
    }

    private fun openSavedEntry(): AlertDialog {
        openHistory()
        val history = ShadowAlertDialog.getLatestAlertDialog()
        history.window!!.decorView.descendants().first { view ->
            view.isClickable && view.findViewWithTag<TextView>("subtitle")?.text == "send kubernetis today"
        }.performClick()
        return ShadowAlertDialog.getLatestAlertDialog()
    }

    @Test fun historyManagerIsReachable() {
        openHistory()
        val history = ShadowAlertDialog.getLatestAlertDialog()
        history.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
        shadowOf(Looper.getMainLooper()).idle()
        val manager = ShadowAlertDialog.getLatestAlertDialog()
        assertEquals(app.getString(R.string.correction_add), manager.getButton(AlertDialog.BUTTON_POSITIVE).text)
    }

    @Test fun historyCorrectionWithNoSelectionStartsEmpty() {
        val history = openSavedEntry()
        val action = history.window!!.decorView.findViewWithTag<TextView>("history_correct_action")
        assertNotNull(action)
        action.performClick()
        ShadowAlertDialog.getLatestAlertDialog().getButton(AlertDialog.BUTTON_POSITIVE).performClick()
        val editor = ShadowAlertDialog.getLatestAlertDialog()
        assertEquals("", editor.window!!.decorView.findViewWithTag<EditText>(VocabularyCorrectionDialog.TAG_HEARD).text.toString())
        assertFalse(editor.getButton(AlertDialog.BUTTON_POSITIVE).isEnabled)
        assertTrue(store.all().isEmpty())
    }

    @Test fun historySelectionOnlyFillsHeardAndSaveRequiresConfirmation() {
        val history = openSavedEntry()
        history.window!!.decorView.findViewWithTag<TextView>("history_correct_action").performClick()
        val picker = ShadowAlertDialog.getLatestAlertDialog()
        val source = picker.window!!.decorView.findViewWithTag<TextView>("history_correction_source")
        Selection.setSelection(source.text as Spannable, 5, 15)
        picker.getButton(AlertDialog.BUTTON_POSITIVE).performClick()

        val editor = ShadowAlertDialog.getLatestAlertDialog()
        val fields = editor.window!!.decorView
        assertEquals("kubernetis", fields.findViewWithTag<EditText>(VocabularyCorrectionDialog.TAG_HEARD).text.toString())
        val intended = fields.findViewWithTag<EditText>(VocabularyCorrectionDialog.TAG_INTENDED)
        assertEquals("", intended.text.toString())
        assertEquals("", fields.findViewWithTag<EditText>(VocabularyCorrectionDialog.TAG_PACKAGE).text.toString())
        intended.setText("Kubernetes")
        assertTrue(store.all().isEmpty())
        editor.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
        assertEquals("Kubernetes", store.all().single().intended)
    }
}
