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

    @Test fun firmwareRejectsUnverifiedTargetsAndConfirmsOnlyTheNewRunningVersion() = withController { sim ->
        val hardware = "mclighting-esp8266-ota-f0000"
        val image = byteArrayOf(3, 5, 7)
        val bundled = EmbeddedFirmware(hardware, "0.10.0", "b".repeat(64), 1, image.size, "a".repeat(64))
        val session = sim.client()
        suspend fun upload() = session.uploadFirmware(bundled, image, { true }) {}
        assertEquals(ControllerSession.OtaReply.BLOCKED, upload())
        sim.active = true
        sim.hardware = "other"
        assertEquals(ControllerSession.OtaReply.BLOCKED, upload())
        sim.hardware = hardware
        sim.version = "1.0.0"
        assertEquals(ControllerSession.OtaReply.BLOCKED, upload())
        sim.version = "0.9.0"
        assertEquals(ControllerSession.OtaReply.BLOCKED, sim.client(id = "mclighting-010203040506")
            .uploadFirmware(bundled, image, { true }) {})
        assertTrue(sim.commands.isEmpty())
        sim.otaStatus = 500
        assertEquals(ControllerSession.OtaReply.UNCONFIRMED, upload())
        sim.otaStatus = 200
        assertEquals(ControllerSession.OtaReply.REBOOTING, upload())
        assertArrayEquals(image, sim.lastImage)
        assertFalse(bundled.confirmed(session.discoveryFirmware()))

        var attempts = 0
        assertTrue(awaitFirmwareBoot(bundled, read = { session.discoveryFirmware() }, pause = {
            when (++attempts) {
                1 -> sim.redirectDiscovery = true
                2 -> {
                    sim.redirectDiscovery = false
                    sim.id = "mclighting-010203040506"
                    sim.version = bundled.version
                }
                3 -> {
                    sim.id = "mclighting-aabbccddeeff"
                    sim.build = "c".repeat(64)
                }
                4 -> sim.build = bundled.build
            }
        }, timeout = 3000))
        assertEquals(4, attempts)
        assertEquals(listOf("ota", "ota"), sim.commands)
    }

    @Test fun legacyMigrationRequiresMatchingDiscoveryAndFreshExplicitConsent() = withController { sim ->
        val bundled = EmbeddedFirmware("mclighting-esp8266-ota-f0000", "0.2.1", "b".repeat(64), 1, 3, "a".repeat(64))
        val session = sim.client()
        sim.active = true
        val withoutSdk = requireNotNull(session.firmwareInfo())
        assertEquals(FirmwareStatus.LEGACY_CONFIRM, bundled.status(withoutSdk))
        sim.sdk = "v3.4-dirty"
        val inspected = requireNotNull(session.firmwareInfo())
        assertEquals(FirmwareStatus.LEGACY_CONFIRM, bundled.status(inspected))
        suspend fun upload(consent: InstalledFirmware? = null) =
            session.uploadFirmware(bundled, byteArrayOf(3, 5, 7), { true }, consent) {}
        assertEquals(ControllerSession.OtaReply.BLOCKED, upload())
        sim.discoveryVersion = "0.1.9"
        assertEquals(ControllerSession.OtaReply.BLOCKED, upload(inspected))
        sim.discoveryVersion = null
        sim.sdk = "v5.5"
        assertEquals(ControllerSession.OtaReply.BLOCKED, upload(inspected))
        sim.sdk = "v3.4-dirty"
        sim.hardware = "other"
        assertEquals(ControllerSession.OtaReply.BLOCKED, upload(inspected))
        sim.hardware = ""
        sim.revision = "changed"
        assertEquals(ControllerSession.OtaReply.BLOCKED, upload(inspected))
        assertTrue(sim.commands.isEmpty())
        sim.revision = ""
        sim.otaStatus = 200
        assertEquals(ControllerSession.OtaReply.REBOOTING, upload(inspected))
        assertEquals(listOf("ota"), sim.commands)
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
        @Volatile var version = "0.2.0"
        @Volatile var hardware = ""
        @Volatile var build = ""
        @Volatile var otaStatus = 500
        @Volatile var lastImage: ByteArray? = null
        @Volatile var discoveryVersion: String? = null
        @Volatile var sdk = ""
        @Volatile var revision = ""
        private fun firmwareFields(reportedVersion: String = version) = """"firmware":"McLightingIDF","version":"$reportedVersion","api_version":1""" +
            (if (hardware.isNotEmpty()) ""","hardware_id":"$hardware"""" else "") +
            (if (build.isNotEmpty()) ""","build_id":"$build"""" else "") +
            (if (sdk.isNotEmpty()) ""","sdk_version":"$sdk"""" else "") +
            (if (revision.isNotEmpty()) ""","git_revision":"$revision"""" else "")
        val commands = CopyOnWriteArrayList<String>()

        init {
            server.createContext("/") { exchange ->
                exchange.use {
                    when (exchange.requestURI.path) {
                        "/discovery.json" -> if (redirectDiscovery) redirect(exchange) else if (discoveryOpensOnlyBeforeLogin && active)
                            reply(exchange, 503) else
                            reply(exchange, 200, """{"type":"McLighting","name":"esp_test","id":"$id",${firmwareFields(discoveryVersion ?: version)}}""")
                        "/info.json" -> if (active) {
                            webStatusVersion?.let { exchange.responseHeaders.set("McLighting-Web-Status", it) }
                            reply(exchange, 200, """{${firmwareFields()}}""")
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
                command == "ota" && active -> {
                    lastImage = exchange.requestBody.readBytes()
                    assertEquals("application/octet-stream", exchange.requestHeaders.getFirst("Content-Type"))
                    assertEquals(lastImage!!.size.toString(), exchange.requestHeaders.getFirst("Content-Length"))
                    reply(exchange, otaStatus, "File uploaded successfully - reboot in 5s!")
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
