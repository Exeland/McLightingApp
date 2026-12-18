package com.example.mclightingapp.audio

import android.app.Application
import android.content.Intent
import com.example.mclightingapp.realtime.*
import android.os.SystemClock
import android.util.Log
import android.os.PowerManager
import android.app.ActivityManager
import java.util.UUID
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.*

class AudioProcessingApplication : Application(), AudioPcmSink.Factory {
    override fun createAudioPcmSink() = AudioProcessingFactory(this).createAudioPcmSink(Intent())
}

internal class AudioProcessingFactory(private val app: Application) {

    fun createAudioPcmSink(intent: Intent, onStop: (String?) -> Unit = {}): AudioPcmSink {
        val modulation = intent.getBooleanExtra(AudioCaptureRequest.MODULATE, false)
        val captureId = intent.getLongExtra(ModulationCaptureState.EXTRA, 0)
        val onActive = { ModulationCaptureState.current.running(captureId) }
        val direct = modulation && intent.getBooleanExtra(AudioCaptureRequest.DIRECT, false)
        val udp = modulation && intent.getBooleanExtra(AudioCaptureRequest.UDP, false)
        val rate = intent.getIntExtra(AudioCaptureRequest.RATE, 25)
        val local = modulation && !udp && intent.getBooleanExtra(AudioCaptureRequest.LOCAL, false)
        val independentBroadcast = direct &&
            intent.getBooleanExtra(AudioCaptureRequest.DIRECT_BROADCAST, false)
        val expected = if (modulation && !independentBroadcast) checkNotNull(intent.getStringExtra(AudioCaptureRequest.DEVICE_ID)) to
            checkNotNull(intent.getStringExtra(AudioCaptureRequest.ADDRESS)) else null
        val captureOnly = intent.getBooleanExtra(CAPTURE_ONLY_EXTRA, java.io.File(app.filesDir, "audio-capture-only").isFile)
        val probe = StallProbe(app, !modulation && captureOnly)
        val password = intent.getStringExtra(AudioCaptureRequest.PASSWORD)
        intent.removeExtra(AudioCaptureRequest.PASSWORD)
        return try {
            if (probe.captureOnly) probe else AudioProcessingSession(probe,
                if (modulation && !local && !udp && !direct) AudioRealtimeRun(app, rate,
                    password, checkNotNull(expected), onActive, onStop) else null,
                if (local) LocalModulationRun(app, password,
                    checkNotNull(expected), onActive, onStop) else null, onStop.takeIf { modulation },
                if (udp && !direct) UdpModulationRun(app, rate, checkNotNull(intent.getStringExtra(AudioCaptureRequest.UDP_SETTINGS)),
                    password, checkNotNull(expected), onActive, onStop)
                else null,
                if (direct) {
                    val ids = checkNotNull(intent.getStringArrayExtra(AudioCaptureRequest.DIRECT_IDS))
                    val hosts = checkNotNull(intent.getStringArrayExtra(AudioCaptureRequest.DIRECT_HOSTS))
                    DirectUdpRun(app, rate, checkNotNull(intent.getStringExtra(AudioCaptureRequest.DIRECT_SETTINGS)),
                        ids.zip(hosts), onActive, onStop, probe,
                        intent.getBooleanExtra(AudioCaptureRequest.SAVED_TARGETS, false),
                        intent.getBooleanExtra(AudioCaptureRequest.DIRECT_BROADCAST, false))
                }
                else null)
        } catch (failure: RuntimeException) {
            probe.close()
            throw failure
        }
    }
}

internal class AudioProcessingSession(
    private val probe: StallProbe, private val modulation: AudioRealtimeRun?,
    private val local: LocalModulationRun? = null, private val onFailure: ((String) -> Unit)? = null,
    private val udp: UdpModulationRun? = null,
    private val direct: DirectUdpRun? = null
) : AudioPcmSink {
    private data class Frame(val sequence: Long, val readyNanos: Long, val position: Long, val endNanos: Long,
        val pcm: ShortArray)

    private val session = probe.session
    private val queue = ArrayBlockingQueue<Frame>(4)
    private val dropped = AtomicLong()
    private var sequence = 0L
    private var position = 0L
    @Volatile private var closed = false
    @Volatile private var failure: RuntimeException? = null

    private val dispatcher = Executors.newSingleThreadExecutor().asCoroutineDispatcher()
    private val thread = Thread({
        try {
            runBlocking(dispatcher) {
                if (direct != null) {
                    runDirect(direct)
                    return@runBlocking
                }
                if (local == null && udp == null) {
                    runAnalyzer()
                    return@runBlocking
                }
                runLocalGenerators()
            }
        } catch (error: Exception) {
            val reason = if (direct == null) "Audio processing failed" else "Direct UDP runtime failed"
            failure = IllegalStateException(reason, error)
            if (!closed) probe.finish(reason)
            onFailure?.invoke(reason)
            Log.e("Audio001E", "Runtime failed: ${error.javaClass.simpleName}")
        } finally {
            udp?.close()
            modulation?.close()
            probe.event("runtime-exit")
            dispatcher.close()
        }
    }, "audio-processing-session").apply { start() }

    override fun captureReadStarted() = probe.captureReadStarted()
    override fun captureReadFinished(result: Int) = probe.captureReadFinished(result)
    override fun projectionStopped() = probe.projectionStopped()
    override fun captureEnded(reason: String?, watchdogAgeNs: Long, watchdogLimitNs: Long) =
        probe.captureEnded(reason, watchdogAgeNs, watchdogLimitNs)

    private suspend fun runLocalGenerators() = coroutineScope {
        val state = udp?.state ?: LocalGeneratorState()
        val processor = LocalGeneratorPcm(state)
        LocalModulationStatus.text = if (local != null) "Waiting for PCM" else "Waiting for PCM and UDP session"
        LocalModulationStatus.metrics = ""
        if (local != null) while (!closed && !local.fresh()) delay(10)
        if (closed) return@coroutineScope
        var active = false
        val started = { queue.clear(); active = true }
        val worker = launch {
            if (local != null) local.run(state, started) else checkNotNull(udp).run(started)
        }
        var configured: String? = null
        var nextLog = 0L
        fun report() {
            if (udp != null) {
                LocalModulationStatus.metrics = processor.summary() + "\n" + udp.summary()
                return
            }
            LocalModulationStatus.metrics = processor.summary() + state.stats.mapIndexed { i, tally ->
                val channel = if (i == 0) "speed" else "brightness"
                val pending = (tally.formed - tally.sent - tally.expired - tally.displaced - tally.cancelled)
                    .coerceAtLeast(0)
                "$channel: ${tally.formed} formed, ${tally.sent} sent, ${tally.confirmed} confirmed, " +
                    "${tally.expired} expired, ${tally.displaced} replaced, ${tally.cancelled} cleared, " +
                    "${tally.unknown} unknown, ${tally.rejected} rejected, ${tally.lost} session lost, $pending pending"
            }.joinToString("\n", prefix = "\n")
        }
        try {
            while (!closed && worker.isActive) {
                if (local != null) {
                    val options = ModulationSettings.localJson.get()
                    if (options != configured) {
                        state.configure(com.google.gson.JsonParser().parse(options).asJsonObject)
                        configured = options
                    }
                }
                val block = if (active) queue.poll() else null
                if (block != null) {
                    probe.timeline.dequeued(queue.size)
                    probe.timeline.mark(PcmStage.EvalStart)
                    processor.accept(block.pcm, session, block.sequence, block.position, block.readyNanos / 1e6,
                        block.endNanos / 1e6, SystemClock.elapsedRealtimeNanos() / 1e6)
                    probe.timeline.mark(PcmStage.EvalEnd)
                }
                val now = SystemClock.elapsedRealtime()
                if (now >= nextLog) {
                    report()
                    nextLog = now + 1000
                }
                delay(if (block == null) 5 else 1)
            }
        } finally {
            udp?.close()
            withContext(NonCancellable) { worker.cancelAndJoin() }
            state.stop()
            report()
        }
    }

    private fun runAnalyzer() {
        var windows = 0L
        var completed = 0L
        var nextLog = 0L
        var configured: String? = null
        val processor = DirectPcmProcessor(com.google.gson.JsonObject(), null,
            clear = { modulation?.withdraw() }, publish = {}, http = modulation?.sink,
            metrics = { spectrum ->
                windows++
                val now = SystemClock.elapsedRealtimeNanos()
                if (now >= nextLog) {
                    nextLog = now + 1_000_000_000L
                    val dominant = spectrum.dominantBin.takeIf { it != 0 }?.times(PcmSpectrum.BIN_HZ)
                    Log.i("Audio001E", "session=$session windows=$windows rms=${spectrum.rmsDb} " +
                        "peak=${spectrum.peakDb} dominant=$dominant dropped=${dropped.get()} queue=${queue.size}")
                }
            })
        probe.event("runtime-created")
        while (!closed) {
            val block = queue.poll(100, TimeUnit.MILLISECONDS) ?: continue
            if (modulation != null) {
                val options = ModulationSettings.json.get()
                if (configured != options) {
                    processor.configure(com.google.gson.JsonParser().parse(options).asJsonObject)
                    configured = options
                }
            }
            val previousWindows = windows
            processor.accept(block.pcm, session, block.sequence, block.readyNanos / 1e6) {
                SystemClock.elapsedRealtimeNanos() / 1e6
            }
            probe.consumerComplete(block.sequence, ++completed, windows.takeIf { it != previousWindows },
                dropped.get(), queue.size)
        }
    }

    private suspend fun runDirect(transport: DirectUdpRun) = coroutineScope {
        var processor: DirectPcmProcessor? = null
        val worker = launch {
            transport.run {
                queue.clear()
                processor = it
            }
        }
        var nextStats = 0L
        try {
            while (!closed && worker.isActive) {
                val dsp = processor
                val block = if (dsp == null) null else queue.poll()
                if (block != null && dsp != null) {
                    probe.timeline.dequeued(queue.size)
                    probe.timeline.mark(PcmStage.EvalStart)
                    dsp.accept(block.pcm, session, block.sequence, block.readyNanos / 1e6) {
                        SystemClock.elapsedRealtimeNanos() / 1e6
                    }
                    probe.timeline.mark(PcmStage.EvalEnd)
                }
                val now = SystemClock.elapsedRealtime()
                if (dsp != null && now >= nextStats) {
                    nextStats = now + 1000
                    transport.metrics()
                }
                delay(if (block == null) 5 else 1)
            }
        } finally {
            transport.close()
            withContext(NonCancellable) { worker.cancelAndJoin() }
        }
    }

    override val usesCaptureClock get() = local != null || udp != null || direct != null

    override fun offer(samples: ShortArray) = offerCaptured(samples, position, SystemClock.elapsedRealtimeNanos())

    override fun offerCaptured(samples: ShortArray, position: Long, endNanos: Long) {
        if (samples.isEmpty()) return
        probe.offer(samples)
        failure?.let { throw it }
        val ready = SystemClock.elapsedRealtimeNanos()
        val frame = Frame(sequence++, ready, position, endNanos, samples.copyOf())
        this.position = position + samples.size
        local?.received(ready)
        udp?.received(SystemClock.elapsedRealtime())
        direct?.received(SystemClock.elapsedRealtime())
        var enqueued = queue.offer(frame)
        if (!enqueued) {
            if (queue.poll() != null) dropped.incrementAndGet()
            enqueued = queue.offer(frame)
            if (!enqueued) dropped.incrementAndGet()
        }
        probe.timeline.queueUpdate(enqueued, queue.size, dropped.get())
    }

    override fun requestStop() {
        closed = true
        queue.clear()
        modulation?.close()
        udp?.close()
        direct?.close()
    }

    override fun close() {
        requestStop()
        thread.join()
        modulation?.let { runBlocking { it.awaitStop() } }
        probe.close()
    }
}


internal class StallProbe(app: Application, val captureOnly: Boolean) : AudioPcmSink {
    val session: String = UUID.randomUUID().toString()
    private val snapshot = android.util.AtomicFile(java.io.File(app.filesDir, "audio-stall-last.json"))
    val timeline = PcmTimeline(SystemClock::elapsedRealtimeNanos, SystemClock::uptimeMillis)
    private val power = app.getSystemService(PowerManager::class.java)
    private var produced = 0L
    private var samplesSeen = 0L
    private var lastProducer = 0L
    private var lastProducerUp = 0L
    private var lastConsumer = 0L
    private var lastWindow: Any? = null
    private var sampling = false

    init {
        event("session-start")
    }

    override fun offer(samples: ShortArray) {
        timeline.pcm()
        produced++
        samplesSeen += samples.size
        val now = SystemClock.elapsedRealtimeNanos()
        val uptime = SystemClock.uptimeMillis()
        if (now - lastProducer >= 1_000_000_000L) {
            val info = ActivityManager.RunningAppProcessInfo()
            ActivityManager.getMyMemoryState(info)
            event("producer", "offered=$produced samples=$samplesSeen " +
                "elapsedIntervalNs=${now - lastProducer} uptimeIntervalMs=${uptime - lastProducerUp} " +
                "interactive=${power.isInteractive} powerSave=${power.isPowerSaveMode} " +
                "idle=${power.isDeviceIdleMode} importance=${info.importance}")
            lastProducer = now
            lastProducerUp = uptime
        }
    }

    override fun captureReadStarted() = timeline.mark(PcmStage.ReadStart)
    override fun captureReadFinished(result: Int) = timeline.readFinished(result)
    override fun projectionStopped() {
        timeline.mark(PcmStage.ProjectionStop)
        event("media-projection-stop")
    }

    override fun captureEnded(reason: String?, watchdogAgeNs: Long, watchdogLimitNs: Long) {
        finish(reason, if (watchdogLimitNs >= 0) "capture-full-block/nanoTime" else null,
            watchdogAgeNs, watchdogLimitNs)
    }

    fun finish(reason: String?, watchdog: String? = null, ageNs: Long = -1, limitNs: Long = -1) {
        val failure = timeline.finish(reason, watchdog, ageNs, limitNs) ?: return
        val data = org.json.JSONObject(failure + mapOf("session" to session)).toString()
        event("failure", data)
        snapshotWriter.execute {
            var stream: java.io.FileOutputStream? = null
            try {
                stream = snapshot.startWrite()
                stream.write(data.toByteArray(Charsets.UTF_8))
                snapshot.finishWrite(stream)
            } catch (error: java.io.IOException) {
                stream?.let(snapshot::failWrite)
                Log.w("AudioStallProbe", "Unable to save failure: ${error.javaClass.simpleName}")
            }
        }
    }

    private companion object {
        val snapshotWriter = Executors.newSingleThreadExecutor()
    }

    fun shouldSampleConsumer(now: Long): Boolean {
        sampling = now - lastConsumer >= 1_000_000_000L
        if (sampling) lastConsumer = now
        return sampling
    }

    fun consumerComplete(sequence: Long, completed: Long, windows: Any?, dropped: Long, queue: Int) {
        if (windows != null) lastWindow = windows
        if (sampling) {
            event("eval-end", "seq=$sequence completed=$completed windows=$lastWindow dropped=$dropped queue=$queue")
        }
    }

    fun event(name: String, detail: String = "") {
        Log.i("AudioStallProbe", "event=$name session=$session mode=${if (captureOnly) "capture" else "quickjs"} " +
            "elapsedNs=${SystemClock.elapsedRealtimeNanos()} uptimeMs=${SystemClock.uptimeMillis()} " +
            "tid=${android.os.Process.myTid()} $detail")
    }

    override fun close() {
        event("session-end", "offered=$produced samples=$samplesSeen")
    }
}
