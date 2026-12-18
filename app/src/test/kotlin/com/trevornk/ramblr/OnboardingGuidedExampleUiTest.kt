package com.trevornk.ramblr

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.RadioButton
import android.widget.ScrollView
import android.widget.TextView
import androidx.work.Configuration
import androidx.work.WorkManager
import java.io.File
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
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowAlertDialog
import org.robolectric.shadows.ShadowViewRootImpl
import org.robolectric.util.ReflectionHelpers

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class OnboardingGuidedExampleUiTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private val prefs get() = app.getSharedPreferences("ramblr", Context.MODE_PRIVATE)

    @Before fun initWorkManager() {
        if (!WorkManager.isInitialized()) WorkManager.initialize(app, Configuration.Builder().build())
    }

    @Test
    @Config(qualifiers = "w320dp-h440dp")
    fun compactLargeTypeExampleSkipsToHostChoice() = checkIntroExample()

    @Test
    @Config(qualifiers = "w720dp-h960dp")
    fun expandedLargeTypeExampleSkipsToHostChoice() = checkIntroExample()

    private fun checkIntroExample() {
        RuntimeEnvironment.setFontScale(2f)
        Robolectric.buildActivity(MainActivity::class.java).setup().use { controller ->
            val before = prefs.all.toMap()
            dialog().tap("Guided example")
            val preview = dialog()
            assertTrue(preview.views().any { it is ScrollView })
            assertFalse(preview.views().any { it is EditText })
            assertTrue(preview.hasText("Heard (simulated)"))
            assertTrue(preview.hasText("Inserted into the preview (simulated)"))
            assertTrue(preview.hasText("Floating button. In a text field"))
            preview.views().filterIsInstance<RadioButton>().first { it.text == "Voice keyboard" }.performClick()
            assertTrue(preview.hasText("Ramblr Voice keyboard. In a text field"))
            assertFalse(preview.hasText("Floating button. In a text field"))
            assertFalse(preview.hasText("Record local sample"))
            assertEquals(before, prefs.all)
            assertEquals(null, shadowOf(controller.get()).lastRequestedPermission)

            preview.tap("Skip example")
            assertTrue(dialog().hasText("Set up voice keyboard"))
            dialog().tap("Guided example")
            dialog().cancel()
            shadowOf(Looper.getMainLooper()).idle()
            assertTrue(dialog().hasText("Set up floating button"))
            assertEquals(before, prefs.all)
        }
    }

    @Test fun upgradeStaysOutOfOnboardingUntilExplicitReplay() {
        shadowOf(app).grantPermissions(Manifest.permission.RECORD_AUDIO, Manifest.permission.POST_NOTIFICATIONS)
        prefs.edit().putBoolean("onboarding_complete", true).putString("model_name", "existing-model").commit()
        Robolectric.buildActivity(MainActivity::class.java).setup().use {
            assertFalse(ShadowAlertDialog.getLatestAlertDialog()?.hasText("Guided example") == true)
        }
        val replay = android.content.Intent(app, MainActivity::class.java)
            .putExtra(MainActivity.EXTRA_START_WALKTHROUGH, true)
        Robolectric.buildActivity(MainActivity::class.java, replay).setup().use {
            dialog().tap("Guided example")
            val interrupted = dialog()
            it.recreate()
            assertFalse(interrupted.isShowing)
            assertTrue(dialog().hasText("Set up floating button"))
            assertEquals("existing-model", prefs.getString("model_name", null))
            assertTrue(prefs.getBoolean("onboarding_complete", false))
            dialog().tap("Advanced")
            assertEquals(AdvancedSettingsActivity::class.java.name, shadowOf(it.get()).nextStartedActivity.component?.className)
            assertEquals("existing-model", prefs.getString("model_name", null))
        }
    }

    @Test fun eachHostChoiceOpensItsOwnSetup() {
        shadowOf(app).grantPermissions(Manifest.permission.RECORD_AUDIO)
        for ((button, expected) in listOf(
            "Set up voice keyboard" to "Enable Ramblr Voice",
            "Set up floating button" to "Turn on Accessibility",
        )) {
            Robolectric.buildActivity(MainActivity::class.java).setup().use {
                dialog().tap(button)
                assertTrue(dialog().hasText(expected))
                dialog().cancel()
                shadowOf(Looper.getMainLooper()).idle()
                assertTrue(dialog().hasText("Guided example"))
            }
            prefs.edit().remove("onboarding_setup_mode").commit()
        }
    }

    @Test fun cancelingLicenseAndSkippingDownloadPreservesConfiguration() {
        val model = MODEL_CATALOG.first { !it.license.isFree }
        prefs.edit().putString("model_name", model.archive).commit()
        Robolectric.buildActivity(MainActivity::class.java).setup().use {
            // Exercise the real dialog and consent callbacks without changing system host settings.
            MainActivity::class.java.getDeclaredMethod("showOnboardingModeStep").apply {
                isAccessible = true
                dialog().dismiss()
                invoke(it.get())
            }
            val choices = dialog()
            val before = prefs.all.toMap()
            choices.tap("Download ${model.name}")
            assertTrue(dialog().hasText("uses a non-free license"))
            dialog().getButton(AlertDialog.BUTTON_NEGATIVE).performClick()
            shadowOf(Looper.getMainLooper()).idle()
            assertTrue(choices.isShowing)
            assertEquals(before, prefs.all)
            choices.tap("Continue without downloading")
            dialog().tap("Guided example")
            val duringExample = prefs.all.toMap()
            dialog().tap("Skip example")
            assertEquals(duringExample, prefs.all)
            assertFalse(prefs.getBoolean("onboarding_complete", false))
            assertEquals(model.archive, prefs.getString("model_name", null))
        }
    }

    @Test fun directSetupReportsParakeetWithIncompleteFilesAsUnready() {
        val parakeet = OnboardingGuidedExample.recommendedModel()
        val incomplete = ModelDownloader.modelDir(app, parakeet).apply { mkdirs() }
        ModelDownloader.completeMarker(incomplete).createNewFile()
        prefs.edit().putBoolean("use_local", true).putString("model_name", parakeet.archive).commit()

        Robolectric.buildActivity(MainActivity::class.java).setup().use { controller ->
            dialog().dismiss()
            ReflectionHelpers.callInstanceMethod<Unit>(controller.get(), "showOnboardingModeStep")
            val setup = dialog()
            assertTrue(setup.hasText(parakeet.name))
            assertFalse(setup.hasText("${parakeet.name} is installed."))
            assertTrue(setup.hasText("missing required files"))
            setup.tap("Continue without downloading")
            assertTrue(dialog().hasText("Your selected on-device model is unavailable"))
            val before = prefs.all.toMap()
            dialog().tap("Guided example")
            assertTrue(dialog().hasText("Heard (simulated)"))
            assertFalse(dialog().hasText("Record local sample"))
            assertEquals(before, prefs.all)
        }
    }

    @Test fun parakeetNeedsItsJoinerBeforeTheGuidedSampleIsOffered() {
        val model = OnboardingGuidedExample.recommendedModel()
        val dir = ModelDownloader.modelDir(app, model).apply { mkdirs() }
        for (name in listOf("tokens.txt", "encoder.int8.onnx", "decoder.int8.onnx")) {
            File(dir, name).createNewFile()
        }
        assertEquals(LocalTranscriber.ModelFiles.MISSING, LocalTranscriber.modelFiles(app, model))
        ModelDownloader.completeMarker(dir).createNewFile()
        assertEquals(LocalTranscriber.ModelFiles.INCOMPLETE, LocalTranscriber.modelFiles(app, model))
        withMicExample {
            assertTrue(it.hasText("Heard (simulated)"))
            assertFalse(it.hasText("Record local sample"))
        }
        File(dir, "joiner.int8.onnx").createNewFile()
        assertEquals(LocalTranscriber.ModelFiles.READY, LocalTranscriber.modelFiles(app, model))
        withMicExample { it.assertSampleUses(model) }
    }

    @Test fun parakeet110mUsesItsSingleCtcGraphForTheGuidedSample() {
        val model = MODEL_CATALOG.first { it.archive == "sherpa-onnx-nemo-parakeet_tdt_ctc_110m-en-36000-int8" }
        val dir = ModelDownloader.modelDir(app, model).apply { mkdirs() }
        for (name in listOf(".complete", "tokens.txt", "model.int8.onnx")) {
            File(dir, name).createNewFile()
        }
        prefs.edit().putString("model_name", model.archive).commit()
        assertEquals(LocalTranscriber.ModelFiles.READY, LocalTranscriber.modelFiles(app, model))
        withMicExample { it.assertSampleUses(model) }
    }

    @Test
    @Config(shadows = [SampleCaptureShadow::class])
    fun localResultShowsRawTranscriptAndTrimmedPreview() {
        installSampleModel(OnboardingGuidedExample.recommendedModel())
        withMicExample { preview ->
            val root = ReflectionHelpers.callInstanceMethod<Any>(preview.window!!.decorView, "getViewRootImpl")
            Shadow.extract<ShadowViewRootImpl>(root).callWindowFocusChanged(true)
            shadowOf(Looper.getMainLooper()).idle()
            assertTrue("The dialog must have focus to start recording", preview.window!!.decorView.hasWindowFocus())
            preview.tap("Record local sample")

            val text = preview.views().filterIsInstance<TextView>().map { it.text.toString() }.toList()
            val heard = text.indexOf("Heard\n$SAMPLE_TRANSCRIPT")
            val inserted = text.indexOf("Inserted into the preview\nMiXeD case,  three thirty!")
            assertTrue("Heard should show the raw transcript", heard >= 0)
            assertTrue("Inserted should show the trimmed transcript after Heard", inserted > heard)
            assertTrue(preview.hasText("trims surrounding whitespace"))
            assertFalse(preview.views().any { it is EditText })
        }
    }

    @Test fun selectedInstalledLocalAsrWinsOverRecommended() {
        val alternate = MODEL_CATALOG.first { !it.recommended }
        installSampleModel(OnboardingGuidedExample.recommendedModel())
        installSampleModel(alternate)
        prefs.edit().putBoolean("use_local", true).putString("model_name", alternate.archive).commit()
        withMicExample { it.assertSampleUses(alternate) }
    }

    @Test fun cloudSettingUsesInstalledRecommendedAsrForSample() {
        val recommended = OnboardingGuidedExample.recommendedModel()
        val alternate = MODEL_CATALOG.first { !it.recommended }
        installSampleModel(recommended)
        installSampleModel(alternate)
        prefs.edit().putBoolean("use_local", false).putString("model_name", alternate.archive).commit()
        withMicExample { it.assertSampleUses(recommended) }
    }

    @Test fun compatibleAlternateWorksWhenRecommendedFilesAreMissing() {
        val recommended = OnboardingGuidedExample.recommendedModel()
        val alternate = MODEL_CATALOG.first { !it.recommended }
        val incomplete = ModelDownloader.modelDir(app, recommended).apply { mkdirs() }
        ModelDownloader.completeMarker(incomplete).createNewFile()
        installSampleModel(alternate)
        prefs.edit().putString("model_name", recommended.archive).commit()
        withMicExample { it.assertSampleUses(alternate) }
    }

    @Test fun customAndNonAsrInstallsLeaveOnlySimulatedExample() {
        val custom = OnboardingGuidedExample.recommendedModel().copy(archive = "custom-asr")
        installSampleModel(custom)
        installSampleModel(STREAMING_MODEL)
        prefs.edit().putString("model_name", custom.archive).commit()
        withMicExample {
            assertFalse(it.hasText("Record local sample"))
            assertTrue(it.hasText("Heard (simulated)"))
        }
    }

    private fun installSampleModel(model: Model) {
        val dir = ModelDownloader.modelDir(app, model).apply { mkdirs() }
        ModelDownloader.completeMarker(dir).createNewFile()
        for (name in listOf("tokens.txt", "encoder.int8.onnx", "decoder.int8.onnx", "joiner.int8.onnx")) {
            File(dir, name).createNewFile()
        }
    }

    private fun withMicExample(check: (AlertDialog) -> Unit) {
        shadowOf(app).grantPermissions(Manifest.permission.RECORD_AUDIO)
        Robolectric.buildActivity(Activity::class.java).setup().use { controller ->
            val before = prefs.all.toMap()
            val preview = OnboardingGuidedExample.show(controller.get(), null) {}
            shadowOf(Looper.getMainLooper()).idle()
            try {
                check(preview)
                assertEquals(before, prefs.all)
            } finally {
                preview.dismiss()
                shadowOf(Looper.getMainLooper()).idle()
            }
        }
    }

    private fun AlertDialog.assertSampleUses(model: Model) {
        assertTrue("The recording action should be available", hasText("Record local sample"))
        assertTrue("Expected the sample to use ${model.name}", hasText("${model.name} runs on this device"))
    }

    @Implements(OnboardingSampleCapture::class)
    class SampleCaptureShadow {
        @Implementation fun start(onComplete: (String?) -> Unit) = onComplete(SAMPLE_TRANSCRIPT)
    }

    private companion object {
        const val SAMPLE_TRANSCRIPT = "  MiXeD case,  three thirty!  "
    }

    private fun dialog() = ShadowAlertDialog.getLatestAlertDialog() as AlertDialog

    private fun AlertDialog.tap(label: String) {
        views().filterIsInstance<Button>().first { it.text == label }.performClick()
        shadowOf(Looper.getMainLooper()).idle()
    }

    private fun AlertDialog.hasText(text: String): Boolean =
        views().filterIsInstance<TextView>().any { it.text.contains(text) }

    private fun AlertDialog.views(): Sequence<View> = window!!.decorView.descendants()

    private fun View.descendants(): Sequence<View> = sequence {
        yield(this@descendants)
        if (this@descendants is ViewGroup) {
            for (index in 0 until childCount) yieldAll(getChildAt(index).descendants())
        }
    }
}
