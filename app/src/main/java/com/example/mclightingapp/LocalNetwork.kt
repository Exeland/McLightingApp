package com.example.mclightingapp

import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.LinkProperties
import android.net.NetworkRequest
import android.os.Build
import okhttp3.OkHttpClient
import java.net.Inet4Address

internal data class LocalNetwork(val network: Network, val ip: Long, val prefix: Int, val label: String, val gateway: Long?) {
    val hosts get() = hostRange(ip, prefix)
}

internal fun isLocalTransport(wifi: Boolean, ethernet: Boolean, mobile: Boolean, vpn: Boolean) =
    (wifi || ethernet) && !mobile && !vpn

internal fun selectLocalNetwork(manager: ConnectivityManager): LocalNetwork? =
    manager.allNetworks.mapNotNull { network ->
        val caps = manager.getNetworkCapabilities(network) ?: return@mapNotNull null
        val wifi = caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
        if (!isLocalTransport(
                wifi, caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET),
                caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR),
                caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN) ||
                    !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
            )) return@mapNotNull null
        val properties = manager.getLinkProperties(network) ?: return@mapNotNull null
        val link = properties.linkAddresses.firstOrNull {
            val address = it.address
            address is Inet4Address && !address.isLoopbackAddress && !address.isAnyLocalAddress &&
                !address.isMulticastAddress && !address.isLinkLocalAddress && it.prefixLength in 1..32
        } ?: return@mapNotNull null
        val ip = parseIpv4(link.address.hostAddress.orEmpty()) ?: return@mapNotNull null
        val gateway = properties.routes.firstOrNull {
            it.isDefaultRoute && it.gateway is Inet4Address
        }?.gateway?.hostAddress?.let(::parseIpv4)
        LocalNetwork(network, ip, link.prefixLength, if (wifi) "Wi-Fi" else "Ethernet", gateway)
    }.sortedBy { it.label != "Wi-Fi" }.firstOrNull()

internal fun activeControllerVpn(manager: ConnectivityManager): Network? {
    val active = if (Build.VERSION.SDK_INT >= 23) manager.activeNetwork else null
    // The currently bound physical network can hide the system default from callers.
    return sequenceOf(active).filterNotNull().plus(manager.allNetworks.asSequence()).firstOrNull {
        manager.getNetworkCapabilities(it)?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true
    }
}

internal fun <T> controllerSocketNetwork(physical: T?, vpnActive: Boolean): T? =
    if (vpnActive) null else physical

internal fun controllerAddressAllowed(ip: Long, localIp: Long?, localHosts: LongRange?, vpn: Boolean): Boolean {
    if (ip == localIp) return false
    if (localHosts?.contains(ip) == true) return true
    // Only explicit addresses may use this path. Discovery ranges always come from LocalNetwork.
    return vpn && (ip ushr 24 == 10L || ip ushr 20 == 0xAC1L ||
        ip ushr 16 == 0xC0A8L || ip ushr 16 == 0xA9FEL)
}

internal data class ControllerRoute(val local: LocalNetwork?, val vpn: Network?, val vpnLink: LinkProperties?) {
    val available: Boolean get() = local != null || vpn != null
    val socketNetwork: Network? get() = controllerSocketNetwork(local?.network, vpn != null)

    fun allowsAddress(ip: Long) = controllerAddressAllowed(ip, local?.ip, local?.hosts, vpn != null)

    fun client(manager: ConnectivityManager, requireBinding: Boolean = false): OkHttpClient =
        OkHttpClient.Builder().apply {
            retryOnConnectionFailure(false)
            socketNetwork?.let { socketFactory(it.socketFactory) }
            addInterceptor { chain ->
                if (!isCurrent(manager, requireBinding)) throw SessionException(SessionFailure.ROUTE)
                chain.proceed(chain.request())
            }
        }.build()

    fun isCurrent(manager: ConnectivityManager, requireBinding: Boolean = false): Boolean =
        this == controllerRoute(manager) &&
            (!(requireBinding || vpn != null) || processNetwork(manager) == socketNetwork)
}

internal fun controllerRoute(manager: ConnectivityManager): ControllerRoute {
    val local = selectLocalNetwork(manager)
    val vpn = activeControllerVpn(manager)
    return ControllerRoute(local, vpn, vpn?.let(manager::getLinkProperties))
}

internal fun controllerNetworkRequest(): NetworkRequest = NetworkRequest.Builder()
    .removeCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
    .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
    .addTransportType(NetworkCapabilities.TRANSPORT_ETHERNET)
    .addTransportType(NetworkCapabilities.TRANSPORT_VPN)
    .build()

@Suppress("DEPRECATION")
internal fun processNetwork(manager: ConnectivityManager): Network? =
    if (Build.VERSION.SDK_INT >= 23) manager.boundNetworkForProcess
    else ConnectivityManager.getProcessDefaultNetwork()

@Suppress("DEPRECATION")
internal fun bindControllerProcess(manager: ConnectivityManager, network: Network?): Boolean =
    if (Build.VERSION.SDK_INT >= 23) manager.bindProcessToNetwork(network)
    else ConnectivityManager.setProcessDefaultNetwork(network)

internal fun ControllerRoute.prepareSystemRouting(manager: ConnectivityManager) {
    if (vpn != null && processNetwork(manager) != null && !bindControllerProcess(manager, null))
        throw SessionException(SessionFailure.ROUTE)
}

internal fun parseIpv4(input: String): Long? {
    val parts = input.split('.')
    if (parts.size != 4) return null
    var ip = 0L
    for (part in parts) {
        if (part.length !in 1..3 || part.any { it !in '0'..'9' }) return null
        val octet = part.toInt()
        if (octet !in 0..255) return null
        ip = (ip shl 8) or octet.toLong()
    }
    return ip
}

internal fun formatIpv4(ip: Long) =
    listOf(24, 16, 8, 0).joinToString(".") { ((ip shr it) and 255).toString() }

internal fun hostRange(ip: Long, prefix: Int): LongRange {
    require(prefix in 0..32)
    val size = 1L shl (32 - prefix)
    val start = ip and (size - 1).inv()
    val edge = if (prefix < 31) 1 else 0
    return (start + edge)..(start + size - 1 - edge)
}


internal fun priorityPhases(
    hosts: LongRange, own: Long, last: String?, saved: List<String>, gateway: Long?
): List<List<String>> {
    val seen = mutableSetOf<Long>()
    return listOf(
        listOfNotNull(last?.trimStart('/')?.let(::parseIpv4)),
        saved.mapNotNull { parseIpv4(it.trimStart('/')) }.take(254),
        listOfNotNull(gateway)
    ).map { group ->
        group.filter { it in hosts && it != own && seen.add(it) }.map(::formatIpv4)
    }
}
