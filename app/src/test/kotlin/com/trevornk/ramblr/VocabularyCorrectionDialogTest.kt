package com.trevornk.ramblr

import android.app.Activity
import android.app.AlertDialog
import android.text.InputType
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.TextView
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowAlertDialog
import org.robolectric.shadows.ShadowLooper
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class VocabularyCorrectionDialogTest {
    @get:Rule val folder = TemporaryFolder()

    private val activity by lazy { Robolectric.buildActivity(Activity::class.java).setup().get() }
    private val file by lazy { File(folder.root, "rules.jsonl") }
    private val store by lazy { CorrectionMemoryStore(file) }

    @Test
    fun startsEmptyAndRejectLeavesNoFile() {
        val dialog = editor()
        assertEquals("", dialog.field(VocabularyCorrectionDialog.TAG_HEARD).text.toString())
        assertEquals("", dialog.field(VocabularyCorrectionDialog.TAG_INTENDED).text.toString())
        assertEquals("", dialog.field(VocabularyCorrectionDialog.TAG_PACKAGE).text.toString())
        assertFalse(dialog.save.isEnabled)
        dialog.enter("fast html", "FastHTML")
        assertTrue(dialog.save.isEnabled)
        dialog.click(AlertDialog.BUTTON_NEGATIVE)
        assertFalse(file.exists())
    }

    @Test
    fun acceptsOnlyShortSingleLineSelections() {
        assertEquals("", CorrectionMappingValidation.selectedPhrase("line one\nline two"))
        assertEquals("", CorrectionMappingValidation.selectedPhrase("a".repeat(121)))
        assertEquals("", CorrectionMappingValidation.selectedPhrase("one two three four five six seven eight nine"))
        assertEquals("fast html", CorrectionMappingValidation.selectedPhrase("  fast html  "))
        assertEquals("fast html", editor("  fast html  ").field(VocabularyCorrectionDialog.TAG_HEARD).text.toString())
        assertFalse(file.exists())
    }

    @Test
    fun previewsExactReplacementAndDeliberatePackageBeforeSave() {
        val dialog = editor()
        dialog.enter("FastHTML", "FastHTML")
        assertFalse(dialog.save.isEnabled)
        dialog.enter("fast html", "FastHTML")
        assertTrue(dialog.preview.contains("“fast html” → “FastHTML”"))
        assertTrue(dialog.preview.contains("All apps"))
        val scope = dialog.field(VocabularyCorrectionDialog.TAG_PACKAGE)
        scope.setText("not a package")
        assertFalse(dialog.save.isEnabled)
        scope.setText("com.example.notes")
        assertTrue(dialog.save.isEnabled)
        assertTrue(dialog.preview.contains("com.example.notes"))
        assertFalse(file.exists())
        dialog.click(AlertDialog.BUTTON_POSITIVE)
        val saved = store.all().single()
        assertEquals("fast html", saved.heard)
        assertEquals("FastHTML", saved.intended)
        assertEquals("com.example.notes", saved.targetPackage)
    }

    @Test
    @Config(qualifiers = "w320dp-h568dp-xxhdpi")
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun narrowWindowShowsWrappingAppScopeHelpAndKeepsScopeInputPrivate() {
        val dialog = editor()
        val decor = dialog.window!!.decorView
        val size = activity.resources.displayMetrics
        decor.measure(
            View.MeasureSpec.makeMeasureSpec(size.widthPixels, View.MeasureSpec.AT_MOST),
            View.MeasureSpec.makeMeasureSpec(size.heightPixels, View.MeasureSpec.AT_MOST),
        )
        decor.layout(0, 0, decor.measuredWidth, decor.measuredHeight)

        val scope = dialog.field(VocabularyCorrectionDialog.TAG_PACKAGE)
        assertEquals("App package (optional)", scope.hint.toString())
        val availableWidth = scope.width - scope.totalPaddingLeft - scope.totalPaddingRight
        assertTrue("Scope hint must fit on a narrow phone", scope.paint.measureText(scope.hint.toString()) <= availableWidth)
        val fields = scope.parent as ViewGroup
        val help = fields.getChildAt(fields.indexOfChild(scope) + 1) as TextView
        assertEquals(View.VISIBLE, help.visibility)
        assertTrue("App scope help must wrap at ${help.width}px", help.lineCount > 1)
        assertNull(help.ellipsize)
        assertEquals(
            "Enter the exact app package for keyboard dictation (e.g. com.example.notes). Leave blank for all apps.",
            help.text.toString(),
        )

        assertTrue(scope.inputType and InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS != 0)
        assertTrue(scope.imeOptions and EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING != 0)
        assertEquals(View.IMPORTANT_FOR_AUTOFILL_NO, scope.importantForAutofill)
        assertFalse(scope.isSaveEnabled)
        assertTrue(scope.isSingleLine)
    }

    @Test
    fun managerEditsInPlaceAndRequiresDeleteConfirmation() {
        val add = editor()
        add.enter("ram blur", "Ramblr")
        add.click(AlertDialog.BUTTON_POSITIVE)
        val initial = store.all().single()
        assertNull(initial.targetPackage)

        val manager = VocabularyCorrectionDialog.showManager(activity, store)
        manager.listView.performItemClick(manager.listView.getChildAt(0), 0, 0)
        ShadowLooper.idleMainLooper()
        val edit = ShadowAlertDialog.getLatestAlertDialog()
        edit.enter("ram blur", "Ramblr App")
        edit.click(AlertDialog.BUTTON_POSITIVE)
        val updated = store.all().single()
        assertEquals(initial.id, updated.id)
        assertEquals("Ramblr App", updated.intended)

        val deleteEditor = VocabularyCorrectionDialog.showEditor(activity, store, existing = updated)
        ShadowLooper.idleMainLooper()
        deleteEditor.click(AlertDialog.BUTTON_NEUTRAL)
        ShadowAlertDialog.getLatestAlertDialog().click(AlertDialog.BUTTON_NEGATIVE)
        assertEquals(listOf(updated), store.all())
        deleteEditor.click(AlertDialog.BUTTON_NEUTRAL)
        ShadowAlertDialog.getLatestAlertDialog().click(AlertDialog.BUTTON_POSITIVE)
        assertTrue(store.all().isEmpty())
    }

    @Test
    fun rejectsMultilineInputAndKeepsEditorOpenWhenSaveFails() {
        val dialog = editor()
        dialog.enter("whole\ntranscript", "Name")
        assertFalse(dialog.save.isEnabled)
        dialog.enter("name", "Name")
        file.writeText("corrupt snapshot")
        dialog.click(AlertDialog.BUTTON_POSITIVE)
        assertTrue(dialog.isShowing)
        assertEquals("corrupt snapshot", file.readText())
    }

    private fun editor(selection: String? = null): AlertDialog =
        VocabularyCorrectionDialog.showEditor(activity, store, selectedHeard = selection).also {
            ShadowLooper.idleMainLooper()
        }

    private fun AlertDialog.field(tag: String): EditText = window!!.decorView.findViewWithTag(tag)
    private val AlertDialog.save get() = getButton(AlertDialog.BUTTON_POSITIVE)
    private val AlertDialog.preview get() =
        window!!.decorView.findViewWithTag<TextView>(VocabularyCorrectionDialog.TAG_PREVIEW).text.toString()

    private fun AlertDialog.enter(heard: String, intended: String) {
        field(VocabularyCorrectionDialog.TAG_HEARD).setText(heard)
        field(VocabularyCorrectionDialog.TAG_INTENDED).setText(intended)
    }

    private fun AlertDialog.click(button: Int) {
        getButton(button).performClick()
        ShadowLooper.idleMainLooper()
    }
}
