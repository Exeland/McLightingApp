package com.example.mclightingapp

import android.content.Intent
import android.net.ConnectivityManager
import android.os.Bundle
import android.widget.EditText
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.view.isVisible
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import androidx.appcompat.app.AppCompatActivity
import androidx.recyclerview.widget.LinearLayoutManager
import com.example.mclightingapp.databinding.ActivitySavedDevicesBinding
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.combine

class SavedDeviceActivity : AppCompatActivity(), RcAdapter.Listener {
    private lateinit var binding: ActivitySavedDevicesBinding
    private lateinit var store: DeviceStore
    private lateinit var adapter: RcAdapter
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var refresh: Job? = null
    private var connectionUpdates: Job? = null
    private val scan = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        val device = it.data?.getSerializableExtra(DEVICE_KEY) as? DevListItem
        if (it.resultCode == RESULT_OK && device != null) {
            val original = it.data?.getSerializableExtra(ScanDevicesActivity.EDIT_DEVICE) as? DevListItem
            val devices = store.devices()
            if (original == null || original.deviceId != null) {
                store.save(devices.withObservation(device, add = true))
            } else if (devices.any { !it.sameDevice(original) && it.ip == device.ip }) {
                android.widget.Toast.makeText(this, R.string.address_in_use, android.widget.Toast.LENGTH_LONG).show()
            } else {
                val replacement = device.copy(userName = original.userName, mac = original.mac)
                store.save(devices.map { if (it.sameDevice(original)) replacement else it })
                if (store.last()?.sameDevice(original) == true) store.select(replacement)
            }
        }
        showDevices()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivitySavedDevicesBinding.inflate(layoutInflater)
        setContentView(binding.root)
        store = DeviceStore(this)
        adapter = RcAdapter(this)
        binding.rcViewSavedDev.layoutManager = LinearLayoutManager(this)
        binding.rcViewSavedDev.adapter = adapter
        binding.backButton.setOnClickListener { finish() }
        binding.btnAddDevice.setOnClickListener {
            scan.launch(Intent(this, ScanDevicesActivity::class.java))
        }
    }

    override fun onStart() {
        super.onStart()
        showDevices()
        connectionUpdates = scope.launch {
            ControllerUiState.connected.combine(ControllerUiState.selected) { _, selected -> selected ?: store.last() }
                .collect { selected ->
                    adapter.selected = { selected?.sameDevice(it) == true }
                    adapter.notifyItemRangeChanged(0, adapter.itemCount)
                }
        }
    }

    override fun onStop() {
        refresh?.cancel()
        connectionUpdates?.cancel()
        super.onStop()
    }

    private fun showDevices() {
        refresh?.cancel()
        val devices = store.devices()
        val status = mutableMapOf<DevListItem, Int>()
        val last = ControllerUiState.selected.value ?: store.last()
        binding.emptyDevices.isVisible = devices.isEmpty()
        adapter.selected = { last?.sameDevice(it) == true }
        fun render() {
            adapter.details = {
                if (ControllerUiState.connected.value?.sameDevice(it) == true) R.string.connected
                else status[it] ?: R.string.unknown
            }
            adapter.submitList(devices.toList())
            adapter.notifyItemRangeChanged(0, adapter.itemCount)
        }
        render()
        refresh = scope.launch {
            val manager = getSystemService(CONNECTIVITY_SERVICE) as ConnectivityManager
            val route = withContext(Dispatchers.IO) { controllerRoute(manager) }
            val local = route.local ?: return@launch
            try {
                route.prepareSystemRouting(manager)
                withContext(Dispatchers.IO) { route.socketNetwork?.socketFactory?.createSocket()?.close() }
                val scanner = ScannerDevice(route.client(manager))
                supervisorScope {
                    val candidates = devices.filter {
                        parseIpv4(it.ip)?.let { ip -> ip in local.hosts && ip != local.ip } == true
                    }.groupBy { it.ip }
                    for (batch in candidates.entries.chunked(8)) {
                        batch.map { (ip, records) ->
                            async {
                                var failure: ProbeFailure? = null
                                scanner.scan(listOf(ip), { failure = it }) { found ->
                                    if (!route.isCurrent(manager)) throw SessionException(SessionFailure.ROUTE)
                                    for (record in records) {
                                        status[record] = when {
                                            found != null && (record.deviceId == null || record.sameDevice(found)) -> R.string.available
                                            found != null || failure in setOf(ProbeFailure.NO_RESPONSE, ProbeFailure.INCOMPATIBLE) -> R.string.offline
                                            else -> R.string.unknown
                                        }
                                    }
                                    render()
                                }
                            }
                        }.awaitAll()
                    }
                }
            } catch (_: java.io.IOException) {
                status.clear()
                render()
            } catch (_: SecurityException) {
                status.clear()
                render()
            }
        }
    }

    override fun onClick(item: DevListItem) {
        setResult(RESULT_OK, Intent().putExtra(DEVICE_KEY, item))
        finish()
    }

    override fun onLongClick(item: DevListItem): Boolean {
        val options = mutableListOf(getString(R.string.edit_name), getString(R.string.edit_address), getString(R.string.remove_device))
        if (item.deviceId != null) options.add(getString(R.string.authorization))
        MaterialAlertDialogBuilder(this).setTitle(item.userName ?: item.name)
            .setItems(options.toTypedArray()) { _, action ->
                when (action) {
                    0 -> editName(item)
                    1 -> scan.launch(Intent(this, ScanDevicesActivity::class.java)
                        .putExtra(ScanDevicesActivity.EDIT_DEVICE, item))
                    2 -> confirmRemoval(item)
                    3 -> authorization(item)
                }
            }.show()
        return true
    }

    private fun authorization(item: DevListItem) {
        val id = item.deviceId ?: return
        val credentials = ControllerCredentials(this)
        val toggle = getString(if (credentials.enabled(id)) R.string.disable_auto else R.string.enable_auto)
        val options = arrayOf(toggle, getString(R.string.change_password), getString(R.string.remove_password_action), getString(R.string.sign_out))
        MaterialAlertDialogBuilder(this).setTitle(R.string.authorization)
            .setItems(options) { _, action ->
                when (action) {
                    0 -> credentials.setEnabled(id, !credentials.enabled(id))
                    1 -> sendAuthAction(item, CHANGE_PASSWORD)
                    2 -> MaterialAlertDialogBuilder(this).setTitle(R.string.remove_password)
                        .setNegativeButton(R.string.action_cancel, null)
                        .setPositiveButton(R.string.remove) { _, _ -> credentials.removePassword(id) }.show()
                    3 -> sendAuthAction(item, SIGN_OUT)
                }
            }.show()
    }

    private fun sendAuthAction(item: DevListItem, action: String) {
        setResult(RESULT_OK, Intent().putExtra(DEVICE_KEY, item).putExtra(AUTH_ACTION, action))
        finish()
    }

    private fun editName(item: DevListItem) {
        val input = EditText(this).apply {
            isSingleLine = true
            minimumHeight = resources.getDimensionPixelSize(R.dimen.touch_target)
            setText(item.userName.orEmpty())
        }
        MaterialAlertDialogBuilder(this).setTitle(R.string.device_name).setView(input)
            .setNegativeButton(R.string.action_cancel, null)
            .setPositiveButton(R.string.action_ok) { _, _ ->
                val name = input.text.toString().trim().takeIf { it.isNotEmpty() }
                store.save(store.devices().map { if (it.sameDevice(item)) it.copy(userName = name) else it })
                showDevices()
            }.show()
    }

    private fun confirmRemoval(item: DevListItem) {
        MaterialAlertDialogBuilder(this).setTitle(getString(R.string.confirm_remove, item.userName ?: item.name))
            .setNegativeButton(R.string.action_cancel, null)
            .setPositiveButton(R.string.remove) { _, _ ->
                store.save(store.devices().filterNot { it.sameDevice(item) }, removed = item)
                item.deviceId?.let { ControllerCredentials(this).removePassword(it) }
                if (ControllerUiState.selected.value?.sameDevice(item) == true) ControllerUiState.selected.value = null
                showDevices()
            }.show()
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    companion object {
        const val DEVICE_KEY = "device_key"
        internal const val AUTH_ACTION = "auth_action"
        internal const val CHANGE_PASSWORD = "change_password"
        internal const val SIGN_OUT = "sign_out"
    }
}
