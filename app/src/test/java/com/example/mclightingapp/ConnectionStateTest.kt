package com.example.mclightingapp

import org.junit.Assert.*
import org.junit.Test

class ConnectionStateTest {
    @Test
    fun temporaryFailureAndMissingRouteDoNotImplySessionLoss() {
        val health = ConnectionHealth()
        health.web(WebConnectionEvent(WebConnectionOutcome.OK, 200), 100)
        health.web(WebConnectionEvent(WebConnectionOutcome.HTTP_ERROR, 404), 200)

        assertEquals(ConnectionState.DEGRADED, health.state)
        assertEquals(404, health.lastHttpCode)
        assertEquals(100L, health.lastSuccessAt)
        health.web(WebConnectionEvent(WebConnectionOutcome.OK, 200), 300)
        assertEquals(ConnectionState.CONNECTED, health.state)
        health.expire()
        assertEquals(ConnectionState.UNKNOWN, health.state)
    }

    @Test
    fun nativeNetworkFailureOverridesWebMessagesAndHttpCodes() {
        val health = ConnectionHealth()
        health.nativeState(ConnectionState.NETWORK_BLOCKED, terminal = true)

        assertFalse(health.web(WebConnectionEvent(WebConnectionOutcome.OK, 200), 100))
        assertEquals(ConnectionState.NETWORK_BLOCKED, health.state)
        assertNull(health.lastHttpCode)
    }

    @Test
    fun commandFailureDoesNotChangeConnectionStateOrSuccessTime() {
        val health = ConnectionHealth()
        health.web(WebConnectionEvent(WebConnectionOutcome.OK, 200), 100)
        health.web(WebConnectionEvent(WebConnectionOutcome.COMMAND_FAILED, 503), 200)

        assertEquals(ConnectionState.CONNECTED, health.state)
        assertEquals(100L, health.lastSuccessAt)
        assertEquals(200L, health.lastCommandFailureAt)
    }

    @Test
    fun parserRejectsStaleDocumentTokensAndInvalidPayloads() {
        assertNull(WebConnectionEvent.parse("old|OK|200", "new"))
        assertNull(WebConnectionEvent.parse("new|OK|404", "new"))
        assertNull(WebConnectionEvent.parse("new|UNKNOWN|200", "new"))
        assertNull(WebConnectionEvent.parse("new|OK|+200", "new"))
        assertEquals(WebConnectionEvent(WebConnectionOutcome.AUTH_REQUIRED, 401),
            WebConnectionEvent.parse("new|AUTH_REQUIRED|401", "new"))
    }
}
