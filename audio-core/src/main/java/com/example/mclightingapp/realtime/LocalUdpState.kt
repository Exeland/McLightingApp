package com.example.mclightingapp.realtime

import com.google.gson.JsonObject

internal class LocalUdpState(options: JsonObject, hz: Int) {
    private val interval = 1000.0 / hz.also { require(it in listOf(10, 25, 50)) }
    val baseSpeed = options["fixedSpeed"]?.takeUnless { it.isJsonNull }?.asInt ?:
        120.coerceIn(options["minSpeed"]?.asInt ?: 32, options["maxSpeed"]?.asInt ?: 180)
    val core = LocalGeneratorState().apply {
        configure(options.deepCopy().apply {
            addProperty("fixedSpeed", baseSpeed)
            addProperty("brightness", false)
            addProperty("color", false)
            addProperty("overlap", false)
        })
    }
    private var sequence = 1
    private var lastSend = Double.NEGATIVE_INFINITY
    private var identity = JsonObject()
    private var port = 0
    private var handedOff = 0
    private var sent = 0
    private var failed = 0

    fun start(now: Double, grant: JsonObject) {
        require(grant["version"].asInt == 1 && grant["port"].asInt in 1..65535 &&
            grant["transport"].asString == "udp" && grant["session"].asInt > 0 &&
            grant["token"].asString.matches(Regex("[0-9a-f]{32}")))
        identity = JsonObject().apply {
            for (key in listOf("version", "token", "session")) add(key, grant[key])
        }
        port = grant["port"].asInt
        sequence = 1
        lastSend = Double.NEGATIVE_INFINITY
        handedOff = 0
        sent = 0
        failed = 0
        core.start(now, JsonObject().apply {
            for (key in listOf("r", "g", "b")) addProperty(key, 0)
        })
    }

    fun tick(now: Double, send: (JsonObject, Int, Double?) -> Boolean): String? {
        if (core.state == "idle") return null
        if (!core.advance(now)) return core.reason
        if (now - lastSend < interval) return null
        if (sequence == Int.MAX_VALUE) {
            core.stop("sequence-exhausted")
            return core.reason
        }
        val pulse = core.takeUdpPulse(baseSpeed)
        val body = identity.deepCopy().apply {
            addProperty("sequence", ++sequence)
            if (pulse == null) addProperty("keepalive", true) else add("mod", pulse.second)
        }
        lastSend = now
        // Once handed off, the sequence and the event are consumed even on a local failure.
        val submitted = try {
            send(body, port, pulse?.first?.expiresAt)
        } catch (_: Exception) {
            false
        }
        if (pulse != null) {
            handedOff++
            if (submitted) sent++ else failed++
        }
        return null
    }

    fun summary(): String {
        val tally = core.stats[0]
        val dropped = tally.expired + tally.displaced + tally.cancelled + failed
        return "PULSE: ${tally.formed} formed, $handedOff handed off, $sent sent by socket, " +
            "$dropped dropped, $failed local failures"
    }
}
