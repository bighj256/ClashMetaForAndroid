package com.github.kr328.clash.service.clash.module

import android.app.Service
import com.github.kr328.clash.core.Clash
import com.github.kr328.clash.service.data.ConnectionRecordStore
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext

class ConnectionTrackerModule(service: Service) : Module<Unit>(service) {
    override suspend fun run() = coroutineScope {
        try {
            while (isActive) {
                runCatching {
                    ConnectionRecordStore.syncAndPersist(service, Clash.queryConnections())
                }
                delay(2000L)
            }
        } finally {
            withContext(NonCancellable) {
                runCatching {
                    ConnectionRecordStore.syncAndPersist(service, Clash.queryConnections())
                }
                ConnectionRecordStore.markAllInactive()
            }
        }
    }
}
