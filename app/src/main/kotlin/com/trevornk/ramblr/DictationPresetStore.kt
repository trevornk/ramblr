package com.trevornk.ramblr

import android.content.Context
import androidx.annotation.MainThread

internal enum class PresetField {
    ON_DEVICE_TRANSCRIPTION, CLOUD_CLEANUP, AI_CLEANUP, CLEANUP_STYLE, CLEANUP_PROMPT, LOCAL_CLEANUP_CONSENT,
}

/** Only fixed labels, toggle states and built-in style identifiers belong in a preview. */
internal enum class PresetValue { ON, OFF, VERBATIM, NATURAL, STRUCTURED, SAVED_STYLE, SAVED_PROMPT, DEFAULT }
internal data class PresetDiff(val field: PresetField, val before: PresetValue, val after: PresetValue)

internal sealed interface PresetPreview<out T> {
    data class Ready<T>(val change: PresetChange<T>) : PresetPreview<T>
    data class Blocked(val reasons: Set<PresetReason>) : PresetPreview<Nothing>
    data object Stale : PresetPreview<Nothing>
}

internal sealed interface PresetResult<out T> {
    data class Completed<T>(val value: T) : PresetResult<T>
    data object ConfirmationRequired : PresetResult<Nothing>
    data object Stale : PresetResult<Nothing>
    data object Cancelled : PresetResult<Nothing>
}

internal class PresetRestorePoint(private val prepare: () -> PresetPreview<Unit>) {
    @MainThread fun preview() = prepare()
}

internal class PresetChange<T>(
    val option: PresetOption?,
    val diff: List<PresetDiff>,
    val projected: PresetChoice,
    val addedEgress: Set<PresetEgress>,
    val removedEgress: Set<PresetEgress>,
    val requiresLocalCleanupConsent: Boolean,
    private val execute: (allowDisclosure: Boolean, grantConsent: Boolean) -> PresetResult<T>,
) {
    private var terminal: PresetResult<T>? = null

    @MainThread fun cancel() {
        if (terminal == null) terminal = PresetResult.Cancelled
    }

    @MainThread fun confirm(
        allowDisclosure: Boolean = false,
        grantLocalCleanupConsent: Boolean = false,
    ): PresetResult<T> {
        terminal?.let { return it }
        val result = execute(allowDisclosure, grantLocalCleanupConsent)
        if (result != PresetResult.ConfirmationRequired) terminal = result
        return result
    }
}

/** Read-only until confirmation. Use from the settings main thread with short-lived previews. */
internal class DictationPresetStore(context: Context) {
    private val prefs = context.getSharedPreferences("ramblr", Context.MODE_PRIVATE)

    @MainThread
    fun read(readiness: PresetReadiness): PresetModel {
        val snapshot = snapshot()
        return PresetModel(snapshot.choice(), snapshot.egress(), DictationPreset.ALL.map { snapshot.option(it, readiness) })
    }

    @MainThread
    fun previewApply(preset: DictationPreset, readiness: PresetReadiness): PresetPreview<PresetRestorePoint> {
        val before = snapshot()
        val option = before.option(preset, readiness)
        if (option.support == PresetSupport.UNSUPPORTED || option.support == PresetSupport.NEEDS_SETUP) {
            return PresetPreview.Blocked(option.reasons)
        }

        val target = before.raw.toMutableMap()
        val styled = preset.style != PresetStyle.VERBATIM
        if (before.useLocal != (preset.routing == PresetRouting.FAST)) target[USE_LOCAL] = !before.useLocal
        if (before.cleanup != styled) target[PostProcessingToggle.KEY] = styled
        if (styled && !before.cloudCleanup) target[USE_CLOUD_CLEANUP] = true
        if (!styled) {
            target[STYLE] = PostProcessor.VERBATIM_STYLE_KEY
        } else if (before.isBuiltInSelection && before.globalStyle != preset.style) {
            val persona = if (preset.style == PresetStyle.NATURAL) CleanupPersonas.NATURAL else CleanupPersonas.NOTES
            target[STYLE] = persona.key
            target[PROMPT] = CleanupPersonas.promptForExplicitSelection(persona)
        } else if (before.explicitVerbatim) {
            target[STYLE] = null
        }

        val requiresConsent = Snapshot(target).needsLocalCleanupConsent()
        if (requiresConsent) target[CONSENT] = true
        val after = Snapshot(target.toMap())
        return prepare(before, after, requiresConsent, option) { PresetRestorePoint { previewRestore(before, after) } }
    }

    private fun previewRestore(before: Snapshot, after: Snapshot): PresetPreview<Unit> {
        if (snapshot() != after) return PresetPreview.Stale
        if (before.needsLocalCleanupConsent() && before != after) {
            return PresetPreview.Blocked(setOf(PresetReason.RESTORE_WOULD_ENABLE_UNCONSENTED_CLEANUP))
        }
        return prepare(after, before, requiresConsent = false) { }
    }

    private fun <T> prepare(
        before: Snapshot,
        after: Snapshot,
        requiresConsent: Boolean,
        option: PresetOption? = null,
        success: () -> T,
    ): PresetPreview<T> {
        val changes = fields.keys.filter { before.raw[it] != after.raw[it] }
        val oldEgress = before.egress()
        val newEgress = after.egress()
        val added = newEgress - oldEgress
        val diff = changes.map { key ->
            PresetDiff(fields.getValue(key), before.diffValue(key), after.diffValue(key))
        }
        return PresetPreview.Ready(PresetChange(
            option, diff, after.choice(), added, oldEgress - newEgress, requiresConsent,
        ) { allowDisclosure, grantConsent ->
            synchronized(prefs) {
                when {
                    snapshot() != before -> PresetResult.Stale
                    added.isNotEmpty() && !allowDisclosure -> PresetResult.ConfirmationRequired
                    requiresConsent && !grantConsent -> PresetResult.ConfirmationRequired
                    else -> {
                        if (changes.isNotEmpty()) {
                            val editor = prefs.edit()
                            for (key in changes) {
                                when (val value = after.raw[key]) {
                                    null -> editor.remove(key)
                                    is Boolean -> editor.putBoolean(key, value)
                                    is String -> editor.putString(key, value)
                                }
                            }
                            editor.apply()
                        }
                        PresetResult.Completed(success())
                    }
                }
            }
        })
    }

    private fun snapshot(): Snapshot {
        val raw = buildMap<String, Any?> {
            for ((key, default) in booleanDefaults) {
                put(key, if (prefs.contains(key)) prefs.getBoolean(key, default) else null)
            }
            for (key in stringKeys) put(key, prefs.getString(key, null))
        }
        return Snapshot(raw)
    }

    private data class Snapshot(val raw: Map<String, Any?>) {
        private fun flag(key: String) = raw[key] as Boolean? ?: booleanDefaults.getValue(key)
        val useLocal = flag(USE_LOCAL)
        val cleanup = flag(PostProcessingToggle.KEY)
        val cloudCleanup = flag(USE_CLOUD_CLEANUP)
        private val consent = flag(CONSENT)
        private val chain = ProviderChainStore.normalizeLocalPosition(
            ProviderChainStore.deserialize(raw[CHAIN] as String?) ?: ProviderChain.DEFAULT_SINGLE_OPENAI_ENTRY,
        )
        private val cloudTranscription = ProviderChainRuntime.transcriptionCandidates(chain, flag(LOCAL_FALLBACK))
            .filter { it.kind != ProviderKind.LOCAL }

        private fun cloudCleanupSteps(enabled: Boolean): List<ProviderChainEntry> =
            ProviderChainRuntime.effectiveChainForCleanup(chain, enabled, flag(LOCAL_FALLBACK))
                .capableEntriesFor(needsTranscription = false).filter { it.kind != ProviderKind.LOCAL }

        private val styleKey = raw[STYLE] as String?
        val explicitVerbatim = styleKey == PostProcessor.VERBATIM_STYLE_KEY
        private val prompt = PostProcessor.effectiveSavedPrompt(raw[PROMPT] as String?, styleKey)
        private val builtIn = CleanupPersonas.BUILT_IN.firstOrNull {
            it.prompt == prompt && (styleKey == null || explicitVerbatim || it.key == styleKey)
        }
        val isBuiltInSelection = builtIn != null
        val globalStyle = when {
            explicitVerbatim -> PresetStyle.VERBATIM
            builtIn?.key == CleanupPersonas.NATURAL.key -> PresetStyle.NATURAL
            builtIn?.key == CleanupPersonas.NOTES.key -> PresetStyle.STRUCTURED
            else -> null
        }
        private val perAppStyles = if (flag(PerAppPersonaToggle.KEY)) {
            PerAppPersonaStore.parse(raw[PER_APP] as String?).values
        } else {
            emptyList()
        }
        private val mayProcessDictation = !explicitVerbatim ||
            perAppStyles.any { it != PostProcessor.VERBATIM_STYLE_KEY }

        fun option(preset: DictationPreset, readiness: PresetReadiness) =
            DictationPresets.option(preset, readiness, cloudTranscription, cloudCleanupSteps(enabled = true))

        fun needsLocalCleanupConsent() = LocalCleanupConsent.shouldPrompt(
            useLocal = useLocal, usePostProcessing = cleanup && mayProcessDictation, hasConsented = consent,
            cleanupIsLocalOnly = cloudCleanupSteps(cloudCleanup).isEmpty(),
        )

        fun egress(): Set<PresetEgress> = buildSet {
            if (!useLocal && cloudTranscription.isNotEmpty()) add(PresetEgress.CLOUD_BATCH_AUDIO)
            if (useLocal && flag(CLOUD_FALLBACK) && cloudTranscription.isNotEmpty()) add(PresetEgress.CLOUD_FALLBACK_AUDIO)
            // Live is independent of the batch candidate list, including its disabled steps.
            if (!useLocal && flag(CloudLiveToggle.KEY)) add(PresetEgress.CLOUD_LIVE_AUDIO)
            if (cloudCleanupSteps(cloudCleanup).isNotEmpty()) {
                if (cleanup && mayProcessDictation) add(PresetEgress.CLOUD_CLEANUP_TEXT)
                if (!useLocal || consent) {
                    if (mayProcessDictation) add(PresetEgress.CLOUD_KEYBOARD_TRANSLATION)
                    add(PresetEgress.CLOUD_SELECTION_TRANSLATION)
                }
            }
        }

        fun choice(): PresetChoice {
            val style = globalStyle.takeIf { cleanup || explicitVerbatim }
            val reasons = buildSet {
                if (!cloudCleanup && !explicitVerbatim) add(PresetCustomReason.CLOUD_CLEANUP_DISABLED)
                if (style == null) {
                    add(if (cleanup) PresetCustomReason.SAVED_PROMPT_OR_STYLE else PresetCustomReason.AI_CLEANUP_OFF)
                }
                if ((cleanup || explicitVerbatim) && perAppStyles.any { it != (styleKey ?: builtIn?.key) }) {
                    add(PresetCustomReason.PER_APP_STYLES)
                }
            }
            if (reasons.isNotEmpty() || style == null) return PresetChoice(null, reasons)
            return PresetChoice(DictationPreset(if (useLocal) PresetRouting.FAST else PresetRouting.BEST_QUALITY, style))
        }

        fun diffValue(key: String): PresetValue = when (key) {
            STYLE -> when (styleKey) {
                null -> PresetValue.DEFAULT
                PostProcessor.VERBATIM_STYLE_KEY -> PresetValue.VERBATIM
                CleanupPersonas.NATURAL.key -> PresetValue.NATURAL
                CleanupPersonas.NOTES.key -> PresetValue.STRUCTURED
                else -> PresetValue.SAVED_STYLE
            }
            PROMPT -> when (raw[PROMPT]) {
                null -> PresetValue.DEFAULT
                CleanupPersonas.NATURAL.prompt -> PresetValue.NATURAL
                CleanupPersonas.NOTES.prompt -> PresetValue.STRUCTURED
                else -> PresetValue.SAVED_PROMPT
            }
            else -> if (flag(key)) PresetValue.ON else PresetValue.OFF
        }
    }

    private companion object {
        const val USE_LOCAL = "use_local"
        const val USE_CLOUD_CLEANUP = "provider_chain_cloud_cleanup_enabled"
        const val CLOUD_FALLBACK = "allow_cloud_fallback"
        const val LOCAL_FALLBACK = "allow_local_fallback"
        const val CONSENT = KeyboardTranslationReadiness.KEY_CONSENT
        const val CHAIN = "provider_chain_entries"
        const val STYLE = "cleanup_style"
        const val PROMPT = "post_processing_prompt"
        const val PER_APP = "per_app_cleanup_persona"
        val fields = mapOf(
            USE_LOCAL to PresetField.ON_DEVICE_TRANSCRIPTION,
            USE_CLOUD_CLEANUP to PresetField.CLOUD_CLEANUP,
            PostProcessingToggle.KEY to PresetField.AI_CLEANUP,
            STYLE to PresetField.CLEANUP_STYLE,
            PROMPT to PresetField.CLEANUP_PROMPT,
            CONSENT to PresetField.LOCAL_CLEANUP_CONSENT,
        )
        val booleanDefaults = mapOf(
            USE_LOCAL to true,
            USE_CLOUD_CLEANUP to true,
            CLOUD_FALLBACK to false,
            LOCAL_FALLBACK to true,
            CloudLiveToggle.KEY to CloudLiveToggle.DEFAULT,
            PostProcessingToggle.KEY to false,
            PerAppPersonaToggle.KEY to true,
            CONSENT to false,
        )
        val stringKeys = listOf(
            CHAIN, STYLE, PROMPT, PER_APP, "custom_cleanup_personas",
            KeyboardTranslation.KEY_TARGET, KeyboardTranslation.KEY_LANGUAGES,
        )
    }
}
