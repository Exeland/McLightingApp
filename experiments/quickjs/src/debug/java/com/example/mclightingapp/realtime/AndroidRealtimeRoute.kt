package com.example.mclightingapp.realtime

import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.widget.Toast
import com.example.mclightingapp.*
import kotlinx.coroutines.sync.Mutex
import okhttp3.HttpUrl
import java.util.concurrent.atomic.AtomicBoolean

internal const val REALTIME_TAG = "RealtimeControlTest"
internal val realtimeOwner = Mutex()

internal class AndroidRealtimeRoute(
    val client: RealtimeControlClient, private val release: () -> Unit
) : AutoCloseable {
    override fun close() = release()
}

internal fun openRealtimeRoute(
    context: Context, rate: Int, expectedDevice: Pair<String, String>? = null,
    onActive: () -> Unit = {}, onStopping: (RealtimeControlClient.End) -> Unit = {},
    showModulationDiagnostics: Boolean = false
): AndroidRealtimeRoute? {
    val pending = AtomicBoolean(false)
    val transportRef = java.util.concurrent.atomic.AtomicReference<okhttp3.OkHttpClient>()
    fun cancelHttp() {
        pending.set(true)
        transportRef.get()?.let {
            it.dispatcher().cancelAll()
            it.connectionPool().evictAll()
        }
    }
    val selected = openSelectedRealtimeRoute(context, expectedDevice, ::cancelHttp) ?: return null
    val manager = selected.manager
    val transport = selected.route.client(manager)
    transportRef.set(transport)
    if (pending.get()) cancelHttp()
    val client = RealtimeControlClient(
        HttpUrl.Builder().scheme("http").host(formatIpv4(selected.address)).build(), selected.id, transport,
        routeCurrent = selected.current,
        rateHz = rate, nowMs = SystemClock::elapsedRealtime,
        onActive = onActive, onStopping = onStopping,
        reportRequest = {
            if (it.outcome != RealtimeRequestTrace.Outcome.COMPLETED) {
                Log.i(REALTIME_TAG, it.toString())
                if (showModulationDiagnostics &&
                    (it.operation != RealtimeRequestTrace.Operation.CLOSE || LocalModulationStatus.request.isEmpty())) {
                    LocalModulationStatus.request(it)
                }
            }
        },
        report = { diagnostics ->
            Log.i(REALTIME_TAG, diagnostics.toString())
            if (showModulationDiagnostics) LocalModulationStatus.transport(diagnostics)
            val vpn = activeControllerVpn(manager) != null
            val message = when (diagnostics.end) {
                RealtimeControlClient.End.TIMEOUT -> if (vpn) R.string.scan_vpn_timeout else R.string.issue_timeout
                RealtimeControlClient.End.NETWORK, RealtimeControlClient.End.ROUTE_CHANGED ->
                    if (vpn) R.string.scan_vpn_unreachable else R.string.issue_network
                RealtimeControlClient.End.AUTHORIZATION -> R.string.password_rejected
                RealtimeControlClient.End.IDENTITY -> R.string.issue_identity
                else -> null
            }
            if (message != null) Handler(Looper.getMainLooper()).post {
                Toast.makeText(context.applicationContext, message, Toast.LENGTH_LONG).show()
            }
        }
    )

    return AndroidRealtimeRoute(client, selected::close)
}

internal class SelectedRealtimeRoute(
    val manager: ConnectivityManager, val route: ControllerRoute, val address: Long, val id: String,
    val current: () -> Boolean, val cachedCurrent: () -> Boolean, private val release: () -> Unit
) : AutoCloseable {
    override fun close() = release()
}

internal fun openSelectedRealtimeRoute(
    context: Context, expectedDevice: Pair<String, String>?, onInvalidate: () -> Unit
): SelectedRealtimeRoute? {
    val store = DeviceStore(context)
    val manager = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
    val device = store.last()
    val route = controllerRoute(manager)
    val address = device?.ip?.let(::parseIpv4)
    val id = device?.deviceId
    if (device == null || id == null || (expectedDevice != null && expectedDevice != (id to device.ip)) ||
        address == null || !route.allowsAddress(address)
    ) {
        Log.i(REALTIME_TAG, "end=NO_SELECTED_LOCAL_CONTROLLER")
        return null
    }
    try {
        route.prepareSystemRouting(manager)
    } catch (e: SessionException) {
        Log.i(REALTIME_TAG, "end=ROUTE_UNAVAILABLE")
        return null
    }

    val valid = AtomicBoolean(true)
    fun invalidate() {
        if (!valid.getAndSet(false)) return
        onInvalidate()
    }
    val callback = object : ConnectivityManager.NetworkCallback() {
        private fun recheck() {
            if (!route.isCurrent(manager)) invalidate()
        }
        override fun onAvailable(network: Network) = recheck()
        override fun onLost(network: Network) {
            if (network == route.socketNetwork || network == route.vpn) invalidate() else recheck()
        }
        override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) = recheck()
        override fun onLinkPropertiesChanged(network: Network, properties: LinkProperties) = recheck()
    }
    try {
        manager.registerNetworkCallback(controllerNetworkRequest(), callback)
    } catch (e: RuntimeException) {
        invalidate()
        Log.i(REALTIME_TAG, "end=ROUTE_OBSERVER_UNAVAILABLE")
        return null
    }
    val prefs = context.getSharedPreferences(com.example.mclightingapp.WiFiConstants.SAVED_DEVICE_PREFERENCES,
        Context.MODE_PRIVATE)
    fun sameDevice(): Boolean = store.last()?.let { it.deviceId == id && it.ip == device.ip } == true
    val selection = android.content.SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if ((key == null || key == com.example.mclightingapp.WiFiConstants.LAST_DEVICE) && !sameDevice())
            invalidate()
    }
    prefs.registerOnSharedPreferenceChangeListener(selection)
    if (!sameDevice() || !route.isCurrent(manager)) invalidate()
    return SelectedRealtimeRoute(manager, route, address, id, {
        valid.get() && sameDevice() && route.isCurrent(manager)
    }, valid::get) {
        invalidate()
        prefs.unregisterOnSharedPreferenceChangeListener(selection)
        manager.unregisterNetworkCallback(callback)
    }
}

