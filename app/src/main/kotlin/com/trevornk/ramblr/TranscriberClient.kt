package com.trevornk.ramblr

import okhttp3.*
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.asRequestBody
import okio.BufferedSink
import okio.source
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.time.LocalDate
import java.time.ZoneId

object TranscriberClient {
    data class Result(val text: String?, val error: String?, val reason: FailureReason? = null)

    private val client = NetworkClients.shared

    // whisper-1 -> gpt-4o-transcribe: real 20-clip benchmark (2026-07-10) showed lower WER
    // (2.86% vs 4.29%) and ~42% faster avg latency (0.81s vs 1.40s) on identical short
    // push-to-talk-style audio, with zero dropped/wrong words on either model including a
    // one-word clip -- the earlier "drops short words" concern did not reproduce.
    // gpt-4o-transcribe -> gpt-transcribe (2026-07-31): OpenAI's successor model on the same
    // /v1/audio/transcriptions endpoint. Not benchmarked with Ramblr's own clip protocol yet;
    // adopted on OpenAI's Real World Audio numbers (8.98% vs 15.21% WER over Whisper) plus
    // Artificial Analysis AA-WER (3.31% vs ~4.0% for gpt-4o-transcribe), at a 25% LOWER price
    // ($0.0045/min vs $0.006/min). `prompt` (used for #114 vocabulary biasing) remains
    // supported; the new model returns plain JSON `text`, which parseResponse already reads.
    const val DEFAULT_MODEL = "gpt-transcribe"

    /** The `/audio/transcriptions` endpoint for [baseUrl], normalized the same way the cleanup path
     *  normalizes its base URL (M5). A blank/malformed base falls back to OpenAI's default. */
    fun transcriptionEndpoint(baseUrl: String): String =
        (PostProcessor.normalizeBaseUrl(baseUrl) ?: PostProcessor.DEFAULT_BASE_URL) + "/audio/transcriptions"

    /**
     * Parses `/audio/transcriptions`' JSON body.
     *
     * The transcript is trimmed (#140): every other transcription parser in the app already trims
     * its model text -- [GeminiTranscriberClient.parseResponse], [LocalTranscriber.transcribe] and
     * [StreamingTranscriber] all do -- and so does every cleanup provider
     * ([PostProcessor.parseResponse], [AnthropicCleanupProvider.parseResponse], and the LOCAL_LLM
     * step per #84). This parser was the sole exception, so leading/trailing whitespace and
     * newlines in the model's transcript were injected verbatim into the user's field, pushing the
     * cursor onto a new line after the dictated text. Cleanup-off (raw injection) makes this
     * user-visible directly; with cleanup on, the cleanup step's own trim used to mask it.
     */
    fun parseResponse(json: String): Result = try {
        val obj = JSONObject(json)
        when {
            obj.has("text") -> Result(obj.getString("text").trim(), null)
            obj.has("error") -> Result(null, obj.getJSONObject("error").getString("message"))
            else -> Result(null, "Unknown response")
        }
    } catch (e: Exception) {
        Result(null, e.message ?: "Parse error")
    }

    /** MIME type used for the compressed-upload (#109) `.m4a` file part -- AAC-in-MP4-container
     *  audio, the same content-type OkHttp/browsers use for `.m4a`. Mirrors [PcmWavRequestBody]'s
     *  hardcoded `audio/wav` for the uncompressed path. */
    const val COMPRESSED_MEDIA_TYPE = "audio/mp4"

    /** Filename for the compressed-upload (#109) multipart file part. OpenAI's
     *  `/v1/audio/transcriptions` infers the audio format from this extension -- no separate
     *  mime-type form field exists for it -- so this must stay in sync with [COMPRESSED_MEDIA_TYPE]. */
    const val COMPRESSED_FILENAME = "audio.m4a"

    /** Filename for the uncompressed (raw WAV) multipart file part -- unchanged default path. */
    const val WAV_FILENAME = "audio.wav"

    /**
     * Picks the multipart filename + [RequestBody] for the audio upload (#109): [compressedFile]
     * wins whenever it's non-null (toggle was on and [AacEncoderSession] produced usable audio),
     * falling back to streaming [pcmFile] as WAV exactly as before otherwise. Pulled out as its
     * own pure-ish decision point so the null-check that drives compressed-vs-raw upload format
     * is easy to read (and to unit test) independent of the network/multipart plumbing around it.
     */
    fun uploadPart(pcmFile: File, compressedFile: File?): Pair<String, RequestBody> =
        if (compressedFile != null) {
            COMPRESSED_FILENAME to compressedFile.asRequestBody(COMPRESSED_MEDIA_TYPE.toMediaType())
        } else {
            WAV_FILENAME to PcmWavRequestBody(pcmFile)
        }

    /** Whether [model] supports the structured `keywords` array on `/v1/audio/transcriptions`
     *  (#114 follow-up, 2026-07-31): OpenAI documents `keywords[]` for the gpt-transcribe family
     *  as literal terms that may appear in the audio -- exactly what Ramblr's user-taught
     *  vocabulary is. Older models (whisper-1, gpt-4o-transcribe) don't document it, and an
     *  unrecognized form field risks a 400 from OpenAI or an OpenAI-compatible proxy, so those
     *  keep the comma-joined `prompt` fallback. Prefix match so dated snapshots
     *  (gpt-transcribe-2026-07-xx) qualify too. */
    fun supportsKeywords(model: String): Boolean = model.startsWith("gpt-transcribe")

    /**
     * The multipart form parts that carry [terms] into the transcription request (#114): one
     * `keywords[]` part per term on models that [supportsKeywords] (structured hints beat one
     * comma-joined string -- multi-word terms like "Claude Code" stay intact instead of being
     * ambiguous list fragments), or a single legacy `prompt` part otherwise. Empty terms yield
     * no parts. Pure so the model-gating decision is unit-testable without the network plumbing.
     */
    fun vocabularyFormParts(model: String, terms: List<String>): List<Pair<String, String>> = when {
        terms.isEmpty() -> emptyList()
        supportsKeywords(model) -> terms.map { "keywords[]" to it }
        else -> listOf("prompt" to VocabularyTerms.asTranscriptionPrompt(terms))
    }

    /**
     * A parsed response with the prompt-echo guard applied (#306): `prompt` / `keywords[]` are
     * documented to be echoed by Whisper-family models on silence, so a transcript that is just
     * the vocabulary list becomes an empty transcript, which callers treat as "no speech".
     */
    fun resultFor(responseBody: String, terms: List<String>): Result {
        val parsed = parseResponse(responseBody)
        return if (VocabularyEchoGuard.isEcho(parsed.text, terms)) Result("", null) else parsed
    }

    private val DEFAULT_OPENAI_BASE_URL: HttpUrl = PostProcessor.DEFAULT_BASE_URL.toHttpUrl()

    /**
     * Whether [baseUrl] targets OpenAI's default endpoint ([PostProcessor.DEFAULT_BASE_URL]).
     * Blank means "unset -> default"; non-blank URLs are parsed via OkHttp's [HttpUrl] so
     * case-insensitive host/scheme and explicit `:443` match properly, while unparsable URLs
     * conservatively return false (non-default -> singular `language`).
     */
    private fun isDefaultOpenAiBaseUrl(baseUrl: String): Boolean {
        if (baseUrl.isBlank()) return true
        val parsed = baseUrl.trim().trimEnd('/').toHttpUrlOrNull() ?: return false
        return parsed.scheme == DEFAULT_OPENAI_BASE_URL.scheme &&
            parsed.host == DEFAULT_OPENAI_BASE_URL.host &&
            parsed.port == DEFAULT_OPENAI_BASE_URL.port &&
            parsed.encodedPath.trimEnd('/') == DEFAULT_OPENAI_BASE_URL.encodedPath.trimEnd('/') &&
            parsed.query == DEFAULT_OPENAI_BASE_URL.query &&
            parsed.fragment == DEFAULT_OPENAI_BASE_URL.fragment &&
            parsed.username == DEFAULT_OPENAI_BASE_URL.username &&
            parsed.password == DEFAULT_OPENAI_BASE_URL.password
    }

    /**
     * The language-hint form part for [language] (#290): skips auto-detection so non-English
     * speech isn't coerced into English or English-phonetic text. Null ([DictationLanguage.AUTO])
     * or blank sends nothing, matching every pre-#290 build.
     *
     * OpenAI's current `gpt-transcribe` API takes multipart `languages[]` (one part per code)
     * instead of the singular `language` (never both). Only emit `languages[]` when [model] is in
     * the `gpt-transcribe` family ([supportsKeywords]) AND [baseUrl] resolves to OpenAI's default
     * endpoint ([PostProcessor.DEFAULT_BASE_URL]); Groq, OpenRouter, custom endpoints, unparsable
     * URLs, and older models keep the singular `language` field.
     */
    fun languageFormParts(
        language: String?,
        model: String,
        baseUrl: String,
    ): List<Pair<String, String>> {
        if (language.isNullOrBlank()) return emptyList()
        val effectiveModel = model.ifBlank { DEFAULT_MODEL }
        val fieldName = if (supportsKeywords(effectiveModel) && isDefaultOpenAiBaseUrl(baseUrl)) {
            "languages[]"
        } else {
            "language"
        }
        return listOf(fieldName to language)
    }

    /** The upload [transcribe] sends, within what the preset at [baseUrl] accepts ([ProviderPreset.wavLimits]). */
    internal fun buildRequest(
        pcmFile: File,
        apiKey: String,
        baseUrl: String,
        model: String,
        vocabularyTerms: List<String>,
        compressedFile: File?,
        language: String?,
    ): Request {
        val preset = ProviderPresets.forBaseUrl(baseUrl)
        val limits = preset?.wavLimits
        val bodyBuilder = MultipartBody.Builder()
            .setType(MultipartBody.FORM)
            .addFormDataPart("model", model)
        for ((name, value) in languageFormParts(language, model, baseUrl)) {
            bodyBuilder.addFormDataPart(name, value)
        }
        // #114 part 1: bias decoding toward vocabulary the user has taught Ramblr (project
        // names/jargon), the same terms already interpolated into cleanup-stage prompts (see
        // PostProcessor.vocabularyClause). Sent as structured `keywords[]` parts on models that
        // support them, else as the legacy comma-joined `prompt` -- see [vocabularyFormParts].
        val terms = if (limits == null) vocabularyTerms else VocabularyTerms.fitting(vocabularyTerms, limits.maxPromptBytes)
        for ((name, value) in vocabularyFormParts(model, terms)) {
            bodyBuilder.addFormDataPart(name, value)
        }
        val (filename, filePart) = uploadPart(pcmFile, compressedFile.takeIf { limits == null })
        return Request.Builder()
            .url(transcriptionEndpoint(baseUrl))
            .header("Authorization", "Bearer $apiKey")
            .apply { preset?.headers?.forEach { (name, value) -> header(name, value) } }
            .post(bodyBuilder.addFormDataPart("file", filename, filePart).build())
            .build()
    }

    /**
     * Streams [pcmFile]'s bytes into the multipart upload as a WAV file without ever holding the
     * full audio as one contiguous byte array: [PcmWavRequestBody] writes the 44-byte header
     * directly to the sink, then streams the PCM file's bytes straight through. When
     * [compressedFile] is non-null (#109: compressed-upload toggle on and the AAC encode
     * succeeded) it is uploaded instead, as `.m4a`/`audio/mp4` -- see [uploadPart].
     *
     * [baseUrl]/[model] are honored so a proxy/self-hosted user's recordings actually go to their
     * configured OpenAI-compatible endpoint and model, not always api.openai.com/whisper-1 (M5) --
     * the cleanup path already honors the per-provider override, and [NetworkWarmup] even pre-warms
     * the override host, but the audio upload itself was hardcoded.
     */
    fun transcribe(
        pcmFile: File,
        apiKey: String,
        cancelHolder: InFlightCall,
        baseUrl: String = PostProcessor.DEFAULT_BASE_URL,
        model: String = DEFAULT_MODEL,
        vocabularyTerms: List<String> = emptyList(),
        compressedFile: File? = null,
        language: String? = null,
        callback: (Result) -> Unit,
    ) {
        val effectiveModel = model.ifBlank { DEFAULT_MODEL }
        val preset = ProviderPresets.forBaseUrl(baseUrl)
        val maxBytes = preset?.wavLimits?.maxBytes
        if (maxBytes != null && PcmWavRequestBody(pcmFile).contentLength() > maxBytes) {
            // Nothing is lost: the caller walks on, and a saved recording is retried in chunks that
            // fit (AudioTranscriptionRoutes.maxChunkSamples).
            callback(Result(null, "Recording too large for ${preset.displayLabel} transcription"))
            return
        }
        // A malformed override URL throws IllegalArgumentException from url(); report it through the
        // same Result/callback path (query-redacted) instead of crashing (mirrors GeminiTranscriberClient).
        val request = try {
            buildRequest(pcmFile, apiKey, baseUrl, effectiveModel, vocabularyTerms, compressedFile, language)
        } catch (e: IllegalArgumentException) {
            callback(Result(null, "Invalid transcription endpoint: ${UrlRedaction.redact(e.message)}"))
            return
        }

        val call = client.newCall(request)
        cancelHolder.set(call)
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                cancelHolder.clear(call)
                callback(Result(null, e.message, FailureReasons.fromException(e)))
            }
            override fun onResponse(call: Call, response: Response) {
                cancelHolder.clear(call)
                val today = LocalDate.now(ZoneId.of("America/Chicago"))
                if (!response.isSuccessful && RetiringModels.retiredFailure(effectiveModel, baseUrl, response.code, today)) {
                    response.close()
                    callback(
                        Result(
                            null,
                            "OpenRouter has retired openai/whisper-1. Open Settings > Cloud providers and pick another transcription model.",
                            FailureReason.MODEL_RETIRED,
                        )
                    )
                    return
                }
                // Read via HttpBodyReader (#62): a body read that throws inside onResponse is
                // swallowed by OkHttp, so the callback (and the temp PCM file's deletion in it)
                // would otherwise never run and the dictation would hang until the watchdog.
                HttpBodyReader.read(response).fold(
                    onSuccess = { body ->
                        val r = resultFor(body, vocabularyTerms)
                        callback(if (r.text == null && !response.isSuccessful) r.copy(reason = FailureReasons.fromHttp(response.code, body)) else r)
                    },
                    onFailure = { e -> callback(Result(null, e.message, FailureReasons.fromException(e))) },
                )
            }
        })
    }
}

/**
 * A [RequestBody] that streams a WAV file (44-byte header + PCM body) straight from [pcmFile] to
 * OkHttp's sink, so uploading never requires one contiguous byte array holding the whole
 * recording. See #16.
 */
class PcmWavRequestBody(
    private val pcmFile: File,
    private val sampleRate: Int = 16000,
    private val channels: Int = 1,
    private val bitsPerSample: Int = 16
) : RequestBody() {
    override fun contentType(): MediaType = "audio/wav".toMediaType()

    override fun contentLength(): Long = 44L + pcmFile.length()

    override fun writeTo(sink: BufferedSink) {
        sink.write(WavWriter.header(pcmFile.length(), sampleRate, channels, bitsPerSample))
        pcmFile.source().use { source -> sink.writeAll(source) }
    }
}
