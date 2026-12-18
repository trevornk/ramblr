package com.trevornk.ramblr

import android.net.ConnectivityManager
import android.os.SystemClock
import android.util.AtomicFile
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.json.JSONObject
import org.junit.Test
import org.junit.runner.RunWith
import java.io.DataInputStream
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.util.UUID
import kotlin.math.PI
import kotlin.math.sin

/**
 * #434 instrumented file benchmark. Stage non-personal fixtures in the target app's
 * filesDir/offline434 and invoke this class with AndroidJUnitRunner, without runner arguments.
 * plan.tsv is headerless and supplies the pre-shuffled clip order and alternating first arms.
 * Model files and SHA256SUMS come from the host-verified pinned archive named below.
 */
@RunWith(AndroidJUnit4::class)
class PairedOfflineFileBenchmark {
    @Test
    fun benchmarkDecode() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val root = context.filesDir.canonicalFile.child("offline434")
        check(root.isDirectory) { "Stage the offline434 fixture directory first" }
        val metadataFile = AtomicFile(root.child("metadata.json"))
        val processors = Runtime.getRuntime().availableProcessors()
        val arms = mapOf(
            Arm.A to ArmRun(LocalTranscriptionThreads.defaultForAvailableProcessors(processors), "hardware_default"),
            Arm.B to ArmRun(CONFIGURED_THREADS, "configured"),
        )
        val runId = UUID.randomUUID().toString()
        val metadata = JSONObject()
            .put("schemaVersion", SCHEMA_VERSION)
            .put("runId", runId)
            .put("status", "running")
            .put("startedAtEpochMs", System.currentTimeMillis())
            .put("appVersionCode", BuildConfig.VERSION_CODE)
            .put("appVersionName", BuildConfig.VERSION_NAME)
            .put("processArch", System.getProperty("os.arch"))
            .put("availableProcessors", processors)
            .put("sampleRateHz", SAMPLE_RATE)
            .put("pcmFormat", "s16le_mono")
            .put("modelId", MODEL_ID)
            .put("pinnedArchiveSha256", ARCHIVE_SHA256)
            .put("pipeline", "raw")
            .put("cleanup", false)
            .put("editor", false)
        val armMetadata = JSONObject()
        arms.forEach { (arm, run) -> armMetadata.put(arm.name, run.metadata) }
        metadata.put("arms", armMetadata)
        var phase = "setup"
        fun checkpoint(next: String) {
            phase = next
            metadata.put("phase", phase)
            writeMetadata(metadataFile, metadata)
        }
        checkpoint("setup")

        val connectivity = context.getSystemService(ConnectivityManager::class.java)
        fun checkOffline(location: String) {
            val active = checkNotNull(connectivity).activeNetwork != null
            metadata.put("lastNetworkCheck", location).put("activeNetwork", active)
            check(!active) { "Active Android network at $location" }
        }

        val execution = runCatching {
            FileOutputStream(root.child("results.jsonl")).use { output ->
                checkOffline("before")
                metadata.put("offlineAtStart", true)
                metadata.put("rssBeforeKiB", rssKiB())
                check(arms.getValue(Arm.A).threads != arms.getValue(Arm.B).threads) {
                    "The hardware default and configured thread counts must differ"
                }
                val planBytes = root.child("plan.tsv").readBounded(MAX_PLAN_BYTES)
                val plan = parsePlan(planBytes)
                metadata.put("planSha256", planBytes.sha256())
                    .put("plannedClips", plan.size)
                    .put("plannedAttempts", 2 * plan.size)
                checkpoint("validateModel")
                val modelDir = root.child("model")
                val modelHashes = verifyModelFiles(modelDir)
                metadata.put("modelFileSha256", modelHashes)

                checkpoint("initializeNativeLibrary")
                val nativeStart = SystemClock.elapsedRealtimeNanos()
                try {
                    SherpaOfflineFileDecoder.initializeNativeLibrary()
                } finally {
                    metadata.put("nativeLibraryInitNs", SystemClock.elapsedRealtimeNanos() - nativeStart)
                }
                metadata.put("rssAfterNativeLibraryInitKiB", rssKiB())

                val warmup = FloatArray(2 * SAMPLE_RATE) { i ->
                    (0.1 * sin(2 * PI * 440 * i / SAMPLE_RATE)).toFloat()
                }
                fun openArm(arm: Arm): SherpaOfflineFileDecoder {
                    checkpoint("load${arm.name}")
                    return arms.getValue(arm).open(modelDir)
                }
                fun prime(arm: Arm, decoder: SherpaOfflineFileDecoder) {
                    checkpoint("prime${arm.name}")
                    checkOffline("prime${arm.name}")
                    val result = decoder.decode(warmup, SAMPLE_RATE)
                    val armInfo = arms.getValue(arm).metadata
                    armInfo.put("primeDecodeNs", result.decodeNs ?: JSONObject.NULL)
                        .put("primeStartToResultNs", result.startToResultNs ?: JSONObject.NULL)
                    result.error?.let { throw it }
                    check(result.text != null) { "Missing prime result for arm ${arm.name}" }
                    armInfo.put("rssAfterPrimeKiB", rssKiB())
                }

                openArm(Arm.A).use { a ->
                    arms.getValue(Arm.A).metadata.put("rssAfterLoadKiB", rssKiB())
                    prime(Arm.A, a)
                    openArm(Arm.B).use { b ->
                        arms.getValue(Arm.B).metadata.put("rssAfterLoadKiB", rssKiB())
                        prime(Arm.B, b)
                        checkpoint("measure")
                        runPairs(root.child("pcm"), plan, arms, mapOf(Arm.A to a, Arm.B to b), runId, output) {
                            checkOffline("pair${it}")
                            metadata.put("offlinePairsChecked", it)
                        }
                    }
                }
                check(arms.values.all { it.attempts == plan.size && it.absent == 0 }) {
                    "Incomplete paired results or absent recognizer results"
                }
            }
        }
        val endNetwork = runCatching { checkOffline("after") }
        metadata.put("offlineAtEnd", endNetwork.isSuccess)
        endNetwork.exceptionOrNull()?.let { metadata.put("endNetworkError", it.toJson("checkNetwork")) }
        val endRss = runCatching { rssKiB() }
        endRss.getOrNull()?.let { metadata.put("rssAfterKiB", it) }
        val failure = execution.exceptionOrNull() ?: endNetwork.exceptionOrNull() ?: endRss.exceptionOrNull()
        val counts = JSONObject()
        arms.forEach { (arm, run) -> counts.put(arm.name, run.counts()) }
        metadata.put("counts", counts)
            .put("finishedAtEpochMs", System.currentTimeMillis())
            .put("status", if (failure == null) "complete" else "failed")
        if (failure != null) {
            val failurePhase = when {
                execution.isFailure -> phase
                endNetwork.isFailure -> "checkNetwork"
                else -> "readRss"
            }
            metadata.put("error", failure.toJson(failurePhase))
        }
        writeMetadata(metadataFile, metadata)
        failure?.let { throw it }
    }

    private fun runPairs(
        pcmDir: File,
        plan: List<Clip>,
        arms: Map<Arm, ArmRun>,
        decoders: Map<Arm, SherpaOfflineFileDecoder>,
        runId: String,
        output: FileOutputStream,
        beforePair: (Int) -> Unit,
    ) {
        plan.forEachIndexed { index, clip ->
            val clipOrdinal = index + 1
            beforePair(clipOrdinal)
            val input = runCatching { readPcm(pcmDir, clip) }
            val samples = input.getOrNull()
            val inputAllZero = samples?.all { it == 0f }
            listOf(clip.first, clip.first.other).forEachIndexed { position, arm ->
                val run = arms.getValue(arm)
                val result = input.fold(
                    onSuccess = { decoders.getValue(arm).decode(it, SAMPLE_RATE) },
                    onFailure = { FileDecodeResult(errorStage = "readPcm", error = it) },
                )
                val status = when {
                    result.error != null -> "failed"
                    result.text == null -> "absent"
                    result.text.isBlank() -> "silence"
                    else -> "nonempty"
                }
                val entry = JSONObject()
                    .put("schemaVersion", SCHEMA_VERSION)
                    .put("runId", runId)
                    .put("attemptOrdinal", 2 * index + position + 1)
                    .put("clipOrdinal", clipOrdinal)
                    .put("pairPosition", position + 1)
                    .put("clipId", clip.id)
                    .put("pcmSha256", clip.sha256)
                    .put("sampleCount", samples?.size ?: JSONObject.NULL)
                    .put("inputAllZero", inputAllZero ?: JSONObject.NULL)
                    .put("arm", arm.name)
                    .put("threads", run.threads)
                    .put("modelLoadNs", run.metadata.getLong("modelLoadNs"))
                    .put("pipeline", "raw")
                    .put("cleanup", false)
                    .put("editor", false)
                    .put("status", status)
                    .put("text", result.text ?: JSONObject.NULL)
                    .put("decodeNs", result.decodeNs ?: JSONObject.NULL)
                    .put("startToResultNs", result.startToResultNs ?: JSONObject.NULL)
                    .put("errorStage", result.errorStage ?: JSONObject.NULL)
                    .put("error", result.error?.toJson(result.errorStage) ?: JSONObject.NULL)
                output.write((entry.toString() + "\n").toByteArray(Charsets.UTF_8))
                output.fd.sync()
                run.attempts++
                when (status) {
                    "nonempty" -> run.nonempty++
                    "silence" -> run.silence++
                    "failed" -> {
                        run.failed++
                        run.absent++
                    }
                    else -> run.absent++
                }
            }
        }
    }

    private fun parsePlan(bytes: ByteArray): List<Clip> {
        val usedIds = HashSet<String>()
        val clips = bytes.toString(Charsets.UTF_8).lineSequence().toMutableList()
        if (clips.lastOrNull() == "") clips.removeAt(clips.lastIndex)
        require(clips.size in MIN_CLIPS..MAX_CLIPS) { "Plan must contain $MIN_CLIPS–$MAX_CLIPS clips" }
        var previousFirst: Arm? = null
        return clips.mapIndexed { index, line ->
            val fields = line.split('\t')
            val row = index + 1
            require(fields.size == 3 && CLIP_ID.matches(fields[0]) && SHA256.matches(fields[1])) {
                "Invalid plan row $row"
            }
            require(usedIds.add(fields[0])) { "Duplicate clip ID at plan row $row" }
            val first = when (fields[2]) {
                "A" -> Arm.A
                "B" -> Arm.B
                else -> error("Invalid first arm at plan row $row")
            }
            require(first != previousFirst) {
                "First arms must alternate at plan row $row"
            }
            previousFirst = first
            Clip(fields[0], fields[1].lowercase(), first)
        }
    }

    private fun readPcm(pcmDir: File, clip: Clip): FloatArray {
        val bytes = pcmDir.child("${clip.id}.pcm").readBounded(MAX_PCM_BYTES)
        require(bytes.size % 2 == 0) { "PCM size must be a multiple of two bytes" }
        require(bytes.sha256() == clip.sha256) { "PCM SHA-256 mismatch" }
        val pcm = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
        return FloatArray(pcm.remaining()) { pcm.get() / 32768f }
    }

    private fun verifyModelFiles(dir: File): JSONObject {
        val expected = mutableMapOf<String, String>()
        val manifest = dir.child("SHA256SUMS").readBounded(1024).toString(Charsets.UTF_8)
        for (line in manifest.trimEnd('\r', '\n').lineSequence()) {
            val match = MODEL_DIGEST_LINE.matchEntire(line) ?: error("Invalid model SHA256SUMS line")
            val (digest, filename) = match.destructured
            require(expected.put(filename, digest.lowercase()) == null) { "Duplicate model checksum" }
        }
        require(expected.keys == MODEL_FILES) { "SHA256SUMS must cover the four pinned model files" }
        return JSONObject().also { hashes ->
            for ((filename, digest) in expected) {
                val file = dir.child(filename)
                require(file.isFile && file.length() > 0) { "Missing model file $filename" }
                val sha = MessageDigest.getInstance("SHA-256")
                file.inputStream().use { input ->
                    val buffer = ByteArray(64 * 1024)
                    var count = input.read(buffer)
                    while (count != -1) {
                        sha.update(buffer, 0, count)
                        count = input.read(buffer)
                    }
                }
                val actual = sha.digest().hex()
                require(actual == digest) { "Model checksum mismatch for $filename" }
                hashes.put(filename, actual)
            }
        }
    }

    private class ArmRun(val threads: Int, threadSource: String) {
        val metadata = JSONObject().put("threads", threads).put("threadSource", threadSource)
        var attempts = 0
        var nonempty = 0
        var silence = 0
        var absent = 0
        var failed = 0

        fun counts() = JSONObject().put("attempts", attempts)
            .put("nonempty", nonempty).put("silence", silence).put("absent", absent).put("failed", failed)

        fun open(dir: File): SherpaOfflineFileDecoder {
            val config = checkNotNull(LocalTranscriber.detectModelConfig(dir, threads))
            val model = config.modelConfig
            check(model.modelType == "nemo_transducer" && model.provider == "cpu" && model.numThreads == threads)
            check(model.transducer.encoder == File(dir, "encoder.int8.onnx").path &&
                model.transducer.decoder == File(dir, "decoder.int8.onnx").path &&
                model.transducer.joiner == File(dir, "joiner.int8.onnx").path &&
                model.tokens == File(dir, "tokens.txt").path) { "Unexpected Parakeet model config" }
            val start = SystemClock.elapsedRealtimeNanos()
            return try {
                SherpaOfflineFileDecoder(config)
            } finally {
                metadata.put("modelLoadNs", SystemClock.elapsedRealtimeNanos() - start)
            }
        }
    }

    private enum class Arm {
        A, B;
        val other: Arm get() = if (this == A) B else A
    }

    private data class Clip(val id: String, val sha256: String, val first: Arm)

    private companion object {
        const val SCHEMA_VERSION = 1
        const val MODEL_ID = "sherpa-onnx-nemo-parakeet-tdt-0.6b-v3-int8"
        // #421 app catalog re-pin, December 2026. The host verifies this digest before extracting.
        const val ARCHIVE_SHA256 = "a2bc508667e1016024d4a335627c1f3d866a0b9e70a2279fed299b18e756e3d1"
        val MODEL_FILES = setOf("encoder.int8.onnx", "decoder.int8.onnx", "joiner.int8.onnx", "tokens.txt")
        val MODEL_DIGEST_LINE = Regex("([0-9a-fA-F]{64}) [ *]([a-z0-9.]+)")
        const val CONFIGURED_THREADS = 2
        const val SAMPLE_RATE = 16_000
        const val MIN_CLIPS = 100
        const val MAX_CLIPS = 256
        const val MAX_PLAN_BYTES = 64 * 1024
        const val MAX_PCM_BYTES = 60 * SAMPLE_RATE * 2
        val CLIP_ID = Regex("[A-Za-z0-9][A-Za-z0-9_.-]{0,127}")
        val SHA256 = Regex("[0-9a-fA-F]{64}")

        fun File.child(name: String): File = File(this, name).also {
            require(it.canonicalFile == it.absoluteFile) { "Fixture paths must stay inside offline434" }
        }

        fun File.readBounded(maxBytes: Int): ByteArray {
            val size = length()
            require(isFile && size in 1L..maxBytes.toLong()) { "Missing file or invalid file size" }
            val bytes = ByteArray(size.toInt())
            DataInputStream(inputStream()).use { input ->
                input.readFully(bytes)
                check(input.read() == -1) { "Fixture size changed while reading" }
            }
            return bytes
        }

        fun ByteArray.sha256(): String = MessageDigest.getInstance("SHA-256").digest(this).hex()

        fun ByteArray.hex(): String = joinToString("") { "%02x".format(it.toInt() and 0xff) }

        fun Throwable.toJson(stage: String?) = JSONObject()
            .put("stage", stage ?: JSONObject.NULL)
            .put("type", javaClass.name)
            .put("message", message ?: JSONObject.NULL)

        fun rssKiB(): Long = File("/proc/self/status").useLines { lines ->
            val rss = lines.first { it.startsWith("VmRSS:") }
            rss.removePrefix("VmRSS:").trim().substringBefore(' ').toLong()
        }

        fun writeMetadata(file: AtomicFile, metadata: JSONObject) {
            val output = file.startWrite()
            try {
                output.write((metadata.toString(2) + "\n").toByteArray(Charsets.UTF_8))
                output.fd.sync()
                file.finishWrite(output)
            } catch (failure: Throwable) {
                file.failWrite(output)
                throw failure
            }
        }
    }
}
