package com.trevornk.ramblr

import android.content.Context
import android.content.SharedPreferences

/**
 * Opt-in (default OFF) toggle (#415): a long-press on the floating ring while RECORDING throws the
 * recording away instead of ending as a stop tap. Deliberately separate from
 * [LongPressCancelUndoToggle] (default on) so an upgrade never makes a hold destructive. Read fresh
 * at touch-down and when the long-press timer fires. Same "ramblr" prefs file and pattern as its
 * siblings. See [overlayLongPressActionFor].
 */
object LongPressDiscardsRecordingToggle {
    private const val PREFS_NAME = "ramblr"
    const val KEY = "long_press_discards_recording_enabled"
    private const val DEFAULT = false

    fun isEnabled(prefs: SharedPreferences): Boolean = prefs.getBoolean(KEY, DEFAULT)

    fun setEnabled(prefs: SharedPreferences, enabled: Boolean) {
        prefs.edit().putBoolean(KEY, enabled).apply()
    }

    fun isEnabled(context: Context): Boolean = isEnabled(prefs(context))

    fun setEnabled(context: Context, enabled: Boolean) = setEnabled(prefs(context), enabled)

    private fun prefs(context: Context) = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
}
