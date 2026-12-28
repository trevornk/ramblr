package com.trevornk.ramblr

import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okio.ByteString
import okio.ByteString.Companion.encodeUtf8

internal sealed class HistoryReprocessAction {
    abstract val label: String
    abstract val intent: CleanupStyleIntent
    abstract val prompt: String
    val fidelityGuard get() = intent != CleanupStyleIntent.TRANSLATION && PostProcessor.preservesWording(prompt)

    data class Cleanup(val persona: CleanupPersona) : HistoryReprocessAction() {
        override val label get() = persona.title
        override val intent get() = PostProcessor.styleIntent(persona.key, persona.prompt)
        override val prompt get() = PostProcessor.withKeepLanguage(
            PostProcessor.interpolateVocabulary(persona.prompt, emptyList()),
        )
    }

    data class Translate(val language: TranslationLanguage) : HistoryReprocessAction() {
        override val label get() = "Translate to ${language.englishName}"
        override val intent get() = CleanupStyleIntent.TRANSLATION
        override val prompt get() = KeyboardTranslationRouting.prompt(false, "", emptyList(), language.englishName)
    }
}

internal enum class HistoryReprocessBlock(val message: String) {
    RETENTION_OFF("Reprocessing is unavailable while Save dictation history is off."),
    PRIVATE("Unavailable in Private mode."),
    SOURCE_REMOVED("This entry is no longer available in history."),
    RAW_MISSING("No saved raw transcript is available for reprocessing."),
    CLOUD_OFF("Cloud cleanup is off."),
    CONSENT_MISSING("Off-device consent is required in Settings."),
    LOCAL_UNAVAILABLE("No installed on-device cleanup model is available."),
    LOCAL_INCOMPATIBLE("The installed on-device model does not support this style."),
    NO_ROUTE("No eligible provider is configured for this action."),
    ROUTE_CHANGED("The selected action or provider changed. Choose again."),
}

internal data class HistoryLocalModel(val path: String, val label: String, val prompt: String)

internal data class HistoryReprocessRoute(
    val action: HistoryReprocessAction,
    val entry: ProviderChainEntry,
    val endpoint: HttpUrl? = null,
    val localModel: HistoryLocalModel? = null,
    val credentialDigest: ByteString? = null,
) {
    val chain get() = ProviderChain(listOf(entry))
    val stepGroup get() = ProviderChainRuntime.cleanupWaterfallFor(chain).steps.single().group

    val label: String
        get() {
            localModel?.let {
                val profile = LocalCleanupProvider.processingProfileFor(action.intent, it.prompt)
                val label = when (profile) {
                    CleanupProcessingProfile.LOCAL_GENERIC_SIMPLE -> "Light cleanup"
                    CleanupProcessingProfile.LOCAL_TUNED_NATURAL -> "Tuned Natural cleanup"
                    else -> error("Incompatible history route")
                }
                return "On-device · ${it.label} · $label"
            }
            val provider = ProviderPresets.displayLabel(entry, CleanupDestination::label)
            val model = entry.model.ifBlank {
                if (entry.kind == ProviderKind.GEMINI) GeminiCleanupProvider.DEFAULT_MODEL else PostProcessor.DEFAULT_MODEL
            }
            return "Cloud · $provider · $model · ${checkNotNull(endpoint).host}"
        }

    val destination: String
        get() = checkNotNull(endpoint).let { "${it.scheme}://${it.hostForDisplay()}${it.portForDisplay()}" }
}

private fun HttpUrl.hostForDisplay() = if (':' in host) "[$host]" else host

private fun HttpUrl.portForDisplay() =
    if (port == HttpUrl.defaultPort(scheme)) "" else ":$port"

internal data class HistoryReprocessOptions(
    val routes: List<HistoryReprocessRoute> = emptyList(),
    val block: HistoryReprocessBlock? = null,
)

/** Uses the executor's actual URL rules. Only OpenAI-compatible entries honor a base override. */
internal fun historyReprocessEndpoint(
    entry: ProviderChainEntry,
    omniRouteBaseUrl: String = OmniRoute.BASE_URL,
): HttpUrl? {
    val endpoint = when (entry.kind) {
        ProviderKind.OPENAI -> {
            val base = entry.baseUrlOverride ?: PostProcessor.DEFAULT_BASE_URL
            val parsed = PostProcessor.normalizeBaseUrl(base)?.toHttpUrlOrNull() ?: return null
            if (parsed.username.isNotEmpty() || parsed.password.isNotEmpty() ||
                parsed.query != null || parsed.fragment != null
            ) return null
            PostProcessor.endpointUrl(base)
        }
        ProviderKind.GEMINI -> GeminiCleanupProvider.endpointUrl(entry.model)
        ProviderKind.ANTHROPIC -> if (entry.model.isBlank()) return null else AnthropicCleanupProvider.ENDPOINT_URL
        ProviderKind.OMNIROUTE -> {
            val base = PostProcessor.normalizeBaseUrl(omniRouteBaseUrl) ?: return null
            PostProcessor.endpointUrl(base)
        }
        ProviderKind.LOCAL -> return null
    }
    return endpoint.toHttpUrlOrNull()?.takeIf { it.fragment == null && it.query == null }
}

internal class HistoryReprocessEnvironment(
    val savedAccessDenial: () -> HistoryReprocessBlock?,
    private val retentionEnabled: () -> Boolean,
    private val contains: (DictationHistoryEntry) -> Boolean,
    private val entries: () -> List<ProviderChainEntry>,
    private val cloudEnabled: () -> Boolean,
    private val consentMissing: () -> Boolean,
    val credential: (ProviderChainEntry) -> String,
    private val localModel: () -> HistoryLocalModel?,
    private val actionCurrent: (HistoryReprocessAction) -> Boolean,
) {
    fun sourceDenial(source: DictationHistoryEntry): HistoryReprocessBlock? =
        savedAccessDenial() ?: missingSource(source)

    fun processingDenial(): HistoryReprocessBlock? =
        savedAccessDenial() ?: if (retentionEnabled()) null else HistoryReprocessBlock.RETENTION_OFF

    private fun missingSource(source: DictationHistoryEntry): HistoryReprocessBlock? =
        if (contains(source)) null else HistoryReprocessBlock.SOURCE_REMOVED

    private fun actionDenial(source: DictationHistoryEntry, action: HistoryReprocessAction): HistoryReprocessBlock? =
        processingDenial() ?: missingSource(source) ?: when {
            source.rawText.isBlank() -> HistoryReprocessBlock.RAW_MISSING
            !actionCurrent(action) || action.intent == CleanupStyleIntent.VERBATIM -> HistoryReprocessBlock.ROUTE_CHANGED
            else -> null
        }

    private fun cloudDenial(): HistoryReprocessBlock? = when {
        !cloudEnabled() -> HistoryReprocessBlock.CLOUD_OFF
        consentMissing() -> HistoryReprocessBlock.CONSENT_MISSING
        else -> null
    }

    fun options(source: DictationHistoryEntry, action: HistoryReprocessAction): HistoryReprocessOptions {
        actionDenial(source, action)?.let { return HistoryReprocessOptions(block = it) }
        val cloudBlock = cloudDenial()
        var localBlock: HistoryReprocessBlock? = null
        val routes = entries().mapNotNull { entry ->
            if (entry.kind == ProviderKind.LOCAL) {
                if (action is HistoryReprocessAction.Translate) return@mapNotNull null
                val model = localModel()
                localBlock = when {
                    model == null -> HistoryReprocessBlock.LOCAL_UNAVAILABLE
                    !LocalCleanupProvider.supportsStyleIntent(action.intent, model.prompt) -> HistoryReprocessBlock.LOCAL_INCOMPATIBLE
                    else -> null
                }
                model?.takeIf { localBlock == null }?.let { HistoryReprocessRoute(action, entry, localModel = it) }
            } else if (cloudBlock == null) {
                cloudRoute(entry, action)
            } else {
                null
            }
        }
        return if (routes.isNotEmpty()) HistoryReprocessOptions(routes)
        else HistoryReprocessOptions(block = localBlock ?: cloudBlock ?: HistoryReprocessBlock.NO_ROUTE)
    }

    private fun cloudRoute(entry: ProviderChainEntry, action: HistoryReprocessAction): HistoryReprocessRoute? {
        val endpoint = historyReprocessEndpoint(entry) ?: return null
        val key = credential(entry).takeIf { it.isNotBlank() } ?: return null
        return HistoryReprocessRoute(action, entry, endpoint, credentialDigest = historyCredentialDigest(key))
    }

    fun routeDenial(source: DictationHistoryEntry, route: HistoryReprocessRoute): HistoryReprocessBlock? {
        actionDenial(source, route.action)?.let { return it }
        if (route.endpoint != null) cloudDenial()?.let { return it }
        if (route.entry !in entries()) return HistoryReprocessBlock.ROUTE_CHANGED
        val sameRoute = if (route.endpoint != null) cloudRoute(route.entry, route.action) == route
        else localModel() == route.localModel
        return if (sameRoute) null else HistoryReprocessBlock.ROUTE_CHANGED
    }
}

internal fun historyCredentialDigest(key: String) = key.encodeUtf8().sha256()

/** UI-thread-owned session. Worker gates use the attempt identity and its separate sticky token. */
internal class HistoryReprocessSession(
    val source: DictationHistoryEntry,
    private val environment: HistoryReprocessEnvironment,
) {
    class Attempt(val route: HistoryReprocessRoute) {
        val holder = InFlightCall()
        @Volatile var confirmed = false
            private set

        fun confirm() { confirmed = true }
    }

    @Volatile var active: Attempt? = null
        private set

    fun begin(route: HistoryReprocessRoute): Attempt? {
        if (active != null) return null
        return Attempt(route).also { active = it }
    }

    fun invalidReason(attempt: Attempt) = environment.routeDenial(source, attempt.route)

    fun confirm(attempt: Attempt): Boolean {
        if (active !== attempt || attempt.confirmed || invalidReason(attempt) != null) return false
        attempt.confirm()
        return true
    }

    fun isAuthorized(attempt: Attempt): Boolean =
        active === attempt && attempt.confirmed && invalidReason(attempt) == null && active === attempt

    fun cancel() {
        val attempt = active ?: return
        active = null
        attempt.holder.cancel()
    }

    fun finish(attempt: Attempt): Boolean {
        if (active !== attempt) return false
        active = null
        return true
    }
}
