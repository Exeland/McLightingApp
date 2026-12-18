package com.example.mclightingapp.realtime

internal fun writeAtagV3Header(packet: ByteArray, streamId: ByteArray, sequence: Long) {
    require(packet.size in 24..MODULATION_UDP_LIMIT && streamId.size == 16)
    packet[0] = 0x4d
    packet[1] = 0x4c
    packet[2] = 3
    packet[3] = 0
    writeDirectSequence(packet, sequence)
    streamId.copyInto(packet, 8)
}
