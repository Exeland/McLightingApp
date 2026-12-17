package com.example.mclightingapp.realtime

import com.dokar.quickjs.QuickJs
import java.io.File
import java.util.concurrent.Executors
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class LocalMusicAnalysisParityTest {
    @Test fun matchesFrozenJsAccentDetection() {
        val root = File(requireNotNull(System.getProperty("audio.referenceScript"))).parentFile
            .resolve("src/test/reference-js")
        Executors.newSingleThreadExecutor().asCoroutineDispatcher().use { dispatcher ->
            runBlocking(dispatcher) {
                QuickJs.create(dispatcher).use { js ->
                    js.addModule("v1/audio_protocol.mjs", root.resolve("audio_protocol.mjs").readText())
                    for (name in listOf("audio_analyzer.mjs", "audio_music_analysis.mjs")) {
                        js.addModule("v1/$name", root.resolve("v1/$name").readText())
                    }
                    js.evaluate<Unit>("""
                        import { MusicAnalysis } from './v1/audio_music_analysis.mjs';
                        globalThis.music = new MusicAnalysis();
                    """.trimIndent(), asModule = true)
                    val kotlin = LocalMusicAnalysis()
                    val times = doubleArrayOf(0.0, 40.0, 40.0, 80.0, 240.0, 300.0, 480.0, 500.0)
                    for ((i, time) in times.withIndex()) {
                        val peak = if (i % 3 == 1) -5.0 else -35.0
                        val rms = if (i == 5) -65.0 else -30.0
                        val spectrum = DoubleArray(1025) { -100.0 }
                        spectrum[listOf(4, 17, 180)[i % 3]] = peak
                        val actual = kotlin.update(rms, spectrum, 400.0, time)
                        val expected = js.evaluate<List<Any?>?>("""
                            (() => {
                              const frame = music.update({ rmsDbfs: $rms, dominantHz: 400,
                                spectrum: [${spectrum.joinToString()}] }, $time);
                              return frame && [frame.intensity, frame.silent, frame.dominantHz, frame.accentStrength];
                            })()
                        """.trimIndent())
                        if (expected == null) {
                            assertNull(actual)
                        } else {
                            val frame = requireNotNull(actual)
                            assertEquals((expected[0] as Number).toDouble(), frame.intensity, 1e-8)
                            assertEquals(expected[1], frame.silent)
                            assertEquals((expected[2] as Number?)?.toDouble(), frame.dominantHz)
                            assertEquals((expected[3] as Number).toDouble(), frame.accentStrength, 1e-8)
                        }
                    }
                }
            }
        }
    }
}
