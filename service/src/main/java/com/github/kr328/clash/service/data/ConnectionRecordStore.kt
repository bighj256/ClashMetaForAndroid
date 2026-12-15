package com.github.kr328.clash.service.data

import android.content.Context
import com.github.kr328.clash.core.model.ConnectionInfo
import com.github.kr328.clash.service.store.ServiceStore
import java.util.concurrent.ConcurrentHashMap

object ConnectionRecordStore {
    private data class TrackedLive(
        val profileId: String,
        val packageKey: String,
        val policyGroup: String,
        var lastUpload: Long,
        var lastDownload: Long,
    )

    private val trackedLive = HashMap<String, TrackedLive>()
    private val uidPkgCache = ConcurrentHashMap<Int, String>()
    private var lastSyncedProfileId: String? = null

    private fun currentProfileId(context: Context): String {
        return runCatching {
            ServiceStore(context).activeProfile?.toString().orEmpty()
        }.getOrDefault("")
    }

    private fun resolvePackageKey(context: Context, conn: ConnectionInfo): Pair<String, LanResolvedIdentity?> {
        if (conn.isLanClient) {
            val identity = LanClientIdentityResolver.resolve(conn.srcIp)
            return "lan:${identity.deviceKey}" to identity
        }
        val proc = conn.process.trim()
        if (proc.isNotBlank() && proc.contains('.')) {
            return proc to null
        }
        if (conn.uid > 0) {
            val cached = uidPkgCache.getOrPut(conn.uid) {
                runCatching {
                    context.packageManager.getPackagesForUid(conn.uid)?.firstOrNull()
                }.getOrNull().orEmpty()
            }
            if (cached.isNotBlank()) return cached to null
            return (if (proc.isNotBlank()) proc else "uid:${conn.uid}") to null
        }
        return proc.ifBlank { "system" } to null
    }

    @Synchronized
    fun syncAndPersist(context: Context, live: List<ConnectionInfo>) {
        val profileId = currentProfileId(context)
        if (lastSyncedProfileId != null && lastSyncedProfileId != profileId) {
            trackedLive.clear()
        }
        lastSyncedProfileId = profileId

        val nowMs = System.currentTimeMillis()
        val activeIds = HashSet<String>(live.size * 2)

        val aggDeltas = LinkedHashMap<Pair<String, String>, AppGroupDelta>()
        val lanDeltas = LinkedHashMap<String, LanDeviceDelta>()
        val changedConnections = ArrayList<ConnectionInfo>()

        for (rawConn in live) {
            if (rawConn.id.isBlank()) continue
            activeIds.add(rawConn.id)

            val (pkgKey, lanIdentity) = resolvePackageKey(context, rawConn)
            val normalizedConn = if (rawConn.process.isBlank() && pkgKey != "system" && !pkgKey.startsWith("uid:")) {
                rawConn.copy(process = pkgKey, active = true)
            } else {
                rawConn.copy(active = true)
            }

            val group = normalizedConn.policyGroup
            val prev = trackedLive[normalizedConn.id]?.takeIf { it.profileId == profileId }

            val isNew = prev == null
            val deltaUp = if (prev == null) {
                normalizedConn.upload.coerceAtLeast(0L)
            } else {
                (normalizedConn.upload - prev.lastUpload).coerceAtLeast(0L)
            }
            val deltaDown = if (prev == null) {
                normalizedConn.download.coerceAtLeast(0L)
            } else {
                (normalizedConn.download - prev.lastDownload).coerceAtLeast(0L)
            }

            if (prev == null) {
                trackedLive[normalizedConn.id] = TrackedLive(
                    profileId = profileId,
                    packageKey = pkgKey,
                    policyGroup = group,
                    lastUpload = normalizedConn.upload,
                    lastDownload = normalizedConn.download,
                )
            } else {
                prev.lastUpload = maxOf(prev.lastUpload, normalizedConn.upload)
                prev.lastDownload = maxOf(prev.lastDownload, normalizedConn.download)
            }

            if (isNew || deltaUp > 0L || deltaDown > 0L) {
                changedConnections.add(normalizedConn)

                val aggKey = pkgKey to group
                val existing = aggDeltas[aggKey]
                if (existing == null) {
                    aggDeltas[aggKey] = AppGroupDelta(
                        packageKey = pkgKey,
                        uid = normalizedConn.uid,
                        policyGroup = group,
                        isProxied = normalizedConn.isProxied,
                        isDirect = normalizedConn.isDirect,
                        isReject = normalizedConn.isReject,
                        uploadDelta = deltaUp,
                        downloadDelta = deltaDown,
                        newConnDelta = if (isNew) 1 else 0,
                        lastRule = normalizedConn.ruleDisplay.takeIf { it != "-" }.orEmpty(),
                        lastNode = normalizedConn.outboundNode,
                        lastHost = normalizedConn.targetDisplay.takeIf { it != "-" }.orEmpty(),
                        lastSeen = nowMs,
                    )
                } else {
                    aggDeltas[aggKey] = existing.copy(
                        isProxied = existing.isProxied || normalizedConn.isProxied,
                        isDirect = existing.isDirect || normalizedConn.isDirect,
                        isReject = existing.isReject || normalizedConn.isReject,
                        uploadDelta = existing.uploadDelta + deltaUp,
                        downloadDelta = existing.downloadDelta + deltaDown,
                        newConnDelta = existing.newConnDelta + if (isNew) 1 else 0,
                        lastRule = normalizedConn.ruleDisplay.takeIf { it != "-" } ?: existing.lastRule,
                        lastNode = normalizedConn.outboundNode.ifBlank { existing.lastNode },
                        lastHost = normalizedConn.targetDisplay.takeIf { it != "-" } ?: existing.lastHost,
                        lastSeen = nowMs,
                    )
                }

                if (lanIdentity != null) {
                    val prevLan = lanDeltas[lanIdentity.deviceKey]
                    lanDeltas[lanIdentity.deviceKey] = if (prevLan == null) {
                        LanDeviceDelta(
                            deviceKey = lanIdentity.deviceKey,
                            macAddress = lanIdentity.macAddress,
                            lastIp = lanIdentity.ip,
                            uploadDelta = deltaUp,
                            downloadDelta = deltaDown,
                            newConnDelta = if (isNew) 1 else 0,
                            lastSeen = nowMs,
                        )
                    } else {
                        prevLan.copy(
                            macAddress = lanIdentity.macAddress.ifBlank { prevLan.macAddress },
                            lastIp = lanIdentity.ip.ifBlank { prevLan.lastIp },
                            uploadDelta = prevLan.uploadDelta + deltaUp,
                            downloadDelta = prevLan.downloadDelta + deltaDown,
                            newConnDelta = prevLan.newConnDelta + if (isNew) 1 else 0,
                            lastSeen = nowMs,
                        )
                    }
                }
            }
        }

        val iterator = trackedLive.entries.iterator()
        while (iterator.hasNext()) {
            val entry = iterator.next()
            if (entry.key !in activeIds || entry.value.profileId != profileId) {
                iterator.remove()
            }
        }

        if (aggDeltas.isNotEmpty() || changedConnections.isNotEmpty()) {
            AppTrafficHistoryStore.get(context).recordBatch(
                profileId = profileId,
                deltas = aggDeltas.values.toList(),
                connectionsToUpsert = changedConnections,
                nowMs = nowMs,
            )
        }
        if (lanDeltas.isNotEmpty()) {
            LanDeviceStore.get(context).recordBatch(
                deltas = lanDeltas.values.toList(),
                nowMs = nowMs,
            )
        }
    }

    @Synchronized
    fun markAllInactive() {
        trackedLive.clear()
    }

    @Synchronized
    fun querySnapshot(context: Context): ProxyHistorySnapshot {
        val profileId = currentProfileId(context)
        val activeCounts = HashMap<Pair<String, String>, Int>()
        val activeIds = HashSet<String>()
        for ((connId, entry) in trackedLive) {
            if (entry.profileId == profileId) {
                val key = entry.packageKey to entry.policyGroup
                activeCounts[key] = (activeCounts[key] ?: 0) + 1
                activeIds.add(connId)
            }
        }
        val store = AppTrafficHistoryStore.get(context)
        val lanNames = LanDeviceStore.get(context).queryAliasMap()
        return ProxyHistorySnapshot(
            profileId = profileId,
            appGroupStats = store.queryAppGroupStats(profileId, activeCounts),
            recentConnections = store.queryRecentConnections(profileId, activeIds),
            lanDeviceNames = lanNames,
        )
    }

    @Synchronized
    fun queryLanDevicesSnapshot(context: Context): LanDevicesSnapshot {
        val activeDeviceCounts = HashMap<String, Int>()
        for ((_, entry) in trackedLive) {
            if (entry.packageKey.startsWith("lan:")) {
                val devKey = entry.packageKey.removePrefix("lan:")
                activeDeviceCounts[devKey] = (activeDeviceCounts[devKey] ?: 0) + 1
            }
        }
        return LanDeviceStore.get(context).querySnapshot(activeDeviceCounts)
    }

    @Synchronized
    fun renameLanDevice(context: Context, deviceKey: String, customName: String) {
        LanDeviceStore.get(context).renameDevice(deviceKey, customName)
    }

    @Synchronized
    fun deleteLanDevice(context: Context, deviceKey: String) {
        LanDeviceStore.get(context).deleteDevice(deviceKey)
    }

    @Synchronized
    fun syncAndSnapshot(context: Context, live: List<ConnectionInfo>): List<ConnectionInfo> {
        syncAndPersist(context, live)
        return querySnapshot(context).recentConnections
    }

    @Synchronized
    fun clear(context: Context) {
        val profileId = currentProfileId(context)
        val iterator = trackedLive.entries.iterator()
        while (iterator.hasNext()) {
            if (iterator.next().value.profileId == profileId) {
                iterator.remove()
            }
        }
        AppTrafficHistoryStore.get(context).clearProfile(profileId)
    }
}
