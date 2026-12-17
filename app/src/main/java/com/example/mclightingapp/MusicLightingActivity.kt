package com.example.mclightingapp

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionManager
import android.net.ConnectivityManager
import android.os.Build
import android.os.Bundle
import android.text.InputType
import android.view.View
import android.widget.ArrayAdapter
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.Spinner
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.os.ConfigurationCompat
import com.example.mclightingapp.audio.AudioCaptureRequest
import com.example.mclightingapp.audio.AudioCaptureService
import com.example.mclightingapp.audio.ModulationCaptureState
import com.example.mclightingapp.realtime.LocalModulationStatus
import com.example.mclightingapp.realtime.LocalModulationStatus.ControllerPhase
import com.google.android.material.button.MaterialButton
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.*
import org.json.JSONObject
import java.text.NumberFormat
import java.util.Locale
import kotlin.math.roundToInt

class MusicLightingActivity : AppCompatActivity() {
    private val preferences by lazy { getSharedPreferences("music_lighting", MODE_PRIVATE) }
    private val store by lazy { DeviceStore(this) }
    private val state get() = ModulationCaptureState.current
    private var pending: Intent? = null
    private var observer: Job? = null
    private lateinit var selection: MaterialButton
    private lateinit var start: MaterialButton
    private lateinit var stop: MaterialButton
    private lateinit var status: TextView
    private lateinit var controllerStatus: TextView
    private var selected = emptySet<String>()
    private var broadcast = false

    private val microphone = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) requestSource() else showStartError(R.string.music_permission_denied)
    }

    private val projection = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        if (pending?.let { AudioCaptureRequest.withProjection(it, result.resultCode, result.data) } != null) {
            startCapture()
        } else showStartError(R.string.music_permission_denied)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        @Suppress("DEPRECATION")
        val starting = savedInstanceState?.getParcelable<Intent>("pending")
        pending = starting
        selected = preferences.getStringSet("devices", emptySet()).orEmpty()
        broadcast = preferences.getBoolean("broadcast", false)
        val padding = resources.getDimensionPixelSize(R.dimen.screen_padding)
        val column = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(padding, padding, padding, padding)
        }
        setContentView(ScrollView(this).apply { addView(column) })
        fun label(text: Int) = TextView(this).apply { setText(text); column.addView(this) }
        fun button(text: Int, action: () -> Unit) = MaterialButton(this).apply {
            setText(text)
            setOnClickListener { action() }
            column.addView(this)
        }
        fun spinner(text: Int, items: List<String>, initial: Int): Spinner {
            label(text)
            return Spinner(this).apply {
                adapter = ArrayAdapter(this@MusicLightingActivity, android.R.layout.simple_spinner_dropdown_item, items)
                setSelection(initial.coerceIn(items.indices))
                column.addView(this)
            }
        }

        button(R.string.back) { finish() }
        label(R.string.music_title).apply { textSize = 24f }
        selection = button(R.string.music_devices) { chooseDevices() }
        val sources = listOf(getString(R.string.music_microphone)) +
            if (Build.VERSION.SDK_INT >= 29) listOf(getString(R.string.music_playback)) else emptyList()
        val source = spinner(R.string.music_source, sources, preferences.getInt("source", 0))
        val rates = listOf(10, 25, 50)
        val rate = spinner(R.string.music_rate, rates.map { getString(R.string.music_hertz, it) },
            preferences.getInt("rate", 1))
        val channels = listOf(R.string.music_speed, R.string.music_brightness, R.string.music_rgb).mapIndexed { index, text ->
            CheckBox(this).apply {
                setText(text)
                isChecked = preferences.getInt("mask", 7) and (1 shl index) != 0
                column.addView(this)
            }
        }

        val fields = linkedMapOf<String, EditText>()
        fun settings(container: LinearLayout, items: List<Setting>) {
            items.forEach { option ->
                container.addView(TextView(this).apply { setText(option.label) })
                fields[option.key] = EditText(this).apply {
                    isSingleLine = true
                    inputType = InputType.TYPE_CLASS_NUMBER or
                        (if (!option.isLimit) InputType.TYPE_NUMBER_FLAG_DECIMAL else 0)
                    setText(preferences.getString(option.key, option.default))
                    container.addView(this)
                }
            }
        }
        val sensitivityKey = "sensitivity"
        var sensitivity = preferences.getString(sensitivityKey, "1")?.toDoubleOrNull()
            ?.takeIf { it.isFinite() && it >= 0.0 } ?: 1.0
        val sensitivityMax = maxOf(10.0, sensitivity)
        val locale = ConfigurationCompat.getLocales(resources.configuration)[0] ?: Locale.getDefault()
        val sensitivityFormat = NumberFormat.getNumberInstance(locale)
            .apply { maximumFractionDigits = 2 }
        val sensitivityLabel = label(R.string.music_sensitivity)
        fun updateSensitivityLabel() {
            sensitivityLabel.text = getString(R.string.music_sensitivity_value, sensitivityFormat.format(sensitivity))
        }
        updateSensitivityLabel()
        column.addView(SeekBar(this).apply {
            id = View.generateViewId()
            sensitivityLabel.labelFor = id
            max = 100
            progress = (sensitivity / sensitivityMax * max).roundToInt()
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(seekBar: SeekBar, progress: Int, fromUser: Boolean) {
                    if (fromUser) {
                        sensitivity = sensitivityMax * (progress.toDouble() / seekBar.max)
                        updateSensitivityLabel()
                        preferences.edit().putString(sensitivityKey, sensitivity.toString()).apply()
                    }
                }

                override fun onStartTrackingTouch(seekBar: SeekBar) = Unit
                override fun onStopTrackingTouch(seekBar: SeekBar) = Unit
            })
        })
        val colorMode = spinner(R.string.music_color_mode,
            listOf(getString(R.string.music_color_frequency), getString(R.string.music_color_bands)),
            preferences.getInt("colorMode", 0))
        val advanced = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
        }
        button(R.string.music_advanced) {
            advanced.visibility = if (advanced.visibility == View.VISIBLE) View.GONE else View.VISIBLE
        }
        column.addView(advanced)
        settings(advanced, options)
        start = button(R.string.music_start) {
            val targets = if (broadcast) {
                val route = controllerRoute(getSystemService(ConnectivityManager::class.java))
                val local = route.local
                if (route.vpn != null || local == null || local.prefix >= 31) {
                    showStartError(R.string.music_broadcast_network)
                    return@button
                }
                available().filter { parseIpv4(it.ip)?.let(route::allowsAddress) == true }
            } else available().filter { it.deviceId in selected }
            if (broadcast && targets.isEmpty()) {
                showStartError(R.string.music_broadcast_no_targets)
                return@button
            }
            val mask = channels.mapIndexed { index, box -> if (box.isChecked) 1 shl index else 0 }.sum()
            if (targets.isEmpty() || mask == 0) {
                showStartError(R.string.music_selection_required)
                return@button
            }
            val config = JSONObject().put("mask", mask)
                .put(sensitivityKey, sensitivity)
                .put("colorMode", if (colorMode.selectedItemPosition == 1) "bands" else "frequency")
            for (option in options) {
                val value = fields.getValue(option.key).text.toString().toDoubleOrNull()
                if (value == null || !value.isFinite() || value < 0 ||
                    option.isLimit && (value > 255 || value % 1 != 0.0)) {
                    advanced.visibility = View.VISIBLE
                    fields.getValue(option.key).error = getString(R.string.music_invalid)
                    return@button
                }
                config.put(option.key, value)
            }
            if (config.getDouble("minSpeed") > config.getDouble("maxSpeed") ||
                config.getDouble("minBrightness") > config.getDouble("maxBrightness")) {
                showStartError(R.string.music_invalid)
                return@button
            }
            preferences.edit().putInt("source", source.selectedItemPosition)
                .putInt("colorMode", colorMode.selectedItemPosition)
                .putInt("rate", rate.selectedItemPosition).putInt("mask", mask).apply {
                    fields.forEach { (key, field) -> putString(key, field.text.toString()) }
                }.apply()
            pending = Intent(this, AudioCaptureService::class.java)
                .putExtra(AudioCaptureRequest.SOURCE, if (source.selectedItemPosition == 0)
                    AudioCaptureRequest.MICROPHONE else AudioCaptureRequest.PLAYBACK)
                .putExtra(AudioCaptureRequest.RATE, rates[rate.selectedItemPosition])
                .putExtra(AudioCaptureRequest.MODULATE, true)
                .putExtra(AudioCaptureRequest.DIRECT, true)
                .putExtra(AudioCaptureRequest.DIRECT_BROADCAST, broadcast)
                .putExtra(AudioCaptureRequest.SAVED_TARGETS, true)
                .putExtra(AudioCaptureRequest.DIRECT_SETTINGS, config.toString())
                .putExtra(AudioCaptureRequest.DIRECT_IDS, targets.mapNotNull { it.deviceId }.toTypedArray())
                .putExtra(AudioCaptureRequest.DIRECT_HOSTS, targets.map { it.ip }.toTypedArray())
                .putExtra(AudioCaptureRequest.DEVICE_ID, targets.first().deviceId)
                .putExtra(AudioCaptureRequest.ADDRESS, targets.first().ip)
            start.isEnabled = false
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED)
                requestSource()
            else microphone.launch(Manifest.permission.RECORD_AUDIO)
        }
        stop = button(R.string.music_stop) {
            val current = state.snapshot
            if (current.busy) {
                state.stopping(current.id)
                startService(Intent(this, AudioCaptureService::class.java).setAction(AudioCaptureService.STOP)
                    .putExtra(ModulationCaptureState.EXTRA, current.id))
            }
        }
        status = label(R.string.music_idle).apply { accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE }
        controllerStatus = TextView(this).also(column::addView)
    }

    private fun available() = store.devices().filter { it.deviceId != null && parseIpv4(it.ip) != null }
    private fun name(device: DevListItem) = device.userName?.takeIf { it.isNotBlank() } ?: device.name

    private fun chooseDevices() {
        val devices = available()
        if (devices.isEmpty()) {
            showStartError(R.string.music_no_devices)
            return
        }
        val checked = BooleanArray(devices.size + 1) { index ->
            if (index == 0) broadcast else !broadcast && devices[index - 1].deviceId in selected
        }
        val choices = listOf(getString(R.string.music_broadcast)) + devices.map { "${name(it)} (${it.ip})" }
        MaterialAlertDialogBuilder(this).setTitle(R.string.music_devices)
            .setMultiChoiceItems(choices.toTypedArray(), checked) { dialog, i, on ->
                checked[i] = on
                if (on) {
                    val list = (dialog as androidx.appcompat.app.AlertDialog).listView
                    val incompatible = if (i == 0) devices.indices.map { it + 1 } else listOf(0)
                    for (index in incompatible) {
                        checked[index] = false
                        list.setItemChecked(index, false)
                    }
                }
            }.setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(android.R.string.ok) { _, _ ->
                broadcast = checked[0]
                if (!broadcast) {
                    selected = devices.filterIndexed { i, _ -> checked[i + 1] }.mapNotNull { it.deviceId }.toSet()
                }
                preferences.edit().putBoolean("broadcast", broadcast).putStringSet("devices", selected).apply()
                updateSelection()
            }.show()
    }

    private fun updateSelection() {
        if (broadcast) {
            selection.setText(R.string.music_broadcast)
            return
        }
        val names = available().filter { it.deviceId in selected }.joinToString { name(it) }
        selection.text = if (names.isEmpty()) getString(R.string.music_devices) else names
    }

    private fun requestSource() {
        val requested = pending ?: return
        if (requested.getIntExtra(AudioCaptureRequest.SOURCE, 0) == AudioCaptureRequest.PLAYBACK &&
            Build.VERSION.SDK_INT >= 29) {
            projection.launch(getSystemService(MediaProjectionManager::class.java).createScreenCaptureIntent())
        } else startCapture()
    }

    private fun startCapture() {
        val request = pending ?: return
        pending = null
        val id = state.begin() ?: return
        LocalModulationStatus.reset()
        request.putExtra(ModulationCaptureState.EXTRA, id)
        try {
            ContextCompat.startForegroundService(this, request)
        } catch (_: RuntimeException) {
            state.finish(id, "Unable to start foreground service")
        }
    }

    private fun showStartError(message: Int) {
        pending = null
        MaterialAlertDialogBuilder(this).setMessage(message).setPositiveButton(android.R.string.ok, null).show()
    }

    override fun onStart() {
        super.onStart()
        updateSelection()
        observer = CoroutineScope(Dispatchers.Main.immediate).launch {
            while (isActive) {
                val session = state.snapshot
                start.isEnabled = !session.busy && pending == null
                stop.isEnabled = session.busy && session.phase != ModulationCaptureState.Phase.STOPPING
                val phase = when (session.phase) {
                    ModulationCaptureState.Phase.STARTING -> R.string.music_starting
                    ModulationCaptureState.Phase.RUNNING -> R.string.music_running
                    ModulationCaptureState.Phase.STOPPING -> R.string.music_stopping
                    ModulationCaptureState.Phase.STOPPED -> R.string.music_idle
                    ModulationCaptureState.Phase.ERROR -> R.string.music_error
                }
                val reason = session.reason ?: if (session.id == 0L) {
                    getSharedPreferences(AudioCaptureService.DIAGNOSTICS, MODE_PRIVATE)
                        .getString(AudioCaptureService.LAST_END, null)
                } else null
                val message = if (reason == null) getString(phase)
                    else getString(R.string.music_reason, getString(phase), getString(reasonResource(reason)))
                if (status.text != message) status.text = message
                controllerStatus.text = if (session.busy || session.reason != null) controllerSummary() else ""
                delay(250)
            }
        }
    }

    override fun onStop() {
        observer?.cancel()
        super.onStop()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putParcelable("pending", pending)
    }

    private fun reasonResource(reason: String): Int = when (reason) {
        AudioCaptureService.INTERRUPTED -> R.string.music_interrupted
        "Controller route changed" -> R.string.music_route_changed
        "Controller selection changed" -> R.string.music_selection_changed
        "Controller connection failed" -> R.string.music_controller_unreachable
        "Controller authorization required" -> R.string.music_controller_password
        "Controller identity changed" -> R.string.music_controller_identity
        "Controller request timed out" -> R.string.music_controller_timeout
        "Unknown controller state", "Invalid controller response" -> R.string.music_controller_state_unknown
        "PCM timeout" -> R.string.music_audio_timeout
        "MediaProjection permission revoked" -> R.string.music_projection_revoked
        "All controller sessions ended" -> R.string.music_remote_ended
        "Audio capture failed", "QuickJS runtime failed", "Direct UDP runtime failed",
        "Unable to start foreground service" -> R.string.music_capture_failed
        else -> R.string.music_prepare_failed
    }

    private fun controllerSummary(): String = LocalModulationStatus.controllers.joinToString("\n") { controller ->
            val detail = when (controller.phase) {
                ControllerPhase.CHECKING -> R.string.music_controller_check
                ControllerPhase.AUTHORIZED -> R.string.music_controller_auth
                ControllerPhase.CHECK_FAILED -> R.string.music_controller_rejected
                ControllerPhase.OPENING -> R.string.music_controller_open
                ControllerPhase.PREPARED -> R.string.music_controller_prepared
                ControllerPhase.CANCELLED -> R.string.music_controller_cancelled
                ControllerPhase.REJECTED -> R.string.music_controller_denied
                ControllerPhase.ENDED -> R.string.music_controller_ended
                ControllerPhase.ACTIVE -> R.string.music_controller_active
                ControllerPhase.UNKNOWN -> R.string.music_controller_unknown
            }
            "${controller.host} · ${getString(detail)}"
        }

    private data class Setting(val key: String, val label: Int, val default: String) {
        val isLimit get() = key.startsWith("min") || key.startsWith("max")
    }

    private val options = listOf(
        Setting("attackMs", R.string.music_attack, "35"),
        Setting("releaseMs", R.string.music_release, "200"),
        Setting("speedMs", R.string.music_speed_time, "120"),
        Setting("colorMs", R.string.music_color_time, "150"),
        Setting("minBrightness", R.string.music_min_brightness, "0"),
        Setting("maxBrightness", R.string.music_max_brightness, "255"),
        Setting("minSpeed", R.string.music_min_speed, "0"),
        Setting("maxSpeed", R.string.music_max_speed, "255")
    )
}
