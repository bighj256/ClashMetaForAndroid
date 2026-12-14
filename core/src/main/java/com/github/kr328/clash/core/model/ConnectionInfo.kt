package com.github.kr328.clash.core.model

import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json

@Serializable
data class ConnectionInfo(
    val id: String = "",
    val uid: Int = -1,
    val process: String = "",
    val srcIp: String = "",
    val inboundType: String = "",
    val host: String = "",
    val dstPort: Int = 0,
    val network: String = "",
    val rule: String = "",
    val rulePayload: String = "",
    val chains: List<String> = emptyList(),
    val upload: Long = 0L,
    val download: Long = 0L,
    val startTime: Long = 0L,
    val active: Boolean = true,
) {
    val totalBytes: Long
        get() = upload + download

    val outboundNode: String
        get() = chains.firstOrNull().orEmpty()

    /** Top-level policy/proxy group (配置组), NOT concrete leaf node. */
    val policyGroup: String
        get() = chains.lastOrNull()?.takeIf { it.isNotBlank() }
            ?: outboundNode.ifBlank { "-" }

    val chainDisplay: String
        get() = if (chains.isEmpty()) "-" else chains.asReversed().joinToString(" › ")

    val ruleDisplay: String
        get() = when {
            rule.isBlank() && rulePayload.isBlank() -> "-"
            rulePayload.isBlank() -> rule
            rule.isBlank() -> rulePayload
            else -> "$rule($rulePayload)"
        }

    val targetDisplay: String
        get() = when {
            host.isBlank() -> "-"
            dstPort > 0 -> "$host:$dstPort"
            else -> host
        }

    val isDirect: Boolean
        get() = outboundNode.equals("DIRECT", ignoreCase = true)

    val isReject: Boolean
        get() = outboundNode.equals("REJECT", ignoreCase = true) ||
            outboundNode.equals("REJECT-DROP", ignoreCase = true)

    val isProxied: Boolean
        get() = outboundNode.isNotBlank() && !isDirect && !isReject

    /** True when this connection originated from a hotspot / LAN device via inbound proxy port. */
    val isLanClient: Boolean
        get() {
            val ip = srcIp.trim()
            val isLocalLoopOrTun = ip.isEmpty() ||
                ip.startsWith("127.") ||
                ip == "::1" ||
                ip == "172.19.0.1"
            if (isLocalLoopOrTun) return false

            val inboundProxy = inboundType.equals("HTTP", ignoreCase = true) ||
                inboundType.equals("HTTPS", ignoreCase = true) ||
                inboundType.equals("Socks5", ignoreCase = true) ||
                inboundType.equals("Socks4", ignoreCase = true) ||
                inboundType.equals("Mixed", ignoreCase = true)
            if (inboundProxy) return true

            return uid <= 0 && process.isBlank()
        }

    companion object {
        private val json = Json {
            ignoreUnknownKeys = true
            coerceInputValues = true
        }

        fun listFromJson(raw: String): List<ConnectionInfo> {
            if (raw.isBlank()) return emptyList()
            return runCatching {
                json.decodeFromString(ListSerializer(serializer()), raw)
            }.getOrDefault(emptyList())
        }

        fun listToJson(list: List<ConnectionInfo>): String {
            return json.encodeToString(ListSerializer(serializer()), list)
        }
    }
}
