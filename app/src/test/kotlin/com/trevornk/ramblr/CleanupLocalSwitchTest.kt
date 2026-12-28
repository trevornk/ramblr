package com.trevornk.ramblr

import android.app.AlertDialog
import android.app.Application
import android.content.Intent
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.work.WorkInfo
import com.google.android.material.materialswitch.MaterialSwitch
import com.google.android.material.radiobutton.MaterialRadioButton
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
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowAlertDialog
import org.robolectric.shadows.ShadowLooper
import org.robolectric.shadows.ShadowToast
import java.io.File
import java.util.UUID

/**
 * #345: choosing Local before the cleanup model is installed parks the choice as pending and tells
 * the user the switch finishes after the download. A successful download used to select the model
 * but never finish the switch, so cleanup kept going to the cloud step.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class CleanupLocalSwitchTest {

    private val app: Application get() = RuntimeEnvironment.getApplication()
    private val model = LOCAL_CLEANUP_MODEL_CATALOG.first()

    @Before fun setUp() {
        if (!androidx.work.WorkManager.isInitialized()) {
            androidx.work.WorkManager.initialize(app, androidx.work.Configuration.Builder().build())
        }
        // Start from a Cloud cleanup user with the model not installed.
        CloudFeatureToggle.setCleanupEnabled(app, true)
        ModelDownloader.modelDir(app, model).deleteRecursively()
    }

    private fun launch(): CleanupActivity =
        Robolectric.buildActivity(CleanupActivity::class.java, Intent(app, CleanupActivity::class.java))
            .setup().get()

    private fun installModel(model: Model = this.model) {
        val dir = ModelDownloader.modelDir(app, model)
        dir.mkdirs()
        File(dir, ".complete").writeText("ok")
        assertTrue(ModelDownloader.isInstalled(app, model))
    }

    private fun info(id: UUID, state: WorkInfo.State) = WorkInfo(id, state, emptySet())

    /** RUNNING then SUCCEEDED for the same work id, as WorkManager delivers a real download. */
    private fun CleanupActivity.completeDownload() {
        val id = UUID.randomUUID()
        onCleanupModelWorkInfos(model, listOf(info(id, WorkInfo.State.RUNNING)))
        installModel()
        onCleanupModelWorkInfos(model, listOf(info(id, WorkInfo.State.SUCCEEDED)))
    }

    @Test fun `Local chosen before the model exists finishes switching when the download succeeds`() {
        val activity = launch()
        activity.onSelectSimpleCleanup(SimpleCleanupChoice.LOCAL)
        assertTrue(activity.pendingLocalCleanupSelection)
        assertTrue("still cloud until the model exists", CloudFeatureToggle.cleanupEnabled(app))

        activity.completeDownload()

        assertFalse(activity.pendingLocalCleanupSelection)
        assertFalse("cleanup must now route to the on-device model", CloudFeatureToggle.cleanupEnabled(app))
        val local = ProviderChainStore.load(app).entries.single { it.kind == ProviderKind.LOCAL }
        assertEquals(model.archive, local.model)
        assertEquals("${model.name} ready — now used for cleanup", ShadowToast.getTextOfLatestToast())
    }

    @Test fun `download with no Local choice pending only selects the model and keeps the tap-Local toast`() {
        val activity = launch()

        activity.completeDownload()

        assertTrue("must not switch on its own", CloudFeatureToggle.cleanupEnabled(app))
        assertEquals(
            "${model.name} ready — tap Local above to use it for cleanup",
            ShadowToast.getTextOfLatestToast(),
        )
        assertEquals(model.archive, app.getSharedPreferences("ramblr", 0).getString("local_cleanup_model_name", null))
    }

    @Test fun `tapping Cloud after Local cancels the pending switch so a later download does not flip it`() {
        val activity = launch()
        activity.onSelectSimpleCleanup(SimpleCleanupChoice.LOCAL)
        activity.onSelectSimpleCleanup(SimpleCleanupChoice.CLOUD)
        assertFalse(activity.pendingLocalCleanupSelection)

        activity.completeDownload()

        assertTrue(CloudFeatureToggle.cleanupEnabled(app))
        assertEquals(
            "${model.name} ready — tap Local above to use it for cleanup",
            ShadowToast.getTextOfLatestToast(),
        )
    }

    @Test fun `a SUCCEEDED state never seen in flight (stale replay) does not finish the switch`() {
        val activity = launch()
        activity.onSelectSimpleCleanup(SimpleCleanupChoice.LOCAL)
        installModel()

        activity.onCleanupModelWorkInfos(model, listOf(info(UUID.randomUUID(), WorkInfo.State.SUCCEEDED)))

        assertTrue(activity.pendingLocalCleanupSelection)
        assertTrue(CloudFeatureToggle.cleanupEnabled(app))
    }

    @Test fun `delete completing after finish persists cleanup off and revokes consent without updating UI`() {
        val licensedModel = LOCAL_CLEANUP_MODEL
        installModel(licensedModel)
        ModelLicenseConsent.recordAccepted(app, licensedModel)
        CloudFeatureToggle.setCleanupEnabled(app, false)
        val prefs = app.getSharedPreferences("ramblr", 0)
        prefs.edit()
            .putBoolean("use_post_processing", true)
            .putString("local_cleanup_model_name", licensedModel.archive)
            .apply()
        val activity = launch()
        val titles = arrayListOf<View>()
        activity.window.decorView.findViewsWithText(titles, "Improve my dictation with AI", View.FIND_VIEWS_WITH_TEXT)
        val settingsRow = titles.single().parent.parent as ViewGroup
        val cleanupSwitch = settingsRow.getChildAt(1) as MaterialSwitch
        assertTrue(cleanupSwitch.isChecked)
        val chain = ProviderChainStore.load(app)
        ShadowToast.reset()

        lateinit var complete: (Result<Unit>) -> Unit
        activity.deleteCleanupModel(licensedModel) { complete = it }
        activity.finish()
        assertTrue(activity.isFinishing)
        ModelDownloader.modelDir(app, licensedModel).deleteRecursively()
        complete(Result.success(Unit))

        assertFalse(prefs.getBoolean("use_post_processing", true))
        assertFalse(ModelLicenseConsent.hasAccepted(app, licensedModel))
        assertFalse(CloudFeatureToggle.cleanupEnabled(app))
        assertEquals(chain, ProviderChainStore.load(app))
        assertTrue(cleanupSwitch.isChecked)
        assertEquals(0, ShadowToast.shownToastCount())
    }

    private fun CleanupActivity.radioFor(label: String): MaterialRadioButton {
        val matches = arrayListOf<View>()
        window.decorView.findViewsWithText(matches, label, View.FIND_VIEWS_WITH_TEXT)
        val title = matches.single { (it as? TextView)?.text == label }
        val row = title.parent.parent as ViewGroup
        return row.getChildAt(1) as MaterialRadioButton
    }

    @Test fun `selecting Cloud from local speech and AI cleanup on declines cleanly without seeding OpenAI`() {
        val prefs = app.getSharedPreferences("ramblr", 0)
        prefs.edit()
            .putBoolean("use_local", true)
            .putBoolean("use_post_processing", true)
            .putBoolean("local_cleanup_consent_seen", false)
            .apply()
        CloudFeatureToggle.setCleanupEnabled(app, false)
        val localOnly = ProviderChain(listOf(ProviderChainEntry(ProviderKind.LOCAL, model.archive)))
        ProviderChainStore.save(app, localOnly)
        val activity = launch()

        activity.onSelectSimpleCleanup(SimpleCleanupChoice.CLOUD)

        val dialog = ShadowAlertDialog.getLatestAlertDialog()
        assertNotNull("consent dialog must be shown", dialog)
        val message = dialog.findViewById<TextView>(android.R.id.message).text.toString()
        assertTrue("must name default OpenAI host: $message", message.contains("api.openai.com"))
        // Not mutated before user answers.
        assertFalse(CloudFeatureToggle.cleanupEnabled(app))
        assertEquals(localOnly, ProviderChainStore.load(app))

        dialog.getButton(AlertDialog.BUTTON_NEGATIVE).performClick()
        ShadowLooper.idleMainLooper()

        assertFalse(CloudFeatureToggle.cleanupEnabled(app))
        assertFalse(prefs.getBoolean("local_cleanup_consent_seen", false))
        assertEquals("must not seed OpenAI on decline", localOnly, ProviderChainStore.load(app))
        assertTrue(activity.radioFor("Local").isChecked)
        assertFalse(activity.radioFor("Cloud").isChecked)
    }

    @Test fun `selecting Cloud confirms consent, lists all failover hosts, seeds OpenAI only when missing, and enables cloud`() {
        val prefs = app.getSharedPreferences("ramblr", 0)
        prefs.edit()
            .putBoolean("use_local", true)
            .putBoolean("use_post_processing", true)
            .putBoolean("local_cleanup_consent_seen", false)
            .apply()
        CloudFeatureToggle.setCleanupEnabled(app, false)
        val multiChain = ProviderChain(
            listOf(
                ProviderChainEntry(ProviderKind.GEMINI, "gemini-2.5-flash"),
                ProviderChainEntry(ProviderKind.ANTHROPIC, "claude-haiku-4-5"),
                ProviderChainEntry(ProviderKind.LOCAL, model.archive),
            )
        )
        ProviderChainStore.save(app, multiChain)
        val activity = launch()

        activity.onSelectSimpleCleanup(SimpleCleanupChoice.CLOUD)

        val dialog = ShadowAlertDialog.getLatestAlertDialog()
        assertNotNull("consent dialog must be shown", dialog)
        val message = dialog.findViewById<TextView>(android.R.id.message).text.toString()
        assertTrue(
            "must name all failover hosts: $message",
            message.contains("generativelanguage.googleapis.com, api.anthropic.com"),
        )

        dialog.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
        ShadowLooper.idleMainLooper()

        assertTrue(CloudFeatureToggle.cleanupEnabled(app))
        assertTrue(prefs.getBoolean("local_cleanup_consent_seen", false))
        assertEquals(multiChain, ProviderChainStore.load(app))
        assertTrue(activity.radioFor("Cloud").isChecked)
        assertFalse(activity.radioFor("Local").isChecked)
    }

    @Test fun `selecting Cloud when chain is local-only seeds OpenAI only after consent`() {
        val prefs = app.getSharedPreferences("ramblr", 0)
        prefs.edit()
            .putBoolean("use_local", true)
            .putBoolean("use_post_processing", true)
            .putBoolean("local_cleanup_consent_seen", false)
            .apply()
        CloudFeatureToggle.setCleanupEnabled(app, false)
        val localOnly = ProviderChain(listOf(ProviderChainEntry(ProviderKind.LOCAL, model.archive)))
        ProviderChainStore.save(app, localOnly)
        val activity = launch()

        activity.onSelectSimpleCleanup(SimpleCleanupChoice.CLOUD)
        val dialog = ShadowAlertDialog.getLatestAlertDialog()
        assertNotNull(dialog)
        assertEquals(localOnly, ProviderChainStore.load(app))

        dialog.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
        ShadowLooper.idleMainLooper()

        assertTrue(CloudFeatureToggle.cleanupEnabled(app))
        assertTrue(prefs.getBoolean("local_cleanup_consent_seen", false))
        assertTrue(ProviderChainStore.load(app).entries.any { it.kind == ProviderKind.OPENAI })
    }

    @Test fun `deleting active local cleanup model with unconsented cloud fallback prompts and decline turns cleanup off`() {
        installModel(model)
        val openai = ProviderChainEntry(ProviderKind.OPENAI, "gpt-5.4-mini", id = "o1")
        val anthropic = ProviderChainEntry(ProviderKind.ANTHROPIC, "claude-haiku-4-5", id = "a1")
        ProviderChainStore.save(app, ProviderChain(listOf(openai, anthropic, ProviderChainEntry(ProviderKind.LOCAL, model.archive))))
        ProviderCredentialStore.set(app, openai, "sk-test")
        CloudFeatureToggle.setCleanupEnabled(app, false)
        val prefs = app.getSharedPreferences("ramblr", 0)
        prefs.edit()
            .putBoolean("use_local", true)
            .putBoolean("use_post_processing", true)
            .putBoolean("local_cleanup_consent_seen", false)
            .putString("local_cleanup_model_name", model.archive)
            .apply()
        val activity = launch()

        activity.deleteCleanupModel(model) { complete ->
            ModelDownloader.modelDir(app, model).deleteRecursively()
            complete(Result.success(Unit))
        }

        val dialog = ShadowAlertDialog.getLatestAlertDialog()
        assertNotNull("consent dialog must be shown", dialog)
        val message = dialog.findViewById<TextView>(android.R.id.message).text.toString()
        assertTrue("must name all failover hosts: $message", message.contains("api.openai.com, api.anthropic.com"))
        assertFalse(CloudFeatureToggle.cleanupEnabled(app))

        dialog.getButton(AlertDialog.BUTTON_NEGATIVE).performClick()
        ShadowLooper.idleMainLooper()

        assertFalse(prefs.getBoolean("use_post_processing", true))
        assertFalse(CloudFeatureToggle.cleanupEnabled(app))
        assertFalse(prefs.getBoolean("local_cleanup_consent_seen", false))
    }

    @Test fun `deleting active local cleanup model with unconsented cloud fallback switches to cloud on confirm`() {
        installModel(model)
        val openai = ProviderChainEntry(ProviderKind.OPENAI, "gpt-5.4-mini", id = "o1")
        ProviderChainStore.save(app, ProviderChain(listOf(openai, ProviderChainEntry(ProviderKind.LOCAL, model.archive))))
        ProviderCredentialStore.set(app, openai, "sk-test")
        CloudFeatureToggle.setCleanupEnabled(app, false)
        val prefs = app.getSharedPreferences("ramblr", 0)
        prefs.edit()
            .putBoolean("use_local", true)
            .putBoolean("use_post_processing", true)
            .putBoolean("local_cleanup_consent_seen", false)
            .putString("local_cleanup_model_name", model.archive)
            .apply()
        val activity = launch()

        activity.deleteCleanupModel(model) { complete ->
            ModelDownloader.modelDir(app, model).deleteRecursively()
            complete(Result.success(Unit))
        }

        val dialog = ShadowAlertDialog.getLatestAlertDialog()
        assertNotNull("consent dialog must be shown", dialog)
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
        ShadowLooper.idleMainLooper()

        assertTrue(prefs.getBoolean("use_post_processing", false))
        assertTrue(CloudFeatureToggle.cleanupEnabled(app))
        assertTrue(prefs.getBoolean("local_cleanup_consent_seen", false))
    }

    @Test fun `deleting active local cleanup model after finish turns cleanup off instead of switching unconsented`() {
        installModel(model)
        val openai = ProviderChainEntry(ProviderKind.OPENAI, "gpt-5.4-mini", id = "o1")
        ProviderChainStore.save(app, ProviderChain(listOf(openai, ProviderChainEntry(ProviderKind.LOCAL, model.archive))))
        ProviderCredentialStore.set(app, openai, "sk-test")
        CloudFeatureToggle.setCleanupEnabled(app, false)
        val prefs = app.getSharedPreferences("ramblr", 0)
        prefs.edit()
            .putBoolean("use_local", true)
            .putBoolean("use_post_processing", true)
            .putBoolean("local_cleanup_consent_seen", false)
            .putString("local_cleanup_model_name", model.archive)
            .apply()
        val activity = launch()

        lateinit var complete: (Result<Unit>) -> Unit
        activity.deleteCleanupModel(model) { complete = it }
        activity.finish()
        ModelDownloader.modelDir(app, model).deleteRecursively()
        complete(Result.success(Unit))

        assertFalse(prefs.getBoolean("use_post_processing", true))
        assertFalse(CloudFeatureToggle.cleanupEnabled(app))
        assertFalse(prefs.getBoolean("local_cleanup_consent_seen", false))
    }

    @Test fun `legacy state prompts on open and allow records consent without turning off cloud cleanup`() {
        val openai = ProviderChainEntry(ProviderKind.OPENAI, "gpt-5.4-mini", id = "legacy-o1")
        val anthropic = ProviderChainEntry(ProviderKind.ANTHROPIC, "claude-haiku-4-5", id = "legacy-a1")
        ProviderChainStore.save(app, ProviderChain(listOf(openai, anthropic, ProviderChainEntry(ProviderKind.LOCAL, model.archive))))
        ProviderCredentialStore.set(app, openai, "sk-test")
        CloudFeatureToggle.setCleanupEnabled(app, true)
        val prefs = app.getSharedPreferences("ramblr", 0)
        prefs.edit()
            .putBoolean("use_local", true)
            .putBoolean("use_post_processing", true)
            .putBoolean("local_cleanup_consent_seen", false)
            .apply()

        launch()

        val dialog = ShadowAlertDialog.getLatestAlertDialog()
        assertNotNull("legacy consent dialog must be shown on open", dialog)
        val message = dialog.findViewById<TextView>(android.R.id.message).text.toString()
        assertTrue("must name all cloud hosts: $message", message.contains("api.openai.com, api.anthropic.com"))

        dialog.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
        ShadowLooper.idleMainLooper()

        assertTrue(prefs.getBoolean("local_cleanup_consent_seen", false))
        assertTrue(CloudFeatureToggle.cleanupEnabled(app))
        assertTrue(prefs.getBoolean("use_post_processing", false))
    }

    @Test fun `legacy state decline turns off cloud cleanup, keeps local and AI cleanup on, and does not nag again`() {
        val openai = ProviderChainEntry(ProviderKind.OPENAI, "gpt-5.4-mini", id = "legacy-o2")
        val localEntry = ProviderChainEntry(ProviderKind.LOCAL, model.archive)
        ProviderChainStore.save(app, ProviderChain(listOf(openai, localEntry)))
        ProviderCredentialStore.set(app, openai, "sk-test")
        CloudFeatureToggle.setCleanupEnabled(app, true)
        val prefs = app.getSharedPreferences("ramblr", 0)
        prefs.edit()
            .putBoolean("use_local", true)
            .putBoolean("use_post_processing", true)
            .putBoolean("local_cleanup_consent_seen", false)
            .apply()

        launch()

        val dialog = ShadowAlertDialog.getLatestAlertDialog()
        assertNotNull(dialog)
        dialog.getButton(AlertDialog.BUTTON_NEGATIVE).performClick()
        ShadowLooper.idleMainLooper()

        assertFalse(CloudFeatureToggle.cleanupEnabled(app))
        assertTrue("AI cleanup switch stays on", prefs.getBoolean("use_post_processing", false))
        assertFalse(prefs.getBoolean("local_cleanup_consent_seen", false))
        assertTrue("LOCAL entry stays in chain", ProviderChainStore.load(app).entries.contains(localEntry))

        ShadowAlertDialog.reset()
        launch()
        assertEquals(null, ShadowAlertDialog.getLatestAlertDialog())
    }

    @Test fun `legacy state cancel turns off cloud cleanup and does not show dialog twice at once`() {
        val openai = ProviderChainEntry(ProviderKind.OPENAI, "gpt-5.4-mini", id = "legacy-o3")
        ProviderChainStore.save(app, ProviderChain(listOf(openai, ProviderChainEntry(ProviderKind.LOCAL, model.archive))))
        ProviderCredentialStore.set(app, openai, "sk-test")
        CloudFeatureToggle.setCleanupEnabled(app, true)
        val prefs = app.getSharedPreferences("ramblr", 0)
        prefs.edit()
            .putBoolean("use_local", true)
            .putBoolean("use_post_processing", true)
            .putBoolean("local_cleanup_consent_seen", false)
            .apply()

        val controller = Robolectric.buildActivity(CleanupActivity::class.java, Intent(app, CleanupActivity::class.java))
            .setup()
        val first = ShadowAlertDialog.getLatestAlertDialog()
        assertNotNull(first)
        assertTrue(first.isShowing)

        // Triggering onResume again while showing must not replace/duplicate the dialog.
        controller.pause().resume()
        assertEquals(first, ShadowAlertDialog.getLatestAlertDialog())
        assertEquals(1, ShadowAlertDialog.getShownDialogs().count { it.isShowing })

        first.cancel()
        ShadowLooper.idleMainLooper()

        assertFalse(CloudFeatureToggle.cleanupEnabled(app))
        assertTrue(prefs.getBoolean("use_post_processing", false))
        assertFalse(prefs.getBoolean("local_cleanup_consent_seen", false))
    }

    @Test fun `legacy state without a configured cloud cleanup key does not prompt on open`() {
        val openai = ProviderChainEntry(ProviderKind.OPENAI, "gpt-5.4-mini", id = "legacy-nokey")
        ProviderChainStore.save(app, ProviderChain(listOf(openai)))
        CloudFeatureToggle.setCleanupEnabled(app, true)
        app.getSharedPreferences("ramblr", 0).edit()
            .putBoolean("use_local", true)
            .putBoolean("use_post_processing", true)
            .putBoolean("local_cleanup_consent_seen", false)
            .apply()

        ShadowAlertDialog.reset()
        launch()

        assertEquals(null, ShadowAlertDialog.getLatestAlertDialog())
    }
}
