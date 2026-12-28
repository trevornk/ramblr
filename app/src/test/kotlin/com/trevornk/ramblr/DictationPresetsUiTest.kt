package com.trevornk.ramblr

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.content.DialogInterface
import android.net.ConnectivityManager
import android.os.Bundle
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.CheckBox
import android.widget.EditText
import android.widget.ScrollView
import android.widget.TextView
import androidx.core.view.ViewCompat
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.android.controller.ActivityController
import org.robolectric.shadows.ShadowAlertDialog

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class DictationPresetsUiTest {

    private lateinit var app: Context
    private lateinit var prefs: android.content.SharedPreferences

    @Before
    fun setUp() {
        app = RuntimeEnvironment.getApplication()
        if (!androidx.work.WorkManager.isInitialized()) {
            androidx.work.WorkManager.initialize(app, androidx.work.Configuration.Builder().build())
        }
        prefs = app.getSharedPreferences("ramblr", Context.MODE_PRIVATE)
        prefs.edit().clear().commit()
    }

    private fun View.all(): Sequence<View> = sequence {
        yield(this@all)
        if (this@all is ViewGroup) for (i in 0 until childCount) yieldAll(getChildAt(i).all())
    }

    private fun View.allTexts(): List<String> =
        all().filterIsInstance<TextView>().map { it.text?.toString().orEmpty() }.toList()

    private fun View.findRowOrNull(title: String): View? = all().firstOrNull { v ->
        v.findViewWithTag<TextView>("title")?.let { it.text.toString() == title && it.parent?.parent == v } == true
    }

    private fun View.requireRow(title: String): View =
        findRowOrNull(title) ?: throw AssertionError("Expected row titled '$title' to exist")

    private fun guided(readiness: PresetReadiness = readyAll) =
        ActivityController.of(DictationPresetsActivity { _, _ -> readiness }).setup()

    private val readyAll = PresetReadiness(
        localTranscription = LocalModelReadiness.READY,
        cloudOnline = true,
        cloudStepConfigured = { _, _ -> true },
    )

    @Test
    fun `advanced is reachable directly from both Settings and Setup without writing prefs`() {
        val before = prefs.all.toMap()

        val main = Robolectric.buildActivity(MainActivity::class.java).setup().get()
        val mainAdvanced = main.window.decorView.requireRow("Advanced")
        mainAdvanced.performClick()
        val mainIntent = shadowOf(main).nextStartedActivity
        assertNotNull("Settings Advanced row should launch an activity", mainIntent)
        assertEquals(AdvancedSettingsActivity::class.java.name, mainIntent.component?.className)

        val mainPresets = main.window.decorView.requireRow("Dictation mode")
        mainPresets.performClick()
        val presetsIntent = shadowOf(main).nextStartedActivity
        assertNotNull("Settings should directly open guided presets", presetsIntent)
        assertEquals(DictationPresetsActivity::class.java.name, presetsIntent.component?.className)

        val setup = Robolectric.buildActivity(SetupActivity::class.java).setup().get()
        val setupAdvanced = setup.window.decorView.requireRow("Advanced")
        setupAdvanced.performClick()
        val setupIntent = shadowOf(setup).nextStartedActivity
        assertNotNull("Setup Advanced row should launch an activity", setupIntent)
        assertEquals(AdvancedSettingsActivity::class.java.name, setupIntent.component?.className)
        setup.window.decorView.requireRow("Simple guided presets").performClick()
        assertEquals(DictationPresetsActivity::class.java.name, shadowOf(setup).nextStartedActivity.component?.className)

        assertEquals("Mode navigation must not write preferences", before, prefs.all)
    }

    @Test
    fun `simple screen shows all nine guided choices, honors unavailable Private, and avoids unsubstantiated claims`() {
        val activity = guided().get()
        val root = activity.window.decorView
        val allText = root.allTexts().joinToString("\n")

        val expectedTitles = listOf(
            "Fast · Verbatim",
            "Fast · Natural",
            "Fast · Structured",
            "Best quality · Verbatim",
            "Best quality · Natural",
            "Best quality · Structured",
            "Private · Verbatim",
            "Private · Natural",
            "Private · Structured",
        )
        for (title in expectedTitles) {
            assertNotNull("Missing guided preset row: $title", root.findRowOrNull(title))
        }

        for (privateTitle in listOf("Private · Verbatim", "Private · Natural", "Private · Structured")) {
            val row = root.requireRow(privateTitle)
            val subtitle = row.findViewWithTag<TextView>("subtitle")
            assertTrue(subtitle.text.contains("Unavailable", ignoreCase = true))
            assertFalse("Private must be disabled", row.isEnabled)
            assertFalse("Private must not be clickable", row.isClickable)
            assertFalse("Private must not handle a click", row.performClick())
            assertEquals("Private row must stay fully opaque", 1f, row.alpha, 0f)
            assertEquals("Private status and reason must stay fully opaque", 1f, subtitle.alpha, 0f)
            assertTrue("Tapping Private must never write prefs", prefs.all.isEmpty())
        }

        val lower = allText.lowercase()
        assertTrue(allText.contains("on-device-only", ignoreCase = true))
        assertTrue(allText.contains("fixed prompt", ignoreCase = true))
        assertFalse("Must not claim 100% physical privacy", lower.contains("100% private") || lower.contains("zero network"))
        assertFalse("Must not make unmeasured speed claims", lower.contains("fastest"))
        assertFalse("Must not make unmeasured accuracy claims", lower.contains("highest accuracy"))
    }

    @Test
    fun `route summary and Custom state never leak raw endpoint, model path, prompt, or BYOK`() {
        val secretUrl = "https://secret-gateway.internal.example/v1?token=sk-live-99999"
        val secretPrompt = "TOP_SECRET_CUSTOM_PROMPT_DO_NOT_LEAK"
        val secretModelPath = "/data/user/0/com.trevornk.ramblr/files/models/secret-whisper.bin"
        val chain = ProviderChain(
            listOf(
                ProviderChainEntry(
                    kind = ProviderKind.OPENAI,
                    model = "gpt-5.4-mini",
                    baseUrlOverride = secretUrl,
                    transcriptionModel = "gpt-transcribe",
                    id = "entry-1",
                )
            )
        )
        prefs.edit()
            .putString("provider_chain_entries", ProviderChainStore.serialize(chain))
            .putString("model_name", secretModelPath)
            .putBoolean(PostProcessingToggle.KEY, true)
            .putString("cleanup_style", "custom_secret")
            .putString("post_processing_prompt", secretPrompt)
            .putString("per_app_cleanup_persona", PerAppPersonaStore.serialize(mapOf("com.example.chat" to "notes")))
            .commit()

        val activity = guided().get()
        val allText = activity.window.decorView.allTexts().joinToString("\n")

        assertTrue("Should show Custom state", allText.contains("Custom"))
        assertTrue(allText.contains("edited prompt"))
        assertFalse(allText.contains("Cloud fallback audio transcription"))
        assertTrue(allText.contains("Per-app styles override"))
        assertEquals("On-device", activity.window.decorView.requireRow("Speech recognition")
            .findViewWithTag<TextView>("subtitle").text.toString())
        assertTrue(allText.contains("OpenAI (custom endpoint)"))
        assertTrue(allText.contains("Cloud text cleanup"))
        assertFalse("Route summary must not leak raw endpoint URL", allText.contains(secretUrl) || allText.contains("secret-gateway"))
        assertFalse("Route summary must not leak custom prompt text", allText.contains(secretPrompt))
        assertFalse("Route summary must not leak model path", allText.contains(secretModelPath) || allText.contains("secret-whisper"))
        assertFalse("Route summary must not leak BYOK token", allText.contains("sk-live-99999"))
    }

    @Test
    fun `preview supports cancel, redacted diff, affirmative added-route disclosure, separate local cleanup consent, and exact restore`() {
        val activity = guided().get()
        val root = activity.window.decorView

        // 1. Preview Best quality · Verbatim and cancel -> no writes
        root.requireRow("Best quality · Verbatim").performClick()
        val cancelDialog = ShadowAlertDialog.getLatestAlertDialog()
        assertNotNull("Preview dialog should open", cancelDialog)
        assertTrue(cancelDialog.isShowing)
        val cancelText = cancelDialog.window!!.decorView.allTexts().joinToString("\n")
        assertTrue("Redacted diff should mention On-device transcription", cancelText.contains("On-device transcription"))
        cancelDialog.getButton(DialogInterface.BUTTON_NEGATIVE).performClick()
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue("Cancel must leave prefs untouched", prefs.all.isEmpty())

        root.requireRow("Best quality · Verbatim").performClick()
        val stale = ShadowAlertDialog.getLatestAlertDialog()
        stale.window!!.decorView.all().filterIsInstance<CheckBox>().forEach { it.performClick() }
        prefs.edit().putBoolean("allow_local_fallback", false).commit()
        stale.getButton(DialogInterface.BUTTON_POSITIVE).performClick()
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(mapOf("allow_local_fallback" to false), prefs.all)
        prefs.edit().remove("allow_local_fallback").commit()

        // 2. Preview Fast · Structured requires both affirmative added-route disclosure AND separate local cleanup consent
        root.requireRow("Fast · Structured").performClick()
        val consentDialog = ShadowAlertDialog.getLatestAlertDialog()
        assertNotNull(consentDialog)
        assertTrue(consentDialog.isShowing)
        val disclosure = consentDialog.window!!.decorView.allTexts().joinToString("\n")
        assertTrue(disclosure.contains("Added cloud routes"))
        assertTrue(disclosure.contains("Cloud text cleanup"))
        assertTrue(disclosure.contains("Cloud keyboard and floating-icon dictation translation"))
        assertTrue(
            "Consent dialog must name configured cloud host(s): $disclosure",
            disclosure.contains(CleanupDestination.consentHostsSummary(ProviderChainStore.load(app))),
        )
        assertFalse(disclosure.contains(CleanupPersonas.NOTES.prompt))

        val checkboxes = consentDialog.window!!.decorView.all().filterIsInstance<CheckBox>().toList()
        assertEquals("Must require separate disclosure and local cleanup consent checkboxes", 2, checkboxes.size)
        assertFalse("Disclosure must not be auto-checked", checkboxes[0].isChecked)
        assertFalse("Local cleanup consent must not be auto-checked", checkboxes[1].isChecked)

        val applyBtn = consentDialog.getButton(DialogInterface.BUTTON_POSITIVE)
        assertFalse("Apply must be disabled until both checkboxes are checked", applyBtn.isEnabled)

        checkboxes[0].performClick()
        assertFalse("Apply must stay disabled without separate local cleanup consent", applyBtn.isEnabled)

        checkboxes[1].performClick()
        assertTrue("Apply should enable after both affirmative consents", applyBtn.isEnabled)

        applyBtn.performClick()
        shadowOf(Looper.getMainLooper()).idle()

        assertTrue(prefs.getBoolean(PostProcessingToggle.KEY, false))
        assertTrue(prefs.getBoolean(KeyboardTranslationReadiness.KEY_CONSENT, false))
        assertEquals(CleanupPersonas.NOTES.key, prefs.getString("cleanup_style", null))

        // 3. Restore exact manual settings (back to empty/unset defaults)
        val restoreRow = root.requireRow("Restore previous settings")
        restoreRow.performClick()
        val restoreDialog = ShadowAlertDialog.getLatestAlertDialog()
        assertNotNull("Restore confirmation dialog should open", restoreDialog)
        restoreDialog.getButton(DialogInterface.BUTTON_POSITIVE).performClick()
        shadowOf(Looper.getMainLooper()).idle()

        assertTrue("Restore must reinstate exact unset defaults", prefs.all.isEmpty())
    }

    @Test
    fun `recreation preserves restore point in ViewModel, cancels pending preview safely, and never serializes raw snapshots`() {
        val savedPrompt = "private test prompt"
        prefs.edit().putString("post_processing_prompt", savedPrompt)
            .putBoolean("allow_local_fallback", false).commit()
        val before = prefs.all.toMap()
        val controller = guided()
        val activity = controller.get()

        // Apply Best quality · Verbatim to create an in-memory restore point
        activity.window.decorView.requireRow("Best quality · Verbatim").performClick()
        val applyDialog = ShadowAlertDialog.getLatestAlertDialog()
        applyDialog.window!!.decorView.all().filterIsInstance<CheckBox>().forEach { it.performClick() }
        applyDialog.getButton(DialogInterface.BUTTON_POSITIVE).performClick()
        shadowOf(Looper.getMainLooper()).idle()
        assertFalse(prefs.getBoolean("use_local", true))

        // Open another pending preview and then save instance state + recreate
        activity.window.decorView.requireRow("Fast · Verbatim").performClick()
        val pendingDialog = ShadowAlertDialog.getLatestAlertDialog()
        assertTrue(pendingDialog.isShowing)

        val savedState = Bundle()
        controller.saveInstanceState(savedState)
        val savedDump = savedState.keySet().joinToString(" ") { "$it=${savedState.get(it)}" }
        assertFalse("Must never serialize raw store snapshots", savedDump.contains("provider_chain_entries"))
        assertFalse("Must never serialize raw prompts", savedDump.contains("post_processing_prompt"))
        assertFalse(savedDump.contains(savedPrompt))

        controller.configurationChange(Configuration(activity.resources.configuration).apply {
            orientation = Configuration.ORIENTATION_LANDSCAPE
            screenWidthDp += 320
            smallestScreenWidthDp += 160
        })
        shadowOf(Looper.getMainLooper()).idle()

        assertFalse("Pending preview dialog must be cancelled/dismissed on recreation", pendingDialog.isShowing)
        assertFalse("User settings must be preserved across recreation", prefs.getBoolean("use_local", true))
        val recreated = controller.get()
        assertEquals(
            View.VISIBLE,
            recreated.window.decorView.requireRow("Restore previous settings").visibility,
        )

        // Process restart (fresh Activity + fresh ViewModelStore) preserves user settings cleanly
        val fresh = Robolectric.buildActivity(DictationPresetsActivity::class.java).setup(savedState).get()
        assertFalse("User settings must survive process restart", prefs.getBoolean("use_local", true))
        assertEquals("Best quality · Verbatim",
            fresh.window.decorView.requireRow("Active choice").findViewWithTag<TextView>("subtitle").text.toString())
        assertEquals(View.GONE, fresh.window.decorView.requireRow("Restore previous settings").visibility)
        val applied = prefs.all.toMap()
        val restoreRow = recreated.window.decorView.requireRow("Restore previous settings")
        restoreRow.performClick()
        val cancelledRestore = ShadowAlertDialog.getLatestAlertDialog()
        assertTrue(cancelledRestore.isShowing)
        cancelledRestore.getButton(DialogInterface.BUTTON_NEGATIVE).performClick()
        shadowOf(Looper.getMainLooper()).idle()
        assertFalse(cancelledRestore.isShowing)
        assertEquals("Cancelling restore must preserve the applied preset", applied, prefs.all)
        assertEquals(View.VISIBLE, restoreRow.visibility)

        restoreRow.performClick()
        ShadowAlertDialog.getLatestAlertDialog().getButton(DialogInterface.BUTTON_POSITIVE).performClick()
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals("Restore should still work after recreation", before, prefs.all)
    }

    @Test
    fun `real readiness reflects missing local model and offline network without hiding routes`() {
        // Fresh install: no local model installed, no cloud credentials -> Fast · Verbatim needs setup
        val cm = app.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        shadowOf(cm).setDefaultNetworkActive(false)
        shadowOf(cm).setActiveNetworkInfo(null)

        prefs.edit().putBoolean("use_local", false).commit()
        val activity = Robolectric.buildActivity(DictationPresetsActivity::class.java).setup().get()
        assertTrue(activity.window.decorView.allTexts().any { it.contains("Cloud batch audio transcription") })
        val fastRow = activity.window.decorView.requireRow("Fast · Verbatim")
        val sub = fastRow.findViewWithTag<TextView>("subtitle").text.toString()
        assertTrue("Missing local model should report Needs setup: $sub", sub.contains("Needs setup", ignoreCase = true))
        fastRow.performClick()
        val blocked = ShadowAlertDialog.getLatestAlertDialog()
        blocked.getButton(DialogInterface.BUTTON_POSITIVE).performClick()
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(TranscriptionActivity::class.java.name, shadowOf(activity).nextStartedActivity.component?.className)
        assertEquals(mapOf("use_local" to false), prefs.all)
    }

    @Test
    fun `presets and advanced screens provide scrollable root and accessibility heading semantics`() {
        for (cls in listOf(DictationPresetsActivity::class.java, AdvancedSettingsActivity::class.java)) {
            val activity = Robolectric.buildActivity(cls).setup().get()
            val root = activity.window.decorView
            assertTrue(
                "${cls.simpleName} must use a ScrollView root",
                root.all().any { it is ScrollView },
            )
            assertTrue(
                "${cls.simpleName} must mark section headers as accessibility headings",
                root.all().any { it is TextView && ViewCompat.isAccessibilityHeading(it) },
            )
        }
    }

    @Test
    fun `advanced screen exposes real manual controls, links to installed activities, explains unavailable controls, and avoids leaking secrets`() {
        val secretUrl = "https://private-proxy.example/v1/secret"
        val chain = ProviderChain(
            listOf(
                ProviderChainEntry(
                    kind = ProviderKind.OPENAI,
                    model = "gpt-5.4-mini",
                    baseUrlOverride = secretUrl,
                    transcriptionModel = "gpt-transcribe",
                    id = "p1",
                    enabled = true,
                    useForTranscription = true,
                    useForCleanup = true,
                ),
                ProviderChainEntry(
                    kind = ProviderKind.ANTHROPIC,
                    model = "claude-sonnet",
                    id = "p2",
                    enabled = false,
                    useForTranscription = false,
                    useForCleanup = true,
                ),
            )
        )
        prefs.edit()
            .putString("provider_chain_entries", ProviderChainStore.serialize(chain))
            .putBoolean(PostProcessingToggle.KEY, false)
            .putBoolean("use_local", false)
            .putBoolean("allow_local_fallback", false)
            .putBoolean("allow_cloud_fallback", false)
            .commit()

        val before = prefs.all.toMap()
        val main = Robolectric.buildActivity(MainActivity::class.java).setup().get()
        main.window.decorView.requireRow("Dictation mode").performClick()
        val simple = Robolectric.buildActivity(DictationPresetsActivity::class.java, shadowOf(main).nextStartedActivity)
            .setup().get()
        simple.window.decorView.requireRow("Advanced").performClick()
        val activity = Robolectric.buildActivity(AdvancedSettingsActivity::class.java, shadowOf(simple).nextStartedActivity).setup().get()
        val root = activity.window.decorView
        val allText = root.allTexts().joinToString("\n")

        // Must never leak raw endpoint URL
        assertFalse("Advanced summary must not print raw endpoint URL", allText.contains(secretUrl))
        // Must reflect off switches & unavailable explanations
        assertTrue("Should explain inactive cleanup controls", allText.contains("AI cleanup is off"))
        assertEquals("Cloud to on-device · Off\nOn-device to cloud · Off", root.requireRow("Fallback behavior")
            .findViewWithTag<TextView>("subtitle").text.toString())
        assertTrue(allText.contains("OpenAI (custom endpoint) · Recognition, Cleanup"))
        assertTrue(allText.contains("Anthropic · Disabled"))

        fun verifyTarget(rowTitle: String, expectedActivityClass: String): Intent {
            root.requireRow(rowTitle).performClick()
            val started = shadowOf(activity).nextStartedActivity
            assertNotNull("Clicking '$rowTitle' should launch an activity", started)
            assertEquals(expectedActivityClass, started.component?.className)
            return started
        }

        val cloud = Robolectric.buildActivity(
            CloudProviderActivity::class.java,
            verifyTarget("Cloud provider chain", CloudProviderActivity::class.java.name),
        ).setup().get()
        val cloudRoot = cloud.window.decorView
        cloudRoot.all().filterIsInstance<TextView>().first { it.isClickable && it.text.contains("gpt-transcribe") }
            .performClick()
        val providerDialog = ShadowAlertDialog.getLatestAlertDialog()
        val editor = providerDialog.window!!.decorView
        assertTrue(editor.all().filterIsInstance<EditText>().any { it.isEnabled && it.text.toString() == secretUrl })
        assertTrue(editor.all().filterIsInstance<CheckBox>().any { it.isEnabled && it.text == "Transcription" })
        providerDialog.cancel()
        shadowOf(Looper.getMainLooper()).idle()

        val fallback = verifyTarget("Fallback behavior", CloudProviderActivity::class.java.name)
        assertTrue(fallback.getBooleanExtra("show_fallback", false))
        assertTrue(cloudRoot.requireRow("Fall back to on-device if cloud fails").isClickable)
        verifyTarget("Speech recognition", TranscriptionActivity::class.java.name)
        val recognition = Robolectric.buildActivity(
            TranscriptionActivity::class.java,
            verifyTarget("Language and on-device tuning", TranscriptionActivity::class.java.name),
        ).setup().get()
        assertTrue(recognition.window.decorView.requireRow("Dictation language").isClickable)
        assertTrue(recognition.window.decorView.requireRow("Local transcription threads").isClickable)
        val live = Robolectric.buildActivity(
            LivePreviewActivity::class.java,
            verifyTarget("Live preview", LivePreviewActivity::class.java.name),
        ).setup().get()
        assertTrue(live.window.decorView.requireRow("Streaming live preview").isClickable)
        verifyTarget("Live cloud transcription", TranscriptionActivity::class.java.name)
        verifyTarget("AI cleanup", CleanupActivity::class.java.name)
        val styles = Robolectric.buildActivity(
            StyleManagerActivity::class.java,
            verifyTarget("Prompts and styles", StyleManagerActivity::class.java.name),
        ).setup().get()
        assertTrue(styles.window.decorView.requireRow("+ New style").isClickable)
        val cleanup = Robolectric.buildActivity(
            CleanupActivity::class.java,
            verifyTarget("Per-app styles", CleanupActivity::class.java.name),
        ).setup().get()
        assertTrue(cleanup.window.decorView.requireRow("Remember cleanup style per app").isClickable)
        val words = Robolectric.buildActivity(
            BehaviorActivity::class.java,
            verifyTarget("Words and snippets", BehaviorActivity::class.java.name),
        ).setup().get()
        assertTrue(words.window.decorView.requireRow("Personal vocabulary").isClickable)
        verifyTarget("Snippets", SnippetManagerActivity::class.java.name)
        root.requireRow("Simple guided presets").performClick()
        val roundTrip = Robolectric.buildActivity(DictationPresetsActivity::class.java, shadowOf(activity).nextStartedActivity)
            .setup().get()
        assertFalse(roundTrip.window.decorView.allTexts().any { it.contains(secretUrl) })
        assertFalse(roundTrip.window.decorView.allTexts().any { it.contains("On-device fallback") })

        assertEquals("Opening Advanced and navigating must not write preferences", before, prefs.all)
    }
}
