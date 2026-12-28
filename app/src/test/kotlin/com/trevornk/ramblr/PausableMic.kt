package com.trevornk.ramblr

import android.media.AudioRecord
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import org.robolectric.shadows.ShadowAudioRecord

/**
 * #474 test mic: the real [RecordingEngine] over Robolectric's AudioRecord shadow. Every sample is
 * stamped with [marker], so a test can prove which moments ended up in the recording.
 */
internal class PausableMic {
    companion object { const val CHUNK = 640 }

    /** Value of every byte captured right now. */
    @Volatile var marker: Byte = 1
    /** One-shot byte value handed to the next non-blocking (pre-pause tail) read. */
    @Volatile var bufferedTail: Byte? = null
    /** Makes blocking reads return this instead of audio (e.g. a dead-object error). */
    @Volatile var readError: Int? = null
    @Volatile var failOpen = false
    val reads = AtomicInteger(0)
    val recorders = CopyOnWriteArrayList<AudioRecord>()
    val clockMs = AtomicLong(1_000_000)

    fun install() {
        ShadowAudioRecord.setSource(object : ShadowAudioRecord.AudioRecordSource {
            override fun readInByteArray(data: ByteArray, offset: Int, size: Int, blocking: Boolean): Int {
                if (!blocking) {
                    val tail = bufferedTail ?: return 0
                    bufferedTail = null
                    data.fill(tail, offset, offset + CHUNK)
                    return CHUNK
                }
                Thread.sleep(3)
                reads.incrementAndGet()
                readError?.let { return it }
                data.fill(marker, offset, offset + CHUNK)
                return CHUNK
            }
        })
    }

    fun engine(
        cacheDir: File,
        stateMachine: RecordingStateMachine,
        onBeforeFinished: (() -> Unit)? = null,
    ): RecordingEngine =
        object : RecordingEngine(cacheDir, stateMachine) {
            override fun openRecorder(bufSize: Int): AudioRecord? =
                if (failOpen) null else super.openRecorder(bufSize)?.also { recorders += it }
            override fun nowMs(): Long = clockMs.get()
            override fun start(onFinished: (Result) -> Unit, onChunk: (ByteArray, Int) -> Unit): Boolean =
                super.start(
                    onFinished = { result ->
                        onBeforeFinished?.invoke()
                        onFinished(result)
                    },
                    onChunk = onChunk,
                )
        }

    fun awaitReads(more: Int = 3) {
        val target = reads.get() + more
        val deadline = System.currentTimeMillis() + 5_000
        while (reads.get() < target) {
            check(System.currentTimeMillis() < deadline) { "mic not being read" }
            Thread.sleep(2)
        }
    }
}

/** Collapses a PCM byte stream into its runs of marker values: [1,1,3,3] -> [1,3]. */
internal fun ByteArray.markers(): List<Int> =
    fold(mutableListOf<Int>()) { runs, b -> runs.apply { if (lastOrNull() != b.toInt()) add(b.toInt()) } }
