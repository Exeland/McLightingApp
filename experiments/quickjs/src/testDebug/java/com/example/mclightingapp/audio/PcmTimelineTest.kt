package com.example.mclightingapp.audio

import org.junit.Assert.*
import org.junit.Test

class PcmTimelineTest {
    private var ms = 1L
    private val timeline = PcmTimeline({ ms * 1_000_000 }, { ms })
    private val timeout = 250_000_000L

    @Test fun delayedProducerLeavesReadPending() {
        timeline.pcm()
        timeline.queueUpdate(true, 1, 0)
        timeline.dequeued(0)
        timeline.mark(PcmStage.EvalEnd)
        ms = 2
        timeline.mark(PcmStage.ReadStart)
        ms = 251
        val result = timeline.finish("PCM timeout", "direct-producer-age", timeout, timeout)!!
        assertEquals(2_000_000L, result["ReadStartNs"])
        assertFalse(result.containsKey("ReadEndNs"))
        assertEquals(1_000_000L, result["FullPcmNs"])
        assertEquals(timeout, result["watchdogAgeNs"])
    }

    @Test fun delayedQuickJsLeavesRecentPcmAndUnfinishedEvaluation() {
        timeline.mark(PcmStage.EvalStart)
        ms = 240
        timeline.pcm()
        timeline.queueUpdate(true, 4, 2)
        ms = 251
        val result = timeline.finish("PCM timeout", "quickjs-consumed-age", timeout, timeout)!!
        assertEquals(240_000_000L, result["FullPcmNs"])
        assertEquals(240_000_000L, result["EnqueuedNs"])
        assertEquals(1_000_000L, result["EvalStartNs"])
        assertFalse(result.containsKey("EvalEndNs"))
        assertEquals(2L, result["dropped"])
    }

    @Test fun terminalReasonSurvivesCleanup() {
        val result = timeline.finish("PCM timeout", "direct-producer-age", timeout, timeout)!!
        timeline.mark(PcmStage.ProjectionStop)
        assertNull(timeline.finish("MediaProjection permission revoked", null, -1, -1))
        assertEquals("PCM timeout", result["reason"])
        assertFalse(result.containsKey("ProjectionStopNs"))
    }

    @Test fun normalStopProducesNoFailureEvenIfCleanupSignalsAnError() {
        assertNull(timeline.finish(null, null, -1, -1))
        assertNull(timeline.finish("cleanup error", null, -1, -1))
    }
}
