package com.yaa3327.httpfs

import android.content.Context
import android.net.wifi.WifiManager
import android.os.Build
import java.net.Inet4Address
import java.net.NetworkInterface

object NetUtil {

    fun localIps(): List<String> {
        val out = ArrayList<String>()
        try {
            val ifaces = NetworkInterface.getNetworkInterfaces()
            for (iface in ifaces) {
                if (!iface.isUp || iface.isLoopback) continue
                val name = iface.name ?: ""
                if (name.startsWith("rmnet") || name.startsWith("dummy") || name.startsWith("p2p")) continue
                for (addr in iface.inetAddresses) {
                    if (addr is Inet4Address && !addr.isLoopbackAddress) {
                        val ip = addr.hostAddress ?: continue
                        if (ip.startsWith("169.254")) continue
                        out.add(ip + "|" + name)
                    }
                }
            }
        } catch (e: Exception) {
        }
        out.sortBy { if (it.endsWith("|wlan0")) 0 else if (it.contains("ap")) 1 else 2 }
        return out
    }

    fun primaryIp(): String = localIps().firstOrNull()?.substringBefore('|') ?: "127.0.0.1"

    fun ipByIface(): List<Pair<String, String>> = localIps().map { it.substringBefore('|') to it.substringAfter('|') }

    fun deviceName(): String {
        var n = (Build.MODEL ?: "android").trim()
        if (n.isEmpty()) n = "android"
        return n.replace(Regex("[^A-Za-z0-9_-]"), "-").lowercase()
    }

    fun multicastLock(ctx: Context): WifiManager.MulticastLock? {
        return try {
            val wm = ctx.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
            val lock = wm.createMulticastLock("httpfs-mdns")
            lock.setReferenceCounted(true)
            lock.acquire()
            lock
        } catch (e: Exception) {
            null
        }
    }
}
