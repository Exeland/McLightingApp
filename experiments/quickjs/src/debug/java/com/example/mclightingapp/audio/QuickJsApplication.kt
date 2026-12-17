package com.example.mclightingapp.audio

import android.app.Application
import android.content.Intent
import com.example.mclightingapp.realtime.*
import android.os.SystemClock
import android.util.Log
import com.dokar.quickjs.QuickJs
import com.dokar.quickjs.binding.function
import java.nio.ByteBuffer
import java.nio.ByteOrder
import android.os.PowerManager
import android.app.ActivityManager
import java.util.UUID
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.*

internal class QuickJsApplication : Application(), AudioPcmSink.Factory {
    override fun createAudioPcmSink() = createAudioPcmSink(Intent())

    fun createAudioPcmSink(intent: Intent, onStop: (String?) -> Unit = {}): AudioPcmSink {
        val modulation = intent.getBooleanExtra("modulate", false)
        val captureId = intent.getLongExtra(ModulationCaptureState.EXTRA, 0)
        val onActive = { ModulationCaptureState.current.running(captureId) }
        val direct = modulation && intent.getBooleanExtra("directUdp", false)
        val udp = modulation && intent.getBooleanExtra("udpModulation", false)
        val rate = intent.getIntExtra("rate", 25)
        val local = modulation && !udp && intent.getBooleanExtra("localModulation", false)
        val expected = if (modulation) checkNotNull(intent.getStringExtra("realtimeDeviceId")) to
            checkNotNull(intent.getStringExtra("realtimeAddress")) else null
        val captureOnly = intent.getBooleanExtra(CAPTURE_ONLY_EXTRA, java.io.File(filesDir, "audio-capture-only").isFile)
        val probe = StallProbe(this, !modulation && captureOnly)
        val password = intent.getStringExtra("password")
        intent.removeExtra("password")
        return try {
            if (probe.captureOnly) probe else QuickJsSession(this, probe,
                if (modulation && !local && !udp && !direct) AudioRealtimeRun(this, rate,
                    password, checkNotNull(expected), onActive, onStop) else null,
                if (local) LocalModulationRun(this, password,
                    checkNotNull(expected), onActive, onStop) else null, onStop.takeIf { modulation },
                if (direct) {
                    val ids = checkNotNull(intent.getStringArrayExtra("directIds"))
                    val hosts = checkNotNull(intent.getStringArrayExtra("directHosts"))
                    DirectUdpRun(this, rate, checkNotNull(intent.getStringExtra("directSettings")),
                        password, ids.zip(hosts), onActive, onStop, probe)
                } else if (udp) UdpModulationRun(this, rate, checkNotNull(intent.getStringExtra("udpSettings")),
                    password, checkNotNull(expected), onActive, onStop)
                else null)
        } catch (failure: RuntimeException) {
            probe.close()
            throw failure
        }
    }
}

internal class QuickJsSession(
    app: Application, private val probe: StallProbe, private val modulation: AudioRealtimeRun?,
    private val local: LocalModulationRun? = null, private val onFailure: ((String) -> Unit)? = null,
    private val udp: PcmUdpRun? = null
) : AudioPcmSink {
    private data class Frame(val sequence: Long, val readyNanos: Long, val position: Long, val endNanos: Long, val pcm: ByteArray)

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
                QuickJs.create(dispatcher).use { runtime ->
                    runtime.memoryLimit = 8L * 1024 * 1024
                    runtime.evaluationTimeoutMillis = 200
                    fun asset(name: String) = app.assets.open("quickjs/$name").bufferedReader().use { it.readText() }
                    if (local == null && udp == null) {
                        runtime.addModule("audio_protocol.mjs", asset("audio_protocol.mjs"))
                        runtime.addModule("audio_analyzer.mjs", asset("audio_analyzer.mjs"))
                        runtime.evaluate<Unit>(asset("pcm-bridge.mjs"), asModule = true)
                    }
                    lateinit var frame: Frame
                    runtime.function("nextPcm") { _: Array<Any?> -> frame.pcm }
                    runtime.function("nextFrame") { _: Array<Any?> ->
                        listOf(session, frame.sequence.toDouble(), frame.readyNanos / 1e6,
                            frame.position.toDouble(), frame.endNanos / 1e6)
                    }
                    if (local != null) {
                        local.load(runtime, ::asset)
                        coroutineScope {
                            LocalModulationStatus.text = "Waiting for PCM"
                            LocalModulationStatus.metrics = ""
                            while (!closed && !local.fresh()) delay(10)
                            if (closed) {
                                LocalModulationStatus.text = "MODULATION v1 stopped"
                                return@coroutineScope
                            }
                            var active = false
                            val transport = launch { local.run(runtime) { queue.clear(); active = true } }
                            var options: String? = null
                            var nextLog = 0L
                            try {
                                while (!closed && transport.isActive) {
                                    val settings = ModulationSettings.localJson.get()
                                    if (settings != options) {
                                        runtime.evaluate<Unit>("localConfigure($settings)")
                                        options = settings
                                    }
                                    val block = if (active) queue.poll() else null
                                    if (block != null) {
                                        frame = block
                                        runtime.evaluate<Unit>("localPcm()")
                                    }
                                    val now = SystemClock.elapsedRealtime()
                                    if (now >= nextLog) {
                                        nextLog = now + 1000
                                        local.metrics(runtime)
                                    }
                                    delay(if (block == null) 5 else 1)
                                }
                            } catch (error: Exception) {
                                if (error !is CancellationException) onFailure?.invoke("QuickJS audio processing failed")
                                throw error
                            } finally {
                                withContext(NonCancellable) { transport.cancelAndJoin() }
                                runtime.evaluate<Unit>("localStop()")
                                local.metrics(runtime)
                            }
                        }
                        return@use
                    }
                    if (udp != null) {
                        udp.load(runtime, ::asset)
                        coroutineScope {
                            LocalModulationStatus.text = "Waiting for PCM and UDP session"
                            var active = false
                            val transport = launch { udp.run(runtime) { queue.clear(); active = true } }
                            var nextStats = 0L
                            try {
                                while (!closed && transport.isActive) {
                                    val block = if (active) queue.poll() else null
                                    if (block != null) {
                                        frame = block
                                        probe.timeline.dequeued(queue.size)
                                        probe.timeline.mark(PcmStage.EvalStart)
                                        val traceCookie = block.sequence.toInt()
                                        if (android.os.Build.VERSION.SDK_INT >= 29)
                                            android.os.Trace.beginAsyncSection("Direct.udpPcm", traceCookie)
                                        try {
                                            runtime.evaluate<Unit>("udpPcm()")
                                            probe.timeline.mark(PcmStage.EvalEnd)
                                        } catch (error: Exception) {
                                            if (error !is CancellationException && !closed)
                                                probe.finish("QuickJS PCM evaluation failed")
                                            throw error
                                        } finally {
                                            if (android.os.Build.VERSION.SDK_INT >= 29)
                                                android.os.Trace.endAsyncSection("Direct.udpPcm", traceCookie)
                                        }
                                    }
                                    val now = SystemClock.elapsedRealtime()
                                    if (active && now >= nextStats) {
                                        nextStats = now + 1000
                                        udp.metrics(runtime)
                                    }
                                    delay(if (block == null) 5 else 1)
                                }
                            } finally {
                                udp.close()
                                withContext(NonCancellable) {
                                    transport.cancelAndJoin()
                                    runtime.evaluate<Unit>("udpStop()")
                                    udp.metrics(runtime)
                                }
                            }
                        }
                        return@use
                    }
                    if (modulation != null) runtime.loadRealtimePcm(::asset, modulation.sink, modulation::withdraw) {
                        SystemClock.elapsedRealtimeNanos() / 1e6
                    }
                    val process = runtime.compile("processPcm()")
                    var configured: String? = null
                    var nextLog = 0L
                    var consumed = 0L
                    var completed = 0L
                    var published = 0L
                    probe.event("runtime-created")
                    while (!closed) {
                        frame = queue.poll(100, TimeUnit.MILLISECONDS) ?: continue
                        val start = SystemClock.elapsedRealtimeNanos()
                        consumed++
                        if (probe.shouldSampleConsumer(start)) {
                            probe.event("eval-start", "seq=${frame.sequence} consumed=$consumed queue=${queue.size}")
                        }
                        if (modulation != null) {
                            val options = ModulationSettings.json.get()
                            if (configured != options) {
                                runtime.evaluate<Unit>("configureRealtimePcm(${com.google.gson.Gson().toJson(options)})")
                                configured = options
                            }
                        }
                        val metrics = runtime.evaluate<List<Any?>?>(process)
                        completed++
                        probe.consumerComplete(frame.sequence, completed, metrics?.get(0), dropped.get(), queue.size)
                        if (metrics == null) continue
                        val end = SystemClock.elapsedRealtimeNanos()
                        if (end >= nextLog) {
                            nextLog = end + 1_000_000_000L
                            published++
                            probe.event("metrics", "seq=${frame.sequence} windows=${metrics[0]} published=$published")
                            Log.i("Audio001E", "session=$session seq=${frame.sequence} windows=${metrics[0]} " +
                                "rms=${metrics[1]} peak=${metrics[2]} dominant=${metrics[3]} " +
                                "dropped=${dropped.get()} queue=${queue.size} " +
                                "evaluationNs=${end - start} readyToMetricsNs=${end - frame.readyNanos}")
                        }
                    }
                }
            }
        } catch (error: Exception) {
            failure = IllegalStateException("QuickJS audio processing failed", error)
            if (!closed) probe.finish("QuickJS audio processing failed")
            onFailure?.invoke("QuickJS audio processing failed")
            Log.e("Audio001E", "Runtime failed: ${error.javaClass.simpleName}")
        } finally {
            udp?.close()
            modulation?.close()
            probe.event("runtime-exit")
            dispatcher.close()
        }
    }, "quickjs-audio-session").apply { start() }

    override fun captureReadStarted() = probe.captureReadStarted()
    override fun captureReadFinished(result: Int) = probe.captureReadFinished(result)
    override fun projectionStopped() = probe.projectionStopped()
    override fun captureEnded(reason: String?, watchdogAgeNs: Long, watchdogLimitNs: Long) =
        probe.captureEnded(reason, watchdogAgeNs, watchdogLimitNs)

    override val usesCaptureClock get() = local != null || udp != null

    override fun offer(samples: ShortArray) = offerCaptured(samples, position, SystemClock.elapsedRealtimeNanos())

    override fun offerCaptured(samples: ShortArray, position: Long, endNanos: Long) {
        if (samples.isEmpty()) return
        probe.offer(samples)
        failure?.let { throw it }
        val ready = SystemClock.elapsedRealtimeNanos()
        val bytes = ByteBuffer.allocate(samples.size * 2).order(ByteOrder.LITTLE_ENDIAN)
        bytes.asShortBuffer().put(samples)
        val frame = Frame(sequence++, ready, position, endNanos, bytes.array())
        this.position = position + samples.size
        local?.received(ready)
        udp?.received(SystemClock.elapsedRealtime())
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
