package com.trevornk.ramblr

/**
 * Target choice for a dictation that finishes while no real text field has input focus.
 *
 * Some apps deliberately leave their message box unfocused so the soft keyboard stays closed (Neo
 * Companion's chat panel does). Input focus then sits on a focusable container (its root
 * `LinearLayout`), which is neither editable nor an `EditText`. The fast path used to accept any
 * `isFocused` node, so that container became the only candidate: ACTION_SET_TEXT and ACTION_PASTE
 * on it do nothing, the dictation fell through to the clipboard, and the user had to tap the box
 * and paste by hand. The real `EditText` was never considered.
 *
 * The rule here is deliberately conservative -- it only fires when there is exactly one obvious
 * place the text can go. Anything ambiguous returns null and the caller keeps today's behavior
 * (clipboard fallback), because typing into the wrong field is worse than a manual paste.
 */

/** Facts about one node of the foreground window, read by the service; no Android types. */
internal data class FieldFacts(
    val packageName: String?,
    /** `isEditable` or an `EditText` class: something ACTION_SET_TEXT can write to. */
    val textField: Boolean,
    val enabled: Boolean,
    val visibleToUser: Boolean,
    val password: Boolean,
    val focused: Boolean,
)

/**
 * Index into [fields] of the one field to focus and write to, or null to leave target choice alone.
 *
 * Null (unchanged behavior) when: the window is not the app the dictation started in
 * ([expectedPackage], when known) or is Ramblr's own ([ownPackage]); a text field already has
 * focus (the normal path handles it, password or not); any visible password field is on screen
 * (a login form is not a place to guess); or the number of visible, enabled, non-password text
 * fields is not exactly one.
 */
internal fun soleUnfocusedFieldIndex(
    windowPackage: String?,
    expectedPackage: String?,
    ownPackage: String,
    fields: List<FieldFacts>,
): Int? {
    if (windowPackage == null || windowPackage == ownPackage) return null
    if (expectedPackage != null && expectedPackage != windowPackage) return null
    val visibleFields = fields.filter { it.textField && it.visibleToUser && it.packageName == windowPackage }
    if (visibleFields.any { it.focused || it.password }) return null
    val usable = visibleFields.filter { it.enabled }
    if (usable.size != 1) return null
    return fields.indexOf(usable.single())
}
