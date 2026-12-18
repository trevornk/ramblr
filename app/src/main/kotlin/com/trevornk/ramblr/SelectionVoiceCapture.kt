package com.trevornk.ramblr

import android.content.Context
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.SystemClock
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

/** One take. Only its worker owns the recorder and can relinquish its lease. */
internal class SelectionVoiceCapture(
    private val context: Context,
) {
    private val stopRequested = AtomicBoolean()
    private val canceled = AtomicBoolean()

    fun stop() { stopRequested.set(true) }

    fun cancel() {
        canceled.set(true)
        stop()
    }

    fun start(
        onListening: () -> Unit,
        onDecoding: () -> Unit,
        onComplete: (Result) -> Unit,
    ) {
        thread(name = "selection-voice", isDaemon = true) {
            val result = try {
                take(onListening, onDecoding)
            } catch (_: SecurityException) {
                Result.Failed(R.string.selection_voice_permission)
            } catch (_: Exception) {
                Result.Failed(R.string.selection_voice_capture_failed)
            } catch (_: LinkageError) {
                Result.Failed(R.string.selection_voice_model_failed)
            }
            if (!canceled.get() && result != null) onComplete(result)
        }
    }

    private fun take(onListening: () -> Unit, onDecoding: () -> Unit): Result? {
        val installed = LocalTranscriber.availableModels(context)
        val selected = context.getSharedPreferences("ramblr", Context.MODE_PRIVATE)
            .getString("model_name", "").orEmpty()
        val model = (if (selected.isBlank()) installed.firstOrNull() else selected.takeIf { it in installed })
            ?: return Result.Failed(R.string.selection_voice_model_missing)
        if (canceled.get()) return null

        val lease = ProcessDictationSessionLeaseRegistry.tryAcquire()
            ?: return Result.Failed(R.string.selection_voice_mic_busy)
        try {
            val audio = FloatArray(SAMPLE_RATE * MAX_SECONDS)
            return try {
                val count = record(audio, onListening)
                if (canceled.get()) return null
                if (count < SAMPLE_RATE / 4) return Result.Failed(R.string.selection_voice_no_speech)
                if (audio.none { it > 0.005f || it < -0.005f }) {
                    return Result.Failed(R.string.selection_voice_no_speech)
                }
                onDecoding()
                decode(model, audio, count)
            } finally {
                audio.fill(0f)
            }
        } finally {
            // Decode also holds the lease. A canceled native call may still be draining, and a
            // new take must not start a second selection recognizer while it does.
            ProcessDictationSessionLeaseRegistry.release(lease)
        }
    }

    private fun record(audio: FloatArray, onListening: () -> Unit): Int {
        if (stopRequested.get()) return 0
        val channel = AudioFormat.CHANNEL_IN_MONO
        val encoding = AudioFormat.ENCODING_PCM_16BIT
        val minimumBytes = AudioRecord.getMinBufferSize(SAMPLE_RATE, channel, encoding)
        check(minimumBytes > 0)
        val chunk = ShortArray(320)
        val recorder = AudioRecord(
            MediaRecorder.AudioSource.VOICE_RECOGNITION,
            SAMPLE_RATE, channel, encoding, maxOf(minimumBytes, chunk.size * 4),
        )
        try {
            check(recorder.state == AudioRecord.STATE_INITIALIZED)
            if (stopRequested.get()) return 0
            recorder.startRecording()
            check(recorder.recordingState == AudioRecord.RECORDSTATE_RECORDING)
            onListening()
            val deadline = SystemClock.elapsedRealtime() + MAX_SECONDS * 1000L
            var count = 0
            while (!stopRequested.get() && count < audio.size && SystemClock.elapsedRealtime() < deadline) {
                val size = recorder.read(chunk, 0, minOf(chunk.size, audio.size - count), AudioRecord.READ_NON_BLOCKING)
                check(size >= 0)
                if (size == 0) SystemClock.sleep(10)
                repeat(size) { audio[count++] = chunk[it] / 32768f }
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

    private fun decode(model: String, audio: FloatArray, count: Int): Result {
        val samples = if (count == audio.size) audio else audio.copyOf(count)
        try {
            val transcriber = LocalTranscriber.create(context, model)
                ?: return Result.Failed(R.string.selection_voice_model_failed)
            val instruction = try {
                if (canceled.get()) return Result.Failed(R.string.selection_voice_no_speech)
                transcriber.transcribe(samples, SAMPLE_RATE)
            } finally {
                transcriber.release()
            }
            return if (instruction.isBlank()) Result.Failed(R.string.selection_voice_no_speech)
            else Result.Transcribed(instruction)
        } catch (_: Exception) {
            return Result.Failed(R.string.selection_voice_model_failed)
        } finally {
            samples.fill(0f)
        }
    }

    sealed interface Result {
        data class Transcribed(val instruction: String) : Result
        data class Failed(val message: Int) : Result
    }

    private companion object {
        const val SAMPLE_RATE = 16_000
        const val MAX_SECONDS = 8
    }
}
