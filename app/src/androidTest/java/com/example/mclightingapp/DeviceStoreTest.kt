package com.example.mclightingapp

import android.content.Context
import android.content.ContextWrapper
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.net.ServerSocket

@RunWith(AndroidJUnit4::class)
class DeviceStoreTest {
    @Test fun legacyMigrationMoveAndRemoval() {
        val target = InstrumentationRegistry.getInstrumentation().targetContext
        val context = object : ContextWrapper(target) {
            override fun getSharedPreferences(name: String, mode: Int) =
                target.getSharedPreferences("app002_test_$name", mode)
        }
        val preferences = context.getSharedPreferences(WiFiConstants.SAVED_DEVICE_PREFERENCES, Context.MODE_PRIVATE)
        val legacy = """{"name":"Controller","ip":"/10.10.0.1","mac":""}"""
        try {
            preferences.edit().clear().putString("item_device_1", legacy)
                .putString(WiFiConstants.LAST_DEVICE, legacy).commit()
            val store = DeviceStore(context)
            val old = store.devices().single()
            assertEquals("10.10.0.1", old.ip)
            assertEquals(old, store.last())
            store.save(listOf(old.copy(userName = "Desk")))
            val discovered = old.copy(deviceId = "mclighting-aabbccddeeff")
            store.save(store.devices().withObservation(discovered, add = true))
            val moved = discovered.copy(ip = "10.10.0.2")
            store.save(store.devices().withObservation(moved, add = false))
            val reopened = DeviceStore(context)
            val saved = reopened.devices().single()
            assertEquals(moved.ip, saved.ip)
            assertEquals(moved.deviceId, saved.deviceId)
            assertEquals("Desk", saved.userName)
            assertEquals(saved, reopened.last())
            reopened.save(emptyList(), removed = saved)
            assertTrue(DeviceStore(context).devices().isEmpty())
            assertNull(DeviceStore(context).last())
        } finally {
            preferences.edit().clear().commit()
        }
    }

    @Test fun discoveryAgainstLocalHttpSimulator() = runBlocking {
        ServerSocket(0, 1, java.net.InetAddress.getByName("127.0.0.1")).use { listener ->
            listener.soTimeout = 4000
            val ready = java.util.concurrent.CountDownLatch(1)
            val server = async(Dispatchers.IO) {
                ready.countDown()
                listener.accept().use { socket ->
                    socket.soTimeout = 2000
                    val input = socket.getInputStream().bufferedReader()
                    val request = input.readLine()
                    while (!input.readLine().isNullOrEmpty()) { }
                    val body = """{"type":"McLighting","name":"esp_1964","id":"mclighting-aabbccddeeff","firmware":"McLightingIDF","version":"0.2.0","api_version":1}"""
                    socket.getOutputStream().write(
                        ("HTTP/1.1 200 OK\r\nContent-Type: application/json\r\n" +
                            "Content-Length: ${body.length}\r\nConnection: close\r\n\r\n$body").toByteArray()
                    )
                    request
                }
            }
            assertTrue(ready.await(5, java.util.concurrent.TimeUnit.SECONDS))
            val scanner = ScannerDevice { message, error -> android.util.Log.d("McLightingScan", message, error) }
            var failure: ProbeFailure? = null
            val started = android.os.SystemClock.elapsedRealtime()
            scanner.scan(listOf("127.0.0.1:${listener.localPort}"), { failure = it }) {
                assertEquals("Probe failure: $failure", "mclighting-aabbccddeeff", it?.deviceId)
                android.util.Log.i("McLightingScan",
                    "Discovery simulator first result: ${android.os.SystemClock.elapsedRealtime() - started} ms")
            }
            assertEquals("GET /discovery.json HTTP/1.1", server.await())
        }
    }
}
