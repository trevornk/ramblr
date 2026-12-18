package com.trevornk.ramblr

/**
 * Pure, redacted UI labels for [DictationPresetStore] models, diffs, routes, and reasons.
 * Never formats raw endpoints, model file paths, custom prompts, or credentials.
 */
internal object DictationPresetCopy {

    fun routingLabel(routing: PresetRouting): String = when (routing) {
        PresetRouting.FAST -> "Fast"
        PresetRouting.BEST_QUALITY -> "Best quality"
        PresetRouting.PRIVATE -> "Private"
    }

    fun styleLabel(style: PresetStyle): String = when (style) {
        PresetStyle.VERBATIM -> "Verbatim"
        PresetStyle.NATURAL -> "Natural"
        PresetStyle.STRUCTURED -> "Structured"
    }

    fun presetTitle(preset: DictationPreset): String =
        "${routingLabel(preset.routing)} · ${styleLabel(preset.style)}"

    fun presetDescription(preset: DictationPreset): String {
        val transcription = when (preset.routing) {
            PresetRouting.FAST -> "Prefers on-device transcription"
            PresetRouting.BEST_QUALITY -> "Prefers cloud transcription"
            PresetRouting.PRIVATE -> return ""
        }
        val cleanup = when (preset.style) {
            PresetStyle.VERBATIM -> "Verbatim skips dictation translation and text edits where it is the active style"
            PresetStyle.NATURAL -> "cloud cleanup with Natural style"
            PresetStyle.STRUCTURED -> "cloud cleanup with Notes style"
        }
        return "$transcription · $cleanup"
    }

    fun customReasonLabel(reason: PresetCustomReason): String = when (reason) {
        PresetCustomReason.CLOUD_CLEANUP_DISABLED -> "Cloud cleanup is turned off"
        PresetCustomReason.AI_CLEANUP_OFF -> "AI cleanup is off"
        PresetCustomReason.SAVED_PROMPT_OR_STYLE -> "A custom style or edited prompt is saved"
        PresetCustomReason.PER_APP_STYLES -> "Per-app styles override the global style"
    }

    fun choiceSummary(choice: PresetChoice): String {
        val matched = choice.matched
        if (matched != null) return presetTitle(matched)
        if (choice.reasons.isEmpty()) return "Custom"
        return "Custom\n" + choice.reasons.joinToString("\n") { customReasonLabel(it) }
    }

    fun supportLabel(support: PresetSupport): String = when (support) {
        PresetSupport.AVAILABLE -> "Ready"
        PresetSupport.NEEDS_SETUP -> "Needs setup"
        PresetSupport.TEMPORARILY_UNAVAILABLE -> "Temporarily unavailable"
        PresetSupport.UNSUPPORTED -> "Unavailable"
    }

    fun reasonLabel(reason: PresetReason): String = when (reason) {
        PresetReason.PRIVATE_EGRESS_UNPROVEN ->
            "Ramblr has yet to verify on-device-only behavior across audio, cleanup, retries, translation, and diagnostics."
        PresetReason.LOCAL_CLEANUP_USES_FIXED_PROMPT ->
            "On-device cleanup uses a fixed prompt and cannot apply the Structured style."
        PresetReason.LOCAL_MODEL_MISSING ->
            "Install or select an on-device model in Speech recognition."
        PresetReason.LOCAL_MODEL_DOWNLOADING ->
            "On-device speech model is still downloading."
        PresetReason.LOCAL_MODEL_FAILED_TO_LOAD ->
            "On-device speech model failed to load."
        PresetReason.CLOUD_TRANSCRIPTION_SETUP_REQUIRED ->
            "Configure a cloud transcription provider and key in Cloud providers."
        PresetReason.CLOUD_CLEANUP_SETUP_REQUIRED ->
            "Configure a cloud cleanup provider and key in Cloud providers."
        PresetReason.CLOUD_OFFLINE ->
            "Android reports no validated internet connection."
        PresetReason.RESTORE_WOULD_ENABLE_UNCONSENTED_CLEANUP ->
            "Restoring would re-enable cloud cleanup for on-device transcripts without saved consent."
    }

    fun egressLabel(egress: PresetEgress): String = when (egress) {
        PresetEgress.CLOUD_BATCH_AUDIO -> "Cloud batch audio transcription"
        PresetEgress.CLOUD_FALLBACK_AUDIO -> "Cloud fallback audio transcription"
        PresetEgress.CLOUD_LIVE_AUDIO -> "Cloud live audio transcription"
        PresetEgress.CLOUD_CLEANUP_TEXT -> "Cloud text cleanup"
        PresetEgress.CLOUD_KEYBOARD_TRANSLATION -> "Cloud keyboard and floating-icon dictation translation"
        PresetEgress.CLOUD_SELECTION_TRANSLATION -> "Cloud selected-text translation"
    }

    fun routeSummary(egress: Set<PresetEgress>): String {
        if (egress.isEmpty()) return "No cloud routes indicated by these dictation settings."
        return egress.sortedBy { it.ordinal }.joinToString(" · ") { egressLabel(it) }
    }

    private fun fieldLabel(field: PresetField): String = when (field) {
        PresetField.ON_DEVICE_TRANSCRIPTION -> "On-device transcription"
        PresetField.CLOUD_CLEANUP -> "Cloud cleanup"
        PresetField.AI_CLEANUP -> "AI cleanup"
        PresetField.CLEANUP_STYLE -> "Cleanup style"
        PresetField.CLEANUP_PROMPT -> "Cleanup prompt"
        PresetField.LOCAL_CLEANUP_CONSENT -> "Local-to-cloud cleanup consent"
    }

    private fun valueLabel(value: PresetValue): String = when (value) {
        PresetValue.ON -> "On"
        PresetValue.OFF -> "Off"
        PresetValue.VERBATIM -> "Verbatim"
        PresetValue.NATURAL -> "Natural"
        PresetValue.STRUCTURED -> "Structured (Notes)"
        PresetValue.SAVED_STYLE -> "Saved custom style"
        PresetValue.SAVED_PROMPT -> "Saved custom prompt"
        PresetValue.DEFAULT -> "Default"
    }

    fun formatDiff(diff: List<PresetDiff>): String {
        if (diff.isEmpty()) return "No settings will change."
        return diff.joinToString("\n") {
            "• ${fieldLabel(it.field)} · ${valueLabel(it.before)} → ${valueLabel(it.after)}"
        }
    }
}
