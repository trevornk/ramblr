package com.trevornk.ramblr

import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.Response
import okio.BufferedSink
import okio.ByteString.Companion.encodeUtf8
import java.io.IOException
import java.net.Proxy
import java.util.concurrent.TimeUnit.MILLISECONDS
import java.util.concurrent.atomic.AtomicBoolean

/** Dedicated transport for one confirmed history action. Provider error bodies stop here. */
internal class HistoryReprocessTransport(
    private val endpoint: HttpUrl?,
    private val kind: ProviderKind,
    private val authorized: () -> Boolean,
    private val calls: (CleanupStepTimeouts, () -> Boolean) -> Call.Factory = ::historyReprocessClient,
) : CleanupHttpTransport {
    private val used = AtomicBoolean(false)
    @Volatile var failure: String? = null
        private set

    override fun send(
        url: String,
        headers: Map<String, String>,
        jsonBody: String,
        timeouts: CleanupStepTimeouts,
        cancelHolder: InFlightCall,
        callback: (CleanupHttpOutcome) -> Unit,
    ) {
        val allowed = { !cancelHolder.isCancelled && authorized() }
        if (!used.compareAndSet(false, true) || endpoint == null || url.toHttpUrlOrNull() != endpoint) {
            callback(CleanupHttpOutcome.ConnectionFailure("Unapproved history request"))
            return
        }
        if (!allowed()) {
            callback(CleanupHttpOutcome.Cancelled)
            return
        }
        val written = AtomicBoolean(false)
        val payload = jsonBody.encodeUtf8()
        val body = object : RequestBody() {
            override fun contentType() = "application/json".toMediaType()
            override fun contentLength() = payload.size.toLong()
            override fun isOneShot() = true

            override fun writeTo(sink: BufferedSink) {
                if (!written.compareAndSet(false, true) || !allowed()) throw IOException("History send closed")
                sink.write(payload)
            }
        }
        val request = Request.Builder().url(endpoint).post(body).apply {
            headers.forEach { (name, value) -> header(name, value) }
        }.build()
        val call = calls(timeouts, allowed).newCall(request)
        cancelHolder.set(call)
        // The session token remains closed even if the shared executor reset the holder.
        if (!allowed()) {
            call.cancel()
            cancelHolder.clear(call)
            callback(CleanupHttpOutcome.Cancelled)
            return
        }
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                cancelHolder.clear(call)
                if (call.isCanceled() || !allowed()) callback(CleanupHttpOutcome.Cancelled)
                else callback(CleanupHttpOutcome.ConnectionFailure("Could not reach the selected provider"))
            }

            override fun onResponse(call: Call, response: Response) {
                val outcome = response.use {
                    when {
                        !allowed() -> CleanupHttpOutcome.Cancelled
                        !response.isSuccessful -> {
                            failure = if (NetworkClients.isRedirect(response.code)) {
                                NetworkClients.redirectMessage(response.code)
                            } else {
                                "Provider returned HTTP ${response.code}."
                            }
                            // Generic body also prevents the executor's temperature-rejection retry.
                            CleanupHttpOutcome.HttpError(response.code, "{}")
                        }
                        else -> HttpBodyReader.read(response).fold(
                            onSuccess = { payload ->
                                if (hasUsableText(payload)) CleanupHttpOutcome.Ok(payload)
                                else CleanupHttpOutcome.ConnectionFailure("Provider returned no usable text")
                            },
                            onFailure = { CleanupHttpOutcome.ConnectionFailure("Could not read provider response") },
                        )
                    }
                }
                cancelHolder.clear(call)
                callback(outcome)
            }
        })
    }

    private fun hasUsableText(payload: String): Boolean {
        val parsed = when (kind) {
            ProviderKind.GEMINI -> GeminiCleanupProvider.parseResponse(payload)
            ProviderKind.ANTHROPIC -> AnthropicCleanupProvider.parseResponse(payload)
            else -> PostProcessor.parseResponse(payload)
        }
        return !parsed.text.isNullOrBlank()
    }
}

internal fun historyReprocessClient(timeouts: CleanupStepTimeouts, authorized: () -> Boolean): OkHttpClient {
    val exchanged = AtomicBoolean(false)
    return OkHttpClient.Builder()
        .followRedirects(false)
        .followSslRedirects(false)
        .retryOnConnectionFailure(false)
        .fastFallback(false)
        .proxy(Proxy.NO_PROXY)
        .connectTimeout(timeouts.connectMs, MILLISECONDS)
        .readTimeout(timeouts.readMs, MILLISECONDS)
        .callTimeout(timeouts.callMs ?: timeouts.connectMs + timeouts.readMs, MILLISECONDS)
        .addNetworkInterceptor { chain ->
            if (!exchanged.compareAndSet(false, true) || !authorized()) throw IOException("History send closed")
            chain.proceed(chain.request())
        }
        .build()
}
