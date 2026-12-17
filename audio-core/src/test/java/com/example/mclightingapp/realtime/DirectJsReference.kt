package com.example.mclightingapp.realtime

import com.dokar.quickjs.QuickJs
import com.dokar.quickjs.binding.function

internal suspend fun QuickJs.loadDirectPcm(asset: (String) -> String, now: () -> Double,
    onFft: () -> Unit = {}, publish: (DirectSnapshot?) -> Unit) {
    addModule("audio_protocol.mjs", asset("audio_protocol.mjs"))
    addModule("audio_analyzer.mjs", asset("audio_analyzer.mjs"))
    addModule("direct/band-color.mjs", asset("direct/band-color.mjs"))
    addModule("direct/audio_modulator.mjs", asset("v1/audio_modulator.mjs"))
    addModule("direct/audio_direct_stream.mjs", asset("direct/audio_direct_stream.mjs"))
    addModule("direct/audio_direct_atag.mjs", asset("direct/audio_direct_atag.mjs"))
    function("realtimeNow") { _: Array<Any?> -> now() }
    function("directFftReady") { _: Array<Any?> -> onFft() }
    function("directClear") { _: Array<Any?> -> publish(null) }
    function("directPublish") { args: Array<Any?> ->
        val readyNs = ((args[0] as Number).toDouble() * 1e6).toLong()
        publish(DirectSnapshot(readyNs, ByteArray(args.size - 1) { (args[it + 1] as Number).toByte() }))
    }
    evaluate<Unit>(asset("pcm-bridge.mjs"), asModule = true)
    evaluate<Unit>(asset("direct-pcm.mjs"), asModule = true)
}
