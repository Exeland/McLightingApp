package com.example.mclightingapp

import android.content.Context
import android.net.ConnectivityManager
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class LocalDiscoveryTest {
    @Test fun discoverControllerOnSelectedNetwork() = runBlocking {
        val registry = InstrumentationRegistry.getInstrumentation()
        val ip = InstrumentationRegistry.getArguments().getString("controllerIp")
        assumeTrue(ip != null)
        val ipNumber = requireNotNull(parseIpv4(ip.orEmpty()))
        val manager = registry.targetContext.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val local = requireNotNull(selectLocalNetwork(manager))
        require(ipNumber in local.hosts && ipNumber != local.ip)
        Log.i("McLightingScan", "Selected=${local.network} ${manager.getNetworkCapabilities(local.network)} " +
            "link=${manager.getLinkProperties(local.network)} active=${manager.activeNetwork}")
        val client = OkHttpClient.Builder().socketFactory(local.network.socketFactory).build()
        val http = client.newBuilder().proxy(java.net.Proxy.NO_PROXY).followRedirects(false)
            .connectTimeout(650, java.util.concurrent.TimeUnit.MILLISECONDS)
            .readTimeout(1000, java.util.concurrent.TimeUnit.MILLISECONDS).build()
        for (path in listOf("/run?cmd=getdevtype", "/run?cmd=getname", "/info.json")) {
            try {
                val request = okhttp3.Request.Builder().url("http://$ip$path")
                    .header("Connection", "close").build()
                http.newCall(request).execute().use {
                    Log.i("McLightingScan", "$path: HTTP ${it.code()} Location=${it.header("Location")}")
                    if (it.code() == 200) Log.i("McLightingScan", "$path: ${it.peekBody(512).string()}")
                }
            } catch (e: java.io.IOException) {
                Log.w("McLightingScan", "$path failed", e)
            }
        }
        val scanner = ScannerDevice(client) { message, error -> Log.d("McLightingScan", message, error) }
        val failures = mutableListOf<ProbeFailure>()
        val devices = mutableListOf<DevListItem>()
        scanner.scan(listOf(formatIpv4(ipNumber)), { failures.add(it) }) { it?.let(devices::add) }
        assertEquals("Probe failures: $failures", listOf(formatIpv4(ipNumber)), devices.map { it.ip })
        if (InstrumentationRegistry.getArguments().getString("scanSubnet") == "true") {
            val addresses = local.hosts.asSequence().filter { it != local.ip }.take(256)
                .map(::formatIpv4).toList()
            val started = android.os.SystemClock.elapsedRealtime()
            devices.clear()
            scanner.scan(addresses) { it?.let(devices::add) }
            Log.i("McLightingScan", "Subnet scan: ${addresses.size} addresses in " +
                "${android.os.SystemClock.elapsedRealtime() - started} ms")
            assertTrue(devices.any { it.ip == formatIpv4(ipNumber) })
        }
    }
}
