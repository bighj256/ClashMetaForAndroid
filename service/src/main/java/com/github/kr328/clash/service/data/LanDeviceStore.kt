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
data class LanDeviceStat(
    val deviceKey: String = "",
    val macAddress: String = "",
    val lastIp: String = "",
    val customName: String = "",
    val activeCount: Int = 0,
    val todayUpload: Long = 0L,
    val todayDownload: Long = 0L,
    val last7DaysUpload: Long = 0L,
    val last7DaysDownload: Long = 0L,
    val last30DaysUpload: Long = 0L,
    val last30DaysDownload: Long = 0L,
    val totalUpload: Long = 0L,
    val totalDownload: Long = 0L,
    val totalConns: Int = 0,
    val firstSeen: Long = 0L,
    val lastSeen: Long = 0L,
    val recentDays: List<DailyTrafficPoint> = emptyList(),
) {
    val todayTotal: Long get() = todayUpload + todayDownload
    val last7DaysTotal: Long get() = last7DaysUpload + last7DaysDownload
    val last30DaysTotal: Long get() = last30DaysUpload + last30DaysDownload
    val totalBytes: Long get() = totalUpload + totalDownload
}

@Serializable
data class LanDevicesSnapshot(
    val devices: List<LanDeviceStat> = emptyList(),
) {
    val todayUpload: Long get() = devices.sumOf { it.todayUpload }
    val todayDownload: Long get() = devices.sumOf { it.todayDownload }
    val todayTotal: Long get() = todayUpload + todayDownload
    val totalUpload: Long get() = devices.sumOf { it.totalUpload }
    val totalDownload: Long get() = devices.sumOf { it.totalDownload }
    val totalBytes: Long get() = totalUpload + totalDownload
    val activeDeviceCount: Int get() = devices.count { it.activeCount > 0 }

    companion object {
        private val json = Json {
            ignoreUnknownKeys = true
            coerceInputValues = true
        }

        fun fromJson(raw: String): LanDevicesSnapshot {
            if (raw.isBlank()) return LanDevicesSnapshot()
            return runCatching {
                json.decodeFromString(serializer(), raw)
            }.getOrDefault(LanDevicesSnapshot())
        }

        fun toJson(snapshot: LanDevicesSnapshot): String {
            return json.encodeToString(serializer(), snapshot)
        }
    }
}

data class LanDeviceDelta(
    val deviceKey: String,
    val macAddress: String,
    val lastIp: String,
    val uploadDelta: Long,
    val downloadDelta: Long,
    val newConnDelta: Int,
    val lastSeen: Long,
)

class LanDeviceStore private constructor(context: Context) :
    SQLiteOpenHelper(context.applicationContext, DB_NAME, null, DB_VERSION) {

    private var lastPrunedDay: String = ""

    private fun createTables(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS lan_devices (
                device_key TEXT PRIMARY KEY,
                mac_address TEXT NOT NULL DEFAULT '',
                last_ip TEXT NOT NULL DEFAULT '',
                custom_name TEXT NOT NULL DEFAULT '',
                total_upload INTEGER NOT NULL DEFAULT 0,
                total_download INTEGER NOT NULL DEFAULT 0,
                total_conns INTEGER NOT NULL DEFAULT 0,
                first_seen INTEGER NOT NULL DEFAULT 0,
                last_seen INTEGER NOT NULL DEFAULT 0
            )
            """.trimIndent()
        )
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS lan_device_daily (
                device_key TEXT NOT NULL,
                day TEXT NOT NULL,
                upload_bytes INTEGER NOT NULL DEFAULT 0,
                download_bytes INTEGER NOT NULL DEFAULT 0,
                conn_count INTEGER NOT NULL DEFAULT 0,
                PRIMARY KEY (device_key, day)
            )
            """.trimIndent()
        )
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_lan_daily_key_day ON lan_device_daily(device_key, day DESC)")
    }

    override fun onCreate(db: SQLiteDatabase) {
        createTables(db)
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        createTables(db)
    }

    @Synchronized
    fun recordBatch(deltas: List<LanDeviceDelta>, nowMs: Long) {
        if (deltas.isEmpty()) return
        val today = dayKey(nowMs)
        val db = writableDatabase
        db.beginTransaction()
        try {
            for (d in deltas) {
                val upAdd = d.uploadDelta.coerceAtLeast(0L)
                val downAdd = d.downloadDelta.coerceAtLeast(0L)
                val connAdd = d.newConnDelta.coerceAtLeast(0)

                var exists = false
                var curMac = ""
                var curIp = ""
                var curName = ""
                var curUp = 0L
                var curDown = 0L
                var curConns = 0
                var firstSeen = nowMs

                db.rawQuery(
                    """
                    SELECT mac_address, last_ip, custom_name, total_upload, total_download, total_conns, first_seen
                    FROM lan_devices WHERE device_key = ?
                    """.trimIndent(),
                    arrayOf(d.deviceKey)
                ).use { c ->
                    if (c.moveToFirst()) {
                        exists = true
                        curMac = c.getString(0).orEmpty()
                        curIp = c.getString(1).orEmpty()
                        curName = c.getString(2).orEmpty()
                        curUp = c.getLong(3)
                        curDown = c.getLong(4)
                        curConns = c.getInt(5)
                        firstSeen = c.getLong(6).takeIf { it > 0L } ?: nowMs
                    }
                }

                // If transitioning from legacy IP-only record to MAC record, inherit custom_name if empty
                if (!exists && d.macAddress.isNotBlank() && d.lastIp.isNotBlank()) {
                    db.rawQuery(
                        "SELECT custom_name FROM lan_devices WHERE device_key = ?",
                        arrayOf("ip:${d.lastIp}")
                    ).use { c ->
                        if (c.moveToFirst()) {
                            curName = c.getString(0).orEmpty()
                        }
                    }
                }

                val cv = ContentValues().apply {
                    put("device_key", d.deviceKey)
                    put("mac_address", d.macAddress.ifBlank { curMac })
                    put("last_ip", d.lastIp.ifBlank { curIp })
                    put("custom_name", curName)
                    put("total_upload", curUp + upAdd)
                    put("total_download", curDown + downAdd)
                    put("total_conns", curConns + connAdd)
                    put("first_seen", firstSeen)
                    put("last_seen", d.lastSeen)
                }
                if (exists) {
                    db.update("lan_devices", cv, "device_key = ?", arrayOf(d.deviceKey))
                } else {
                    db.insert("lan_devices", null, cv)
                }

                // Daily bucket
                var dExists = false
                var dUp = 0L
                var dDown = 0L
                var dConns = 0
                db.rawQuery(
                    "SELECT upload_bytes, download_bytes, conn_count FROM lan_device_daily WHERE device_key = ? AND day = ?",
                    arrayOf(d.deviceKey, today)
                ).use { c ->
                    if (c.moveToFirst()) {
                        dExists = true
                        dUp = c.getLong(0)
                        dDown = c.getLong(1)
                        dConns = c.getInt(2)
                    }
                }
                val dcv = ContentValues().apply {
                    put("device_key", d.deviceKey)
                    put("day", today)
                    put("upload_bytes", dUp + upAdd)
                    put("download_bytes", dDown + downAdd)
                    put("conn_count", dConns + connAdd)
                }
                if (dExists) {
                    db.update("lan_device_daily", dcv, "device_key = ? AND day = ?", arrayOf(d.deviceKey, today))
                } else {
                    db.insert("lan_device_daily", null, dcv)
                }
            }

            if (lastPrunedDay != today) {
                lastPrunedDay = today
                val cutoff = dayKeyDaysAgo(90)
                db.delete("lan_device_daily", "day < ?", arrayOf(cutoff))
            }

            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    @Synchronized
    fun renameDevice(deviceKey: String, customName: String) {
        val cleaned = customName.trim()
        val db = writableDatabase
        val cv = ContentValues().apply {
            put("custom_name", cleaned)
        }
        val updated = db.update("lan_devices", cv, "device_key = ?", arrayOf(deviceKey))
        if (updated == 0) {
            val now = System.currentTimeMillis()
            val mac = if (deviceKey.startsWith("mac:")) deviceKey.removePrefix("mac:").uppercase() else ""
            val ip = if (deviceKey.startsWith("ip:")) deviceKey.removePrefix("ip:") else ""
            cv.put("device_key", deviceKey)
            cv.put("mac_address", mac)
            cv.put("last_ip", ip)
            cv.put("first_seen", now)
            cv.put("last_seen", now)
            db.insert("lan_devices", null, cv)
        }
    }

    @Synchronized
    fun deleteDevice(deviceKey: String) {
        val db = writableDatabase
        db.beginTransaction()
        try {
            db.delete("lan_devices", "device_key = ?", arrayOf(deviceKey))
            db.delete("lan_device_daily", "device_key = ?", arrayOf(deviceKey))
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    @Synchronized
    fun queryAliasMap(): Map<String, String> {
        val map = HashMap<String, String>()
        val db = readableDatabase
        db.rawQuery(
            "SELECT device_key, last_ip, custom_name FROM lan_devices WHERE custom_name != ''",
            null
        ).use { c ->
            while (c.moveToNext()) {
                val key = c.getString(0).orEmpty()
                val ip = c.getString(1).orEmpty()
                val name = c.getString(2).orEmpty().trim()
                if (name.isEmpty()) continue
                if (key.isNotEmpty()) {
                    map["lan:$key"] = name
                }
                if (ip.isNotEmpty()) {
                    map.putIfAbsent("lan:$ip", name)
                    map.putIfAbsent("lan:ip:$ip", name)
                }
            }
        }
        return map
    }

    @Synchronized
    fun querySnapshot(activeCounts: Map<String, Int>): LanDevicesSnapshot {
        val today = dayKey(System.currentTimeMillis())
        val cutoff7 = dayKeyDaysAgo(6)
        val cutoff30 = dayKeyDaysAgo(29)

        val db = readableDatabase

        // Load last 30 days daily stats grouped by device_key
        val dailyByDevice = HashMap<String, MutableList<DailyTrafficPoint>>()
        db.rawQuery(
            """
            SELECT device_key, day, upload_bytes, download_bytes
            FROM lan_device_daily
            WHERE day >= ?
            ORDER BY day DESC
            """.trimIndent(),
            arrayOf(cutoff30)
        ).use { c ->
            while (c.moveToNext()) {
                val key = c.getString(0).orEmpty()
                val day = c.getString(1).orEmpty()
                val up = c.getLong(2)
                val down = c.getLong(3)
                dailyByDevice.getOrPut(key) { ArrayList() }
                    .add(DailyTrafficPoint(day = day, upload = up, download = down))
            }
        }

        val devices = ArrayList<LanDeviceStat>()
        db.rawQuery(
            """
            SELECT device_key, mac_address, last_ip, custom_name,
                   total_upload, total_download, total_conns, first_seen, last_seen
            FROM lan_devices
            """.trimIndent(),
            null
        ).use { c ->
            while (c.moveToNext()) {
                val key = c.getString(0).orEmpty()
                val dailyList = dailyByDevice[key].orEmpty()
                var todayUp = 0L
                var todayDown = 0L
                var d7Up = 0L
                var d7Down = 0L
                var d30Up = 0L
                var d30Down = 0L
                for (pt in dailyList) {
                    d30Up += pt.upload
                    d30Down += pt.download
                    if (pt.day >= cutoff7) {
                        d7Up += pt.upload
                        d7Down += pt.download
                    }
                    if (pt.day == today) {
                        todayUp += pt.upload
                        todayDown += pt.download
                    }
                }
                devices.add(
                    LanDeviceStat(
                        deviceKey = key,
                        macAddress = c.getString(1).orEmpty(),
                        lastIp = c.getString(2).orEmpty(),
                        customName = c.getString(3).orEmpty(),
                        activeCount = activeCounts[key] ?: 0,
                        todayUpload = todayUp,
                        todayDownload = todayDown,
                        last7DaysUpload = d7Up,
                        last7DaysDownload = d7Down,
                        last30DaysUpload = d30Up,
                        last30DaysDownload = d30Down,
                        totalUpload = c.getLong(4),
                        totalDownload = c.getLong(5),
                        totalConns = c.getInt(6),
                        firstSeen = c.getLong(7),
                        lastSeen = c.getLong(8),
                        recentDays = dailyList,
                    )
                )
            }
        }

        val sorted = devices.sortedWith(
            compareByDescending<LanDeviceStat> { it.activeCount > 0 }
                .thenByDescending { it.totalBytes }
                .thenByDescending { it.lastSeen }
        )
        return LanDevicesSnapshot(devices = sorted)
    }

    private fun dayKey(timeMs: Long): String {
        return SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date(timeMs))
    }

    private fun dayKeyDaysAgo(days: Int): String {
        val cal = Calendar.getInstance()
        cal.add(Calendar.DAY_OF_YEAR, -days)
        return SimpleDateFormat("yyyy-MM-dd", Locale.US).format(cal.time)
    }

    companion object {
        private const val DB_NAME = "lan_devices.db"
        private const val DB_VERSION = 1

        @Volatile
        private var instance: LanDeviceStore? = null

        fun get(context: Context): LanDeviceStore {
            return instance ?: synchronized(this) {
                instance ?: LanDeviceStore(context).also { instance = it }
            }
        }
    }
}
