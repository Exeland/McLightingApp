package com.example.mclightingapp.realtime

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import android.text.InputType
import android.text.method.PasswordTransformationMethod
import android.view.View
import android.widget.*
import androidx.core.content.ContextCompat
import com.example.mclightingapp.*
import com.example.mclightingapp.audio.AudioCaptureRequest
import com.example.mclightingapp.audio.AudioCaptureService
import com.example.mclightingapp.audio.ModulationCaptureState
import org.json.JSONObject

class AudioModulationActivity : Activity() {
    private lateinit var devices: Spinner
    private lateinit var status: TextView
    private lateinit var store: DeviceStore
    private var controllers = emptyList<DevListItem>()
    private var pending: Intent? = null
    private var permissionInFlight = false
    private var directCaptureId: Long? = null
    private val capture = ModulationCaptureState.current

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        directCaptureId = savedInstanceState?.getLong("directCaptureId")?.takeIf { it != 0L }
        store = DeviceStore(this)
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val controls = LinearLayout(this)
        val sessionStatus = TextView(this).apply {
            minLines = 2
            maxLines = 2
            ellipsize = android.text.TextUtils.TruncateAt.END
            gravity = android.view.Gravity.CENTER_VERTICAL
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
            setPadding(16, 0, 16, 0)
        }
        root.addView(controls, LinearLayout.LayoutParams(-1, -2))
        root.addView(sessionStatus, LinearLayout.LayoutParams(-1, -2))
        val column = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            val inset = (16 * resources.displayMetrics.density).toInt()
            setPadding(inset, inset, inset, inset)
        }
        fun <T : View> add(view: T): T = view.also { column.addView(it) }
        fun spinner(label: String, options: List<String>, initial: Int = 0): Spinner {
            add(TextView(this).apply { text = label })
            return add(Spinner(this).apply {
                adapter = ArrayAdapter(this@AudioModulationActivity,
                    android.R.layout.simple_spinner_dropdown_item, options)
                setSelection(initial)
            })
        }
        fun button(label: String, action: () -> Unit) = add(Button(this).apply {
            text = label
            setOnClickListener { action() }
        })
        fun input(label: String, value: String, type: Int): EditText {
            add(TextView(this).apply { text = label })
            return add(EditText(this).apply {
                isSingleLine = true
                inputType = type
                setText(value)
            })
        }

        devices = spinner("Controller", emptyList())
        button("Manage saved devices") { startActivity(Intent(this, SavedDeviceActivity::class.java)) }
        val sources = if (Build.VERSION.SDK_INT >= 29) listOf("Variable tone", "Microphone", "Playback")
            else listOf("Variable tone", "Microphone")
        val mode = spinner("Mode", listOf("Direct HTTP (AUDIO-003C)",
            "Local generators HTTP (MODULATION-002A)", "Local generators UDP (MODULATION-004C)", "Direct UDP ATAG v2"))
        val source = spinner("Audio source", sources)
        var groupSelection: Set<Pair<String, String>>? = null
        val groupButton = button("Select Direct UDP controllers") {
            val choices = controllers.filter { it.deviceId != null }
            val keys = choices.map { checkNotNull(it.deviceId) to it.ip.trimStart('/') }
            val selected = groupSelection ?: controllers.getOrNull(devices.selectedItemPosition)
                ?.let { setOf(it.deviceId to it.ip.trimStart('/')) }.orEmpty()
            val checked = BooleanArray(keys.size) { keys[it] in selected }
            AlertDialog.Builder(this).setTitle("Direct UDP controllers")
                .setMultiChoiceItems(choices.map { "${it.name} (${it.ip})" }.toTypedArray(), checked) { _, i, value ->
                    checked[i] = value
                }
                .setPositiveButton("Apply") { _, _ ->
                    groupSelection = keys.filterIndexed { i, _ -> checked[i] }.toSet()
                    status.text = groupSelection.orEmpty().joinToString(", ") { it.second }
                }
                .setNegativeButton("Cancel", null)
                .show()
        }
        val rateLabel = column.childCount
        val rate = spinner("Send rate", listOf("10 Hz", "25 Hz", "50 Hz"), 1)
        val udpStart = column.childCount
        val udpOptions = linkedMapOf(
            "fixedSpeed" to "120", "sensitivity" to "1", "speedPeak" to "75",
            "attackMs" to "60", "holdMs" to "30", "releaseMs" to "180"
        ).mapValues { (key, value) ->
            val label = when (key) {
                "fixedSpeed" -> "Fixed base speed"
                "sensitivity" -> "Sensitivity"
                "speedPeak" -> "Acceleration amplitude"
                "attackMs" -> "Attack (ms)"
                "holdMs" -> "Hold (ms)"
                else -> "Release (ms)"
            }
            input(label, value, InputType.TYPE_CLASS_NUMBER or
                if (key == "sensitivity") InputType.TYPE_NUMBER_FLAG_DECIMAL else 0)
        }
        val directStart = column.childCount
        val channels = listOf("Speed", "Brightness", "RGB").map { label ->
            add(CheckBox(this).apply { text = label; isChecked = true })
        }
        val options = linkedMapOf(
            "sensitivity" to "1", "attackMs" to "35", "releaseMs" to "200",
            "speedMs" to "120", "colorMs" to "150",
            "minBrightness" to "0", "maxBrightness" to "255", "minSpeed" to "0", "maxSpeed" to "255"
        ).mapValues { (label, value) ->
            input(label, value, InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL)
        }
        val localStart = column.childCount
        val localChannels = listOf("Speed", "Brightness", "RGB", "Two speed pulse slots").mapIndexed { index, label ->
            add(CheckBox(this).apply { text = label; isChecked = index == 0 })
        }
        val localOptions = linkedMapOf(
            "sensitivity" to "1", "minSpeed" to "32", "maxSpeed" to "180", "speedPeak" to "75",
            "attackMs" to "60", "holdMs" to "30", "releaseMs" to "180"
        ).mapValues { (label, value) ->
            input("Local $label", value, InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL)
        }
        val localEnd = column.childCount
        var udpSources = false
        fun showMode(index: Int) {
            fun show(first: Int, end: Int, visible: Boolean) {
                for (i in first until end) column.getChildAt(i).visibility = if (visible) View.VISIBLE else View.GONE
            }
            show(rateLabel, udpStart, index != 1)
            show(udpStart, directStart, index == 2)
            groupButton.visibility = if (index == 3) View.VISIBLE else View.GONE
            show(directStart, localStart, index == 0 || index == 3)
            show(localStart, localEnd, index == 1)
            if (udpSources != (index >= 2)) {
                val previous = source.selectedItem
                udpSources = index >= 2
                val available = if (udpSources) sources.drop(1) else sources
                source.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, available)
                source.setSelection(available.indexOf(previous).coerceAtLeast(0))
            }
        }
        mode.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>, view: View?, position: Int, id: Long) =
                showMode(position)
            override fun onNothingSelected(parent: AdapterView<*>) = Unit
        }
        showMode(0)
        val password = input("Controller password (if needed)", "",
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD)
        password.transformationMethod = PasswordTransformationMethod.getInstance()
        password.isSaveEnabled = false
        if (Build.VERSION.SDK_INT >= 26) password.importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO
        status = add(TextView(this))

        val live = TextView(this)
        val diagnostics = ScrollView(this).apply {
            isNestedScrollingEnabled = true
            addView(live)
        }
        column.addView(diagnostics, LinearLayout.LayoutParams(-1,
            (140 * resources.displayMetrics.density).toInt()))
        var udpSettings: String? = null
        fun readUdpSettings(): String? {
            val json = JSONObject().put("minSpeed", 0).put("maxSpeed", 255)
            for ((key, field) in udpOptions) {
                val value = field.text.toString().toDoubleOrNull()
                val min = if (key == "attackMs" || key == "releaseMs") 30 else 0
                val max = if (key.endsWith("Ms")) 60000 else 255
                if (value == null || !value.isFinite() || value < min ||
                    key != "sensitivity" && (value > max || value != value.toInt().toDouble())) {
                    field.error = "Out of range"
                    return null
                }
                json.put(key, value)
            }
            if (listOf("attackMs", "holdMs", "releaseMs").sumOf { json.getInt(it) } > 60000) {
                status.text = "Total pulse duration must be at most 60000 ms"
                return null
            }
            return json.toString()
        }
        fun applySettings(): Boolean {
            if (mode.selectedItemPosition == 2) {
                udpSettings = readUdpSettings() ?: return false
                status.text = "UDP settings ready for the next session"
                return true
            }
            if (mode.selectedItemPosition == 1) {
                val json = JSONObject()
                listOf("speed", "brightness", "color", "overlap").forEachIndexed { index, key ->
                    json.put(key, localChannels[index].isChecked)
                }
                for ((key, field) in localOptions) {
                    val value = field.text.toString().toDoubleOrNull()
                    val min = if (key == "attackMs" || key == "releaseMs") 30 else 0
                    val max = if (key.endsWith("Ms")) 60000 else 255
                    if (value == null || !value.isFinite() || value < min ||
                        key != "sensitivity" && (value > max || value != value.toInt().toDouble())) {
                        field.error = "Out of range"
                        return false
                    }
                    json.put(key, value)
                }
                if (json.getInt("minSpeed") > json.getInt("maxSpeed") ||
                    listOf("attackMs", "holdMs", "releaseMs").sumOf { json.getInt(it) } > 60000) {
                    status.text = "Check speed range and total pulse duration"
                    return false
                }
                ModulationSettings.localJson.set(json.toString())
                status.text = "Local settings applied"
                return true
            }
            val mask = channels.foldIndexed(0) { index, mask, item ->
                if (item.isChecked) mask or (1 shl index) else mask
            }
            if (mode.selectedItemPosition == 3 && mask == 0) {
                status.text = "Enable at least one modulation channel"
                return false
            }
            val json = JSONObject().put("mask", mask)
            for ((key, input) in options) {
                val value = input.text.toString().toDoubleOrNull()
                val isLimit = key.startsWith("min") || key.startsWith("max")
                if (value == null || !value.isFinite() || value < 0 ||
                    isLimit && (value > 255 || value != value.toInt().toDouble())
                ) {
                    input.error = "Out of range"
                    return false
                }
                json.put(key, value)
            }
            if (json.getDouble("minBrightness") > json.getDouble("maxBrightness") ||
                json.getDouble("minSpeed") > json.getDouble("maxSpeed")
            ) {
                status.text = "Minimum must be at most maximum"
                return false
            }
            ModulationSettings.json.set(json.toString())
            status.text = if (mode.selectedItemPosition == 3) "Direct UDP settings ready for the next session" else "Settings applied"
            return true
        }

        button("Apply settings") { applySettings() }
        fun start() {
            if (pending != null || permissionInFlight || capture.snapshot.busy) return
            val direct = mode.selectedItemPosition == 3
            val selected = controllers.getOrNull(devices.selectedItemPosition)
            val group = if (direct && groupSelection != null) {
                controllers.filter { (it.deviceId to it.ip.trimStart('/')) in groupSelection.orEmpty() }
            } else listOfNotNull(selected)
            if (direct && groupSelection?.size?.let { it != group.size } == true) {
                status.text = "Select the controllers again"
                return
            }
            val device = group.firstOrNull()
            showMode(mode.selectedItemPosition)
            val udp = mode.selectedItemPosition == 2
            val secret = password.text.toString()
            if (device == null || device.deviceId == null) {
                status.text = "Select a discovered controller"
                return
            }
            if (secret.isNotEmpty() && !validControllerPassword(secret)) {
                password.error = "Invalid controller password"
                return
            }
            if (!applySettings()) return
            if (realtimeOwner.isLocked) {
                status.text = "Stop current realtime control before starting"
                return
            }
            val idToken = capture.begin() ?: return
            directCaptureId = idToken.takeIf { direct }
            LocalModulationStatus.reset()
            store.select(device)
            val id = sources.indexOf(source.selectedItem.toString()) + 1
            pending = Intent(this, AudioCaptureService::class.java)
                .putExtra(AudioCaptureRequest.SOURCE, id).putExtra(AudioCaptureRequest.SIGNAL, 5)
                .putExtra(ModulationCaptureState.EXTRA, idToken)
                .putExtra(AudioCaptureRequest.DIRECT, direct)
                .putExtra(AudioCaptureRequest.DIRECT_SETTINGS, ModulationSettings.json.get().takeIf { direct })
                .putExtra(AudioCaptureRequest.DIRECT_IDS, group.mapNotNull { it.deviceId }.toTypedArray())
                .putExtra(AudioCaptureRequest.DIRECT_HOSTS, group.map { it.ip.trimStart('/') }.toTypedArray())
                .putExtra(AudioCaptureRequest.UDP, udp)
                .putExtra(AudioCaptureRequest.UDP_SETTINGS, udpSettings.takeIf { udp })
                .putExtra(AudioCaptureRequest.LOCAL, mode.selectedItemPosition == 1)
                .putExtra(AudioCaptureRequest.MODULATE, true).putExtra(AudioCaptureRequest.RATE, listOf(10, 25, 50)[rate.selectedItemPosition])
                .putExtra(AudioCaptureRequest.DEVICE_ID, device.deviceId).putExtra(AudioCaptureRequest.ADDRESS, device.ip.trimStart('/'))
                .putExtra(AudioCaptureRequest.PASSWORD, secret.takeIf { it.isNotEmpty() })
            password.text.clear()
            if (id != 1 && checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
                permissionInFlight = true
                requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), AUDIO_PERMISSION)
            } else continueStart()
        }
        val start = Button(this).apply {
            text = "Start audio modulation"
            setOnClickListener { start() }
        }
        val stop = Button(this).apply {
            text = "Stop audio capture"
            setOnClickListener { stopCapture() }
        }
        controls.addView(start, LinearLayout.LayoutParams(0, -2, 1f))
        controls.addView(stop, LinearLayout.LayoutParams(0, -2, 1f))
        root.addView(ScrollView(this).apply { addView(column) }, LinearLayout.LayoutParams(-1, 0, 1f))
        setContentView(root)
        sessionStatus.post(object : Runnable {
            override fun run() {
                if (isDestroyed) return
                val state = capture.snapshot
                val label = when (state.phase) {
                    ModulationCaptureState.Phase.STARTING -> "Starting"
                    ModulationCaptureState.Phase.RUNNING -> "Running"
                    ModulationCaptureState.Phase.STOPPING -> "Stopping"
                    ModulationCaptureState.Phase.STOPPED -> "Stopped"
                    ModulationCaptureState.Phase.ERROR -> "Error"
                }
                val sessionText = listOfNotNull(label, state.reason).joinToString(" — ")
                if (sessionStatus.text.toString() != sessionText) sessionStatus.text = sessionText
                start.isEnabled = !state.busy && !permissionInFlight
                stop.isEnabled = state.busy
                val detail = listOf(LocalModulationStatus.text, LocalModulationStatus.transport,
                    LocalModulationStatus.request, LocalModulationStatus.metrics)
                    .filter { it.isNotEmpty() }.joinToString("\n")
                if (live.text.toString() != detail) live.text = detail
                sessionStatus.postDelayed(this, 250)
            }
        })
    }

    private fun stopCapture() {
        val state = capture.snapshot
        if (!state.busy) return
        capture.stopping(state.id)
        if (pending != null) {
            pending = null
            capture.finish(state.id)
        } else {
            startService(Intent(this, AudioCaptureService::class.java).setAction(AudioCaptureService.STOP)
                .putExtra(ModulationCaptureState.EXTRA, state.id))
        }
    }

    private fun abortPending(reason: String? = null) {
        val id = pending?.getLongExtra(ModulationCaptureState.EXTRA, 0) ?: return
        pending = null
        capture.finish(id, reason)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        directCaptureId?.let { outState.putLong("directCaptureId", it) }
    }

    override fun onDestroy() {
        if (!isChangingConfigurations && capture.snapshot.id == directCaptureId) stopCapture()
        abortPending()
        super.onDestroy()
    }
    override fun onResume() {
        super.onResume()
        controllers = (listOfNotNull(store.last()) + store.devices()).distinctBy { it.deviceId to it.ip }
        devices.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item,
            controllers.map { "${it.name} (${it.ip})" })
    }

    private fun continueStart() {
        val intent = pending ?: return
        if (intent.getIntExtra(AudioCaptureRequest.SOURCE, 0) == 3) {
            permissionInFlight = true
            startActivityForResult(getSystemService(MediaProjectionManager::class.java)
                .createScreenCaptureIntent(), PLAYBACK_PERMISSION)
        } else startCapture(intent)
    }

    override fun onRequestPermissionsResult(code: Int, permissions: Array<out String>, results: IntArray) {
        super.onRequestPermissionsResult(code, permissions, results)
        if (code != AUDIO_PERMISSION) return
        permissionInFlight = false
        if (results.firstOrNull() == PackageManager.PERMISSION_GRANTED) continueStart()
        else {
            abortPending("Audio permission denied")
        }
    }

    override fun onActivityResult(code: Int, result: Int, data: Intent?) {
        super.onActivityResult(code, result, data)
        if (code != PLAYBACK_PERMISSION) return
        permissionInFlight = false
        val intent = pending ?: return
        val request = AudioCaptureRequest.withProjection(intent, result, data)
        if (request != null) {
            startCapture(request)
        } else {
            abortPending("Playback capture cancelled")
        }
    }

    private fun startCapture(intent: Intent) {
        pending = null
        runCatching { ContextCompat.startForegroundService(this, intent) }
            .onSuccess { status.text = "Capture requested. See RealtimeControlTest in Logcat." }
            .onFailure { capture.finish(intent.getLongExtra(ModulationCaptureState.EXTRA, 0), "Unable to start capture") }
    }

    private companion object {
        const val AUDIO_PERMISSION = 21
        const val PLAYBACK_PERMISSION = 22
    }
}
