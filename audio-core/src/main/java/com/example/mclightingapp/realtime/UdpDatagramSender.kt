package com.example.mclightingapp.realtime

import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetSocketAddress
import java.util.concurrent.atomic.AtomicLong

internal const val MODULATION_UDP_PORT = 4210
internal const val MODULATION_UDP_LIMIT = 512

/** A session owns its socket. A tick submits immediately and the adapter retains no payloads. */
internal class UdpDatagramSender(
    private val socket: DatagramSocket, private val destination: InetSocketAddress,
    private val now: () -> Double, private val current: () -> Boolean
) : AutoCloseable {
    private val submitted = AtomicLong()
    private val sent = AtomicLong()
    private val dropped = AtomicLong()
    private val errors = AtomicLong()

    fun send(json: String, expiresAtMs: Double?) = send(json.toByteArray(Charsets.UTF_8), expiresAtMs)

    fun send(payload: ByteArray, expiresAtMs: Double? = null, socketTrace: ((Boolean) -> Unit)? = null): Boolean {
        submitted.incrementAndGet()
        if (payload.size !in 1..MODULATION_UDP_LIMIT || socket.isClosed || !current() ||
            expiresAtMs != null && (!expiresAtMs.isFinite() || now() >= expiresAtMs)) {
            dropped.incrementAndGet()
            return false
        }
        return try {
            val packet = DatagramPacket(payload, payload.size, destination)
            socketTrace?.invoke(true)
            try {
                socket.send(packet)
            } finally {
                socketTrace?.invoke(false)
            }
            sent.incrementAndGet()
            true
        } catch (_: IOException) {
            if (socket.isClosed) dropped.incrementAndGet() else errors.incrementAndGet()
            false
        }
    }

    fun summary() = "UDP datagrams: ${submitted.get()} handed off, ${sent.get()} sent by socket, " +
        "${dropped.get()} dropped, ${errors.get()} send errors"

    override fun close() = socket.close()
}
