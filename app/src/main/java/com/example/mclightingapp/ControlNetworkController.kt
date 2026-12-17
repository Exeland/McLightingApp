package com.example.mclightingapp

import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import okhttp3.OkHttpClient
import java.io.IOException

/** Owns the process route required by WebView. Mutations run on the main thread. */
internal class ControlNetworkController(
    private val manager: ConnectivityManager,
    private val onNetworkLost: () -> Unit
) {
    internal inner class Connection(val route: ControllerRoute) {
        val local get() = route.local
        @Volatile private var valid = true
        val client: OkHttpClient = route.client(manager, requireBinding = true)

        fun isBound(): Boolean = isCurrent()

        fun isCurrent(): Boolean = valid && route.isCurrent(manager, requireBinding = true)

        fun verifySockets() {
            if (!isCurrent()) throw SessionException(SessionFailure.ROUTE)
            try {
                route.socketNetwork?.socketFactory?.createSocket()?.close()
            } catch (e: IOException) {
                Log.w(TAG, "Local socket preflight failed: ${e.javaClass.simpleName}")
                throw SessionException(SessionFailure.ROUTE)
            }
        }

        fun invalidate() {
            valid = false
            client.dispatcher().cancelAll()
            client.connectionPool().evictAll()
        }
    }

    private val main = Handler(Looper.getMainLooper())
    private var callback: ConnectivityManager.NetworkCallback? = null
    private var current: Connection? = null
    private var previousBinding: Network? = null

    fun connect(route: ControllerRoute): Connection {
        owner?.onNetworkLost?.invoke()
        check(current == null && owner == null)
        val latest = controllerRoute(manager)
        latest.prepareSystemRouting(manager)
        if (!route.available || latest != route) throw SessionException(SessionFailure.ROUTE)
        val connection = Connection(route)
        val oldBinding = boundNetwork()
        Log.i(TAG, "Before bind: default=${defaultNetwork()}, selected=${route.socketNetwork}, process=$oldBinding")
        if (!bindControllerProcess(manager, route.socketNetwork)) {
            Log.w(TAG, "Android rejected controller process routing")
            throw SessionException(SessionFailure.ROUTE)
        }
        previousBinding = oldBinding.takeIf { route.vpn == null }
        current = connection
        owner = this
        try {
            val listener = object : ConnectivityManager.NetworkCallback() {
                private fun validate(lost: Boolean = false) {
                    if (!lost && connection.isCurrent()) return
                    connection.invalidate()
                    main.post {
                        if (current === connection) {
                            Log.i(TAG, "Local route changed: default=${defaultNetwork()}, process=${boundNetwork()}")
                            onNetworkLost()
                        }
                    }
                }
                override fun onAvailable(network: Network) = validate()
                override fun onLost(network: Network) = validate(network == route.socketNetwork || network == route.vpn)
                override fun onLinkPropertiesChanged(network: Network, properties: LinkProperties) = validate()
                override fun onCapabilitiesChanged(network: Network, capabilities: NetworkCapabilities) = validate()
            }
            manager.registerNetworkCallback(controllerNetworkRequest(), listener)
            callback = listener
            if (!connection.isCurrent()) throw SessionException(SessionFailure.ROUTE)
            Log.i(TAG, "Controller route: default=${defaultNetwork()}, process=${boundNetwork()}")
            return connection
        } catch (e: Exception) {
            close()
            throw e
        }
    }

    fun close() {
        val connection = current ?: return
        current = null
        connection.invalidate()
        try {
            callback?.let(manager::unregisterNetworkCallback)
        } catch (e: IllegalArgumentException) {
            Log.w(TAG, "Could not unregister local network callback")
        } finally {
            callback = null
            if (owner === this) {
                owner = null
                val restore = previousBinding.takeIf { activeControllerVpn(manager) == null }
                previousBinding = null
                try {
                    if (boundNetwork() == connection.route.socketNetwork && boundNetwork() != restore &&
                        !bindControllerProcess(manager, restore)) {
                        Log.w(TAG, "Android rejected restoration of the previous process binding")
                        if (restore != null && !bindControllerProcess(manager, null))
                            Log.w(TAG, "Android rejected clearing the process binding")
                    }
                    Log.i(TAG, "Released: default=${defaultNetwork()}, process=${boundNetwork()}")
                } catch (_: SecurityException) {
                    Log.w(TAG, "Android denied release of the process binding")
                } catch (_: IllegalStateException) {
                    Log.w(TAG, "Android could not release the process binding")
                }
            }
        }
    }

    @Suppress("DEPRECATION")
    private fun defaultNetwork(): String = if (Build.VERSION.SDK_INT >= 23)
        manager.activeNetwork.toString() else manager.activeNetworkInfo?.typeName.orEmpty()

    private fun boundNetwork(): Network? = processNetwork(manager)

    companion object {
        const val TAG = "McLightingRoute"
        private var owner: ControlNetworkController? = null
    }
}
