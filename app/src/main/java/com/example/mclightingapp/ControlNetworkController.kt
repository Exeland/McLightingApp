package com.example.mclightingapp

import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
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
    internal inner class Connection(val local: LocalNetwork) {
        @Volatile private var valid = true
        val client: OkHttpClient = OkHttpClient.Builder()
            .socketFactory(local.network.socketFactory)
            .build()

        fun isBound(): Boolean = valid && boundNetwork() == local.network

        fun isCurrent(): Boolean = isBound() && selectLocalNetwork(manager) == local

        fun verifySockets() {
            if (!isCurrent()) throw SessionException(SessionFailure.ROUTE)
            try {
                local.network.socketFactory.createSocket().close()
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

    fun connect(local: LocalNetwork): Connection {
        owner?.onNetworkLost?.invoke()
        check(current == null && owner == null)
        val connection = Connection(local)
        val oldBinding = boundNetwork()
        Log.i(TAG, "Before bind: default=${defaultNetwork()}, selected=${local.network}, process=$oldBinding")
        if (!bindProcess(local.network)) {
            Log.w(TAG, "Android rejected process binding to ${local.network}")
            throw SessionException(SessionFailure.ROUTE)
        }
        previousBinding = oldBinding
        current = connection
        owner = this
        try {
            val listener = object : ConnectivityManager.NetworkCallback() {
                private fun validate(lost: Boolean = false) {
                    if (!lost && connection.isCurrent()) return
                    connection.invalidate()
                    main.post {
                        if (current === connection) {
                            Log.i(TAG, "Local route changed: default=${defaultNetwork()}, selected=${local.network}, process=${boundNetwork()}")
                            onNetworkLost()
                        }
                    }
                }
                override fun onLost(network: Network) = validate(network == local.network)
                override fun onLinkPropertiesChanged(network: Network, properties: LinkProperties) = validate()
                override fun onCapabilitiesChanged(network: Network, capabilities: NetworkCapabilities) = validate()
            }
            val localRequest = NetworkRequest.Builder()
                .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
                .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                .addTransportType(NetworkCapabilities.TRANSPORT_ETHERNET).build()
            manager.registerNetworkCallback(localRequest, listener)
            callback = listener
            if (!connection.isCurrent()) throw SessionException(SessionFailure.ROUTE)
            Log.i(TAG, "Bound: default=${defaultNetwork()}, selected=${local.network}, process=${boundNetwork()}")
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
                val restore = previousBinding
                previousBinding = null
                try {
                    if (boundNetwork() == connection.local.network && !bindProcess(restore)) {
                        Log.w(TAG, "Android rejected restoration of the previous process binding")
                        if (restore != null && !bindProcess(null))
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

    @Suppress("DEPRECATION")
    private fun boundNetwork(): Network? = if (Build.VERSION.SDK_INT >= 23)
        manager.boundNetworkForProcess else ConnectivityManager.getProcessDefaultNetwork()

    @Suppress("DEPRECATION")
    private fun bindProcess(network: Network?): Boolean = if (Build.VERSION.SDK_INT >= 23)
        manager.bindProcessToNetwork(network) else ConnectivityManager.setProcessDefaultNetwork(network)

    companion object {
        const val TAG = "McLightingRoute"
        private var owner: ControlNetworkController? = null
    }
}
