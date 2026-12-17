package com.example.mclightingapp.audio

import android.Manifest
import android.annotation.SuppressLint
import android.content.Intent
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.util.Log
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.LinearLayout
import android.widget.Spinner
import android.widget.TextView
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.webkit.WebViewAssetLoader
import java.io.ByteArrayInputStream
import java.util.UUID

class AudioMonitorActivity : AppCompatActivity() {
    private val token = UUID.randomUUID().toString()
    private val origin = "https://appassets.androidplatform.net"
    private val page = "$origin/assets/audio/index.html"
    private val probeAssets = setOf(page, "$origin/assets/audio/monitor.js",
        "$origin/assets/audio/audio-dsp.js", "$origin/assets/audio/audio-experiment.js",
        "$origin/assets/audio/audio-worklet.js")
    private lateinit var browser: WebView
    private var probePort: AudioProbePort? = null
    private lateinit var choice: Spinner
    private lateinit var status: TextView
    private lateinit var start: Button

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() = finish()
        })
        val panel = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        choice = Spinner(this).apply {
            adapter = ArrayAdapter(this@AudioMonitorActivity, android.R.layout.simple_spinner_dropdown_item,
                listOf("Silence", "100 Hz", "1000 Hz", "5000 Hz", "Mixed tones", "Variable amplitude",
                    "Microphone", "Android playback"))
        }
        status = TextView(this)
        start = Button(this).apply { text = "Start"; setOnClickListener { requestSource() } }
        panel.addView(choice)
        panel.addView(start)
        panel.addView(Button(this).apply {
            text = "Stop"
            setOnClickListener {
                if (AudioStream.hasCapture()) {
                    startService(Intent(this@AudioMonitorActivity, AudioCaptureService::class.java)
                        .setAction(AudioCaptureService.STOP))
                }
            }
        })
        panel.addView(status)
        val assets = WebViewAssetLoader.Builder().addPathHandler(
            "/assets/", WebViewAssetLoader.AssetsPathHandler(this)
        ).build()
        browser = WebView(this).apply {
            settings.javaScriptEnabled = true
            settings.allowFileAccess = false
            settings.allowContentAccess = false
            settings.mixedContentMode = android.webkit.WebSettings.MIXED_CONTENT_NEVER_ALLOW
            if (WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER)) {
                WebViewCompat.addWebMessageListener(this, "AudioProbeDiagnostics", setOf(origin)) {
                    _, message, sourceOrigin, mainFrame, _ ->
                    val payload = message.data.orEmpty()
                    if (mainFrame && sourceOrigin.toString() == origin && payload.length in 1..1600) {
                        val data = runCatching { org.json.JSONObject(payload) }.getOrNull()
                        val event = data?.optString("event")
                        if (event == "port-start" || event == "port-stop") {
                            if (Build.VERSION.SDK_INT >= 23 && data?.optString("token") == token) {
                                probePort?.close()
                                probePort = if (event == "port-start") AudioProbePort(browser, origin, token) else null
                            }
                            return@addWebMessageListener
                        }
                        if (event == "start") AudioStream.probeEnabled = true
                        if (event == "stop") AudioStream.probeEnabled = false
                        Log.i("Audio001D", "page nativeMs=${SystemClock.elapsedRealtime()} $payload")
                    }
                }
            }
            webViewClient = object : WebViewClient() {
                override fun shouldOverrideUrlLoading(view: WebView, url: String) = true
                override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest) = true

                override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
                    finish()
                    return true
                }

                override fun onPageFinished(view: WebView, url: String) {
                    if (url == page) view.evaluateJavascript("window.startAudioMonitor('$token')", null)
                }

                override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse {
                    val url = request.url.toString()
                    val callerOrigin = request.requestHeaders.entries
                        .firstOrNull { it.key.equals("Origin", ignoreCase = true) }?.value
                    if (request.method == "GET") {
                        if (url == "$origin/audio/v1/frames" && !request.isForMainFrame &&
                            (callerOrigin == null || callerOrigin == origin) &&
                            request.requestHeaders.entries.any {
                                it.key.equals("X-Audio-Token", ignoreCase = true) && it.value == token
                            }) {
                            val (headers, body) = AudioStream.poll()
                            return WebResourceResponse("application/octet-stream", null, 200, "OK",
                                headers, ByteArrayInputStream(body))
                        }
                        if (url in probeAssets) {
                            assets.shouldInterceptRequest(request.url)?.let { return it }
                        }
                    }
                    return WebResourceResponse("text/plain", "UTF-8", 403, "Forbidden",
                        mapOf("Cache-Control" to "no-store"), ByteArrayInputStream(ByteArray(0)))
                }
            }
            loadUrl(page)
        }
        panel.addView(browser, LinearLayout.LayoutParams(-1, 0, 1f))
        setContentView(panel)
    }

    private fun requestSource() {
        status.text = ""
        val selection = choice.selectedItemPosition
        if (selection < 6) {
            launch(1, signal = selection)
            return
        }
        val source = if (selection == 6) 2 else 3
        if (source == 3 && Build.VERSION.SDK_INT < 29) {
            status.text = "Playback capture requires Android 10"
            return
        }
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            start.isEnabled = false
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), source)
        } else {
            requestCapture(source)
        }
    }

    private fun requestCapture(source: Int) {
        if (source == 2) {
            launch(source)
        } else {
            start.isEnabled = false
            val manager = getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            startActivityForResult(manager.createScreenCaptureIntent(), 10)
        }
    }

    override fun onRequestPermissionsResult(code: Int, permissions: Array<out String>, results: IntArray) {
        super.onRequestPermissionsResult(code, permissions, results)
        start.isEnabled = true
        if (results.firstOrNull() == PackageManager.PERMISSION_GRANTED) requestCapture(code)
        else status.text = "Audio permission denied"
    }

    override fun onActivityResult(code: Int, result: Int, data: Intent?) {
        super.onActivityResult(code, result, data)
        if (code != 10) return
        start.isEnabled = true
        if (result == RESULT_OK && data != null) launch(3, result = result, projection = data)
        else status.text = "Playback capture cancelled"
    }

    private fun launch(source: Int, signal: Int = 0, result: Int = 0, projection: Intent? = null) {
        val intent = Intent(this, AudioCaptureService::class.java)
            .putExtra(AudioCaptureRequest.SOURCE, source).putExtra(AudioCaptureRequest.SIGNAL, signal)
        if (source == AudioCaptureRequest.PLAYBACK &&
            AudioCaptureRequest.withProjection(intent, result, projection) == null) return
        if (this.intent.hasExtra(CAPTURE_ONLY_EXTRA)) {
            intent.putExtra(CAPTURE_ONLY_EXTRA, this.intent.getBooleanExtra(CAPTURE_ONLY_EXTRA, false))
        }
        runCatching { ContextCompat.startForegroundService(this, intent) }.onFailure {
            status.text = "Unable to start capture"
        }
    }

    override fun onResume() {
        super.onResume()
        AudioStream.touchClient()
        AudioCaptureService.monitorVisible = true
        logLifecycle("resume")
    }

    override fun onPause() {
        AudioCaptureService.monitorVisible = false
        logLifecycle("pause")
        super.onPause()
    }

    override fun onStop() {
        logLifecycle("stop")
        super.onStop()
    }

    private fun logLifecycle(event: String) {
        Log.i("Audio001D", "activity nativeMs=${SystemClock.elapsedRealtime()} event=$event")
    }

    override fun onDestroy() {
        logLifecycle("destroy")
        AudioStream.probeEnabled = false
        if (Build.VERSION.SDK_INT >= 23) probePort?.close()
        if (application !is AudioPcmSink.Factory) {
            stopService(Intent(this, AudioCaptureService::class.java))
        }
        (browser.parent as? android.view.ViewGroup)?.removeView(browser)
        browser.destroy()
        super.onDestroy()
    }
}




