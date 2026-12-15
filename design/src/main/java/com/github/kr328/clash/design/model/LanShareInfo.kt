package com.github.kr328.clash.design.model

import com.github.kr328.clash.service.data.LanDeviceStat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.net.Inet4Address
import java.net.NetworkInterface

enum class LanInterfaceType(val priority: Int) {
    Hotspot(0),
    UsbTethering(1),
    Bluetooth(2),
    Wifi(3),
    Other(4),
}

data class LanEndpoint(
    val interfaceName: String,
    val ip: String,
    val type: LanInterfaceType,
)

data class LanShareState(
    val allowLan: Boolean,
    val port: Int,
    val portLabelType: PortType,
    val bindAddress: String?,
    val authEnabled: Boolean = false,
    val authUsername: String = "",
    val authPassword: String = "",
    val bypassPrivateNetwork: Boolean,
    val clashRunning: Boolean,
    val endpoints: List<LanEndpoint>,
    val devices: List<LanDeviceStat> = emptyList(),
    val lanTodayUpload: Long = 0L,
    val lanTodayDownload: Long = 0L,
    val lanTotalUpload: Long = 0L,
    val lanTotalDownload: Long = 0L,
    val lanActiveDeviceCount: Int = 0,
    val lanDeviceCount: Int = 0,
) {
    enum class PortType {
        Mixed,
        Http,
        Socks,
        Default,
    }

    val preferredEndpoint: LanEndpoint?
        get() = endpoints.firstOrNull()

    val lanTodayTotal: Long
        get() = lanTodayUpload + lanTodayDownload

    val lanTotalBytes: Long
        get() = lanTotalUpload + lanTotalDownload
}

object LanNetworkDetector {
    private val ignoredPrefixes = listOf(
        "lo",
        "tun",
        "tap",
        "rmnet",
        "ccmni",
        "p2p",
        "dummy",
        "v4-",
        "clat",
        "ip_vti",
        "sit",
        "gre",
        "epdg",
        "ims",
        "r_rmnet",
    )

    suspend fun detectEndpoints(): List<LanEndpoint> = withContext(Dispatchers.IO) {
        val result = ArrayList<LanEndpoint>()
        runCatching {
            val interfaces = NetworkInterface.getNetworkInterfaces() ?: return@runCatching
            while (interfaces.hasMoreElements()) {
                val nif = interfaces.nextElement()
                val name = nif.name?.lowercase() ?: continue
                if (ignoredPrefixes.any { name.startsWith(it) }) continue
                val isUp = runCatching { nif.isUp }.getOrDefault(false)
                val isLoopback = runCatching { nif.isLoopback }.getOrDefault(true)
                if (!isUp || isLoopback) continue

                val addrs = nif.inetAddresses
                while (addrs.hasMoreElements()) {
                    val addr = addrs.nextElement()
                    if (addr !is Inet4Address) continue
                    if (addr.isLoopbackAddress || addr.isLinkLocalAddress || addr.isMulticastAddress) continue
                    val ip = addr.hostAddress ?: continue
                    if (!isPrivateIpv4(ip)) continue

                    val type = classify(name, ip)
                    result.add(LanEndpoint(nif.name, ip, type))
                }
            }
        }
        result
            .distinctBy { it.ip }
            .sortedWith(compareBy<LanEndpoint> { it.type.priority }.thenBy { it.interfaceName })
    }

    private fun isPrivateIpv4(ip: String): Boolean {
        if (ip.startsWith("192.168.")) return true
        if (ip.startsWith("10.")) return true
        if (ip.startsWith("172.")) {
            val second = ip.split('.').getOrNull(1)?.toIntOrNull() ?: return false
            return second in 16..31
        }
        return false
    }

    private fun classify(lowerName: String, ip: String): LanInterfaceType {
        return when {
            lowerName.startsWith("ap") ||
                lowerName.startsWith("softap") ||
                lowerName.startsWith("swlan") ||
                lowerName.startsWith("wl0.") ||
                (lowerName.startsWith("wlan") && lowerName != "wlan0") ||
                ip.startsWith("192.168.43.") ||
                ip.startsWith("192.168.137.") -> LanInterfaceType.Hotspot

            lowerName.startsWith("rndis") ||
                lowerName.startsWith("usb") ||
                lowerName.startsWith("ncm") -> LanInterfaceType.UsbTethering

            lowerName.startsWith("bt-pan") ||
                lowerName.startsWith("bnep") -> LanInterfaceType.Bluetooth

            lowerName.startsWith("wlan") ||
                lowerName.startsWith("eth") ||
                lowerName.startsWith("en") -> LanInterfaceType.Wifi

            else -> LanInterfaceType.Other
        }
    }
}
