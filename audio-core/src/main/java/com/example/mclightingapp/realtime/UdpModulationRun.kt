package com.example.mclightingapp.realtime

import android.content.Context
import android.os.SystemClock
import com.example.mclightingapp.formatIpv4
import com.google.gson.JsonParser
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import okhttp3.HttpUrl
import java.net.DatagramSocket
import java.net.InetSocketAddress
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

internal class UdpModulationRun(
    private val context: Context, private val rate: Int, private val options: String,
    private val password: String?, private val expectedDevice: Pair<String, String>,
    private val onActive: () -> Unit, private val onStop: (String?) -> Unit
) : AutoCloseable {
    private val now = SystemClock::elapsedRealtime
    private fun nowPrecise() = SystemClock.elapsedRealtimeNanos() / 1e6
    private val socket = AtomicReference<DatagramSocket>()
    private val stopped = AtomicBoolean(false)
    @Volatile private var lastPcm: Long? = null
    private var sender: UdpDatagramSender? = null
    private val scheduler = LocalUdpState(JsonParser().parse(options).asJsonObject, rate)
    val state get() = scheduler.core

    suspend fun run(started: () -> Unit) {
        if (!realtimeOwner.tryLock()) {
            onStop("Realtime transport already in use")
            return
        }
        var reason = "Controller route unavailable"
        val invalidated = AtomicBoolean(false)
        try {
            if (stopped.get()) return
            val selected = openSelectedRealtimeRoute(context, expectedDevice) {
                invalidated.set(true)
                socket.get()?.close()
            } ?: return
            selected.use {
                DatagramSocket(null).use { datagram ->
                    socket.set(datagram)
                    if (stopped.get()) return
                    if (!selected.current()) {
                        reason = "Controller route changed"
                        return
                    }
                    selected.route.socketNetwork?.bindSocket(datagram)
                    val host = formatIpv4(selected.address)
                    val output = UdpDatagramSender(datagram, InetSocketAddress(host, MODULATION_UDP_PORT),
                        ::nowPrecise) {
                        !stopped.get() && lastPcm?.let { now() - it < 250 } == true && selected.current()
                    }
                    sender = output
                    val client = RealtimeControlClient(
                        HttpUrl.Builder().scheme("http").host(host).build(), selected.id,
                        selected.route.client(selected.manager), selected.current, rate, now,
                        onActive = onActive
                    )
                    val end = client.runUdp(password, scheduler.baseSpeed, { lastPcm }, output::close,
                        start = { receipt ->
                            scheduler.start(nowPrecise(), receipt)
                            started()
                        },
                        tick = {
                            scheduler.tick(nowPrecise()) { body, port, expires ->
                                port == MODULATION_UDP_PORT && output.send(body.toString(), expires)
                            }
                        },
                        onServer = { LocalModulationStatus.request = it }
                    )
                    reason = if (end == RealtimeControlClient.End.UNSUPPORTED) "Controller does not support UDP modulation"
                    else end.captureError() ?: "UDP session ended"
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            reason = if (invalidated.get()) "Controller route changed" else "UDP transport failed"
        } finally {
            socket.getAndSet(null)?.close()
            sender?.let { LocalModulationStatus.transport = it.summary() }
            sender = null
            realtimeOwner.unlock()
            if (!stopped.get() && currentCoroutineContext().isActive) onStop(reason)
        }
    }

    fun received(atMs: Long) {
        lastPcm = atMs
    }

    fun summary(): String {
        sender?.let { LocalModulationStatus.transport = it.summary() }
        return scheduler.summary()
    }

    override fun close() {
        stopped.set(true)
        socket.get()?.close()
    }
}
