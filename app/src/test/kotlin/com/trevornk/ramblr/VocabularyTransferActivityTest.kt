package com.trevornk.ramblr

import android.app.Activity
import android.app.AlertDialog
import android.app.Application
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.ScrollView
import android.widget.TextView
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog
import org.robolectric.shadows.ShadowLooper
import org.robolectric.shadows.ShadowActivity.IntentForResult
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w411dp-h891dp-xxhdpi")
class VocabularyTransferActivityTest {
    private lateinit var app: Application
    private var nextUri = 0
    private val prefs get() = app.getSharedPreferences("ramblr", Context.MODE_PRIVATE)
    private val store get() = CorrectionMemoryStore.forContext(app)
    private val original = "  FastHTML \n fasthtml\n"

    private fun seed(activity: Activity) {
        app = activity.application
        prefs.edit().putString(TERMS_KEY, original).commit()
        File(app.noBackupFilesDir, CorrectionMemoryStore.FILE_NAME).delete()
    }

    @After
    fun tearDown() {
        if (!::app.isInitialized) return
        prefs.edit().remove(TERMS_KEY).commit()
        File(app.noBackupFilesDir, CorrectionMemoryStore.FILE_NAME).delete()
    }

    @Test
    fun externalIntentUriIsNeverReadUnasked() {
        val externalUri = Uri.parse("content://untrusted.provider/external.json")
        val launchIntent = Intent(Intent.ACTION_VIEW, externalUri).apply {
            putExtra(Intent.EXTRA_STREAM, externalUri)
        }
        Robolectric.buildActivity(VocabularyTransferActivity::class.java, launchIntent).setup().use { controller ->
            val activity = controller.get()
            seed(activity)
            ShadowLooper.idleMainLooper()
            assertEquals(View.GONE, activity.find<View>(VocabularyTransferActivity.TAG_PREVIEW_CONTAINER).visibility)
            assertEquals(View.GONE, activity.find<View>(VocabularyTransferActivity.TAG_STATUS_CARD).visibility)
            assertUnchanged()
            assertFalse(activity.packageManager.getActivityInfo(activity.componentName, 0).exported)
        }
    }

    @Test
    @Config(qualifiers = "w891dp-h411dp-xxhdpi")
    fun previewShowsExactDetailsAndKeepsButtonsVisibleOnShortLandscapeWindow() {
        val terms = (1..80).joinToString(",") { "\"Term$it\"" }
        val payload = """
            {"version":1,"terms":[$terms,"fasthtml"],"corrections":[
              {"heard":"ramble","intended":"Ramblr","targetPackage":null},
              {"heard":"kay eight","intended":"Kubernetes","targetPackage":"com.example.chat"},
              {"heard":"api","intended":"API","targetPackage":null},
              {"heard":"kay nine","intended":"K9s","targetPackage":null},
              {"heard":"API","intended":"Api","targetPackage":null}
            ]}
        """.trimIndent().toByteArray()

        Robolectric.buildActivity(VocabularyTransferActivity::class.java).setup().use { controller ->
            val activity = controller.get()
            seed(activity)
            store.confirm("kay eight", "K8s", "com.example.chat")
            store.confirm("kay nine", "K9s")
            deliverImport(activity, payload)
            awaitPreview(activity)

            val details = activity.find<TextView>(VocabularyTransferActivity.TAG_PREVIEW_DETAILS).text.toString()
            val counts = activity.find<TextView>(VocabularyTransferActivity.TAG_PREVIEW_COUNTS).text.toString()
            assertTrue(counts, counts.contains("Will add 80 terms and 1 correction rule."))
            assertTrue(
                counts,
                counts.contains(
                    "Skipped duplicates: 1 term and 1 rule. Skipped 3 conflicting rules " +
                        "(1 group with an existing rule and 1 group with multiple incoming replacements).",
                ),
            )
            assertTrue(details.contains("+ Term1") && details.contains("+ Term80"))
            assertTrue(details.contains("+ ramble → Ramblr [All apps]"))
            assertTrue(details.contains("kay eight → Kubernetes [com.example.chat]"))
            assertTrue(details.contains("Kept replacement: K8s"))
            assertTrue(details.contains("api → API / Api [All apps]"))

            val dm = activity.resources.displayMetrics
            val decor = activity.window.decorView
            decor.measure(
                View.MeasureSpec.makeMeasureSpec(dm.widthPixels, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(dm.heightPixels, View.MeasureSpec.EXACTLY),
            )
            decor.layout(0, 0, dm.widthPixels, dm.heightPixels)
            val scroll = activity.find<ScrollView>(VocabularyTransferActivity.TAG_SCROLL_VIEW)
            assertTrue(scroll.getChildAt(0).measuredHeight > scroll.measuredHeight)
            for (tag in listOf(VocabularyTransferActivity.TAG_CANCEL_BUTTON, VocabularyTransferActivity.TAG_APPLY_BUTTON)) {
                val button = activity.find<Button>(tag)
                val location = IntArray(2).also(button::getLocationInWindow)
                assertTrue(button.isShown && button.height > 0)
                assertTrue(location[1] >= 0 && location[1] + button.height <= dm.heightPixels)
            }
            assertEquals(original, prefs.getString(TERMS_KEY, null))
            assertEquals(setOf("K8s", "K9s"), store.all().map { it.intended }.toSet())
        }
    }

    @Test
    fun cancelDiscardsPreviewWithoutMutatingEitherStore() {
        Robolectric.buildActivity(VocabularyTransferActivity::class.java).setup().use { controller ->
            val activity = controller.get()
            seed(activity)
            deliverImport(activity)
            awaitPreview(activity)
            assertUnchanged()

            activity.find<Button>(VocabularyTransferActivity.TAG_CANCEL_BUTTON).performClick()
            assertEquals(View.GONE, activity.find<View>(VocabularyTransferActivity.TAG_PREVIEW_CONTAINER).visibility)
            assertEquals(View.GONE, activity.find<View>(VocabularyTransferActivity.TAG_FOOTER_BAR).visibility)
            assertUnchanged()
        }
    }

    @Test
    fun scopedImportPreservesGlobalRuleAndUndoRestoresExactRawTermsAndCorrections() {
        Robolectric.buildActivity(VocabularyTransferActivity::class.java).setup().use { controller ->
            val activity = controller.get()
            seed(activity)
            store.confirm("blue crane", "BlueCrane")
            val before = store.all()
            deliverImport(activity, """
                {"version":1,"terms":["New term"],"corrections":[
                  {"heard":"blue crane","intended":"Blue Crane","targetPackage":"com.example.notes"},
                  {"heard":"blue crane","intended":"Blue-Crane","targetPackage":null}
                ]}
            """.trimIndent().toByteArray())
            awaitPreview(activity)
            val counts = activity.find<TextView>(VocabularyTransferActivity.TAG_PREVIEW_COUNTS).text.toString()
            assertEquals(
                "Will add 1 term and 1 correction rule.\nSkipped duplicates: 0 terms and 0 rules. " +
                    "Skipped 1 conflicting rule (1 group with an existing rule and " +
                    "0 groups with multiple incoming replacements).",
                counts,
            )
            val details = activity.find<TextView>(VocabularyTransferActivity.TAG_PREVIEW_DETAILS).text.toString()
            assertTrue(details, details.contains("+ blue crane → Blue Crane [com.example.notes]"))
            assertTrue(details, details.contains("Kept replacement: BlueCrane"))
            assertEquals(original, prefs.getString(TERMS_KEY, null))
            assertEquals(before, store.all())

            activity.find<Button>(VocabularyTransferActivity.TAG_APPLY_BUTTON).performClick()
            val undoButton = activity.find<Button>(VocabularyTransferActivity.TAG_UNDO_BUTTON)
            await { undoButton.isShown && undoButton.isEnabled }
            assertEquals("Imported 1 term and 1 correction rule.", activity.status())
            assertEquals("FastHTML\nNew term", prefs.getString(TERMS_KEY, null))
            assertEquals(2, store.all().size)
            assertTrue(store.all().containsAll(before))
            val scoped = store.all().single { it.targetPackage == "com.example.notes" }
            assertEquals("Blue Crane", scoped.intended)

            undoButton.performClick()
            awaitStatus(activity, R.string.vocab_transfer_undone)
            assertEquals(View.GONE, undoButton.visibility)
            assertEquals(original, prefs.getString(TERMS_KEY, null))
            assertEquals(before, store.all())
        }
    }

    @Test
    fun pickerAndPreviewSurviveRecreationWithoutApplying() {
        Robolectric.buildActivity(VocabularyTransferActivity::class.java).setup().use { controller ->
            seed(controller.get())
            val request = launchPicker(controller.get(), VocabularyTransferActivity.TAG_IMPORT_ROW, Intent.ACTION_OPEN_DOCUMENT)
            val uri = Uri.parse("content://test.provider/recreated.json")
            registerInput(uri, PAYLOAD)
            controller.recreate()
            val activity = controller.get()
            activity.activityResultRegistry.dispatchResult(request.requestCode, Activity.RESULT_OK, Intent().setData(uri))
            awaitPreview(activity)
            controller.recreate()
            awaitPreview(controller.get())
            assertUnchanged()
        }
    }

    @Test
    fun invalidOversizedAndStaleImportsLeaveStoresUnchanged() {
        Robolectric.buildActivity(VocabularyTransferActivity::class.java).setup().use { controller ->
            val activity = controller.get()
            seed(activity)
            deliverImport(activity, ByteArray(TransferLimits.DEFAULT_MAX_PAYLOAD_BYTES + 1))
            awaitStatus(activity, R.string.vocab_transfer_error_limit_file_size)
            assertUnchanged()

            deliverImport(activity, """{"secret":"token"}""".toByteArray())
            awaitStatus(activity, R.string.vocab_transfer_error_invalid_file)
            assertUnchanged()

            deliverImport(activity)
            awaitPreview(activity)
            prefs.edit().putString(TERMS_KEY, "FastHTML").commit()
            activity.find<Button>(VocabularyTransferActivity.TAG_APPLY_BUTTON).performClick()
            awaitStatus(activity, R.string.vocab_transfer_error_stale_preview)
            assertEquals(View.GONE, activity.find<View>(VocabularyTransferActivity.TAG_PREVIEW_CONTAINER).visibility)
            assertEquals("FastHTML", prefs.getString(TERMS_KEY, null))
            assertTrue(store.all().isEmpty())
        }
    }

    @Test
    fun exportWritesPortableBytesViaCreateDocument() {
        Robolectric.buildActivity(VocabularyTransferActivity::class.java).setup().use { controller ->
            val activity = controller.get()
            seed(activity)
            store.confirm("ramble", "Ramblr")
            val uri = Uri.parse("content://test.provider/export.json")
            val out = ByteArrayOutputStream()
            shadowOf(app.contentResolver).registerOutputStream(uri, out)
            val request = launchPicker(activity, VocabularyTransferActivity.TAG_EXPORT_ROW, Intent.ACTION_CREATE_DOCUMENT)
            activity.activityResultRegistry.dispatchResult(request.requestCode, Activity.RESULT_OK, Intent().setData(uri))

            await { activity.status().startsWith("Exported") }
            val decoded = VocabularyTransferCodec.decode(out.toByteArray()) as TransferDecodeResult.Valid
            assertEquals(listOf("FastHTML"), decoded.document.terms)
            assertEquals(listOf(PortableCorrectionRule("ramble", "Ramblr")), decoded.document.corrections)
            assertEquals("Exported 1 term and 1 correction rule.", activity.status())
        }
    }

    @Test
    fun editorSaveDoesNotOverwriteConcurrentVocabularyChange() {
        Robolectric.buildActivity(Activity::class.java).setup().use { controller ->
            seed(controller.get())
            var saved = false
            VocabularyEditor.prompt(controller.get()) { saved = true }
            val dialog = ShadowDialog.getLatestDialog() as AlertDialog
            val input = findEditor(dialog.window!!.decorView)!!
            input.setText("Unsaved vocabulary")
            VocabularyEditor.addTerm(controller.get(), "Newer vocabulary")

            dialog.getButton(AlertDialog.BUTTON_POSITIVE).performClick()

            assertFalse(saved)
            assertTrue(dialog.isShowing)
            assertEquals("Unsaved vocabulary", input.text.toString())
            assertEquals("FastHTML\nNewer vocabulary", prefs.getString(TERMS_KEY, null))
        }
    }

    private fun findEditor(view: View): EditText? {
        if (view is EditText) return view
        if (view is android.view.ViewGroup) {
            for (i in 0 until view.childCount) findEditor(view.getChildAt(i))?.let { return it }
        }
        return null
    }

    private fun registerInput(uri: Uri, payload: ByteArray) {
        shadowOf(app.contentResolver).registerInputStream(uri, ByteArrayInputStream(payload))
    }

    private fun deliverImport(activity: VocabularyTransferActivity, payload: ByteArray = PAYLOAD) {
        val uri = Uri.parse("content://test.provider/import-${nextUri++}.json")
        registerInput(uri, payload)
        val request = launchPicker(activity, VocabularyTransferActivity.TAG_IMPORT_ROW, Intent.ACTION_OPEN_DOCUMENT)
        activity.activityResultRegistry.dispatchResult(request.requestCode, Activity.RESULT_OK, Intent().setData(uri))
    }

    private fun launchPicker(activity: Activity, tag: String, action: String): IntentForResult {
        activity.find<View>(tag).performClick()
        val started = checkNotNull(shadowOf(activity).nextStartedActivityForResult)
        assertEquals(action, started.intent.action)
        return started
    }

    private fun assertUnchanged() {
        assertEquals(original, prefs.getString(TERMS_KEY, null))
        assertTrue(store.all().isEmpty())
    }

    private fun awaitPreview(activity: Activity) {
        await({ "Waiting for preview. Status: ${activity.status()}" }) {
            activity.find<Button>(VocabularyTransferActivity.TAG_APPLY_BUTTON).let { it.isShown && it.isEnabled }
        }
    }

    private fun awaitStatus(activity: Activity, resource: Int) = await { activity.status() == activity.getString(resource) }
    private fun Activity.status(): String = find<TextView>(VocabularyTransferActivity.TAG_STATUS_TEXT).text.toString()

    private fun await(failure: () -> String = { "Timed out waiting for vocabulary transfer" }, condition: () -> Boolean) {
        val deadline = System.nanoTime() + 5_000_000_000L
        do {
            ShadowLooper.idleMainLooper()
            if (condition()) return
            Thread.sleep(5)
        } while (System.nanoTime() < deadline)
        throw AssertionError(failure())
    }

    private fun <T : View> Activity.find(tag: String): T = window.decorView.findViewWithTag(tag)

    companion object {
        private const val TERMS_KEY = "custom_vocabulary_terms"
        private val PAYLOAD = """
            {"version":1,"terms":["New term"],"corrections":[{"heard":"ramble","intended":"Ramblr","targetPackage":null}]}
        """.trimIndent().toByteArray()
    }
}
