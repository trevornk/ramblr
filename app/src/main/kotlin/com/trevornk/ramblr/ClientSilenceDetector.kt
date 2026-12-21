package com.trevornk.ramblr

/**
 * Pure decision logic for "another app has silenced our AudioRecord" (#464). When a
 * privacy-sensitive recorder takes the mic, AudioPolicyService silences our client: reads keep
 * returning full-size buffers of all-zero PCM with no error, so without this the engine would
 * "record" silence until the user taps stop.
 *
 * Two signals feed one decision (no Android types, JVM-testable):
 *  - [callbackSilenced]: the `AudioRecordingCallback` verdict (`isClientSilenced`) for our own
 *    session -- `true`/`false` once the platform has reported, `null` if it never has.
 *  - the zero-chunk fallback: a long run of EXACT all-zero PCM chunks (a real mic always has
 *    non-zero noise), measured in AUDIO time (sum of chunk durations), not wall time.
 *
 * Rule: an explicit callback `false` is authoritative and DISABLES the fallback (a hardware
 * mic-mute / privacy toggle also yields zeros but is not client silencing, and we must not
 * misreport it). The fallback only applies while the callback is unknown (`null`). Callback
 * `true` counts as silenced regardless of chunk content.
 *
 * Only SUSTAINED silencing triggers ([SUSTAIN_MS]); a brief silencing that clears first never
 * does. [State.SILENCED] latches once reached. Single-threaded: owned by the reader thread.
 */
class ClientSilenceDetector(
    private val sustainMs: Long = SUSTAIN_MS,
    private val zeroRunSustainAudioMs: Long = ZERO_RUN_SUSTAIN_AUDIO_MS,
) {
    enum class State { CLEAR, PENDING, SILENCED }

    private var callbackSinceMs: Long = -1L
    private var zeroRunAudioMs: Long = 0L
    private var latched = false

    /** True while any silence candidate (callback or zero run) is active. */
    val isPending: Boolean get() = !latched && (callbackSinceMs >= 0L || zeroRunAudioMs > 0L)

    /**
     * @param nowMs monotonic wall clock, used only for the callback signal
     * @param chunkAudioMs duration of the chunk just read (bytes / 32 at 16 kHz mono 16-bit)
     */
    fun update(
        nowMs: Long,
        callbackSilenced: Boolean?,
        chunkAllZero: Boolean,
        chunkAudioMs: Long,
    ): State {
        if (latched) return State.SILENCED

        if (callbackSilenced == true) {
            if (callbackSinceMs < 0L) callbackSinceMs = nowMs
        } else {
            callbackSinceMs = -1L
        }

        // Fallback only while the platform hasn't given an explicit verdict.
        if (callbackSilenced == null && chunkAllZero) {
            zeroRunAudioMs += chunkAudioMs.coerceAtLeast(0L)
        } else {
            zeroRunAudioMs = 0L
        }

        val callbackSustained = callbackSinceMs >= 0L && nowMs - callbackSinceMs >= sustainMs
        val zeroSustained = zeroRunAudioMs >= zeroRunSustainAudioMs
        if (callbackSustained || zeroSustained) {
            latched = true
            return State.SILENCED
        }
        return if (isPending) State.PENDING else State.CLEAR
    }

    companion object {
        /** Continuous client silencing required before dictation is stopped. */
        const val SUSTAIN_MS = 2_000L

        /** Continuous exact-zero audio required for the callback-less fallback (>= [SUSTAIN_MS]). */
        const val ZERO_RUN_SUSTAIN_AUDIO_MS = 2_000L

        /** True when the first [len] bytes are all zero. Cheap word-at-a-time-free scan; no allocation. */
        fun isAllZero(buf: ByteArray, len: Int): Boolean {
            val n = minOf(len, buf.size)
            if (n <= 0) return false
            for (i in 0 until n) if (buf[i].toInt() != 0) return false
            return true
        }
    }
}
