package com.example.mclightingapp

internal enum class ConnectionState {
    DISCONNECTED, CONNECTING, CONNECTED, WIFI_UNAVAILABLE, NETWORK_BLOCKED,
    DEVICE_UNREACHABLE, AUTH_REQUIRED, AUTH_FAILED, DEGRADED, DEVICE_ERROR, UNKNOWN
}

internal enum class WebConnectionOutcome {
    OK, TRANSPORT, AUTH_REQUIRED, AUTH_FAILED, DEVICE_ERROR, HTTP_ERROR, COMMAND_FAILED
}

internal data class WebConnectionEvent(val outcome: WebConnectionOutcome, val httpCode: Int?) {
    companion object {
        fun parse(message: String, documentToken: String): WebConnectionEvent? {
            if (message.length > 100) return null
            val parts = message.split('|')
            if (parts.size != 3 || parts[0] != documentToken) return null
            val outcome = WebConnectionOutcome.values().firstOrNull { it.name == parts[1] } ?: return null
            val code = if (parts[2].isEmpty()) null else
                parts[2].takeIf { it.length == 3 && it.all { char -> char in '0'..'9' } }
                    ?.toIntOrNull()?.takeIf { it in 100..599 } ?: return null
            if (outcome == WebConnectionOutcome.OK && code != null && code !in 200..299) return null
            return WebConnectionEvent(outcome, code)
        }
    }
}

internal class ConnectionHealth {
    var state = ConnectionState.DISCONNECTED
        private set
    var lastHttpCode: Int? = null
        private set
    var lastSuccessAt: Long? = null
        private set
    var lastCommandFailureAt: Long? = null
        private set
    private var androidFailure = false

    fun nativeState(next: ConnectionState, terminal: Boolean = false) {
        state = next
        androidFailure = terminal
    }

    fun http(code: Int, now: Long) {
        lastHttpCode = code
        if (code in 200..299) lastSuccessAt = now
    }

    fun web(event: WebConnectionEvent, now: Long): Boolean {
        if (androidFailure) return false
        event.httpCode?.let { lastHttpCode = it }
        if (event.outcome == WebConnectionOutcome.COMMAND_FAILED) {
            val previous = lastCommandFailureAt
            lastCommandFailureAt = now
            return previous == null || now - previous >= 2_000
        }
        state = when (event.outcome) {
            WebConnectionOutcome.OK -> {
                lastSuccessAt = now
                ConnectionState.CONNECTED
            }
            WebConnectionOutcome.AUTH_REQUIRED -> ConnectionState.AUTH_REQUIRED
            WebConnectionOutcome.AUTH_FAILED -> ConnectionState.AUTH_FAILED
            WebConnectionOutcome.DEVICE_ERROR -> ConnectionState.DEVICE_ERROR
            WebConnectionOutcome.TRANSPORT, WebConnectionOutcome.HTTP_ERROR -> ConnectionState.DEGRADED
            WebConnectionOutcome.COMMAND_FAILED -> state
        }
        return true
    }

    fun expire() {
        if (!androidFailure && state == ConnectionState.CONNECTED) state = ConnectionState.UNKNOWN
    }
}
