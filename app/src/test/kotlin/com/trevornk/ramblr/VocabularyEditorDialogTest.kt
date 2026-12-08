package com.trevornk.ramblr

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog

/** #409: with a long vocabulary the editor's EditText used to fill the dialog and push
 *  Save/Cancel out of the hierarchy. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w411dp-h891dp-xxhdpi")
class VocabularyEditorDialogTest {

    private fun prefs(a: Context) = a.getSharedPreferences("ramblr", Context.MODE_PRIVATE)

    private class Shown(val activity: Activity, val dialog: AlertDialog, val edit: EditText)

    private fun show(terms: List<String>, fontScale: Float = 1f): Shown {
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        if (fontScale != 1f) {
            val cfg = android.content.res.Configuration(activity.resources.configuration)
            cfg.fontScale = fontScale
            @Suppress("DEPRECATION")
            activity.resources.updateConfiguration(cfg, activity.resources.displayMetrics)
        }
        prefs(activity).edit().putString("custom_vocabulary_terms", VocabularyTerms.serialize(terms)).commit()
        VocabularyEditor.prompt(activity) {}
        val dialog = ShadowDialog.getLatestDialog() as AlertDialog
        val decor = dialog.window!!.decorView
        val dm = activity.resources.displayMetrics
        // Mirror the real window: width fixed, height bounded by the display minus a margin.
        val maxH = dm.heightPixels - (48 * dm.density).toInt()
        decor.measure(
            View.MeasureSpec.makeMeasureSpec(dm.widthPixels, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(maxH, View.MeasureSpec.AT_MOST),
        )
        decor.layout(0, 0, decor.measuredWidth, decor.measuredHeight)
        return Shown(activity, dialog, findEdit(decor)!!)
    }

    private fun assertButtonsReachable(s: Shown) {
        val windowH = s.activity.resources.displayMetrics.heightPixels
        assertTrue("field ${s.edit.measuredHeight} must be shorter than its content ${s.edit.layout.height}",
            s.edit.measuredHeight < s.edit.layout.height)
        assertTrue(s.dialog.window!!.decorView.measuredHeight <= windowH)
        for (which in listOf(AlertDialog.BUTTON_POSITIVE, AlertDialog.BUTTON_NEGATIVE)) {
            val b = s.dialog.getButton(which)
            assertEquals(View.VISIBLE, b.visibility)
            assertTrue("button $which attached", b.parent != null)
            assertTrue("button $which has bounds (${b.width}x${b.height})", b.width > 0 && b.height > 0)
            val loc = IntArray(2).also { b.getLocationInWindow(it) }
            assertTrue("button $which inside window: y=${loc[1]} h=${b.height} of $windowH",
                loc[1] >= 0 && loc[1] + b.height <= windowH)
        }
    }

    private val longList = (1..120).map { "Term$it" }

    @Test @Config(qualifiers = "w891dp-h411dp-xxhdpi")
    fun landscapeLargeFontKeepsButtonsReachable() = assertButtonsReachable(show(longList, fontScale = 1.5f))

    @Test @Config(qualifiers = "w411dp-h320dp-xxhdpi")
    fun shortWindowKeepsButtonsReachable() = assertButtonsReachable(show(longList))

    @Test @Config(qualifiers = "w891dp-h411dp-xxhdpi")
    fun messageIsInsideTheCustomViewNotTheFrameworkMessagePanel() {
        val s = show(longList)
        val msg = s.dialog.window!!.decorView.findViewById<View>(android.R.id.message)
        assertTrue("setMessage() must not be used (greedy message panel)", msg == null || msg.visibility != View.VISIBLE)
    }

    private fun findEdit(v: View): EditText? {
        if (v is EditText) return v
        if (v is ViewGroup) for (i in 0 until v.childCount) findEdit(v.getChildAt(i))?.let { return it }
        return null
    }

    @Test fun longListKeepsButtonsVisibleAndFieldBounded() {
        val s = show(longList)
        val windowH = s.activity.resources.displayMetrics.heightPixels
        assertTrue("field ${s.edit.measuredHeight} < half of $windowH", s.edit.measuredHeight < windowH / 2)
        assertButtonsReachable(s)
    }

    @Test fun shortListKeepsMinThreeLines() {
        val s = show(listOf("A", "B"))
        assertEquals(3, s.edit.minLines)
        val pad = s.edit.paddingTop + s.edit.paddingBottom
        assertTrue(s.edit.measuredHeight >= 3 * s.edit.lineHeight)
        assertTrue(s.edit.measuredHeight <= 3 * s.edit.lineHeight + pad + 8)
    }

    @Test fun saveNormalizesAndCancelLeavesPrefs() {
        val raw = "Beta\n\n  beta \nGamma"
        val s = show(listOf("Alpha"))
        s.edit.setText(raw)
        s.dialog.getButton(AlertDialog.BUTTON_NEGATIVE).performClick()
        org.robolectric.shadows.ShadowLooper.idleMainLooper()
        assertEquals(VocabularyTerms.serialize(listOf("Alpha")), prefs(s.activity).getString("custom_vocabulary_terms", null))

        val t = show(listOf("Alpha"))
        t.edit.setText(raw)
        t.dialog.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
        org.robolectric.shadows.ShadowLooper.idleMainLooper()
        assertEquals(
            VocabularyTerms.serialize(VocabularyTerms.parse(raw)),
            prefs(t.activity).getString("custom_vocabulary_terms", null),
        )
    }
}
