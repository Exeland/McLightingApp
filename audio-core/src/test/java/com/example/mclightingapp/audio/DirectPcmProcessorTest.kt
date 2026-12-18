package com.example.mclightingapp.audio

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import java.io.File
import java.util.Base64
import org.junit.Assert.assertEquals
import org.junit.Test

class DirectPcmProcessorTest {
    @Test fun matchesFrozenDirectPacketsForBothColorModes() {
        val vectors = File(System.getProperty("audio.modulationFixtures"), "kotlin-parity/direct.json")
        val fixture = JsonParser().parse(vectors.readText()).asJsonObject
        val frames = fixture.getAsJsonArray("frames")
        for (mode in listOf("frequency", "bands")) {
            var latest: String? = null
            var httpPacket: String? = null
            val v3Packets = arrayOfNulls<String>(7)
            val options = JsonObject().apply {
                addProperty("mask", 7)
                addProperty("colorMode", mode)
            }
            val processor = DirectPcmProcessor(options, ByteArray(16) { (it * 17).toByte() },
                clear = { latest = null }, publish = { latest = it.packet.toHexString() })
            val v3 = (1..7).map { mask ->
                val v3Options = JsonObject().apply {
                    addProperty("mask", mask)
                    addProperty("colorMode", mode)
                }
                DirectPcmProcessor(v3Options, ByteArray(16) { (it * 17).toByte() },
                    clear = { v3Packets[mask - 1] = null },
                    publish = { v3Packets[mask - 1] = it.packet.toHexString() }, atagVersion = 3)
            }
            val expected = fixture.getAsJsonArray(mode)
            val http = DirectPcmProcessor(JsonObject(), null, clear = { httpPacket = null }, publish = {},
                http = com.example.mclightingapp.realtime.RealtimeSnapshotSink { _, speed, brightness, r, g, b, _ ->
                    httpPacket = byteArrayOf(1, 1, speed.toByte(), 2, 1, brightness.toByte(), 3, 3,
                        r.toByte(), g.toByte(), b.toByte()).toHexString()
                })
            frames.forEachIndexed { index, value ->
                val frame = value.asJsonObject
                val meta = frame.getAsJsonArray("meta")
                val bytes = Base64.getDecoder().decode(frame["pcm"].asString)
                val pcm = ShortArray(960) {
                    ((bytes[it * 2].toInt() and 255) or (bytes[it * 2 + 1].toInt() shl 8)).toShort()
                }
                processor.accept(pcm, meta[0].asString, meta[1].asLong, meta[2].asDouble) {
                    frame["now"].asDouble
                }
                assertEquals("$mode frame $index", expected[index].takeUnless { it.isJsonNull }?.asString, latest)
                for ((offset, processorV3) in v3.withIndex()) {
                    val mask = offset + 1
                    processorV3.accept(pcm, meta[0].asString, meta[1].asLong, meta[2].asDouble) {
                        frame["now"].asDouble
                    }
                    val v3Expected = latest?.let { full ->
                        buildString {
                            append(full.substring(0, 48).replaceRange(4, 6, "03"))
                            if (mask and 1 != 0) append(full.substring(48, 54))
                            if (mask and 2 != 0) append(full.substring(54, 60))
                            if (mask and 4 != 0) append(full.substring(60, 70))
                        }
                    }
                    assertEquals("v3 $mode mask $mask frame $index", v3Expected, v3Packets[offset])
                }
                if (mode == "frequency") {
                    http.accept(pcm, meta[0].asString, meta[1].asLong, meta[2].asDouble) { frame["now"].asDouble }
                    assertEquals("HTTP snapshot frame $index", latest?.substring(48), httpPacket)
                }
            }
        }
    }
}
