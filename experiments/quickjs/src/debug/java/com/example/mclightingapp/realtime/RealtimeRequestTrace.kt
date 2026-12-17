package com.example.mclightingapp.realtime

import okhttp3.Call
import okhttp3.EventListener
import okhttp3.Response
import java.io.IOException
import java.net.SocketTimeoutException
import java.util.concurrent.TimeUnit

/** Records only operation names and timings. Request URLs, headers and bodies never enter diagnostics. */
internal class RealtimeRequestTrace(
    private val operation: Operation,
    private val onFailure: ((Summary) -> Unit)? = null,
    private val nanos: () -> Long = System::nanoTime
) : EventListener() {
    enum class Operation { AUTHORIZATION, CAPABILITIES, INITIAL_STATE, OPEN, UPDATE, CLOSE }
    enum class Phase { CONNECTION, SENDING, WAITING_RESPONSE, READING_RESPONSE, COMPLETE }
    enum class Outcome { COMPLETED, TIMEOUT, CANCELLED, IO_FAILURE }

    data class Summary(
        val operation: Operation, val phase: Phase, val outcome: Outcome,
        val connectionMs: Long?, val sendingMs: Long?, val waitingResponseMs: Long?,
        val readingResponseMs: Long?, val cancelled: Boolean
    )

    private var phase = Phase.CONNECTION
    private var since = nanos()
    private val elapsed = LongArray(Phase.entries.size) { -1 }

    @Synchronized private fun advance(next: Phase) {
        if (next.ordinal <= phase.ordinal) return
        val now = nanos()
        elapsed[phase.ordinal] = now - since
        phase = next
        since = now
    }

    override fun requestHeadersStart(call: Call) = advance(Phase.SENDING)
    // OkHttp calls this after finishRequest() and immediately before blocking on the headers.
    override fun responseHeadersStart(call: Call) = advance(Phase.WAITING_RESPONSE)
    override fun responseHeadersEnd(call: Call, response: Response) = advance(Phase.READING_RESPONSE)
    override fun callEnd(call: Call) = advance(Phase.COMPLETE)

    override fun callFailed(call: Call, ioe: IOException) {
        val outcome = when {
            call.isCanceled() -> Outcome.CANCELLED
            ioe is SocketTimeoutException -> Outcome.TIMEOUT
            else -> Outcome.IO_FAILURE
        }
        onFailure?.invoke(summary(outcome, call.isCanceled()))
    }

    @Synchronized fun summary(outcome: Outcome, cancelled: Boolean = false): Summary {
        val now = nanos()
        fun millis(stage: Phase): Long? {
            val value = if (stage == phase) now - since else elapsed[stage.ordinal]
            return value.takeIf { it >= 0 }?.let(TimeUnit.NANOSECONDS::toMillis)
        }
        return Summary(operation, phase, outcome, millis(Phase.CONNECTION), millis(Phase.SENDING),
            millis(Phase.WAITING_RESPONSE), millis(Phase.READING_RESPONSE), cancelled)
    }
}
