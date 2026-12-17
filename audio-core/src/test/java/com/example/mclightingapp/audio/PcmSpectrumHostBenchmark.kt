package com.example.mclightingapp.audio

import com.dokar.quickjs.QuickJs
import com.dokar.quickjs.binding.function
import java.io.File
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.runBlocking
import org.junit.Test
import java.util.concurrent.Executors
import kotlin.math.sin

class PcmSpectrumHostBenchmark {
    @Test fun compareFftOnSameInput() {
        val samples = FloatArray(PcmSpectrum.SIZE) {
            (0.25 * sin(it * 0.19) + 0.34 * sin(it * 0.07)).toFloat()
        }
        val assets = File(System.getProperty("audio.referenceScript")).parentFile.resolve("src/test/reference-js")
        val spectrum = PcmSpectrum()
        Executors.newSingleThreadExecutor().asCoroutineDispatcher().use { dispatcher ->
            runBlocking(dispatcher) {
                QuickJs.create(dispatcher).use { runtime ->
                    for (name in listOf("audio_protocol.mjs", "audio_analyzer.mjs")) {
                        runtime.addModule(name, assets.resolve(name).readText())
                    }
                    runtime.function("fftClock") { _: Array<Any?> -> System.nanoTime().toDouble() }
                    runtime.evaluate<Unit>("""
                        import { analyze } from './audio_analyzer.mjs';
                        const input = Float32Array.of(${samples.joinToString { it.toDouble().toString() }});
                        globalThis.measureFft = () => {
                            const start = fftClock();
                            analyze(input);
                            return fftClock() - start;
                        };
                    """.trimIndent(), asModule = true)
                    repeat(200) { spectrum.analyze(samples); runtime.evaluate<Number>("measureFft()") }
                    repeat(3) { run ->
                        val kotlinTimes = LongArray(300) {
                            val start = System.nanoTime()
                            spectrum.analyze(samples)
                            System.nanoTime() - start
                        }
                        val jsTimes = LongArray(300) { runtime.evaluate<Number>("measureFft()").toLong() }
                        printSummary("Kotlin", run, kotlinTimes)
                        printSummary("QuickJS", run, jsTimes)
                    }
                }
            }
        }
    }

    private fun printSummary(engine: String, run: Int, ns: LongArray) {
        ns.sort()
        val mean = ns.average()
        println("FFT HOST $engine run=${run + 1} meanNs=$mean p95Ns=${ns[284]} " +
            "p99Ns=${ns[296]} maxNs=${ns.last()} windowsPerSecond=${1e9 / mean}")
    }
}
