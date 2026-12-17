package com.example.mclightingapp.realtime

import com.google.gson.JsonObject
import kotlin.math.*

internal class LocalGeneratorState(hz: Int = 10) {
    private val interval = 1000.0 / hz.also { require(it in listOf(10, 25, 50)) }
    private val config = JsonObject().apply {
        for (key in listOf("speed", "brightness", "color", "overlap")) addProperty(key, key == "speed")
        for ((key, value) in mapOf("minSpeed" to 32, "maxSpeed" to 180, "minBrightness" to 0,
            "maxBrightness" to 255, "speedPeak" to 75, "brightnessPeak" to 64, "attackMs" to 60,
            "holdMs" to 30, "releaseMs" to 180, "accentIntervalMs" to 180, "eventAgeMs" to 200,
            "pcmTimeoutMs" to 250, "sensitivity" to 1, "silenceDbfs" to -65, "colorDurationMs" to 400,
            "colorIntervalMs" to 300, "colorThreshold" to 12, "smoothingMs" to 200)) addProperty(key, value)
        add("fixedSpeed", com.google.gson.JsonNull.INSTANCE)
    }
    private fun number(key: String) = config[key].asDouble
    private fun integer(key: String) = config[key].asInt
    private fun flag(key: String) = config[key].asBoolean
    private val owners = listOf("speed", "brightness", "speed", "brightness", "color", "speed")
    private val channels = owners.take(2)
    private var slots = Array(8) { Slot() }
    private val events = arrayOfNulls<Event>(2)
    private var occupied = emptySet<Int>()
    private var serial = 0
    private var pulseIndex = 0
    private var flight: Delivery? = null
    private var clock = Double.NEGATIVE_INFINITY
    private var lastPcm = clock
    private var lastAnalysis = clock
    private var lastAccent = clock
    private var lastSend = clock
    private var lastColor = clock
    private var level = 0.0
    private var motion = 0.0
    private var intensity = 0.0
    private var silent = true
    private var initial = Rgb(0, 0, 0)
    private var goal: Rgb? = null
    private var goalAt: Double? = null
    var state = "idle"
        private set
    var reason: String? = null
        private set
    var stats = Array(2) { Tally() }
        private set

    data class Tally(var formed: Int = 0, var sent: Int = 0, var confirmed: Int = 0,
        var displaced: Int = 0, var expired: Int = 0, var unknown: Int = 0, var cancelled: Int = 0,
        var rejected: Int = 0, var lost: Int = 0)
    data class Event(val id: Int, val expiresAt: Double, val strength: Double)
    data class Command(val id: Int, val body: JsonObject, val event: Event? = null, val channel: Int = -1)
    private data class Delivery(val command: Command, val time: Double, var latest: Double = Double.POSITIVE_INFINITY) {
        val mod get() = command.body.getAsJsonObject("mod")
    }
    private data class Slot(var confirmed: Delivery? = null, val uncertain: MutableList<Delivery> = mutableListOf(),
        var desired: JsonObject? = null, var waiting: Double? = null)
    private data class Candidate(val mod: JsonObject, val deadline: Double = 0.0,
        val event: Event? = null, val channel: Int = -1)
    private data class Rgb(val r: Int, val g: Int, val b: Int) {
        fun json() = JsonObject().apply { addProperty("r", r); addProperty("g", g); addProperty("b", b) }
    }
    private fun rgb(json: JsonObject) = Rgb(json["r"].asInt, json["g"].asInt, json["b"].asInt)
    private fun round(value: Double) = floor(value + 0.5).toInt()

    fun configure(options: JsonObject) {
        val next = config.deepCopy()
        for ((key, value) in options.entrySet()) {
            require(config.has(key))
            next.add(key, value)
        }
        for (key in listOf("speed", "brightness", "color", "overlap")) {
            require(next[key].isJsonPrimitive && next[key].asJsonPrimitive.isBoolean)
        }
        fun intRange(key: String, min: Int, max: Int) {
            val value = next[key]
            require(value.isJsonPrimitive && value.asJsonPrimitive.isNumber)
            require(value.asDouble in min.toDouble()..max.toDouble() && value.asDouble == value.asInt.toDouble())
        }
        for (key in listOf("minSpeed", "maxSpeed", "minBrightness", "maxBrightness",
            "speedPeak", "brightnessPeak", "colorThreshold")) intRange(key, 0, 255)
        for (key in listOf("attackMs", "releaseMs", "colorDurationMs")) intRange(key, 30, 60000)
        for (key in listOf("eventAgeMs", "pcmTimeoutMs")) intRange(key, 1, 60000)
        for (key in listOf("holdMs", "accentIntervalMs", "colorIntervalMs", "smoothingMs")) intRange(key, 0, 60000)
        require(next["minSpeed"].asInt <= next["maxSpeed"].asInt)
        require(next["minBrightness"].asInt <= next["maxBrightness"].asInt)
        require(next["attackMs"].asInt + next["holdMs"].asInt + next["releaseMs"].asInt <= 60000)
        for (key in listOf("sensitivity", "silenceDbfs")) {
            require(next[key].isJsonPrimitive && next[key].asJsonPrimitive.isNumber && next[key].asDouble.isFinite())
        }
        require(next["sensitivity"].asDouble >= 0 && next["silenceDbfs"].asDouble <= 0)
        if (!next["fixedSpeed"].isJsonNull) intRange("fixedSpeed", next["minSpeed"].asInt, next["maxSpeed"].asInt)
        for ((key, value) in next.entrySet()) config.add(key, value)
    }

    fun start(now: Double, color: JsonObject, occupiedSlots: Set<Int> = emptySet()) {
        require(now.isFinite())
        initial = rgb(color)
        require(listOf(initial.r, initial.g, initial.b).all { it in 0..255 })
        state = "running"
        reason = null
        clock = now
        lastPcm = now
        lastSend = Double.NEGATIVE_INFINITY
        lastColor = Double.NEGATIVE_INFINITY
        occupied = occupiedSlots.toSet()
        slots = Array(8) { Slot() }
        events.fill(null)
        stats = Array(2) { Tally() }
        flight = null
        pulseIndex = 0
        level = 0.0
        motion = 0.0
        goal = null
        goalAt = null
        discontinuity()
    }

    private fun enabled(channel: String) = flag(channel) && owners.indices.none {
        owners[it] == channel && (it != 5 || flag("overlap")) && it in occupied
    }

    fun advance(now: Double, pcm: Boolean = false): Boolean {
        require(now.isFinite() && now >= clock)
        if (state != "running") return false
        if (now - lastPcm >= number("pcmTimeoutMs")) {
            stop("pcm-timeout")
            return false
        }
        val tau = number("smoothingMs")
        val blend = if (tau == 0.0) 1.0 else -expm1(-(now - clock) / tau)
        level += (intensity - level) * blend
        val speed = if (silent) 0.0 else if (config["fixedSpeed"].isJsonNull) intensity
            else (number("fixedSpeed") - number("minSpeed")) / max(1.0, number("maxSpeed") - number("minSpeed"))
        motion += (speed - motion) * blend
        clock = now
        if (pcm) lastPcm = now
        for (i in events.indices) {
            val event = events[i] ?: continue
            if (event.expiresAt <= now) drop(i) { expired++ }
            else if (!enabled(channels[i])) drop(i) { cancelled++ }
        }
        return true
    }

    fun discontinuity() {
        lastAnalysis = Double.NEGATIVE_INFINITY
        lastAccent = Double.NEGATIVE_INFINITY
        intensity = 0.0
        silent = true
        for (i in events.indices) drop(i) { cancelled++ }
    }

    fun ingest(frame: LocalMusicFrame, now: Double) {
        if (!advance(now) || frame.timeMs > now || frame.timeMs <= lastAnalysis ||
            !frame.timeMs.isFinite() || frame.intensity !in 0.0..1.0) return
        lastAnalysis = frame.timeMs
        silent = frame.silent
        intensity = if (silent) 0.0 else frame.intensity
        val hz = frame.dominantHz
        if (!silent && hz != null && hz.isFinite() && hz > 0) {
            val hue = 300 * ((ln(hz) - ln(50.0)) / (ln(8000.0) - ln(50.0))).coerceIn(0.0, 1.0)
            fun component(offset: Int): Int {
                val sector = (offset + hue / 60) % 6
                return round(255 * (1 - max(0.0, minOf(sector, 4 - sector, 1.0))))
            }
            val color = Rgb(component(5), component(3), component(1))
            val old = goal
            if (old == null || color != old && maxOf(abs(color.r - old.r), abs(color.g - old.g),
                    abs(color.b - old.b)) >= integer("colorThreshold")) {
                goal = color
                if (goalAt == null) goalAt = now
            }
        }
        if (!silent && frame.accentStrength.isFinite() && frame.accentStrength > 0 &&
            frame.timeMs - lastAccent >= number("accentIntervalMs")) {
            lastAccent = frame.timeMs
            for (i in events.indices) {
                if (!enabled(channels[i])) continue
                val event = Event(++serial, frame.timeMs + number("eventAgeMs"), min(1.0, frame.accentStrength))
                stats[i].formed++
                if (event.expiresAt <= now) stats[i].expired++ else {
                    drop(i) { displaced++ }
                    events[i] = event
                }
            }
        }
    }

    private inline fun drop(i: Int, update: Tally.() -> Unit) {
        if (events[i] == null) return
        events[i] = null
        stats[i].update()
    }

    fun stop(reason: String = "stopped") {
        if (state != "running") return
        for (i in events.indices) drop(i) { cancelled++ }
        state = "close"
        this.reason = reason
    }

    private fun possibilities(slot: Int) = listOfNotNull(slots[slot].confirmed) + slots[slot].uncertain
    private fun reserve(slot: Int, now: Double) = possibilities(slot).maxOfOrNull {
        val mod = checkNotNull(it.mod)
        if (mod["type"]?.asString == "pulse" &&
            now < it.latest + 30 + mod["attack_ms"].asInt + mod["hold_ms"].asInt + mod["release_ms"].asInt)
            mod["peak"].asInt else 0
    } ?: 0
    private fun ceiling(slot: Int) = possibilities(slot).maxOfOrNull { it.mod?.get("value")?.asInt ?: 0 } ?: 0

    private fun colorFrom(now: Double): Rgb? {
        val records = possibilities(4)
        if (slots[4].uncertain.isNotEmpty() && records.any {
                val mod = checkNotNull(it.mod)
                mod["type"]?.asString == "ramp" && now < it.latest + 30 + mod["duration_ms"].asInt
            }) return null
        val colors = mutableListOf<Rgb>()
        if (slots[4].confirmed == null) colors += initial
        for (record in records) {
            val mod = checkNotNull(record.mod)
            if (mod["op"].asString == "remove") {
                colors += initial
                continue
            }
            val from = rgb(mod.getAsJsonObject("from"))
            val to = rgb(mod.getAsJsonObject("to"))
            val duration = mod["duration_ms"].asDouble
            for (start in listOf(record.time, record.latest + 30)) {
                val weight = (4096 * (now - start).coerceIn(0.0, duration) / duration).toInt()
                fun interpolate(a: Int, b: Int) = round(a + (b - a) * weight / 4096.0)
                colors += Rgb(interpolate(from.r, to.r), interpolate(from.g, to.g), interpolate(from.b, to.b))
            }
        }
        fun center(value: (Rgb) -> Int) = round((colors.minOf(value) + colors.maxOf(value)) / 2.0)
        return Rgb(center { it.r }, center { it.g }, center { it.b })
    }

    private fun candidates(now: Double): Pair<List<Candidate>, List<Candidate>> {
        val removals = mutableListOf<Candidate>()
        val durable = mutableListOf<Candidate>()
        for ((index, channel) in owners.withIndex()) {
            val slot = slots[index]
            if (index in occupied || !enabled(channel) || index == 5 && !flag("overlap")) {
                slot.waiting = null
                slot.desired = if (possibilities(index).any { it.mod?.get("op")?.asString == "upsert" })
                    JsonObject().apply { addProperty("op", "remove"); addProperty("slot", index) } else null
                slot.desired?.let { removals += Candidate(it) }
                continue
            }
            var mod: JsonObject? = null
            if (index < 2) {
                val value = if (index == 0) round(number("minSpeed") + motion * (number("maxSpeed") - number("minSpeed")))
                    else min(round(number("minBrightness") + level * (number("maxBrightness") - number("minBrightness"))),
                        integer("maxBrightness") - reserve(3, now)).coerceAtLeast(0)
                mod = upsert(index, channel, "set", "replace").apply { addProperty("value", value) }
                slot.desired = mod
            } else if (index == 4 && goal != null) {
                val to = checkNotNull(goal).json()
                slot.desired = JsonObject().apply { add("to", to) }
                val matches = slot.uncertain.isEmpty() && slot.confirmed?.mod?.get("to") == to
                if (!matches && slot.waiting == null) slot.waiting = goalAt ?: now
                if (!matches && now - lastColor >= number("colorIntervalMs")) {
                    colorFrom(now)?.let { from ->
                        mod = upsert(index, channel, "ramp", "replace").apply {
                            add("from", from.json()); add("to", to); addProperty("duration_ms", integer("colorDurationMs"))
                        }
                    }
                }
                if (!matches && mod == null) continue
            } else slot.desired = null
            val change = mod
            if (change == null || slot.uncertain.isEmpty() && change == slot.confirmed?.mod) {
                slot.waiting = null
                continue
            }
            if (slot.waiting == null) slot.waiting = now
            durable += Candidate(change, checkNotNull(slot.waiting) + 300)
        }
        return removals.sortedBy { it.mod["slot"].asInt < 2 } to
            durable.sortedWith(compareBy<Candidate> { it.deadline }.thenBy { it.mod["slot"].asInt })
    }

    private fun upsert(slot: Int, channel: String, type: String, mix: String) = JsonObject().apply {
        addProperty("op", "upsert"); addProperty("slot", slot); addProperty("target", channel)
        addProperty("type", type); addProperty("mix", mix)
    }

    private fun pulse(channel: Int, slot: Int, event: Event, available: Int): JsonObject? {
        val peak = min(available, round(event.strength * number(if (channel == 0) "speedPeak" else "brightnessPeak")))
        if (peak <= 0) return null
        return upsert(slot, channels[channel], "pulse", "add").apply {
            addProperty("from", 0); addProperty("peak", peak)
            addProperty("attack_ms", integer("attackMs")); addProperty("hold_ms", integer("holdMs"))
            addProperty("release_ms", integer("releaseMs")); addProperty("restart", true)
        }
    }

    private fun impulse(now: Double): Candidate? {
        for (i in events.indices.sortedBy { events[it]?.expiresAt ?: Double.POSITIVE_INFINITY }) {
            val event = events[i] ?: continue
            val base = slots[i]
            if (!enabled(channels[i]) || base.confirmed?.mod?.get("type")?.asString != "set" ||
                base.uncertain.any { it.mod?.get("op")?.asString == "remove" }) continue
            val slot = if (i == 1) 3 else if (flag("overlap") && pulseIndex % 2 != 0) 5 else 2
            val available = if (i == 1) integer("maxBrightness") - ceiling(1)
                else 255 - ceiling(0) - if (flag("overlap")) reserve(if (slot == 2) 5 else 2, now) else 0
            pulse(i, slot, event, available)?.let { return Candidate(it, event = event, channel = i) }
        }
        return null
    }

    fun next(now: Double, keepalive: Boolean = true): Command? {
        if (!advance(now)) return null
        val (removals, durable) = candidates(now)
        if (flight != null || now - lastSend < interval) return null
        val fence = slots.any { slot -> slot.uncertain.any { it.latest == Double.POSITIVE_INFINITY } }
        val item = removals.firstOrNull() ?: durable.firstOrNull()?.takeIf { it.deadline <= now }
            ?: if (fence) null else impulse(now) ?: durable.firstOrNull()
        if (item == null && !fence && !keepalive) return null
        val body = JsonObject().apply {
            if (item == null) addProperty("keepalive", true) else add("mod", item.mod.deepCopy())
        }
        return Command(++serial, body, item?.event, item?.channel ?: -1)
    }

    fun sent(command: Command, now: Double): Boolean {
        if (flight != null || !advance(now) || now - lastSend < interval) return false
        val event = command.event
        val mod = command.body.getAsJsonObject("mod")
        if (event != null) {
            if (event.expiresAt <= now || events[command.channel]?.id != event.id) return false
            val current = impulse(now)
            if (current?.event?.id != event.id || current.mod != mod) return false
            events[command.channel] = null
            stats[command.channel].sent++
            if (command.channel == 0) pulseIndex++
        } else if (mod != null) {
            val (removals, durable) = candidates(now)
            if ((removals + durable).none { it.mod == mod }) return false
        }
        lastSend = now
        flight = Delivery(command.copy(body = command.body.deepCopy()), now)
        if (mod?.get("slot")?.asInt == 4) lastColor = now
        return true
    }

    fun settle(id: Int, outcome: String, now: Double) {
        require(outcome in listOf("accepted", "rejected", "unknown", "session-lost"))
        val record = flight?.takeIf { it.command.id == id } ?: return
        advance(now)
        flight = null
        if (outcome == "session-lost") stop("session-lost")
        if (outcome == "accepted") {
            for (slot in slots) for (prior in slot.uncertain) prior.latest = min(prior.latest, now)
            if (record.command.event != null) stats[record.command.channel].confirmed++
        }
        if (record.command.event != null) {
            val tally = stats[record.command.channel]
            when (outcome) {
                "unknown" -> tally.unknown++
                "rejected" -> tally.rejected++
                "session-lost" -> tally.lost++
            }
        }
        val mod = record.mod ?: return
        val index = mod["slot"].asInt
        val slot = slots[index]
        if (outcome == "accepted") {
            record.latest = now
            slot.confirmed = record
            slot.uncertain.clear()
            if (slot.desired == mod || index == 4 && slot.desired?.get("to") == mod["to"]) slot.waiting = null
            if (index == 4 && mod["to"] == goal?.json()) goalAt = null
        } else if (outcome == "unknown") {
            slot.uncertain += record
            if (slot.uncertain.size >= 8) stop("unresolved-delivery")
        }
    }

    fun takeUdpPulse(base: Int): Pair<Event, JsonObject>? {
        val event = events[0] ?: return null
        val mod = pulse(0, 0, event, 255 - base) ?: return null
        events[0] = null
        return event to mod
    }

    fun music(analysis: LocalMusicAnalysis, spectrum: com.example.mclightingapp.audio.PcmSpectrum,
        timeMs: Double, now: Double): LocalMusicFrame? =
        analysis.update(spectrum.rmsDb, spectrum.spectrumDb,
            spectrum.dominantBin.takeIf { it != 0 }?.times(com.example.mclightingapp.audio.PcmSpectrum.BIN_HZ),
            timeMs, number("silenceDbfs"), number("sensitivity"), integer("accentIntervalMs"))
            ?.also { ingest(it, now) }
}
