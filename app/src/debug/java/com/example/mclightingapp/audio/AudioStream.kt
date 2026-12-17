package com.example.mclightingapp.audio

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.ArrayDeque
import java.util.UUID
import kotlin.math.PI
import kotlin.math.sin

internal object AudioStream {
    const val RATE = 48000
    const val SAMPLES = 960
    const val FRAME_BYTES = 1960
    private const val LAST_SEQUENCE = 0xffffffffL
    enum class State { STOPPED, STARTING, RUNNING, STOPPING, ERROR }

    private val frames = ArrayDeque<ByteArray>(4)
    private var state = State.STOPPED
    private var session = ""
    private var sessionBytes = ByteArray(16)
    private var source = -1
    private var revision = 0L
    private var sequence = 0L
    private var dropped = 0L
    private var delivered = 0L
    private var detail = ""
    private var lastPoll = 0L
    @Volatile var probeEnabled = false
    @Volatile var probeConsumer: (() -> Unit)? = null
    private var nextProbeMs = 0L

    @Synchronized fun begin(id: Int, sessionId: UUID = UUID.randomUUID()) {
        require(id in 0..2)
        source = id
        resetSession(sessionId)
        lastPoll = System.nanoTime()
        update(State.STARTING)
    }

    private fun resetSession(id: UUID) {
        session = id.toString().replace("-", "")
        sessionBytes = ByteBuffer.allocate(16)
            .putLong(id.mostSignificantBits).putLong(id.leastSignificantBits).array()
        sequence = 0
        dropped = 0
        delivered = 0
        frames.clear()
    }

    @Synchronized fun update(next: State, message: String = "") {
        state = next
        detail = message
        if (next != State.RUNNING) frames.clear()
        probeConsumer?.invoke()
    }

    @Synchronized fun publish(samples: ShortArray, discontinuity: Boolean = false) {
        if (state != State.RUNNING) return
        if (sequence > LAST_SEQUENCE) resetSession(UUID.randomUUID())
        val frame = encode(samples, sessionBytes, source, sequence++, discontinuity)
        if (frames.size == 4) {
            val evicted = frames.removeFirst()
            if (evicted[7] != 0.toByte()) frames.getFirst()[7] = 1
            dropped++
        }
        frames.addLast(frame)
        probeConsumer?.invoke()
        if (probeEnabled) {
            val now = android.os.SystemClock.elapsedRealtime()
            if (now >= nextProbeMs) {
                nextProbeMs = now + 1000
                android.util.Log.i("Audio001D", "native nativeMs=$now session=$session " +
                    "produced=$sequence delivered=$delivered dropped=$dropped queue=${frames.size}")
            }
        }
    }

    internal fun encode(samples: ShortArray, sessionId: ByteArray, source: Int, sequence: Long,
        discontinuity: Boolean): ByteArray {
        require(samples.size == SAMPLES && sessionId.size == 16 && source in 0..2 &&
            sequence in 0..LAST_SEQUENCE)
        val frame = ByteBuffer.allocate(FRAME_BYTES).order(ByteOrder.LITTLE_ENDIAN)
        frame.put("MCAU".toByteArray(Charsets.US_ASCII))
        frame.put(1).put(source.toByte()).put(0).put((if (discontinuity) 1 else 0).toByte())
        frame.put(sessionId)
        frame.putInt(sequence.toInt()).putLong(sequence * SAMPLES)
        frame.putShort(RATE.toShort()).put(1).put(1)
        samples.forEach { frame.putShort(it) }
        return frame.array()
    }

    @Synchronized fun poll(): Pair<Map<String, String>, ByteArray> {
        lastPoll = System.nanoTime()
        val bytes = ByteArray(frames.size * FRAME_BYTES)
        var offset = 0
        while (frames.isNotEmpty()) {
            frames.removeFirst().copyInto(bytes, offset)
            offset += FRAME_BYTES
            delivered++
        }
        return mapOf(
            "Cache-Control" to "no-store",
            "X-Audio-Version" to "1",
            "X-Audio-State" to state.name,
            "X-Audio-Source" to (if (source < 0) "none" else source.toString()),
            "X-Audio-Revision" to (++revision).toString(),
            "X-Audio-Capture-Loss" to (if (source > 0) "unknown" else "none"),
            "X-Audio-Session" to session,
            "X-Audio-Dropped" to dropped.toString(),
            "X-Audio-Delivered" to delivered.toString(),
            "X-Audio-Detail" to detail
        ) to bytes
    }

    @Synchronized fun hasCapture() = state == State.STARTING || state == State.RUNNING

    @Synchronized fun touchClient() { lastPoll = System.nanoTime() }

    @Synchronized fun clientExpired() = System.nanoTime() - lastPoll > 5_000_000_000L

    fun tone(samples: ShortArray, block: Long, signal: Int) {
        for (index in samples.indices) {
            val t = (block * SAMPLES + index).toDouble() / RATE
            val wave = when (signal) {
                1 -> sin(2 * PI * 100 * t)
                2 -> sin(2 * PI * 1000 * t)
                3 -> sin(2 * PI * 5000 * t)
                4 -> (sin(2 * PI * 100 * t) + sin(2 * PI * 1000 * t) + sin(2 * PI * 5000 * t)) / 3
                5 -> sin(2 * PI * 1000 * t) * (1 + sin(PI * t)) / 2
                else -> 0.0
            }
            samples[index] = (wave * 24000).toInt().toShort()
        }
    }
}



