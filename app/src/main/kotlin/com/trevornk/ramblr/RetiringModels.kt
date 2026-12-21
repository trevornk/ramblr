package com.trevornk.ramblr

import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.time.LocalDate

/**
 * #459: OpenRouter shuts down `openai/whisper-1` on 2027-02-26, and no verified OpenRouter
 * replacement exists yet to auto-migrate onto. Surface a clear notice in Settings and a
 * [FailureReason.MODEL_RETIRED] error on post-shutdown failures instead of failing silently.
 */
object RetiringModels {
    private const val OPENROUTER_HOST = "openrouter.ai"
    private const val OPENROUTER_WHISPER_1 = "openai/whisper-1"
    private val RETIRED_HTTP_CODES = setOf(400, 404, 410)

    val SHUTDOWN_DATE: LocalDate = LocalDate.of(2027, 2, 26)

    fun isShutDown(now: LocalDate): Boolean = !now.isBefore(SHUTDOWN_DATE)

    fun isRetiring(entry: ProviderChainEntry): Boolean {
        if (entry.kind != ProviderKind.OPENAI) return false
        val isOpenRouter = entry.presetId == ProviderPresets.OPENROUTER.id ||
            isOpenRouterHost(entry.baseUrlOverride)
        if (!isOpenRouter) return false
        return entry.transcriptionModel == OPENROUTER_WHISPER_1
    }

    fun isRetiringModel(model: String, baseUrl: String): Boolean =
        model == OPENROUTER_WHISPER_1 && isOpenRouterHost(baseUrl)

    fun noticeFor(entry: ProviderChainEntry, now: LocalDate): String? {
        if (!isRetiring(entry)) return null
        return if (isShutDown(now)) {
            "OpenRouter has retired openai/whisper-1. Edit this entry and pick another transcription model."
        } else {
            "OpenRouter is retiring openai/whisper-1 on Feb 26, 2027. Edit this entry and pick another transcription model before then."
        }
    }

    fun retiredFailure(model: String, baseUrl: String, httpCode: Int, now: LocalDate): Boolean =
        isRetiringModel(model, baseUrl) && isShutDown(now) && httpCode in RETIRED_HTTP_CODES

    private fun isOpenRouterHost(baseUrl: String?): Boolean {
        if (baseUrl.isNullOrBlank()) return false
        val host = baseUrl.trim().toHttpUrlOrNull()?.host ?: return false
        return host.equals(OPENROUTER_HOST, ignoreCase = true)
    }
}
