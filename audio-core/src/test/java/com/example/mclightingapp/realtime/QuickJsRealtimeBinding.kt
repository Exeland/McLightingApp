package com.example.mclightingapp.realtime

import com.dokar.quickjs.QuickJs
import com.dokar.quickjs.binding.function

/** Call on the runtime's dispatcher when a JS parameter producer is configured. */
internal fun QuickJs.bindRealtimeSnapshots(sink: RealtimeSnapshotSink) {
    function("publishRealtimeSnapshot") { args: Array<Any?> ->
        if (args.size != 7) return@function false
        if (args[6] == false) {
            sink.publish(0, 0, 0, 0, 0, 0, false)
            return@function true
        }
        if (args[6] != true) return@function false
        val values = IntArray(6)
        for (index in values.indices) {
            val number = (args[index] as? Number)?.toDouble() ?: return@function false
            val value = number.toInt()
            val range = if (index == 0) 1..RealtimeParameters.ALL else 0..255
            if (value !in range || value.toDouble() != number) return@function false
            values[index] = value
        }
        sink.publish(values[0], values[1], values[2], values[3], values[4], values[5], true)
        true
    }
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

