package com.example.mclightingapp

import android.content.Intent
import android.net.ConnectivityManager
import android.os.Bundle
import android.os.SystemClock
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.isVisible
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import androidx.recyclerview.widget.LinearLayoutManager
import com.example.mclightingapp.databinding.ActivityScanDevicesBinding
import kotlinx.coroutines.*

class ScanDevicesActivity : AppCompatActivity(), RcAdapter.Listener {
    private lateinit var binding: ActivityScanDevicesBinding
    private lateinit var adapter: RcAdapter
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var scanJob: Job? = null
    private lateinit var store: DeviceStore
    private var alternatives = mutableListOf<DevListItem>()
    private val editedDevice by lazy { intent.getSerializableExtra(EDIT_DEVICE) as? DevListItem }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityScanDevicesBinding.inflate(layoutInflater)
        setContentView(binding.root)
        store = DeviceStore(this)
        val prefs = getPreferences(MODE_PRIVATE)
        binding.addressRange.setText(editedDevice?.ip ?: prefs.getString("last_range", ""))
        adapter = RcAdapter(this, discovery = editedDevice == null)
        binding.rcViewScanDev.layoutManager = LinearLayoutManager(this)
        binding.rcViewScanDev.adapter = adapter
        binding.backButton.setOnClickListener { finish() }
        binding.manualToggle.setOnClickListener {
            binding.manualGroup.isVisible = !binding.manualGroup.isVisible
            binding.manualToggle.icon?.level = if (binding.manualGroup.isVisible) 1 else 0
        }
        binding.manualGroup.isVisible = editedDevice != null
        binding.scanAgain.setOnClickListener {
            if (editedDevice == null) startScan("")
            else startScan(binding.addressRange.text.toString().trim(), auto = false)
        }
        binding.scanRange.setOnClickListener {
            val range = binding.addressRange.text.toString().trim()
            prefs.edit().putString("last_range", range).apply()
            startScan(range, auto = false)
        }
        binding.stopScan.setOnClickListener { scanJob?.cancel() }
        if (editedDevice == null) startScan("") else startScan(editedDevice!!.ip, auto = false)
    }

    private fun startScan(input: String, auto: Boolean = true) {
        if (scanJob?.isCompleted == false) return
        scanJob = scope.launch {
            setRunning(true)
            binding.networkInfo.text = ""
            binding.scanStatus.tag = null
            binding.scanStatus.setText(R.string.selecting_network)
            binding.scanCounts.text = ""
            binding.scanHint.isVisible = false
            binding.scanProgress.progress = 0
            adapter.submitList(emptyList())
            var checked = 0
            var networkChanged = false
            alternatives = mutableListOf()
            val devices = mutableListOf<DevListItem>()
            var unregister: (() -> Unit)? = null
            var vpn = false
            try {
                val manager = getSystemService(CONNECTIVITY_SERVICE) as ConnectivityManager
                val route = withContext(Dispatchers.IO) { controllerRoute(manager) }
                val local = route.local
                vpn = route.vpn != null
                route.prepareSystemRouting(manager)
                android.util.Log.i("McLightingScan", "Selected=${local?.network}, " +
                    "capabilities=${local?.let { manager.getNetworkCapabilities(it.network) }}, " +
                    "link=${local?.let { manager.getLinkProperties(it.network) }}, VPN=$vpn")
                binding.networkInfo.text = local?.let {
                    val ssid = if (android.os.Build.VERSION.SDK_INT >= 29) {
                        (manager.getNetworkCapabilities(it.network)?.transportInfo as? android.net.wifi.WifiInfo)
                            ?.ssid?.trim('"')?.takeUnless { name -> name.isBlank() || name == "<unknown ssid>" }
                    } else null
                    val label = ssid ?: getString(if (it.label == "Wi-Fi") R.string.network_wifi else R.string.network_ethernet)
                    getString(R.string.scan_network, label, "${formatIpv4(it.ip)}/${it.prefix}")
                } ?: getString(R.string.network_unavailable)
                val emulatorHost = BuildConfig.DEBUG && input == "10.0.2.2:8765"
                require(auto || input.isNotEmpty()) { getString(R.string.scan_enter_address) }
                val saved = store.devices()
                adapter.details = { device ->
                    if (saved.any { it.sameDevice(device) }) R.string.saved else null
                }
                val priority = if (auto && local != null) priorityPhases(
                    local.hosts, local.ip, store.last()?.ip, saved.map { it.ip }, local.gateway
                ) else emptyList()
                val preferred = priority.flatten()
                val range = if (emulatorHost) listOf(input) else addresses(input, route)
                val remaining = range.filterNot { it in preferred }.take(MAX_ADDRESSES - preferred.size)
                val targets = preferred + remaining
                if (!emulatorHost) {
                    val currentJob = coroutineContext.job
                    val request = controllerNetworkRequest()
                    val handler = android.os.Handler(mainLooper)
                    val callback = object : ConnectivityManager.NetworkCallback() {
                        private fun recheck() {
                            handler.post {
                                if (currentJob.isActive && !route.isCurrent(manager)) {
                                    networkChanged = true
                                    currentJob.cancel()
                                }
                            }
                        }
                        override fun onAvailable(network: android.net.Network) = recheck()
                        override fun onLost(network: android.net.Network) = recheck()
                        override fun onLinkPropertiesChanged(network: android.net.Network, properties: android.net.LinkProperties) = recheck()
                        override fun onCapabilitiesChanged(network: android.net.Network, capabilities: android.net.NetworkCapabilities) = recheck()
                    }
                    manager.registerNetworkCallback(request, callback)
                    unregister = { manager.unregisterNetworkCallback(callback) }
                    if (!route.isCurrent(manager)) {
                        networkChanged = true
                        throw CancellationException()
                    }
                }
                binding.scanHint.isVisible = auto && local != null &&
                    local.hosts.last - local.hosts.first > targets.size
                binding.scanHint.setText(R.string.scan_partial)
                val factory = if (!emulatorHost) route.socketNetwork?.socketFactory else null
                if (factory != null) {
                    withContext(Dispatchers.IO) { factory.createSocket().close() }
                }
                val client = route.client(manager)
                val started = SystemClock.elapsedRealtime()
                binding.scanProgress.max = targets.size
                fun render(state: Int) {
                    if (binding.scanStatus.tag != state) {
                        binding.scanStatus.setText(state)
                        binding.scanStatus.tag = state
                    }
                    binding.scanCounts.text = getString(R.string.scan_count, checked, targets.size, devices.size)
                }
                render(R.string.scan_searching)
                val failures = mutableMapOf<ProbeFailure, Int>()
                val scanner = ScannerDevice(client) { message, error ->
                    if (error == null) android.util.Log.d("McLightingScan", message)
                    else android.util.Log.d("McLightingScan", message, error)
                }
                suspend fun phase(state: Int, addresses: List<String>) {
                    if (addresses.isEmpty()) return
                    render(state)
                    val routedManualAddress = vpn && !auto && parseIpv4(input)?.let {
                        local?.hosts?.contains(it) != true
                    } == true
                    scanner.scan(addresses, discoveryOnly = routedManualAddress, onFailure = { failure ->
                        failures[failure] = (failures[failure] ?: 0) + 1
                    }) { device ->
                        checked++
                        if (device != null) {
                            if (alternatives.isEmpty()) {
                                android.util.Log.i("McLightingScan",
                                    "First result: ${SystemClock.elapsedRealtime() - started} ms")
                            }
                            alternatives.add(device)
                            val existing = devices.indexOfFirst { it.sameDevice(device) }
                            if (existing < 0) devices.add(device)
                            else if (saved.any { it.sameDevice(device) && it.ip == device.ip })
                                devices[existing] = device
                            adapter.submitList(devices.toList())
                        }
                        binding.scanProgress.progress = checked
                        render(state)
                    }
                }
                val stages = listOf(R.string.scan_last, R.string.scan_saved, R.string.scan_gateway)
                for ((index, addresses) in priority.withIndex()) phase(stages[index], addresses)
                phase(R.string.scan_subnet, remaining)
                if (!route.isCurrent(manager)) {
                    networkChanged = true
                    throw CancellationException()
                }
                val unique = alternatives.filter { result ->
                    alternatives.count { it.sameDevice(result) } == 1
                }
                val updated = unique.fold(store.devices()) { list, device -> list.withObservation(device, add = false) }
                if (editedDevice == null && updated != store.devices()) store.save(updated)
                android.util.Log.i("McLightingScan", "Finished in ${SystemClock.elapsedRealtime() - started} ms: $failures")
                render(when {
                    devices.isNotEmpty() -> R.string.scan_done
                    !auto && failures.containsKey(ProbeFailure.AUTHORIZATION) -> R.string.awaiting_auth
                    !auto && failures.containsKey(ProbeFailure.TIMEOUT) -> if (vpn) R.string.scan_vpn_timeout else R.string.issue_timeout
                    vpn && (failures.containsKey(ProbeFailure.NETWORK) || failures.containsKey(ProbeFailure.TIMEOUT)) ->
                        R.string.scan_vpn_unreachable
                    failures[ProbeFailure.NETWORK] == targets.size -> R.string.issue_network
                    else -> R.string.scan_empty
                })
            } catch (e: CancellationException) {
                binding.scanStatus.setText(if (networkChanged) R.string.scan_network_changed else R.string.scan_stopped)
                throw e
            } catch (e: IllegalArgumentException) {
                binding.scanStatus.text = e.message ?: getString(R.string.scan_invalid_range)
            } catch (e: java.io.IOException) {
                android.util.Log.w("McLightingScan", "Unable to bind to the selected network", e)
                binding.scanStatus.setText(if (vpn) R.string.scan_vpn_unreachable else R.string.issue_route)
            } catch (_: SecurityException) {
                binding.scanStatus.setText(R.string.issue_route)
            } finally {
                unregister?.invoke()
                setRunning(false)
            }
        }
    }

    private fun addresses(input: String, route: ControllerRoute): List<String> {
        val local = route.local
        val address = parseIpv4(input)
        if (route.vpn != null && address != null && route.allowsAddress(address))
            return listOf(formatIpv4(address))
        require(local != null) {
            getString(if (route.vpn != null && input.isEmpty()) R.string.scan_vpn_manual else R.string.issue_route_hint)
        }
        val hosts = local.hosts
        val range = if (input.isEmpty()) hosts else {
            val parts = input.split('-', limit = 2)
            val first = parseIpv4(parts.first().trim())
            val last = parseIpv4(parts.last().trim())
            require(first != null && last != null && first <= last) {
                getString(R.string.scan_invalid_range)
            }
            require(first in hosts && last in hosts) { getString(R.string.scan_wrong_subnet) }
            require(last - first < MAX_ADDRESSES) { getString(R.string.scan_range_limit, MAX_ADDRESSES) }
            first..last
        }
        return range.asSequence().filter { it != local.ip }.take(MAX_ADDRESSES)
            .map(::formatIpv4).toList().also {
                require(it.isNotEmpty()) { getString(R.string.scan_no_hosts) }
            }
    }

    private fun setRunning(running: Boolean) {
        binding.scanAgain.isVisible = !running
        binding.scanRange.isEnabled = !running
        binding.stopScan.isVisible = running
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    override fun onClick(item: DevListItem) {
        val original = editedDevice
        if (original?.deviceId != null && !original.sameDevice(item)) {
            android.widget.Toast.makeText(this, R.string.choose_same_device, android.widget.Toast.LENGTH_LONG).show()
            return
        }
        scanJob?.cancel()
        val choices = alternatives.filter { it.sameDevice(item) }
        if (choices.size > 1) {
            MaterialAlertDialogBuilder(this).setTitle(R.string.choose_address)
                .setItems(choices.map { it.ip }.toTypedArray()) { _, index -> select(choices[index]) }
                .show()
        } else select(item)
    }

    private fun select(item: DevListItem) {
        setResult(RESULT_OK, Intent().putExtra(DEVICE_KEY, item).putExtra(EDIT_DEVICE, editedDevice))
        finish()
    }

    companion object {
        const val DEVICE_KEY = "device_key"
        const val EDIT_DEVICE = "edit_device"
        private const val MAX_ADDRESSES = 256
    }
}
