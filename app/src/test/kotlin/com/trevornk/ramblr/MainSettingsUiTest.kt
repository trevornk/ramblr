package com.trevornk.ramblr

import android.content.Context
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.TextView
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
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
class MainSettingsUiTest {

    @Before fun initWorkManager() {
        val app = RuntimeEnvironment.getApplication()
        if (!androidx.work.WorkManager.isInitialized()) {
            androidx.work.WorkManager.initialize(app, androidx.work.Configuration.Builder().build())
        }
    }

    private fun View.all(): Sequence<View> = sequence {
        yield(this@all)
        if (this@all is ViewGroup) for (i in 0 until childCount) yieldAll(getChildAt(i).all())
    }

    private fun View.isShown(): Boolean =
        generateSequence(this) { it.parent as? View }.all { it.visibility == View.VISIBLE }

    private fun View.row(title: String): View = all().first { v ->
        v.isClickable && v.findViewWithTag<TextView>("title")?.text?.toString() == title
    }

    @Test fun `main rows open the matching part of a shared screen`() {
        val activity = Robolectric.buildActivity(MainActivity::class.java).setup().get()
        val root = activity.window.decorView
        fun open(title: String) = root.row(title).performClick().let { shadowOf(activity).nextStartedActivity }

        open("Voice keyboard").let {
            assertEquals(InvocationActivity::class.java.name, it.component?.className)
            assertEquals(InvocationActivity.Section.KEYBOARD.name, it.getStringExtra(InvocationActivity.EXTRA_SECTION))
        }
        open("Other ways to start").let {
            assertEquals(InvocationActivity.Section.SHORTCUTS.name, it.getStringExtra(InvocationActivity.EXTRA_SECTION))
        }
        open("History").let {
            assertEquals(DataLogsActivity.Section.HISTORY.name, it.getStringExtra(DataLogsActivity.EXTRA_SECTION))
            assertEquals(true, it.getBooleanExtra(DataLogsActivity.EXTRA_SHOW_HISTORY, false))
        }
        open("Backup & restore").let {
            assertEquals(DataLogsActivity.Section.BACKUP.name, it.getStringExtra(DataLogsActivity.EXTRA_SECTION))
        }
        open("Diagnostics").let {
            assertEquals(DataLogsActivity.Section.DIAGNOSTICS.name, it.getStringExtra(DataLogsActivity.EXTRA_SECTION))
        }
        open("Privacy").let {
            assertEquals(BehaviorActivity.Section.PRIVACY.name, it.getStringExtra(BehaviorActivity.EXTRA_SECTION))
        }
    }

    @Test fun `dictation mode opens guided presets without applying a change`() {
        val activity = Robolectric.buildActivity(MainActivity::class.java).setup().get()
        val prefs = activity.getSharedPreferences("ramblr", Context.MODE_PRIVATE)
        val before = prefs.all.toMap()

        activity.window.decorView.row("Dictation mode").performClick()

        assertEquals(DictationPresetsActivity::class.java.name, shadowOf(activity).nextStartedActivity?.component?.className)
        assertEquals(before, prefs.all)
    }

    @Test fun `words and snippets opens vocabulary and snippet tools without writing preferences`() {
        val main = Robolectric.buildActivity(MainActivity::class.java).setup().get()
        val prefs = main.getSharedPreferences("ramblr", Context.MODE_PRIVATE)
        val before = prefs.all.toMap()
        main.window.decorView.row("Words and snippets").performClick()
        val started = shadowOf(main).nextStartedActivity
        assertEquals(BehaviorActivity::class.java.name, started.component?.className)
        assertEquals(BehaviorActivity.Section.WORDS.name, started.getStringExtra(BehaviorActivity.EXTRA_SECTION))

        Robolectric.buildActivity(BehaviorActivity::class.java, started).setup().use { controller ->
            val words = controller.get()
            val root = words.window.decorView
            root.row("Personal vocabulary").performClick()
            val editor = ShadowAlertDialog.getLatestAlertDialog()
            assertTrue(editor.isShowing)
            assertTrue(editor.window!!.decorView.all().any { it is EditText })
            editor.cancel()

            root.row(words.getString(R.string.vocab_transfer_title)).performClick()
            assertEquals(VocabularyTransferActivity::class.java.name, shadowOf(words).nextStartedActivity.component?.className)
            root.row("Snippets").performClick()
            assertEquals(SnippetManagerActivity::class.java.name, shadowOf(words).nextStartedActivity.component?.className)
        }
        assertEquals(before, prefs.all)
    }

    @Test fun `closing history opened from the main screen leaves the save toggle reachable`() {
        val intent = DataLogsActivity.intent(RuntimeEnvironment.getApplication(), DataLogsActivity.Section.HISTORY)
            .putExtra(DataLogsActivity.EXTRA_SHOW_HISTORY, true)
        val activity = Robolectric.buildActivity(DataLogsActivity::class.java, intent).setup().get()

        val dialog = org.robolectric.shadows.ShadowAlertDialog.getLatestAlertDialog()
        dialog.getButton(android.content.DialogInterface.BUTTON_NEGATIVE).performClick()
        shadowOf(android.os.Looper.getMainLooper()).idle()

        assertFalse(dialog.isShowing)
        assertFalse(activity.isFinishing)
        assertTrue(activity.window.decorView.row("Save dictation history").isShown())
    }

    @Test fun `keep history leaves manual viewer and delete available with saving off`() {
        val app = RuntimeEnvironment.getApplication()
        val store = DictationHistoryStore.forContext(app)
        val saved = DictationHistoryEntry(1, "Synthetic raw transcript", "Synthetic cleaned transcript")
        store.add(saved)
        val intent = DataLogsActivity.intent(app, DataLogsActivity.Section.HISTORY)
        val activity = Robolectric.buildActivity(DataLogsActivity::class.java, intent).setup().get()
        val root = activity.window.decorView
        val looper = shadowOf(android.os.Looper.getMainLooper())
        fun latest() = org.robolectric.shadows.ShadowAlertDialog.getLatestAlertDialog()

        assertEquals("1 saved dictation", DataLogsActivity.historyRowSubtitle(activity))
        root.row("Save dictation history").performClick()
        latest().getButton(android.content.DialogInterface.BUTTON_NEGATIVE).performClick()
        looper.idle()
        assertEquals("History is off — tap to turn it on", DataLogsActivity.historyRowSubtitle(activity))
        assertEquals(listOf(saved), store.all())

        val viewerRow = root.row("Dictation history")
        assertTrue(viewerRow.isEnabled)
        viewerRow.performClick()
        latest().window!!.decorView.all().first { view ->
            view.isClickable && view.findViewWithTag<TextView>("subtitle")?.text == saved.cleanedText
        }.performClick()

        val detail = latest().window!!.decorView
        fun button(label: String) = detail.all().filterIsInstance<android.widget.Button>()
            .first { it.text.toString() == label }
        assertTrue(detail.all().filterIsInstance<TextView>().any { it.text.toString() == saved.rawText })
        assertFalse(button("Rerun cleanup").isEnabled)
        assertFalse(button("Translate").isEnabled)
        button("Delete transcript").performClick()
        latest().getButton(android.content.DialogInterface.BUTTON_POSITIVE).performClick()
        looper.idle()
        assertTrue(store.all().isEmpty())
    }

    @Test fun `main screen groups its rows under five task headings and has no search box`() {
        val activity = Robolectric.buildActivity(MainActivity::class.java).setup().get()
        val root = activity.window.decorView
        assertFalse("settings search was dropped", root.all().any { it is EditText && it.hint?.toString() == "Search settings" })

        // Walk the screen top to bottom: section headings and the row titles under each.
        val groups = linkedMapOf<String, MutableList<String>>()
        var current: String? = null
        val headings = setOf("Speech and text", "Starting dictation", "Your recordings", "Privacy and data", "More")
        for (v in root.all()) {
            if (v is TextView && v.text.toString() in headings && v.tag == null) {
                current = v.text.toString(); groups[current] = mutableListOf()
            } else if (v is TextView && v.tag == "title" && current != null) {
                groups[current]!!.add(v.text.toString())
            }
        }
        assertEquals(headings.toList(), groups.keys.toList())
        assertEquals(
            listOf("Dictation mode", "Speech recognition", "AI cleanup", "Words and snippets", "Cloud providers"),
            groups["Speech and text"],
        )
        assertEquals(listOf("Floating icon", "Voice keyboard", "Other ways to start", "Recording"), groups["Starting dictation"])
        assertEquals(listOf("History", "Audio files"), groups["Your recordings"])
        assertEquals(listOf("Privacy", "Backup & restore"), groups["Privacy and data"])
        // "Updates" is github-flavor only, so it is not asserted here.
        assertEquals(listOf("Setup", "Diagnostics"), groups["More"]!!.take(2))
        assertTrue("Advanced is directly reachable", root.row("Advanced").isShown())
    }

    @Test fun `floating icon row opens the screen that holds Show the icon`() {
        val activity = Robolectric.buildActivity(MainActivity::class.java).setup().get()
        val started = activity.window.decorView.row("Floating icon").performClick().let { shadowOf(activity).nextStartedActivity }
        assertEquals(BehaviorActivity.Section.ICON.name, started.getStringExtra(BehaviorActivity.EXTRA_SECTION))

        val icon = Robolectric.buildActivity(BehaviorActivity::class.java, started).setup().get()
        val titles = icon.window.decorView.all().filterIsInstance<TextView>().filter { it.tag == "title" }.map { it.text.toString() }
        assertTrue("Show the icon" in titles)
        assertTrue("Floating ring" in titles)
        assertTrue("Size and colors" in titles)
    }

    @Test fun `Recognition holds Live preview and its row says Cloud Live when that is the source`() {
        val app = RuntimeEnvironment.getApplication()
        app.getSharedPreferences("ramblr", android.content.Context.MODE_PRIVATE).edit()
            .putBoolean("streaming_preview_enabled", true)
            .putBoolean(CloudLiveToggle.KEY, true)
            .apply()
        val main = Robolectric.buildActivity(MainActivity::class.java).setup().get()
        val started = main.window.decorView.row("Speech recognition").performClick().let { shadowOf(main).nextStartedActivity }
        assertEquals(TranscriptionActivity::class.java.name, started.component?.className)

        val recognition = Robolectric.buildActivity(TranscriptionActivity::class.java).setup().get()
        val live = recognition.window.decorView.row("Live preview")
        assertEquals("On · Cloud Live", live.findViewWithTag<TextView>("subtitle").text.toString())
        live.performClick()
        assertEquals(LivePreviewActivity::class.java.name, shadowOf(recognition).nextStartedActivity.component?.className)
    }

    @Test fun `Cloud providers points Live cloud transcription at Recognition, not below`() {
        val cloud = Robolectric.buildActivity(CloudProviderActivity::class.java).setup().get()
        val texts = cloud.window.decorView.all().filterIsInstance<TextView>().map { it.text.toString() }
        assertTrue(texts.any { it.contains("Live cloud transcription on (under Speech recognition)") })
        assertFalse(texts.any { it.contains("(below)") })
    }
}
