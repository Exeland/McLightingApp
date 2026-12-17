package com.example.mclightingapp.realtime

import com.dokar.quickjs.QuickJs
import com.dokar.quickjs.binding.function
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetSocketAddress
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

class DirectSenderLifecycleTest {
    @Test fun udpKeepsSendingWhileQuickJsIsBlockedThenExpiresSnapshot() = runBlocking {
        val clock = System::nanoTime
        val latest = AtomicReference<DirectSnapshot?>()
        val entered = CountDownLatch(1)
        val unblock = CountDownLatch(1)
        val timeout = CompletableDeferred<Pair<Boolean, Long>>()
        DatagramSocket(0).use { receiver ->
            receiver.soTimeout = 1000
            Executors.newSingleThreadExecutor().asCoroutineDispatcher().use { dsp ->
                Executors.newSingleThreadExecutor().asCoroutineDispatcher().use { udp ->
                    UdpDatagramSender(DatagramSocket(), InetSocketAddress("127.0.0.1", receiver.localPort),
                        { clock() / 1e6 }, { true }).use { sender ->
                        val processing = launch(dsp) {
                            QuickJs.create(dsp).use { runtime ->
                                runtime.function("publish") { _: Array<Any?> ->
                                    latest.set(DirectSnapshot(clock(), ByteArray(27)))
                                }
                                runtime.function("block") { _: Array<Any?> ->
                                    entered.countDown()
                                    check(unblock.await(8, TimeUnit.SECONDS))
                                }
                                runtime.evaluate<Unit>("publish(); block(); void 0")
                            }
                        }
                        try {
                            assertTrue(withContext(Dispatchers.IO) { entered.await(3, TimeUnit.SECONDS) })
                            val transport = async(udp) {
                                runDirectSender(25, clock, latest::get, { clock() / 1_000_000 },
                                    terminal = { null }, waiting = {},
                                    timedOut = { producer, age -> timeout.complete(producer to age) },
                                    send = { packet, _ -> assertTrue(sender.send(packet)) })
                            }
                            repeat(3) { index ->
                                val packet = DatagramPacket(ByteArray(64), 64)
                                withContext(Dispatchers.IO) { receiver.receive(packet) }
                                assertEquals(index + 1, packet.data[4].toInt())
                                assertTrue(processing.isActive)
                            }
                            assertEquals("PCM timeout", withTimeout(5_000) { transport.await() })
                            val (producerStale, ageNs) = timeout.await()
                            assertFalse(producerStale)
                            assertTrue(ageNs >= DIRECT_PCM_TIMEOUT_MS * 1_000_000)
                            assertTrue(processing.isActive)
                        } finally {
                            unblock.countDown()
                            processing.join()
                        }
                    }
                }
            }
        }
    }

    @Test fun stopAndRouteInvalidationLetTheWorkerExitAndCloseSocket() = runBlocking {
        for (cause in listOf("Stop", "Controller route changed")) {
            val stopped = AtomicBoolean()
            val routeValid = AtomicBoolean(true)
            val sent = CompletableDeferred<Unit>()
            val clock = System::nanoTime
            val snapshot = DirectSnapshot(clock(), ByteArray(27))
            val socket = DatagramSocket()
            Executors.newSingleThreadExecutor().asCoroutineDispatcher().use { worker ->
                val job = async(worker) {
                    UdpDatagramSender(socket, InetSocketAddress("127.0.0.1", 4210),
                        { clock() / 1e6 }, { routeValid.get() && !stopped.get() }).use { sender ->
                        runDirectSender(25, clock, { snapshot }, { clock() / 1_000_000 },
                            terminal = { if (stopped.get()) "Stop" else if (!routeValid.get()) "Controller route changed" else null },
                            waiting = {}, timedOut = { _, _ -> error("Unexpected snapshot timeout") },
                            send = { packet, _ -> if (sender.send(packet)) sent.complete(Unit) })
                    }
                }
                withTimeout(2_000) { sent.await() }
                if (cause == "Stop") stopped.set(true) else routeValid.set(false)
                assertEquals(cause, withTimeout(2_000) { job.await() })
                assertTrue(socket.isClosed)
            }
        }
    }
}
