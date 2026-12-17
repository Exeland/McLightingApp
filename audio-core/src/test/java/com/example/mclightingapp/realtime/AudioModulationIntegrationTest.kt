package com.example.mclightingapp.realtime

import com.dokar.quickjs.QuickJs
import com.dokar.quickjs.binding.function
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.Executors
import kotlin.math.PI
import kotlin.math.sin

class AudioModulationIntegrationTest {
    private fun asset(name: String): String = when (name) {
        "pcm-bridge.mjs" -> File(checkNotNull(System.getProperty("audio.bridge"))).readText()
        "realtime-pcm.mjs" -> File(checkNotNull(System.getProperty("audio.realtimeBridge"))).readText()
        else -> File(System.getProperty("audio.assets"), name).readText()
    }

    private fun runQuickJs(test: suspend (QuickJs) -> Unit) {
        Executors.newSingleThreadExecutor().asCoroutineDispatcher().use { dispatcher ->
            runBlocking(dispatcher) {
                QuickJs.create(dispatcher).use { test(it) }
            }
        }
    }

    @Test fun sevenCanonicalNodeVectorsMatchInQuickJs() = runQuickJs { runtime ->
        runtime.addModule("audio_modulator.mjs", asset("audio_modulator.mjs"))
        runtime.addModule("audio_modulator_vectors.mjs",
            File(System.getProperty("audio.modulationFixtures"), "audio_modulator_vectors.mjs").readText())
        runtime.evaluate<Unit>("""
            import {AudioModulator} from './audio_modulator.mjs';
            import {modulationVectors} from './audio_modulator_vectors.mjs';
            const mod = new AudioModulator(modulationVectors.settings);
            if (modulationVectors.steps.length !== 7) throw Error('Expected seven vectors');
            for (const [index, row] of modulationVectors.steps.entries()) {
                const [rmsDbfs, peakDbfs] = row.db.map(db => db ?? -Infinity);
                const {mask, speed, brightness, r, g, b, fresh} = mod.update(
                    {rmsDbfs, peakDbfs, dominantHz: row.hz},
                    {session: 'a', timeMs: row.time, nowMs: row.now, discontinuity: row.gap}
                );
                if (JSON.stringify([mask, speed, brightness, r, g, b, fresh]) !== JSON.stringify(row.expected))
                    throw Error('Vector ' + index + ' differs from Node');
            }
        """.trimIndent(), asModule = true)
    }

    private class Pcm {
        var session = "initial"
        var next = 0L
        var now = 0.0
        var staleBy = 0.0
        private var samples = ByteArray(1920)

        suspend fun install(runtime: QuickJs) {
            runtime.function("nextPcm") { _: Array<Any?> -> samples }
            runtime.function("nextFrame") { _: Array<Any?> -> listOf(session, (next - 1).toDouble(), now) }
        }

        suspend fun frame(runtime: QuickJs, hz: Int) {
            val pcm = ByteBuffer.allocate(1920).order(ByteOrder.LITTLE_ENDIAN)
            repeat(960) { index ->
                pcm.putShort((16000 * sin(2 * PI * hz * (next * 960 + index) / 48000)).toInt().toShort())
            }
            samples = pcm.array()
            next++
            now += 20
            runtime.evaluate<List<Any?>?>("processPcm()")
        }
    }

    private suspend fun install(
        runtime: QuickJs, pcm: Pcm, sink: RealtimeSnapshotSink, withdraw: () -> Unit
    ) {
        runtime.addModule("audio_protocol.mjs", asset("audio_protocol.mjs"))
        runtime.addModule("audio_analyzer.mjs", asset("audio_analyzer.mjs"))
        pcm.install(runtime)
        runtime.evaluate<Unit>(asset("pcm-bridge.mjs"), asModule = true)
        runtime.loadRealtimePcm(::asset, sink, withdraw) { pcm.now + pcm.staleBy }
    }

    @Test fun masksSettingsSilenceGapsAndNewSession() = runQuickJs { runtime ->
        val pcm = Pcm()
        val updates = mutableListOf<RealtimeParameters>()
        var withdrawals = 0
        install(runtime, pcm, { mask, speed, brightness, r, g, b, _ ->
            updates += RealtimeParameters(mask, speed, brightness, r, g, b)
        }, { withdrawals++ })
        repeat(2) { pcm.frame(runtime, 1000) }
        assertTrue(updates.isEmpty())
        pcm.frame(runtime, 1000)
        assertEquals(7, updates.last().mask)
        val color = updates.last().let { Triple(it.red, it.green, it.blue) }
        runtime.evaluate<Unit>("""configureRealtimePcm('{"mask":2,"minBrightness":37,"maxBrightness":37}')""")
        pcm.frame(runtime, 1000)
        assertEquals(2, updates.last().mask)
        assertEquals(37, updates.last().brightness)
        runtime.evaluate<Unit>("""configureRealtimePcm('{"mask":4}')""")
        repeat(4) { pcm.frame(runtime, 0) }
        assertEquals(4, updates.last().mask)
        assertEquals(color, updates.last().let { Triple(it.red, it.green, it.blue) })

        val beforeStale = updates.size
        pcm.staleBy = 300.0
        pcm.frame(runtime, 1000)
        assertEquals(beforeStale, updates.size)
        pcm.staleBy = 0.0
        pcm.next += 2
        val beforeGap = withdrawals
        repeat(2) { pcm.frame(runtime, 0) }
        assertEquals(beforeStale, updates.size)
        assertTrue(withdrawals > beforeGap)
        pcm.frame(runtime, 0)
        assertEquals(255, updates.last().red)
        assertEquals(0, updates.last().green)
        assertEquals(0, updates.last().blue)

        pcm.session = "restart"
        pcm.next = 0
        runtime.evaluate<Unit>("""configureRealtimePcm('{"mask":1,"minSpeed":10,"maxSpeed":10}')""")
        repeat(3) { pcm.frame(runtime, 0) }
        assertEquals(1, updates.last().mask)
        assertEquals(10, updates.last().speed)
    }

    @Test fun syntheticPcmToHttpAndStop() = syntheticPcmToHttp(false)
    @Test fun syntheticPcmToHttpAndConflict() = syntheticPcmToHttp(true)

    private fun syntheticPcmToHttp(manual: Boolean) = runQuickJs { runtime ->
        RealtimeControlClientTest.Server().use { server ->
            coroutineScope {
                server.latency = 100
                val first = CompletableDeferred<Unit>()
                val client = server.client()
                val pcm = Pcm()
                install(runtime, pcm, { mask, speed, brightness, r, g, b, fresh ->
                    client.sink.publish(mask, speed, brightness, r, g, b, fresh)
                    if (fresh) first.complete(Unit)
                }, client::withdrawSnapshot)
                runtime.evaluate<Unit>("""configureRealtimePcm('{"mask":7,"minSpeed":10,"maxSpeed":10}')""")
                val producer = launch {
                    while (isActive) {
                        pcm.frame(runtime, 1000)
                        delay(20)
                    }
                }
                try {
                    withTimeout(5000) { first.await() }
                    val control = async { client.run() }
                    withTimeout(5000) {
                        while (server.bodies.size < 2) delay(5)
                    }
                    val update = server.bodies[1]
                    assertEquals(10, update.get("speed").asInt)
                    assertTrue(update.get("brightness").asInt > 0)
                    assertTrue(update.has("color"))
                    if (manual) {
                        server.updateCode = 409
                        assertEquals(RealtimeControlClient.End.CONFLICT, withTimeout(5000) { control.await() })
                    } else {
                        producer.cancelAndJoin()
                        client.sink.publish(0, 0, 0, 0, 0, 0, false)
                        assertEquals(RealtimeControlClient.End.SOURCE_STALE, withTimeout(5000) { control.await() })
                        assertTrue(server.ended.get())
                    }
                    assertEquals(1, server.bodies.count {
                        it.get("realtime").asBoolean && !it.has("sequence")
                    })
                } finally {
                    producer.cancelAndJoin()
                }
            }
        }
    }
}
