package com.trevornk.ramblr

import org.json.JSONObject
import java.io.IOException
import java.io.InterruptedIOException
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.SocketTimeoutException
import java.net.UnknownHostException

/**
 * #414: why a finished dictation ended without a transcript, as a closed set the UI may show.
 * Deliberately NOT derived from provider text at display time: [label] is a fixed string, so a
 * provider error body (which can echo input) can never reach a toast, the floating icon, a
 * notification or the persisted job. Persisted by name on [AudioJob]; unknown names read as null.
 */
enum class FailureReason(val label: String) {
    OFFLINE("No connection"),
    QUOTA_EXHAUSTED("Out of API credits — add credit, then retry"),
    RATE_LIMITED("Rate limited — try again shortly"),
    AUTH("API key rejected — check Settings"),
    TIMEOUT("Timed out"),
    NO_PROVIDER("No API key set — add one in Settings"),
    SERVER_ERROR("Provider error — try again"),
    MODEL_RETIRED("Model retired — pick another in Settings"),
    REDIRECT("Server redirected — update URL in Settings"),
    UNKNOWN("Transcription failed");

    /** Lower-case-first form for sentence slots such as "Failed · %s". */
    val inlineLabel: String get() = label.replaceFirstChar { it.lowercase() }
}

/**
 * Maps an HTTP status + response body, or a transport exception, to a [FailureReason]. Reads only
 * `error.code` / `error.type` / `error.status` (identifiers) and, for Gemini's ambiguous 429, a
 * keyword test on the message; nothing from the body is retained or returned.
 */
object FailureReasons {
    private val QUOTA_IDS = setOf(
        "insufficient_quota", "billing_not_active", "billing_hard_limit_reached", "quota_exceeded",
    )

    fun fromHttp(httpCode: Int, body: String?): FailureReason {
        if (NetworkClients.isRedirect(httpCode)) return FailureReason.REDIRECT
        val err = runCatching { JSONObject(body.orEmpty()).optJSONObject("error") }.getOrNull()
        val ids = listOf("code", "type", "status").mapNotNull { key ->
            err?.opt(key)?.toString()?.lowercase()
        }
        val message = err?.optString("message").orEmpty().lowercase()
        return when {
            ids.any { it in QUOTA_IDS } -> FailureReason.QUOTA_EXHAUSTED
            // Gemini reports both per-minute limits and spent quota as 429 RESOURCE_EXHAUSTED.
            httpCode == 429 && "exceeded your current quota" in message &&
                ("billing" in message || "plan" in message) -> FailureReason.QUOTA_EXHAUSTED
            httpCode == 429 -> FailureReason.RATE_LIMITED
            httpCode == 401 || httpCode == 403 -> FailureReason.AUTH
            httpCode in 500..599 -> FailureReason.SERVER_ERROR
            else -> FailureReason.UNKNOWN
        }
    }

    fun fromException(e: Throwable?): FailureReason = when (e) {
        null -> FailureReason.UNKNOWN
        is UnknownHostException, is ConnectException, is NoRouteToHostException -> FailureReason.OFFLINE
        is SocketTimeoutException -> FailureReason.TIMEOUT
        is InterruptedIOException ->
            if (e.message?.contains("timeout", ignoreCase = true) == true) FailureReason.TIMEOUT else FailureReason.UNKNOWN
        is IOException -> FailureReason.UNKNOWN
        else -> FailureReason.UNKNOWN
    }
}

/** What the host is told once, when a finished dictation has exhausted every candidate. */
data class DictationFailure(val reason: FailureReason, val saved: Boolean)
