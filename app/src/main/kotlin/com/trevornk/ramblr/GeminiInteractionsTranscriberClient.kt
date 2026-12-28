package com.trevornk.ramblr

import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.RequestBody.Companion.asRequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Unary Gemini Transcribe client (`gemini-transcribe-1`) using the resumable Files API and
 * stateless Interactions API.
 *
 * Wired into production batch transcription via [GeminiTranscriberClient] for Interactions-only
 * `gemini-transcribe-*` models (and also used by the transcription benchmark).
 * Uploaded Files API resources are deleted best-effort after every terminal interaction outcome;
 * cleanup failures never replace the transcription result that caused cleanup.
 */
class GeminiInteractionsTranscriberClient(
    private val httpClient: OkHttpClient = NetworkClients.noRedirects,
    private val uploadEndpoint: HttpUrl = DEFAULT_UPLOAD_ENDPOINT.toHttpUrl(),
    private val interactionsEndpoint: HttpUrl = DEFAULT_INTERACTIONS_ENDPOINT.toHttpUrl(),
    private val filesEndpoint: HttpUrl = DEFAULT_FILES_ENDPOINT.toHttpUrl(),
) {
    data class Result(val text: String?, val error: String?, val reason: FailureReason? = null)

    enum class Mode(val wireValue: String) {
        VERBATIM("verbatim"),
        SMART("smart"),
    }

    private data class UploadedFile(val name: String, val uri: String)

    init {
        requireValidEndpoint(uploadEndpoint, "/upload/v1beta/files")
        requireValidEndpoint(interactionsEndpoint, "/v1beta/interactions")
        requireValidEndpoint(filesEndpoint, "/v1beta/files/")
    }

    /**
     * Uploads [audioFile], creates one stateless transcription interaction, and invokes [callback]
     * exactly once. [mimeType] must describe the complete local container (`audio/wav` or M4A's
     * `audio/mp4`; `audio/aac` is accepted for an AAC elementary stream).
     */
    fun transcribe(
        audioFile: File,
        mimeType: String,
        apiKey: String,
        model: String = DEFAULT_MODEL,
        customVocabulary: List<String> = emptyList(),
        languageCodes: List<String> = emptyList(),
        mode: Mode = Mode.VERBATIM,
        cancelHolder: InFlightCall,
        callback: (Result) -> Unit,
    ) {
        val completed = AtomicBoolean(false)
        fun complete(result: Result) {
            if (completed.compareAndSet(false, true)) callback(redact(result, apiKey))
        }

        validate(audioFile, mimeType, apiKey, model, customVocabulary, languageCodes)?.let {
            complete(it)
            return
        }
        if (cancelHolder.isCancelled) {
            complete(Result(null, CANCELLED_ERROR))
            return
        }

        val metadata = JSONObject()
            .put("file", JSONObject().put("display_name", "ramblr-audio"))
            .toString()
            .toRequestBody(JSON_MEDIA_TYPE)
        val startRequest = try {
            Request.Builder()
                .url(uploadEndpoint)
                .header(API_KEY_HEADER, apiKey)
                .header("X-Goog-Upload-Protocol", "resumable")
                .header("X-Goog-Upload-Command", "start")
                .header("X-Goog-Upload-Header-Content-Length", audioFile.length().toString())
                .header("X-Goog-Upload-Header-Content-Type", mimeType)
                .post(metadata)
                .build()
        } catch (e: IllegalArgumentException) {
            complete(Result(null, invalidRequestError(e)))
            return
        }

        enqueueTracked(startRequest, cancelHolder,
            onFailure = ::complete,
            onResponse = { response, body ->
                if (!response.isSuccessful) {
                    complete(parseError(body, "Files API upload start failed (HTTP ${response.code})", response.code))
                    return@enqueueTracked
                }
                val uploadUrl = response.header("X-Goog-Upload-URL")?.let(::validatedUploadUrl)
                if (uploadUrl == null) {
                    complete(Result(null, "Files API upload start returned no valid X-Goog-Upload-URL"))
                    return@enqueueTracked
                }
                uploadAndFinalize(
                    audioFile, mimeType, apiKey, model, customVocabulary, languageCodes, mode,
                    uploadUrl, cancelHolder, ::complete,
                )
            },
        )
    }

    private fun uploadAndFinalize(
        audioFile: File,
        mimeType: String,
        apiKey: String,
        model: String,
        customVocabulary: List<String>,
        languageCodes: List<String>,
        mode: Mode,
        uploadUrl: HttpUrl,
        cancelHolder: InFlightCall,
        complete: (Result) -> Unit,
    ) {
        val request = try {
            Request.Builder()
                .url(uploadUrl)
                .header("X-Goog-Upload-Offset", "0")
                .header("X-Goog-Upload-Command", "upload, finalize")
                .post(audioFile.asRequestBody(mimeType.toMediaType()))
                .build()
        } catch (e: IllegalArgumentException) {
            complete(Result(null, invalidRequestError(e)))
            return
        }
        enqueueTracked(request, cancelHolder,
            onFailure = complete,
            onResponse = { response, body ->
                if (!response.isSuccessful) {
                    complete(parseError(body, "Files API upload failed (HTTP ${response.code})", response.code))
                    return@enqueueTracked
                }
                val uploaded = parseUploadedFile(body)
                if (uploaded == null) {
                    val primary = Result(null, "Files API upload response contained no valid file resource")
                    val fileName = parseUploadedFileName(body)
                    if (fileName != null) cleanup(fileName, apiKey)
                    complete(primary)
                    return@enqueueTracked
                }
                createInteraction(
                    uploaded, mimeType, apiKey, model, customVocabulary, languageCodes, mode,
                    cancelHolder, complete,
                )
            },
        )
    }

    private fun createInteraction(
        uploaded: UploadedFile,
        mimeType: String,
        apiKey: String,
        model: String,
        customVocabulary: List<String>,
        languageCodes: List<String>,
        mode: Mode,
        cancelHolder: InFlightCall,
        complete: (Result) -> Unit,
    ) {
        val transcriptionConfig = JSONObject()
            .put("custom_vocabulary", JSONArray(customVocabulary))
            .put("language_codes", JSONArray(languageCodes))
            .put("mode", JSONObject().put("type", mode.wireValue))
        val body = JSONObject()
            .put("model", model)
            .put("store", false)
            .put("input", JSONArray().put(JSONObject()
                .put("type", "audio")
                .put("uri", uploaded.uri)
                .put("mime_type", mimeType)))
            .put("generation_config", JSONObject().put("transcription_config", transcriptionConfig))
            .toString()
            .toRequestBody(JSON_MEDIA_TYPE)
        val request = try {
            Request.Builder()
                .url(interactionsEndpoint)
                .header(API_KEY_HEADER, apiKey)
                .post(body)
                .build()
        } catch (e: IllegalArgumentException) {
            runCatching { cleanup(uploaded.name, apiKey) }
            complete(Result(null, invalidRequestError(e)))
            return
        }

        enqueueTracked(request, cancelHolder,
            onFailure = { result ->
                cleanup(uploaded.name, apiKey)
                complete(result)
            },
            onResponse = { response, responseBody ->
                val result = if (response.isSuccessful) guardEcho(parseResponse(responseBody), customVocabulary)
                else parseError(responseBody, "Interactions API failed (HTTP ${response.code})", response.code)
                cleanup(uploaded.name, apiKey)
                complete(result)
            },
        )
    }

    /** Cleanup is deliberately untracked: a user's cancellation must abort inference, not the
     * best-effort deletion of the already-uploaded artifact. */
    private fun cleanup(fileName: String, apiKey: String) {
        val id = FILE_NAME.matchEntire(fileName)?.groupValues?.get(1)
        if (id == null) return
        val deleteUrl = filesEndpoint.newBuilder().addPathSegment(id).build()
        val request = Request.Builder()
            .url(deleteUrl)
            .header(API_KEY_HEADER, apiKey)
            .delete()
            .build()
        httpClient.newCall(request).enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) = Unit
            override fun onResponse(call: Call, response: Response) {
                response.close()
            }
        })
    }

    private fun enqueueTracked(
        request: Request,
        cancelHolder: InFlightCall,
        onFailure: (Result) -> Unit,
        onResponse: (Response, String) -> Unit,
    ) {
        if (cancelHolder.isCancelled) {
            onFailure(Result(null, CANCELLED_ERROR))
            return
        }
        val call = httpClient.newCall(request)
        cancelHolder.set(call)
        if (cancelHolder.isCancelled) call.cancel()
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                cancelHolder.clear(call)
                if (call.isCanceled()) {
                    onFailure(Result(null, CANCELLED_ERROR))
                } else {
                    onFailure(Result(null, failureMessage(e), FailureReasons.fromException(e)))
                }
            }

            override fun onResponse(call: Call, response: Response) {
                cancelHolder.clear(call)
                if (NetworkClients.isRedirect(response.code)) {
                    response.close()
                    onFailure(Result(null, NetworkClients.redirectMessage(response.code), FailureReason.REDIRECT))
                    return
                }
                val headerSafeResponse = response
                HttpBodyReader.read(response).fold(
                    onSuccess = { onResponse(headerSafeResponse, it) },
                    onFailure = { e ->
                        if (call.isCanceled() || cancelHolder.isCancelled) {
                            onFailure(Result(null, CANCELLED_ERROR))
                        } else {
                            val message = e.message?.let(UrlRedaction::redact) ?: "Failed to read response"
                            onFailure(Result(null, message, FailureReasons.fromException(e)))
                        }
                    },
                )
            }
        })
    }

    private fun validatedUploadUrl(raw: String): HttpUrl? = try {
        raw.toHttpUrl().takeIf {
            it.scheme == uploadEndpoint.scheme &&
                it.host == uploadEndpoint.host &&
                it.port == uploadEndpoint.port
        }
    } catch (_: IllegalArgumentException) {
        null
    }

    private fun parseUploadedFileName(body: String): String? = try {
        JSONObject(body).optJSONObject("file")?.optString("name")?.takeIf(FILE_NAME::matches)
    } catch (_: Exception) {
        null
    }

    private fun parseUploadedFile(body: String): UploadedFile? = try {
        val file = JSONObject(body).optJSONObject("file") ?: return null
        val name = file.optString("name")
        val uri = file.optString("uri")
        if (!FILE_NAME.matches(name) || uri.isBlank()) null else UploadedFile(name, uri)
    } catch (_: Exception) {
        null
    }

    private fun validate(
        audioFile: File,
        mimeType: String,
        apiKey: String,
        model: String,
        customVocabulary: List<String>,
        languageCodes: List<String>,
    ): Result? = when {
        !audioFile.isFile || !audioFile.canRead() -> Result(null, "Audio file is missing or unreadable")
        audioFile.length() <= 0 -> Result(null, "Audio file is empty")
        mimeType !in SUPPORTED_MIME_TYPES -> Result(null, "Unsupported audio MIME type: $mimeType")
        apiKey.isBlank() -> Result(null, "Gemini API key is blank")
        hasInvalidHeaderChars(apiKey) -> Result(null, "Gemini API key contains invalid characters", FailureReason.AUTH)
        !MODEL_ID.matches(model) -> Result(null, "Invalid Gemini model id")
        customVocabulary.size > MAX_CUSTOM_VOCABULARY ->
            Result(null, "Custom vocabulary exceeds the $MAX_CUSTOM_VOCABULARY-term API limit")
        customVocabulary.any { it.isBlank() } -> Result(null, "Custom vocabulary contains a blank term")
        languageCodes.any { !LANGUAGE_CODE.matches(it) } -> Result(null, "Invalid language code")
        else -> null
    }

    private fun hasInvalidHeaderChars(value: String): Boolean =
        value.any { it != '\t' && (it.code < 0x20 || it.code > 0x7e) }

    private fun invalidRequestError(error: IllegalArgumentException): String {
        val detail = error.message?.let(UrlRedaction::redact)
        return if (detail.isNullOrBlank()) "Invalid Gemini request" else "Invalid Gemini request: $detail"
    }

    private fun redact(result: Result, apiKey: String): Result =
        if (apiKey.isBlank()) result else result.copy(error = result.error?.replace(apiKey, "[REDACTED]"))

    private fun failureMessage(error: IOException): String =
        error.message?.let(UrlRedaction::redact) ?: "Network request failed"

    companion object {
        const val DEFAULT_MODEL = "gemini-transcribe-1"
        const val MAX_CUSTOM_VOCABULARY = 1000
        const val DEFAULT_UPLOAD_ENDPOINT = "https://generativelanguage.googleapis.com/upload/v1beta/files"
        const val DEFAULT_INTERACTIONS_ENDPOINT = "https://generativelanguage.googleapis.com/v1beta/interactions"
        const val DEFAULT_FILES_ENDPOINT = "https://generativelanguage.googleapis.com/v1beta/files/"

        internal const val NO_TEXT_ERROR = "No text content in response"
        private const val API_KEY_HEADER = "x-goog-api-key"
        private const val CANCELLED_ERROR = "Transcription cancelled"
        private val JSON_MEDIA_TYPE = "application/json".toMediaType()
        private val SUPPORTED_MIME_TYPES = setOf("audio/wav", "audio/mp4", "audio/aac")
        private val MODEL_ID = Regex("[A-Za-z0-9][A-Za-z0-9._-]{0,127}")
        internal val LANGUAGE_CODE = Regex("[A-Za-z]{2,3}(?:-[A-Za-z0-9]{2,8})*")
        private val FILE_NAME = Regex("files/([a-z0-9](?:[a-z0-9-]{0,38}[a-z0-9])?)")

        private fun requireValidEndpoint(url: HttpUrl, expectedPath: String) {
            require(url.scheme == "https" || url.scheme == "http") { "Endpoint must use HTTP(S)" }
            require(url.host.isNotBlank()) { "Endpoint host is required" }
            require(url.encodedPath == expectedPath) { "Unexpected endpoint path" }
            require(url.query == null && url.fragment == null) { "Endpoint must not contain query or fragment" }
        }

        /** Parses all text blocks from model-output steps and ignores thoughts/tool output. */
        fun parseResponse(json: String): Result = try {
            val root = JSONObject(json)
            root.optJSONObject("error")?.let {
                return Result(null, it.optString("message").ifBlank { "Unknown Gemini error" })
            }
            val texts = mutableListOf<String>()
            val steps = root.optJSONArray("steps") ?: JSONArray()
            for (i in 0 until steps.length()) {
                val step = steps.optJSONObject(i) ?: continue
                if (step.optString("type") != "model_output") continue
                val content = step.optJSONArray("content") ?: continue
                for (j in 0 until content.length()) {
                    val part = content.optJSONObject(j) ?: continue
                    if (part.optString("type") == "text") {
                        part.optString("text").takeIf { it.isNotBlank() }?.let(texts::add)
                    }
                }
            }
            val text = texts.joinToString("").trim()
            if (text.isBlank()) Result(null, NO_TEXT_ERROR) else Result(text, null)
        } catch (e: Exception) {
            Result(null, e.message ?: "Parse error")
        }

        /** #306: a transcript that is just the custom vocabulary list coming back is an empty
         *  transcript (no speech), not text to deliver. */
        internal fun guardEcho(result: Result, customVocabulary: List<String>): Result =
            if (VocabularyEchoGuard.isEcho(result.text, customVocabulary)) Result("", null) else result

        private fun parseError(body: String, fallback: String, httpCode: Int): Result {
            val parsed = parseResponse(body)
            val result = if (parsed.error != null && parsed.error != NO_TEXT_ERROR) parsed
            else Result(null, fallback)
            return result.copy(reason = FailureReasons.fromHttp(httpCode, body))
        }
    }
}
