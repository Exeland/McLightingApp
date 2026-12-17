package com.example.mclightingapp.realtime

import com.dokar.quickjs.QuickJs
import com.dokar.quickjs.binding.function
import com.google.gson.JsonParser
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetSocketAddress
import java.util.concurrent.Executors

class DirectUdpHostTest {
    @Test fun releasingTheRouteObserverDoesNotReportNetworkLoss() {
        val released = RealtimeRouteObservation()
        released.release()
        assertFalse(released.current())
        assertFalse(released.invalidate(routeChanged = true))
        assertNull(released.invalidation())

        val lost = RealtimeRouteObservation()
        assertTrue(lost.invalidate(routeChanged = true))
        lost.release()
        assertEquals("Controller route changed", lost.invalidation())

        val changedSelection = RealtimeRouteObservation()
        assertTrue(changedSelection.invalidate(routeChanged = false))
        assertEquals("Controller selection changed", changedSelection.invalidation())
    }

    @Test fun onlyObservedInvalidationIsReportedAsRouteChange() {
        fun reason(failure: com.example.mclightingapp.SessionFailure) =
            directFailureReason(com.example.mclightingapp.SessionException(failure), null)
        assertEquals("Controller authorization required", reason(com.example.mclightingapp.SessionFailure.PASSWORD))
        assertEquals("Controller identity changed", reason(com.example.mclightingapp.SessionFailure.IDENTITY))
        assertEquals("Controller request timed out", reason(com.example.mclightingapp.SessionFailure.TIMEOUT))
        assertEquals("Controller connection failed", reason(com.example.mclightingapp.SessionFailure.NETWORK))
        assertEquals("Controller connection failed", reason(com.example.mclightingapp.SessionFailure.ROUTE))
        assertEquals("Invalid controller response", reason(com.example.mclightingapp.SessionFailure.PROTOCOL))
        assertEquals("Controller authorization required", directFailureReason(
            RealtimeControlClient.EndSession(RealtimeControlClient.End.AUTHORIZATION), null))
        assertEquals("Controller route changed", directFailureReason(
            java.net.SocketException(), "Controller route changed"))
    }

    @Test fun readsFirmwareLastEndWithoutUsingItAsCurrentSessionState() = runBlocking {
        RealtimeControlClientTest.Server().use { server ->
            server.udpDiagnostics = {
                """{"udp":{"version":1,"port":4210,"active":true,"sequence":5,"received":5,"valid":5,
                    "applied":5,"duplicate":0,"stale":0,"format_errors":0,"auth_errors":0,"timeouts":7,
                    "last_end":{"session_id":22,"end_reason":"watchdog","last_sequence":395,
                    "duration_ms":17000,"last_packet_age_ms":500,"max_packet_gap_ms":120,
                    "rx_valid":385,"rx_invalid":2,"rx_sequence_errors":0,"rx_token_errors":1,"rx_ip_errors":1}}}"""
            }
            val sample = requireNotNull(server.client().directDiagnostics())
            assertTrue(sample.active)
            assertEquals(5L, sample.sequence)
            assertEquals(RealtimeControlClient.DirectEnd(22, "watchdog", 395, 17000, 500, 120,
                385, 2, 0, 1, 1), sample.lastEnd)
        }
    }

    @Test fun unknownDiagnosticsAllowUdpAndOnlyConfirmedEndIsTerminal() {
        RealtimeControlClientTest.Server().use { server ->
            val member = DirectUdpMember("mock", server.client())
            val active = RealtimeControlClient.DirectDiagnostics(true, 5, "active", 3)
            val ended = active.copy(active = false, timeouts = 4)
            member.observe(ended, 6)
            assertEquals(DirectMemberState.UNKNOWN, member.state)
            member.observe(active, 6)
            assertEquals(DirectMemberState.ACTIVE, member.state)
            assertEquals(3L, member.initialTimeouts)
            DatagramSocket(0).use { receiver ->
                receiver.soTimeout = 500
                UdpDatagramSender(DatagramSocket(), InetSocketAddress("127.0.0.1", receiver.localPort),
                    { 0.0 }, { member.state != DirectMemberState.ENDED }).use { sender ->
                    member.observe(null, 6)
                    assertEquals(DirectMemberState.UNKNOWN, member.state)
                    assertTrue(sender.send(byteArrayOf(7)))
                    val datagram = DatagramPacket(ByteArray(16), 16)
                    receiver.receive(datagram)
                    assertEquals(7, datagram.data[0].toInt())

                    member.observe(ended.copy(sequence = 0), 7)
                    assertEquals(DirectMemberState.UNKNOWN, member.state)
                    member.observe(ended, 7)
                    assertEquals(DirectMemberState.ENDED, member.state)
                    member.observe(active, 7)
                    assertEquals(DirectMemberState.ENDED, member.state)
                    assertFalse(sender.send(byteArrayOf(8)))
                }
            }
        }
    }

    @Test fun diagnosticFailureDoesNotCancelTheTransportScope() = runBlocking {
        var failures = 0
        assertNull(readDirectDiagnostics({ throw IllegalStateException() }) { failures++ })
        assertEquals(1, failures)
        val active = RealtimeControlClient.DirectDiagnostics(true, 42, "active")
        assertEquals(active, readDirectDiagnostics({ active }) { fail() })
        val ended = RealtimeControlClient.DirectDiagnostics(false, 42, "inactive")
        assertEquals(ended, readDirectDiagnostics({ ended }) { fail() })
        try {
            readDirectDiagnostics({ throw kotlinx.coroutines.CancellationException() }) { fail() }
            fail("Stop cancellation must propagate")
        } catch (_: kotlinx.coroutines.CancellationException) {
            assertEquals(1, failures)
        }
    }

    @Test fun timedOutDiagnosticCanBeFollowedByAValidSample() = runBlocking {
        RealtimeControlClientTest.Server().use { server ->
            server.udpDiagnostics = {
                Thread.sleep(800)
                "{}"
            }
            val client = server.client()
            assertNull(client.directDiagnostics())
            server.udpDiagnostics = {
                """{"udp":{"version":1,"port":4210,"active":true,"sequence":5,"received":5,"valid":5,
                    "applied":5,"duplicate":0,"stale":0,"format_errors":0,"auth_errors":0,"timeouts":0}}"""
            }
            assertEquals(5L, client.directDiagnostics()?.sequence)
        }
    }

    @Test fun unicastRequiresAnExplicitMatchingMask() = runBlocking {
        RealtimeControlClientTest.Server().use { server ->
            val token = "00112233445566778899aabbccddeeff"
            server.udpOpen = """{"session":42,"transport":"direct","version":2,"port":4210,"stream":42,"mask":7,"token":"$token"}"""
            val request = JsonParser().parse("""{"realtime":true,"transport":"direct","mask":7}""").asJsonObject
            val single = listOf(DirectUdpMember("mock", server.client()))
            assertEquals(token, prepareDirectMembers(single, request, 4000) {})
            closeDirectMembers(single)
            assertTrue(server.ended.get())

            server.ended.set(false)
            request.addProperty("mask", 1)
            val partial = listOf(DirectUdpMember("mock", server.client()))
            try {
                prepareDirectMembers(partial, request, 4000) {}
                fail("A partial stream requires the firmware to confirm its mask")
            } catch (_: IllegalArgumentException) {
                assertEquals(42, partial.single().session)
            } finally {
                closeDirectMembers(partial)
            }
            assertTrue(server.ended.get())
        }
    }

    @Test fun everyNonzeroMaskIsForwardedAndConfirmedForUnicastAndGroups() = runBlocking {
        for (mask in 1..7) {
            withGroup { first, second, members, request ->
                request.addProperty("mask", mask)
                first.udpOpen = receipt(42, mask = mask)
                second.udpOpen = receipt(43, mask = mask)
                try {
                    assertEquals(request["token"].asString, prepareDirectMembers(members, request, 4000) {})
                    assertEquals(request, first.bodies.single())
                    assertEquals(request, second.bodies.single())
                } finally {
                    closeDirectMembers(members)
                }
                request.remove("stream")
                request.remove("token")
                first.udpOpen = receipt(42, stream = 42, mask = mask).dropLast(1) +
                    ""","token":"00112233445566778899aabbccddeeff"}"""
                try {
                    assertNotNull(prepareDirectMembers(members.take(1), request, 4000) {})
                    assertEquals(request, first.bodies.last())
                } finally {
                    closeDirectMembers(members.take(1))
                }
            }
        }
    }

    @Test fun broadcastUsesTheDiscoveredIdentityWhenSavedAddressesOverlap() = runBlocking {
        val stale = "old-controller" to "10.10.0.1"
        val live = "current-controller" to "10.10.0.1"
        val other = "other-controller" to "10.10.0.3"
        val saved = listOf(stale, live, other)
        val discoveries = mutableListOf<String>()
        val targets = resolveBroadcastTargets(saved) { _, host ->
            discoveries.add(host)
            live.first
        }
        assertEquals(listOf(live, other), targets)
        assertEquals(listOf("10.10.0.1"), discoveries)
        try {
            resolveBroadcastTargets(saved) { _, _ -> "unrecognized-controller" }
            fail("An unknown identity must not be added to the broadcast session")
        } catch (e: com.example.mclightingapp.SessionException) {
            assertEquals(com.example.mclightingapp.SessionFailure.IDENTITY, e.failure)
        }
    }

    @Test fun broadcastWithOneReceiverUsesTheSharedStreamAndToken() = runBlocking {
        withGroup { first, second, members, request ->
            val receivers = members.take(1)
            try {
                assertEquals(request["token"].asString, prepareDirectMembers(receivers, request, 4000) {})
                assertEquals(42, receivers.single().session)
                assertEquals(request, first.bodies.single())
                assertTrue(second.bodies.isEmpty())
            } finally {
                closeDirectMembers(receivers)
            }
            assertTrue(first.ended.get())
        }
    }

    @Test fun delayedGroupUsesOneTokenAndClosesLocalSessions() = runBlocking {
        withGroup { first, second, members, request ->
            second.udpOpenLatency = 650
            members[0].client.authorizeDirect(null)
            assertEquals(request["token"].asString, prepareDirectMembers(members, request, 4000) {})
            assertEquals(listOf(42, 43), members.map { it.session })
            assertEquals(request, first.bodies.single())
            assertEquals(request, second.bodies.single())
            members[0].observe(RealtimeControlClient.DirectDiagnostics(true, 5, "active"), 5)
            members[0].observe(RealtimeControlClient.DirectDiagnostics(false, 5, "inactive"), 5)
            closeDirectMembers(members)
            assertFalse(first.ended.get())
            assertTrue(second.ended.get())
            assertEquals(43, second.bodies.last()["session"].asInt)
        }
    }

    @Test fun rejectedOrExpiredPreparationReleasesOpenedMembers() = runBlocking {
        for (expired in listOf(false, true)) {
            withGroup { first, second, members, request ->
                second.udpOpenLatency = 800
                if (!expired) second.udpOpenCode = 409
                try {
                    if (expired) {
                        assertNull(prepareDirectMembers(members, request, 500) {})
                    } else {
                        try {
                            prepareDirectMembers(members, request, 4000) {}
                            fail("Partial preparation succeeded")
                        } catch (_: java.io.IOException) {
                            assertEquals("ATAG v2 preparation rejected", members[1].status)
                        }
                    }
                } finally {
                    closeDirectMembers(members)
                }
                assertTrue(first.ended.get())
                assertEquals(42, first.bodies.last()["session"].asInt)
                assertEquals(expired, second.ended.get())
            }
        }
    }

    private suspend fun withGroup(
        test: suspend (RealtimeControlClientTest.Server, RealtimeControlClientTest.Server,
            List<DirectUdpMember>, com.google.gson.JsonObject) -> Unit
    ) {
        RealtimeControlClientTest.Server().use { first ->
            RealtimeControlClientTest.Server().use { second ->
                first.udpOpen = receipt(42)
                second.udpOpen = receipt(43)
                val request = com.google.gson.JsonObject().apply {
                    addProperty("realtime", true)
                    addProperty("transport", "direct")
                    addProperty("stream", 99)
                    addProperty("mask", 1)
                    addProperty("token", "00112233445566778899aabbccddeeff")
                }
                test(first, second, listOf(first, second).map { DirectUdpMember("mock", it.client()) }, request)
            }
        }
    }

    private fun receipt(session: Int, stream: Int = 99, mask: Int = 1) =
        """{"session":$session,"transport":"direct","version":2,"port":4210,"stream":$stream,"mask":$mask}"""

    @Test fun cachedRouteAllowsSendUntilInvalidated() {
        val routeCurrent = java.util.concurrent.atomic.AtomicBoolean(true)
        DatagramSocket(0).use { receiver ->
            receiver.soTimeout = 500
            val socket = DatagramSocket()
            UdpDatagramSender(socket, InetSocketAddress("127.0.0.1", receiver.localPort),
                { 0.0 }, routeCurrent::get).use { sender ->
                val packet = byteArrayOf(1, 2, 3)
                assertTrue(sender.send(packet))
                receiver.receive(DatagramPacket(ByteArray(16), 16))
                routeCurrent.set(false)
                socket.close()
                assertFalse(sender.send(packet))
                assertTrue(socket.isClosed)
            }
        }
    }

    @Test fun canonicalVectorAndPcmThroughQuickJsAndDatagramSocket() {
        val assets = checkNotNull(File(checkNotNull(System.getProperty("audio.localBridge"))).parentFile)
        val imported = File(checkNotNull(System.getProperty("audio.assets")))
        fun asset(path: String) = assets.resolve(path).takeIf { it.isFile }?.readText()
            ?: imported.resolve(path).readText()
        val token = "00112233445566778899aabbccddeeff"

        val vector = "4d4c020078563412${token}0101780201a00303ff8000"
        val template = vector.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
        writeDirectSequence(template, 1)
        writeDirectSequence(template, 0x12345678)
        assertEquals(vector, template.joinToString("") { "%02x".format(it) })
        for (rate in listOf(10, 25, 50)) {
            Executors.newSingleThreadExecutor().asCoroutineDispatcher().use { dispatcher ->
                runBlocking(dispatcher) {
                    DatagramSocket(0).use { receiver ->
                        receiver.soTimeout = 500
                        var now = 0.0
                        var frame = 0
                        var latest: DirectSnapshot? = null
                        val sender = UdpDatagramSender(DatagramSocket(),
                            InetSocketAddress("127.0.0.1", receiver.localPort), { now }, { true })
                        sender.use {
                            QuickJs.create(dispatcher).use { runtime ->
                                runtime.function("nextPcm") { _: Array<Any?> -> ByteArray(1920) }
                                runtime.function("nextFrame") { _: Array<Any?> ->
                                    listOf("pcm", frame.toDouble(), now, frame * 960.0, now)
                                }
                                runtime.loadDirectPcm(::asset, { now }) { latest = it }
                                runtime.evaluate<Unit>("directStart({mask:7,minSpeed:120,maxSpeed:120}, '$token')")
                                repeat(40) {
                                    now += 20
                                    frame++
                                    runtime.evaluate<Unit>("udpPcm()")
                                }
                                val snapshot = checkNotNull(latest)
                                assertTrue(snapshot.isFresh((now * 1e6).toLong(), DIRECT_PCM_TIMEOUT_MS * 1_000_000))
                                assertFalse(snapshot.isFresh(snapshot.readyNs + DIRECT_PCM_TIMEOUT_MS * 1_000_000,
                                    DIRECT_PCM_TIMEOUT_MS * 1_000_000))
                                val packet = snapshot.packet.copyOf()
                                writeDirectSequence(packet, 0x12345678)
                                assertTrue(sender.send(packet))
                                val received = DatagramPacket(ByteArray(512), 512)
                                receiver.receive(received)
                                assertArrayEquals(packet, received.data.copyOf(received.length))
                                assertEquals("4d4c020078563412", packet.take(8).joinToString("") { "%02x".format(it) })
                                val cadence = DirectSendCadence(rate, 0)
                                val period = 1_000_000_000L / rate
                                assertTrue(cadence.due(0))
                                assertFalse(cadence.due(period - 1))
                                assertTrue(cadence.due(period * 5 + 2))
                                assertFalse(cadence.due(period * 5 + 2))
                                assertEquals(period * 6, cadence.deadlineNs)
                                runtime.evaluate<Unit>("udpStop()")
                                assertNull(latest)
                            }
                        }
                    }
                }
            }
        }
    }
}
