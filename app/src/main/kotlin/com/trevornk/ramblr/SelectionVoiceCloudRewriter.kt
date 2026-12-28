package com.trevornk.ramblr

import android.content.Context
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

enum class SelectionVoiceCloudUnavailableReason {
    CLOUD_DISABLED,
    NO_CLOUD_PROVIDER,
    NO_KEY,
}

sealed class SelectionVoiceCloudPlan {
    /** [chain] contains only enabled, cleanup-capable, non-LOCAL entries with a credential. */
    data class Ready(val chain: ProviderChain) : SelectionVoiceCloudPlan()
    data class Unavailable(val reason: SelectionVoiceCloudUnavailableReason) : SelectionVoiceCloudPlan()
}

enum class SelectionVoiceRewriteFailureReason {
    CONSENT_REQUIRED,
    PROVIDER_FAILED,
    NO_USABLE_REPLY,
    BLOCKED_BY_GUARD,
    NO_CHANGE,
    CANCELLED,
}

sealed class SelectionVoiceRewriteResult {
    data class Proposal(
        val text: String,
        val warnings: Set<SelectionVoiceRewriteWarning> = emptySet(),
    ) : SelectionVoiceRewriteResult()

    data class Failure(
        val reason: SelectionVoiceRewriteFailureReason,
        val violation: SelectionVoiceRewriteViolation? = null,
        val redirectHttpCode: Int? = null,
    ) : SelectionVoiceRewriteResult()
}

/**
 * Cancellable handle for one in-flight cloud selection rewrite (#429).
 *
 * [cancel] both clears the callback reference (preventing any late delivery and releasing UI
 * references) and cancels the underlying [InFlightCall].
 */
class SelectionVoiceRewriteRequest(
    private val inFlightCall: InFlightCall,
    private val delivery: Executor,
    onResult: (SelectionVoiceRewriteResult) -> Unit,
) {
    private val callbackRef = AtomicReference<((SelectionVoiceRewriteResult) -> Unit)?>(onResult)
    private val cancelled = AtomicBoolean(false)

    fun isCancelled(): Boolean = cancelled.get() || inFlightCall.isCancelled

    fun cancel() {
        cancelled.set(true)
        callbackRef.set(null)
        inFlightCall.cancel()
    }

    internal fun complete(result: SelectionVoiceRewriteResult) {
        if (cancelled.get()) {
            callbackRef.set(null)
            return
        }
        delivery.execute {
            if (cancelled.get()) {
                callbackRef.set(null)
                return@execute
            }
            callbackRef.getAndSet(null)?.invoke(result)
        }
    }
}

/**
 * Availability planner and cloud rewrite runner for "Edit by voice" (#429).
 *
 * Reuses the existing [PostProcessor.processProviderChain] / [CleanupWaterfallExecutor] pipeline
 * over a cloud-only subset of the user's [ProviderChain] (never [ProviderKind.LOCAL]), with
 * dictation's verbatim fidelity guard disabled in favor of [SelectionVoiceRewriteGuard], and with
 * no benchmark/quality logging or History persistence.
 */
object SelectionVoiceCloudRewriter {

    fun hasCredential(context: Context, entry: ProviderChainEntry): Boolean =
        ProviderCredentialStore.isConfiguredOrLegacy(context, entry)

    internal fun resolveCredential(
        entry: ProviderChainEntry,
        credentialLookup: (ProviderKind) -> String,
        entryCredentialLookup: (String) -> String,
    ): String =
        if (entry.id.isNotBlank()) entryCredentialLookup(entry.id)
        else credentialLookup(entry.kind)

    fun plan(context: Context): SelectionVoiceCloudPlan = plan(
        chain = ProviderChainStore.load(context),
        cloudCleanupEnabled = CloudFeatureToggle.cleanupEnabled(context),
        hasCredential = { hasCredential(context, it) },
    )

    fun plan(
        chain: ProviderChain,
        cloudCleanupEnabled: Boolean,
        hasCredential: (ProviderChainEntry) -> Boolean,
    ): SelectionVoiceCloudPlan {
        val cloudCandidates = chain.capableEntriesFor(needsTranscription = false)
            .filter { it.kind != ProviderKind.LOCAL }
        if (cloudCandidates.isEmpty()) {
            return SelectionVoiceCloudPlan.Unavailable(SelectionVoiceCloudUnavailableReason.NO_CLOUD_PROVIDER)
        }
        if (!cloudCleanupEnabled) {
            return SelectionVoiceCloudPlan.Unavailable(SelectionVoiceCloudUnavailableReason.CLOUD_DISABLED)
        }
        val readyEntries = cloudCandidates.filter(hasCredential)
        if (readyEntries.isEmpty()) {
            return SelectionVoiceCloudPlan.Unavailable(SelectionVoiceCloudUnavailableReason.NO_KEY)
        }
        return SelectionVoiceCloudPlan.Ready(ProviderChain(readyEntries))
    }

    fun rewrite(
        context: Context,
        selection: String,
        instruction: String,
        chain: ProviderChain,
        consentGranted: () -> Boolean,
        executor: Executor,
        delivery: Executor,
        transport: CleanupHttpTransport = RealCleanupHttpTransport,
        onResult: (SelectionVoiceRewriteResult) -> Unit,
    ): SelectionVoiceRewriteRequest {
        val appContext = context.applicationContext
        return rewrite(
            selection = selection,
            instruction = instruction,
            chain = chain,
            consentGranted = consentGranted,
            credentialLookup = { kind -> ProviderCredentialStore.getLegacyByKind(appContext, kind) },
            entryCredentialLookup = { entryId -> ProviderCredentialStore.get(appContext, entryId) },
            temperatureCacheContext = appContext,
            transport = transport,
            executor = executor,
            delivery = delivery,
            onResult = onResult,
        )
    }

    fun rewrite(
        selection: String,
        instruction: String,
        chain: ProviderChain,
        consentGranted: () -> Boolean,
        credentialLookup: (ProviderKind) -> String,
        entryCredentialLookup: (String) -> String = { "" },
        temperatureCacheContext: Context? = null,
        transport: CleanupHttpTransport = RealCleanupHttpTransport,
        executor: Executor = Executor { it.run() },
        delivery: Executor = Executor { it.run() },
        onResult: (SelectionVoiceRewriteResult) -> Unit,
    ): SelectionVoiceRewriteRequest {
        val inFlightCall = InFlightCall(clearCancelOnBeginWork = false)
        val request = SelectionVoiceRewriteRequest(inFlightCall, delivery, onResult)
        if (!consentGranted()) {
            request.complete(
                SelectionVoiceRewriteResult.Failure(SelectionVoiceRewriteFailureReason.CONSENT_REQUIRED)
            )
            return request
        }
        val cloudOnlyEntries = chain.capableEntriesFor(needsTranscription = false)
            .filter { it.kind != ProviderKind.LOCAL }
        if (cloudOnlyEntries.isEmpty()) {
            request.complete(
                SelectionVoiceRewriteResult.Failure(SelectionVoiceRewriteFailureReason.PROVIDER_FAILED)
            )
            return request
        }

        executor.execute {
            if (request.isCancelled()) return@execute
            if (!consentGranted()) {
                request.complete(
                    SelectionVoiceRewriteResult.Failure(SelectionVoiceRewriteFailureReason.CONSENT_REQUIRED)
                )
                return@execute
            }
            val resolvedById = mutableMapOf<String, String>()
            val resolvedByKindForBlankId = mutableMapOf<ProviderKind, String>()
            val executableEntries = cloudOnlyEntries.filter { entry ->
                val key = resolveCredential(entry, credentialLookup, entryCredentialLookup)
                if (key.isBlank()) {
                    false
                } else {
                    if (entry.id.isNotBlank()) {
                        resolvedById[entry.id] = key
                    } else {
                        resolvedByKindForBlankId[entry.kind] = key
                    }
                    true
                }
            }
            if (executableEntries.isEmpty()) {
                if (!request.isCancelled()) {
                    request.complete(
                        SelectionVoiceRewriteResult.Failure(SelectionVoiceRewriteFailureReason.PROVIDER_FAILED)
                    )
                }
                return@execute
            }
            val cloudOnlyChain = ProviderChain(executableEntries)
            val userMessage = SelectionVoiceRewritePrompt.buildUserMessage(selection, instruction)
            try {
                PostProcessor.processProviderChain(
                    text = userMessage,
                    prompt = SelectionVoiceRewritePrompt.SYSTEM_PROMPT,
                    chain = cloudOnlyChain,
                    cursor = CleanupWaterfallCursor(),
                    cancelHolder = inFlightCall,
                    credentialLookup = { kind -> resolvedByKindForBlankId[kind] ?: "" },
                    entryCredentialLookup = { entryId -> resolvedById[entryId] ?: "" },
                    temperatureCacheContext = temperatureCacheContext,
                    transport = transport,
                    fidelityGuard = false,
                    styleIntent = null,
                ) { ppResult ->
                    if (request.isCancelled()) return@processProviderChain
                    request.complete(interpretResult(selection, instruction, ppResult))
                }
            } catch (t: Throwable) {
                // Class name only: never log exception messages, selection, instruction, or output.
                runCatching {
                    android.util.Log.w(
                        "SelectionVoiceCloudRewriter",
                        "Cloud rewrite threw ${t::class.java.simpleName}",
                    )
                }
                if (!request.isCancelled()) {
                    request.complete(
                        SelectionVoiceRewriteResult.Failure(SelectionVoiceRewriteFailureReason.PROVIDER_FAILED)
                    )
                }
            }
        }
        return request
    }

    internal fun interpretResult(
        selection: String,
        instruction: String,
        result: PostProcessor.Result,
    ): SelectionVoiceRewriteResult {
        val rawOutput = result.text
        if (result.error != null || rawOutput.isNullOrBlank()) {
            return SelectionVoiceRewriteResult.Failure(
                SelectionVoiceRewriteFailureReason.PROVIDER_FAILED,
                redirectHttpCode = NetworkClients.redirectCodeIn(result.error),
            )
        }
        val parsed = SelectionVoiceRewritePrompt.parseResponse(rawOutput)
            ?: return SelectionVoiceRewriteResult.Failure(SelectionVoiceRewriteFailureReason.NO_USABLE_REPLY)

        return when (val verdict = SelectionVoiceRewriteGuard.check(selection, instruction, parsed)) {
            is SelectionVoiceRewriteVerdict.Ok ->
                SelectionVoiceRewriteResult.Proposal(parsed, verdict.warnings)
            is SelectionVoiceRewriteVerdict.Rejected -> when (verdict.violation) {
                SelectionVoiceRewriteViolation.UNCHANGED ->
                    SelectionVoiceRewriteResult.Failure(SelectionVoiceRewriteFailureReason.NO_CHANGE)
                SelectionVoiceRewriteViolation.EMPTY ->
                    SelectionVoiceRewriteResult.Failure(SelectionVoiceRewriteFailureReason.NO_USABLE_REPLY)
                else ->
                    SelectionVoiceRewriteResult.Failure(
                        SelectionVoiceRewriteFailureReason.BLOCKED_BY_GUARD,
                        verdict.violation,
                    )
            }
        }
    }
}
