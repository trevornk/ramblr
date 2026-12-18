package com.trevornk.ramblr

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class PipelineMeasurementTest {
    private var now = 10_000L
    private var wall = 1_700_000_000_000L
    private val results = mutableListOf<PipelineStage>()
    private fun run(route: DeliveryRoute = DeliveryRoute.OVERLAY) =
        PipelineMeasurement(route, StopOrigin.USER, now, { now }, { results += it })

    @Test fun `wall jumps preserve offsets and legacy total measures transport`() {
        val timing = run()
        timing.audio(now - 12, now + 45)
        wall -= 3_600_000
        now += 645
        timing.recognitionDone()
        wall += 600_000
        now += 250
        timing.cleanupDone()
        now += 10
        timing.dispatch()
        now += 7
        val attempt = Any()
        timing.transport("DIRECT", DeliveryOutcome.UNKNOWN, attempt, legacyTotal = true)
        assertTrue(results.isEmpty())
        now += 18
        timing.visible(attempt, now - 4, now)
        val stage = results.single()
        assertEquals(-12L, stage.lastAudioOffsetMs)
        assertEquals(45L, stage.stopToDrainMs)
        assertEquals(645L, stage.recognitionDoneMs)
        assertEquals(895L, stage.cleanupDoneMs)
        assertEquals(905L, stage.injectionAttemptMs)
        assertEquals(912L, stage.transportDoneMs)
        assertEquals(912L, stage.totalMs)
        assertEquals(926L, stage.destinationChangedMs)
        assertEquals(930L, stage.destinationPreDrawMs)
        assertEquals("DELIVERED", stage.outcome?.name)
        assertEquals(wall, JSONObject(BenchmarkLogger.buildLine(wall, "test", null, null, null, null, stage)).getLong("timestamp"))
    }

    @Test fun `only the selected attempt can settle once and drain is write once`() {
        val timing = run(DeliveryRoute.IME)
        val stale = Any()
        val current = Any()
        timing.audio(null, now + 30)
        timing.audio(now + 80, now + 90)
        now += 200
        timing.dispatch()
        timing.visible(current, now, now)
        now += 10
        timing.transport("DIRECT", DeliveryOutcome.UNKNOWN, current)
        timing.visible(stale, now, now)
        assertTrue(results.isEmpty())
        now += 25
        timing.visible(current, now - 4, now)
        timing.visible(current, now, now)
        timing.settle(DeliveryOutcome.CANCELLED)
        assertEquals(30L, results.single().stopToDrainMs)
        assertNull(results.single().lastAudioOffsetMs)
        assertEquals(235L, results.single().destinationPreDrawMs)
    }

    @Test fun `accepted transport without exact proof times out or stays unknown by target`() {
        val timing = run(DeliveryRoute.IME)
        now += 900
        timing.dispatch()
        now += 10
        timing.transport("DIRECT", DeliveryOutcome.UNKNOWN, Any())
        now += 1_499
        timing.expire()
        assertTrue(results.isEmpty())
        now += 1
        timing.expire()
        assertEquals(2_410L, results.single().terminalMs)
        assertEquals(DeliveryOutcome.TIMEOUT, results.single().outcome)
        assertNull(results.single().destinationChangedMs)

        for (outcome in listOf(DeliveryOutcome.UNKNOWN, DeliveryOutcome.CLIPBOARD, DeliveryOutcome.FAILED)) {
            val next = run()
            next.dispatch()
            next.transport("NONE", outcome)
            assertEquals(outcome, results.last().outcome)
            assertNull(results.last().destinationPreDrawMs)
        }
    }

    @Test fun `preview dwell and cancellation have separate terminal semantics`() {
        val timing = run()
        now += 800
        timing.previewShown()
        now += 4_200
        timing.previewClosed()
        timing.dispatch()
        now += 10
        val attempt = Any()
        timing.transport("DIRECT", DeliveryOutcome.UNKNOWN, attempt)
        now += 26
        timing.visible(attempt, now - 16, now)
        assertEquals(4_200L, results.single().previewDwellMs)
        assertEquals(5_036L, results.single().destinationPreDrawMs)

        val dismissed = run()
        now += 700
        dismissed.previewShown()
        now += 3_000
        dismissed.settle(DeliveryOutcome.PREVIEW_DWELL)
        assertEquals(3_000L, results.last().previewDwellMs)
        assertEquals(DeliveryOutcome.PREVIEW_DWELL, results.last().outcome)

        val cancelled = run()
        now += 400
        cancelled.dispatch()
        now += 5
        cancelled.transport("DIRECT", DeliveryOutcome.UNKNOWN, attempt)
        now += 20
        cancelled.settle(DeliveryOutcome.CANCELLED)
        cancelled.visible(attempt, now, now)
        assertEquals(425L, results.last().terminalMs)
        assertEquals(DeliveryOutcome.CANCELLED, results.last().outcome)
        assertEquals(3, results.size)
    }

    @Test fun `local spans keep decode separate from interleaved PCM and VAD`() {
        val timing = run()
        timing.measureLocal(LocalTimingStage.MODEL_READY) {
            timing.measureLocal(LocalTimingStage.MODEL_LOAD_LOCK) { now += 20 }
            now += 80
        }
        timing.measureLocal(LocalTimingStage.VAD_SETUP) { now += 7 }
        timing.measureLocal(LocalTimingStage.SEGMENTED_PASS) {
            now += 10
            timing.measureLocal(LocalTimingStage.DECODE) { now += 30 }
            now += 5
            timing.measureLocal(LocalTimingStage.DECODE) { now += 40 }
        }
        timing.cleanupStarted()
        now += 60
        timing.cleanupDone()
        timing.settle(DeliveryOutcome.CANCELLED)
        timing.measureLocal(LocalTimingStage.PCM_READ) { now += 50 }
        val stage = results.single()
        assertEquals(100L, stage.localModelReadyMs)
        assertEquals(20L, stage.localModelLoadLockMs)
        assertEquals(7L, stage.localVadSetupMs)
        assertEquals(15L, stage.localPcmAndVadMs)
        assertEquals(70L, stage.localDecodeMs)
        assertEquals(192L, stage.cleanupStartMs)
        assertEquals(252L, stage.cleanupDoneMs)
        assertNull(stage.localRecognizerReadLockMs)
        val json = JSONObject(BenchmarkLogger.buildLine(wall, "test", null, null, null, null, stage))
            .getJSONObject("pipeline")
        assertEquals(70L, json.getLong("localDecodeMs"))
        assertTrue(json.has("localRecognizerReadLockMs"))
        assertTrue(json.isNull("localRecognizerReadLockMs"))
        assertNull(stage.destinationChangedMs)
    }
}
