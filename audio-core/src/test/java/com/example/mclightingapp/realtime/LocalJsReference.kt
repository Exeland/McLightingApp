package com.example.mclightingapp.realtime

import com.dokar.quickjs.QuickJs
import com.dokar.quickjs.binding.function

internal fun QuickJs.loadLocalModules(asset: (String) -> String) {
    addModule("v1/audio_protocol.mjs", asset("audio_protocol.mjs"))
    for (name in listOf("audio_analyzer", "audio_modulator",
        "audio_music_analysis", "audio_local_controller")) {
        addModule("v1/$name.mjs", asset("v1/$name.mjs"))
    }
}

internal suspend fun QuickJs.loadUdpPcm(
    asset: (String) -> String, options: String, rate: Int,
    now: () -> Double, send: (String, Double?) -> Boolean
) {
    loadLocalModules(asset)
    addModule("v1/audio_udp_controller.mjs", asset("v1/audio_udp_controller.mjs"))
    function("udpNow") { _: Array<Any?> -> now() }
    function("udpSubmit") { args: Array<Any?> ->
        val json = args.getOrNull(0) as? String
        val port = (args.getOrNull(1) as? Number)?.toDouble()
        val expires = args.getOrNull(2)
        json != null && port == MODULATION_UDP_PORT.toDouble() &&
            (expires == null || expires is Number) && send(json, expires?.toDouble())
    }
    evaluate<Unit>(asset("udp-pcm.mjs"), asModule = true)
    evaluate<Unit>("udpConfigure($options, $rate)")
}

