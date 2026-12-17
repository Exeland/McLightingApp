package com.example.mclightingapp.realtime

import com.example.mclightingapp.ControllerSession
import com.example.mclightingapp.SessionException
import com.example.mclightingapp.SessionFailure
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import kotlinx.coroutines.*
import okhttp3.*
import java.io.IOException
import java.net.Proxy
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.math.ceil

data class RealtimeParameters(
    val mask: Int, val speed: Int, val brightness: Int,
    val red: Int, val green: Int, val blue: Int
) {
    init {
        require(mask in 1..ALL)
        require(speed in 0..255 && brightness in 0..255 &&
            red in 0..255 && green in 0..255 && blue in 0..255)
    }

    fun packet(session: Int, sequence: Int) = JsonObject().apply {
        addProperty("realtime", true)
        addProperty("session", session)
        addProperty("sequence", sequence)
        if (mask and SPEED != 0) addProperty("speed", speed)
        if (mask and BRIGHTNESS != 0) addProperty("brightness", brightness)
        if (mask and COLOR != 0) add("color", JsonObject().apply {
            addProperty("r", red)
            addProperty("g", green)
            addProperty("b", blue)
        })
    }.toString()

    companion object {
        const val SPEED = 1
        const val BRIGHTNESS = 2
        const val COLOR = 4
        const val ALL = SPEED or BRIGHTNESS or COLOR
    }
}

fun interface RealtimeSnapshotSink {
    fun publish(mask: Int, speed: Int, brightness: Int, red: Int, green: Int, blue: Int, fresh: Boolean)
}

class RealtimeControlClient(
    private val origin: HttpUrl,
    deviceId: String,
    transport: OkHttpClient,
    private val routeCurrent: () -> Boolean,
    rateHz: Int = 25,
    private val nowMs: () -> Long = { System.nanoTime() / 1_000_000 },
    private val report: (Diagnostics) -> Unit = {},
    private val onActive: () -> Unit = {},
    private val onStopping: (End) -> Unit = {},
    private val reportRequest: (RealtimeRequestTrace.Summary) -> Unit = {}
) {
    enum class End { STOPPED, SOURCE_STALE, ROUTE_CHANGED, AUTHORIZATION, IDENTITY, CONFLICT,
        NETWORK, TIMEOUT, HTTP_ERROR, PROTOCOL, SEQUENCE_EXHAUSTED, UNSUPPORTED, CLIENT_FAILURE }

    data class Diagnostics(
        val formed: Long, val sent: Long, val accepted: Long, val rejected: Long,
        val superseded: Long, val sendHz: Double, val medianMs: Double?,
        val p95Ms: Long?, val maxMs: Long?, val httpStatus: Int?, val end: End, val unknown: Long = 0,
        val cancelledRequests: Long = 0, val lastUpdate: RealtimeRequestTrace.Summary? = null
    )

    private data class Snapshot(val parameters: RealtimeParameters, val atMs: Long)
    private data class Reply(val code: Int, val body: String)
    internal class EndSession(val reason: End) : IOException()

    private val period = when (rateHz) {
        10, 25, 50 -> 1000L / rateHz
        else -> throw IllegalArgumentException("Expected 10, 25 or 50 Hz")
    }
    private val http = transport.newBuilder().proxy(Proxy.NO_PROXY)
        .followRedirects(false).followSslRedirects(false).retryOnConnectionFailure(false)
        .eventListenerFactory { call ->
            call.request().tag() as? RealtimeRequestTrace
                ?: RealtimeRequestTrace(RealtimeRequestTrace.Operation.AUTHORIZATION, reportRequest)
        }
        .addNetworkInterceptor { chain ->
            val response = chain.proceed(chain.request())
            // OkHttp 3.10 can retry HTTP 503 with Retry-After: 0 even with retries disabled.
            if (response.code() == 503) response.newBuilder().removeHeader("Retry-After").build()
            else response
        }.build()
    private val auth = ControllerSession(origin, deviceId, http, routeCurrent)
    private val lock = Any()
    private var latest: Snapshot? = null
    private var withdrawnAt: Long? = null
    private var pending = false
    private var formed = 0L
    private var superseded = 0L
    private var started = false
    private var finished = false
    private var sent = 0L
    private var accepted = 0L
    private var rejected = 0L
    private var httpStatus: Int? = null
    private var firstSend = 0L
    private var lastSend = 0L
    private var maxRtt = 0L
    private val rtts = LongArray(2048)
    private var replies = 0L
    private var unknown = 0L
    private var cancelledRequests = 0L
    private var lastUpdate: RealtimeRequestTrace.Summary? = null

    val sink = RealtimeSnapshotSink { mask, speed, brightness, r, g, b, fresh ->
        val snapshot = if (fresh) Snapshot(RealtimeParameters(mask, speed, brightness, r, g, b), nowMs()) else null
        synchronized(lock) {
            if (!finished) {
                if (pending) superseded++
                if (snapshot != null) formed++
                latest = snapshot
                withdrawnAt = null
                pending = snapshot != null
            }
        }
    }

    /** Drop the held value during a short analyzer gap, without refreshing its lifetime. */
    fun withdrawSnapshot() = synchronized(lock) {
        if (pending) superseded++
        pending = false
        withdrawnAt = latest?.atMs ?: withdrawnAt
        latest = null
    }

    /** One explicit run per instance. Cancel the caller's job to stop. */
    suspend fun run(password: String? = null): End {
        synchronized(lock) {
            check(!started)
            started = true
        }
        var end = End.STOPPED
        var session = 0
        try {
            checkRoute()
            if (!auth.hasSession()) auth.login(password ?: throw EndSession(End.AUTHORIZATION))
            checkRoute()
            while (takeSnapshot(consume = false) == null) delay(period)
            val opening = exchange("""{"realtime":true}""", RealtimeRequestTrace.Operation.OPEN, recordStatus = true)
            session = parseSession(opening.body)
            onActive()
            var sequence = 0
            var deadline = nowMs()
            while (true) {
                delay((deadline - nowMs()).coerceAtLeast(0))
                currentCoroutineContext().ensureActive()
                checkRoute()
                if (sequence == Int.MAX_VALUE) throw EndSession(End.SEQUENCE_EXHAUSTED)
                val frame = takeSnapshot()
                if (frame == null) {
                    deadline = nowMs() + period
                    continue
                }
                val at = nowMs()
                if (sent == 0L) firstSend = at
                lastSend = at
                sent++
                val response = try {
                    exchange(frame.packet(session, ++sequence), RealtimeRequestTrace.Operation.UPDATE)
                } catch (e: CancellationException) {
                    unknown++
                    throw e
                } catch (e: IOException) {
                    val reason = (e as? EndSession)?.reason
                    if (reason != End.CONFLICT && reason != End.AUTHORIZATION &&
                        !(reason == End.HTTP_ERROR && httpStatus == 400)) unknown++
                    throw e
                }
                if (response.body.trim() != "OK") {
                    unknown++
                    throw EndSession(End.PROTOCOL)
                }
                val elapsed = (nowMs() - at).coerceAtLeast(0)
                deadline = at + (elapsed / period + 1) * period
            }
        } catch (e: EndSession) {
            end = e.reason
        } catch (e: SessionException) {
            end = sessionEnd(e)
        } catch (e: IOException) {
            end = when {
                !routeCurrent() -> End.ROUTE_CHANGED
                e is java.net.SocketTimeoutException -> End.TIMEOUT
                else -> End.NETWORK
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            end = End.CLIENT_FAILURE
            throw e
        } finally {
            onStopping(end)
            synchronized(lock) {
                finished = true
                pending = false
                latest = null
                withdrawnAt = null
            }
            try {
                if (session != 0 && end in setOf(End.STOPPED, End.SOURCE_STALE, End.SEQUENCE_EXHAUSTED)) {
                    withContext(NonCancellable) {
                        try {
                            exchange("""{"realtime":false,"session":$session}""", RealtimeRequestTrace.Operation.CLOSE)
                        } catch (_: IOException) {
                            // The controller also expires orphaned sessions after 500 ms.
                        }
                    }
                }
            } finally {
                report(diagnostics(end))
            }
        }
        return end
    }

    interface LocalController {
        fun fresh(): Boolean
        suspend fun start(color: JsonObject)
        suspend fun next(): JsonObject?
        suspend fun settle(id: Int, result: String)
        suspend fun stop(end: End) = Unit
        fun status(value: String)
    }

    suspend fun runLocal(password: String?, controller: LocalController): End {
        synchronized(lock) {
            check(!started)
            started = true
        }
        var end = End.STOPPED
        var session = 0
        try {
            checkRoute()
            if (!auth.hasSession()) auth.login(password ?: throw EndSession(End.AUTHORIZATION))
            val capabilities = parseObject(exchange(null, RealtimeRequestTrace.Operation.CAPABILITIES).body)
            val version = capabilities.get("modulation_version")
            if (version == null || !version.isJsonPrimitive ||
                !version.asJsonPrimitive.isNumber || version.asString != "1") {
                controller.status("MODULATION v1 unavailable")
                throw EndSession(End.UNSUPPORTED)
            }
            controller.status("MODULATION v1 supported, opening session")
            val state = parseObject(exchange(null, RealtimeRequestTrace.Operation.INITIAL_STATE, path = "state.json").body)
            val color = try {
                val rgb = state.getAsJsonArray("color")
                JsonObject().apply {
                    listOf("r", "g", "b").forEachIndexed { index, key ->
                        val value = rgb[index].asInt
                        if (value !in 0..255) throw EndSession(End.PROTOCOL)
                        addProperty(key, value)
                    }
                }
            } catch (_: RuntimeException) {
                throw EndSession(End.PROTOCOL)
            }
            if (!controller.fresh()) throw EndSession(End.SOURCE_STALE)
            session = parseSession(exchange("""{"realtime":true}""", RealtimeRequestTrace.Operation.OPEN, recordStatus = true).body)
            if (!controller.fresh()) throw EndSession(End.SOURCE_STALE)
            controller.start(color)
            onActive()
            controller.status("MODULATION v1 session active")
            var sequence = 0
            var deadline = nowMs()
            while (true) {
                while (deadline > nowMs()) {
                    if (!controller.fresh()) throw EndSession(End.SOURCE_STALE)
                    checkRoute()
                    delay((deadline - nowMs()).coerceIn(1, 10))
                }
                currentCoroutineContext().ensureActive()
                checkRoute()
                if (!controller.fresh()) throw EndSession(End.SOURCE_STALE)
                if (sequence == Int.MAX_VALUE) throw EndSession(End.SEQUENCE_EXHAUSTED)
                val packet = controller.next()
                val at = nowMs()
                deadline = at + 100
                if (packet == null) {
                    deadline = at + 5
                    continue
                }
                if (packet.has("close")) {
                    end = if (packet.get("close").asString == "pcm-timeout") End.SOURCE_STALE else End.STOPPED
                    break
                }
                val id = packet.get("id").asInt
                val body = packet.getAsJsonObject("body").apply {
                    addProperty("realtime", true)
                    addProperty("session", session)
                    addProperty("sequence", ++sequence)
                }
                if (sent == 0L) firstSend = at
                lastSend = at
                sent++
                val previouslyAccepted = accepted
                try {
                    val response = supervisorScope {
                        val request = async(start = CoroutineStart.UNDISPATCHED) { exchange(body.toString(), RealtimeRequestTrace.Operation.UPDATE) }
                        val monitor = launch {
                            while (request.isActive && controller.fresh() && routeCurrent()) delay(5)
                            if (request.isActive) request.cancel()
                        }
                        try {
                            request.await()
                        } catch (e: CancellationException) {
                            currentCoroutineContext().ensureActive()
                            checkRoute()
                            if (!controller.fresh()) throw EndSession(End.SOURCE_STALE)
                            throw e
                        } finally {
                            monitor.cancel()
                        }
                    }
                    if (response.body.trim() != "OK") throw EndSession(End.PROTOCOL)
                } catch (e: IOException) {
                    val reason = (e as? EndSession)?.reason
                    val outcome = when (reason) {
                        End.CONFLICT -> "session-lost"
                        End.AUTHORIZATION -> "rejected"
                        End.HTTP_ERROR -> if (httpStatus == 400) "rejected" else "unknown"
                        else -> "unknown"
                    }
                    if (outcome == "unknown") unknown++
                    controller.settle(id, outcome)
                    if (reason == End.CONFLICT) session = 0
                    if (reason != End.HTTP_ERROR || httpStatus != 400) throw e
                    deadline = at + ((nowMs() - at).coerceAtLeast(0) / 100 + 1) * 100
                    continue
                } catch (e: CancellationException) {
                    // A completed HTTP 200 can race with cancelling the supervising coroutine.
                    val confirmed = accepted > previouslyAccepted
                    if (!confirmed) unknown++
                    withContext(NonCancellable) {
                        controller.settle(id, if (confirmed) "accepted" else "unknown")
                    }
                    throw e
                }
                controller.settle(id, "accepted")
                deadline = at + ((nowMs() - at).coerceAtLeast(0) / 100 + 1) * 100
            }
        } catch (e: EndSession) {
            end = e.reason
        } catch (e: SessionException) {
            end = sessionEnd(e)
        } catch (e: IOException) {
            end = when {
                !routeCurrent() -> End.ROUTE_CHANGED
                e is java.net.SocketTimeoutException -> End.TIMEOUT
                else -> End.NETWORK
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            end = End.CLIENT_FAILURE
            throw e
        } finally {
            onStopping(end)
            try {
                withContext(NonCancellable) { controller.stop(end) }
            } finally {
                try {
                    if (session != 0 && routeCurrent()) withContext(NonCancellable) {
                        try {
                            exchange("""{"realtime":false,"session":$session}""", RealtimeRequestTrace.Operation.CLOSE)
                        } catch (_: IOException) {
                            // Firmware expires orphaned realtime sessions after 500 ms.
                        }
                    }
                } finally {
                    val diagnostics = diagnostics(end)
                    report(diagnostics)
                    controller.status("MODULATION v1 ended")
                }
            }
        }
        return end
    }
    suspend fun runUdp(
        password: String?, baseSpeed: Int, lastPcm: () -> Long?, stopSending: () -> Unit,
        start: suspend (JsonObject) -> Unit, tick: suspend () -> String?, onServer: (String) -> Unit
    ): End {
        synchronized(lock) {
            check(!started)
            started = true
        }
        var session = 0
        val remoteEnded = java.util.concurrent.atomic.AtomicBoolean(false)
        fun fresh() = lastPcm()?.let { nowMs() - it < 250 } == true
        try {
            checkRoute()
            if (!auth.hasSession()) auth.login(password ?: throw EndSession(End.AUTHORIZATION))
            fun stopIfStale() {
                if (!fresh()) throw EndSession(End.SOURCE_STALE)
            }
            if (withTimeoutOrNull(3000) {
                    while (!fresh()) {
                        checkRoute()
                        delay(20)
                    }
                    true
                } == null) throw EndSession(End.SOURCE_STALE)

            val baseline = parseUdpDiagnostics(exchange(null, RealtimeRequestTrace.Operation.CAPABILITIES).body)
                ?: throw EndSession(End.UNSUPPORTED)
            stopIfStale()
            // Record the ID even if Stop arrives while the open response is in flight.
            val receipt = withContext(NonCancellable) {
                val body = exchange("""{"realtime":true,"transport":"udp"}""",
                    RealtimeRequestTrace.Operation.OPEN).body
                session = parseSession(body)
                val response = parseObject(body)
                val token = response.get("token")
                if (response.get("transport")?.toString() != "\"udp\"" ||
                    response.get("version")?.toString() != "1" ||
                    response.get("port")?.toString() != MODULATION_UDP_PORT.toString() ||
                    token == null || !token.isJsonPrimitive || !token.asJsonPrimitive.isString ||
                    !token.asString.matches(Regex("[0-9a-f]{32}"))) {
                    throw EndSession(End.PROTOCOL)
                }
                response
            }
            currentCoroutineContext().ensureActive()
            stopIfStale()
            val base = exchange("""{"realtime":true,"session":$session,"sequence":1,"speed":$baseSpeed}""",
                RealtimeRequestTrace.Operation.UPDATE)
            if (base.body.trim() != "OK") throw EndSession(End.PROTOCOL)
            stopIfStale()
            start(receipt)
            onActive()
            return coroutineScope {
                val diagnostics = launch {
                    while (isActive) {
                        delay(2000)
                        val udp = readUdpDiagnostics() ?: continue
                        onServer(udp.summarySince(baseline))
                        if (!udp.active) {
                            remoteEnded.set(true)
                            stopSending()
                            break
                        }
                    }
                }
                try {
                    var end: End? = null
                    while (end == null) {
                        ensureActive()
                        checkRoute()
                        if (remoteEnded.get()) throw EndSession(End.CONFLICT)
                        stopIfStale()
                        end = when (tick()) {
                            null -> null
                            "pcm-timeout" -> End.SOURCE_STALE
                            "sequence-exhausted" -> End.SEQUENCE_EXHAUSTED
                            else -> End.STOPPED
                        }
                        if (end == null) delay(period)
                    }
                    end
                } finally {
                    diagnostics.cancel()
                    stopSending()
                }
            }
        } catch (e: EndSession) {
            return e.reason
        } catch (e: SessionException) {
            return sessionEnd(e)
        } catch (e: IOException) {
            return if (routeCurrent()) End.NETWORK else End.ROUTE_CHANGED
        } finally {
            stopSending()
            if (session != 0 && !remoteEnded.get() && routeCurrent()) withContext(NonCancellable) {
                try {
                    exchange("""{"realtime":false,"session":$session}""", RealtimeRequestTrace.Operation.CLOSE)
                } catch (_: IOException) {
                    // The firmware watchdog expires the session if close cannot reach it.
                }
            }
        }
    }

    suspend fun authorizeDirect(password: String?) {
        if (!auth.hasSession()) auth.login(password ?: throw EndSession(End.AUTHORIZATION))
    }

    suspend fun openDirect(request: JsonObject, opened: (Int) -> Unit): JsonObject =
        withContext(NonCancellable) {
            val reply = exchange(request.toString(), RealtimeRequestTrace.Operation.OPEN, timeoutMs = 2500).body
            opened(parseSession(reply))
            parseObject(reply)
        }

    suspend fun closeDirect(session: Int): Boolean {
        return try {
            exchange("""{"realtime":false,"session":$session}""", RealtimeRequestTrace.Operation.CLOSE)
            true
        } catch (_: IOException) {
            // The preparation deadline or watchdog releases an unreachable controller.
            false
        }
    }

    data class DirectEnd(val session: Long, val reason: String, val sequence: Long,
        val durationMs: Long?, val lastPacketAgeMs: Long?, val maxPacketGapMs: Long?,
        val valid: Long?, val invalid: Long?, val sequenceErrors: Long?, val tokenErrors: Long?, val ipErrors: Long?)

    data class DirectDiagnostics(val active: Boolean, val sequence: Long, val summary: String,
        val timeouts: Long = 0, val lastEnd: DirectEnd? = null)

    suspend fun directDiagnostics(): DirectDiagnostics? =
        readUdpDiagnostics()?.let {
            DirectDiagnostics(it.active, it.sequence, it.summarySince(null), it.counters.getValue("timeouts"), it.lastEnd)
        }

    private data class UdpDiagnostics(val active: Boolean, val sequence: Long, val counters: Map<String, Long>,
        val lastEnd: DirectEnd?) {
        fun summarySince(before: UdpDiagnostics?): String {
            val label = if (before == null) "Server totals" else "Server delta"
            val values = counters.map { (name, value) ->
                val baseline = before?.counters?.get(name)
                val count = if (baseline == null) value else (value - baseline) and 0xffffffffL
                "$name $count"
            }
            return "$label (${if (active) "active" else "inactive"}, sequence $sequence)\n" +
                values.joinToString(", ")
        }
    }

    private suspend fun readUdpDiagnostics(): UdpDiagnostics? {
        return try {
            parseUdpDiagnostics(exchange(null, RealtimeRequestTrace.Operation.CAPABILITIES).body)
        } catch (_: IOException) {
            null
        }
    }

    private fun parseUdpDiagnostics(body: String): UdpDiagnostics? {
        return try {
            val udp = JsonParser().parse(body).asJsonObject.getAsJsonObject("udp") ?: return null
            if (udp["version"]?.toString() != "1" ||
                udp["port"]?.toString() != MODULATION_UDP_PORT.toString()) return null
            val active = udp["active"]?.toString()?.toBooleanStrictOrNull() ?: return null
            val counters = listOf("received", "valid", "applied", "duplicate", "stale",
                "format_errors", "auth_errors", "timeouts").associateWith {
                udp[it]?.toString()?.toLongOrNull()?.takeIf { value -> value in 0..0xffffffffL } ?: return null
            }
            val sequence = udp["sequence"]?.toString()?.toLongOrNull()?.takeIf { it in 0..0xffffffffL }
                ?: return null
            UdpDiagnostics(active, sequence, counters, udp["last_end"]?.takeIf { it.isJsonObject }
                ?.asJsonObject?.let(::parseDirectEnd))
        } catch (_: RuntimeException) {
            null
        }
    }

    private fun sessionEnd(e: SessionException): End = sessionFailureEnd(e.failure)

    private fun parseDirectEnd(end: JsonObject): DirectEnd? {
        fun number(key: String) = end[key]?.toString()?.toLongOrNull()?.takeIf { it in 0..0xffffffffL }
        val reason = end["end_reason"]?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }
            ?.asString?.takeIf { it.matches(Regex("[a-z_]{1,40}")) } ?: return null
        return DirectEnd(number("session_id") ?: return null, reason, number("last_sequence") ?: return null,
            number("duration_ms"), number("last_packet_age_ms"), number("max_packet_gap_ms"), number("rx_valid"),
            number("rx_invalid"), number("rx_sequence_errors"), number("rx_token_errors"), number("rx_ip_errors"))
    }

    companion object {
        internal fun sessionFailureEnd(failure: SessionFailure): End = when (failure) {
        SessionFailure.ROUTE -> End.ROUTE_CHANGED
        SessionFailure.PASSWORD -> End.AUTHORIZATION
        SessionFailure.IDENTITY, SessionFailure.REDIRECT -> End.IDENTITY
        SessionFailure.NETWORK -> End.NETWORK
        SessionFailure.TIMEOUT -> End.TIMEOUT
        SessionFailure.BUSY -> End.CONFLICT
        SessionFailure.PROTOCOL -> End.PROTOCOL
        }
    }

    private fun parseObject(body: String): JsonObject = try {
        JsonParser().parse(body).asJsonObject
    } catch (_: RuntimeException) {
        throw EndSession(End.PROTOCOL)
    }

    private fun takeSnapshot(consume: Boolean = true): RealtimeParameters? = synchronized(lock) {
        val frame = latest
        val timestamp = frame?.atMs ?: withdrawnAt ?: throw EndSession(End.SOURCE_STALE)
        if (nowMs() - timestamp >= 300) throw EndSession(End.SOURCE_STALE)
        if (consume) pending = false
        frame?.parameters
    }

    private fun checkRoute() {
        if (!routeCurrent()) throw EndSession(End.ROUTE_CHANGED)
    }

    private suspend fun exchange(
        json: String?, operation: RealtimeRequestTrace.Operation,
        recordStatus: Boolean = operation == RealtimeRequestTrace.Operation.UPDATE,
        path: String = "control.json", timeoutMs: Long = 350
    ): Reply {
        checkRoute()
        val update = operation == RealtimeRequestTrace.Operation.UPDATE
        val trace = RealtimeRequestTrace(operation)
        val builder = Request.Builder().url(origin.newBuilder().addPathSegment(path).build()).tag(trace)
        val request = if (json == null) builder.get().build() else
            builder.post(RequestBody.create(MediaType.parse("application/json"), json)).build()
        val startedAt = nowMs()
        fun reportTrace(outcome: RealtimeRequestTrace.Outcome, cancelled: Boolean = false) {
            val sample = trace.summary(outcome, cancelled)
            if (update) lastUpdate = sample
            if (cancelled) cancelledRequests++
            reportRequest(sample)
        }
        val call = http.newCall(request)
        val response = try {
            withTimeoutOrNull(timeoutMs) { readReply(call) }
        } catch (e: CancellationException) {
            reportTrace(RealtimeRequestTrace.Outcome.CANCELLED, cancelled = true)
            throw e
        } catch (e: IOException) {
            val timedOut = e is java.net.SocketTimeoutException
            reportTrace(if (timedOut) RealtimeRequestTrace.Outcome.TIMEOUT
                else if (call.isCanceled()) RealtimeRequestTrace.Outcome.CANCELLED
                else RealtimeRequestTrace.Outcome.IO_FAILURE, call.isCanceled())
            throw e
        }
        if (response == null) {
            reportTrace(RealtimeRequestTrace.Outcome.TIMEOUT, cancelled = true)
            checkRoute()
            throw EndSession(End.TIMEOUT)
        }
        reportTrace(RealtimeRequestTrace.Outcome.COMPLETED)
        checkRoute()
        if (recordStatus) httpStatus = response.code
        if (update) {
            val rtt = (nowMs() - startedAt).coerceAtLeast(0)
            rtts[(replies++ % rtts.size).toInt()] = rtt
            maxRtt = maxOf(maxRtt, rtt)
            if (response.code == 200 && response.body.trim() == "OK") accepted++ else rejected++
        }
        when (response.code) {
            200 -> return response
            401, 403, 404 -> throw EndSession(End.AUTHORIZATION)
            409 -> throw EndSession(End.CONFLICT)
            else -> throw EndSession(End.HTTP_ERROR)
        }
    }

    private suspend fun readReply(call: Call): Reply = suspendCancellableCoroutine { continuation ->
        continuation.invokeOnCancellation { call.cancel() }
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) = continuation.resumeWithException(e)

            override fun onResponse(call: Call, response: Response) {
                val reply = try {
                    response.use {
                        val source = it.body()?.source()
                        val text = if (it.code() == 200 && source != null &&
                            !source.request(641)) source.readUtf8() else ""
                        Reply(it.code(), text)
                    }
                } catch (e: IOException) {
                    continuation.resumeWithException(e)
                    return
                }
                continuation.resume(reply)
            }
        })
    }
    private fun parseSession(body: String): Int = try {
        val token = JsonParser().parse(body).asJsonObject.get("session").asJsonPrimitive
        token.asString.takeIf { token.isNumber && it.matches(Regex("[1-9][0-9]*")) }
            ?.toIntOrNull() ?: throw EndSession(End.PROTOCOL)
    } catch (_: RuntimeException) {
        throw EndSession(End.PROTOCOL)
    }

    private fun diagnostics(end: End): Diagnostics {
        val sorted = rtts.copyOf(minOf(replies, rtts.size.toLong()).toInt()).sorted()
        val median = if (sorted.isEmpty()) null else
            (sorted[(sorted.size - 1) / 2] + sorted[sorted.size / 2]) / 2.0
        return Diagnostics(formed, sent, accepted, rejected, superseded,
            if (lastSend > firstSend) (sent - 1) * 1000.0 / (lastSend - firstSend) else 0.0,
            median, sorted.getOrNull(ceil(sorted.size * 0.95).toInt() - 1),
            maxRtt.takeIf { replies > 0 }, httpStatus, end, unknown, cancelledRequests, lastUpdate)
    }
}
