package com.example.mclightingapp.audio

import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Base64
import android.webkit.WebMessage
import android.webkit.WebMessagePort
import android.webkit.WebView
import androidx.annotation.RequiresApi
import org.json.JSONObject
import java.util.concurrent.atomic.AtomicBoolean

@RequiresApi(Build.VERSION_CODES.M)
internal class AudioProbePort(view: WebView, origin: String, token: String) {
    private val main = Handler(Looper.getMainLooper())
    private val dirty = AtomicBoolean(true)
    private val posted = AtomicBoolean(false)
    @Volatile private var credit = false
    @Volatile private var closed = false
    private val pair = view.createWebMessageChannel()
    private val port = pair[0]
    private val notifySource: () -> Unit = {
        dirty.set(true)
        schedule()
    }

    init {
        view.postWebMessage(WebMessage("audio001d:$token", arrayOf(pair[1])), Uri.parse(origin))
        port.setWebMessageCallback(object : WebMessagePort.WebMessageCallback() {
            override fun onMessage(sender: WebMessagePort, message: WebMessage) {
                if (message.data == "next" && !closed) {
                    credit = true
                    schedule()
                }
            }
        })
        AudioStream.probeConsumer = notifySource
    }

    private fun schedule() {
        if (closed || !credit || !posted.compareAndSet(false, true)) return
        main.post {
            posted.set(false)
            if (closed || !credit || !dirty.getAndSet(false)) return@post
            credit = false
            val (headers, body) = AudioStream.poll()
            val envelope = JSONObject().put("headers", JSONObject(headers))
                .put("body", Base64.encodeToString(body, Base64.NO_WRAP))
            runCatching { port.postMessage(WebMessage(envelope.toString())) }.onFailure { close() }
        }
    }

    fun close() {
        if (closed) return
        closed = true
        if (AudioStream.probeConsumer === notifySource) AudioStream.probeConsumer = null
        port.close()
    }
}
