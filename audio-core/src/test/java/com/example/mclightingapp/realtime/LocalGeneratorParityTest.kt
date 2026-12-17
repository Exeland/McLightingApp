package com.example.mclightingapp.realtime

import com.dokar.quickjs.QuickJs
import com.dokar.quickjs.binding.function
import com.google.gson.JsonParser
import java.io.File
import java.util.concurrent.Executors
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class LocalGeneratorParityTest {
    @Test fun capturedPcmProducesTheSameHttpCommandsAcrossGaps() = compare { js ->
        val root = requireNotNull(File(requireNotNull(System.getProperty("audio.referenceScript"))).absoluteFile.parentFile)
            .resolve("src/test/reference-js")
        js.addModule("v1/audio_protocol.mjs", root.resolve("audio_protocol.mjs").readText())
        for (name in listOf("audio_analyzer", "audio_music_analysis")) {
            js.addModule("v1/$name.mjs", root.resolve("v1/$name.mjs").readText())
        }
        var now = 0.0
        var index = 0
        var position = 0L
        val bytes = ByteArray(1920)
        js.function("nextPcm") { _: Array<Any?> -> bytes }
        js.function("nextFrame") { _: Array<Any?> -> listOf("a", index, now, position, now) }
        js.function("localNow") { _: Array<Any?> -> now }
        js.evaluate<Unit>(root.resolve("local-pcm.mjs").readText(), asModule = true)
        val state = LocalGeneratorState()
        val pcm = LocalGeneratorPcm(state)
        val seed = """{"r":21,"g":35,"b":73}"""
        js.evaluate<Unit>("localStart(0,$seed)")
        state.start(0.0, json(seed))
        val samples = ShortArray(960)
        var sent = 0
        for (i in 0 until 70) {
            index = if (i < 25) i else i + 1
            position = index * 960L
            now = (index + 1) * 20.0
            for (j in samples.indices) {
                val value = if (i % 10 < 3) 0 else
                    (12000 * kotlin.math.sin((position + j) * 0.07)).toInt()
                samples[j] = value.toShort()
                bytes[j * 2] = value.toByte()
                bytes[j * 2 + 1] = (value shr 8).toByte()
            }
            js.evaluate<Unit>("localPcm()")
            pcm.accept(samples, "a", index.toLong(), position, now, now, now)
            val expected = js.evaluate<String?>("localNext($now)")?.let(::json)
            val command = state.next(now)?.takeIf { state.sent(it, now) }
            assertEquals("PCM block $index", expected?.get("id")?.asInt, command?.id)
            assertEquals("PCM block $index", expected?.getAsJsonObject("body"), command?.body)
            if (command != null) {
                sent++
                state.settle(command.id, "accepted", now)
                js.evaluate<Unit>("localSettle(${command.id}, 'accepted', $now)")
            }
        }
        assertTrue(sent > 5)
    }

    @Test fun httpCommandsMatchThroughLostPulseAndColorRamp() = compare { js ->
        val options = """{"speed":true,"brightness":true,"color":true,"overlap":true}"""
        val seed = """{"r":21,"g":35,"b":73}"""
        val state = LocalGeneratorState().apply { configure(json(options)); start(0.0, json(seed)) }
        js.evaluate<Unit>("""
            import { ModulationController } from './v1/audio_local_controller.mjs';
            globalThis.controller = new ModulationController($options);
            controller.start(0, {color:$seed});
        """.trimIndent(), asModule = true)
        val kinds = mutableSetOf<String>()
        var lostPulse = false
        for (t in 0..1600 step 20) {
            val now = t.toDouble()
            assertTrue(state.advance(now, pcm = true))
            val accent = if (t % 200 == 0) 0.9 else 0.0
            val hz = if (t < 800) 1000 else 300
            state.ingest(LocalMusicFrame(now, 0.45, false, hz.toDouble(), accent), now)
            val actual = state.next(now)
            val expected = js.evaluate<String?>("""
                (() => {
                    controller.pcm($t);
                    controller.ingest({timeMs:$t,intensity:0.45,silent:false,dominantHz:$hz,accentStrength:$accent},$t);
                    globalThis.packet = controller.next($t,{keepalive:true});
                    return packet && JSON.stringify(packet);
                })()
            """.trimIndent())
            if (expected == null) {
                assertNull("at $t", actual)
                continue
            }
            val packet = json(expected)
            val command = requireNotNull(actual)
            assertEquals("at $t", packet["id"].asInt, command.id)
            assertEquals("at $t", packet.getAsJsonObject("body"), command.body)
            val type = command.body.getAsJsonObject("mod")?.get("type")?.asString ?: "keepalive"
            kinds += type
            val outcome = if (type == "pulse" && !lostPulse) "unknown" else "accepted"
            lostPulse = lostPulse || outcome == "unknown"
            assertEquals(js.evaluate<Boolean>("controller.sent(packet,$t)"), state.sent(command, now))
            js.evaluate<Boolean>("controller.settle(packet.id,'$outcome',$t)")
            state.settle(command.id, outcome, now)
        }
        assertTrue(lostPulse)
        assertTrue(kinds.containsAll(listOf("set", "pulse", "ramp")))
        assertNull(state.next(1900.0))
        assertEquals("pcm-timeout", state.reason)
        assertEquals("""{"close":"pcm-timeout"}""", js.evaluate<String>("JSON.stringify(controller.next(1900))"))
    }

    @Test fun udpCommandsAndEventExpiryMatchAtEveryRate() = compare { js ->
        js.evaluate<Unit>("""
            import { UdpModulationController } from './v1/audio_udp_controller.mjs';
            globalThis.createUdp = (options, hz) => new UdpModulationController(options, hz);
        """.trimIndent(), asModule = true)
        var frame: String? = null
        var expiry: Double? = null
        js.function("wire") { args: Array<Any?> ->
            frame = args[0] as String
            expiry = (args[1] as? Number)?.toDouble()
            false
        }
        val receipt = """{"version":1,"transport":"udp","port":4210,"session":42,"token":"00112233445566778899aabbccddeeff"}"""
        for (hz in listOf(10, 25, 50)) {
            val state = LocalUdpState(json("""{"fixedSpeed":120}"""), hz)
            state.start(0.0, json(receipt))
            js.evaluate<Unit>("globalThis.udp = createUdp({fixedSpeed:120}, $hz); udp.start(0,$receipt)")
            var pulses = 0
            for (t in 0..500 step 10) {
                val now = t.toDouble()
                val accent = if (t == 10 || t == 230) 1.0 else 0.0
                state.core.advance(now, pcm = true)
                state.core.ingest(LocalMusicFrame(now, 0.5, false, 500.0, accent), now)
                frame = null
                expiry = null
                js.evaluate<Unit>("""
                    udp.pcm($t);
                    udp.ingest({timeMs:$t,intensity:0.5,silent:false,dominantHz:500,accentStrength:$accent},$t);
                    udp.tick($t,(text,port,event) => wire(text,event?.expiresAtMs ?? null));
                    void 0;
                """.trimIndent())
                var actual: String? = null
                var actualExpiry: Double? = null
                state.tick(now) { body, port, expires ->
                    assertEquals(4210, port)
                    actual = body.toString()
                    actualExpiry = expires
                    if (body.has("mod")) pulses++
                    false
                }
                assertEquals("$hz Hz at $t", frame?.let(::json), actual?.let(::json))
                assertEquals("$hz Hz at $t", expiry, actualExpiry)
            }
            assertEquals(2, pulses)
            assertEquals("pcm-timeout", state.tick(750.0) { _, _, _ -> error("sent after timeout") })
        }
    }

    private fun json(text: String) = JsonParser().parse(text).asJsonObject

    private fun compare(check: suspend (QuickJs) -> Unit) {
        val root = requireNotNull(File(requireNotNull(System.getProperty("audio.referenceScript"))).absoluteFile.parentFile)
            .resolve("src/test/reference-js")
        Executors.newSingleThreadExecutor().asCoroutineDispatcher().use { dispatcher ->
            runBlocking(dispatcher) {
                QuickJs.create(dispatcher).use { js ->
                    for (name in listOf("audio_modulator", "audio_local_controller", "audio_udp_controller")) {
                        js.addModule("v1/$name.mjs", root.resolve("v1/$name.mjs").readText())
                    }
                    check(js)
                }
            }
        }
    }
}
