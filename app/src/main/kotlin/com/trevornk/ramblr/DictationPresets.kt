package com.trevornk.ramblr

internal enum class PresetRouting { FAST, BEST_QUALITY, PRIVATE }
internal enum class PresetStyle { VERBATIM, NATURAL, STRUCTURED }

internal data class DictationPreset(val routing: PresetRouting, val style: PresetStyle) {
    companion object {
        val ALL = PresetRouting.entries.flatMap { routing ->
            PresetStyle.entries.map { style -> DictationPreset(routing, style) }
        }
    }
}

internal enum class LocalModelReadiness { READY, NOT_INSTALLED, DOWNLOADING, FAILED_TO_LOAD }

/** Supplied from known setup state. The preset layer takes no credentials and runs no probes. */
internal data class PresetReadiness(
    val localTranscription: LocalModelReadiness = LocalModelReadiness.NOT_INSTALLED,
    val cloudOnline: Boolean = true,
    val cloudStepConfigured: (entryId: String, kind: ProviderKind) -> Boolean = { _, _ -> false },
)

internal enum class PresetSupport { AVAILABLE, NEEDS_SETUP, TEMPORARILY_UNAVAILABLE, UNSUPPORTED }

internal enum class PresetReason {
    PRIVATE_EGRESS_UNPROVEN,
    LOCAL_CLEANUP_USES_FIXED_PROMPT,
    LOCAL_MODEL_MISSING,
    LOCAL_MODEL_DOWNLOADING,
    LOCAL_MODEL_FAILED_TO_LOAD,
    CLOUD_TRANSCRIPTION_SETUP_REQUIRED,
    CLOUD_CLEANUP_SETUP_REQUIRED,
    CLOUD_OFFLINE,
    RESTORE_WOULD_ENABLE_UNCONSENTED_CLEANUP,
}

internal enum class PresetCustomReason {
    CLOUD_CLEANUP_DISABLED, AI_CLEANUP_OFF, SAVED_PROMPT_OR_STYLE, PER_APP_STYLES,
}

internal data class PresetChoice(val matched: DictationPreset?, val reasons: Set<PresetCustomReason> = emptySet())

/** Potential routes affected by the guided settings. Reachability and setup do not erase a route. */
internal enum class PresetEgress {
    CLOUD_BATCH_AUDIO, CLOUD_FALLBACK_AUDIO, CLOUD_LIVE_AUDIO, CLOUD_CLEANUP_TEXT, CLOUD_KEYBOARD_TRANSLATION,
    CLOUD_SELECTION_TRANSLATION,
}

internal data class PresetOption(
    val preset: DictationPreset,
    val support: PresetSupport,
    val reasons: Set<PresetReason>,
)

internal data class PresetModel(
    val current: PresetChoice,
    val egress: Set<PresetEgress>,
    val options: List<PresetOption>,
)

internal object DictationPresets {
    fun option(
        preset: DictationPreset,
        readiness: PresetReadiness,
        cloudTranscription: List<ProviderChainEntry>,
        cloudCleanup: List<ProviderChainEntry>,
    ): PresetOption {
        if (preset.routing == PresetRouting.PRIVATE) {
            val reasons = buildSet {
                add(PresetReason.PRIVATE_EGRESS_UNPROVEN)
                if (preset.style == PresetStyle.STRUCTURED) add(PresetReason.LOCAL_CLEANUP_USES_FIXED_PROMPT)
            }
            return PresetOption(preset, PresetSupport.UNSUPPORTED, reasons)
        }

        val setup = mutableSetOf<PresetReason>()
        val temporary = mutableSetOf<PresetReason>()
        if (preset.routing == PresetRouting.FAST) {
            when (readiness.localTranscription) {
                LocalModelReadiness.READY -> Unit
                LocalModelReadiness.NOT_INSTALLED -> setup += PresetReason.LOCAL_MODEL_MISSING
                LocalModelReadiness.DOWNLOADING -> temporary += PresetReason.LOCAL_MODEL_DOWNLOADING
                LocalModelReadiness.FAILED_TO_LOAD -> temporary += PresetReason.LOCAL_MODEL_FAILED_TO_LOAD
            }
        } else if (cloudTranscription.none { readiness.cloudStepConfigured(it.id, it.kind) }) {
            setup += PresetReason.CLOUD_TRANSCRIPTION_SETUP_REQUIRED
        } else if (!readiness.cloudOnline) {
            temporary += PresetReason.CLOUD_OFFLINE
        }

        if (preset.style != PresetStyle.VERBATIM) {
            if (cloudCleanup.none { readiness.cloudStepConfigured(it.id, it.kind) }) {
                setup += PresetReason.CLOUD_CLEANUP_SETUP_REQUIRED
            } else if (!readiness.cloudOnline) {
                temporary += PresetReason.CLOUD_OFFLINE
            }
        }

        val support = when {
            setup.isNotEmpty() -> PresetSupport.NEEDS_SETUP
            temporary.isNotEmpty() -> PresetSupport.TEMPORARILY_UNAVAILABLE
            else -> PresetSupport.AVAILABLE
        }
        return PresetOption(preset, support, setup + temporary)
    }
}
