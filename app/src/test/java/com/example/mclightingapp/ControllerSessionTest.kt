package com.example.mclightingapp

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.runBlocking
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import org.junit.Assert.*
import org.junit.Test
import java.net.InetSocketAddress
import java.net.URLDecoder
import java.util.concurrent.CopyOnWriteArrayList

class ControllerSessionTest {
    @Test fun webStatusSupportRequiresAnActiveSessionAndExactContractVersion() = withController { sim ->
        val session = sim.client()
        sim.active = true
        assertTrue(session.hasSession())
        assertFalse(session.reportsWebStatus)
        sim.webStatusVersion = "1"
        assertTrue(session.hasSession())
        assertTrue(session.reportsWebStatus)
        sim.active = false
        assertFalse(session.hasSession())
        assertFalse(session.reportsWebStatus)
        sim.active = true
        sim.webStatusVersion = "2"
        assertTrue(session.hasSession())
        assertFalse(session.reportsWebStatus)
    }

    @Test fun loginReusesSessionAndRecoversAfterExpiryOrRestart() = withController { sim ->
        assertFalse(sim.client().hasSession())
        sim.client().login(sim.password)
        assertTrue(sim.client().hasSession())
        assertEquals(1, sim.commands.size)
        sim.active = false
        assertFalse(sim.client().hasSession())
        sim.client().login(sim.password)
        assertTrue(sim.client().hasSession())
        sim.active = false
        assertFalse(sim.client().hasSession())
        assertEquals(2, sim.commands.size)
    }

    @Test fun rejectsChangedPasswordAndDistinguishesBusy() = withController { sim ->
        val old = sim.password
        sim.password = "changed password"
        expectFailure(SessionFailure.PASSWORD) { sim.client().login(old) }
        sim.busy = true
        expectFailure(SessionFailure.BUSY) { sim.client().login(sim.password) }
        sim.busy = false
        sim.client().login(sim.password)
        assertTrue(sim.client().hasSession())
    }

    @Test fun confirmedLoginDoesNotDependOnAnotherDiscoveryResponse() = withController { sim ->
        sim.discoveryOpensOnlyBeforeLogin = true
        sim.client().login(sim.password)
        assertTrue(sim.active)
        assertEquals(1, sim.commands.size)
    }

    @Test fun checksProtectedResponseEvenWhenPostReturnsOk() = withController { sim ->
        sim.createSession = false
        expectFailure(SessionFailure.PROTOCOL) { sim.client().login(sim.password) }
        sim.createSession = true
        sim.commandReply = "unexpected"
        expectFailure(SessionFailure.PROTOCOL) { sim.client().login(sim.password) }
    }

    @Test fun refusesWrongIdentityRedirectAndLostRouteBeforeSendingPassword() = withController { sim ->
        expectFailure(SessionFailure.IDENTITY) { sim.client(id = "mclighting-010203040506").login(sim.password) }
        sim.redirectDiscovery = true
        expectFailure(SessionFailure.REDIRECT) { sim.client().login(sim.password) }
        sim.redirectDiscovery = false
        expectFailure(SessionFailure.ROUTE) { sim.client(route = { false }).login(sim.password) }
        assertTrue(sim.commands.isEmpty())
    }

    @Test fun postRedirectIsNeverFollowed() = withController { sim ->
        sim.redirectPost = true
        expectFailure(SessionFailure.REDIRECT) { sim.client().login(sim.password) }
        assertEquals(listOf("pswd ${sim.password}"), sim.commands)
        assertEquals(0, sim.redirectTargetHits)
    }

    @Test fun logoutClearsSessionWithoutReauthentication() = withController { sim ->
        sim.client().login(sim.password)
        sim.client().logout()
        assertFalse(sim.client().hasSession())
        assertEquals(listOf("pswd ${sim.password}", "logout"), sim.commands)
    }

    @Test fun differentOriginsCanUseTheSameIdentityAfterAddressChange() = withController { first ->
        val requestedId = first.id
        withController { second ->
            second.password = "different password"
            expectFailure(SessionFailure.PASSWORD) { second.client(id = requestedId).login(first.password) }
            second.password = first.password
            second.client(id = requestedId).login(first.password)
            assertFalse(first.client().hasSession())
            assertTrue(second.client().hasSession())
        }
    }

    @Test fun separateControllersRequireTheirOwnPasswords() = withController { first ->
        withController { second ->
            second.id = "mclighting-010203040506"
            second.password = "another secret"
            expectFailure(SessionFailure.IDENTITY) { second.client(id = first.id).login(first.password) }
            assertTrue(second.commands.isEmpty())
            first.client().login(first.password)
            second.client().login(second.password)
            assertTrue(first.client().hasSession())
            assertTrue(second.client().hasSession())
        }
    }

    @Test fun passwordUsesFirmwareByteBounds() {
        assertTrue(validControllerPassword("x"))
        assertTrue(validControllerPassword("a".repeat(31)))
        assertFalse(validControllerPassword("a".repeat(32)))
        assertFalse(validControllerPassword("é".repeat(16)))
        assertFalse(validControllerPassword("line\nbreak"))
        assertFalse(validControllerPassword(""))
    }

    @Test fun unreachableControllerIsANetworkFailure() = runBlocking {
        var client: ControllerSession? = null
        withController { client = it.client() }
        expectFailure(SessionFailure.NETWORK) { requireNotNull(client).login("some password") }
    }

    private suspend fun expectFailure(failure: SessionFailure, operation: suspend () -> Unit) {
        try {
            operation()
            fail("Expected $failure")
        } catch (e: SessionException) {
            assertEquals(failure, e.failure)
        }
    }

    private fun withController(execute: suspend (Simulator) -> Unit) {
        Simulator().use { runBlocking { execute(it) } }
    }

    private class Simulator : AutoCloseable {
        private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        var id = "mclighting-aabbccddeeff"
        @Volatile var password = "p+%&= 😀 \" /"
        @Volatile var active = false
        @Volatile var webStatusVersion: String? = null
        @Volatile var createSession = true
        @Volatile var commandReply = "OK"
        @Volatile var redirectDiscovery = false
        @Volatile var discoveryOpensOnlyBeforeLogin = false
        @Volatile var redirectPost = false
        @Volatile var busy = false
        @Volatile var redirectTargetHits = 0
        val commands = CopyOnWriteArrayList<String>()

        init {
            server.createContext("/") { exchange ->
                exchange.use {
                    when (exchange.requestURI.path) {
                        "/discovery.json" -> if (redirectDiscovery) redirect(exchange) else if (discoveryOpensOnlyBeforeLogin && active)
                            reply(exchange, 503) else
                            reply(exchange, 200, """{"type":"McLighting","name":"esp_test","id":"$id","firmware":"McLightingIDF","version":"0.2.0","api_version":1}""")
                        "/info.json" -> if (active) {
                            webStatusVersion?.let { exchange.responseHeaders.set("McLighting-Web-Status", it) }
                            reply(exchange, 200, """{"firmware":"McLightingIDF"}""")
                        } else reply(exchange, 404)
                        "/run" -> handleCommand(exchange)
                        "/redirect-target" -> {
                            redirectTargetHits++
                            reply(exchange, 200)
                        }
                        else -> reply(exchange, 404)
                    }
                }
            }
            server.start()
        }

        private fun handleCommand(exchange: HttpExchange) {
            val command = URLDecoder.decode(exchange.requestURI.rawQuery.removePrefix("cmd="), "UTF-8")
            check(exchange.requestMethod == "POST")
            commands.add(command)
            when {
                redirectPost -> redirect(exchange)
                busy -> reply(exchange, 503)
                command == "pswd $password" -> {
                    active = createSession
                    reply(exchange, 200, commandReply)
                }
                command == "logout" && active -> {
                    active = false
                    reply(exchange, 200, "OK")
                }
                else -> reply(exchange, 404)
            }
        }

        private fun redirect(exchange: HttpExchange) {
            exchange.responseHeaders.add("Location", "http://127.0.0.1:${server.address.port}/redirect-target")
            reply(exchange, 307)
        }

        fun client(id: String = this.id, route: () -> Boolean = { true }) = ControllerSession(
            HttpUrl.parse("http://127.0.0.1:${server.address.port}/")!!, id, OkHttpClient(), route
        )

        private fun reply(exchange: HttpExchange, status: Int, body: String = "") {
            exchange.responseHeaders.set("Connection", "close")
            val bytes = body.toByteArray(Charsets.UTF_8)
            exchange.sendResponseHeaders(status, if (bytes.isEmpty()) -1 else bytes.size.toLong())
            if (bytes.isNotEmpty()) exchange.responseBody.write(bytes)
        }

        override fun close() = server.stop(0)
    }
}
