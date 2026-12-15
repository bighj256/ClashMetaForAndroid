package com.github.kr328.clash.service.data

import android.os.SystemClock
import java.io.File
import java.util.concurrent.ConcurrentHashMap

data class LanResolvedIdentity(
    val deviceKey: String,
    val macAddress: String,
    val ip: String,
)

/**
 * Resolves a hotspot / LAN client's IPv4 address to its hardware MAC address when exposed
 * by the OS neighbor table (/proc/net/arp or `ip neigh show`), so traffic history and
 * custom names remain stable across DHCP IP changes.
 *
 * On Android 11+ devices where SELinux restricts ARP/neighbor access for non-root apps,
 * gracefully falls back to an `ip:<ip>` key without failing.
 */
object LanClientIdentityResolver {
    private val macRegex = Regex("([0-9a-fA-F]{2}:){5}[0-9a-fA-F]{2}")
    private val ipToMacCache = ConcurrentHashMap<String, String>()

    @Volatile
    private var lastScanElapsedMs: Long = 0L

    private const val RESCAN_INTERVAL_MS = 5_000L

    fun resolve(rawIp: String): LanResolvedIdentity {
        val ip = rawIp.trim()
        if (ip.isEmpty()) {
            return LanResolvedIdentity(
                deviceKey = "shared",
                macAddress = "",
                ip = "",
            )
        }

        val now = SystemClock.elapsedRealtime()
        if (now - lastScanElapsedMs >= RESCAN_INTERVAL_MS || !ipToMacCache.containsKey(ip)) {
            refreshNeighborCache(now)
        }

        val mac = ipToMacCache[ip].orEmpty()
        return if (mac.isNotEmpty()) {
            LanResolvedIdentity(
                deviceKey = "mac:${mac.lowercase()}",
                macAddress = mac.uppercase(),
                ip = ip,
            )
        } else {
            LanResolvedIdentity(
                deviceKey = "ip:$ip",
                macAddress = "",
                ip = ip,
            )
        }
    }

    @Synchronized
    private fun refreshNeighborCache(nowElapsedMs: Long) {
        if (nowElapsedMs - lastScanElapsedMs < 1_500L) return
        lastScanElapsedMs = nowElapsedMs

        val found = HashMap<String, String>()

        // Strategy 1: /proc/net/arp
        runCatching {
            val arpFile = File("/proc/net/arp")
            if (arpFile.exists() && arpFile.canRead()) {
                arpFile.forEachLine { line ->
                    val cols = line.trim().split(Regex("\\s+"))
                    if (cols.size >= 4) {
                        val ip = cols[0]
                        val mac = cols[3]
                        if (isValidMac(mac) && isIpLike(ip)) {
                            found[ip] = mac.uppercase()
                        }
                    }
                }
            }
        }

        // Strategy 2: `ip neigh show`
        if (found.isEmpty()) {
            runCatching {
                val proc = ProcessBuilder("ip", "neigh", "show")
                    .redirectErrorStream(true)
                    .start()
                val lines = proc.inputStream.bufferedReader().use { it.readLines() }
                proc.waitFor()
                for (line in lines) {
                    val cols = line.trim().split(Regex("\\s+"))
                    if (cols.isEmpty()) continue
                    val ip = cols[0]
                    if (!isIpLike(ip)) continue
                    val lladdrIdx = cols.indexOf("lladdr")
                    val mac = if (lladdrIdx >= 0 && lladdrIdx + 1 < cols.size) {
                        cols[lladdrIdx + 1]
                    } else {
                        macRegex.find(line)?.value.orEmpty()
                    }
                    if (isValidMac(mac)) {
                        found[ip] = mac.uppercase()
                    }
                }
            }
        }

        if (found.isNotEmpty()) {
            ipToMacCache.putAll(found)
        }
    }

    private fun isValidMac(mac: String): Boolean {
        if (!macRegex.matches(mac)) return false
        return !mac.equals("00:00:00:00:00:00", ignoreCase = true) &&
            !mac.equals("ff:ff:ff:ff:ff:ff", ignoreCase = true)
    }

    private fun isIpLike(ip: String): Boolean {
        return ip.contains('.') && ip.firstOrNull()?.isDigit() == true
    }
}
