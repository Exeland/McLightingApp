package com.example.mclightingapp.realtime

import android.content.Context
import android.os.SystemClock
import android.util.Log
import com.example.mclightingapp.formatIpv4
import com.example.mclightingapp.parseIpv4
import com.example.mclightingapp.ControllerSession
import com.example.mclightingapp.SessionException
import com.example.mclightingapp.SessionFailure
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import kotlinx.coroutines.*
import okhttp3.HttpUrl
import java.net.DatagramSocket
import java.net.InetSocketAddress
import java.util.concurrent.Executors
import com.example.mclightingapp.audio.PcmStage
import com.example.mclightingapp.audio.StallProbe
import com.example.mclightingapp.realtime.LocalModulationStatus.ControllerPhase
import android.os.Trace
import java.security.SecureRandom
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

internal const val DIRECT_PCM_TIMEOUT_MS = 2500L

internal class DirectUdpRun(
    private val context: Context, private val rate: Int, private val options: String,
    private val password: String?, private val devices: List<Pair<String, String>>,
    private val onActive: () -> Unit, private val onStop: (String?) -> Unit,
    private val probe: StallProbe, private val useSavedTargets: Boolean = false,
    private val forceBroadcast: Boolean = false
) : AutoCloseable {
    private val socket = AtomicReference<DatagramSocket>()
    private val stopped = AtomicBoolean()
    @Volatile private var lastPcm: Long? = null
    private var output: UdpDatagramSender? = null
    @Volatile private var lastSentSequence = 0L
    @Volatile private var lastSentAt: Long? = null
    @Volatile private var largestSendGapMs = 0L
    // At 50 Hz this covers over two seconds without logging or blocking the sender.
    private val recentSends = java.util.concurrent.atomic.AtomicReferenceArray<SendAttempt>(128)
    private data class SendAttempt(val sequence: Long, val elapsedMs: Long, val sent: Boolean)
    private val latest = AtomicReference<DirectSnapshot?>()
    private val mask = JsonParser().parse(options).asJsonObject["mask"].asInt
    private fun now() = SystemClock.elapsedRealtime()
    private fun precise() = SystemClock.elapsedRealtimeNanos() / 1e6
    private fun fresh() = lastPcm?.let { now() - it < DIRECT_PCM_TIMEOUT_MS } == true

    suspend fun run(started: (com.example.mclightingapp.audio.DirectPcmProcessor) -> Unit) {
        if (!realtimeOwner.tryLock()) {
            onStop("Realtime transport already in use")
            return
        }
        var invalidation: () -> String? = { null }
        var reason = "Controller connection failed"
        try {
            val selected = openSelectedRealtimeRoute(context, devices.first(), devices.takeIf { useSavedTargets }) {
                socket.get()?.close()
            }
                ?: return
            invalidation = selected.invalidation
            selected.use {
                val group = forceBroadcast || devices.size > 1
                val hosts = devices.map { (_, host) -> requireNotNull(parseIpv4(host)) }
                require(hosts.all(selected.route::allowsAddress))
                val destination = if (group) {
                    val local = requireNotNull(selected.route.local)
                    require(selected.route.vpn == null && local.prefix < 31 && hosts.all { it in local.hosts })
                    formatIpv4(local.hosts.last + 1)
                } else devices.first().second

                val targets = if (forceBroadcast) resolveBroadcastTargets(devices) { savedId, host ->
                    val origin = HttpUrl.Builder().scheme("http").host(host).build()
                    ControllerSession(origin, savedId, selected.route.client(selected.manager),
                        selected.current).discoverDeviceId()
                } else devices
                require(targets.map { parseIpv4(it.second) }.distinct().size == targets.size &&
                    targets.map { it.first }.distinct().size == targets.size)
                val members = targets.map { (id, host) ->
                    val http = selected.route.client(selected.manager)
                    DirectUdpMember(host, RealtimeControlClient(HttpUrl.Builder().scheme("http").host(host).build(),
                        id, http, selected.current, rate))
                }
                fun report() {
                    LocalModulationStatus.text = members.joinToString("\n") { "${it.host}  ${it.status}" }
                    LocalModulationStatus.controllers = members.map {
                        LocalModulationStatus.Controller(it.host, it.phase)
                    }
                }
                report()
                try {
                    DatagramSocket(null).use { datagram ->
                        socket.set(datagram)
                        if (stopped.get()) return
                        if (!selected.current()) {
                            reason = invalidation() ?: "Controller connection failed"
                            return
                        }
                        selected.route.socketNetwork?.bindSocket(datagram)
                        datagram.broadcast = group
                        Log.i(REALTIME_TAG, "Direct UDP route network=${selected.route.socketNetwork} " +
                            "vpn=${selected.route.vpn} destination=$destination broadcast=$group")
                        require(mask in 1..7)
                        coroutineScope {
                            members.mapIndexed { index, member ->
                                async {
                                    try {
                                        val id = targets[index].first
                                        val credentials = com.example.mclightingapp.ControllerCredentials(context)
                                        val remembered = if (useSavedTargets && credentials.enabled(id) &&
                                            !credentials.rejected(id) && !credentials.signedOut(id)) {
                                            runCatching { credentials.read(id)?.password }.getOrNull()
                                        } else null
                                        member.client.authorizeDirect(password ?: remembered)
                                        member.status = "Authorized"
                                        member.phase = ControllerPhase.AUTHORIZED
                                    } catch (e: CancellationException) {
                                        throw e
                                    } catch (e: Exception) {
                                        member.status = "Identity, authorization or state check failed"
                                        member.phase = ControllerPhase.CHECK_FAILED
                                        throw e
                                    } finally {
                                        report()
                                    }
                                }
                            }.awaitAll()
                        }
                        if (withTimeoutOrNull(3000) {
                                while (!fresh()) delay(10)
                                true
                            } != true) {
                            reason = "PCM timeout"
                            probe.finish(reason, "direct-wait-for-fresh-pcm", (lastPcm?.let { now() - it } ?: -1) * 1_000_000, DIRECT_PCM_TIMEOUT_MS * 1_000_000)
                            return
                        }

                        val request = JsonObject().apply {
                            addProperty("realtime", true)
                            addProperty("transport", "direct")
                            addProperty("mask", mask)
                            if (group) {
                                val random = SecureRandom()
                                addProperty("stream", random.nextInt(Int.MAX_VALUE) + 1)
                                addProperty("token", ByteArray(16).also(random::nextBytes)
                                    .joinToString("") { "%02x".format(it) })
                            }
                        }
                        val deadline = now() + 14_500
                        val token = prepareDirectMembers(members, request, 14_500, ::report)
                        if (token == null || now() >= deadline) {
                            reason = "Group preparation expired"
                            return
                        }
                        val socketTrace: (Boolean) -> Unit = { entering ->
                            if (entering) {
                                probe.timeline.mark(PcmStage.UdpSocketEnter)
                                Trace.beginSection("Direct.socket.send")
                            } else {
                                Trace.endSection()
                                probe.timeline.mark(PcmStage.UdpSocketExit)
                            }
                        }
                        val activated = AtomicBoolean()
                        val sender = UdpDatagramSender(datagram, InetSocketAddress(destination, MODULATION_UDP_PORT),
                            ::precise) {
                            !stopped.get() && fresh() && selected.cachedCurrent() && (activated.get() || now() < deadline)
                        }
                        output = sender
                        val processor = com.example.mclightingapp.audio.DirectPcmProcessor(
                            JsonParser().parse(options).asJsonObject, token.hexToByteArray(),
                            clear = { latest.set(null) },
                            publish = {
                                probe.timeline.mark(PcmStage.Fft)
                                probe.timeline.mark(PcmStage.UdpPacketReady)
                                latest.set(it)
                            })
                        started(processor)
                        val ended = AtomicReference<String?>()
                        reason = coroutineScope {
                            val diagnostics = members.map { member ->
                                launch(Dispatchers.IO) {
                                    while (isActive && member.state != DirectMemberState.ENDED) {
                                        delay(if (activated.get()) 1000 else 100)
                                        if (lastSentSequence == 0L) continue
                                        val result = readDirectDiagnostics(member.client::directDiagnostics) { error ->
                                            Log.w(REALTIME_TAG, "Direct UDP diagnostics exception=${error.javaClass.simpleName}")
                                        }
                                        val previous = member.state
                                        member.observe(result, lastSentSequence)
                                        if (member.state != previous || member.state == DirectMemberState.ENDED) {
                                            Log.i(REALTIME_TAG, "Direct UDP host=${member.host} session=${member.session} " +
                                                "state=${member.state} sent=$lastSentSequence " +
                                                "received=${result?.sequence} watchdog=${result?.timeouts} " +
                                                "watchdogAtActivation=${member.initialTimeouts} " +
                                                "lastSendAgeMs=${lastSentAt?.let { now() - it }} " +
                                                "largestSendGapMs=$largestSendGapMs pcmAgeMs=${lastPcm?.let { now() - it }}")
                                        }
                                        result?.lastEnd?.takeIf { it.session == member.session.toLong() &&
                                            it != member.reportedEnd }?.let {
                                            member.reportedEnd = it
                                            val attempts = (0 until recentSends.length()).mapNotNull(recentSends::get)
                                                .filter { attempt -> attempt.sequence >= it.sequence }
                                                .sortedBy { attempt -> attempt.sequence }
                                            Log.i(REALTIME_TAG, "Direct UDP firmware host=${member.host} $it " +
                                                "localAttempts=${attempts.joinToString(",") { attempt ->
                                                    "${attempt.sequence}@${attempt.elapsedMs}${if (attempt.sent) "+" else "-"}"
                                                }}")
                                        }
                                        report()
                                        if (!activated.get() && members.all { it.state == DirectMemberState.ACTIVE } &&
                                            activated.compareAndSet(false, true)) onActive()
                                        if (members.all { it.state == DirectMemberState.ENDED })
                                            ended.compareAndSet(null, "All controller sessions ended")
                                        else if (!activated.get() && members.any { it.state == DirectMemberState.ENDED })
                                            ended.compareAndSet(null, "First snapshot not confirmed by every controller")
                                    }
                                }
                            }
                            try {
                                Executors.newSingleThreadExecutor { task ->
                                    Thread(task, "direct-udp-sender")
                                }.asCoroutineDispatcher().use { worker ->
                                    withContext(worker) {
                                        val gaps = DirectSendGaps()
                                        try {
                                            sendLoop(sender, socketTrace, invalidation, activated, ended, deadline, gaps)
                                        } finally {
                                            Log.i(REALTIME_TAG, "Direct UDP timing rate=$rate ${gaps.summary()} " +
                                                "lastLocalSequence=$lastSentSequence lastLocalSendElapsedMs=$lastSentAt " +
                                                "terminalSendAgeMs=${lastSentAt?.let { now() - it }} " +
                                                "snapshotAgeMs=${latest.get()?.let { now() - it.readyNs / 1_000_000 }} " +
                                                "routeInvalidation=${invalidation()} ${sender.summary()}")
                                        }
                                    }
                                }
                            } finally {
                                datagram.close()
                                diagnostics.forEach { it.cancel() }
                            }
                        }
                    }
                } finally {
                    socket.getAndSet(null)?.close()
                    closeDirectMembers(members)
                    report()
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            reason = directFailureReason(e, invalidation())
            // Exception messages and stack traces can contain session material.
            Log.w(REALTIME_TAG, "Direct UDP end=$reason exception=${e.javaClass.simpleName}")
        } finally {
            updateMetrics()
            output = null
            latest.set(null)
            realtimeOwner.unlock()
            if (!stopped.get() && currentCoroutineContext().isActive) {
                probe.finish(reason)
                onStop(reason)
            }
        }
    }

    private suspend fun sendLoop(sender: UdpDatagramSender, socketTrace: (Boolean) -> Unit,
        invalidation: () -> String?, activated: AtomicBoolean, ended: AtomicReference<String?>,
        preparationDeadline: Long, gaps: DirectSendGaps): String {
        return runDirectSender(
            rate, SystemClock::elapsedRealtimeNanos, latest::get, { lastPcm },
            terminal = {
                if (stopped.get()) "Stopped"
                else invalidation() ?: ended.get() ?: "First snapshot not confirmed by every controller"
                    .takeIf { !activated.get() && now() >= preparationDeadline }
            },
            waiting = { waiting ->
                probe.timeline.mark(if (waiting) PcmStage.UdpDelayStart else PcmStage.UdpWake)
            },
            timedOut = { producerStale, ageNs ->
                probe.finish("PCM timeout", if (producerStale) "direct-producer-age" else "direct-snapshot-age",
                    ageNs, DIRECT_PCM_TIMEOUT_MS * 1_000_000)
            },
            send = { packet, sequence ->
                val sent = sender.send(packet, socketTrace = socketTrace)
                val sentAt = now()
                recentSends.set((sequence % recentSends.length()).toInt(), SendAttempt(sequence, sentAt, sent))
                if (sent) {
                    lastSentAt?.let {
                        val gap = sentAt - it
                        gaps.add(gap)
                        largestSendGapMs = maxOf(largestSendGapMs, gap)
                    }
                    probe.timeline.mark(PcmStage.UdpSent)
                    lastSentAt = sentAt
                    lastSentSequence = sequence
                }
            }
        )
    }

    fun metrics() = updateMetrics()

    private fun updateMetrics() {
        output?.let { LocalModulationStatus.transport = it.summary() }
    }

    fun received(atMs: Long) {
        lastPcm = atMs
    }

    override fun close() {
        stopped.set(true)
        socket.get()?.close()
    }
}

internal enum class DirectMemberState { ACTIVE, UNKNOWN, ENDED }

internal fun directFailureReason(error: Exception, invalidation: String?): String {
    if (invalidation != null) return invalidation
    val end = when (error) {
        is RealtimeControlClient.EndSession -> error.reason
        is com.example.mclightingapp.SessionException ->
            RealtimeControlClient.sessionFailureEnd(error.failure)
        is java.net.SocketTimeoutException -> RealtimeControlClient.End.TIMEOUT
        is java.io.IOException -> RealtimeControlClient.End.NETWORK
        else -> RealtimeControlClient.End.PROTOCOL
    }
    return if (end == RealtimeControlClient.End.ROUTE_CHANGED) "Controller connection failed"
    else end.captureError() ?: "Unknown controller state"
}

internal class DirectUdpMember(val host: String, val client: RealtimeControlClient) {
    var reportedEnd: RealtimeControlClient.DirectEnd? = null
    @Volatile var phase = ControllerPhase.CHECKING
    var session = 0
    @Volatile var status = "Checking identity and authorization"
    @Volatile var state = DirectMemberState.UNKNOWN
        private set
    var initialTimeouts: Long? = null
        private set
    private var lastAccepted = 0L

    fun observe(result: RealtimeControlClient.DirectDiagnostics?, lastSent: Long) {
        if (state == DirectMemberState.ENDED) return
        state = when {
            result == null || result.sequence !in maxOf(1L, lastAccepted)..lastSent -> DirectMemberState.UNKNOWN
            result.active -> {
                lastAccepted = result.sequence
                if (initialTimeouts == null) initialTimeouts = result.timeouts
                DirectMemberState.ACTIVE
            }
            lastAccepted > 0 -> DirectMemberState.ENDED
            else -> DirectMemberState.UNKNOWN
        }
        status = when (state) {
            DirectMemberState.ACTIVE -> checkNotNull(result).summary
            DirectMemberState.UNKNOWN -> if (result == null) "Diagnostics unavailable" else "Session confirmation unavailable"
            DirectMemberState.ENDED -> "Session ended (sequence ${result?.sequence}, watchdog ${result?.timeouts})"
        }
        phase = when (state) {
            DirectMemberState.ACTIVE -> ControllerPhase.ACTIVE
            DirectMemberState.UNKNOWN -> ControllerPhase.UNKNOWN
            DirectMemberState.ENDED -> ControllerPhase.ENDED
        }
    }
}

internal suspend fun resolveBroadcastTargets(
    devices: List<Pair<String, String>>,
    discoverDeviceId: suspend (savedId: String, host: String) -> String?
): List<Pair<String, String>> {
    return devices.groupBy { (_, host) -> parseIpv4(host) }.values.map { entries ->
        if (entries.size == 1) return@map entries.single()
        val (savedId, host) = entries.first()
        val actualId = discoverDeviceId(savedId, host)
        entries.firstOrNull { it.first == actualId } ?: throw SessionException(SessionFailure.IDENTITY)
    }
}

internal suspend fun prepareDirectMembers(
    members: List<DirectUdpMember>, request: JsonObject, budgetMs: Long, report: () -> Unit
): String? = withTimeoutOrNull(budgetMs) {
    val group = request.has("stream")
    require(group || members.size == 1)
    val mask = requireNotNull(request["mask"]?.toString()?.toIntOrNull())
    require(mask in 1..7)
    val receipts = members.map { member ->
        async {
            try {
                member.status = "Opening ATAG v2"
                member.phase = ControllerPhase.OPENING
                report()
                val reply = member.client.openDirect(request) { member.session = it }
                require(reply["transport"]?.asString == "direct" &&
                    reply["version"]?.toString() == "2" &&
                    reply["port"]?.toString() == MODULATION_UDP_PORT.toString() &&
                    reply["mask"]?.toString() == mask.toString() &&
                    reply["stream"]?.asInt == (if (group) request["stream"].asInt else member.session))
                member.status = "Prepared"
                member.phase = ControllerPhase.PREPARED
                reply
            } catch (e: CancellationException) {
                member.status = "Preparation cancelled"
                member.phase = ControllerPhase.CANCELLED
                throw e
            } catch (e: Exception) {
                member.status = "ATAG v2 preparation rejected"
                member.phase = ControllerPhase.REJECTED
                throw e
            } finally {
                report()
            }
        }
    }.awaitAll()
    val token = (if (group) request else receipts.single())["token"].asString
    require(token.matches(Regex("[0-9a-f]{32}")))
    token
}

internal suspend fun closeDirectMembers(members: List<DirectUdpMember>) = withContext(NonCancellable) {
    members.filter { it.session > 0 && it.state != DirectMemberState.ENDED }.map { member ->
        launch {
            member.status += if (member.client.closeDirect(member.session)) " · closed" else " · awaiting expiry"
        }
    }.joinAll()
}

internal suspend fun readDirectDiagnostics(
    read: suspend () -> RealtimeControlClient.DirectDiagnostics?, onFailure: (RuntimeException) -> Unit
): RealtimeControlClient.DirectDiagnostics? = try {
    read()
} catch (e: CancellationException) {
    throw e
} catch (e: RuntimeException) {
    onFailure(e)
    null
}
