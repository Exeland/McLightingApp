package com.example.mclightingapp

import org.junit.Assert.*
import org.junit.Test

class ReconnectStateTest {
    @Test fun failedAttemptsBackOffAndCapAtThirtySeconds() {
        val state = ReconnectState()
        state.request()
        for (expected in listOf(1000L, 2000L, 4000L, 8000L, 15_000L, 30_000L, 30_000L)) {
            assertEquals(expected, state.delayMillis(true, true, false))
            state.attempted()
        }
        state.stop()
        state.request()
        assertEquals(1000L, state.delayMillis(true, true, false))
    }

    @Test fun waitsForNetworkAndForegroundAndCanResumeImmediately() {
        val state = ReconnectState()
        state.request()
        state.attempted()
        assertNull(state.delayMillis(false, true, true))
        assertNull(state.delayMillis(true, false, true))
        assertEquals(0L, state.delayMillis(true, true, true))
        assertEquals(2000L, state.delayMillis(true, true, false))
    }

    @Test fun blockedRecoveryRequiresNetworkChangeAndStoppedRecoveryStaysStopped() {
        val state = ReconnectState()
        state.request(waitForNetworkChange = true)
        assertNull(state.delayMillis(true, true, true))
        state.networkChanged()
        assertEquals(0L, state.delayMillis(true, true, true))
        state.stop()
        state.networkChanged()
        assertNull(state.delayMillis(true, true, true))
    }
}
