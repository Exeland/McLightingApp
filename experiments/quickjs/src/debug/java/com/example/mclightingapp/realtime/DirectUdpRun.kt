package com.example.mclightingapp.realtime

import android.content.Context
import android.os.SystemClock
import android.util.Log
import com.dokar.quickjs.QuickJs
import com.dokar.quickjs.binding.function
import com.example.mclightingapp.formatIpv4
import com.example.mclightingapp.parseIpv4
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import kotlinx.coroutines.*
import okhttp3.HttpUrl
import java.net.DatagramSocket
import java.net.InetSocketAddress
import java.util.concurrent.Executors
import com.example.mclightingapp.audio.PcmStage
import com.example.mclightingapp.audio.StallProbe
import android.os.Trace
import java.security.SecureRandom
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

internal const val DIRECT_PCM_TIMEOUT_MS = 2500L

internal suspend fun QuickJs.loadDirectPcm(asset: (String) -> String, now: () -> Double,
    onFft: () -> Unit = {}, publish: (DirectSnapshot?) -> Unit) {
    for (name in listOf("audio_protocol", "audio_analyzer", "direct/audio_modulator",
        "direct/audio_direct_stream", "direct/audio_direct_atag")) {
        addModule("$name.mjs", asset("$name.mjs"))
    }
    function("realtimeNow") { _: Array<Any?> -> now() }
    function("directFftReady") { _: Array<Any?> -> onFft() }
    function("directClear") { _: Array<Any?> -> publish(null) }
    function("directPublish") { args: Array<Any?> ->
        val readyNs = ((args[0] as Number).toDouble() * 1e6).toLong()
        publish(DirectSnapshot(readyNs, ByteArray(args.size - 1) { (args[it + 1] as Number).toByte() }))
    }
    evaluate<Unit>(asset("pcm-bridge.mjs"), asModule = true)
    evaluate<Unit>(asset("direct-pcm.mjs"), asModule = true)
}

internal class DirectUdpRun(
    private val context: Context, private val rate: Int, private val options: String,
    private val password: String?, private val devices: List<Pair<String, String>>,
    private val onActive: () -> Unit, private val onStop: (String?) -> Unit,
    private val probe: StallProbe
) : PcmUdpRun {
    private val socket = AtomicReference<DatagramSocket>()
    private val stopped = AtomicBoolean()
    @Volatile private var lastPcm: Long? = null
    private var output: UdpDatagramSender? = null
    @Volatile private var lastSentSequence = 0L
    @Volatile private var lastSentAt: Long? = null
    @Volatile private var largestSendGapMs = 0L
    private val latest = AtomicReference<DirectSnapshot?>()
    private val mask = JsonParser().parse(options).asJsonObject["mask"].asInt
    private fun now() = SystemClock.elapsedRealtime()
    private fun precise() = SystemClock.elapsedRealtimeNanos() / 1e6
    private fun fresh() = lastPcm?.let { now() - it < DIRECT_PCM_TIMEOUT_MS } == true

    override suspend fun load(runtime: QuickJs, asset: (String) -> String) =
        runtime.loadDirectPcm(asset, ::precise, { probe.timeline.mark(PcmStage.Fft) }) { snapshot ->
            if (snapshot != null) probe.timeline.mark(PcmStage.UdpPacketReady)
            latest.set(snapshot)
        }
    override suspend fun run(runtime: QuickJs, started: () -> Unit) {
        if (!realtimeOwner.tryLock()) {
            onStop("Realtime transport already in use")
            return
        }
        var routeCurrent: (() -> Boolean)? = null
        var reason = "Direct UDP preparation failed"
        fun recordFailure(error: Exception) {
            if (error is CancellationException || stopped.get()) return
            val age = lastPcm?.let { now() - it }
            when {
                runCatching { routeCurrent?.invoke() == false }.getOrDefault(false) ->
                    probe.finish("Controller route changed")
                lastSentSequence != 0L && (age == null || age >= DIRECT_PCM_TIMEOUT_MS) ->
                    probe.finish("PCM timeout", "direct-producer-age-after-exception",
                        age?.times(1_000_000) ?: -1, DIRECT_PCM_TIMEOUT_MS * 1_000_000)
                else -> probe.finish("Direct UDP runtime failed")
            }
        }
        try {
            val selected = openSelectedRealtimeRoute(context, devices.first()) { socket.get()?.close() }
                ?: return
            routeCurrent = selected.cachedCurrent
            selected.use {
                val hosts = devices.map { (_, host) -> requireNotNull(parseIpv4(host)) }
                require(hosts.distinct().size == hosts.size && devices.map { it.first }.distinct().size == devices.size)
                require(hosts.all(selected.route::allowsAddress))
                val group = devices.size > 1
                val destination = if (group) {
                    val local = requireNotNull(selected.route.local)
                    require(selected.route.vpn == null && local.prefix < 31 && hosts.all { it in local.hosts })
                    formatIpv4(local.hosts.last + 1)
                } else devices.first().second

                val members = devices.map { (id, host) ->
                    val http = selected.route.client(selected.manager)
                    DirectUdpMember(host, RealtimeControlClient(HttpUrl.Builder().scheme("http").host(host).build(),
                        id, http, selected.current, rate))
                }
                fun report() {
                    LocalModulationStatus.text = members.joinToString("\n") { "${it.host}  ${it.status}" }
                }
                report()
                try {
                    DatagramSocket(null).use { datagram ->
                        socket.set(datagram)
                        if (stopped.get() || !selected.current()) return
                        selected.route.socketNetwork?.bindSocket(datagram)
                        datagram.broadcast = group
                        require(mask in 1..7)
                        coroutineScope {
                            members.map { member ->
                                async {
                                    try {
                                        member.client.authorizeDirect(password)
                                        member.status = "Authorized"
                                    } catch (e: CancellationException) {
                                        throw e
                                    } catch (e: Exception) {
                                        member.status = "Identity, authorization or state check failed"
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
                        runtime.evaluate<Unit>("directStart($options, '$token')")
                        started()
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
                                            sendLoop(sender, socketTrace, selected.cachedCurrent, activated, ended, deadline, gaps)
                                        } finally {
                                            Log.i(REALTIME_TAG, "Direct UDP timing rate=$rate ${gaps.summary()}")
                                        }
                                    }
                                }
                            } catch (error: Exception) {
                                recordFailure(error)
                                throw error
                            } finally {
                                datagram.close()
                                diagnostics.forEach { it.cancel() }
                            }
                        }
                    }
                } catch (error: Exception) {
                    recordFailure(error)
                    throw error
                } finally {
                    if (!stopped.get() && currentCoroutineContext().isActive) probe.finish(reason)
                    socket.getAndSet(null)?.close()
                    closeDirectMembers(members)
                    report()
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            val routeChanged = runCatching { routeCurrent?.invoke() == false }.getOrDefault(false)
            reason = when {
                routeChanged -> "Controller route changed"
                lastSentSequence != 0L && !fresh() -> "PCM timeout"
                lastSentSequence != 0L -> "Direct UDP runtime failed"
                else -> reason
            }
            // Exception messages and stack traces can contain session material.
            Log.w(REALTIME_TAG, "Direct UDP end=$reason exception=${e.javaClass.simpleName}")
        } finally {
            updateMetrics()
            output = null
            latest.set(null)
            realtimeOwner.unlock()
            if (!stopped.get() && currentCoroutineContext().isActive) onStop(reason)
        }
    }

    private suspend fun sendLoop(sender: UdpDatagramSender, socketTrace: (Boolean) -> Unit,
        routeValid: () -> Boolean, activated: AtomicBoolean, ended: AtomicReference<String?>,
        preparationDeadline: Long, gaps: DirectSendGaps): String {
        return runDirectSender(
            rate, SystemClock::elapsedRealtimeNanos, latest::get, { lastPcm },
            terminal = {
                when {
                    stopped.get() || !routeValid() -> "Controller route changed"
                    ended.get() != null -> ended.get()
                    !activated.get() && now() >= preparationDeadline -> "First snapshot not confirmed by every controller"
                    else -> null
                }
            },
            waiting = { waiting ->
                probe.timeline.mark(if (waiting) PcmStage.UdpDelayStart else PcmStage.UdpWake)
            },
            timedOut = { producerStale, ageNs ->
                probe.finish("PCM timeout", if (producerStale) "direct-producer-age" else "direct-snapshot-age",
                    ageNs, DIRECT_PCM_TIMEOUT_MS * 1_000_000)
            },
            send = { packet, sequence ->
                if (sender.send(packet, socketTrace = socketTrace)) {
                    val sentAt = now()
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

    override suspend fun metrics(runtime: QuickJs) = updateMetrics()

    private fun updateMetrics() {
        output?.let { LocalModulationStatus.transport = it.summary() }
    }

    override fun received(atMs: Long) {
        lastPcm = atMs
    }

    override fun close() {
        stopped.set(true)
        socket.get()?.close()
    }
}

internal enum class DirectMemberState { ACTIVE, UNKNOWN, ENDED }

internal class DirectUdpMember(val host: String, val client: RealtimeControlClient) {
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
    }
}

internal suspend fun prepareDirectMembers(
    members: List<DirectUdpMember>, request: JsonObject, budgetMs: Long, report: () -> Unit
): String? = withTimeoutOrNull(budgetMs) {
    val group = members.size > 1
    val mask = requireNotNull(request["mask"]?.toString()?.toIntOrNull())
    require(mask in 1..7)
    val receipts = members.map { member ->
        async {
            try {
                member.status = "Opening ATAG v2"
                report()
                val reply = member.client.openDirect(request) { member.session = it }
                require(reply["transport"]?.asString == "direct" &&
                    reply["version"]?.toString() == "2" &&
                    reply["port"]?.toString() == MODULATION_UDP_PORT.toString() &&
                    reply["mask"]?.toString() == mask.toString() &&
                    reply["stream"]?.asInt == (if (group) request["stream"].asInt else member.session))
                member.status = "Prepared"
                reply
            } catch (e: CancellationException) {
                member.status = "Preparation cancelled"
                throw e
            } catch (e: Exception) {
                member.status = "ATAG v2 preparation rejected"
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
