package com.example.mclightingapp.audio

import com.dokar.quickjs.QuickJs
import com.dokar.quickjs.QuickJsException
import com.dokar.quickjs.QuickJsInterruptedException
import com.dokar.quickjs.binding.function
import java.util.concurrent.Executors
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class QuickJsRuntimeTest {
    @Test fun runtimeExecutesModulesPcmAndEnforcesLimits() {
        Executors.newSingleThreadExecutor().asCoroutineDispatcher().use { dispatcher ->
            runBlocking(dispatcher) {
                repeat(3) {
                    val runtime = QuickJs.create(dispatcher)
                    runtime.use {
                        runtime.memoryLimit = 8L * 1024 * 1024
                        runtime.evaluationTimeoutMillis = 200
                        runtime.function("pcm") { _: Array<Any?> ->
                            byteArrayOf(0, -128, -1, 127)
                        }
                        runtime.addModule("fixture.mjs", "export const samples = 2;")
                        runtime.evaluate<Unit>(
                            "import { samples } from 'fixture.mjs'; globalThis.samples = samples;",
                            asModule = true
                        )
                        val read = runtime.compile("""
                            (() => {
                                const data = pcm();
                                if (!(data instanceof Int8Array || data instanceof Uint8Array)) throw Error('Expected typed PCM');
                                const view = new DataView(data.buffer, data.byteOffset, data.byteLength);
                                const result = new Float64Array(new Float32Array(samples));
                                result[0] = view.getInt16(0, true);
                                result[1] = view.getInt16(2, true);
                                return result[0] + result[1];
                            })();
                        """.trimIndent())
                        repeat(20) { assertEquals(-1.0, runtime.evaluate<Double>(read), 0.0) }
                        assertTrue(runCatching { runtime.evaluate<Unit>("throw new Error('test')") }
                            .exceptionOrNull() is QuickJsException)
                        assertTrue(runCatching { runtime.evaluate<Unit>("while (true) {}") }
                            .exceptionOrNull() is QuickJsInterruptedException)
                        assertTrue(runCatching { runtime.evaluate<Unit>("new Uint8Array(32 * 1024 * 1024)") }
                            .exceptionOrNull() is QuickJsException)
                    }
                    assertTrue(runtime.isClosed)
                }
            }
        }
    }
}

