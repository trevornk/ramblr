package com.trevornk.ramblr

import android.os.SystemClock
import com.k2fsa.sherpa.onnx.OfflineRecognizer
import com.k2fsa.sherpa.onnx.OfflineRecognizerConfig
import com.k2fsa.sherpa.onnx.OfflineRecognizerResult

/** One retained APK-backed sherpa session. Callers own model selection and PCM validation. */
internal class SherpaOfflineFileDecoder(config: OfflineRecognizerConfig) : AutoCloseable {
    private val recognizer = OfflineRecognizer(assetManager = null, config = config)

    companion object {
        fun initializeNativeLibrary() {
            // Run the same class initializer (and System.loadLibrary) used by production.
            val type = OfflineRecognizer::class.java
            Class.forName(type.name, true, type.classLoader)
        }
    }

    fun decode(samples: FloatArray, sampleRate: Int): FileDecodeResult {
        var stage = "createStream"
        var decodeNs: Long? = null
        val start = SystemClock.elapsedRealtimeNanos()
        return runCatching {
            val stream = recognizer.createStream()
            check(stream.ptr != 0L) { "sherpa returned a null stream handle" }
            try {
                stage = "acceptWaveform"
                stream.acceptWaveform(samples, sampleRate)
                stage = "decode"
                val decodeStart = SystemClock.elapsedRealtimeNanos()
                recognizer.decode(stream)
                decodeNs = SystemClock.elapsedRealtimeNanos() - decodeStart
                stage = "getResult"
                // A JNI call can return null even though the Kotlin signature is non-null.
                val result: OfflineRecognizerResult? = recognizer.getResult(stream)
                val text: String? = result?.text
                val outcome = if (text == null) {
                    FileDecodeResult(decodeNs = decodeNs, errorStage = stage)
                } else {
                    FileDecodeResult(text, decodeNs, SystemClock.elapsedRealtimeNanos() - start)
                }
                stage = "releaseStream"
                outcome
            } finally {
                stream.release()
            }
        }.getOrElse { failure ->
            FileDecodeResult(decodeNs = decodeNs, errorStage = stage, error = failure)
        }
    }

    override fun close() = recognizer.release()
}

/** Null text represents result absence. Returned text is preserved as provided by sherpa. */
internal data class FileDecodeResult(
    val text: String? = null,
    val decodeNs: Long? = null,
    val startToResultNs: Long? = null,
    val errorStage: String? = null,
    val error: Throwable? = null,
)
