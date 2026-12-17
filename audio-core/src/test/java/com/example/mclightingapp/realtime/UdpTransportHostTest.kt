package com.example.mclightingapp.realtime

import com.dokar.quickjs.QuickJs
import com.dokar.quickjs.binding.function
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetSocketAddress
import java.net.SocketException
import java.net.SocketTimeoutException
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

class UdpTransportHostTest {
    private val assets = checkNotNull(File(checkNotNull(System.getProperty("audio.localBridge"))).parentFile)
    private val fixtures = File(checkNotNull(System.getProperty("audio.v1Fixtures"))).resolve("fixtures")
    private val identity = """{"session":42,"transport":"udp","version":1,"port":4210,"token":"0123456789abcdef0123456789abcdef"}"""

    @Test fun sevenPcmReferencesAtEachUdpRate() {
        val vectors = fixtures.resolve("modulation-002a-vectors.mjs").readText()
        val json = vectors.substringAfter("export const vectors = ").trim().removeSuffix(";")
        val references = JsonParser().parse(json).asJsonArray
        assertEquals(7, references.size())
        for (rate in listOf(10, 25, 50)) {
            for (reference in references) onQuickJs { runtime ->
                val vector = reference.asJsonObject
                val input = Input(fixtures.resolve(vector["file"].asString).readBytes())
                var sequence = 1
                val pulses = mutableListOf<Int>()
                val ticks = mutableListOf<Double>()
                input.bind(runtime, rate) { text, expires ->
                    val packet = payload(text)
                    assertEquals(++sequence, packet["sequence"].asInt)
                    assertTrue(text.toByteArray().size <= 512)
                    if (packet.has("mod")) {
                        assertPulse(packet)
                        assertTrue(checkNotNull(expires) > input.now)
                        pulses += sequence
                    } else assertTrue(packet["keepalive"].asBoolean)
                    ticks += input.now
                    true
                }
                runtime.evaluate<Unit>("udpStart($identity)")
                val duration = input.pcm.size / 96
                val period = 1000 / rate
                var close: String? = null
                for (time in 0..(duration + 400)) {
                    input.now = time.toDouble()
                    if (time in 20..duration && time % 20 == 0) input.feed(runtime)
                    if (time % period == 0) {
                        close = runtime.evaluate<String?>("udpTick()")
                        if (close != null) break
                    }
                }
                assertEquals("pcm-timeout", close)
                assertTrue(ticks.zipWithNext().all { (left, right) -> right - left == period.toDouble() })
                val metrics = payload(runtime.evaluate("udpMetrics()"))
                val speed = metrics.getAsJsonObject("stats").getAsJsonObject("speed")
                assertEquals(vector["name"].asString, vector.getAsJsonArray("accents").size(), metrics["accents"].asInt)
                assertEquals(speed["formed"].asInt, speed["sent"].asInt + speed["dropped"].asInt)
                assertEquals(pulses.size, speed["sent"].asInt)
                if (metrics["accents"].asInt > 0) assertTrue(vector["name"].asString, pulses.isNotEmpty())
            }
        }
    }

    @Test fun quickJsPcmProducesPulseAndKeepaliveOverRealUdp() = verifySocketFlow(expirePulse = false)

    @Test fun quickJsPcmThroughSocketRechecksExpiryAndNeverReplaysLostPulse() =
        verifySocketFlow(expirePulse = true)

    private fun verifySocketFlow(expirePulse: Boolean) = onQuickJs { runtime ->
        DatagramSocket(0).use { receiver ->
            receiver.soTimeout = 500
            var attempts = 0
            val socket = object : DatagramSocket() {
                override fun send(packet: DatagramPacket) {
                    if (++attempts == 2) throw SocketException("simulated local send failure")
                    super.send(packet)
                }
            }
            val input = Input(fixtures.resolve("modulation-002a-single.pcm").readBytes())
            var nativeNow = 0.0
            UdpDatagramSender(socket, destination(receiver), { nativeNow }, { true }).use { sender ->
                val attemptsByJs = mutableListOf<JsonObject>()
                val received = mutableListOf<JsonObject>()
                input.bind(runtime, 50) { text, expires ->
                    attemptsByJs += payload(text)
                    // Time passes after the controller checks freshness and forms the JSON.
                    nativeNow = if (expirePulse) expires ?: input.now else input.now
                    val submitted = sender.send(text, expires)
                    if (submitted) received += receive(receiver)
                    submitted
                }
                runtime.evaluate<Unit>("udpStart($identity)")
                repeat(input.pcm.size / 1920) {
                    input.now += 20
                    input.feed(runtime)
                    assertNull(runtime.evaluate<String?>("udpTick()"))
                }
                assertEquals(1, attemptsByJs.count { it.has("mod") })
                val pulses = received.filter { it.has("mod") }
                assertEquals(if (expirePulse) 0 else 1, pulses.size)
                pulses.forEach(::assertPulse)
                assertEquals(if (expirePulse) 2 else 1, attemptsByJs.size - received.size)
                assertEquals(2, received.first()["sequence"].asInt)
                assertEquals(4, received[1]["sequence"].asInt)
                val metrics = payload(runtime.evaluate("udpMetrics()"))
                val speed = metrics.getAsJsonObject("stats").getAsJsonObject("speed")
                assertEquals(if (expirePulse) 1 else 0, speed["sendFailed"].asInt)
                assertEquals(if (expirePulse) 0 else 1, speed["sent"].asInt)
                assertFalse(speed.has("accepted"))
            }
            assertTrue(socket.isClosed)
        }
    }

    @Test fun authorizedHandshakeAndActiveStopThenStartUseDifferentSessions() {
        server().use { server ->
            server.authorized.set(false)
            DatagramSocket(0).use { receiver ->
                receiver.soTimeout = 600
                for (id in listOf(42, 43)) onQuickJs { runtime ->
                    val opening = identity.replace("\"session\":42", "\"session\":$id")
                    server.udpOpen = opening
                    val started = CompletableDeferred<Unit>()
                    val quietDuringBase = AtomicBoolean(false)
                    val closedBeforeHttp = AtomicBoolean(false)
                    server.update = {
                        receiver.soTimeout = 60
                        try {
                            receive(receiver)
                        } catch (_: SocketTimeoutException) {
                            quietDuringBase.set(true)
                        } finally {
                            receiver.soTimeout = 600
                        }
                    }
                    val input = Input(ByteArray(1920))
                    UdpDatagramSender(DatagramSocket(), destination(receiver), { input.now }, server.route::get).use { sender ->
                        val stop = AtomicBoolean(false)
                        server.beforeClose = { closedBeforeHttp.set(stop.get()) }
                        input.bind(runtime, 25, sender::send)
                        val job = launch {
                            server.client().runUdp("test123", 120, ::clock, {
                                sender.close()
                                stop.set(true)
                            }, start = {
                                runtime.evaluate<Unit>("udpStart($it)")
                                started.complete(Unit)
                            }, tick = {
                                if (input.now == 0.0) {
                                    input.now = 20.0
                                    runtime.evaluate<String?>("udpTick()")
                                } else null
                            }, onServer = {})
                        }
                        try {
                            withTimeout(2000) { started.await() }
                            assertTrue(quietDuringBase.get())
                            val packet = withContext(Dispatchers.IO) { receive(receiver) }
                            assertEquals(id, packet["session"].asInt)
                            assertEquals(2, packet["sequence"].asInt)
                            assertTrue(packet["keepalive"].asBoolean)
                        } finally {
                            job.cancelAndJoin()
                        }
                        assertTrue(closedBeforeHttp.get())
                        assertFalse(sender.send("""{"keepalive":true}""", null))
                    }
                }
                assertThrows(SocketTimeoutException::class.java) { receive(receiver) }
            }
            assertEquals(listOf("cmd=pswd test123"), server.login)
            assertEquals(listOf(42, 43), server.bodies.filter { it.has("speed") }.map { it["session"].asInt })
            assertTrue(server.bodies.filter { it.has("sequence") }.all { it["sequence"].asInt == 1 })
            assertEquals(6, server.bodies.size)
        }
    }

    @Test fun rejectsUnsupportedOpeningAndBaseWithoutStarting() = runBlocking {
        server().use { server ->
            server.udpDiagnostics = { "{}" }
            assertEquals(RealtimeControlClient.End.UNSUPPORTED, handshakeFailure(server))
            assertTrue(server.bodies.isEmpty())

            server.udpDiagnostics = { diagnostics(false) }
            server.udpOpenCode = 409
            assertEquals(RealtimeControlClient.End.CONFLICT, handshakeFailure(server))
            assertEquals(1, server.bodies.size)
            assertFalse(server.ended.get())

            server.bodies.clear()
            server.udpOpenCode = 200
            server.updateCode = 409
            assertEquals(RealtimeControlClient.End.CONFLICT, handshakeFailure(server))
            assertEquals(3, server.bodies.size)
            assertTrue(server.ended.get())
        }
    }

    @Test fun sourceTimeoutClosesAndUnavailableHttpDoesNotRetry() = runBlocking {
        server().use { server ->
            server.dropClose = true
            val stopped = AtomicBoolean(false)
            var pcm: Long? = null
            val end = withTimeout(2500) {
                server.client(rate = 50).runUdp(null, 120, { pcm ?: clock() }, { stopped.set(true) },
                    start = { pcm = clock() - 230 },
                    tick = { null }, onServer = {})
            }
            assertEquals(RealtimeControlClient.End.SOURCE_STALE, end)
            assertTrue(stopped.get())
            assertFalse(server.ended.get())
            assertEquals(1, server.bodies.count { !it["realtime"].asBoolean })
        }
    }

    @Test fun routeChangeStopsWithoutSendingCloseOnAnotherRoute() = runBlocking {
        server().use { server ->
            val closed = AtomicBoolean(false)
            val end = server.client().runUdp(null, 120, ::clock, { closed.set(true) },
                start = {}, tick = { server.route.set(false); null }, onServer = {})
            assertEquals(RealtimeControlClient.End.ROUTE_CHANGED, end)
            assertTrue(closed.get())
            assertEquals(2, server.bodies.size)
        }
    }

    @Test fun confirmedInactiveStopsWithoutReopening() = runBlocking {
        server().use { server ->
            val closed = AtomicBoolean(false)
            val reports = mutableListOf<String>()
            var ticks = 0
            val end = withTimeout(4000) {
                server.client().runUdp(null, 120, ::clock, { closed.set(true) }, start = {},
                    tick = { ticks++; null }, onServer = { reports += it })
            }
            assertEquals(RealtimeControlClient.End.CONFLICT, end)
            assertTrue(closed.get())
            assertTrue(ticks > 5)
            assertTrue(reports.single().contains("inactive"))
            assertEquals(2, server.bodies.size)
        }
    }

    private fun server() = RealtimeControlClientTest.Server().apply {
        udpOpen = identity
        udpDiagnostics = { diagnostics(false) }
    }

    private suspend fun handshakeFailure(server: RealtimeControlClientTest.Server) =
        server.client().runUdp(null, 120, ::clock, {},
            start = { error("Session unexpectedly started") }, tick = { error("Unexpected UDP tick") },
            onServer = {})

    private fun assertPulse(packet: JsonObject) {
        val mod = packet.getAsJsonObject("mod")
        assertEquals("pulse", mod["type"].asString)
        assertEquals("speed", mod["target"].asString)
        assertEquals(0, mod["slot"].asInt)
        assertTrue(mod["restart"].asBoolean)
    }

    private fun diagnostics(active: Boolean) =
        """{"udp":{"version":1,"port":4210,"active":$active,"received":1,"valid":1,"applied":0,
            "duplicate":0,"stale":0,"format_errors":0,"auth_errors":0,"timeouts":0,"sequence":2}}"""

    private fun destination(receiver: DatagramSocket) = InetSocketAddress("127.0.0.1", receiver.localPort)

    private fun receive(socket: DatagramSocket): JsonObject {
        val packet = DatagramPacket(ByteArray(513), 513)
        socket.receive(packet)
        assertTrue(packet.length <= 512)
        return payload(String(packet.data, 0, packet.length, Charsets.UTF_8))
    }

    private fun payload(json: String) = JsonParser().parse(json).asJsonObject
    private fun clock() = System.nanoTime() / 1_000_000

    private inner class Input(val pcm: ByteArray) {
        var now = 0.0
        private var sequence = 0
        private var position = 0
        private var block = ByteArray(0)

        suspend fun bind(runtime: QuickJs, rate: Int, send: (String, Double?) -> Boolean) {
            runtime.function("nextPcm") { _: Array<Any?> -> block }
            runtime.function("nextFrame") { _: Array<Any?> -> listOf("fixture", sequence, now, position, now) }
            runtime.loadUdpPcm({ assets.resolve(it).readText() }, """{"fixedSpeed":120}""", rate, { now }, send)
        }

        suspend fun feed(runtime: QuickJs) {
            val end = (position * 2 + 1920).coerceAtMost(pcm.size)
            block = pcm.copyOfRange(position * 2, end)
            runtime.evaluate<Unit>("udpPcm()")
            position = end / 2
            sequence++
        }
    }

    private fun onQuickJs(test: suspend CoroutineScope.(QuickJs) -> Unit) {
        Executors.newSingleThreadExecutor().asCoroutineDispatcher().use { dispatcher ->
            runBlocking(dispatcher) { QuickJs.create(dispatcher).use { test(it) } }
        }
    }
}
