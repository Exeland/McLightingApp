package com.example.mclightingapp.audio

import com.dokar.quickjs.QuickJs
import com.dokar.quickjs.binding.function
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class QuickJsAnalyzerTest {
    @Test fun canonicalPcmMetricsMatchNode() {
        val reference = File.createTempFile("audio-reference", ".tsv")
        try {
            val process = ProcessBuilder("node", System.getProperty("audio.referenceScript"), reference.path, System.getProperty("audio.assets"))
                .inheritIO().start()
            assertTrue(process.waitFor(30, TimeUnit.SECONDS))
            assertEquals(0, process.exitValue())
            val assets = File(System.getProperty("audio.assets"))
            Executors.newSingleThreadExecutor().asCoroutineDispatcher().use { dispatcher ->
                runBlocking(dispatcher) {
                    QuickJs.create(dispatcher).use { runtime ->
                        runtime.memoryLimit = 8L * 1024 * 1024
                        runtime.evaluationTimeoutMillis = 200
                        var samples = ByteArray(0)
                        var session = ""
                        var sequence = 0.0
                        runtime.function("nextPcm") { _: Array<Any?> -> samples }
                        runtime.function("nextFrame") { _: Array<Any?> -> listOf(session, sequence) }
                        for (name in listOf("audio_protocol.mjs", "audio_analyzer.mjs")) {
                            runtime.addModule(name, File(assets, name).readText())
                        }
                        runtime.evaluate<Unit>(File(System.getProperty("audio.bridge")).readText(), asModule = true)
                        val call = runtime.compile("processPcm()")
                        for (line in reference.readLines()) {
                            val (id, number, pcm, expected) = line.split('\t')
                            session = id
                            sequence = number.toDouble()
                            samples = pcm.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
                            val result = runtime.evaluate<List<Any?>?>(call)
                            if (expected == "-") {
                                assertNull("session $id block $number", result)
                            } else {
                                val metrics = requireNotNull(result)
                                val flat = metrics.subList(1, 4) + (metrics[4] as List<*>)
                                val values = expected.split(',')
                                assertEquals(values.size, flat.size)
                                flat.zip(values).forEachIndexed { index, (actual, value) ->
                                    val label = "session $id block $number metric $index"
                                    if (value == "null") assertNull(label, actual)
                                    else assertEquals(label, value.toDouble(), (actual as Number).toDouble(), 0.00001)
                                }
                            }
                        }
                    }
                }
            }
        } finally {
            reference.delete()
        }
    }
}

