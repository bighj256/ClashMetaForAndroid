package com.github.kr328.clash.service.data

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

@Serializable
data class DailyTrafficPoint(
    val day: String = "",
    val upload: Long = 0L,
    val download: Long = 0L,
) {
    val total: Long get() = upload + download
}

@Serializable
data class TrafficStatsSummary(
    val todayUpload: Long = 0L,
    val todayDownload: Long = 0L,
    val monthUpload: Long = 0L,
    val monthDownload: Long = 0L,
    val totalUpload: Long = 0L,
    val totalDownload: Long = 0L,
    val recentDays: List<DailyTrafficPoint> = emptyList(),
) {
    val todayTotal: Long get() = todayUpload + todayDownload
    val monthTotal: Long get() = monthUpload + monthDownload
    val allTotal: Long get() = totalUpload + totalDownload

    companion object {
        private val json = Json {
            ignoreUnknownKeys = true
            coerceInputValues = true
        }

        fun fromJson(raw: String): TrafficStatsSummary {
            return runCatching {
                json.decodeFromString(serializer(), raw)
            }.getOrDefault(TrafficStatsSummary())
        }
    }
}

class TrafficStatsStore private constructor(context: Context) :
    SQLiteOpenHelper(context.applicationContext, DB_NAME, null, DB_VERSION) {

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS daily_traffic (
                day TEXT PRIMARY KEY,
                upload INTEGER NOT NULL DEFAULT 0,
                download INTEGER NOT NULL DEFAULT 0
            )
            """.trimIndent()
        )
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        // No schema changes yet
    }

    @Synchronized
    fun recordDelta(uploadDelta: Long, downloadDelta: Long) {
        if (uploadDelta <= 0L && downloadDelta <= 0L) return
        val day = todayKey()
        val db = writableDatabase
        db.beginTransaction()
        try {
            var existingUp = 0L
            var existingDown = 0L
            var exists = false
            db.rawQuery("SELECT upload, download FROM daily_traffic WHERE day = ?", arrayOf(day)).use { c ->
                if (c.moveToFirst()) {
                    exists = true
                    existingUp = c.getLong(0)
                    existingDown = c.getLong(1)
                }
            }
            val cv = ContentValues().apply {
                put("day", day)
                put("upload", existingUp + uploadDelta.coerceAtLeast(0L))
                put("download", existingDown + downloadDelta.coerceAtLeast(0L))
            }
            if (exists) {
                db.update("daily_traffic", cv, "day = ?", arrayOf(day))
            } else {
                db.insert("daily_traffic", null, cv)
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    @Synchronized
    fun querySummary(): TrafficStatsSummary {
        val db = readableDatabase
        val today = todayKey()
        val monthPrefix = today.substring(0, 7) + "%"

        var todayUp = 0L
        var todayDown = 0L
        db.rawQuery("SELECT upload, download FROM daily_traffic WHERE day = ?", arrayOf(today)).use { c ->
            if (c.moveToFirst()) {
                todayUp = c.getLong(0)
                todayDown = c.getLong(1)
            }
        }

        var monthUp = 0L
        var monthDown = 0L
        db.rawQuery(
            "SELECT COALESCE(SUM(upload), 0), COALESCE(SUM(download), 0) FROM daily_traffic WHERE day LIKE ?",
            arrayOf(monthPrefix)
        ).use { c ->
            if (c.moveToFirst()) {
                monthUp = c.getLong(0)
                monthDown = c.getLong(1)
            }
        }

        var totalUp = 0L
        var totalDown = 0L
        db.rawQuery(
            "SELECT COALESCE(SUM(upload), 0), COALESCE(SUM(download), 0) FROM daily_traffic",
            null
        ).use { c ->
            if (c.moveToFirst()) {
                totalUp = c.getLong(0)
                totalDown = c.getLong(1)
            }
        }

        val recentKeys = lastNDaysKeys(7)
        val dayMap = HashMap<String, Pair<Long, Long>>()
        if (recentKeys.isNotEmpty()) {
            db.rawQuery(
                "SELECT day, upload, download FROM daily_traffic WHERE day >= ?",
                arrayOf(recentKeys.first())
            ).use { c ->
                while (c.moveToNext()) {
                    dayMap[c.getString(0)] = c.getLong(1) to c.getLong(2)
                }
            }
        }
        val recentDays = recentKeys.map { key ->
            val pair = dayMap[key]
            DailyTrafficPoint(
                day = key,
                upload = pair?.first ?: 0L,
                download = pair?.second ?: 0L,
            )
        }

        return TrafficStatsSummary(
            todayUpload = todayUp,
            todayDownload = todayDown,
            monthUpload = monthUp,
            monthDownload = monthDown,
            totalUpload = totalUp,
            totalDownload = totalDown,
            recentDays = recentDays,
        )
    }

    @Synchronized
    fun clearAll() {
        writableDatabase.delete("daily_traffic", null, null)
    }

    private fun todayKey(): String {
        return SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date())
    }

    private fun lastNDaysKeys(days: Int): List<String> {
        val fmt = SimpleDateFormat("yyyy-MM-dd", Locale.US)
        val cal = Calendar.getInstance()
        cal.add(Calendar.DAY_OF_YEAR, -(days - 1))
        val out = ArrayList<String>(days)
        for (i in 0 until days) {
            out.add(fmt.format(cal.time))
            cal.add(Calendar.DAY_OF_YEAR, 1)
        }
        return out
    }

    companion object {
        private const val DB_NAME = "traffic_stats.db"
        private const val DB_VERSION = 1

        @Volatile
        private var instance: TrafficStatsStore? = null

        fun get(context: Context): TrafficStatsStore {
            return instance ?: synchronized(this) {
                instance ?: TrafficStatsStore(context).also { instance = it }
            }
        }
    }
}
