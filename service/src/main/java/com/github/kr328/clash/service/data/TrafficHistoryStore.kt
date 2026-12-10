package com.github.kr328.clash.service.data

import com.github.kr328.clash.core.util.trafficDownloadBytes
import com.github.kr328.clash.core.util.trafficUploadBytes
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

@Serializable
data class TrafficHistorySnapshot(
    val totalRaw: Long = 0L,
    val nowRaw: Long = 0L,
    val uploads: List<Long> = emptyList(),
    val downloads: List<Long> = emptyList(),
) {
    companion object {
        private val json = Json {
            ignoreUnknownKeys = true
            coerceInputValues = true
        }

        fun fromJson(raw: String): TrafficHistorySnapshot {
            if (raw.isBlank()) return TrafficHistorySnapshot()
            return runCatching {
                json.decodeFromString(serializer(), raw)
            }.getOrDefault(TrafficHistorySnapshot())
        }

        fun toJson(snapshot: TrafficHistorySnapshot): String {
            return json.encodeToString(serializer(), snapshot)
        }
    }
}

object TrafficHistoryStore {
    private const val CAPACITY = 60

    private val uploads = LongArray(CAPACITY)
    private val downloads = LongArray(CAPACITY)
    private var count = 0
    private var head = 0
    private var lastNowRaw: Long = 0L
    private var lastTotalRaw: Long = 0L

    @Synchronized
    fun record(nowRaw: Long, totalRaw: Long) {
        lastNowRaw = nowRaw
        lastTotalRaw = totalRaw
        val up = nowRaw.trafficUploadBytes().coerceAtLeast(0L)
        val down = nowRaw.trafficDownloadBytes().coerceAtLeast(0L)

        if (count < CAPACITY) {
            val idx = (head + count) % CAPACITY
            uploads[idx] = up
            downloads[idx] = down
            count++
        } else {
            uploads[head] = up
            downloads[head] = down
            head = (head + 1) % CAPACITY
        }
    }

    @Synchronized
    fun isEmpty(): Boolean = count == 0

    @Synchronized
    fun snapshot(): TrafficHistorySnapshot {
        val upList = ArrayList<Long>(count)
        val downList = ArrayList<Long>(count)
        for (i in 0 until count) {
            val idx = (head + i) % CAPACITY
            upList.add(uploads[idx])
            downList.add(downloads[idx])
        }
        return TrafficHistorySnapshot(
            totalRaw = lastTotalRaw,
            nowRaw = lastNowRaw,
            uploads = upList,
            downloads = downList,
        )
    }

    @Synchronized
    fun clear() {
        uploads.fill(0L)
        downloads.fill(0L)
        count = 0
        head = 0
        lastNowRaw = 0L
        lastTotalRaw = 0L
    }
}
