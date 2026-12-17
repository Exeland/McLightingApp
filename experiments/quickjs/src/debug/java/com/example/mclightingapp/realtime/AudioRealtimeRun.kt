package com.example.mclightingapp.realtime

import android.content.Context
import android.util.Log
import com.dokar.quickjs.QuickJs
import com.dokar.quickjs.binding.function
import kotlinx.coroutines.*
import java.util.concurrent.atomic.AtomicReference

internal object ModulationSettings {
    // An empty override leaves all defaults in the canonical module.
    val json = AtomicReference("{}")
    val localJson = AtomicReference("{}")
}

internal suspend fun QuickJs.loadRealtimePcm(
    asset: (String) -> String, sink: RealtimeSnapshotSink, withdraw: () -> Unit, now: () -> Double
) {
    bindRealtimeSnapshots(sink)
    function("withdrawRealtimeSnapshot") { _: Array<Any?> -> withdraw(); true }
    function("realtimeNow") { _: Array<Any?> -> now() }
    addModule("audio_modulator.mjs", asset("audio_modulator.mjs"))
    evaluate<Unit>(asset("realtime-pcm.mjs"), asModule = true)
}

internal class AudioRealtimeRun(
    context: Context, rate: Int, password: String?, expectedDevice: Pair<String, String>,
    onActive: () -> Unit, onStop: (String?) -> Unit
) : AutoCloseable {
    private val first = CompletableDeferred<Unit>()
    @Volatile private var client: RealtimeControlClient? = null
    private val job: Job

    init {
        check(realtimeOwner.tryLock()) { "Realtime transport already in use" }
        job = CoroutineScope(Dispatchers.IO + CoroutineExceptionHandler { _, _ ->
            Log.e(REALTIME_TAG, "Realtime control failed")
        }).launch {
            val route = openRealtimeRoute(context, rate, expectedDevice, onActive, { end -> end.captureError()?.let(onStop) },
                showModulationDiagnostics = true)
            if (route == null) {
                onStop("Controller route unavailable")
                return@launch
            }
            route.use {
                client = route.client
                try {
                    // Start HTTP only after a genuinely new FFT result has been published.
                    if (withTimeoutOrNull(3000) { first.await() } != null) route.client.run(password)
                    else {
                        Log.i(REALTIME_TAG, "end=NO_FRESH_AUDIO_SNAPSHOT")
                        onStop("No fresh audio snapshot")
                    }
                } finally {
                    client = null
                }
            }
        }
        job.invokeOnCompletion { error ->
            realtimeOwner.unlock()
            if (error != null && error !is CancellationException) onStop("Realtime control failed")
        }
    }

    val sink = RealtimeSnapshotSink { mask, speed, brightness, r, g, b, fresh ->
        client?.let {
            it.sink.publish(mask, speed, brightness, r, g, b, fresh)
            if (fresh) first.complete(Unit)
        }
    }

    fun withdraw() {
        client?.withdrawSnapshot()
    }

    suspend fun awaitStop() = job.join()

    override fun close() {
        sink.publish(0, 0, 0, 0, 0, 0, false)
        job.cancel()
    }
}

internal fun RealtimeControlClient.End.captureError(): String? = when (this) {
    RealtimeControlClient.End.STOPPED -> null
    RealtimeControlClient.End.SOURCE_STALE -> "PCM timeout"
    RealtimeControlClient.End.ROUTE_CHANGED -> "Controller route changed"
    RealtimeControlClient.End.AUTHORIZATION -> "Controller authorization required"
    RealtimeControlClient.End.IDENTITY -> "Controller identity changed"
    RealtimeControlClient.End.CONFLICT -> "Realtime session lost or busy"
    RealtimeControlClient.End.NETWORK -> "Controller connection failed"
    RealtimeControlClient.End.TIMEOUT -> "Controller request timed out"
    RealtimeControlClient.End.HTTP_ERROR -> "Controller rejected the request"
    RealtimeControlClient.End.PROTOCOL -> "Invalid controller response"
    RealtimeControlClient.End.SEQUENCE_EXHAUSTED -> "Realtime sequence exhausted"
    RealtimeControlClient.End.UNSUPPORTED -> "Controller does not support MODULATION v1"
    RealtimeControlClient.End.CLIENT_FAILURE -> "Realtime processing failed"
}