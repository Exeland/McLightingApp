package com.example.mclightingapp.realtime

import android.content.Context
import android.os.SystemClock
import android.os.Trace
import android.util.Log
import com.example.mclightingapp.audio.DirectPcmProcessor
import com.example.mclightingapp.audio.PcmStage
import com.example.mclightingapp.audio.StallProbe
import com.example.mclightingapp.formatIpv4
import com.example.mclightingapp.realtime.LocalModulationStatus.ControllerPhase
import com.google.gson.JsonParser
import kotlinx.coroutines.*
import java.net.DatagramSocket
import java.net.InetSocketAddress
import java.security.SecureRandom
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

internal const val DIRECT_PCM_TIMEOUT_MS = 2500L
private const val ATAG_V3_WATCHDOG_MS = 500L

internal class DirectUdpRun(
    private val context: Context, private val rate: Int, private val options: String,
    private val devices: List<Pair<String, String>>,
    private val onActive: () -> Unit, private val onStop: (String?) -> Unit,
    private val probe: StallProbe, private val useSavedTargets: Boolean = false,
    private val forceBroadcast: Boolean = false
) : AutoCloseable {
    private val socket = AtomicReference<DatagramSocket>()
    private val stopped = AtomicBoolean()
    private val latest = AtomicReference<DirectSnapshot?>()
    @Volatile private var lastPcm: Long? = null
    @Volatile private var output: UdpDatagramSender? = null

    private fun freshPcm() =
        lastPcm?.let { SystemClock.elapsedRealtime() - it < DIRECT_PCM_TIMEOUT_MS } == true

    suspend fun run(started: (DirectPcmProcessor) -> Unit) {
        if (!realtimeOwner.tryLock()) {
            onStop("Realtime transport already in use")
            return
        }
        var invalidation: () -> String? = { null }
        var reason = "Controller connection failed"
        try {
            val streamId = ByteArray(16).also(SecureRandom()::nextBytes)
            val broadcast = forceBroadcast
            require(broadcast || devices.size == 1)
            val selected = openSelectedRealtimeRoute(context, devices.firstOrNull(),
                devices.takeIf { useSavedTargets }, broadcast) { socket.get()?.close() } ?: return
            invalidation = selected.invalidation
            selected.use {
                val destination = formatIpv4(selected.address)
                fun report(phase: ControllerPhase, message: String) {
                    LocalModulationStatus.controllers = listOf(LocalModulationStatus.Controller(destination, phase))
                    LocalModulationStatus.text = "ATAG v3 · $destination · $message"
                }
                report(ControllerPhase.WAITING_TO_SEND, "waiting to send")
                DatagramSocket(null).use { datagram ->
                    socket.set(datagram)
                    if (stopped.get() || !selected.current()) {
                        reason = invalidation() ?: reason
                        return
                    }
                    selected.route.socketNetwork?.bindSocket(datagram)
                    datagram.broadcast = broadcast
                    val sender = UdpDatagramSender(datagram, InetSocketAddress(destination, MODULATION_UDP_PORT),
                        { SystemClock.elapsedRealtimeNanos() / 1e6 }) {
                        !stopped.get() && selected.cachedCurrent() && freshPcm()
                    }
                    output = sender
                    if (withTimeoutOrNull(3000) {
                            while (!freshPcm()) delay(10)
                            true
                        } != true) {
                        reason = "PCM timeout"
                        probe.finish(reason, "direct-wait-for-fresh-pcm", -1, DIRECT_PCM_TIMEOUT_MS * 1_000_000)
                        return
                    }
                    val processor = DirectPcmProcessor(JsonParser().parse(options).asJsonObject, streamId,
                        clear = { latest.set(null) }, publish = {
                            probe.timeline.mark(PcmStage.Fft)
                            probe.timeline.mark(PcmStage.UdpPacketReady)
                            latest.set(it)
                        }, atagVersion = 3)
                    started(processor)
                    Executors.newSingleThreadExecutor { Thread(it, "direct-udp-sender") }
                        .asCoroutineDispatcher().use { worker ->
                            reason = withContext(worker) {
                                sendLoop(sender, invalidation) {
                                    report(ControllerPhase.SENDING_UNCONFIRMED, "sending · receipt unconfirmed")
                                    onActive()
                                }
                            }
                        }
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            reason = directFailureReason(e, invalidation())
            Log.w(REALTIME_TAG, "Direct UDP v3 end=$reason exception=${e.javaClass.simpleName}")
        } finally {
            socket.getAndSet(null)?.close()
            metrics()
            output = null
            latest.set(null)
            LocalModulationStatus.controllers = emptyList()
            LocalModulationStatus.text = ""
            realtimeOwner.unlock()
            if (!stopped.get() && currentCoroutineContext().isActive) {
                probe.finish(reason)
                onStop(reason)
            }
        }
    }

    private suspend fun sendLoop(sender: UdpDatagramSender, invalidation: () -> String?, onSent: () -> Unit): String {
        var lastSentAt: Long? = null
        val gaps = DirectSendGaps()
        val socketTrace: (Boolean) -> Unit = { entering ->
            if (entering) {
                probe.timeline.mark(PcmStage.UdpSocketEnter)
                Trace.beginSection("Direct.socket.send")
            } else {
                Trace.endSection()
                probe.timeline.mark(PcmStage.UdpSocketExit)
            }
        }
        try {
            return runDirectSender(
                rate, SystemClock::elapsedRealtimeNanos, latest::get, { lastPcm },
                terminal = {
                    if (stopped.get()) "Stopped" else invalidation() ?:
                        "UDP send interrupted".takeIf {
                            lastSentAt?.let { SystemClock.elapsedRealtime() - it >= ATAG_V3_WATCHDOG_MS } == true
                        }
                },
                waiting = { waiting ->
                    probe.timeline.mark(if (waiting) PcmStage.UdpDelayStart else PcmStage.UdpWake)
                },
                timedOut = { producerStale, ageNs ->
                    probe.finish("PCM timeout", if (producerStale) "direct-producer-age" else "direct-snapshot-age",
                        ageNs, DIRECT_PCM_TIMEOUT_MS * 1_000_000)
                },
                send = { packet, _ ->
                    if (sender.send(packet, socketTrace = socketTrace)) {
                        val sentAt = SystemClock.elapsedRealtime()
                        val previous = lastSentAt
                        lastSentAt = sentAt
                        if (previous == null) onSent() else gaps.add(sentAt - previous)
                        probe.timeline.mark(PcmStage.UdpSent)
                    }
                }
            )
        } finally {
            Log.i(REALTIME_TAG, "Direct UDP v3 timing rate=$rate ${gaps.summary()} ${sender.summary()}")
        }
    }

    fun metrics() {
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
