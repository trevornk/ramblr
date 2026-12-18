package com.trevornk.ramblr

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

/** A bounded in-memory take. The worker owns both the recorder and the recognizer. */
internal class OnboardingSampleCapture(private val context: Context, private val model: Model) {
    private val canceled = AtomicBoolean()

    fun cancel() { canceled.set(true) }

    fun start(onComplete: (String?) -> Unit) {
        thread(name = "onboarding-sample", isDaemon = true) {
            val transcript = try {
                captureAndDecode()
            } catch (_: Exception) {
                null
            } catch (_: LinkageError) {
                null
            }
            Handler(Looper.getMainLooper()).post {
                if (!canceled.get()) onComplete(transcript)
            }
        }
    }

    private fun captureAndDecode(): String? {
        if (canceled.get() || !OnboardingGuidedExample.hasMicPermission(context) ||
            LocalTranscriber.modelFiles(context, model) != LocalTranscriber.ModelFiles.READY
        ) return null
        val lease = ProcessDictationSessionLeaseRegistry.tryAcquire() ?: return null
        try {
            val samples = FloatArray(SAMPLE_RATE * MAX_SECONDS)
            try {
                val count = record(samples)
                if (canceled.get() || count < SAMPLE_RATE / 4 ||
                    samples.none { it > 0.005f || it < -0.005f }
                ) return null

                val recorded = samples.copyOf(count)
                try {
                    val recognizer = LocalTranscriber.create(context, model.archive) ?: return null
                    return try {
                        if (canceled.get()) null else recognizer.transcribe(recorded, SAMPLE_RATE)
                    } finally {
                        recognizer.release()
                    }
                } finally {
                    recorded.fill(0f)
                }
            } finally {
                samples.fill(0f)
            }
        } finally {
            ProcessDictationSessionLeaseRegistry.release(lease)
        }
    }

    @SuppressLint("MissingPermission") // Checked directly before acquiring the take.
    private fun record(samples: FloatArray): Int {
        val channel = AudioFormat.CHANNEL_IN_MONO
        val encoding = AudioFormat.ENCODING_PCM_16BIT
        val minimum = AudioRecord.getMinBufferSize(SAMPLE_RATE, channel, encoding)
        if (minimum <= 0 || canceled.get()) return 0
        val chunk = ShortArray(320)
        val recorder = AudioRecord(
            MediaRecorder.AudioSource.VOICE_RECOGNITION, SAMPLE_RATE, channel, encoding,
            maxOf(minimum, chunk.size * 4),
        )
        try {
            if (recorder.state != AudioRecord.STATE_INITIALIZED || canceled.get()) return 0
            recorder.startRecording()
            if (recorder.recordingState != AudioRecord.RECORDSTATE_RECORDING) return 0
            val deadline = SystemClock.elapsedRealtime() + MAX_SECONDS * 1000
            var count = 0
            while (!canceled.get() && count < samples.size && SystemClock.elapsedRealtime() < deadline) {
                val read = recorder.read(chunk, 0, minOf(chunk.size, samples.size - count), AudioRecord.READ_NON_BLOCKING)
                if (read < 0) return 0
                if (read == 0) SystemClock.sleep(10)
                repeat(read) { samples[count++] = chunk[it] / 32768f }
            }
            return count
        } finally {
            chunk.fill(0)
            try {
                if (recorder.recordingState == AudioRecord.RECORDSTATE_RECORDING) recorder.stop()
            } finally {
                recorder.release()
            }
        }
    }

    private companion object {
        const val SAMPLE_RATE = 16_000
        const val MAX_SECONDS = 4
    }
}
