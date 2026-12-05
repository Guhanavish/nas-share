package com.nas.app.server

import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkAddress
import android.os.Build
import java.net.Inet4Address
import java.net.NetworkInterface

/**
 * Finds the LAN address this device is reachable on.
 *
 * A phone can have several addresses at once (Wi-Fi, Ethernet on TV, VPN,
 * hotspot). We prefer the address of the *active* network so the address we
 * show in the UI is the one other devices on that network can actually open.
 */
object LocalIp {

    fun current(context: Context): String? {
        // Modern API: read the address of the network Android is actually using.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            try {
                val manager = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
                val properties = manager.activeNetwork?.let { manager.getLinkProperties(it) }
                val addresses: List<Inet4Address> = properties?.linkAddresses
                    ?.map { la: LinkAddress -> la.address }
                    ?.filterIsInstance<Inet4Address>()
                    .orEmpty()

                addresses.firstOrNull { it.isSiteLocalAddress && !it.isLoopbackAddress }?.hostAddress
                    ?.let { return it }
                addresses.firstOrNull { !it.isLoopbackAddress && !it.isLinkLocalAddress }?.hostAddress
                    ?.let { return it }
            } catch (_: Exception) {
                // Fall through to interface enumeration.
            }
        }

        // Fallback that also covers older Android versions and TVs on Ethernet.
        return try {
            val candidates = NetworkInterface.getNetworkInterfaces().toList()
                .filter { it.isUp && !it.isLoopback && !it.isVirtual }
                .flatMap { it.inetAddresses.toList() }
                .filterIsInstance<Inet4Address>()
                .filter { !it.isLoopbackAddress && !it.isLinkLocalAddress }

            candidates.firstOrNull { it.isSiteLocalAddress }?.hostAddress
                ?: candidates.firstOrNull()?.hostAddress
        } catch (_: Exception) {
            null
        }
    }

    fun webDavUrl(context: Context): String {
        val ip = current(context) ?: return "No LAN address"
        return "http://$ip:8743/dav/"
    }
}
