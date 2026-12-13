package com.trevornk.ramblr

import android.content.Context
import android.content.SharedPreferences

/**
 * Default-ON toggle (#415): a long-press on the floating ring while RECORDING opens the
 * Discard / Continue / Stop-and-transcribe menu ([RecordingMenuAction]). Non-destructive: the
 * recording keeps going while the menu is open and only an explicit menu choice discards or stops.
 * OFF restores the pre-#415 behavior (a hold while recording is just a tap that stops). Read fresh
 * at touch-down and when the long-press timer fires. Same "ramblr" prefs file and pattern as its
 * siblings. See [overlayLongPressActionFor].
 */
object LongPressRecordingMenuToggle {
    private const val PREFS_NAME = "ramblr"
    const val KEY = "long_press_recording_menu_enabled"
    private const val DEFAULT = true

    fun isEnabled(prefs: SharedPreferences): Boolean = prefs.getBoolean(KEY, DEFAULT)

    fun setEnabled(prefs: SharedPreferences, enabled: Boolean) {
        prefs.edit().putBoolean(KEY, enabled).apply()
    }

    fun isEnabled(context: Context): Boolean = isEnabled(prefs(context))

    fun setEnabled(context: Context, enabled: Boolean) = setEnabled(prefs(context), enabled)

    private fun prefs(context: Context) = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
}
