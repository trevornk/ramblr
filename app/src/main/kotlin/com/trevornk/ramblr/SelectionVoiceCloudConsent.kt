package com.trevornk.ramblr

import android.content.Context

/**
 * Separate, revocable consent for sending selected text and a spoken edit instruction to the
 * user's configured cloud cleanup provider chain (#429).
 *
 * Deliberately distinct from dictation/translation consent ([KeyboardTranslationReadiness.KEY_CONSENT]):
 * editing text selected out of another app by voice sends both that selection and the recognized
 * instruction off-device, so it requires its own opt-in and can be turned off independently in
 * [CloudProviderActivity].
 */
object SelectionVoiceCloudConsent {
    const val PREFS_NAME = "ramblr"
    const val KEY_CONSENT = "selection_voice_cloud_edit_consent"

    fun isGranted(context: Context): Boolean =
        prefs(context).getBoolean(KEY_CONSENT, false)

    fun grant(context: Context) {
        prefs(context).edit().putBoolean(KEY_CONSENT, true).apply()
    }

    fun revoke(context: Context) {
        prefs(context).edit().putBoolean(KEY_CONSENT, false).apply()
    }

    private fun prefs(context: Context) =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
}
