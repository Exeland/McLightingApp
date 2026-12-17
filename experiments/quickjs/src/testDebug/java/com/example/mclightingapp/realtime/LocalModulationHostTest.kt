package com.example.mclightingapp.realtime

import com.example.mclightingapp.audio.ModulationCaptureState
import com.dokar.quickjs.QuickJs
import com.dokar.quickjs.binding.function
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.util.concurrent.Executors

class LocalModulationHostTest {
    private val canonical = File(checkNotNull(System.getProperty("audio.v1")))
    private val fixtures = File(checkNotNull(System.getProperty("audio.v1Fixtures")))

    @Test fun sevenCanonicalVectors() = onQuickJs { runtime ->
        runtime.loadLocalModules { canonical.resolve(it.removePrefix("v1/")).readText() }
        for (name in listOf("audio_generator_model.mjs", "audio_trace.mjs",
            "fixtures/modulation-002a-vectors.mjs", "fixtures/check_modulation_002a.mjs")) {
            runtime.addModule("v1/$name", fixtures.resolve(name).readText())
        }
        runtime.function("readFixture") { args: Array<Any?> ->
            fixtures.resolve("fixtures").resolve(args.single() as String).readBytes()
        }
        runtime.evaluate<Unit>("""
            import { checkModulation002A } from './v1/fixtures/check_modulation_002a.mjs';
            globalThis.verifyVectors = () => checkModulation002A(path => {
                const bytes = readFixture(path.split('/').pop());
                const view = new DataView(bytes.buffer, bytes.byteOffset, bytes.byteLength);
                return Int16Array.from({length: bytes.byteLength / 2}, (_, i) => view.getInt16(2*i, true));
            });
        """.trimIndent(), asModule = true)
        assertEquals(7, runtime.evaluate<Int>("verifyVectors()"))
    }

    @Test fun supportedVersionAndSequentialTransport() = runBlocking {
        RealtimeControlClientTest.Server().use { server ->
            val old = Source()
            assertEquals(RealtimeControlClient.End.UNSUPPORTED, server.client().runLocal(null, old))
            assertTrue(server.bodies.isEmpty())
            server.modulationVersion = 1
            for (latency in listOf(50L, 100L, 200L, 400L)) {
                server.latency = latency
                server.bodies.clear()
                val source = Source()
                val result = withTimeout(3000) { server.client().runLocal(null, source) }
                assertEquals(if (latency == 400L) RealtimeControlClient.End.TIMEOUT
                    else RealtimeControlClient.End.STOPPED, result)
                assertEquals(listOf(if (latency == 400L) "unknown" else "accepted"), source.results)
                assertEquals(listOf(1), server.bodies.filter { it.has("sequence") }.map { it.get("sequence").asInt })
                assertFalse(server.bodies.last().get("realtime").asBoolean)
            }
        }
    }

    @Test fun conflictAndLostReplyEndWithoutRetry() = runBlocking {
        RealtimeControlClientTest.Server().use { server ->
            server.modulationVersion = 1
            server.updateCode = 409
            val conflict = Source()
            assertEquals(RealtimeControlClient.End.CONFLICT, server.client().runLocal(null, conflict))
            assertEquals(listOf("session-lost"), conflict.results)
            assertEquals(2, server.bodies.size)
            server.updateCode = 200
            server.disconnect = true
            val lost = Source()
            server.bodies.clear()
            assertEquals(RealtimeControlClient.End.NETWORK, server.client().runLocal(null, lost))
            assertEquals(listOf("unknown"), lost.results)
            assertEquals(1, server.bodies.count { it.has("sequence") })
            assertTrue(server.applied.isEmpty())

            server.bodies.clear()
            server.disconnect = false
            server.loseAfterApply = true
            val lostAfterApply = Source()
            assertEquals(RealtimeControlClient.End.NETWORK, server.client().runLocal(null, lostAfterApply))
            assertEquals(listOf("unknown"), lostAfterApply.results)
            assertEquals("pulse", server.applied.single().getAsJsonObject("mod").get("type").asString)
            assertEquals(1, server.bodies.count { it.has("sequence") })

            server.bodies.clear()
            server.loseAfterApply = false
            server.sessionToken = 43
            val restarted = Source()
            assertEquals(RealtimeControlClient.End.STOPPED, server.client().runLocal(null, restarted))
            val update = server.bodies.single { it.has("sequence") }
            assertEquals(43, update.get("session").asInt)
            assertEquals(1, update.get("sequence").asInt)
        }
    }

    @Test fun cancelActiveRequestOrStopOnStalePcm() = runBlocking {
        RealtimeControlClientTest.Server().use { server ->
            server.modulationVersion = 1
            server.latency = 400
            for (cancel in listOf(false, true)) {
                server.bodies.clear()
                val source = Source()
                val job = async { server.client().runLocal(null, source) }
                withTimeout(3000) {
                    while (server.bodies.none { it.has("sequence") }) delay(5)
                }
                if (cancel) job.cancelAndJoin()
                else {
                    source.running = false
                    assertEquals(RealtimeControlClient.End.SOURCE_STALE, withTimeout(3000) { job.await() })
                }
                assertEquals(listOf("unknown"), source.results)
                assertFalse(server.bodies.last().get("realtime").asBoolean)
                assertEquals(1, server.bodies.count { it.has("sequence") })
            }
        }
    }
    @Test fun transportStopsOwnedCaptureBeforeCloseAndAllowsExplicitRestart() = runBlocking {
        RealtimeControlClientTest.Server().use { server ->
            server.modulationVersion = 1
            val state = ModulationCaptureState()
            for (end in listOf(RealtimeControlClient.End.STOPPED, RealtimeControlClient.End.TIMEOUT,
                RealtimeControlClient.End.CONFLICT, RealtimeControlClient.End.ROUTE_CHANGED)) {
                val id = checkNotNull(state.begin())
                server.bodies.clear()
                server.route.set(true)
                server.latency = if (end == RealtimeControlClient.End.CONFLICT) 0 else 500
                server.updateCode = if (end == RealtimeControlClient.End.CONFLICT) 409 else 200
                val atClose = java.util.concurrent.atomic.AtomicReference<ModulationCaptureState.Snapshot>()
                server.beforeClose = { atClose.set(state.snapshot) }
                val traces = mutableListOf<RealtimeRequestTrace.Summary>()
                val source = Source()
                val client = server.client(onActive = { state.running(id) },
                    onStopping = { state.stopping(id, it.captureError()) }, reportRequest = { traces += it })
                val job = async { client.runLocal(null, source) }
                withTimeout(3000) {
                    while (server.bodies.none { it.has("sequence") }) delay(5)
                }
                if (end == RealtimeControlClient.End.STOPPED) job.cancelAndJoin()
                else {
                    if (end == RealtimeControlClient.End.ROUTE_CHANGED) server.route.set(false)
                    assertEquals(end, withTimeout(3000) { job.await() })
                }
                assertEquals(ModulationCaptureState.Phase.STOPPING, state.snapshot.phase)
                assertEquals(end.captureError(), state.snapshot.reason)
                assertNull(state.begin())
                if (end == RealtimeControlClient.End.TIMEOUT || end == RealtimeControlClient.End.STOPPED) {
                    assertEquals(ModulationCaptureState.Phase.STOPPING, atClose.get()?.phase)
                    val request = traces.single { it.operation == RealtimeRequestTrace.Operation.UPDATE }
                    assertTrue(request.cancelled)
                    assertEquals(RealtimeRequestTrace.Phase.WAITING_RESPONSE, request.phase)
                    assertEquals(listOf("unknown"), source.results)
                } else {
                    assertNull(atClose.get())
                }
                state.finish(id)
                assertEquals(if (end == RealtimeControlClient.End.STOPPED) ModulationCaptureState.Phase.STOPPED
                    else ModulationCaptureState.Phase.ERROR, state.snapshot.phase)
                assertEquals(1, server.bodies.count { it.has("sequence") })
            }
        }
    }

    @Test fun stopBeforeStartAndLateCallbacksCannotAffectNewCapture() {
        val state = ModulationCaptureState()
        val cancelled = checkNotNull(state.begin())
        state.stopping(cancelled)
        state.running(cancelled)
        assertEquals(ModulationCaptureState.Phase.STOPPING, state.snapshot.phase)
        state.finish(cancelled)
        val current = checkNotNull(state.begin())
        state.stopping(cancelled, "late transport error")
        state.finish(cancelled)
        assertEquals(ModulationCaptureState.Snapshot(current, ModulationCaptureState.Phase.STARTING),
            state.snapshot)
        state.running(current)
        state.stopping(current, "Playback permission revoked")
        state.stopping(current)
        state.finish(current)
        assertEquals(ModulationCaptureState.Phase.ERROR, state.snapshot.phase)
        assertEquals("Playback permission revoked", state.snapshot.reason)
    }

    @Test fun ackAlreadyReadRemainsConfirmedWhenStopRacesWithDelivery() = runBlocking {
        RealtimeControlClientTest.Server().use { server ->
            server.modulationVersion = 1
            val source = Source()
            var diagnostics: RealtimeControlClient.Diagnostics? = null
            lateinit var job: Job
            val client = server.client(reportRequest = {
                if (it.operation == RealtimeRequestTrace.Operation.UPDATE &&
                    it.outcome == RealtimeRequestTrace.Outcome.COMPLETED) job.cancel()
            }, report = { diagnostics = it })
            job = launch(start = CoroutineStart.LAZY) { client.runLocal(null, source) }
            job.start()
            withTimeout(3000) { job.join() }
            assertEquals(listOf("accepted"), source.results)
            assertEquals(1L, diagnostics?.accepted)
            assertEquals(0L, diagnostics?.unknown)
        }
    }

    @Test fun processingExceptionSignalsCaptureBeforeClosingSession() = runBlocking {
        RealtimeControlClientTest.Server().use { server ->
            server.modulationVersion = 1
            val terminal = java.util.concurrent.atomic.AtomicReference<RealtimeControlClient.End>()
            val beforeClose = java.util.concurrent.atomic.AtomicReference<RealtimeControlClient.End>()
            server.beforeClose = { beforeClose.set(terminal.get()) }
            val client = server.client(onStopping = { terminal.set(it) })
            val source = object : RealtimeControlClient.LocalController by Source() {
                override suspend fun next(): JsonObject? = error("Injected processing failure")
            }
            val failure = runCatching { client.runLocal(null, source) }.exceptionOrNull()
            assertTrue(failure is IllegalStateException)
            assertEquals(RealtimeControlClient.End.CLIENT_FAILURE, beforeClose.get())
        }
    }
    @Test fun responseBodyTimeoutIsDistinctFromWaitingForResponse() = runBlocking {
        RealtimeControlClientTest.Server().use { server ->
            server.modulationVersion = 1
            server.bodyLatency = 450
            val requestLog = mutableListOf<RealtimeRequestTrace.Summary>()
            val source = Source()
            val client = server.client(reportRequest = { requestLog += it })
            assertEquals(RealtimeControlClient.End.TIMEOUT, withTimeout(3000) { client.runLocal(null, source) })
            val update = requestLog.single { it.operation == RealtimeRequestTrace.Operation.UPDATE }
            assertEquals(RealtimeRequestTrace.Phase.READING_RESPONSE, update.phase)
            assertEquals(RealtimeRequestTrace.Outcome.TIMEOUT, update.outcome)
            assertTrue(update.cancelled)
            assertNotNull(update.connectionMs)
            assertNotNull(update.sendingMs)
            assertNotNull(update.waitingResponseMs)
            assertNotNull(update.readingResponseMs)
            assertEquals(listOf("unknown"), source.results)
        }
    }
    @Test fun pcmBridgeDropsDuplicatesAndStaleBlocksAndResetsFftOnGap() = onQuickJs { runtime ->
        runtime.loadLocalModules { canonical.resolve(it.removePrefix("v1/")).readText() }
        var now = 1000.0
        var frame = listOf<Any>()
        val silence = ByteArray(1920)
        runtime.function("localNow") { _: Array<Any?> -> now }
        runtime.function("nextPcm") { _: Array<Any?> -> silence }
        runtime.function("nextFrame") { _: Array<Any?> -> frame }
        runtime.evaluate<Unit>(File(checkNotNull(System.getProperty("audio.localBridge"))).readText(), asModule = true)
        runtime.evaluate<Unit>("localStart(1000, {r:255,g:0,b:0})")

        suspend fun offer(session: String, sequence: Int, age: Double = 0.0) {
            now += 20
            val ready = now - age
            frame = listOf(session, sequence, ready, sequence * 960, ready)
            runtime.evaluate<Unit>("localPcm()")
        }
        offer("first", 0)
        offer("first", 1)
        offer("first", 1)
        offer("first", 3)
        offer("first", 4)
        offer("first", 5)
        offer("first", 6, 250.0)
        offer("second", 0)
        val metrics = JsonParser().parse(runtime.evaluate<String>("localMetrics()")).asJsonObject
        assertEquals(6, metrics.get("blocks").asInt)
        assertEquals(1, metrics.get("windows").asInt)
        assertEquals(0, metrics.get("accents").asInt)
    }
    @Test fun pcmBridgeDrivesRealHttpAndStopsAfterCapture() = verifyPcmOverHttp(0.0)

    @Test fun expiredAccentsNeverReachHttp() = verifyPcmOverHttp(225.0)

    private fun verifyPcmOverHttp(captureAgeMs: Double) = onQuickJs { runtime ->
        RealtimeControlClientTest.Server().use { server ->
            server.modulationVersion = 1
            runtime.loadLocalModules { canonical.resolve(it.removePrefix("v1/")).readText() }
            var block = ByteArray(1920)
            var sequence = 0
            val start = System.nanoTime()
            fun now() = (System.nanoTime() - start) / 1e6
            var ready = 0.0
            var captureEnd = 0.0
            runtime.function("localNow") { _: Array<Any?> -> now() }
            runtime.function("nextPcm") { _: Array<Any?> -> block }
            runtime.function("nextFrame") { _: Array<Any?> ->
                listOf("fixture", sequence, ready, sequence * 960, captureEnd)
            }
            runtime.evaluate<Unit>(File(checkNotNull(System.getProperty("audio.localBridge"))).readText(), asModule = true)
            val pcm = fixtures.resolve("fixtures/modulation-002a-dense.pcm").readBytes()
            coroutineScope {
                var capturing = true
                val source = object : RealtimeControlClient.LocalController {
                    override fun fresh() = capturing || now() - ready < 250
                    override fun status(value: String) = Unit
                    override suspend fun start(color: JsonObject) {
                        runtime.evaluate<Unit>("localConfigure({brightness: true, color: true})")
                        runtime.evaluate<Unit>("localStart(${now()}, $color)")
                        launch {
                            val captureStart = now()
                            for (offset in pcm.indices step 1920) {
                                val arrival = captureStart + (sequence + 1) * 20
                                delay(kotlin.math.ceil(arrival - now()).toLong().coerceAtLeast(0))
                                captureEnd = arrival - captureAgeMs
                                block = pcm.copyOfRange(offset, offset + 1920)
                                ready = now()
                                runtime.evaluate<Unit>("localPcm()")
                                sequence++
                                if (sequence == 90) runtime.evaluate<Unit>("localConfigure({brightness:false})")
                            }
                            capturing = false
                        }
                    }
                    override suspend fun next() =
                        runtime.evaluate<String?>("localNext(${now()})")?.let { JsonParser().parse(it).asJsonObject }
                    override suspend fun settle(id: Int, result: String) {
                        runtime.evaluate<Unit>("localSettle($id, '$result', ${now()})")
                    }
                }
                assertEquals(RealtimeControlClient.End.SOURCE_STALE,
                    withTimeout(6000) { server.client().runLocal(null, source) })
            }
            val operations = server.bodies.mapNotNull { it.getAsJsonObject("mod") }
            val base = operations.indexOfFirst { it.get("type")?.asString == "set" && it.get("slot").asInt == 0 }
            val pulses = operations.withIndex().filter { (_, operation) ->
                operation.get("type")?.asString == "pulse" && operation.get("slot").asInt == 2
            }
            val metrics = runtime.evaluate<String>("localMetrics()")
            assertTrue(metrics, base >= 0)
            if (captureAgeMs == 0.0) {
                assertTrue(metrics, pulses.size > 1 && pulses.first().index > base)
            } else {
                val speed = JsonParser().parse(metrics).asJsonObject.getAsJsonObject("stats").getAsJsonObject("speed")
                assertTrue(metrics, speed.get("expired").asInt > 0)
                assertFalse(operations.any { it.get("type")?.asString == "pulse" })
            }
            assertTrue(operations.any { it.get("op").asString == "remove" && it.get("slot").asInt == 1 })
            assertTrue(operations.any { it.get("slot").asInt == 4 })
            assertTrue(server.ended.get())
        }
    }

    private class Source : RealtimeControlClient.LocalController {
        val results = mutableListOf<String>()
        var running = true
        override fun fresh() = running
        override fun status(value: String) = Unit
        override suspend fun start(color: JsonObject) {
            assertEquals(255, color.get("r").asInt)
        }
        override suspend fun next(): JsonObject = JsonParser().parse(
            if (results.isEmpty()) """{"id":1,"body":{"mod":{"op":"upsert","slot":2,"target":"speed","type":"pulse","mix":"add","from":0,"peak":75,"attack_ms":60,"hold_ms":30,"release_ms":180,"restart":true}}}"""
            else """{"close":"stopped"}"""
        ).asJsonObject
        override suspend fun settle(id: Int, result: String) {
            results += result
        }
    }

    private fun onQuickJs(test: suspend (QuickJs) -> Unit) {
        Executors.newSingleThreadExecutor().asCoroutineDispatcher().use { dispatcher ->
            runBlocking(dispatcher) { QuickJs.create(dispatcher).use { test(it) } }
        }
    }
}
