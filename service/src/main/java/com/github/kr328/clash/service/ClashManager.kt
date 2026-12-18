package com.github.kr328.clash.service

import android.content.Context
import com.github.kr328.clash.common.log.Log
import com.github.kr328.clash.core.Clash
import com.github.kr328.clash.core.model.*
import com.github.kr328.clash.service.clash.module.ActiveNodeResolver
import com.github.kr328.clash.service.data.ConnectionRecordStore
import com.github.kr328.clash.service.data.LanDevicesSnapshot
import com.github.kr328.clash.service.data.ProxyHistorySnapshot
import com.github.kr328.clash.service.data.Selection
import com.github.kr328.clash.service.data.SelectionDao
import com.github.kr328.clash.service.data.TrafficHistorySnapshot
import com.github.kr328.clash.service.data.TrafficHistoryStore
import com.github.kr328.clash.service.data.TrafficStatsStore
import com.github.kr328.clash.service.data.TrafficStatsSummary
import kotlinx.serialization.json.Json
import com.github.kr328.clash.service.remote.IClashManager
import com.github.kr328.clash.service.remote.ILogObserver
import com.github.kr328.clash.service.store.ServiceStore
import com.github.kr328.clash.service.util.sendOverrideChanged
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.ReceiveChannel

class ClashManager(private val context: Context) : IClashManager,
    CoroutineScope by CoroutineScope(Dispatchers.IO) {
    private val store = ServiceStore(context)
    private var logReceiver: ReceiveChannel<LogMessage>? = null

    override fun queryTunnelState(): TunnelState {
        return Clash.queryTunnelState()
    }

    override fun queryTrafficTotal(): Long {
        return Clash.queryTrafficTotal()
    }

    override fun queryTrafficNow(): Long {
        return Clash.queryTrafficNow()
    }

    override fun queryTrafficHistoryJson(): String {
        if (StatusProvider.serviceRunning && TrafficHistoryStore.isEmpty()) {
            runCatching {
                TrafficHistoryStore.record(Clash.queryTrafficNow(), Clash.queryTrafficTotal())
            }
        }
        return TrafficHistorySnapshot.toJson(TrafficHistoryStore.snapshot())
    }

    override fun queryTrafficStatsJson(): String {
        val summary = TrafficStatsStore.get(context).querySummary()
        return Json.encodeToString(TrafficStatsSummary.serializer(), summary)
    }

    override fun clearTrafficStats() {
        TrafficStatsStore.get(context).clearAll()
    }

    override fun queryConnectionsJson(): String {
        if (StatusProvider.serviceRunning) {
            runCatching {
                ConnectionRecordStore.syncAndPersist(context, Clash.queryConnections())
            }
        }
        return ConnectionInfo.listToJson(ConnectionRecordStore.querySnapshot(context).recentConnections)
    }

    override fun queryProxyHistoryJson(): String {
        if (StatusProvider.serviceRunning) {
            runCatching {
                ConnectionRecordStore.syncAndPersist(context, Clash.queryConnections())
            }
        }
        return ProxyHistorySnapshot.toJson(ConnectionRecordStore.querySnapshot(context))
    }

    override fun clearConnectionHistory() {
        ConnectionRecordStore.clear(context)
    }

    override fun queryLanDevicesJson(): String {
        if (StatusProvider.serviceRunning) {
            runCatching {
                ConnectionRecordStore.syncAndPersist(context, Clash.queryConnections())
            }
        }
        return LanDevicesSnapshot.toJson(ConnectionRecordStore.queryLanDevicesSnapshot(context))
    }

    override fun renameLanDevice(deviceKey: String, customName: String) {
        ConnectionRecordStore.renameLanDevice(context, deviceKey, customName)
    }

    override fun deleteLanDevice(deviceKey: String) {
        ConnectionRecordStore.deleteLanDevice(context, deviceKey)
    }

    override fun queryLogsJson(): String {
        return Clash.queryLogsJson()
    }

    override fun clearLogs() {
        Clash.clearLogs()
    }

    override fun queryProxyGroupNames(excludeNotSelectable: Boolean): List<String> {
        return Clash.queryGroupNames(excludeNotSelectable)
    }

    override fun queryProxyGroup(name: String, proxySort: ProxySort): ProxyGroup {
        return Clash.queryGroup(name, proxySort)
    }

    override fun queryConfiguration(): UiConfiguration {
        return Clash.queryConfiguration()
    }

    override fun queryProviders(): ProviderList {
        return ProviderList(Clash.queryProviders())
    }

    override fun queryOverride(slot: Clash.OverrideSlot): ConfigurationOverride {
        return Clash.queryOverride(slot)
    }

    override fun patchSelector(group: String, name: String): Boolean {
        return Clash.patchSelector(group, name).also {
            val current = store.activeProfile ?: return@also

            if (it) {
                SelectionDao().setSelected(Selection(current, group, name))
                ActiveNodeResolver.notifySelectionChanged()
            } else {
                SelectionDao().removeSelected(current, group)
            }
        }
    }

    override fun patchOverride(slot: Clash.OverrideSlot, configuration: ConfigurationOverride) {
        Clash.patchOverride(slot, configuration)

        context.sendOverrideChanged()
    }

    override fun clearOverride(slot: Clash.OverrideSlot) {
        Clash.clearOverride(slot)
    }

    override suspend fun healthCheck(group: String) {
        return Clash.healthCheck(group).await()
    }

    override suspend fun updateProvider(type: Provider.Type, name: String) {
        return Clash.updateProvider(type, name).await()
    }

    override fun setLogObserver(observer: ILogObserver?) {
        synchronized(this) {
            logReceiver?.apply {
                cancel()

                Clash.forceGc()
            }

            if (observer != null) {
                logReceiver = Clash.subscribeLogcat().also { c ->
                    launch {
                        try {
                            while (isActive) {
                                observer.newItem(c.receive())
                            }
                        } catch (e: CancellationException) {
                            // intended behavior
                            // ignore
                        } catch (e: Exception) {
                            Log.w("UI crashed", e)
                        } finally {
                            withContext(NonCancellable) {
                                c.cancel()

                                Clash.forceGc()
                            }
                        }
                    }
                }
            }
        }
    }
}