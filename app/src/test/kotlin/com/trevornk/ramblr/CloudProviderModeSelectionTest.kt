package com.trevornk.ramblr

import android.content.Context
import android.view.View
import android.view.ViewGroup
import android.widget.RadioButton
import android.widget.TextView
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class CloudProviderModeSelectionTest {

    private fun prefs() = RuntimeEnvironment.getApplication().getSharedPreferences("ramblr", Context.MODE_PRIVATE)

    private fun View.allDescendants(): Sequence<View> = sequence {
        yield(this@allDescendants)
        if (this@allDescendants is ViewGroup) {
            for (i in 0 until childCount) yieldAll(getChildAt(i).allDescendants())
        }
    }

    private fun View.rowTitled(title: String): View =
        allDescendants().first { (it.findViewWithTag<TextView>("title")?.text?.toString() == title) && it.isClickable }

    @Test fun `cloud providers opens guided presets without applying a change`() {
        prefs().edit().putBoolean("use_local", false).putBoolean("allow_local_fallback", false).apply()
        val activity = Robolectric.buildActivity(CloudProviderActivity::class.java).setup().get()
        val root = activity.window.decorView
        val before = prefs().all.toMap()

        assertFalse(root.allDescendants().any { it is RadioButton })
        root.rowTitled("Simple guided presets").performClick()

        assertEquals(DictationPresetsActivity::class.java.name, shadowOf(activity).nextStartedActivity?.component?.className)
        assertEquals(before, prefs().all)
    }

    @Test fun `manual routing switches remain independently editable`() {
        val app = RuntimeEnvironment.getApplication()
        prefs().edit().putBoolean("use_local", false).apply()
        CloudFeatureToggle.setCleanupEnabled(app, true)
        val activity = Robolectric.buildActivity(CloudProviderActivity::class.java).setup().get()
        val root = activity.window.decorView

        root.rowTitled("Cleanup").performClick()
        assertFalse(CloudFeatureToggle.cleanupEnabled(app))
        assertFalse(prefs().getBoolean("use_local", true))

        root.rowTitled("Transcription").performClick()
        assertTrue(prefs().getBoolean("use_local", false))
        assertFalse(CloudFeatureToggle.cleanupEnabled(app))
    }
}
