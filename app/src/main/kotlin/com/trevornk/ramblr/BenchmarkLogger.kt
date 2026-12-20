package com.trevornk.ramblr

import android.content.Context
import java.io.BufferedReader
import java.io.File
import java.io.Writer
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong
import org.json.JSONException
import org.json.JSONObject

/**
 * One transcription or cleanup outcome, as attached to a [BenchmarkLogger.log] call. `model` is
 * the actual model id that served the request (not just the provider kind) so a JSONL consumer
 * can tell e.g. "gpt-transcribe" apart from a custom endpoint's model on the same [ProviderKind.OPENAI].
 */
data class BenchmarkStage(
    val provider: String,
    val model: String,
    val latencyMs: Long,
    val success: Boolean,
    /** #109 benchmarking follow-up: whether this cloud transcription upload used the opt-in
     *  compressed AAC/M4A path (true) or the original raw-WAV path (false). Null for local
     *  transcription, which never uploads anything and has no compression concept. Lets a JSONL
     *  consumer actually A/B whether the compressed-upload toggle affects latency/quality on real
     *  usage data, instead of only being able to infer it indirectly from wall-clock timing next
     *  to a separately-remembered "I had it on" recollection. */
    val compressedUpload: Boolean? = null,
    /** In-memory diagnostic detail. Durable timing records serialize this key as null. */
    val error: String? = null,
)

/** Maximum length of a normalized diagnostic message. */
const val MAX_ERROR_DETAIL_CHARS = 200

/** Bounds diagnostic detail in memory. Provider messages can contain request content. */
fun sanitizeError(raw: String?): String? {
    val collapsed = raw?.replace(Regex("\\s+"), " ")?.trim().orEmpty()
    if (collapsed.isEmpty()) return null
    return if (collapsed.length <= MAX_ERROR_DETAIL_CHARS) collapsed
    else collapsed.take(MAX_ERROR_DETAIL_CHARS) + "..."
}

/** Monotonic offsets from stop. Preview dwell and the local ASR spans are durations. */
data class PipelineStage(
    val stopToDrainMs: Long? = null,
    val injectionAttemptMs: Long? = null,
    val injectMethod: String? = null,
    /** Legacy #115 overlay injection resolution, including clipboard fallback. */
    val totalMs: Long? = null,
    val route: DeliveryRoute? = null,
    val outcome: DeliveryOutcome? = null,
    val stopOrigin: StopOrigin? = null,
    val lastAudioOffsetMs: Long? = null,
    val recognitionDoneMs: Long? = null,
    val cleanupDoneMs: Long? = null,
    val transportDoneMs: Long? = null,
    val destinationChangedMs: Long? = null,
    val destinationPreDrawMs: Long? = null,
    val previewDwellMs: Long? = null,
    val terminalMs: Long? = null,
    val localModelReadyMs: Long? = null,
    val localModelLoadLockMs: Long? = null,
    val localRecognizerReadLockMs: Long? = null,
    val localVadSetupMs: Long? = null,
    val localPcmAndVadMs: Long? = null,
    val localDecodeMs: Long? = null,
    val cleanupStartMs: Long? = null,
)

/**
 * One cloud-live transcription attempt's timing + outcome (#233 Phase 1 item 10).
 *
 * Exists because the live->batch fallback is deliberately LOSSLESS: when a live attempt fails,
 * the preserved local recording runs the ordinary batch chain and the user gets the same text
 * delivered the same way. Correct product behavior, but it makes a live failure *invisible* --
 * on a real device there is otherwise no way to tell whether live actually served a dictation or
 * whether it silently fell back on every single utterance. Without this block the whole device
 * acceptance gate ("prove post-stop latency, setup timing, interim behavior, mid-stream
 * network-drop fallback") is unfalsifiable, because no evidence survives the session.
 *
 * Every field is a derived DURATION or an enum name, never a wall-clock absolute: the raw
 * [CloudLiveTiming] marks are only useful after a reader subtracts them, and the same
 * "directly comparable elapsed ms" convention [PipelineStage] established is what makes a live
 * line readable next to a batch one.
 *
 * Deliberately carries no transcript content of any kind -- not the interim text, not the final
 * text, not a text sample. See [BenchmarkLogger]'s privacy note; raw/cleaned pairs live in
 * [QualityLogger] behind its own off-by-default toggle.
 *
 * Durations are NOT clamped to zero. A negative value means the device's wall clock moved
 * backwards mid-attempt, which is real signal a reader should see rather than have hidden.
 */
data class CloudLiveStage(
    /** [CloudLiveOutcome]'s enum name -- how this attempt actually ended. Stored as a plain
     *  string so this schema never takes a hard dependency on the enum living in this module,
     *  mirroring [PipelineStage.injectMethod]. */
    val outcome: String,
    /** True when the preserved recording went to the unchanged batch pipeline instead of live
     *  text being delivered. The single field that answers "did live actually serve this?". */
    val fellBackToBatch: Boolean,
    /** [CloudLiveFailureReason]'s enum name when the live session reported a terminal failure,
     *  else null -- so `NETWORK_ERROR` is distinguishable from `SETUP_TIMEOUT` from a live
     *  success whose final was simply unusable. */
    val failureReason: String? = null,
    /** Connection setup: `connectStartedAtMs` -> `setupCompletedAtMs`. Null when setup never
     *  completed (e.g. SETUP_TIMEOUT), which is itself the answer. */
    val setupMs: Long? = null,
    /** Time to first interim: `connectStartedAtMs` -> `firstInterimAtMs`. Null when the session
     *  never emitted an interim. */
    val firstInterimMs: Long? = null,
    /** End of audio to final: `activityEndedAtMs` -> `finalAtMs`. The headline number the whole
     *  live feature exists to reduce -- how long after the user stops talking the text lands. */
    val endOfAudioToFinalMs: Long? = null,
    /** In-memory diagnostic detail. Durable timing records serialize this key as null. */
    val error: String? = null,
)

/**
 * Durable, append-only JSONL benchmark log for A/B testing transcription/cleanup provider+model
 * combinations across real-world dictation usage (#100). One line per completed dictation, each
 * line a self-contained JSON object -- deliberately NOT a JSON array, so a crash or a concurrent
 * read mid-write can never corrupt lines already flushed, and a consumer can stream-parse it.
 *
 * Lives in app-private storage ([Context.getFilesDir]), never external storage: no storage
 * permission is required and the file survives with the rest of app data across the exact
 * lifetime Trevor cares about (multiple real dictation sessions across a day), but is still fully
 * removed on uninstall.
 *
 * Privacy: only lengths/timings/model ids are ever logged here, never the actual transcribed or
 * cleaned text -- see [rawTextLength]/[cleanedTextLength] on [log].
 *
 * Every public entry point wraps its file I/O in `runCatching` (see [log]'s kdoc for why) so a
 * full disk, a concurrent-write hiccup, or any other I/O failure here can never crash or block
 * the real dictation/cleanup path this is only ever meant to observe.
 */
object BenchmarkLogger {

    private const val FILE_NAME = "benchmark_log.jsonl"

    /**
     * All file I/O ([log]'s append + [rotateIfNeeded]'s up-to-[ROTATE_AT_BYTES] read/rewrite)
     * runs here instead of on the caller's thread (M1 audit, 2026-08-26): finishInjection calls
     * [log] on the MAIN thread, and a rotation there synchronously read 3MB and rewrote the file
     * mid-injection. Logging is fire-and-forget, so callers never need the result -- but write
     * ORDER matters for a line-oriented log, which is why this is a single thread and not a
     * pool: submissions execute strictly in submission order. Daemon so a lingering queued write
     * can never hold the process alive.
     */
    private val ioExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "BenchmarkLogger-io").apply { isDaemon = true }
    }

    /** Once the log file exceeds this size, it's rotated down to [KEEP_BYTES_AFTER_ROTATION] of
     *  its newest (tail) content rather than growing unbounded across many real-world sessions. */
    const val ROTATE_AT_BYTES = 3 * 1024 * 1024L

    /** How much of the file (from the end, i.e. newest entries) survives a rotation. Comfortably
     *  under [ROTATE_AT_BYTES] so a rotation doesn't just immediately re-trigger on the next line. */
    const val KEEP_BYTES_AFTER_ROTATION = 2 * 1024 * 1024L

    // Monotonically increasing fallback correlation id for call sites with no existing per-
    // dictation identifier to reuse. Callers that already have one (e.g. WhisperAccessibilityService's
    // per-dictation `token`) should pass that instead so a transcription line and its cleanup line
    // share the same correlationId.
    private val counter = AtomicLong(0)

    /** Generates a fallback correlationId. Prefer reusing an existing per-dictation identifier
     *  (e.g. the `token: Int` already threaded through WhisperAccessibilityService) over calling
     *  this, so a single dictation's transcription and cleanup log lines correlate. */
    fun nextCorrelationId(): String = "bm-${System.currentTimeMillis()}-${counter.incrementAndGet()}"

    /**
     * Appends one JSONL line describing a completed dictation's transcription and/or cleanup
     * outcome. Either [transcription] or [cleanup] (or both) may be null -- e.g. a pure local
     * flow that never ran cleanup, or a cleanup-only call site that has no transcription
     * timing of its own to report.
     *
     * All file I/O is wrapped in `runCatching`: this is a diagnostics-only side channel for
     * later analysis, and must never be allowed to crash or block Trevor's actual dictation --
     * a full disk or a transient I/O error here should be silently swallowed, not surfaced.
     * Since M1 the I/O also runs asynchronously on [ioExecutor], so a caller on the main thread
     * (finishInjection's pipeline line) pays only for building the JSON line, never for the
     * append or a 3MB rotation. Timestamp and line content are captured synchronously at call
     * time; only the disk write is deferred.
     */
    fun log(
        context: Context,
        correlationId: String,
        transcription: BenchmarkStage? = null,
        cleanup: BenchmarkStage? = null,
        rawTextLength: Int? = null,
        cleanedTextLength: Int? = null,
        pipeline: PipelineStage? = null,
        cloudLive: CloudLiveStage? = null,
        localBench: LocalBenchStage? = null,
    ) {
        runCatching {
            val line = buildLine(
                timestamp = System.currentTimeMillis(),
                correlationId = correlationId,
                transcription = transcription,
                cleanup = cleanup,
                rawTextLength = rawTextLength,
                cleanedTextLength = cleanedTextLength,
                pipeline = pipeline,
                cloudLive = cloudLive,
                localBench = localBench,
            )
            val file = logFile(context)
            ioExecutor.execute {
                runCatching {
                    rotateIfNeeded(file)
                    file.appendText(line + "\n")
                }
            }
        }
    }

    /** Absolute on-device path of the log file, e.g. for the Diagnostics screen's share action. */
    fun logFile(context: Context): File = File(context.filesDir, FILE_NAME)

    /** Pure JSONL-line construction, split out from [log] so it's directly unit-testable without
     *  a real [Context]/filesystem. */
    fun buildLine(
        timestamp: Long,
        correlationId: String,
        transcription: BenchmarkStage?,
        cleanup: BenchmarkStage?,
        rawTextLength: Int?,
        cleanedTextLength: Int?,
        pipeline: PipelineStage? = null,
        cloudLive: CloudLiveStage? = null,
        localBench: LocalBenchStage? = null,
    ): String {
        val root = JSONObject()
        root.put("timestamp", timestamp)
        root.put("correlationId", correlationId)
        root.put("transcription", transcription?.toJson() ?: JSONObject.NULL)
        root.put("cleanup", cleanup?.toJson() ?: JSONObject.NULL)
        root.put("rawTextLength", rawTextLength ?: JSONObject.NULL)
        root.put("cleanedTextLength", cleanedTextLength ?: JSONObject.NULL)
        // Additive (#115): older consumers that don't know this key simply never look at it;
        // JSONObject.NULL (not an omitted key) mirrors transcription/cleanup's existing
        // null-vs-missing convention above so every line has a stable, predictable key set.
        root.put("pipeline", pipeline?.toJson() ?: JSONObject.NULL)
        // Additive (#233 item 10), same convention again: a live attempt is rare (opt-in, and
        // only on the IME host), so the overwhelming majority of lines carry a null here.
        root.put("cloudLive", cloudLive?.toJson() ?: JSONObject.NULL)
        // Bench-only: omitted completely when null so production lines remain byte-identical to 1.1.1.
        if (localBench != null) root.put("localBench", localBench.toJson())
        return root.toString()
    }

    private fun BenchmarkStage.toJson(): JSONObject = JSONObject()
        .put("provider", provider)
        .put("model", model)
        .put("latencyMs", latencyMs)
        .put("success", success)
        .put("compressedUpload", compressedUpload ?: JSONObject.NULL)
        // Additive (#138), same null-vs-missing convention as the keys above so the 910 existing
        // records stay parseable by any consumer that doesn't know this key.
        .put("error", JSONObject.NULL)

    private fun PipelineStage.toJson(): JSONObject = JSONObject()
        .put("stopToDrainMs", stopToDrainMs ?: JSONObject.NULL)
        .put("injectionAttemptMs", injectionAttemptMs ?: JSONObject.NULL)
        .put("injectMethod", injectMethod ?: JSONObject.NULL)
        .put("totalMs", totalMs ?: JSONObject.NULL)
        .put("route", route?.name ?: JSONObject.NULL)
        .put("outcome", outcome?.name ?: JSONObject.NULL)
        .put("stopOrigin", stopOrigin?.name ?: JSONObject.NULL)
        .put("lastAudioOffsetMs", lastAudioOffsetMs ?: JSONObject.NULL)
        .put("recognitionDoneMs", recognitionDoneMs ?: JSONObject.NULL)
        .put("cleanupDoneMs", cleanupDoneMs ?: JSONObject.NULL)
        .put("transportDoneMs", transportDoneMs ?: JSONObject.NULL)
        .put("destinationChangedMs", destinationChangedMs ?: JSONObject.NULL)
        .put("destinationPreDrawMs", destinationPreDrawMs ?: JSONObject.NULL)
        .put("previewDwellMs", previewDwellMs ?: JSONObject.NULL)
        .put("terminalMs", terminalMs ?: JSONObject.NULL)
        .put("localModelReadyMs", localModelReadyMs ?: JSONObject.NULL)
        .put("localModelLoadLockMs", localModelLoadLockMs ?: JSONObject.NULL)
        .put("localRecognizerReadLockMs", localRecognizerReadLockMs ?: JSONObject.NULL)
        .put("localVadSetupMs", localVadSetupMs ?: JSONObject.NULL)
        .put("localPcmAndVadMs", localPcmAndVadMs ?: JSONObject.NULL)
        .put("localDecodeMs", localDecodeMs ?: JSONObject.NULL)
        .put("cleanupStartMs", cleanupStartMs ?: JSONObject.NULL)

    private fun CloudLiveStage.toJson(): JSONObject = JSONObject()
        .put("outcome", outcome)
        .put("fellBackToBatch", fellBackToBatch)
        .put("failureReason", failureReason ?: JSONObject.NULL)
        .put("setupMs", setupMs ?: JSONObject.NULL)
        .put("firstInterimMs", firstInterimMs ?: JSONObject.NULL)
        .put("endOfAudioToFinalMs", endOfAudioToFinalMs ?: JSONObject.NULL)
        .put("error", JSONObject.NULL)

    private fun LocalBenchStage.toJson(): JSONObject = JSONObject()
        .put("capture", capture?.toJson() ?: JSONObject.NULL)
        .put("incremental", incremental.toJson())

    private fun RecordingEngine.CaptureStats.toJson(): JSONObject = JSONObject()
        .put("sampleRateHz", sampleRateHz)
        .put("bufferSizeBytes", bufferSizeBytes)
        .put("captureDurationMs", captureDurationMs)
        .put("captureToFirstReadMs", captureToFirstReadMs ?: JSONObject.NULL)
        .put("readCalls", readCalls)
        .put("framesRead", framesRead)
        .put("expectedFrames", expectedFrames)
        .put("shortReads", shortReads)
        .put("oddByteReads", oddByteReads)
        .put("zeroReads", zeroReads)
        .put("readErrors", readErrors)
        .put("lastReadErrorCode", lastReadErrorCode ?: JSONObject.NULL)
        .put("readGaps", readGaps)
        .put("gapThresholdMs", gapThresholdMs)
        .put("maxInterReadMs", maxInterReadMs)
        .put("maxOnChunkUs", maxOnChunkUs)
        .put("pcmBytesWritten", pcmBytesWritten)

    private fun IncrementalLocalStage.toJson(): JSONObject = JSONObject()
        .put("enabled", enabled)
        .put("usedIncremental", usedIncremental)
        .put("status", status)
        .put("fallbackTriggered", fallbackTriggered)
        .put("preStopDecodedSegments", preStopDecodedSegments)
        .put("inFlightAtStopSegments", inFlightAtStopSegments)
        .put("postStopDecodedSegments", postStopDecodedSegments)
        .put("totalSegments", totalSegments)
        .put("wastedPreStopDecodedSegments", wastedPreStopDecodedSegments)
        .put("maxQueuedChunks", maxQueuedChunks)
        .put("maxQueuedBytes", maxQueuedBytes)
        .put("preStopDecodeMs", preStopDecodeMs)
        .put("reconcileWaitMs", reconcileWaitMs ?: JSONObject.NULL)

    /** Leaves historical records in place and strips their free-form provider diagnostics on export. */
    internal fun writeExport(input: BufferedReader, output: Writer) {
        input.lineSequence().forEach { line ->
            val row = try {
                JSONObject(line)
            } catch (_: JSONException) {
                return@forEach
            }
            for (key in listOf("transcription", "cleanup", "cloudLive")) {
                row.optJSONObject(key)?.let { if (it.has("error")) it.put("error", JSONObject.NULL) }
            }
            output.write(row.toString())
            output.write("\n")
        }
    }

    internal fun exportFile(context: Context): File {
        val folder = File(context.filesDir, "benchmark_export").apply { mkdirs() }
        val destination = File(folder, FILE_NAME)
        val staging = File.createTempFile("benchmark-", ".tmp", folder)
        try {
            logFile(context).bufferedReader().use { input ->
                staging.bufferedWriter().use { output -> writeExport(input, output) }
            }
            check(staging.renameTo(destination))
            return destination
        } finally {
            staging.delete()
        }
    }

    /** If [file] is at/over [ROTATE_AT_BYTES], truncates it down to its newest
     *  [KEEP_BYTES_AFTER_ROTATION] bytes, dropping any partial first line left over from the
     *  byte-offset cut so every remaining line is still valid, independently parseable JSON. */
    fun rotateIfNeeded(file: File) {
        if (!file.exists() || file.length() < ROTATE_AT_BYTES) return
        val bytes = file.readBytes()
        val tail = bytes.copyOfRange((bytes.size - KEEP_BYTES_AFTER_ROTATION).coerceAtLeast(0).toInt(), bytes.size)
        val text = String(tail, Charsets.UTF_8)
        val firstNewline = text.indexOf('\n')
        val trimmed = if (firstNewline >= 0 && firstNewline < text.length - 1) text.substring(firstNewline + 1) else text
        file.writeText(trimmed)
    }
}
