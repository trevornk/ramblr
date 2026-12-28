package com.trevornk.ramblr

import android.content.Context
import kotlin.concurrent.thread

internal fun historyReprocessEnvironment(
    context: Context,
    store: DictationHistoryStore,
    retentionEnabled: () -> Boolean,
    // Neither the base nor the combined integration exposes a live Private-mode gate.
    privateMode: () -> Boolean = { false },
) = HistoryReprocessEnvironment(
    savedAccessDenial = { HistoryReprocessBlock.PRIVATE.takeIf { privateMode() } },
    retentionEnabled = retentionEnabled,
    contains = { it in store.all() },
    entries = { ProviderChainStore.load(context).capableEntriesFor(needsTranscription = false) },
    cloudEnabled = { CloudFeatureToggle.cleanupEnabled(context) },
    consentMissing = { KeyboardTranslationReadiness.consentMissing(context) },
    credential = { entry ->
        val key = if (entry.id.isBlank()) "" else ProviderCredentialStore.get(context, entry.id)
        key.ifBlank {
            if (ProviderCredentialStore.canUseLegacyKey(entry.kind, entry.baseUrlOverride)) {
                ProviderCredentialStore.getLegacyByKind(context, entry.kind)
            } else {
                ""
            }
        }
    },
    localModel = {
        val model = LocalCleanupProvider.selectedModel(context)
        ModelDownloader.localCleanupModelFile(context, model)?.takeIf { it.isFile }?.let {
            HistoryLocalModel(it.absolutePath, model.name, LocalCleanupProvider.systemPromptFor(model))
        }
    },
    actionCurrent = { action ->
        when (action) {
            is HistoryReprocessAction.Cleanup -> action.persona in PersonaRegistry.all(context)
            is HistoryReprocessAction.Translate -> action.language in KeyboardTranslation.chosen(context)
        }
    },
)

internal sealed class HistoryReprocessResult {
    data class Candidate(val text: String, val partial: PartialCleanup?) : HistoryReprocessResult()
    data class Failure(val message: String) : HistoryReprocessResult()
}

internal fun runHistoryReprocess(
    environment: HistoryReprocessEnvironment,
    session: HistoryReprocessSession,
    attempt: HistoryReprocessSession.Attempt,
    callback: (HistoryReprocessResult) -> Unit,
) {
    thread(name = "history-reprocess") {
        val route = attempt.route
        val authorized = { runCatching { session.isAuthorized(attempt) }.getOrDefault(false) }
        val failed = HistoryReprocessResult.Failure("The selected route could not produce a result.")
        try {
            if (!authorized()) {
                callback(failed)
                return@thread
            }
            val key = if (route.endpoint == null) "" else environment.credential(route.entry)
            if (route.endpoint != null && historyCredentialDigest(key) != route.credentialDigest) {
                callback(HistoryReprocessResult.Failure(HistoryReprocessBlock.ROUTE_CHANGED.message))
                return@thread
            }
            val transport = HistoryReprocessTransport(route.endpoint, route.entry.kind, authorized)
            PostProcessor.processProviderChain(
                text = session.source.rawText,
                prompt = route.action.prompt,
                chain = route.chain,
                cursor = CleanupWaterfallCursor(),
                cancelHolder = attempt.holder,
                credentialLookup = { key },
                entryCredentialLookup = { key },
                localModelPath = { route.localModel?.path?.takeIf { authorized() } },
                localPrompt = route.localModel?.prompt ?: PostProcessor.SIMPLE_PROMPT,
                transport = transport,
                fidelityGuard = route.action.fidelityGuard,
                styleIntent = route.action.intent,
                localInference = HistoryReprocessLocalInference(authorized, { session.active === attempt }),
            ) { result ->
                val text = result.text
                callback(
                    when {
                        !text.isNullOrBlank() && result.error == null && result.processing?.stepGroup == route.stepGroup ->
                            HistoryReprocessResult.Candidate(text, result.partial)
                        transport.failure != null -> HistoryReprocessResult.Failure(checkNotNull(transport.failure))
                        result.error?.startsWith("Cloud cleanup output rejected (") == true ->
                            HistoryReprocessResult.Failure("Cloud cleanup output did not pass the fidelity check.")
                        else -> failed
                    },
                )
            }
        } catch (_: Exception) {
            callback(failed)
        }
    }
}

private class HistoryReprocessLocalInference(
    private val authorized: () -> Boolean,
    private val active: () -> Boolean,
) : LocalInferenceEngine {
    override fun prepare(modelPath: String) {
        if (authorized()) RealLocalInferenceEngine.prepare(modelPath)
    }

    override fun complete(
        systemPrompt: String,
        userText: String,
        modelPath: String,
        deadlineAtMs: Long,
        isCancelled: () -> Boolean,
    ): LocalInferenceResult {
        if (!authorized()) return LocalInferenceResult.Cancelled
        return RealLocalInferenceEngine.complete(systemPrompt, userText, modelPath, deadlineAtMs) {
            !active() || isCancelled()
        }
    }
}
