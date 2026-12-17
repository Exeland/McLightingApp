package com.example.mclightingapp.realtime

import com.dokar.quickjs.QuickJs
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.*
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import org.junit.Assert.*
import org.junit.Test
import java.net.InetSocketAddress
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

class RealtimeControlClientTest {
    @Test fun quickJsPublishesValidatedSnapshotsAndInvalidation() {
        Executors.newSingleThreadExecutor().asCoroutineDispatcher().use { dispatcher ->
            runBlocking(dispatcher) {
                QuickJs.create(dispatcher).use { runtime ->
                    val received = mutableListOf<RealtimeParameters?>()
                    runtime.bindRealtimeSnapshots { mask, speed, brightness, r, g, b, fresh ->
                        received += if (fresh) RealtimeParameters(mask, speed, brightness, r, g, b) else null
                    }
                    assertTrue(runtime.evaluate<Boolean>("publishRealtimeSnapshot(7, 0, 255, 1, 2, 3, true)"))
                    assertFalse(runtime.evaluate<Boolean>("publishRealtimeSnapshot(7, 0.1, 255, 1, 2, 3, true)"))
                    assertTrue(runtime.evaluate<Boolean>("publishRealtimeSnapshot(0, 0, 0, 0, 0, 0, false)"))
                    assertEquals(listOf(RealtimeParameters(7, 0, 255, 1, 2, 3), null), received)
                }
            }
        }
    }

    internal class Server : AutoCloseable {
        val bodies = CopyOnWriteArrayList<JsonObject>()
        val peers = CopyOnWriteArrayList<Int>()
        val authorized = AtomicBoolean(true)
        val route = AtomicBoolean(true)
        val refusedLogin = AtomicBoolean(false)
        val login = CopyOnWriteArrayList<String>()
        val ended = AtomicBoolean(false)
        @Volatile var sessionToken = 42
        @Volatile var loseAfterApply = false
        val applied = CopyOnWriteArrayList<JsonObject>()
        @Volatile var modulationVersion: Int? = null
        @Volatile var udpOpen: String? = null
        @Volatile var udpOpenCode = 200
        @Volatile var udpOpenLatency = 0L
        @Volatile var dropClose = false
        @Volatile var udpDiagnostics: (() -> String)? = null
        @Volatile var updateCode = 200
        @Volatile var discoveryId = "mclighting-ab12cd34ef57"
        @Volatile var latency = 0L
        @Volatile var bodyLatency = 0L
        @Volatile var beforeClose: () -> Unit = {}
        @Volatile var disconnect = false
        @Volatile var update: () -> Unit = {}
        private val executor = Executors.newCachedThreadPool()
        private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            this.executor = this@Server.executor
            createContext("/") { exchange ->
                exchange.use {
                    var code = 200
                    val text = when (it.requestURI.path) {
                        "/discovery.json" -> """{"type":"McLighting","name":"test","id":"$discoveryId","firmware":"McLightingIDF","version":"0.2.2","api_version":1}"""
                        "/info.json" -> if (authorized.get()) """{"firmware":"McLightingIDF"}""" else {
                            code = 404
                            ""
                        }
                        "/run" -> {
                            assertEquals("POST", it.requestMethod)
                            login += it.requestURI.query
                            if (refusedLogin.get()) {
                                code = 404
                                ""
                            } else {
                                authorized.set(true)
                                "OK"
                            }
                        }
                        "/state.json" -> """{"color":[255,0,0]}"""
                        "/control.json" -> {
                            if (it.requestMethod == "GET") {
                                val body = udpDiagnostics?.invoke()
                                    ?: modulationVersion?.let { """{"modulation_version":$it}""" } ?: "{}"
                                val bytes = body.toByteArray()
                                it.sendResponseHeaders(200, bytes.size.toLong())
                                it.responseBody.write(bytes)
                                return@createContext
                            }
                            assertEquals("POST", it.requestMethod)
                            assertEquals("application/json; charset=utf-8", it.requestHeaders.getFirst("Content-Type"))
                            val raw = it.requestBody.readBytes()
                            assertTrue(raw.size <= 384)
                            val body = JsonParser().parse(raw.toString(Charsets.UTF_8)).asJsonObject
                            if (body.has("sequence")) peers += it.remoteAddress.port
                            bodies += body
                            when {
                                body.has("sequence") -> {
                                    update()
                                    if (disconnect) return@createContext
                                    if (updateCode == 200) applied += body
                                    if (loseAfterApply) return@createContext
                                    Thread.sleep(latency)
                                    code = updateCode
                                    if (code == 503) it.responseHeaders.add("Retry-After", "0")
                                    "OK"
                                }
                                body.get("realtime").asBoolean -> {
                                    if (body.get("transport")?.asString in listOf("udp", "direct")) {
                                        Thread.sleep(udpOpenLatency)
                                        code = udpOpenCode
                                        if (code == 200) checkNotNull(udpOpen) else ""
                                    } else """{"session":$sessionToken}"""
                                }
                                else -> {
                                    beforeClose()
                                    if (dropClose) return@createContext
                                    ended.set(true)
                                    "OK"
                                }
                            }
                        }
                        else -> error("Unexpected path")
                    }
                    val bytes = text.toByteArray()
                    it.sendResponseHeaders(code, bytes.size.toLong())
                    if (it.requestURI.path == "/control.json" && text == "OK" && bodyLatency > 0) Thread.sleep(bodyLatency)
                    it.responseBody.write(bytes)
                }
            }
            start()
        }

        fun client(
            rate: Int = 25,
            selected: () -> Boolean = route::get,
            onActive: () -> Unit = {},
            onStopping: (RealtimeControlClient.End) -> Unit = {},
            reportRequest: (RealtimeRequestTrace.Summary) -> Unit = {},
            report: (RealtimeControlClient.Diagnostics) -> Unit = {}
        ) = RealtimeControlClient(HttpUrl.parse("http://127.0.0.1:${server.address.port}/")!!,
            "mclighting-ab12cd34ef57", OkHttpClient(), selected, rate, report = report,
            onActive = onActive, onStopping = onStopping, reportRequest = reportRequest)

        override fun close() {
            server.stop(0)
            executor.shutdownNow()
        }
    }

    private fun RealtimeControlClient.offer(value: Int = 42, mask: Int = 7, fresh: Boolean = true) =
        sink.publish(mask, value, value, value, 2, 255, fresh)

    private suspend fun await(predicate: () -> Boolean) = withTimeout(3000) {
        while (!predicate()) delay(5)
    }

    @Test fun contractMaskSequencesKeepAliveAndStop() = runBlocking {
        Server().use { server ->
            val client = server.client()
            client.offer(mask = 1)
            val job = launch { client.run() }
            await { server.bodies.size >= 3 }
            client.offer(mask = 2)
            await { server.bodies.any { it.has("brightness") } }
            client.offer(mask = 4)
            await { server.bodies.any { it.has("color") } }
            client.offer(128)
            await { server.bodies.any { it.has("speed") && it.has("color") } }
            job.cancelAndJoin()
            assertEquals("""{"realtime":true}""", server.bodies.first().toString())
            assertEquals("""{"realtime":false,"session":42}""", server.bodies.last().toString())
            val updates = server.bodies.drop(1).dropLast(1)
            assertEquals((1..updates.size).toList(), updates.map { it.get("sequence").asInt })
            assertTrue(updates.all { it.get("session").asInt == 42 })
            assertEquals(setOf("realtime", "session", "sequence", "speed"), updates.first().keySet())
            assertEquals(setOf("r", "g", "b"), updates.last().getAsJsonObject("color").keySet())
            assertEquals(1, server.peers.distinct().size)
        }
    }

    @Test fun slowResponseUsesOnlyLatestSnapshot() = runBlocking {
        Server().use { server ->
            server.latency = 160
            var diagnostics: RealtimeControlClient.Diagnostics? = null
            val client = server.client(50, report = { diagnostics = it })
            server.update = { if (server.bodies.size == 2) (1..200).forEach { client.offer(it) } }
            client.offer(0)
            val job = launch { client.run() }
            await { server.bodies.size >= 3 }
            assertEquals(listOf(0, 200), server.bodies.drop(1).take(2).map { it.get("speed").asInt })
            job.cancelAndJoin()
            assertTrue(diagnostics!!.superseded >= 199)
        }
    }

    @Test fun staleSourceAndExplicitInvalidationClose() = runBlocking {
        for (invalidate in listOf(false, true)) Server().use { server ->
            val client = server.client(10)
            client.offer()
            val run = async { client.run() }
            await { server.bodies.size >= 2 }
            if (invalidate) client.offer(fresh = false)
            assertEquals(RealtimeControlClient.End.SOURCE_STALE, withTimeout(3000) { run.await() })
            assertTrue(server.ended.get())
        }
    }

    @Test fun manualTakeoverAndAuthorizationNeverReopen() = runBlocking {
        for ((status, reason) in listOf(409 to RealtimeControlClient.End.CONFLICT,
            404 to RealtimeControlClient.End.AUTHORIZATION, 400 to RealtimeControlClient.End.HTTP_ERROR,
            503 to RealtimeControlClient.End.HTTP_ERROR)) {
            Server().use { server ->
                server.updateCode = status
                val client = server.client()
                client.offer()
                assertEquals(reason, client.run())
                delay(110)
                assertEquals(2, server.bodies.size)
                assertFalse(server.ended.get())
            }
        }
    }

    @Test fun loginUsesEncodedPasswordAndRefusalDoesNotOpen() = runBlocking {
        for (refused in listOf(false, true)) Server().use { server ->
            server.authorized.set(false)
            server.refusedLogin.set(refused)
            server.updateCode = 409
            val client = server.client()
            client.offer()
            val source = launch {
                while (isActive) {
                    delay(20)
                    client.offer()
                }
            }
            try {
                assertEquals(if (refused) RealtimeControlClient.End.AUTHORIZATION else
                    RealtimeControlClient.End.CONFLICT, client.run("a+b&c"))
            } finally {
                source.cancelAndJoin()
            }
            assertEquals(listOf("cmd=pswd a+b&c"), server.login)
            assertEquals(if (refused) 0 else 2, server.bodies.size)
        }
    }

    @Test fun wrongIdentityNeverReceivesCredentialsOrControl() = runBlocking {
        Server().use { server ->
            server.authorized.set(false)
            server.discoveryId = "mclighting-ab12cd34ef58"
            val client = server.client()
            client.offer()
            assertEquals(RealtimeControlClient.End.IDENTITY, client.run("secret"))
            assertTrue(server.login.isEmpty())
            assertTrue(server.bodies.isEmpty())
        }
    }

    @Test fun connectionLossAndTimeoutDiscardSession() = runBlocking {
        for (disconnect in listOf(false, true)) Server().use { server ->
            server.disconnect = disconnect
            server.latency = 600
            val client = server.client()
            client.offer()
            assertEquals(if (disconnect) RealtimeControlClient.End.NETWORK else
                RealtimeControlClient.End.TIMEOUT, client.run())
            assertEquals(2, server.bodies.size)
        }
    }

    @Test fun networkOrControllerChangeStopsWithoutSendingOnNewRoute() = runBlocking {
        for (changeNetwork in listOf(false, true)) Server().use { server ->
            val sameController = AtomicBoolean(true)
            server.update = {
                if (changeNetwork) server.route.set(false) else sameController.set(false)
            }
            val client = server.client(selected = { server.route.get() && sameController.get() })
            client.offer()
            val source = launch {
                while (isActive) {
                    delay(20)
                    client.offer()
                }
            }
            try {
                assertEquals(RealtimeControlClient.End.ROUTE_CHANGED, client.run())
            } finally {
                source.cancelAndJoin()
            }
            assertEquals(2, server.bodies.size)
            assertFalse(server.ended.get())
        }
    }
}
