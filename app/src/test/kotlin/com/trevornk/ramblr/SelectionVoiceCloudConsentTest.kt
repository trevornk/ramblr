package com.trevornk.ramblr

import android.content.Context
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SelectionVoiceCloudConsentTest {

    private lateinit var context: Context

    @Before fun setUp() {
        context = RuntimeEnvironment.getApplication()
        context.getSharedPreferences(SelectionVoiceCloudConsent.PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .clear()
            .commit()
    }

    @Test fun defaultsToFalse() {
        assertFalse(SelectionVoiceCloudConsent.isGranted(context))
    }

    @Test fun grantAndRevokeToggleTheConsentFlag() {
        SelectionVoiceCloudConsent.grant(context)
        assertTrue(SelectionVoiceCloudConsent.isGranted(context))

        val rawValue = context.getSharedPreferences("ramblr", Context.MODE_PRIVATE)
            .getBoolean("selection_voice_cloud_edit_consent", false)
        assertTrue(rawValue)

        SelectionVoiceCloudConsent.revoke(context)
        assertFalse(SelectionVoiceCloudConsent.isGranted(context))
    }

    @Test fun consentIsSeparateFromDictationAndTranslationConsent() {
        KeyboardTranslationReadiness.grantConsent(context)
        assertFalse(SelectionVoiceCloudConsent.isGranted(context))

        SelectionVoiceCloudConsent.grant(context)
        assertTrue(SelectionVoiceCloudConsent.isGranted(context))

        SelectionVoiceCloudConsent.revoke(context)
        assertFalse(SelectionVoiceCloudConsent.isGranted(context))
        val dictationConsent = context.getSharedPreferences("ramblr", Context.MODE_PRIVATE)
            .getBoolean(KeyboardTranslationReadiness.KEY_CONSENT, false)
        assertTrue(dictationConsent)
    }
}
