package com.example.mclightingapp

import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import java.net.InetSocketAddress
import java.util.concurrent.CountDownLatch

class ScannerDeviceTest {
    @Test fun controllerSocketSelectionKeepsWifiOnlyWithoutVpn() {
        org.junit.Assert.assertEquals("wifi", controllerSocketNetwork("wifi", vpnActive = false))
        org.junit.Assert.assertNull(controllerSocketNetwork("wifi", vpnActive = true))
        org.junit.Assert.assertNull(controllerSocketNetwork<String>(null, vpnActive = true))
    }

    @Test fun subnetAndTransport() {
        val ip = parseIpv4("192.168.3.10")!!
        assertEquals("192.168.2.1", formatIpv4(hostRange(ip, 23).first))
        assertEquals("192.168.3.254", formatIpv4(hostRange(ip, 23).last))
        assertEquals(6L, hostRange(ip, 29).last - hostRange(ip, 29).first + 1)
        assertEquals(ip..ip + 1, hostRange(ip, 31))
        assertEquals(ip..ip, hostRange(ip, 32))
        assertNull(parseIpv4("192.168.3.256"))
        assertTrue(isLocalTransport(true, false, false, false))
        assertTrue(isLocalTransport(false, true, false, false))
        assertFalse(isLocalTransport(false, false, true, false))
        assertFalse(isLocalTransport(true, false, false, true))
        assertFalse(isLocalTransport(false, false, false, false))
    }

    @Test fun vpnAllowsAnExplicitPrivateControllerWithoutExpandingDiscovery() {
        val own = parseIpv4("192.168.3.10")!!
        val hosts = hostRange(own, 24)
        val peer = parseIpv4("192.168.3.20")!!
        val routed = parseIpv4("172.31.0.10")!!
        val public = parseIpv4("8.8.8.8")!!
        assertTrue(controllerAddressAllowed(peer, own, hosts, vpn = false))
        assertFalse(controllerAddressAllowed(own, own, hosts, vpn = true))
        assertFalse(controllerAddressAllowed(routed, own, hosts, vpn = false))
        assertTrue(controllerAddressAllowed(routed, own, hosts, vpn = true))
        assertTrue(controllerAddressAllowed(routed, null, null, vpn = true))
        assertFalse(controllerAddressAllowed(public, null, null, vpn = true))
        assertEquals(listOf("192.168.3.20"),
            priorityPhases(hosts, own, null, listOf(formatIpv4(routed), formatIpv4(peer)), null).flatten())
    }

    @Test fun currentFirmwareAndRepeatedSearchWithDuplicateInputs() = withServer({ path ->
        when (path) {
            "/login.html" -> """<body class="login-page"><span aria-label="Exeland Lab"></span><button id="login_btn"></button><span class="brand-product">McLighting</span><input id="lgpsw"><script src="js/site.js"></script>"""
            else -> null
        }
    }) { address ->
        val scanner = ScannerDevice()
        repeat(2) {
            val started = System.nanoTime()
            val found = mutableListOf<DevListItem?>()
            scanner.scan(listOf(address, address)) { found.add(it) }
            assertEquals(listOf(DevListItem("McLighting", address, "")), found.map { it?.copy(lastSeen = null) })
            println("Current firmware simulator search: ${(System.nanoTime() - started) / 1_000_000} ms")
        }
    }

    @Test fun legacyFirmware() = withServer({ path ->
        when (path) {
            "/run?cmd=getdevtype" -> "McLighting"
            "/run?cmd=getname" -> "Living room"
            else -> null
        }
    }) { address ->
        ScannerDevice().scan(listOf(address)) { assertEquals("Living room", it?.name) }
    }

    @Test fun recoverySearchDoesNotProbeLegacyEndpoints() {
        val requests = java.util.concurrent.CopyOnWriteArrayList<String>()
        withServer({ path -> requests.add(path); null }) { address ->
            ScannerDevice().scan(listOf(address), discoveryOnly = true) { assertNull(it) }
        }
        assertEquals(listOf("/discovery.json"), requests)
    }

    @Test fun rejectsUnrelatedServerAndMalformedFirmwareInfo() {
        withServer({ "<html>McLighting</html>" }) { address ->
            ScannerDevice().scan(listOf(address)) { assertNull(it) }
        }
        withServer({ if (it == "/info.json") "invalid json" else "OK" }) { address ->
            ScannerDevice().scan(listOf(address)) { assertNull(it) }
        }
    }

    @Test fun absence() {
        var address = ""
        withServer({ null }) { address = it }
        runBlocking {
            ScannerDevice().scan(listOf(address)) { assertNull(it) }
        }
    }

    @Test fun timeoutAndCancellation() {
        val received = CountDownLatch(1)
        val release = CountDownLatch(1)
        try {
            withServer({
                received.countDown()
                release.await()
                null
            }) { address ->
                val scan = launch { ScannerDevice().scan(listOf(address)) { fail("Unexpected result") } }
                withContext(Dispatchers.IO) {
                    assertTrue(received.await(3, java.util.concurrent.TimeUnit.SECONDS))
                }
                withTimeout(700) { scan.cancelAndJoin() }
                withTimeout(4500) {
                    val failures = mutableListOf<ProbeFailure>()
                    ScannerDevice().scan(listOf(address), { failures.add(it) }) { assertNull(it) }
                    assertEquals(listOf(ProbeFailure.TIMEOUT), failures)
                }
            }
        } finally {
            release.countDown()
        }
    }

    private val discovery = """{"type":"McLighting","name":"esp_1964","id":"mclighting-aabbccddeeff","firmware":"McLightingIDF","version":"0.2.0","api_version":1}"""

    @Test fun discoveryUsesOneRequest() {
        val requests = java.util.concurrent.ConcurrentLinkedQueue<String>()
        withServer({ path -> requests.add(path); discovery }) { address ->
            val start = System.nanoTime()
            ScannerDevice().scan(listOf(address, address)) {
                assertEquals("mclighting-aabbccddeeff", it?.deviceId)
                assertEquals("0.2.0", it?.firmwareVersion)
                assertEquals(1, it?.discoveryApi)
            }
            println("Discovery v1 first and final result: ${(System.nanoTime() - start) / 1_000_000} ms")
        }
        assertEquals(listOf("/discovery.json"), requests.toList())
    }

    @Test fun invalidDiscoveryNeverFallsBack() {
        val responses = listOf("{", "{}", discovery.replace("0.2.0", ""), discovery.replace("esp_1964", "аб".repeat(8)),
            discovery.replace("McLightingIDF", "Unrelated"),
            discovery.replace(":1}", ":2}"), discovery.replace(":1}", ":\"1\"}"),
            discovery.replace("aabbccddeeff", "bad"), discovery + " ".repeat(2048))
        for (body in responses) {
            val requests = java.util.concurrent.ConcurrentLinkedQueue<String>()
            withServer({ path -> requests.add(path); body }) { address ->
                ScannerDevice().scan(listOf(address)) { assertNull(it) }
            }
            assertEquals(listOf("/discovery.json"), requests.toList())
        }
    }

    @Test fun identityTracksMovesAndDifferentControllers() {
        val old = parseDiscovery(discovery, "192.168.0.16")!!.copy(userName = "Desk")
        val moved = parseDiscovery(discovery, "192.168.0.42")!!
        val other = parseDiscovery(discovery.replace("aabbccddeeff", "000011112222"), old.ip)!!
        assertEquals(listOf(old), listOf(old).withObservation(other, add = false))
        val devices = listOf(old).withObservation(other, add = true).withObservation(moved, add = true)
        assertEquals(listOf(moved.copy(userName = "Desk"), other), devices)
        assertEquals(devices, devices.withObservation(moved, add = true))
    }

    @Test fun prioritiesAreLocalOrderedAndUnique() {
        val own = parseIpv4("10.10.0.3")!!
        val gateway = parseIpv4("10.10.0.1")!!
        assertEquals(listOf(listOf("10.10.0.20"), listOf("10.10.0.9"), listOf("10.10.0.1")),
            priorityPhases(hostRange(own, 24), own, "/10.10.0.20",
                listOf("10.10.0.9", "10.10.0.20", "10.10.0.3", "192.168.0.1"), gateway))
    }

    @Test fun bindingFailureAbortsSearchWithoutFallback() = runBlocking {
        val requests = java.util.concurrent.ConcurrentLinkedQueue<String>()
        val client = okhttp3.OkHttpClient.Builder().addInterceptor { chain ->
            requests.add(chain.request().url().encodedPath())
            throw java.net.SocketException("Binding socket to network 453 failed: EPERM")
        }.build()
        try {
            ScannerDevice(client).scan(listOf("127.0.0.1")) { fail("Unexpected result") }
            fail("Expected the scan to stop")
        } catch (e: ScannerDevice.ProbeException) {
            assertEquals(ProbeFailure.BINDING, e.failure)
        }
        assertEquals(listOf("/discovery.json"), requests.toList())
    }

    private fun withServer(reply: (String) -> String?, verify: suspend CoroutineScope.(String) -> Unit) {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val executor = java.util.concurrent.Executors.newCachedThreadPool()
        server.executor = executor
        server.createContext("/") { exchange ->
            try {
                val body = reply(exchange.requestURI.toString())?.toByteArray()
                if (body == null) exchange.sendResponseHeaders(404, -1)
                else {
                    exchange.sendResponseHeaders(200, body.size.toLong())
                    exchange.responseBody.write(body)
                }
            } finally {
                exchange.close()
            }
        }
        server.start()
        try {
            runBlocking { verify("127.0.0.1:${server.address.port}") }
        } finally {
            server.stop(0)
            executor.shutdownNow()
        }
    }
}
