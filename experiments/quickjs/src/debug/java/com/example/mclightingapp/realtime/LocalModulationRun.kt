package com.example.mclightingapp.realtime

import android.content.Context
import android.os.SystemClock
import android.util.Log
import com.dokar.quickjs.QuickJs
import com.dokar.quickjs.binding.function
import com.google.gson.JsonObject
import com.google.gson.JsonParser

internal object LocalModulationStatus {
    @Volatile var text = ""
    @Volatile var metrics = ""
    @Volatile var transport = ""
    @Volatile var request = ""

    fun reset() {
        text = ""
        metrics = ""
        transport = ""
        request = ""
    }

    fun transport(diagnostics: RealtimeControlClient.Diagnostics) {
        transport = "HTTP: ${diagnostics.sent} sent, ${diagnostics.accepted} accepted, " +
            "${diagnostics.rejected} rejected, ${diagnostics.unknown} unknown, " +
            "${diagnostics.cancelledRequests} cancelled requests"
    }

    fun request(summary: RealtimeRequestTrace.Summary) {
        request = "${summary.operation} ${summary.outcome} at ${summary.phase}\n" +
            "Connect/queue ${summary.connectionMs ?: "–"} ms, send ${summary.sendingMs ?: "–"} ms, " +
            "wait ${summary.waitingResponseMs ?: "–"} ms, read ${summary.readingResponseMs ?: "–"} ms"
    }
}

internal class LocalModulationRun(
    private val context: Context, private val password: String?,
    private val expectedDevice: Pair<String, String>,
    private val onActive: () -> Unit, private val onStop: (String?) -> Unit
) {
    @Volatile private var lastPcm = Long.MIN_VALUE

    fun received(atNanos: Long) {
        lastPcm = atNanos
    }

    fun fresh(): Boolean {
        val last = lastPcm
        return last != Long.MIN_VALUE && SystemClock.elapsedRealtimeNanos() - last < 250_000_000L
    }

    suspend fun run(
        runtime: QuickJs, started: () -> Unit
    ) {
        if (!realtimeOwner.tryLock()) {
            onStop("Realtime transport already in use")
            return
        }
        try {
            val route = openRealtimeRoute(context, 10, expectedDevice, onActive, { end -> end.captureError()?.let(onStop) },
                showModulationDiagnostics = true)
            if (route == null) {
                onStop("Controller route unavailable")
                return
            }
            route.use {
                val result = it.client.runLocal(password, object : RealtimeControlClient.LocalController {
                    override fun fresh() = this@LocalModulationRun.fresh()
                    override suspend fun start(color: JsonObject) {
                        runtime.evaluate<Unit>("localStart(${now()}, $color)")
                        started()
                    }

                    override suspend fun next(): JsonObject? =
                        runtime.evaluate<String?>("localNext(${now()})")?.let { packet ->
                            JsonParser().parse(packet).asJsonObject
                        }

                    override suspend fun settle(id: Int, result: String) {
                        runtime.evaluate<Unit>("localSettle($id, '$result', ${now()})")
                    }

                    override suspend fun stop(end: RealtimeControlClient.End) {
                        val reason = when (end) {
                            RealtimeControlClient.End.SOURCE_STALE -> "pcm-timeout"
                            RealtimeControlClient.End.CONFLICT -> "session-lost"
                            else -> end.name.lowercase().replace('_', '-')
                        }
                        runtime.evaluate<Unit>("localStop('$reason')")
                    }

                    override fun status(value: String) {
                        LocalModulationStatus.text = value
                    }
                })
                if (result == RealtimeControlClient.End.STOPPED) onStop(null)
            }
        } finally {
            realtimeOwner.unlock()
        }
    }

    suspend fun load(runtime: QuickJs, asset: (String) -> String) {
        runtime.loadLocalModules(asset)
        runtime.function("localNow") { _: Array<Any?> -> now() }
        runtime.evaluate<Unit>(asset("local-pcm.mjs"), asModule = true)
    }

    suspend fun metrics(runtime: QuickJs) {
        val metrics = runtime.evaluate<String>("localMetrics()")
        val snapshot = JsonParser().parse(metrics).asJsonObject
        val stats = snapshot.getAsJsonObject("stats")
        LocalModulationStatus.metrics = buildString {
            append("PCM ${snapshot["blocks"].asInt}, FFT ${snapshot["windows"].asInt}, ")
            append("accents ${snapshot["accents"].asInt}")
            if (stats != null) {
                for (channel in listOf("speed", "brightness")) {
                    val count = stats.getAsJsonObject(channel)
                    fun value(key: String) = count[key]?.asInt ?: 0
                    val pending = (value("formed") - value("sent") - value("expired") -
                        value("displaced") - value("cancelled")).coerceAtLeast(0)
                    append("\n$channel: ${value("formed")} formed, ${value("sent")} sent, ")
                    append("${value("confirmed")} confirmed, ${value("expired")} expired, ")
                    append("${value("displaced")} replaced, ${value("cancelled")} cleared, ")
                    append("${value("unknown")} unknown, ${value("rejected")} rejected, ")
                    append("${value("lost")} session lost, $pending pending")
                }
            }
        }
        Log.i(REALTIME_TAG, metrics)
    }

    private fun now() = SystemClock.elapsedRealtimeNanos() / 1e6
}

internal fun QuickJs.loadLocalModules(asset: (String) -> String) {
    for (name in listOf("audio_protocol", "audio_analyzer", "audio_modulator",
        "audio_music_analysis", "audio_local_controller")) {
        addModule("v1/$name.mjs", asset("v1/$name.mjs"))
    }
}
