package com.trevornk.ramblr

import java.time.LocalDate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** #459: OpenRouter `openai/whisper-1` shutdown detection, Settings notice, and runtime failure guard. */
class RetiringModelsTest {

    private val beforeShutdown = LocalDate.of(2027, 2, 25)
    private val onShutdown = LocalDate.of(2027, 2, 26)
    private val afterShutdown = LocalDate.of(2027, 3, 1)

    @Test fun `shutdown date and isShutDown boundary`() {
        assertEquals(LocalDate.of(2027, 2, 26), RetiringModels.SHUTDOWN_DATE)
        assertFalse(RetiringModels.isShutDown(beforeShutdown))
        assertTrue(RetiringModels.isShutDown(onShutdown))
        assertTrue(RetiringModels.isShutDown(afterShutdown))
    }

    @Test fun `detects OpenRouter preset entry with openai whisper-1 in transcriptionModel only`() {
        val inModel = ProviderChainEntry(
            kind = ProviderKind.OPENAI,
            model = "openai/whisper-1",
            presetId = ProviderPresets.OPENROUTER.id,
        )
        val inTranscription = ProviderChainEntry(
            kind = ProviderKind.OPENAI,
            model = "openai/gpt-oss-120b",
            baseUrlOverride = ProviderPresets.OPENROUTER.baseUrl,
            presetId = ProviderPresets.OPENROUTER.id,
            transcriptionModel = "openai/whisper-1",
        )
        // #459: `model` is the cleanup slot; only the transcription slot is affected.
        assertFalse(RetiringModels.isRetiring(inModel))
        assertTrue(RetiringModels.isRetiring(inTranscription))
    }

    @Test fun `detects host-based OpenRouter entry without presetId`() {
        val hostInTranscription = ProviderChainEntry(
            kind = ProviderKind.OPENAI,
            model = "openai/gpt-oss-120b",
            baseUrlOverride = "https://openrouter.ai/api/v1",
            transcriptionModel = "openai/whisper-1",
        )
        val upperHostInModel = ProviderChainEntry(
            kind = ProviderKind.OPENAI,
            model = "openai/gpt-oss-120b",
            baseUrlOverride = "https://OPENROUTER.AI/api/v1/",
            transcriptionModel = "openai/whisper-1",
        )
        assertTrue(RetiringModels.isRetiring(hostInTranscription))
        assertTrue(RetiringModels.isRetiring(upperHostInModel))
    }

    @Test fun `direct OpenAI whisper-1 and other endpoints are not flagged`() {
        val directWhisperModel = ProviderChainEntry(ProviderKind.OPENAI, "whisper-1")
        val directWhisperTranscription = ProviderChainEntry(
            kind = ProviderKind.OPENAI,
            model = "gpt-5.6-luna",
            transcriptionModel = "whisper-1",
        )
        val directPrefixed = ProviderChainEntry(
            kind = ProviderKind.OPENAI,
            model = "gpt-5.6-luna",
            baseUrlOverride = PostProcessor.DEFAULT_BASE_URL,
            transcriptionModel = "openai/whisper-1",
        )
        val lookalikeHost = ProviderChainEntry(
            kind = ProviderKind.OPENAI,
            model = "gpt-5.6-luna",
            baseUrlOverride = "https://openrouter.ai.example.com/api/v1",
            transcriptionModel = "openai/whisper-1",
        )
        val nonOpenAiKind = ProviderChainEntry(
            kind = ProviderKind.GEMINI,
            model = "openai/whisper-1",
            baseUrlOverride = ProviderPresets.OPENROUTER.baseUrl,
            transcriptionModel = "openai/whisper-1",
        )
        assertFalse(RetiringModels.isRetiring(directWhisperModel))
        assertFalse(RetiringModels.isRetiring(directWhisperTranscription))
        assertFalse(RetiringModels.isRetiring(directPrefixed))
        assertFalse(RetiringModels.isRetiring(lookalikeHost))
        assertFalse(RetiringModels.isRetiring(nonOpenAiKind))
    }

    @Test fun `other models on OpenRouter are not flagged`() {
        val gptTranscribe = ProviderChainEntry(
            kind = ProviderKind.OPENAI,
            model = "openai/gpt-oss-120b",
            baseUrlOverride = ProviderPresets.OPENROUTER.baseUrl,
            presetId = ProviderPresets.OPENROUTER.id,
            transcriptionModel = "openai/gpt-transcribe",
        )
        val bareWhisper = ProviderChainEntry(
            kind = ProviderKind.OPENAI,
            model = "openai/gpt-oss-120b",
            baseUrlOverride = ProviderPresets.OPENROUTER.baseUrl,
            presetId = ProviderPresets.OPENROUTER.id,
            transcriptionModel = "whisper-1",
        )
        assertFalse(RetiringModels.isRetiring(gptTranscribe))
        assertFalse(RetiringModels.isRetiring(bareWhisper))
    }

    @Test fun `isRetiringModel matches openrouter ai with openai whisper-1 only`() {
        assertTrue(RetiringModels.isRetiringModel("openai/whisper-1", ProviderPresets.OPENROUTER.baseUrl))
        assertTrue(RetiringModels.isRetiringModel("openai/whisper-1", "https://OPENROUTER.AI/api/v1"))
        assertFalse(RetiringModels.isRetiringModel("whisper-1", ProviderPresets.OPENROUTER.baseUrl))
        assertFalse(RetiringModels.isRetiringModel("openai/gpt-transcribe", ProviderPresets.OPENROUTER.baseUrl))
        assertFalse(RetiringModels.isRetiringModel("openai/whisper-1", PostProcessor.DEFAULT_BASE_URL))
        assertFalse(RetiringModels.isRetiringModel("openai/whisper-1", "https://notopenrouter.ai/api/v1"))
        assertFalse(RetiringModels.isRetiringModel("openai/whisper-1", "not a url"))
    }

    @Test fun `noticeFor returns pre-shutdown and post-shutdown wording, and null for non-retiring`() {
        val retiring = ProviderChainEntry(
            kind = ProviderKind.OPENAI,
            model = "openai/gpt-oss-120b",
            baseUrlOverride = ProviderPresets.OPENROUTER.baseUrl,
            presetId = ProviderPresets.OPENROUTER.id,
            transcriptionModel = "openai/whisper-1",
        )
        val safe = retiring.copy(transcriptionModel = "openai/gpt-transcribe")

        assertNull(RetiringModels.noticeFor(safe, beforeShutdown))
        assertNull(RetiringModels.noticeFor(safe, onShutdown))

        assertEquals(
            "OpenRouter is retiring openai/whisper-1 on Feb 26, 2027. Edit this entry and pick another transcription model before then.",
            RetiringModels.noticeFor(retiring, beforeShutdown),
        )
        assertEquals(
            "OpenRouter has retired openai/whisper-1. Edit this entry and pick another transcription model.",
            RetiringModels.noticeFor(retiring, onShutdown),
        )
        assertEquals(
            "OpenRouter has retired openai/whisper-1. Edit this entry and pick another transcription model.",
            RetiringModels.noticeFor(retiring, afterShutdown),
        )
    }

    @Test fun `retiredFailure is true only on or after shutdown for 400, 404, 410 on OpenRouter openai whisper-1`() {
        val openRouter = ProviderPresets.OPENROUTER.baseUrl
        for (code in listOf(400, 404, 410)) {
            assertTrue("code=$code on shutdown", RetiringModels.retiredFailure("openai/whisper-1", openRouter, code, onShutdown))
            assertTrue("code=$code after shutdown", RetiringModels.retiredFailure("openai/whisper-1", openRouter, code, afterShutdown))
            assertFalse("code=$code before shutdown", RetiringModels.retiredFailure("openai/whisper-1", openRouter, code, beforeShutdown))
            assertFalse("other model code=$code", RetiringModels.retiredFailure("openai/gpt-transcribe", openRouter, code, onShutdown))
            assertFalse("direct OpenAI code=$code", RetiringModels.retiredFailure("whisper-1", PostProcessor.DEFAULT_BASE_URL, code, onShutdown))
            assertFalse("other host code=$code", RetiringModels.retiredFailure("openai/whisper-1", PostProcessor.DEFAULT_BASE_URL, code, onShutdown))
        }
        for (code in listOf(200, 401, 403, 429, 500, 502, 503)) {
            assertFalse("code=$code on shutdown", RetiringModels.retiredFailure("openai/whisper-1", openRouter, code, onShutdown))
        }
    }
}
