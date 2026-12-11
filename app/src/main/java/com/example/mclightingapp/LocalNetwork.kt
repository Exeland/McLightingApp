package com.example.mclightingapp

import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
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