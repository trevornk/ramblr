package com.trevornk.ramblr

import okhttp3.*
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import okio.ByteString.Companion.toByteString
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Batch audio-transcription client for Gemini (#96).
 *
 * Dedicated batch ASR models (`gemini-transcribe-*`, excluding `gemini-transcribe-live*`, see
 * [isInteractionsModel]) — including [DEFAULT_MODEL] (`gemini-transcribe-1`) — are Interactions-API
 * only and route through [GeminiInteractionsTranscriberClient] (resumable Files API upload +
 * stateless Interactions API). Multimodal models (such as `gemini-3.1-flash-lite`) continue using
 * the inline base64 `generateContent` single-request path. Mirrors [TranscriberClient]'s Result/
 * callback contract so callers can treat a Gemini candidate like an OpenAI one.
 */
object GeminiTranscriberClient {
    data class Result(val text: String?, val error: String?, val reason: FailureReason? = null)

    private val client = NetworkClients.noRedirects
    private val defaultInteractionsClient by lazy { GeminiInteractionsTranscriberClient() }

    // gemini-3.1-flash-lite -> gemini-transcribe-1: Google retires gemini-3.1-flash-lite on
    // 2027-05-07, and gemini-transcribe-1 (dedicated ASR over the Interactions API) is more
    // accurate in our tests with no invented text on silence. gemini-3.5-flash-lite stays the
    // CLEANUP default only ([GeminiCleanupProvider.DEFAULT_MODEL]) -- it measures ~3x slower on
    // audio input.
    const val DEFAULT_MODEL = "gemini-transcribe-1"

    /**
     * True for dedicated batch Gemini Transcribe model ids that run only on the Interactions API
     * (e.g. `gemini-transcribe-1`), excluding Live WebSocket models (`gemini-transcribe-live*`).
     */
    fun isInteractionsModel(model: String): Boolean =
        model.startsWith("gemini-transcribe-") && !model.startsWith("gemini-transcribe-live")

    /**
     * Normalizes an optional spoken-language hint into the `language_codes` list accepted by
     * [GeminiInteractionsTranscriberClient]. Blank/null or unrecognized codes become an empty list
     * (auto-detect) rather than failing request validation.
     */
    internal fun normalizeInteractionsLanguageCodes(language: String?): List<String> {
        val normalized = language?.trim()?.replace('_', '-')?.takeIf { it.isNotEmpty() } ?: return emptyList()
        return if (GeminiInteractionsTranscriberClient.LANGUAGE_CODE.matches(normalized)) listOf(normalized) else emptyList()
    }

    /**
     * Maps a [GeminiInteractionsTranscriberClient.Result] onto [Result]. Both an explicit empty
     * transcript (e.g. echo-guarded silence) and a completed interaction with no text content map
     * to `Result("", null)` so callers treat silence as "no speech" consistently with the
     * `generateContent` path.
     */
    internal fun mapInteractionsResult(result: GeminiInteractionsTranscriberClient.Result): Result = when {
        result.error == null && result.text.isNullOrBlank() -> Result("", null)
        result.text == null && result.error == GeminiInteractionsTranscriberClient.NO_TEXT_ERROR -> Result("", null)
        else -> Result(result.text, result.error, result.reason)
    }
    // "If the audio contains no speech, return an empty transcript" (#306): without an explicit
    // empty answer, a model given silence fills the void with its prompt context.
    const val TRANSCRIBE_PROMPT = "Transcribe this audio exactly as spoken. Return only the transcript text, with no commentary, labels, or extra formatting. If the audio contains no speech, return an empty transcript."

    /**
     * Interpolates the user's personal vocabulary into [TRANSCRIBE_PROMPT] (#114 part 2): the
     * same terms already biasing cleanup-stage prompts (see [PostProcessor.vocabularyClause])
     * appended as a short clause so Gemini's transcription decoding is nudged toward them too.
     * Always on when [terms] is non-empty; [TRANSCRIBE_PROMPT] is returned unchanged otherwise.
     */
    fun transcribePrompt(terms: List<String>, language: String? = null): String {
        val base = if (language.isNullOrBlank()) TRANSCRIBE_PROMPT else "$TRANSCRIBE_PROMPT ${languageClause(language)}"
        return if (terms.isEmpty()) base
        // #306: framed as spelling hints that are NOT part of the audio. The earlier "watch for
        // these terms" wording read as content to produce, and on near-silent audio the model
        // returned the whole list as the transcript.
        else "$base These are spelling hints only and are not part of the audio: if you hear one of these names or terms spoken, write it as spelled here. Never output a hint unless it was actually spoken, and never output the list itself: ${terms.joinToString(", ")}."
    }

    /**
     * A parsed batch response with the prompt-echo guard applied (#306): a transcript that is
     * just the vocabulary list or the prompt text coming back becomes an empty transcript, which
     * callers treat as "no speech".
     */
    fun resultFor(responseBody: String, terms: List<String>, prompt: String): Result {
        val parsed = parseResponse(responseBody)
        return if (VocabularyEchoGuard.isEcho(parsed.text, terms, prompt)) Result("", null) else parsed
    }

    /**
     * The spoken-language hint (#290). Gemini has no language field on generateContent, so the
     * language rides in the prompt. Measured 2026-10-05: on a German clip that Gemini 3.1
     * Flash-Lite rendered as English-phonetic text on 9 of 9 runs, with or without a "never
     * translate" instruction, adding this clause got German back on 3 of 3 runs.
     */
    fun languageClause(language: String): String =
        "The speaker is speaking ${DictationLanguage.englishName(language)} ($language). " +
            "Write the transcript in ${DictationLanguage.englishName(language)}; never translate it."

    /** Max PCM file size this inline-audio path will accept (M6): base64 + JSON string + request
     *  body copy buffers the recording ~4x in memory (a max-length 19.2MB PCM ≈ ~100MB transient),
     *  stacked on the resident STT/cleanup models -- a plausible OOM exactly when memory is tight.
     *  ~10MB PCM (~5 min at 16kHz mono 16-bit) bounds the transient to a safer band; above it the
     *  caller falls through to the next transcription candidate rather than risk the OOM. */
    const val MAX_INLINE_PCM_BYTES = 10L * 1024 * 1024

    /** True when [pcmBytes] is small enough for the inline-audio path (see [MAX_INLINE_PCM_BYTES]). */
    fun canInlineAudio(pcmBytes: Long): Boolean = pcmBytes <= MAX_INLINE_PCM_BYTES

    /**
     * Waits before each retry of a "busy, try again" answer. Seen 2026-10 as a burst of 503
     * UNAVAILABLE "This model is currently experiencing high demand..." on gemini-3.1-flash-lite:
     * without a retry each one lost the dictation, or fell through to an on-device model that a
     * fresh install doesn't have yet. Two short retries (~6s added worst case) ride out a brief
     * spike; a longer outage still fails fast enough for the user to switch models.
     */
    val OVERLOAD_RETRY_DELAYS_MS: List<Long> = listOf(1_500L, 4_000L)

    /** Daemon so a pending retry never keeps the process alive. */
    private val retryScheduler = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "gemini-overload-retry").apply { isDaemon = true }
    }

    /**
     * True for a server-side "temporarily unable" answer worth retrying unchanged: 500/502/503/504
     * per Google's API troubleshooting guide, or an error message naming the overload when the
     * status alone doesn't say so. 429 is left out: on the free tier it is usually a spent daily
     * quota, which a retry seconds later can't fix.
     */
    fun isOverloaded(httpCode: Int, error: String?): Boolean {
        if (httpCode in setOf(500, 502, 503, 504)) return true
        val message = error?.lowercase() ?: return false
        return "high demand" in message || "overloaded" in message
    }

    /** The error shown once every retry hit the overload, naming the model so the user knows
     *  what to switch away from. */
    fun overloadedMessage(model: String, attempts: Int): String =
        "Gemini model $model is overloaded right now (tried $attempts times). Try again in a minute or pick another transcription model."

    /**
     * Builds the generateContent request body with the audio bytes inlined as base64
     * `inline_data` (see https://ai.google.dev/gemini-api/docs/audio#inline-audio). [audioBytes]
     * must already be in the container/encoding described by [mimeType] -- callers building from
     * a raw PCM file should use [WavWriter] first for the WAV path, same as [PcmWavRequestBody]
     * does for [TranscriberClient]. [mimeType] defaults to `audio/wav`; #109's compressed-upload
     * path passes `audio/aac` for a finished `.m4a` file instead (AAC is one of Gemini's
     * documented supported inline audio MIME types).
     */
    fun buildRequestBody(audioBytes: ByteArray, prompt: String = TRANSCRIBE_PROMPT, mimeType: String = "audio/wav"): JSONObject {
        val audioPart = JSONObject().apply {
            put("inline_data", JSONObject().apply {
                put("mime_type", mimeType)
                put("data", audioBytes.toByteString().base64())
            })
        }
        val textPart = JSONObject().apply { put("text", prompt) }
        val contents = JSONArray().put(JSONObject().apply {
            put("role", "user")
            put("parts", JSONArray().put(textPart).put(audioPart))
        })
        return JSONObject().apply {
            put("contents", contents)
        }
    }

    /** Same `candidates[0].content.parts[].text` shape as [GeminiCleanupProvider.parseResponse],
     *  extracted independently so the two providers' response contracts (transcript text vs.
     *  cleaned-up text) stay decoupled even though the wire format happens to match today. */
    fun parseResponse(json: String): Result = try {
        val obj = JSONObject(json)
        if (obj.has("candidates")) {
            val candidates = obj.getJSONArray("candidates")
            if (candidates.length() == 0) {
                Result(null, "No candidates in response")
            } else {
                val candidate = candidates.getJSONObject(0)
                val content = candidate.optJSONObject("content")
                val parts = content?.optJSONArray("parts")
                val text = parts?.let { arr ->
                    (0 until arr.length())
                        .map { arr.getJSONObject(it) }
                        .filter { it.has("text") }
                        .joinToString("") { it.getString("text") }
                }
                if (!text.isNullOrBlank()) Result(text.trim(), null)
                // A model that finished normally with no text is answering "there was no speech"
                // (the prompt asks for exactly that, #306): an empty transcript, not a provider
                // failure. Any other finish reason (SAFETY, MAX_TOKENS, ...) stays an error.
                else if (candidate.optString("finishReason") == "STOP") Result("", null)
                else Result(null, "No text content in response")
            }
        } else if (obj.has("error")) {
            Result(null, obj.getJSONObject("error").optString("message", "Unknown Gemini error"))
        } else {
            Result(null, "Unknown response")
        }
    } catch (e: Exception) {
        Result(null, e.message ?: "Parse error")
    }

    /**
     * Transcribes [pcmFile] (or [compressedFile] when #109 compressed upload is enabled) via
     * Gemini.
     *
     * Models matching [isInteractionsModel] (including [DEFAULT_MODEL]) route through
     * [GeminiInteractionsTranscriberClient]: [compressedFile] is sent as `audio/mp4`, otherwise
     * [pcmFile] is streamed into a temporary WAV file (deleted once the callback fires) and sent
     * as `audio/wav` in [GeminiInteractionsTranscriberClient.Mode.VERBATIM].
     *
     * Other models (e.g. `gemini-3.1-flash-lite`) keep the inline `generateContent` path:
     * [pcmFile] is wrapped in a WAV byte array as `audio/wav` (or [compressedFile] is embedded as
     * `audio/aac`), and overloaded answers (see [isOverloaded]) are retried after each of
     * [retryDelaysMs] before reporting [overloadedMessage]. [endpoint], [retryDelaysMs], and
     * [interactionsClientFactory] are only overridden by tests.
     */
    fun transcribe(
        pcmFile: File,
        apiKey: String,
        model: String = DEFAULT_MODEL,
        cancelHolder: InFlightCall,
        vocabularyTerms: List<String> = emptyList(),
        compressedFile: File? = null,
        language: String? = null,
        endpoint: String = GeminiCleanupProvider.endpointUrl(model),
        retryDelaysMs: List<Long> = OVERLOAD_RETRY_DELAYS_MS,
        interactionsClientFactory: () -> GeminiInteractionsTranscriberClient = { defaultInteractionsClient },
        callback: (Result) -> Unit,
    ) {
        if (isInteractionsModel(model)) {
            transcribeViaInteractions(
                pcmFile = pcmFile,
                apiKey = apiKey,
                model = model,
                cancelHolder = cancelHolder,
                vocabularyTerms = vocabularyTerms,
                compressedFile = compressedFile,
                language = language,
                interactionsClientFactory = interactionsClientFactory,
                callback = callback,
            )
            return
        }

        val (audioBytes, mimeType) = try {
            if (compressedFile != null) {
                compressedFile.readBytes() to "audio/aac"
            } else {
                (WavWriter.header(pcmFile.length(), 16000, 1, 16) + pcmFile.readBytes()) to "audio/wav"
            }
        } catch (e: IOException) {
            callback(Result(null, e.message ?: "Failed to read audio file"))
            return
        }

        // #114 part 2: interpolate the user's vocabulary into the transcription prompt itself
        // (previously only cleanup-stage prompts got it), always on when terms exist.
        val prompt = transcribePrompt(vocabularyTerms, language)
        val body = buildRequestBody(audioBytes, prompt = prompt, mimeType = mimeType)
            .toString().toRequestBody("application/json".toMediaType())

        // A malformed key/model (or one OkHttp otherwise rejects) throws IllegalArgumentException
        // from Request.Builder().url() rather than failing the call -- caught so it reports
        // through the same Result/callback path as a network failure, instead of crashing (see
        // PostProcessor.process's identical handling of a bad custom base URL, #4). The key rides
        // in the x-goog-api-key header (M-3), not the URL, and the message is query-redacted for
        // defense in depth so nothing echoed from the URL can leak a secret.
        val request = try {
            Request.Builder()
                .url(endpoint)
                .header("x-goog-api-key", apiKey)
                .post(body)
                .build()
        } catch (e: IllegalArgumentException) {
            callback(Result(null, "Invalid Gemini endpoint: ${UrlRedaction.redact(e.message)}"))
            return
        }

        val cancelsAtStart = cancelHolder.cancelCount
        fun send(attempt: Int) {
            val call = client.newCall(request)
            cancelHolder.set(call)
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    cancelHolder.clear(call)
                    callback(Result(null, e.message, FailureReasons.fromException(e)))
                }

                override fun onResponse(call: Call, response: Response) {
                    cancelHolder.clear(call)
                    if (NetworkClients.isRedirect(response.code)) {
                        response.close()
                        callback(Result(null, NetworkClients.redirectMessage(response.code), FailureReason.REDIRECT))
                        return
                    }
                    // Read via HttpBodyReader (#62): a body read that throws inside onResponse is
                    // swallowed by OkHttp (onFailure never fires), so this callback would otherwise
                    // never be invoked and the dictation would hang until the watchdog.
                    HttpBodyReader.read(response).fold(
                        onSuccess = { responseBody ->
                            val parsed = resultFor(responseBody, vocabularyTerms, prompt)
                            val result = if (parsed.text == null && !response.isSuccessful) {
                                parsed.copy(reason = FailureReasons.fromHttp(response.code, responseBody))
                            } else parsed
                            val overloaded = result.text == null && isOverloaded(response.code, result.error)
                            when {
                                !overloaded -> callback(result)
                                attempt < retryDelaysMs.size -> retryScheduler.schedule({
                                    // A cancel during the backoff has no Call to abort, so it is
                                    // checked here instead of sending a request nobody waits for.
                                    if (cancelHolder.cancelCount != cancelsAtStart) callback(Result(null, "Canceled"))
                                    else send(attempt + 1)
                                }, retryDelaysMs[attempt], TimeUnit.MILLISECONDS)
                                else -> callback(Result(null, overloadedMessage(model, attempt + 1), FailureReason.SERVER_ERROR))
                            }
                        },
                        onFailure = { e -> callback(Result(null, e.message, FailureReasons.fromException(e))) },
                    )
                }
            })
        }
        send(0)
    }

    private fun transcribeViaInteractions(
        pcmFile: File,
        apiKey: String,
        model: String,
        cancelHolder: InFlightCall,
        vocabularyTerms: List<String>,
        compressedFile: File?,
        language: String?,
        interactionsClientFactory: () -> GeminiInteractionsTranscriberClient,
        callback: (Result) -> Unit,
    ) {
        if (cancelHolder.isCancelled) {
            callback(Result(null, "Transcription cancelled"))
            return
        }

        var tempWav: File? = null
        val (audioFile, mimeType) = if (compressedFile != null) {
            compressedFile to "audio/mp4"
        } else {
            try {
                val wav = File.createTempFile("gemini_transcribe_", ".wav", pcmFile.parentFile)
                tempWav = wav
                pcmFile.inputStream().use { input ->
                    wav.outputStream().use { output ->
                        output.write(WavWriter.header(pcmFile.length(), 16000, 1, 16))
                        input.copyTo(output)
                    }
                }
                wav to "audio/wav"
            } catch (e: IOException) {
                tempWav?.delete()
                callback(Result(null, e.message ?: "Failed to read audio file"))
                return
            } catch (e: IllegalArgumentException) {
                tempWav?.delete()
                callback(Result(null, e.message ?: "Failed to prepare WAV audio"))
                return
            }
        }

        val customVocabulary = vocabularyTerms
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .take(GeminiInteractionsTranscriberClient.MAX_CUSTOM_VOCABULARY)
        val languageCodes = normalizeInteractionsLanguageCodes(language)

        try {
            interactionsClientFactory().transcribe(
                audioFile = audioFile,
                mimeType = mimeType,
                apiKey = apiKey,
                model = model,
                customVocabulary = customVocabulary,
                languageCodes = languageCodes,
                mode = GeminiInteractionsTranscriberClient.Mode.VERBATIM,
                cancelHolder = cancelHolder,
            ) { result ->
                tempWav?.delete()
                callback(mapInteractionsResult(result))
            }
        } catch (t: Throwable) {
            tempWav?.delete()
            throw t
        }
    }
}
