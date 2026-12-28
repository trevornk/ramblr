package com.trevornk.ramblr

import okhttp3.OkHttpClient
import java.util.concurrent.TimeUnit

/**
 * Shared OkHttp client for transcription + cleanup calls. OkHttp's defaults (10s connect/read/
 * write, no call timeout) kill multi-minute recordings after the audio has already been
 * uploaded. Timeouts here are sized for that worst case instead. See #14.
 */
object NetworkClients {
    const val CONNECT_TIMEOUT_SECONDS = 10L
    const val READ_TIMEOUT_SECONDS = 120L
    const val WRITE_TIMEOUT_SECONDS = 120L
    const val CALL_TIMEOUT_SECONDS = 180L

    val shared: OkHttpClient by lazy {
        OkHttpClient.Builder()
            // Race routes so a blackholed IPv6 address cannot delay IPv4 (#363).
            .fastFallback(true)
            .connectTimeout(CONNECT_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .readTimeout(READ_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .writeTimeout(WRITE_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .callTimeout(CALL_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .build()
    }

    /**
     * [shared], but refusing to follow redirects -- for calls that carry a credential header or an
     * audio body to a host validated up front.
     *
     * OkHttp follows redirects by default and only strips `Authorization` on a host change; a
     * custom credential header like `x-goog-api-key` is carried across hosts untouched. Validating
     * a URL's origin before the call is therefore not sufficient on its own: a 3xx from the
     * validated host can still redirect the request, its credential header, and its body to an
     * arbitrary third-party host. Callers using this client see the 3xx as a plain unsuccessful
     * response and fail the operation instead.
     */
    val noRedirects: OkHttpClient by lazy {
        shared.newBuilder() // Inherits fastFallback=true (#363).
            .followRedirects(false)
            .followSslRedirects(false)
            .build()
    }

    internal const val ALL_CLEANUP_STEPS_FAILED_PREFIX = "All cleanup steps failed: "
    private val REDIRECT_CODE_REGEX = Regex(
        "Redirect \\(HTTP (3\\d{2})\\): enter the final URL in Settings > Cloud providers\\. Ramblr does not follow redirects\\."
    )

    fun isRedirect(code: Int): Boolean = code in 300..399

    /**
     * Fixed user-facing error for 3xx responses on credential-bearing calls that use [noRedirects].
     * Action first so it survives two-line toasts. Includes only the HTTP status code -- never
     * echoes `Location` or the response body.
     */
    fun redirectMessage(code: Int): String =
        "Redirect (HTTP $code): enter the final URL in Settings > Cloud providers. Ramblr does not follow redirects."

    /**
     * Extracts the 3xx status code only when [message] is an exact [redirectMessage] (optionally
     * preceded by [ALL_CLEANUP_STEPS_FAILED_PREFIX]). Never matches embedded provider text such as
     * `"All cleanup steps failed: HTTP 502: ..."` or `"All cleanup steps failed: Provider error: ..."`.
     */
    fun redirectCodeIn(message: String?): Int? {
        val candidate = message?.trim()?.removePrefix(ALL_CLEANUP_STEPS_FAILED_PREFIX) ?: return null
        val match = REDIRECT_CODE_REGEX.matchEntire(candidate) ?: return null
        return match.groupValues[1].toIntOrNull()?.takeIf(::isRedirect)
    }
}
