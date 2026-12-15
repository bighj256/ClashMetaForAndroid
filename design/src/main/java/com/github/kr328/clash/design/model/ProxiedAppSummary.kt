package com.github.kr328.clash.design.model

import android.content.Context
import android.content.pm.PackageManager
import android.graphics.drawable.Drawable
import androidx.core.content.ContextCompat
import com.github.kr328.clash.core.model.ConnectionInfo
import com.github.kr328.clash.design.R
import java.util.concurrent.ConcurrentHashMap

data class ResolvedAppMeta(
    val packageName: String,
    val label: String,
    val icon: Drawable?,
)

data class ProxiedAppSummary(
    val key: String,
    val packageName: String,
    val label: String,
    val icon: Drawable?,
    val policyGroup: String,
    val uploadBytes: Long,
    val downloadBytes: Long,
    val activeCount: Int,
    val totalCount: Int,
    val primaryRule: String,
    val lastNode: String,
    val hasProxied: Boolean,
    val isReject: Boolean,
    val lastSeen: Long,
    val connections: List<ConnectionInfo>,
) {
    val totalBytes: Long get() = uploadBytes + downloadBytes
}

class AppMetaResolver(private val context: Context) {
    private val pm: PackageManager = context.packageManager
    private val unknownLabel: String = context.getString(R.string.unknown_app)
    private val lanDefaultLabel: String = context.getString(R.string.lan_client_default_label)
    private val fallbackIcon: Drawable? = ContextCompat.getDrawable(context, R.drawable.ic_baseline_apps)
    private val lanIcon: Drawable? = ContextCompat.getDrawable(context, R.drawable.ic_baseline_wifi_tethering)
    private val pkgCache = ConcurrentHashMap<String, ResolvedAppMeta>()
    private val uidCache = ConcurrentHashMap<Int, String>()

    @Volatile
    private var lanDeviceNames: Map<String, String> = emptyMap()

    fun updateLanDeviceNames(aliases: Map<String, String>) {
        lanDeviceNames = aliases
    }

    fun resolve(uid: Int, processName: String): ResolvedAppMeta {
        if (processName.startsWith("lan:")) {
            val customName = lanDeviceNames[processName]?.trim().orEmpty()
            val label = if (customName.isNotEmpty()) {
                customName
            } else {
                val rawKey = processName.removePrefix("lan:").trim()
                val readableId = when {
                    rawKey.startsWith("mac:") -> rawKey.removePrefix("mac:").uppercase()
                    rawKey.startsWith("ip:") -> rawKey.removePrefix("ip:")
                    else -> rawKey
                }
                if (readableId.isBlank() || readableId == "shared") {
                    lanDefaultLabel
                } else {
                    context.getString(R.string.lan_client_label_format, readableId)
                }
            }
            return ResolvedAppMeta(
                packageName = processName,
                label = label,
                icon = lanIcon ?: fallbackIcon,
            )
        }

        val candidatePkg = when {
            processName.isNotBlank() && processName.contains('.') -> processName
            else -> ""
        }

        if (candidatePkg.isNotBlank()) {
            pkgCache[candidatePkg]?.let { return it }
            val resolvedDirect = resolvePackage(candidatePkg)
            if (resolvedDirect != null) {
                pkgCache[candidatePkg] = resolvedDirect
                return resolvedDirect
            }
        }

        if (uid > 0) {
            val uidPkg = uidCache.getOrPut(uid) {
                runCatching { pm.getPackagesForUid(uid)?.firstOrNull() }.getOrNull().orEmpty()
            }
            if (uidPkg.isNotBlank()) {
                return pkgCache.getOrPut(uidPkg) {
                    resolvePackage(uidPkg) ?: ResolvedAppMeta(uidPkg, uidPkg, fallbackIcon)
                }
            }
        }

        if (candidatePkg.isNotBlank()) {
            return ResolvedAppMeta(candidatePkg, candidatePkg, fallbackIcon)
        }

        val fallbackName = processName.ifBlank { if (uid > 0) "UID $uid" else unknownLabel }
        return ResolvedAppMeta(
            packageName = processName.ifBlank { if (uid > 0) "uid:$uid" else "system" },
            label = fallbackName,
            icon = fallbackIcon,
        )
    }

    private fun resolvePackage(pkg: String): ResolvedAppMeta? {
        return runCatching {
            val appInfo = pm.getApplicationInfo(pkg, 0)
            val label = pm.getApplicationLabel(appInfo)?.toString()?.ifBlank { pkg } ?: pkg
            val icon = runCatching { pm.getApplicationIcon(appInfo) }.getOrNull() ?: fallbackIcon
            ResolvedAppMeta(pkg, label, icon)
        }.getOrNull()
    }
}
