package com.trevornk.ramblr

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities

/** Uses existing setup signals without probing the network or passing credentials to the store. */
internal fun presetReadiness(context: Context, downloading: Boolean = false): PresetReadiness {
    val prefs = context.getSharedPreferences("ramblr", Context.MODE_PRIVATE)
    val installed = OnboardingWizard.isTranscriptionModelReady(
        transcriptionLocal = true,
        selectedModel = prefs.getString("model_name", "").orEmpty(),
        knownModels = MODEL_CATALOG.map { it.archive },
        installedModels = LocalTranscriber.availableModels(context),
    )
    val connectivity = context.getSystemService(ConnectivityManager::class.java)
    val capabilities = connectivity?.let { manager ->
        manager.activeNetwork?.let(manager::getNetworkCapabilities)
    }
    val chain = ProviderChainStore.load(context)
    val configured = chain.entries
        .filter { it.enabled && it.kind != ProviderKind.LOCAL && ProviderCredentialStore.isConfiguredOrLegacy(context, it) }
        .mapTo(mutableSetOf()) { it.id to it.kind }
    return PresetReadiness(
        localTranscription = when {
            installed -> LocalModelReadiness.READY
            downloading -> LocalModelReadiness.DOWNLOADING
            else -> LocalModelReadiness.NOT_INSTALLED
        },
        cloudOnline = capabilities?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) == true,
        cloudStepConfigured = { id, kind -> (id to kind) in configured },
    )
}

internal data class CurrentDictationRoutes(val recognition: String, val cleanup: String)

/** Summarizes the configured runtime paths using fixed labels only. */
internal fun currentDictationRoutes(context: Context, readiness: PresetReadiness): CurrentDictationRoutes {
    val prefs = context.getSharedPreferences("ramblr", Context.MODE_PRIVATE)
    val useLocal = prefs.getBoolean("use_local", true)
    val localFallback = DictationModeToggle.allowLocalFallback(context)
    val cloudFallback = DictationModeToggle.allowCloudFallback(context)
    val chain = ProviderChainStore.load(context)
    val speechSteps = ProviderChainRuntime.transcriptionCandidates(chain, localFallback)
    val cleanupSteps = ProviderChainRuntime.effectiveChainForCleanup(
        chain, CloudFeatureToggle.cleanupEnabled(context), localFallback,
    ).capableEntriesFor(needsTranscription = false)

    fun configuredRoute(steps: List<ProviderChainEntry>, includeLocal: Boolean): String =
        steps.filter {
            if (it.kind == ProviderKind.LOCAL) includeLocal else readiness.cloudStepConfigured(it.id, it.kind)
        }.joinToString(" → ", transform = ::redactedProviderLabel)

    val onDevice = when (readiness.localTranscription) {
        LocalModelReadiness.READY -> "On-device"
        LocalModelReadiness.NOT_INSTALLED -> "On-device · Model setup needed"
        LocalModelReadiness.DOWNLOADING -> "On-device · Model downloading"
        LocalModelReadiness.FAILED_TO_LOAD -> "On-device · Model failed to load"
    }
    val cloudSpeech = configuredRoute(speechSteps, includeLocal = false)
    val recognition = when {
        useLocal && !cloudFallback -> onDevice
        useLocal -> "$onDevice\nCloud fallback · ${cloudSpeech.ifEmpty { "Provider setup needed" }}"
        else -> buildString {
            append("Cloud · ")
            append(cloudSpeech.ifEmpty { "Provider setup needed" })
            if (speechSteps.any { it.kind == ProviderKind.LOCAL }) append("\nFallback · $onDevice")
        }
    }

    val cleanupRoute = configuredRoute(cleanupSteps, includeLocal = true)
    val cleanup = when {
        !PostProcessingToggle.isEnabled(context) -> "Off"
        cleanupSteps.isEmpty() -> "No enabled cleanup steps"
        cleanupRoute.isEmpty() -> "Cloud · Provider setup needed"
        else -> cleanupRoute
    }
    return CurrentDictationRoutes(recognition, cleanup)
}

internal fun redactedProviderLabel(entry: ProviderChainEntry): String {
    val provider = ProviderPresets.displayLabel(entry, CleanupDestination::label)
    return if (entry.baseUrlOverride.isNullOrBlank()) provider else "$provider (custom endpoint)"
}
