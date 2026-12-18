package com.example.mclightingapp.realtime

import android.content.Context
import android.os.SystemClock
import android.util.Log
import com.google.gson.JsonObject

object LocalModulationStatus {
    enum class ControllerPhase { CHECKING, AUTHORIZED, CHECK_FAILED, OPENING, PREPARED, CANCELLED, REJECTED, ACTIVE, UNKNOWN, ENDED, WAITING_TO_SEND, SENDING_UNCONFIRMED }
    data class Controller(val host: String, val phase: ControllerPhase)

    @Volatile var text = ""
    @Volatile var controllers = emptyList<Controller>()
    @Volatile var metrics = ""
    @Volatile var transport = ""
    @Volatile var request = ""

    fun reset() {
        text = ""
        controllers = emptyList()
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
            "Connect/queue ${summary.connectionMs ?: "вЂ“"} ms, send ${summary.sendingMs ?: "вЂ“"} ms, " +
            "wait ${summary.waitingResponseMs ?: "вЂ“"} ms, read ${summary.readingResponseMs ?: "вЂ“"} ms"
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
        state: LocalGeneratorState, started: () -> Unit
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
                        state.start(now(), color)
                        started()
                    }

                    override suspend fun next(): JsonObject? =
                        state.next(now())?.takeIf { state.sent(it, now()) }?.let { command ->
                            JsonObject().apply { addProperty("id", command.id); add("body", command.body) }
                        } ?: state.reason?.let { reason -> JsonObject().apply { addProperty("close", reason) } }

                    override suspend fun settle(id: Int, result: String) {
                        state.settle(id, result, now())
                    }

                    override suspend fun stop(end: RealtimeControlClient.End) {
                        val reason = when (end) {
                            RealtimeControlClient.End.SOURCE_STALE -> "pcm-timeout"
                            RealtimeControlClient.End.CONFLICT -> "session-lost"
                            else -> end.name.lowercase().replace('_', '-')
                        }
                        state.stop(reason)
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

    private fun now() = SystemClock.elapsedRealtimeNanos() / 1e6
}
