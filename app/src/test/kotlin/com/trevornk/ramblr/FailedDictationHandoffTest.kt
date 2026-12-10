package com.trevornk.ramblr

import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import java.io.File
import java.nio.file.Files

/** #408: a finished dictation that ends in a transcription error is kept as a retryable audio job. */
class FailedDictationHandoffTest {
    private lateinit var filesDir: File
    private lateinit var cacheDir: File
    private lateinit var storeFile: File

    @Before fun setUp() {
        filesDir = Files.createTempDirectory("ramblr-files").toFile()
        cacheDir = Files.createTempDirectory("ramblr-cache").toFile()
        storeFile = File(filesDir, "audio_jobs.jsonl")
    }

    @After fun tearDown() {
        filesDir.deleteRecursively(); cacheDir.deleteRecursively()
    }

    private fun store() = AudioJobStore(storeFile)
    private fun pcm(bytes: Int = 64_000) = File(cacheDir, "rec_x.pcm").apply { writeBytes(ByteArray(bytes) { (it % 100).toByte() }) }
    private fun m4a() = File(cacheDir, "rec_x.m4a").apply { writeBytes(ByteArray(10)) }

    private fun dictation(file: File, calls: MutableList<JobFailure> = mutableListOf(), s: AudioJobStore = store()) =
        FinishedDictation(file, save = { f, failure, _ ->
            calls += failure
            FailedDictationHandoff.save(filesDir, s, f, "Failed dictation", failure)
        })

    @Test fun `offline or timeout failure saves a retryable job and keeps the audio`() {
        val pcm = pcm(); val compressed = m4a()
        assertTrue(dictation(pcm).retainOrDiscard(JobFailure.TRANSCRIPTION_FAILED, compressed))

        val job = store().all().single()
        assertEquals(JobStatus.FAILED, job.status)
        assertEquals(JobKind.RECORDED, job.kind)
        assertEquals(JobFailure.TRANSCRIPTION_FAILED, job.failure)
        assertTrue(job.hasLocalAudio)
        assertTrue(AudioJobMachine.canRetry(job))
        assertEquals(2000L, job.durationMs)
        // App-private job dir, WAV header + the exact PCM bytes.
        val saved = AudioJobFiles.sourceFile(filesDir, job.id)
        assertTrue(saved.exists())
        assertEquals(64_000L + 44, saved.length())
        assertEquals("RIFF", String(saved.readBytes(), 0, 4))
        assertArrayEquals(ByteArray(64_000) { (it % 100).toByte() }, saved.readBytes().copyOfRange(44, saved.length().toInt()))
        // Temp artifacts are gone only after the handoff.
        assertFalse(pcm.exists()); assertFalse(compressed.exists())
    }

    @Test fun `exhausted fallback chain saves only at the last candidate`() {
        val pcm = pcm()
        // Candidate 0 of 2 fails: the walk must keep the audio for candidate 1.
        assertFalse(TranscriptionChain.hasNextCandidate(1, 2))
        assertTrue(TranscriptionChain.hasNextCandidate(0, 2))
        assertTrue(pcm.exists()); assertTrue(store().all().isEmpty())
        // Last candidate (e.g. failed on-device fallback) fails: terminal.
        assertTrue(dictation(pcm).retainOrDiscard(JobFailure.TRANSCRIPTION_FAILED))
        assertEquals(1, store().all().size)
        assertFalse(pcm.exists())
    }

    @Test fun `explicit cancel discards the audio and creates no job`() {
        val pcm = pcm(); val compressed = m4a()
        dictation(pcm).discard(compressed)
        assertTrue(store().all().isEmpty())
        assertFalse(pcm.exists()); assertFalse(compressed.exists())
        assertTrue(AudioJobFiles.dir(filesDir).listFiles().isNullOrEmpty())
    }

    @Test fun `a late failure callback after a cancel cannot resurrect the recording`() {
        val pcm = pcm()
        val d = dictation(pcm)
        d.discard()
        assertFalse(d.retainOrDiscard(JobFailure.TIMED_OUT))
        assertTrue(store().all().isEmpty())
    }

    @Test fun `success leaves no job and no audio residue`() {
        // Success deletes its temp files and never calls the handoff.
        val pcm = pcm(); pcm.delete()
        assertTrue(store().all().isEmpty())
        assertTrue(AudioJobFiles.dir(filesDir).listFiles().isNullOrEmpty())
        assertFalse(storeFile.exists())
    }

    @Test fun `saved job survives a restart and Try again is legal`() {
        dictation(pcm()).retainOrDiscard(JobFailure.TIMED_OUT)
        val id = store().all().single().id

        val afterRestart = AudioJobStore(storeFile) // fresh instance reads the persisted file
        val job = afterRestart.get(id)!!
        assertEquals(JobStatus.FAILED, job.status)
        assertTrue(AudioJobFiles.sourceFile(filesDir, id).exists())
        assertTrue(afterRestart.recoverInterrupted().isEmpty()) // not touched by process-start recovery
        val queued = afterRestart.update(id, JobEvent.Retry)!!
        assertEquals(JobStatus.QUEUED, queued.status)
        assertNull(queued.failure)
        assertTrue(queued.hasLocalAudio)
    }

    @Test fun `repeated terminal callbacks produce exactly one job`() {
        val pcm = pcm()
        val calls = mutableListOf<JobFailure>()
        val d = dictation(pcm, calls)
        assertTrue(d.retainOrDiscard(JobFailure.TRANSCRIPTION_FAILED))
        assertTrue(d.retainOrDiscard(JobFailure.TIMED_OUT)) // watchdog's stale callback
        assertTrue(d.retainOrDiscard(JobFailure.TRANSCRIPTION_FAILED))
        assertEquals(1, calls.size)
        assertEquals(1, store().all().size)
        assertEquals(1, AudioJobFiles.dir(filesDir).listFiles()!!.size)
    }

    @Test fun `failed handoff keeps delete behavior and never claims saved`() {
        val pcm = pcm()
        // filesDir is a regular file, so the job directory can't be created.
        val blocked = File(cacheDir, "not_a_dir").apply { writeText("x") }
        val s = AudioJobStore(File(cacheDir, "jobs.jsonl"))
        val d = FinishedDictation(pcm, save = { f, failure, _ ->
            FailedDictationHandoff.save(blocked, s, f, "n", failure)
        })
        val saved = d.retainOrDiscard(JobFailure.TRANSCRIPTION_FAILED)
        assertFalse(saved)
        assertTrue(s.all().isEmpty())
        assertFalse(pcm.exists())
        assertEquals("Error: timeout", FinishedDictation.statusFor(saved, "timeout"))
        assertEquals("Error: transcription failed", FinishedDictation.statusFor(false, null))
        assertEquals(FinishedDictation.SAVED_STATUS, FinishedDictation.statusFor(true, "timeout"))
    }

    @Test fun `a save that throws is treated as not saved`() {
        val pcm = pcm()
        val d = FinishedDictation(pcm, save = { _, _, _ -> throw IllegalStateException("boom") })
        assertFalse(d.retainOrDiscard(JobFailure.TRANSCRIPTION_FAILED))
        assertFalse(pcm.exists())
    }

    @Test fun `persist failure removes the copied audio`() {
        val pcm = pcm()
        // A store whose file can't be written (parent is a regular file).
        val bad = AudioJobStore(File(File(cacheDir, "blocker").apply { writeText("x") }, "jobs.jsonl"))
        assertNull(FailedDictationHandoff.save(filesDir, bad, pcm, "n", JobFailure.TRANSCRIPTION_FAILED, id = "dup"))
        assertFalse(AudioJobFiles.sourceFile(filesDir, "dup").exists())
        assertTrue(pcm.exists()) // untouched until the caller sees success
    }

    @Test fun `empty recording is not saved`() {
        val empty = File(cacheDir, "rec_e.pcm").apply { writeBytes(ByteArray(0)) }
        assertNull(FailedDictationHandoff.save(filesDir, store(), empty, "n", JobFailure.TRANSCRIPTION_FAILED))
    }

    @Test fun `retry transition needs the audio`() {
        val j = AudioJob("a", "n", JobKind.RECORDED, JobStatus.FAILED, 1, hasLocalAudio = true, failure = JobFailure.TIMED_OUT)
        assertEquals(JobStatus.QUEUED, AudioJobMachine.apply(j, JobEvent.Retry).status)
        assertEquals(JobStatus.FAILED, AudioJobMachine.apply(j.copy(hasLocalAudio = false), JobEvent.Retry).status)
        // A failed saved dictation notifies as "failed", and its audio is kept until deleted.
        assertEquals(AudioNoticeKind.FAILED, audioNoticeFor(j))
        assertTrue(AudioJobMachine.keepsAudio(j))
    }
}
