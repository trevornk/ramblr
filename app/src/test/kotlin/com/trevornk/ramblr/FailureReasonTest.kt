package com.trevornk.ramblr

import java.io.File
import java.io.IOException
import java.io.InterruptedIOException
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** #414: error-info -> [FailureReason] mapping, label safety, and persistence compatibility. */
class FailureReasonTest {
    private fun openAi(code: String? = null, type: String? = null, msg: String = "m") =
        """{"error":{"message":"$msg","type":${type?.let { "\"$it\"" }},"code":${code?.let { "\"$it\"" }}}}"""

    @Test fun `OpenAI insufficient_quota is quota exhausted, not rate limited`() {
        assertEquals(FailureReason.QUOTA_EXHAUSTED, FailureReasons.fromHttp(429, openAi("insufficient_quota", "insufficient_quota")))
        assertEquals(FailureReason.QUOTA_EXHAUSTED, FailureReasons.fromHttp(429, openAi(type = "insufficient_quota")))
        assertEquals(FailureReason.QUOTA_EXHAUSTED, FailureReasons.fromHttp(400, openAi("billing_hard_limit_reached")))
        assertEquals(FailureReason.QUOTA_EXHAUSTED, FailureReasons.fromHttp(429, openAi("billing_not_active")))
    }

    @Test fun `ordinary 429 is rate limited`() {
        assertEquals(FailureReason.RATE_LIMITED, FailureReasons.fromHttp(429, openAi("rate_limit_exceeded", "requests")))
        assertEquals(FailureReason.RATE_LIMITED, FailureReasons.fromHttp(429, "{}"))
        assertEquals(FailureReason.RATE_LIMITED, FailureReasons.fromHttp(429, "not json"))
        assertEquals(FailureReason.RATE_LIMITED, FailureReasons.fromHttp(429, null))
    }

    @Test fun `Gemini 429 is a rate limit unless it names a spent plan quota`() {
        val perMinute = """{"error":{"code":429,"message":"Resource has been exhausted (e.g. check quota).","status":"RESOURCE_EXHAUSTED"}}"""
        val spent = """{"error":{"code":429,"message":"You exceeded your current quota, please check your plan and billing details.","status":"RESOURCE_EXHAUSTED"}}"""
        assertEquals(FailureReason.RATE_LIMITED, FailureReasons.fromHttp(429, perMinute))
        assertEquals(FailureReason.QUOTA_EXHAUSTED, FailureReasons.fromHttp(429, spent))
    }

    @Test fun `401 and 403 are auth`() {
        assertEquals(FailureReason.AUTH, FailureReasons.fromHttp(401, openAi("invalid_api_key")))
        assertEquals(FailureReason.AUTH, FailureReasons.fromHttp(403, "{}"))
    }

    @Test fun `5xx is server error and other codes are unknown`() {
        for (c in listOf(500, 502, 503, 504, 599)) assertEquals(FailureReason.SERVER_ERROR, FailureReasons.fromHttp(c, "{}"))
        assertEquals(FailureReason.UNKNOWN, FailureReasons.fromHttp(400, "{}"))
        assertEquals(FailureReason.UNKNOWN, FailureReasons.fromHttp(404, null))
    }

    @Test fun `transport exceptions map to offline, timeout or unknown`() {
        assertEquals(FailureReason.OFFLINE, FailureReasons.fromException(UnknownHostException("api.openai.com")))
        assertEquals(FailureReason.OFFLINE, FailureReasons.fromException(ConnectException("refused")))
        assertEquals(FailureReason.TIMEOUT, FailureReasons.fromException(SocketTimeoutException("timeout")))
        assertEquals(FailureReason.TIMEOUT, FailureReasons.fromException(InterruptedIOException("timeout")))
        assertEquals(FailureReason.UNKNOWN, FailureReasons.fromException(IOException("Canceled")))
        assertEquals(FailureReason.UNKNOWN, FailureReasons.fromException(null))
    }

    @Test fun `no-provider status names the fix`() {
        assertEquals("No API key set — add one in Settings — recording saved to Audio files",
            FinishedDictation.statusFor(true, FailureReason.NO_PROVIDER))
        assertEquals("Error: No API key set — add one in Settings", FinishedDictation.statusFor(false, FailureReason.NO_PROVIDER))
    }

    @Test fun `quota status wording is distinct, action-oriented and saved-truthful`() {
        val q = FailureReason.QUOTA_EXHAUSTED
        assertEquals("${q.label} — recording saved to Audio files", FinishedDictation.statusFor(true, q))
        assertEquals("Error: ${q.label}", FinishedDictation.statusFor(false, q))
        assertEquals(FinishedDictation.SAVED_STATUS, FinishedDictation.statusFor(true, FailureReason.UNKNOWN))
        assertEquals("Error: Transcription failed", FinishedDictation.statusFor(false, FailureReason.UNKNOWN))
        assertEquals(FailureReason.values().size, FailureReason.values().map { it.label }.toSet().size)
        FailureReason.values().forEach { assertFalse(it.label.contains("saved", true)) }
    }

    @Test fun `reason round trips on a job and old rows without it still load`() {
        val f = File.createTempFile("audio_jobs", ".jsonl").apply { deleteOnExit(); delete() }
        val s = AudioJobStore(f)
        val j = AudioJob("a", "n", JobKind.RECORDED, JobStatus.FAILED, 1, hasLocalAudio = true,
            failure = JobFailure.TRANSCRIPTION_FAILED, failureReason = FailureReason.QUOTA_EXHAUSTED)
        s.upsert(j)
        assertEquals(j, AudioJobStore(f).get("a"))

        val legacy = File.createTempFile("audio_jobs", ".jsonl").apply { deleteOnExit() }
        legacy.writeText("""{"id":"old","displayName":"n","kind":"RECORDED","status":"FAILED","createdAt":1,"sourceUri":null,"hasLocalAudio":true,"durationMs":0,"chunkIndex":0,"chunkTotal":0,"decodePercent":0,"failure":"TRANSCRIPTION_FAILED","cleanupFailed":false,"historyTimestamp":null,"copiedInsteadOfSaved":false}""" + "\n")
        val old = AudioJobStore(legacy).get("old")!!
        assertNull(old.failureReason)
        assertEquals(JobFailure.TRANSCRIPTION_FAILED, old.failure)

        // A name from a future/downgraded build reads as "no reason", not a dropped job.
        legacy.writeText(legacy.readText().replace("\"cleanupFailed\"", "\"failureReason\":\"FROM_THE_FUTURE\",\"cleanupFailed\""))
        assertNull(AudioJobStore(legacy).get("old")!!.failureReason)
    }

    @Test fun `retry clears the reason and a bare Failed event carries none`() {
        val failed = AudioJob("a", "n", JobKind.RECORDED, JobStatus.FAILED, 1, hasLocalAudio = true,
            failure = JobFailure.TRANSCRIPTION_FAILED, failureReason = FailureReason.AUTH)
        val retried = AudioJobMachine.apply(failed, JobEvent.Retry)
        assertEquals(JobStatus.QUEUED, retried.status)
        assertNull(retried.failureReason)
        val running = retried.copy(status = JobStatus.TRANSCRIBING)
        assertNull(AudioJobMachine.apply(running, JobEvent.Failed(JobFailure.TRANSCRIPTION_FAILED)).failureReason)
        assertTrue(AudioJobMachine.canRetry(failed))
    }

    @Test fun `model retired reason has a non-empty label`() {
        assertTrue(FailureReason.MODEL_RETIRED.label.isNotBlank())
        assertEquals("Model retired — pick another in Settings", FailureReason.MODEL_RETIRED.label)
    }
}
