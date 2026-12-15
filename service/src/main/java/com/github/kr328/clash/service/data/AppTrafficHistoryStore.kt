package com.github.kr328.clash.service.data

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import com.github.kr328.clash.core.model.ConnectionInfo
import com.github.kr328.clash.service.store.ServiceStore
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

@Serializable
data class PersistedAppGroupStat(
    val profileId: String = "",
    val packageKey: String = "",
    val uid: Int = -1,
    val policyGroup: String = "",
    val isProxied: Boolean = false,
    val isDirect: Boolean = false,
    val isReject: Boolean = false,
    val uploadBytes: Long = 0L,
    val downloadBytes: Long = 0L,
    val connCount: Int = 0,
    val todayUploadBytes: Long = 0L,
    val todayDownloadBytes: Long = 0L,
    val todayConnCount: Int = 0,
    val activeCount: Int = 0,
    val lastRule: String = "",
    val lastNode: String = "",
    val lastHost: String = "",
    val lastSeen: Long = 0L,
) {
    val totalBytes: Long
        get() = uploadBytes + downloadBytes

    val todayTotalBytes: Long
        get() = todayUploadBytes + todayDownloadBytes
}

@Serializable
data class ProxyHistorySnapshot(
    val profileId: String = "",
    val appGroupStats: List<PersistedAppGroupStat> = emptyList(),
    val recentConnections: List<ConnectionInfo> = emptyList(),
    val lanDeviceNames: Map<String, String> = emptyMap(),
) {
    companion object {
        private val json = Json {
            ignoreUnknownKeys = true
            coerceInputValues = true
        }

        fun fromJson(raw: String): ProxyHistorySnapshot {
            if (raw.isBlank()) return ProxyHistorySnapshot()
            return runCatching {
                json.decodeFromString(serializer(), raw)
            }.getOrDefault(ProxyHistorySnapshot())
        }

        fun toJson(snapshot: ProxyHistorySnapshot): String {
            return json.encodeToString(serializer(), snapshot)
        }
    }
}

data class AppGroupDelta(
    val packageKey: String,
    val uid: Int,
    val policyGroup: String,
    val isProxied: Boolean,
    val isDirect: Boolean,
    val isReject: Boolean,
    val uploadDelta: Long,
    val downloadDelta: Long,
    val newConnDelta: Int,
    val lastRule: String,
    val lastNode: String,
    val lastHost: String,
    val lastSeen: Long,
)

class AppTrafficHistoryStore private constructor(context: Context) :
    SQLiteOpenHelper(context.applicationContext, DB_NAME, null, DB_VERSION) {

    private val appContext = context.applicationContext
    private val chainsJson = Json { ignoreUnknownKeys = true }
    private var lastPrunedDay: String = ""

    private fun createV3Tables(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS app_group_stats (
                profile_id TEXT NOT NULL DEFAULT '',
                package_key TEXT NOT NULL,
                policy_group TEXT NOT NULL,
                uid INTEGER NOT NULL DEFAULT -1,
                is_proxied INTEGER NOT NULL DEFAULT 0,
                is_direct INTEGER NOT NULL DEFAULT 0,
                is_reject INTEGER NOT NULL DEFAULT 0,
                upload_bytes INTEGER NOT NULL DEFAULT 0,
                download_bytes INTEGER NOT NULL DEFAULT 0,
                conn_count INTEGER NOT NULL DEFAULT 0,
                last_rule TEXT NOT NULL DEFAULT '',
                last_node TEXT NOT NULL DEFAULT '',
                last_host TEXT NOT NULL DEFAULT '',
                last_seen INTEGER NOT NULL DEFAULT 0,
                PRIMARY KEY (profile_id, package_key, policy_group)
            )
            """.trimIndent()
        )
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_stats_profile ON app_group_stats(profile_id)")

        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS app_group_daily_stats (
                profile_id TEXT NOT NULL DEFAULT '',
                day TEXT NOT NULL,
                package_key TEXT NOT NULL,
                policy_group TEXT NOT NULL,
                upload_bytes INTEGER NOT NULL DEFAULT 0,
                download_bytes INTEGER NOT NULL DEFAULT 0,
                conn_count INTEGER NOT NULL DEFAULT 0,
                PRIMARY KEY (profile_id, day, package_key, policy_group)
            )
            """.trimIndent()
        )
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_daily_stats_profile_day ON app_group_daily_stats(profile_id, day)")

        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS recent_connections (
                profile_id TEXT NOT NULL DEFAULT '',
                id TEXT NOT NULL,
                uid INTEGER NOT NULL DEFAULT -1,
                process TEXT NOT NULL DEFAULT '',
                host TEXT NOT NULL DEFAULT '',
                dst_port INTEGER NOT NULL DEFAULT 0,
                network TEXT NOT NULL DEFAULT '',
                rule TEXT NOT NULL DEFAULT '',
                rule_payload TEXT NOT NULL DEFAULT '',
                chains_json TEXT NOT NULL DEFAULT '[]',
                upload INTEGER NOT NULL DEFAULT 0,
                download INTEGER NOT NULL DEFAULT 0,
                start_time INTEGER NOT NULL DEFAULT 0,
                last_seen INTEGER NOT NULL DEFAULT 0,
                PRIMARY KEY (profile_id, id)
            )
            """.trimIndent()
        )
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_recent_profile_last_seen ON recent_connections(profile_id, last_seen DESC)")
    }

    override fun onCreate(db: SQLiteDatabase) {
        createV3Tables(db)
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        if (oldVersion < 2) {
            val defaultProfileId = runCatching {
                ServiceStore(appContext).activeProfile?.toString().orEmpty()
            }.getOrDefault("")

            db.beginTransaction()
            try {
                db.execSQL("ALTER TABLE app_group_stats RENAME TO app_group_stats_v1")
                db.execSQL("ALTER TABLE recent_connections RENAME TO recent_connections_v1")
                createV3Tables(db)

                db.execSQL(
                    """
                    INSERT OR IGNORE INTO app_group_stats (
                        profile_id, package_key, policy_group, uid,
                        is_proxied, is_direct, is_reject,
                        upload_bytes, download_bytes, conn_count,
                        last_rule, last_node, last_host, last_seen
                    )
                    SELECT ?, package_key, policy_group, uid,
                           is_proxied, is_direct, is_reject,
                           upload_bytes, download_bytes, conn_count,
                           last_rule, last_node, last_host, last_seen
                    FROM app_group_stats_v1
                    """.trimIndent(),
                    arrayOf(defaultProfileId)
                )
                db.execSQL(
                    """
                    INSERT OR IGNORE INTO recent_connections (
                        profile_id, id, uid, process, host, dst_port, network,
                        rule, rule_payload, chains_json, upload, download, start_time, last_seen
                    )
                    SELECT ?, id, uid, process, host, dst_port, network,
                           rule, rule_payload, chains_json, upload, download, start_time, last_seen
                    FROM recent_connections_v1
                    """.trimIndent(),
                    arrayOf(defaultProfileId)
                )

                db.execSQL("DROP TABLE IF EXISTS app_group_stats_v1")
                db.execSQL("DROP TABLE IF EXISTS recent_connections_v1")
                db.setTransactionSuccessful()
            } catch (_: Exception) {
                db.execSQL("DROP TABLE IF EXISTS app_group_stats")
                db.execSQL("DROP TABLE IF EXISTS recent_connections")
                db.execSQL("DROP TABLE IF EXISTS app_group_stats_v1")
                db.execSQL("DROP TABLE IF EXISTS recent_connections_v1")
                createV3Tables(db)
                db.setTransactionSuccessful()
            } finally {
                db.endTransaction()
            }
        } else if (oldVersion < 3) {
            createV3Tables(db)
        }
    }

    private fun todayKey(): String {
        return SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date())
    }

    private fun cutoffDayKey(daysAgo: Int): String {
        val cal = Calendar.getInstance()
        cal.add(Calendar.DAY_OF_YEAR, -daysAgo)
        return SimpleDateFormat("yyyy-MM-dd", Locale.US).format(cal.time)
    }

    @Synchronized
    fun recordBatch(
        profileId: String,
        deltas: List<AppGroupDelta>,
        connectionsToUpsert: List<ConnectionInfo>,
        nowMs: Long,
    ) {
        if (deltas.isEmpty() && connectionsToUpsert.isEmpty()) return

        val today = todayKey()
        val db = writableDatabase
        db.beginTransaction()
        try {
            for (d in deltas) {
                val upDelta = d.uploadDelta.coerceAtLeast(0L)
                val downDelta = d.downloadDelta.coerceAtLeast(0L)
                val connDelta = d.newConnDelta.coerceAtLeast(0)

                var exists = false
                var oldUp = 0L
                var oldDown = 0L
                var oldCount = 0
                var oldUid = d.uid
                var oldProxied = if (d.isProxied) 1 else 0
                var oldDirect = if (d.isDirect) 1 else 0
                var oldReject = if (d.isReject) 1 else 0

                db.rawQuery(
                    """
                    SELECT uid, is_proxied, is_direct, is_reject, upload_bytes, download_bytes, conn_count
                    FROM app_group_stats
                    WHERE profile_id = ? AND package_key = ? AND policy_group = ?
                    """.trimIndent(),
                    arrayOf(profileId, d.packageKey, d.policyGroup)
                ).use { c ->
                    if (c.moveToFirst()) {
                        exists = true
                        if (oldUid <= 0) oldUid = c.getInt(0)
                        oldProxied = maxOf(oldProxied, c.getInt(1))
                        oldDirect = maxOf(oldDirect, c.getInt(2))
                        oldReject = maxOf(oldReject, c.getInt(3))
                        oldUp = c.getLong(4)
                        oldDown = c.getLong(5)
                        oldCount = c.getInt(6)
                    }
                }

                val cv = ContentValues().apply {
                    put("profile_id", profileId)
                    put("package_key", d.packageKey)
                    put("policy_group", d.policyGroup)
                    put("uid", oldUid)
                    put("is_proxied", oldProxied)
                    put("is_direct", oldDirect)
                    put("is_reject", oldReject)
                    put("upload_bytes", oldUp + upDelta)
                    put("download_bytes", oldDown + downDelta)
                    put("conn_count", oldCount + connDelta)
                    if (d.lastRule.isNotBlank()) put("last_rule", d.lastRule)
                    if (d.lastNode.isNotBlank()) put("last_node", d.lastNode)
                    if (d.lastHost.isNotBlank()) put("last_host", d.lastHost)
                    put("last_seen", d.lastSeen)
                }

                if (exists) {
                    db.update(
                        "app_group_stats",
                        cv,
                        "profile_id = ? AND package_key = ? AND policy_group = ?",
                        arrayOf(profileId, d.packageKey, d.policyGroup)
                    )
                } else {
                    if (!cv.containsKey("last_rule")) cv.put("last_rule", "")
                    if (!cv.containsKey("last_node")) cv.put("last_node", "")
                    if (!cv.containsKey("last_host")) cv.put("last_host", "")
                    db.insert("app_group_stats", null, cv)
                }

                // Also update daily bucket for Today view
                if (upDelta > 0L || downDelta > 0L || connDelta > 0) {
                    var dayExists = false
                    var dayUp = 0L
                    var dayDown = 0L
                    var dayCount = 0
                    db.rawQuery(
                        """
                        SELECT upload_bytes, download_bytes, conn_count
                        FROM app_group_daily_stats
                        WHERE profile_id = ? AND day = ? AND package_key = ? AND policy_group = ?
                        """.trimIndent(),
                        arrayOf(profileId, today, d.packageKey, d.policyGroup)
                    ).use { c ->
                        if (c.moveToFirst()) {
                            dayExists = true
                            dayUp = c.getLong(0)
                            dayDown = c.getLong(1)
                            dayCount = c.getInt(2)
                        }
                    }
                    val dcv = ContentValues().apply {
                        put("profile_id", profileId)
                        put("day", today)
                        put("package_key", d.packageKey)
                        put("policy_group", d.policyGroup)
                        put("upload_bytes", dayUp + upDelta)
                        put("download_bytes", dayDown + downDelta)
                        put("conn_count", dayCount + connDelta)
                    }
                    if (dayExists) {
                        db.update(
                            "app_group_daily_stats",
                            dcv,
                            "profile_id = ? AND day = ? AND package_key = ? AND policy_group = ?",
                            arrayOf(profileId, today, d.packageKey, d.policyGroup)
                        )
                    } else {
                        db.insert("app_group_daily_stats", null, dcv)
                    }
                }
            }

            if (lastPrunedDay != today) {
                lastPrunedDay = today
                db.delete("app_group_daily_stats", "day < ?", arrayOf(cutoffDayKey(35)))
            }

            for (conn in connectionsToUpsert) {
                if (conn.id.isBlank()) continue
                val cv = ContentValues().apply {
                    put("profile_id", profileId)
                    put("id", conn.id)
                    put("uid", conn.uid)
                    put("process", conn.process)
                    put("host", conn.host)
                    put("dst_port", conn.dstPort)
                    put("network", conn.network)
                    put("rule", conn.rule)
                    put("rule_payload", conn.rulePayload)
                    put("chains_json", chainsJson.encodeToString(ListSerializer(String.serializer()), conn.chains))
                    put("upload", conn.upload)
                    put("download", conn.download)
                    put("start_time", conn.startTime)
                    put("last_seen", nowMs)
                }
                db.insertWithOnConflict("recent_connections", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
            }

            if (connectionsToUpsert.isNotEmpty()) {
                db.execSQL(
                    """
                    DELETE FROM recent_connections
                    WHERE profile_id = ? AND id NOT IN (
                        SELECT id FROM recent_connections
                        WHERE profile_id = ?
                        ORDER BY last_seen DESC, start_time DESC
                        LIMIT $MAX_RECENT_CONNECTIONS
                    )
                    """.trimIndent(),
                    arrayOf(profileId, profileId)
                )
            }

            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    @Synchronized
    fun queryAppGroupStats(
        profileId: String,
        activeCounts: Map<Pair<String, String>, Int>,
    ): List<PersistedAppGroupStat> {
        val result = ArrayList<PersistedAppGroupStat>()
        val today = todayKey()
        val db = readableDatabase
        db.rawQuery(
            """
            SELECT s.package_key, s.policy_group, s.uid, s.is_proxied, s.is_direct, s.is_reject,
                   s.upload_bytes, s.download_bytes, s.conn_count,
                   COALESCE(d.upload_bytes, 0), COALESCE(d.download_bytes, 0), COALESCE(d.conn_count, 0),
                   s.last_rule, s.last_node, s.last_host, s.last_seen
            FROM app_group_stats s
            LEFT JOIN app_group_daily_stats d
              ON d.profile_id = s.profile_id
             AND d.day = ?
             AND d.package_key = s.package_key
             AND d.policy_group = s.policy_group
            WHERE s.profile_id = ?
            ORDER BY (s.upload_bytes + s.download_bytes) DESC, s.last_seen DESC
            LIMIT $MAX_APP_GROUP_ROWS
            """.trimIndent(),
            arrayOf(today, profileId)
        ).use { c ->
            while (c.moveToNext()) {
                val pkg = c.getString(0)
                val group = c.getString(1)
                result.add(
                    PersistedAppGroupStat(
                        profileId = profileId,
                        packageKey = pkg,
                        policyGroup = group,
                        uid = c.getInt(2),
                        isProxied = c.getInt(3) != 0,
                        isDirect = c.getInt(4) != 0,
                        isReject = c.getInt(5) != 0,
                        uploadBytes = c.getLong(6),
                        downloadBytes = c.getLong(7),
                        connCount = c.getInt(8),
                        todayUploadBytes = c.getLong(9),
                        todayDownloadBytes = c.getLong(10),
                        todayConnCount = c.getInt(11),
                        activeCount = activeCounts[pkg to group] ?: 0,
                        lastRule = c.getString(12).orEmpty(),
                        lastNode = c.getString(13).orEmpty(),
                        lastHost = c.getString(14).orEmpty(),
                        lastSeen = c.getLong(15),
                    )
                )
            }
        }
        return result
    }

    @Synchronized
    fun queryRecentConnections(
        profileId: String,
        activeIds: Set<String>,
    ): List<ConnectionInfo> {
        val result = ArrayList<ConnectionInfo>()
        val db = readableDatabase
        db.rawQuery(
            """
            SELECT id, uid, process, host, dst_port, network, rule, rule_payload,
                   chains_json, upload, download, start_time
            FROM recent_connections
            WHERE profile_id = ?
            ORDER BY last_seen DESC, start_time DESC
            LIMIT $MAX_RECENT_CONNECTIONS
            """.trimIndent(),
            arrayOf(profileId)
        ).use { c ->
            while (c.moveToNext()) {
                val id = c.getString(0)
                val chainsRaw = c.getString(8).orEmpty()
                val chains = runCatching {
                    chainsJson.decodeFromString(ListSerializer(String.serializer()), chainsRaw)
                }.getOrDefault(emptyList())
                result.add(
                    ConnectionInfo(
                        id = id,
                        uid = c.getInt(1),
                        process = c.getString(2).orEmpty(),
                        host = c.getString(3).orEmpty(),
                        dstPort = c.getInt(4),
                        network = c.getString(5).orEmpty(),
                        rule = c.getString(6).orEmpty(),
                        rulePayload = c.getString(7).orEmpty(),
                        chains = chains,
                        upload = c.getLong(9),
                        download = c.getLong(10),
                        startTime = c.getLong(11),
                        active = id in activeIds,
                    )
                )
            }
        }
        return result
    }

    @Synchronized
    fun clearProfile(profileId: String) {
        val db = writableDatabase
        db.beginTransaction()
        try {
            db.delete("app_group_stats", "profile_id = ?", arrayOf(profileId))
            db.delete("app_group_daily_stats", "profile_id = ?", arrayOf(profileId))
            db.delete("recent_connections", "profile_id = ?", arrayOf(profileId))
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    companion object {
        private const val DB_NAME = "app_traffic_history.db"
        private const val DB_VERSION = 3
        private const val MAX_RECENT_CONNECTIONS = 150
        private const val MAX_APP_GROUP_ROWS = 300

        @Volatile
        private var instance: AppTrafficHistoryStore? = null

        fun get(context: Context): AppTrafficHistoryStore {
            return instance ?: synchronized(this) {
                instance ?: AppTrafficHistoryStore(context).also { instance = it }
            }
        }
    }
}
