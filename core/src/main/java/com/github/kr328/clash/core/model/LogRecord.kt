package com.github.kr328.clash.core.model

import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import java.util.Date

@Serializable
data class LogRecord(
    val level: String = "info",
    val message: String = "",
    val time: Long = 0L,
) {
    fun toLogMessage(): LogMessage {
        val parsedLevel = when (level.lowercase()) {
            "debug" -> LogMessage.Level.Debug
            "info" -> LogMessage.Level.Info
            "warning", "warn" -> LogMessage.Level.Warning
            "error" -> LogMessage.Level.Error
            "silent" -> LogMessage.Level.Silent
            else -> LogMessage.Level.Unknown
        }
        return LogMessage(
            level = parsedLevel,
            message = message,
            time = Date(time),
        )
    }

    companion object {
        private val json = Json {
            ignoreUnknownKeys = true
            coerceInputValues = true
        }

        fun fromLogMessage(msg: LogMessage): LogRecord {
            return LogRecord(
                level = msg.level.name.lowercase(),
                message = msg.message,
                time = msg.time.time,
            )
        }

        fun listToJson(list: List<LogRecord>): String {
            return json.encodeToString(ListSerializer(serializer()), list)
        }

        fun listFromJson(raw: String): List<LogRecord> {
            if (raw.isBlank()) return emptyList()
            return runCatching {
                json.decodeFromString(ListSerializer(serializer()), raw)
            }.getOrDefault(emptyList())
        }
    }
}
