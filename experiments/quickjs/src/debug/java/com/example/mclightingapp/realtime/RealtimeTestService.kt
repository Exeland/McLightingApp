package com.example.mclightingapp.realtime

import android.app.*
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.util.Log
import android.widget.*
import com.example.mclightingapp.*
import kotlinx.coroutines.*

internal enum class RealtimeTestPattern(val mask: Int) {
    BRIGHTNESS(RealtimeParameters.BRIGHTNESS), RGB(RealtimeParameters.COLOR),
    SPEED(RealtimeParameters.SPEED), ALL(RealtimeParameters.ALL);

    fun publish(sink: RealtimeSnapshotSink, elapsedMs: Long) {
        fun triangle(shift: Long): Int {
            val position = ((elapsedMs + shift) / 8 % 510).toInt()
            return if (position <= 255) position else 510 - position
        }
        sink.publish(mask, triangle(700), triangle(0), triangle(0),
            triangle(1360), triangle(2720), true)
    }
}

class RealtimeTestActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val layout = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        fun selector(values: List<String>) = Spinner(this).also {
            it.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, values)
            layout.addView(it)
        }
        val rates = listOf(10, 25, 50)
        val rate = selector(rates.map { "$it Hz" }).apply { setSelection(1) }
        val patterns = RealtimeTestPattern.entries
        val pattern = selector(patterns.map { it.name }).apply { setSelection(patterns.lastIndex) }
        val password = EditText(this).apply {
            hint = "Controller password (if needed)"
            inputType = android.text.InputType.TYPE_CLASS_TEXT or
                android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD
            isSaveEnabled = false
        }
        layout.addView(password)
        layout.addView(Button(this).apply {
            text = "Start realtime test"
            setOnClickListener {
                val secret = password.text.toString()
                if (secret.isNotEmpty() && !validControllerPassword(secret)) {
                    password.error = "Invalid controller password"
                    return@setOnClickListener
                }
                val start = Intent(this@RealtimeTestActivity, RealtimeTestService::class.java)
                    .putExtra("rate", rates[rate.selectedItemPosition])
                    .putExtra("pattern", patterns[pattern.selectedItemPosition].name)
                    .putExtra("password", secret)
                password.text.clear()
                if (Build.VERSION.SDK_INT >= 26) startForegroundService(start) else startService(start)
            }
        })
        layout.addView(Button(this).apply {
            text = "Stop realtime test"
            setOnClickListener {
                startService(Intent(this@RealtimeTestActivity, RealtimeTestService::class.java).setAction("stop"))
            }
        })
        setContentView(layout)
    }
}

class RealtimeTestService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var running: Job? = null

    override fun onBind(intent: Intent?) = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == "stop") {
            if (running?.isActive == true) running?.cancel() else if (running == null) stopSelf()
            return START_NOT_STICKY
        }
        if (running != null) return START_NOT_STICKY
        val notifications = getSystemService(NotificationManager::class.java)
        val channel = "realtime-test"
        val notification = if (Build.VERSION.SDK_INT >= 26) {
            notifications.createNotificationChannel(NotificationChannel(channel,
                "Realtime control test", NotificationManager.IMPORTANCE_LOW))
            Notification.Builder(this, channel)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
        }
        val stop = PendingIntent.getService(this, 0,
            Intent(this, RealtimeTestService::class.java).setAction("stop"), PendingIntent.FLAG_IMMUTABLE)
        startForeground(23, notification.setContentTitle("McLighting realtime test")
            .setSmallIcon(android.R.drawable.ic_media_play)
            .addAction(Notification.Action.Builder(null, "Stop", stop).build()).build())

        val job = scope.launch(start = CoroutineStart.LAZY) {
            try {
                withContext(Dispatchers.IO) {
                    runTest(intent?.getIntExtra("rate", 25) ?: 25,
                        RealtimeTestPattern.valueOf(intent?.getStringExtra("pattern") ?: "ALL"),
                        intent?.getStringExtra("password")?.takeIf { it.isNotEmpty() })
                }
            } finally {
                running = null
                stopSelf()
            }
        }
        running = job
        job.start()
        return START_NOT_STICKY
    }

    private suspend fun runTest(rate: Int, pattern: RealtimeTestPattern, password: String?) = coroutineScope {
        if (!realtimeOwner.tryLock()) {
            Log.i(REALTIME_TAG, "end=REALTIME_ALREADY_ACTIVE")
            return@coroutineScope
        }
        try {
            val route = openRealtimeRoute(this@RealtimeTestService, rate) ?: return@coroutineScope
            route.use { runGenerator(it.client, pattern, password) }
        } finally {
            realtimeOwner.unlock()
        }
    }

    private suspend fun runGenerator(
        client: RealtimeControlClient, pattern: RealtimeTestPattern, password: String?
    ) = coroutineScope {
        val began = SystemClock.elapsedRealtime()
        pattern.publish(client.sink, 0)
        val generator = launch {
            while (isActive) {
                delay(10)
                pattern.publish(client.sink, SystemClock.elapsedRealtime() - began)
            }
        }
        try {
            client.run(password)
        } finally {
            generator.cancel()
        }
        Unit
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }
}
