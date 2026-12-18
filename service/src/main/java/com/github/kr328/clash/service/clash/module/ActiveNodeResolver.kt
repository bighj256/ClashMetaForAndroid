package com.github.kr328.clash.service.clash.module

import com.github.kr328.clash.core.Clash
import com.github.kr328.clash.core.model.ProxySort
import com.github.kr328.clash.core.model.TunnelState
import com.github.kr328.clash.service.StatusProvider

object ActiveNodeResolver {
    @Volatile
    var onSelectionChanged: (() -> Unit)? = null

    fun notifySelectionChanged() {
        onSelectionChanged?.invoke()
    }

    /**
     * Resolves the concrete currently-selected outbound node name (following nested proxy groups
     * such as `节点选择 -> 自动选择 -> Beta.Taipei.01`), falling back to profile name if unavailable.
     */
    fun resolveCurrentNodeTitle(): String {
        val fallback = StatusProvider.currentProfile?.takeIf { it.isNotBlank() } ?: "MyMetaClash"
        return runCatching {
            val mode = Clash.queryTunnelState().mode
            if (mode == TunnelState.Mode.Direct) {
                return@runCatching "DIRECT"
            }

            val allGroups = Clash.queryGroupNames(excludeNotSelectable = false).toSet()
            val startGroup = if (mode == TunnelState.Mode.Global) {
                "GLOBAL"
            } else {
                val selectable = Clash.queryGroupNames(excludeNotSelectable = true)
                selectable.firstOrNull { !it.equals("GLOBAL", ignoreCase = true) }
                    ?: selectable.firstOrNull()
                    ?: return@runCatching fallback
            }

            var current = startGroup
            val visited = HashSet<String>()
            for (depth in 0 until 5) {
                if (!visited.add(current)) break
                val group = Clash.queryGroup(current, ProxySort.Default)
                val next = group.now.trim()
                if (next.isEmpty()) break
                current = next
                if (current !in allGroups) {
                    break
                }
            }

            current.takeIf { it.isNotBlank() } ?: fallback
        }.getOrDefault(fallback)
    }
}
