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
import com.example.mclightingapp.audiocore.R
import kotlinx.coroutines.sync.Mutex
import okhttp3.HttpUrl
import java.util.concurrent.atomic.AtomicBoolean

const val REALTIME_TAG = "RealtimeControlTest"
val realtimeOwner = Mutex()

class AndroidRealtimeRoute(
    val client: RealtimeControlClient, private val release: () -> Unit
) : AutoCloseable {
    override fun close() = release()
}

fun openRealtimeRoute(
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
    val selected = openSelectedRealtimeRoute(context, expectedDevice, onInvalidate = ::cancelHttp) ?: return null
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
                RealtimeControlClient.End.TIMEOUT -> if (vpn) R.string.audio_scan_vpn_timeout else R.string.audio_issue_timeout
                RealtimeControlClient.End.NETWORK, RealtimeControlClient.End.ROUTE_CHANGED ->
                    if (vpn) R.string.audio_scan_vpn_unreachable else R.string.audio_issue_network
                RealtimeControlClient.End.AUTHORIZATION -> R.string.audio_password_rejected
                RealtimeControlClient.End.IDENTITY -> R.string.audio_issue_identity
                else -> null
            }
            if (message != null) Handler(Looper.getMainLooper()).post {
                Toast.makeText(context.applicationContext, message, Toast.LENGTH_LONG).show()
            }
        }
    )

    return AndroidRealtimeRoute(client) {
        selected.close()
        cancelHttp()
    }
}

internal class SelectedRealtimeRoute(
    val manager: ConnectivityManager, val route: ControllerRoute, val address: Long, val id: String,
    val current: () -> Boolean, val cachedCurrent: () -> Boolean,
    val invalidation: () -> String?, private val release: () -> Unit
) : AutoCloseable {
    override fun close() = release()
}

internal class RealtimeRouteObservation {
    private enum class State(val reason: String? = null) {
        ACTIVE, RELEASED, ROUTE_CHANGED("Controller route changed"), SELECTION_CHANGED("Controller selection changed")
    }

    private val state = java.util.concurrent.atomic.AtomicReference(State.ACTIVE)
    fun current() = state.get() == State.ACTIVE
    fun invalidation() = state.get().reason
    fun invalidate(routeChanged: Boolean) = state.compareAndSet(
        State.ACTIVE, if (routeChanged) State.ROUTE_CHANGED else State.SELECTION_CHANGED
    )
    fun release() {
        state.compareAndSet(State.ACTIVE, State.RELEASED)
    }
}

internal fun openSelectedRealtimeRoute(
    context: Context, expectedDevice: Pair<String, String>?,
    savedTargets: List<Pair<String, String>>? = null, subnetBroadcast: Boolean = false, onInvalidate: () -> Unit
): SelectedRealtimeRoute? {
    val store = DeviceStore(context)
    val manager = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
    val device = if (subnetBroadcast) null else if (savedTargets == null) store.last()
        else store.devices().firstOrNull { (it.deviceId to it.ip) == expectedDevice }
    val route = controllerRoute(manager)
    val address = if (subnetBroadcast) route.local
        ?.takeIf { route.vpn == null && it.prefix < 31 }?.let { it.hosts.last + 1 }
        else device?.ip?.let(::parseIpv4)
    val id = if (subnetBroadcast) "" else device?.deviceId
    if (address == null || id == null || (!subnetBroadcast &&
            (!route.allowsAddress(address) || (expectedDevice != null && expectedDevice != (id to device?.ip))))) {
        Log.i(REALTIME_TAG, "end=NO_SELECTED_LOCAL_CONTROLLER")
        return null
    }
    try {
        route.prepareSystemRouting(manager)
    } catch (e: SessionException) {
        Log.i(REALTIME_TAG, "end=ROUTE_UNAVAILABLE")
        return null
    }

    val observation = RealtimeRouteObservation()
    fun invalidate(event: String, routeChanged: Boolean = true) {
        if (!observation.invalidate(routeChanged)) return
        Log.i(REALTIME_TAG, "Route invalidated event=$event reason=${observation.invalidation()} " +
            "elapsedMs=${SystemClock.elapsedRealtime()}")
        onInvalidate()
    }
    val callback = object : ConnectivityManager.NetworkCallback() {
        private fun recheck(event: String) {
            if (!route.isCurrent(manager)) invalidate(event)
        }
        override fun onAvailable(network: Network) = recheck("available")
        override fun onLost(network: Network) {
            if (network == route.socketNetwork || network == route.vpn)
                invalidate("selected-network-lost") else recheck("other-network-lost")
        }
        override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) = recheck("capabilities")
        override fun onLinkPropertiesChanged(network: Network, properties: LinkProperties) = recheck("link-properties")
    }
    try {
        manager.registerNetworkCallback(controllerNetworkRequest(), callback)
    } catch (e: RuntimeException) {
        Log.i(REALTIME_TAG, "end=ROUTE_OBSERVER_UNAVAILABLE")
        return null
    }
    val prefs = context.getSharedPreferences(com.example.mclightingapp.WiFiConstants.SAVED_DEVICE_PREFERENCES,
        Context.MODE_PRIVATE)
    fun sameDevice(): Boolean = if (subnetBroadcast) true else if (savedTargets == null)
        store.last()?.let { it.deviceId == id && it.ip == device?.ip } == true
    else {
        val saved = store.devices().map { it.deviceId to it.ip }.toSet()
        savedTargets.all { it in saved }
    }
    val selection = android.content.SharedPreferences.OnSharedPreferenceChangeListener { _, _ ->
        if (!sameDevice()) invalidate("saved-devices", routeChanged = false)
    }
    prefs.registerOnSharedPreferenceChangeListener(selection)
    fun current(): Boolean {
        if (!observation.current()) return false
        if (!sameDevice()) invalidate("selection-check", routeChanged = false)
        else if (!route.isCurrent(manager)) invalidate("route-check")
        return observation.current()
    }
    current()
    return SelectedRealtimeRoute(manager, route, address, id, ::current, observation::current, observation::invalidation) {
        observation.release()
        prefs.unregisterOnSharedPreferenceChangeListener(selection)
        manager.unregisterNetworkCallback(callback)
    }
}
