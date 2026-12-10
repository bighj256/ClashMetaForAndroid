package com.github.kr328.clash.service.clash.module

import android.app.Service
import com.github.kr328.clash.core.Clash
import com.github.kr328.clash.core.util.trafficDownloadBytes
import com.github.kr328.clash.core.util.trafficUploadBytes
import com.github.kr328.clash.service.data.TrafficHistoryStore
import com.github.kr328.clash.service.data.TrafficStatsStore
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext

class TrafficStatsModule(service: Service) : Module<Unit>(service) {
    private val store = TrafficStatsStore.get(service)
    private var lastUpload = 0L
    private var lastDownload = 0L

    private fun sampleTraffic(persistToDb: Boolean) {
        val now = Clash.queryTrafficNow()
        val total = Clash.queryTrafficTotal()
        TrafficHistoryStore.record(now, total)

        if (!persistToDb) return

        val curUp = total.trafficUploadBytes()
        val curDown = total.trafficDownloadBytes()

        val deltaUp = if (curUp >= lastUpload) curUp - lastUpload else curUp
        val deltaDown = if (curDown >= lastDownload) curDown - lastDownload else curDown

        lastUpload = curUp
        lastDownload = curDown

        if (deltaUp > 0L || deltaDown > 0L) {
            store.recordDelta(deltaUp, deltaDown)
        }
    }

    override suspend fun run() = coroutineScope {
        TrafficHistoryStore.clear()
        val initial = runCatching { Clash.queryTrafficTotal() }.getOrDefault(0L)
        lastUpload = initial.trafficUploadBytes()
        lastDownload = initial.trafficDownloadBytes()

        var tickCount = 0

        try {
            while (isActive) {
                tickCount++
                runCatching { sampleTraffic(persistToDb = (tickCount % 3 == 0)) }
                delay(1000L)
            }
        } finally {
            withContext(NonCancellable) {
                runCatching { sampleTraffic(persistToDb = true) }
                TrafficHistoryStore.clear()
            }
        }
    }
}
