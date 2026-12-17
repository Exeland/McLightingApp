package com.example.mclightingapp

import android.content.Context
import android.net.ConnectivityManager
import android.os.Build
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

@RunWith(AndroidJUnit4::class)
class ControlNetworkTest {
    @Suppress("DEPRECATION")
    @Test fun publicPageAndJavascriptUseLocalBindingAndReleaseIt() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val address = InstrumentationRegistry.getArguments().getString("controllerIp")
        assumeTrue(address != null)
        val ip = requireNotNull(parseIpv4(address.orEmpty()))
        val context = instrumentation.targetContext
        val manager = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val selected = controllerRoute(manager)
        assumeTrue(selected.vpn == null)
        val local = requireNotNull(selected.local)
        require(ip in local.hosts && ip != local.ip)
        val previous = if (Build.VERSION.SDK_INT >= 23) manager.boundNetworkForProcess
            else ConnectivityManager.getProcessDefaultNetwork()
        val complete = CountDownLatch(1)
        val result = AtomicReference<String>()
        val route = ControlNetworkController(manager) {
            result.set("Network changed")
            complete.countDown()
        }
        var browser: WebView? = null
        try {
            lateinit var connection: ControlNetworkController.Connection
            instrumentation.runOnMainSync { connection = route.connect(selected) }
            connection.verifySockets()
            instrumentation.runOnMainSync {
                browser = WebView(context).apply {
                    settings.javaScriptEnabled = true
                    webChromeClient = object : WebChromeClient() {
                        override fun onReceivedTitle(view: WebView, title: String?) {
                            if (title?.startsWith("route-probe-") == true) {
                                result.set(title)
                                complete.countDown()
                            }
                        }
                    }
                    webViewClient = object : WebViewClient() {
                        override fun onPageFinished(view: WebView, url: String?) {
                            view.evaluateJavascript("""
                                fetch('/discovery.json', {cache:'no-store'}).then(async r => {
                                  const data = await r.json();
                                  document.title = 'route-probe-' +
                                    (r.ok && data.type === 'McLighting' ? 'ok' : 'invalid-response');
                                }).catch(() => { document.title = 'route-probe-fetch-failed'; });
                            """.trimIndent(), null)
                        }

                        override fun onReceivedError(view: WebView, code: Int, description: String?, url: String?) {
                            result.set("WebView transport error $code")
                            complete.countDown()
                        }

                        override fun onReceivedHttpError(view: WebView, request: WebResourceRequest, response: WebResourceResponse) {
                            if (!request.isForMainFrame) return
                            result.set("WebView HTTP ${response.statusCode}")
                            complete.countDown()
                        }
                    }
                    loadUrl("http://${formatIpv4(ip)}/discovery.json")
                }
            }
            assertTrue("No WebView result", complete.await(20, TimeUnit.SECONDS))
            assertEquals("route-probe-ok", result.get())
            assertTrue(connection.isBound())
        } finally {
            instrumentation.runOnMainSync {
                browser?.stopLoading()
                browser?.destroy()
                route.close()
            }
        }
        val restored = if (Build.VERSION.SDK_INT >= 23) manager.boundNetworkForProcess
            else ConnectivityManager.getProcessDefaultNetwork()
        assertEquals(previous, restored)
    }

    @Suppress("DEPRECATION")
    @Test fun controllerWebViewPreservesPostBodiesOnEmulator() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        assumeTrue(InstrumentationRegistry.getArguments().getString("emulatorPostProbe") == "true")
        assumeTrue(Build.MODEL.contains("sdk_gphone"))
        val context = instrumentation.targetContext
        val preferences = context.getSharedPreferences(WiFiConstants.SAVED_DEVICE_PREFERENCES, Context.MODE_PRIVATE)
        val previous = preferences.getString(WiFiConstants.LAST_DEVICE, null)
        val previousDevices = preferences.getString("devices_v2", null)
        val manager = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val local = requireNotNull(selectLocalNetwork(manager))
        val boundBefore = manager.boundNetworkForProcess
        try {
            val store = DeviceStore(context)
            val devices = listOf(
                DevListItem("Route simulator", "10.0.2.2", "", "mclighting-ab12cd34ef56"),
                DevListItem("Other route simulator", "10.0.2.2:8765", "", "mclighting-ab12cd34ef57")
            )
            store.save(devices)
            for (device in devices) {
                ActivityScenario.launch(ControlActivity::class.java).use { scenario ->
                    instrumentation.selectSavedDevice(device.name)
                    val result = CountDownLatch(1)
                    val deadline = android.os.SystemClock.elapsedRealtime() + 20000
                    while (result.count > 0 && android.os.SystemClock.elapsedRealtime() < deadline) {
                        scenario.onActivity { activity ->
                            val container = activity.findViewById<android.view.ViewGroup>(R.id.webContainer)
                            val browser = container.getChildAt(0) as? WebView
                            browser?.evaluateJavascript("""
                                document.getElementById('status')?.textContent + '|' +
                                document.getElementById('result')?.textContent
                            """.trimIndent()) { value ->
                                if (value == "\"POST body verified|File body verified\"") result.countDown()
                            }
                        }
                        result.await(300, TimeUnit.MILLISECONDS)
                    }
                    assertEquals("Both bodies delivered to ${device.ip}", 0L, result.count)
                    assertEquals(local.network, manager.boundNetworkForProcess)
                }
                assertEquals(boundBefore, manager.boundNetworkForProcess)
            }
        } finally {
            preferences.edit().apply {
                if (previous == null) remove(WiFiConstants.LAST_DEVICE)
                else putString(WiFiConstants.LAST_DEVICE, previous)
                if (previousDevices == null) remove("devices_v2")
                else putString("devices_v2", previousDevices)
            }.commit()
        }
    }
}
