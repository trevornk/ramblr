package com.trevornk.ramblr

import android.app.AlertDialog
import android.app.Application
import android.content.Intent
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import com.google.android.material.materialswitch.MaterialSwitch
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

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class CloudProviderConsentGateTest {

    private val app: Application get() = RuntimeEnvironment.getApplication()
    private val prefs get() = app.getSharedPreferences("ramblr", 0)

    private val multiChain = ProviderChain(
        listOf(
            ProviderChainEntry(ProviderKind.LOCAL, "local-model"),
            ProviderChainEntry(ProviderKind.OPENAI, "gpt-5.4-mini"),
            ProviderChainEntry(ProviderKind.ANTHROPIC, "claude-haiku-4-5"),
        )
    )

    @Before fun setUp() {
        prefs.edit().clear().apply()
        ProviderChainStore.save(app, multiChain)
        ShadowAlertDialog.reset()
    }

    private fun launch(): CloudProviderActivity =
        Robolectric.buildActivity(CloudProviderActivity::class.java, Intent(app, CloudProviderActivity::class.java))
            .setup().get()

    private fun CloudProviderActivity.rowAndSwitch(title: String): Pair<ViewGroup, MaterialSwitch> {
        val matches = arrayListOf<View>()
        window.decorView.findViewsWithText(matches, title, View.FIND_VIEWS_WITH_TEXT)
        return matches.mapNotNull { view ->
            if ((view as? TextView)?.text != title) return@mapNotNull null
            val row = view.parent?.parent as? ViewGroup ?: return@mapNotNull null
            val sw = row.getChildAt(1) as? MaterialSwitch ?: return@mapNotNull null
            row to sw
        }.single()
    }

    @Test fun `turning off cloud transcription with cloud cleanup on requires consent and decline reverts switch`() {
        prefs.edit()
            .putBoolean("use_local", false)
            .putBoolean("use_post_processing", true)
            .putBoolean("local_cleanup_consent_seen", false)
            .apply()
        CloudFeatureToggle.setCleanupEnabled(app, true)
        val activity = launch()
        val (row, sw) = activity.rowAndSwitch("Transcription")
        assertTrue(sw.isChecked)

        row.performClick()

        val dialog = ShadowAlertDialog.getLatestAlertDialog()
        assertNotNull(dialog)
        val message = dialog.findViewById<TextView>(android.R.id.message).text.toString()
        assertTrue("must list all failover hosts: $message", message.contains("api.openai.com, api.anthropic.com"))

        dialog.getButton(AlertDialog.BUTTON_NEGATIVE).performClick()
        ShadowLooper.idleMainLooper()

        assertFalse(prefs.getBoolean("use_local", true))
        assertFalse(prefs.getBoolean("local_cleanup_consent_seen", false))
        assertTrue(sw.isChecked)
    }

    @Test fun `turning off cloud transcription confirms consent and switches to local`() {
        prefs.edit()
            .putBoolean("use_local", false)
            .putBoolean("use_post_processing", true)
            .putBoolean("local_cleanup_consent_seen", false)
            .apply()
        CloudFeatureToggle.setCleanupEnabled(app, true)
        val activity = launch()
        val (row, sw) = activity.rowAndSwitch("Transcription")

        row.performClick()
        ShadowAlertDialog.getLatestAlertDialog().getButton(AlertDialog.BUTTON_POSITIVE).performClick()
        ShadowLooper.idleMainLooper()

        assertTrue(prefs.getBoolean("use_local", false))
        assertTrue(prefs.getBoolean("local_cleanup_consent_seen", false))
        assertFalse(sw.isChecked)
    }

    @Test fun `turning on cloud cleanup with local transcription and AI cleanup on requires consent and cancel reverts`() {
        prefs.edit()
            .putBoolean("use_local", true)
            .putBoolean("use_post_processing", true)
            .putBoolean("local_cleanup_consent_seen", false)
            .apply()
        CloudFeatureToggle.setCleanupEnabled(app, false)
        val activity = launch()
        val (row, sw) = activity.rowAndSwitch("Cleanup")
        assertFalse(sw.isChecked)

        row.performClick()

        val dialog = ShadowAlertDialog.getLatestAlertDialog()
        assertNotNull(dialog)
        val message = dialog.findViewById<TextView>(android.R.id.message).text.toString()
        assertTrue("must list all failover hosts: $message", message.contains("api.openai.com, api.anthropic.com"))

        dialog.cancel()
        ShadowLooper.idleMainLooper()

        assertFalse(CloudFeatureToggle.cleanupEnabled(app))
        assertFalse(prefs.getBoolean("local_cleanup_consent_seen", false))
        assertFalse(sw.isChecked)
    }

    @Test fun `turning on cloud cleanup confirms consent and enables cloud cleanup`() {
        prefs.edit()
            .putBoolean("use_local", true)
            .putBoolean("use_post_processing", true)
            .putBoolean("local_cleanup_consent_seen", false)
            .apply()
        CloudFeatureToggle.setCleanupEnabled(app, false)
        val activity = launch()
        val (row, sw) = activity.rowAndSwitch("Cleanup")

        row.performClick()
        ShadowAlertDialog.getLatestAlertDialog().getButton(AlertDialog.BUTTON_POSITIVE).performClick()
        ShadowLooper.idleMainLooper()

        assertTrue(CloudFeatureToggle.cleanupEnabled(app))
        assertTrue(prefs.getBoolean("local_cleanup_consent_seen", false))
        assertTrue(sw.isChecked)
    }

    @Test fun `turning on cloud cleanup with AI cleanup off does not prompt`() {
        prefs.edit()
            .putBoolean("use_local", true)
            .putBoolean("use_post_processing", false)
            .putBoolean("local_cleanup_consent_seen", false)
            .apply()
        CloudFeatureToggle.setCleanupEnabled(app, false)
        val activity = launch()
        val (row, sw) = activity.rowAndSwitch("Cleanup")

        row.performClick()

        assertTrue(ShadowAlertDialog.getShownDialogs().isEmpty())
        assertTrue(CloudFeatureToggle.cleanupEnabled(app))
        assertFalse(prefs.getBoolean("local_cleanup_consent_seen", false))
        assertTrue(sw.isChecked)
    }
}
