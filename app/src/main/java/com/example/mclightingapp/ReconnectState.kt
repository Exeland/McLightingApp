package com.example.mclightingapp

internal class ReconnectState {
    private var next = 0
    var pending = false
        private set
    var blocked = false
        private set
    val canSearchAfterTimeout get() = next >= 2

    fun request(waitForNetworkChange: Boolean = false) {
        pending = true
        blocked = waitForNetworkChange
    }

    fun networkChanged() {
        blocked = false
    }

    fun stop() {
        pending = false
        blocked = false
        next = 0
    }

    fun delayMillis(foreground: Boolean, hasNetwork: Boolean, immediate: Boolean): Long? {
        if (!pending || blocked || !foreground || !hasNetwork) return null
        return if (immediate) 0 else delays[next]
    }

    fun attempted() {
        next = (next + 1).coerceAtMost(delays.lastIndex)
    }

    private companion object {
        val delays = longArrayOf(1000, 2000, 4000, 8000, 15_000, 30_000)
    }
}
