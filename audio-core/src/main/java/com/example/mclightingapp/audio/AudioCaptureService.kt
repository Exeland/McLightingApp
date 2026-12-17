package com.example.mclightingapp.audio

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.AudioEffect
import android.media.audiofx.AutomaticGainControl
import android.media.audiofx.NoiseSuppressor
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import com.example.mclightingapp.audiocore.R
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.LockSupport

class AudioCaptureService : Service() {
    companion object {
        const val STOP = "stop"
        const val DIAGNOSTICS = "music_lighting_diagnostics"
        const val LAST_END = "last_end"
        const val INTERRUPTED = "Interrupted"
        private val worker = ThreadPoolExecutor(1, 1, 0, TimeUnit.MILLISECONDS, ArrayBlockingQueue(1))
        @Volatile var monitorVisible = false
    }

    private val main = Handler(Looper.getMainLooper())
    private var active: Capture? = null
    private var lastStartId = 0

    override fun onBind(intent: Intent?) = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        lastStartId = startId
        val source = intent?.getIntExtra(AudioCaptureRequest.SOURCE, 0) ?: 0
        if (intent?.action == STOP || source !in 1..3) {
            stopCapture(intent?.takeIf { it.hasExtra(ModulationCaptureState.EXTRA) }
                ?.getLongExtra(ModulationCaptureState.EXTRA, 0))
            return START_NOT_STICKY
        }
        val requestedId = intent?.getLongExtra(ModulationCaptureState.EXTRA, 0) ?: 0
        if (requestedId == 0L && active?.modulationId?.let { it != 0L } == true)
            return START_NOT_STICKY
        if (requestedId != 0L) {
            val state = ModulationCaptureState.current.snapshot
            if (state.id != requestedId || state.phase != ModulationCaptureState.Phase.STARTING ||
                active != null) {
                if (active?.modulationId != requestedId) {
                    ModulationCaptureState.current.finish(requestedId,
                        if (state.phase == ModulationCaptureState.Phase.STOPPING) null else "Audio capture is already in use")
                }
                if (active == null) {
                    runCatching { foreground(source) }
                    stopSelfResult(startId)
                }
                return START_NOT_STICKY
            }
        }
        active?.let {
            it.cancel()
            if (worker.remove(it)) it.completeModulation()
        }
        val capture = Capture(source, intent!!)
        active = capture
        AudioStream.begin(source - 1)
        try {
            foreground(source)
            if (capture.modulationId != 0L) {
                Log.i("AudioModulationCapture", "capture=${capture.modulationId} foregroundStarted source=$source " +
                    "elapsedMs=${android.os.SystemClock.elapsedRealtime()}")
                saveEnd(INTERRUPTED)
            }
            worker.execute(capture)
        } catch (_: RuntimeException) {
            finish(capture, "Unable to start foreground service")
        }
        return START_NOT_STICKY
    }

    private fun foreground(source: Int) {
        val stopIntent = Intent(this, javaClass).setAction(STOP)
        active?.modulationId?.takeIf { it != 0L }?.let {
            stopIntent.putExtra(ModulationCaptureState.EXTRA, it)
            stopIntent.data = android.net.Uri.parse("mclighting://audio-capture/$it")
        }
        val stop = PendingIntent.getService(this, 0, stopIntent,
            PendingIntent.FLAG_IMMUTABLE)
        val builder = if (Build.VERSION.SDK_INT >= 26) {
            getSystemService(NotificationManager::class.java).createNotificationChannel(
                NotificationChannel("audio_capture", getString(R.string.audio_notification_channel), NotificationManager.IMPORTANCE_LOW)
            )
            Notification.Builder(this, "audio_capture")
        } else {
            Notification.Builder(this)
        }
        val notification = builder.setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentTitle(getString(if (active?.modulationId == 0L) R.string.audio_notification_monitor
                else R.string.audio_notification_music))
            .setOngoing(true)
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, getString(R.string.audio_notification_stop), stop).build()
        if (Build.VERSION.SDK_INT >= 29) {
            val type = when {
                source == 3 -> ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
                source == 2 && Build.VERSION.SDK_INT >= 30 -> ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
                else -> 0
            }
            startForeground(1, notification, type)
        } else {
            startForeground(1, notification)
        }
    }

    private fun stopCapture(requestedId: Long?) {
        val capture = active
        if (requestedId != null && capture?.modulationId != requestedId) {
            if (capture == null) {
                ModulationCaptureState.current.finish(requestedId)
                stopSelfResult(lastStartId)
            }
            return
        }
        if (capture == null) {
            stopSelfResult(lastStartId)
            return
        }
        capture.cancel()
        AudioStream.update(AudioStream.State.STOPPING)
    }

    private fun finish(capture: Capture, error: String?) {
        capture.completeModulation(error)
        if (active !== capture) return
        if (capture.modulationId != 0L) saveEnd(ModulationCaptureState.current.snapshot.reason)
        active = null
        if (error == null) AudioStream.update(AudioStream.State.STOPPED)
        else AudioStream.update(AudioStream.State.ERROR, error)
        stopSelfResult(lastStartId)
    }

    private fun saveEnd(reason: String?) {
        getSharedPreferences(DIAGNOSTICS, MODE_PRIVATE).edit().putString(LAST_END, reason).apply()
    }

    override fun onDestroy() {
        active?.let {
            if (it.modulationId != 0L) Log.i("AudioModulationCapture", "capture=${it.modulationId} serviceDestroyed")
            it.cancel()
            if (worker.remove(it)) it.completeModulation()
            AudioStream.update(AudioStream.State.STOPPED)
        }
        active = null
        super.onDestroy()
    }

    private inner class Capture(private val source: Int, private val intent: Intent) : Runnable {
        val modulationId = intent.getLongExtra(ModulationCaptureState.EXTRA, 0)
        private var cancelled = false
        private var stopReason: String? = null
        @Volatile private var pcmSink: AudioPcmSink? = null

        fun cancel() {
            terminate(null)
            pcmSink?.requestStop()
        }

        // A terminal transport callback may run inside the request's own cleanup.
        @Synchronized private fun terminate(reason: String?, watchdogAgeNs: Long = -1, watchdogLimitNs: Long = -1) {
            if (cancelled) return
            cancelled = true
            stopReason = reason
            pcmSink?.captureEnded(reason, watchdogAgeNs, watchdogLimitNs)
            if (modulationId != 0L) ModulationCaptureState.current.stopping(modulationId, reason)
        }

        fun completeModulation(error: String? = null) {
            if (modulationId != 0L) ModulationCaptureState.current.finish(modulationId, error)
        }

        @Synchronized private fun running() = !cancelled
        @Synchronized private fun publish(samples: ShortArray, position: Long, endNanos: Long) {
            if (running()) {
                pcmSink?.offerCaptured(samples, position, endNanos)
                AudioStream.publish(samples)
            }
        }
        @Synchronized private fun ready(detail: String) {
            if (running()) AudioStream.update(AudioStream.State.RUNNING, detail)
        }

        @SuppressLint("MissingPermission")
        override fun run() {
            var record: AudioRecord? = null
            var projection: MediaProjection? = null
            val effects = mutableListOf<AudioEffect>()
            val callback = object : MediaProjection.Callback() {
                override fun onStop() {
                    pcmSink?.projectionStopped()
                    terminate("MediaProjection permission revoked")
                    pcmSink?.requestStop()
                }
            }
            try {
                if (!running()) return
                var diagnostic = "Software generator"
                if (source != 1) {
                    val min = AudioRecord.getMinBufferSize(AudioStream.RATE,
                        AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
                    check(min > 0) { "48 kHz mono PCM16 unsupported" }
                    val bufferBytes = maxOf(min, 3840)
                    if (source == 3) {
                        check(Build.VERSION.SDK_INT >= 29) { "Playback capture requires Android 10" }
                        val data = checkNotNull(AudioCaptureRequest.projectionGrant(intent))
                        val manager = getSystemService(MediaProjectionManager::class.java)
                        val granted = checkNotNull(manager.getMediaProjection(android.app.Activity.RESULT_OK, data))
                        projection = granted
                        granted.registerCallback(callback, main)
                        val config = AudioPlaybackCaptureConfiguration.Builder(granted)
                            .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
                            .addMatchingUsage(AudioAttributes.USAGE_GAME)
                            .build()
                        record = AudioRecord.Builder().setAudioPlaybackCaptureConfig(config)
                            .setBufferSizeInBytes(bufferBytes)
                            .setAudioFormat(AudioFormat.Builder().setSampleRate(AudioStream.RATE)
                                .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
                                .setEncoding(AudioFormat.ENCODING_PCM_16BIT).build()).build()
                        diagnostic = "Playback: media and games"
                    } else {
                        val raw = Build.VERSION.SDK_INT >= 24 &&
                            getSystemService(android.media.AudioManager::class.java)
                                .getProperty(android.media.AudioManager.PROPERTY_SUPPORT_AUDIO_SOURCE_UNPROCESSED) == "true"
                        record = AudioRecord(
                            if (raw) MediaRecorder.AudioSource.UNPROCESSED else MediaRecorder.AudioSource.VOICE_RECOGNITION,
                            AudioStream.RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, bufferBytes
                        )
                        check(record.state == AudioRecord.STATE_INITIALIZED) { "Microphone initialization failed" }
                        val id = record.audioSessionId
                        diagnostic = (if (raw) "UNPROCESSED" else "VOICE_RECOGNITION") + "; " +
                            listOf(
                                effect("AGC", AutomaticGainControl.isAvailable(), effects) { AutomaticGainControl.create(id) },
                                effect("NS", NoiseSuppressor.isAvailable(), effects) { NoiseSuppressor.create(id) },
                                effect("AEC", AcousticEchoCanceler.isAvailable(), effects) { AcousticEchoCanceler.create(id) }
                            ).joinToString(", ")
                    }
                    check(record.state == AudioRecord.STATE_INITIALIZED && record.sampleRate == AudioStream.RATE &&
                        record.channelCount == 1 && record.audioFormat == AudioFormat.ENCODING_PCM_16BIT
                    ) { "Requested PCM format unsupported" }
                    if (!running()) return
                    record.startRecording()
                    check(record.recordingState == AudioRecord.RECORDSTATE_RECORDING) { "AudioRecord did not start" }
                }
                pcmSink = if (modulationId != 0L || application is AudioProcessingApplication) {
                    AudioProcessingFactory(application).createAudioPcmSink(intent) { reason -> terminate(reason) }
                } else (application as? AudioPcmSink.Factory)?.createAudioPcmSink()
                if (!running()) return
                ready(diagnostic)
                val samples = ShortArray(AudioStream.SAMPLES)
                var block = 0L
                var deadline = System.nanoTime()
                var filled = 0
                var position = 0L
                val timestamp = if (Build.VERSION.SDK_INT >= 24 && pcmSink?.usesCaptureClock == true)
                    android.media.AudioTimestamp() else null
                var lastRead = deadline
                var lastBlock = deadline
                val pcmLimit = if (intent.getBooleanExtra(AudioCaptureRequest.LOCAL, false)) 250_000_000L else 300_000_000L
                while (running() && (pcmSink != null || !monitorVisible || !AudioStream.clientExpired())) {
                    val blockAge = if (modulationId != 0L) System.nanoTime() - lastBlock else 0
                    if (modulationId != 0L && blockAge >= pcmLimit) {
                        terminate("PCM timeout", blockAge, pcmLimit)
                        pcmSink?.requestStop()
                        break
                    }
                    if (record == null) {
                        lastBlock = System.nanoTime()
                        AudioStream.tone(samples, block++, intent.getIntExtra(AudioCaptureRequest.SIGNAL, 0))
                        publish(samples, position, android.os.SystemClock.elapsedRealtimeNanos())
                        position += samples.size
                        deadline = maxOf(deadline + 20_000_000L, System.nanoTime())
                        LockSupport.parkNanos(deadline - System.nanoTime())
                        continue
                    }
                    pcmSink?.captureReadStarted()
                    val read = if (Build.VERSION.SDK_INT >= 23) {
                        record.read(samples, filled, samples.size - filled, AudioRecord.READ_NON_BLOCKING)
                    } else {
                        record.read(samples, filled, samples.size - filled)
                    }
                    pcmSink?.captureReadFinished(read)
                    check(read >= 0) { "AudioRecord read failed ($read)" }
                    if (read == 0) {
                        check(System.nanoTime() - lastRead < 3_000_000_000L) { "AudioRecord stalled" }
                        LockSupport.parkNanos(2_000_000L)
                        continue
                    }
                    lastRead = System.nanoTime()
                    filled += read
                    if (filled == samples.size) {
                        lastBlock = lastRead
                        val ready = android.os.SystemClock.elapsedRealtimeNanos()
                        val end = if (Build.VERSION.SDK_INT >= 24 && timestamp != null &&
                            record.getTimestamp(timestamp, android.media.AudioTimestamp.TIMEBASE_BOOTTIME) == AudioRecord.SUCCESS
                        ) {
                            val delta = position + samples.size - timestamp.framePosition
                            (timestamp.nanoTime + delta * 1_000_000_000L / AudioStream.RATE)
                                .takeIf { it in (ready - 250_000_000L)..ready } ?: ready
                        } else ready
                        publish(samples, position, end)
                        position += samples.size
                        filled = 0
                    }
                }
            } catch (failure: RuntimeException) {
                if (running()) terminate(if (modulationId != 0L) "Audio capture failed"
                    else failure.message?.replace(Regex("[^ -~]"), "?")?.take(160) ?: "Capture failed")
            } finally {
                val error = synchronized(this) { stopReason }
                pcmSink?.requestStop()
                val recordReleased = record?.let {
                    runCatching { it.stop() }
                    effects.forEach { effect -> runCatching { effect.release() } }
                    runCatching { it.release() }.isSuccess
                }
                val projectionStopped = projection?.let {
                    runCatching { it.unregisterCallback(callback) }
                    runCatching { it.stop() }.isSuccess
                }
                if (modulationId != 0L) {
                    Log.i("AudioModulationCapture", "capture=$modulationId recordReleased=$recordReleased " +
                        "projectionStopped=$projectionStopped end=${error ?: "stopped"}")
                }
                runCatching { pcmSink?.close() }
                main.post { finish(this, error) }
            }
        }

        private fun effect(label: String, available: Boolean, effects: MutableList<AudioEffect>,
            create: () -> AudioEffect?): String {
            if (!available) return "$label unavailable"
            return runCatching {
                val effect = create() ?: return "$label unknown"
                effects.add(effect)
                effect.setEnabled(false)
                if (effect.enabled) "$label on" else "$label off"
            }.getOrDefault("$label unknown")
        }
    }
}
