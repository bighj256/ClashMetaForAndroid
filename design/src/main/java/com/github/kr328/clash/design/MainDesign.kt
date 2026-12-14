package com.github.kr328.clash.design

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.text.Editable
import android.text.TextWatcher
import android.view.View
import android.widget.LinearLayout
import android.widget.PopupMenu
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import com.github.kr328.clash.design.view.DailyTrafficBarChartView
import com.google.android.material.card.MaterialCardView
import com.google.android.material.switchmaterial.SwitchMaterial
import androidx.core.content.getSystemService
import androidx.recyclerview.widget.LinearLayoutManager
import com.github.kr328.clash.core.model.ConnectionInfo
import com.github.kr328.clash.core.model.LogMessage
import com.github.kr328.clash.core.model.Proxy
import com.github.kr328.clash.core.model.TunnelState
import com.github.kr328.clash.core.util.formatTrafficBytes
import com.github.kr328.clash.core.util.trafficDownload
import com.github.kr328.clash.core.util.trafficDownloadBytes
import com.github.kr328.clash.core.util.trafficTotal
import com.github.kr328.clash.core.util.trafficUpload
import com.github.kr328.clash.core.util.trafficUploadBytes
import com.github.kr328.clash.design.adapter.EnhancedLogAdapter
import com.github.kr328.clash.design.adapter.ProxyMonitorAdapter
import com.github.kr328.clash.design.databinding.DesignAboutBinding
import com.github.kr328.clash.design.databinding.DesignMainBinding
import com.github.kr328.clash.design.model.AppMetaResolver
import com.github.kr328.clash.design.model.AppUpdateInfo
import com.github.kr328.clash.design.model.LanEndpoint
import com.github.kr328.clash.design.model.LanInterfaceType
import com.github.kr328.clash.design.model.LanShareState
import com.github.kr328.clash.design.model.ProxiedAppSummary
import com.github.kr328.clash.design.model.ResolvedAppMeta
import com.github.kr328.clash.design.ui.ToastDuration
import com.github.kr328.clash.design.util.layoutInflater
import com.github.kr328.clash.design.util.resolveThemedColor
import com.github.kr328.clash.design.util.root
import com.github.kr328.clash.service.data.PersistedAppGroupStat
import com.github.kr328.clash.service.data.ProxyHistorySnapshot
import com.github.kr328.clash.service.data.TrafficHistorySnapshot
import com.github.kr328.clash.service.data.TrafficStatsSummary
import com.github.kr328.clash.service.model.AccessControlMode
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.UUID

class MainDesign(context: Context) : Design<MainDesign.Request>(context) {
    data class ProxyGroupOverview(
        val groupName: String,
        val currentNode: String,
        val delay: Int,
        val selectable: Boolean,
        val proxies: List<Proxy>,
    )

    enum class Action {
        ToggleStatus,
        SwitchMode,
        ResetTrafficStats,
        ClearConnections,
        ClearLogs,
        OpenProxy,
        OpenAccessControl,
        OpenProfiles,
        OpenNewProfile,
        OpenProviders,
        OpenLogs,
        OpenAppSettings,
        OpenNetworkSettings,
        OpenLanShare,
        OpenOverrideSettings,
        OpenMetaFeatureSettings,
        OpenHelp,
        CheckUpdate,
        OpenAbout,
        RefreshHomeData,
        RefreshProxyData,
        RefreshSettingsData,
        QuickSwitchProfile,
        HealthCheckOverview,
    }

    sealed class Request {
        data class Simple(val action: Action) : Request()
        data class QuickSelectProxy(val groupName: String, val proxyName: String) : Request()
        data class SetMode(val mode: TunnelState.Mode) : Request()
        data class SelectProfile(val uuid: UUID) : Request()
        data class ToggleAppBypass(val packageName: String, val appLabel: String) : Request()
        data class ExportLogs(val content: String) : Request()
        data class ToggleLanShare(val enabled: Boolean) : Request()
    }

    private enum class ProxySection {
        ByApp,
        ByConnection,
        Logs,
    }

    private enum class ProxyFilter {
        Proxied,
        All,
        Direct,
        Active,
    }

    private enum class ProxySortMode {
        TotalTraffic,
        ActiveFirst,
        Recent,
    }

    private enum class AppTimeRange {
        AllTime,
        Today,
    }

    private val binding = DesignMainBinding
        .inflate(context.layoutInflater, context.root, false)

    override val root: View
        get() = binding.root

    private var currentMode: TunnelState.Mode = TunnelState.Mode.Rule
    private var isRunning: Boolean = false

    private val appMetaResolver = AppMetaResolver(context)
    private val proxyAdapter = ProxyMonitorAdapter(
        context = context,
        onAppClick = { summary -> showAppConnectionsDialog(summary) },
        onConnectionClick = { conn, meta -> copyConnectionSummary(conn, meta) },
    )
    private val logAdapter = EnhancedLogAdapter(
        context = context,
        onClick = { msg -> showLogDetailDialog(msg) },
        onLongClick = { msg -> copyLogMessage(msg) },
    )
    private val logDetailTimeFormat = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US)

    private var currentProfileId: String = ""
    private var rawAppGroupStats: List<PersistedAppGroupStat> = emptyList()
    private var rawConnections: List<ConnectionInfo> = emptyList()
    private var rawLogs: List<LogMessage> = emptyList()
    private var lastFilteredLogs: List<LogMessage> = emptyList()
    private var accessControlMode: AccessControlMode = AccessControlMode.AcceptAll
    private var accessControlPackages: Set<String> = emptySet()
    private var selectedPolicyGroup: String? = null
    private var renderedPolicyGroups: List<String> = emptyList()
    private var renderedSelectedPolicyGroup: String? = "__INIT__"
    @Volatile
    private var proxySection: ProxySection = ProxySection.ByApp
    @Volatile
    private var activeTabId: Int = R.id.nav_home
    private var proxyFilter: ProxyFilter = ProxyFilter.Proxied
    private var proxySortMode: ProxySortMode = ProxySortMode.TotalTraffic
    private var appTimeRange: AppTimeRange = AppTimeRange.AllTime
    private var logLevelFilter: LogMessage.Level? = null
    private var logIssuesOnly: Boolean = false
    private var logsPaused: Boolean = false
    private var usageChartRange: DailyTrafficBarChartView.RangeMode = DailyTrafficBarChartView.RangeMode.TodayHourly
    private var lastTrafficStats: TrafficStatsSummary = TrafficStatsSummary()
    private var proxySearchQuery: String = ""

    private val primaryColor = context.resolveThemedColor(com.google.android.material.R.attr.colorPrimary)
    private val normalTextColor = context.resolveThemedColor(android.R.attr.textColor)
    private val pauseHighlightColor = Color.parseColor("#D97706")
    private val issueHighlightColor = Color.parseColor("#DC2626")

    val isViewingLogs: Boolean
        get() = proxySection == ProxySection.Logs

    val isOnProxyTab: Boolean
        get() = activeTabId == R.id.nav_proxy

    val isOnHomeTab: Boolean
        get() = activeTabId == R.id.nav_home

    suspend fun setProfileName(name: String?) {
        withContext(Dispatchers.Main) {
            binding.profileName = name
        }
    }

    suspend fun setClashRunning(running: Boolean) {
        isRunning = running
        withContext(Dispatchers.Main) {
            binding.clashRunning = running
            if (!running) {
                binding.uploadSpeed = "0 B/s"
                binding.downloadSpeed = "0 B/s"
                binding.sessionUsage = "0 B"
                binding.sessionDetail = "↑ 0 B  ↓ 0 B"
                binding.trafficChart.reset()
                binding.homeProxyGroupsContainer.removeAllViews()
                rawAppGroupStats = rawAppGroupStats.map { it.copy(activeCount = 0) }
                rawConnections = rawConnections.map { it.copy(active = false) }
                renderActiveProxySection()
            }
        }
    }

    suspend fun setTrafficHistory(snapshot: TrafficHistorySnapshot) {
        withContext(Dispatchers.Main) {
            binding.forwarded = snapshot.totalRaw.trafficTotal()
            binding.sessionUsage = snapshot.totalRaw.trafficTotal()
            binding.sessionDetail = "↑ ${snapshot.totalRaw.trafficUpload()}  ↓ ${snapshot.totalRaw.trafficDownload()}"
            binding.uploadSpeed = "${snapshot.nowRaw.trafficUpload()}/s"
            binding.downloadSpeed = "${snapshot.nowRaw.trafficDownload()}/s"
            binding.trafficChart.setSamples(snapshot.uploads, snapshot.downloads)
        }
    }

    suspend fun setForwarded(value: Long) {
        withContext(Dispatchers.Main) {
            binding.forwarded = value.trafficTotal()
            binding.sessionUsage = value.trafficTotal()
            binding.sessionDetail = "↑ ${value.trafficUpload()}  ↓ ${value.trafficDownload()}"
        }
    }

    suspend fun setTrafficNow(value: Long) {
        withContext(Dispatchers.Main) {
            val upBytes = value.trafficUploadBytes()
            val downBytes = value.trafficDownloadBytes()
            binding.uploadSpeed = "${value.trafficUpload()}/s"
            binding.downloadSpeed = "${value.trafficDownload()}/s"
            binding.trafficChart.addSample(upBytes, downBytes)
        }
    }

    suspend fun setTrafficStats(summary: TrafficStatsSummary) {
        lastTrafficStats = summary
        withContext(Dispatchers.Main) {
            binding.todayUsage = summary.todayTotal.formatTrafficBytes()
            binding.todayDetail = "↑ ${summary.todayUpload.formatTrafficBytes()}  ↓ ${summary.todayDownload.formatTrafficBytes()}"

            binding.monthUsage = summary.monthTotal.formatTrafficBytes()
            binding.monthDetail = "↑ ${summary.monthUpload.formatTrafficBytes()}  ↓ ${summary.monthDownload.formatTrafficBytes()}"

            binding.totalUsage = summary.allTotal.formatTrafficBytes()
            binding.totalDetail = "↑ ${summary.totalUpload.formatTrafficBytes()}  ↓ ${summary.totalDownload.formatTrafficBytes()}"

            renderUsageChart()
        }
    }

    private fun renderUsageChart() {
        val label = when (usageChartRange) {
            DailyTrafficBarChartView.RangeMode.TodayHourly -> context.getString(R.string.usage_chart_today)
            DailyTrafficBarChartView.RangeMode.Last7Days -> context.getString(R.string.recent_7_days_trend)
            DailyTrafficBarChartView.RangeMode.Last30Days -> context.getString(R.string.usage_chart_30_days)
        }
        binding.btnUsageChartRange.text = "$label ▾"
        val points = when (usageChartRange) {
            DailyTrafficBarChartView.RangeMode.TodayHourly -> lastTrafficStats.todayHours
            DailyTrafficBarChartView.RangeMode.Last7Days -> lastTrafficStats.recent7Days
            DailyTrafficBarChartView.RangeMode.Last30Days -> lastTrafficStats.recentDays
        }
        binding.dailyTrafficChart.setData(points, usageChartRange)
    }

    private fun showUsageChartRangeMenu(anchor: View) {
        val popup = PopupMenu(context, anchor)
        popup.menu.add(0, 0, 0, context.getString(R.string.usage_chart_today))
        popup.menu.add(0, 1, 1, context.getString(R.string.recent_7_days_trend))
        popup.menu.add(0, 2, 2, context.getString(R.string.usage_chart_30_days))
        popup.setOnMenuItemClickListener { item ->
            usageChartRange = when (item.itemId) {
                0 -> DailyTrafficBarChartView.RangeMode.TodayHourly
                1 -> DailyTrafficBarChartView.RangeMode.Last7Days
                else -> DailyTrafficBarChartView.RangeMode.Last30Days
            }
            renderUsageChart()
            true
        }
        popup.show()
    }

    suspend fun setHealthChecking(checking: Boolean) {
        withContext(Dispatchers.Main) {
            binding.homeHealthCheckBtn.isEnabled = !checking
            binding.homeHealthCheckBtn.setText(if (checking) R.string.speed_testing else R.string.quick_speed_test)
            binding.homeHealthCheckBtn.alpha = if (checking) 0.6f else 1.0f
        }
    }

    suspend fun setAccessControlState(mode: AccessControlMode, packages: Set<String>) {
        accessControlMode = mode
        accessControlPackages = packages
    }

    suspend fun showProfilePicker(profiles: List<Pair<UUID, String>>, activeUuid: UUID?) {
        withContext(Dispatchers.Main) {
            if (profiles.isEmpty()) {
                launch { showToast(R.string.no_imported_profiles, ToastDuration.Short) }
                return@withContext
            }
            val labels = profiles.map { it.second }.toTypedArray()
            val checked = profiles.indexOfFirst { it.first == activeUuid }
            AlertDialog.Builder(context)
                .setTitle(R.string.quick_switch_profile)
                .setSingleChoiceItems(labels, checked) { dialog, which ->
                    val chosen = profiles.getOrNull(which)
                    if (chosen != null) {
                        request(Request.SelectProfile(chosen.first))
                    }
                    dialog.dismiss()
                }
                .setNeutralButton(R.string.manage_profiles) { _, _ ->
                    request(Action.OpenProfiles)
                }
                .setNegativeButton(R.string.cancel, null)
                .show()
        }
    }

    suspend fun setProxyHistory(snapshot: ProxyHistorySnapshot) {
        if (snapshot.profileId != currentProfileId) {
            currentProfileId = snapshot.profileId
            selectedPolicyGroup = null
            renderedSelectedPolicyGroup = "__RESET__"
        }
        rawAppGroupStats = snapshot.appGroupStats
        rawConnections = snapshot.recentConnections
        if (proxySection != ProxySection.Logs) {
            recomputeAndRenderConnections()
        }
    }

    suspend fun setConnections(connections: List<ConnectionInfo>) {
        rawConnections = connections
        if (proxySection != ProxySection.Logs) {
            recomputeAndRenderConnections()
        }
    }

    suspend fun setLogs(logs: List<LogMessage>) {
        if (logsPaused && logs.isNotEmpty()) return
        rawLogs = logs
        if (proxySection == ProxySection.Logs) {
            recomputeAndRenderLogs()
        }
    }

    private fun renderActiveProxySection() {
        launch {
            if (proxySection == ProxySection.Logs) {
                recomputeAndRenderLogs()
            } else {
                recomputeAndRenderConnections()
            }
        }
    }

    private suspend fun recomputeAndRenderLogs() {
        val snapshot = rawLogs
        val level = logLevelFilter
        val issuesOnly = logIssuesOnly
        val query = proxySearchQuery.trim().lowercase()

        val filtered = withContext(Dispatchers.Default) {
            snapshot.filter { msg ->
                val matchesCategory = if (issuesOnly) {
                    val lower = msg.message.lowercase()
                    msg.level == LogMessage.Level.Error ||
                        msg.level == LogMessage.Level.Warning ||
                        lower.contains("timeout") ||
                        lower.contains("error") ||
                        lower.contains("failed") ||
                        lower.contains("reject") ||
                        lower.contains("eof") ||
                        lower.contains("refused")
                } else {
                    level == null || msg.level == level
                }
                if (!matchesCategory) return@filter false
                if (query.isEmpty()) return@filter true
                msg.message.lowercase().contains(query) || msg.level.name.lowercase().contains(query)
            }
        }

        lastFilteredLogs = filtered

        withContext(Dispatchers.Main) {
            if (proxySection != ProxySection.Logs) return@withContext
            logAdapter.submit(filtered)
            if (!isRunning && snapshot.isEmpty()) {
                binding.proxySummaryText.text = context.getString(R.string.stopped)
            } else {
                binding.proxySummaryText.text = context.getString(
                    R.string.format_logs_summary,
                    filtered.size,
                    snapshot.size
                )
            }
            val empty = filtered.isEmpty()
            binding.proxyEmptyState.visibility = if (empty) View.VISIBLE else View.GONE
            binding.proxyEmptyState.text = context.getString(
                if (!isRunning && snapshot.isEmpty()) R.string.logs_empty_stopped else R.string.logs_empty_no_match
            )
        }
    }

    private suspend fun recomputeAndRenderConnections() {
        val statsSnapshot = rawAppGroupStats
        val connSnapshot = rawConnections
        val filter = proxyFilter
        val sortMode = proxySortMode
        val timeRange = appTimeRange
        val query = proxySearchQuery.trim().lowercase()

        val computed = withContext(Dispatchers.Default) {
            val resolvedConns = connSnapshot.map { conn ->
                conn to appMetaResolver.resolve(conn.uid, conn.process)
            }

            // Collect available policy groups ordered by cumulative persisted traffic
            val groupTraffic = LinkedHashMap<String, Long>()
            for (st in statsSnapshot) {
                if (st.policyGroup.isNotBlank() && st.policyGroup != "-") {
                    groupTraffic[st.policyGroup] = (groupTraffic[st.policyGroup] ?: 0L) + st.totalBytes
                }
            }
            for ((conn, _) in resolvedConns) {
                val grp = conn.policyGroup
                if (grp.isNotBlank() && grp != "-" && grp !in groupTraffic) {
                    groupTraffic[grp] = conn.totalBytes
                }
            }
            val availableGroups = groupTraffic.entries
                .sortedByDescending { it.value }
                .map { it.key }

            val activeGroup = selectedPolicyGroup?.takeIf { it in availableGroups }

            val filteredConns = resolvedConns.filter { (conn, meta) ->
                val matchesFilter = when (filter) {
                    ProxyFilter.Proxied -> conn.isProxied
                    ProxyFilter.All -> true
                    ProxyFilter.Direct -> conn.isDirect
                    ProxyFilter.Active -> conn.active
                }
                if (!matchesFilter) return@filter false

                if (activeGroup != null && conn.policyGroup != activeGroup) return@filter false

                if (query.isEmpty()) return@filter true

                meta.label.lowercase().contains(query) ||
                    meta.packageName.lowercase().contains(query) ||
                    conn.policyGroup.lowercase().contains(query) ||
                    conn.targetDisplay.lowercase().contains(query) ||
                    conn.ruleDisplay.lowercase().contains(query) ||
                    conn.chainDisplay.lowercase().contains(query)
            }.let { list ->
                when (sortMode) {
                    ProxySortMode.TotalTraffic -> list.sortedWith(
                        compareByDescending<Pair<ConnectionInfo, ResolvedAppMeta>> { it.first.totalBytes }
                            .thenByDescending { it.first.active }
                            .thenByDescending { it.first.startTime }
                    )
                    ProxySortMode.ActiveFirst -> list.sortedWith(
                        compareByDescending<Pair<ConnectionInfo, ResolvedAppMeta>> { it.first.active }
                            .thenByDescending { it.first.totalBytes }
                            .thenByDescending { it.first.startTime }
                    )
                    ProxySortMode.Recent -> list.sortedWith(
                        compareByDescending<Pair<ConnectionInfo, ResolvedAppMeta>> { it.first.startTime }
                            .thenByDescending { it.first.totalBytes }
                    )
                }
            }

            // Index recent connections by (packageName, policyGroup) for detail drilldown
            val connsByPkgGroup = resolvedConns.groupBy { (conn, meta) ->
                meta.packageName to conn.policyGroup
            }

            val apps = statsSnapshot.mapNotNull { stat ->
                val matchesFilter = when (filter) {
                    ProxyFilter.Proxied -> stat.isProxied
                    ProxyFilter.All -> true
                    ProxyFilter.Direct -> stat.isDirect
                    ProxyFilter.Active -> stat.activeCount > 0
                }
                if (!matchesFilter) return@mapNotNull null

                if (activeGroup != null && stat.policyGroup != activeGroup) return@mapNotNull null

                val meta = appMetaResolver.resolve(stat.uid, stat.packageKey)
                if (query.isNotEmpty()) {
                    val matched = meta.label.lowercase().contains(query) ||
                        meta.packageName.lowercase().contains(query) ||
                        stat.policyGroup.lowercase().contains(query) ||
                        stat.lastRule.lowercase().contains(query) ||
                        stat.lastHost.lowercase().contains(query) ||
                        stat.lastNode.lowercase().contains(query)
                    if (!matched) return@mapNotNull null
                }

                val displayUp = if (timeRange == AppTimeRange.Today) stat.todayUploadBytes else stat.uploadBytes
                val displayDown = if (timeRange == AppTimeRange.Today) stat.todayDownloadBytes else stat.downloadBytes
                val displayCount = if (timeRange == AppTimeRange.Today) stat.todayConnCount else stat.connCount

                if (timeRange == AppTimeRange.Today && displayUp == 0L && displayDown == 0L && displayCount == 0 && stat.activeCount == 0) {
                    return@mapNotNull null
                }

                val relatedConns = connsByPkgGroup[meta.packageName to stat.policyGroup]
                    ?.map { it.first }
                    ?: emptyList()

                ProxiedAppSummary(
                    key = "${meta.packageName}|${stat.policyGroup}",
                    packageName = meta.packageName,
                    label = meta.label,
                    icon = meta.icon,
                    policyGroup = stat.policyGroup.ifBlank { "-" },
                    uploadBytes = displayUp,
                    downloadBytes = displayDown,
                    activeCount = stat.activeCount,
                    totalCount = if (timeRange == AppTimeRange.Today) displayCount else displayCount.coerceAtLeast(relatedConns.size),
                    primaryRule = stat.lastRule.ifBlank { "-" },
                    lastNode = stat.lastNode,
                    hasProxied = stat.isProxied,
                    isReject = stat.isReject,
                    lastSeen = stat.lastSeen,
                    connections = relatedConns,
                )
            }.let { list ->
                when (sortMode) {
                    ProxySortMode.TotalTraffic -> list.sortedWith(
                        compareByDescending<ProxiedAppSummary> { it.totalBytes }
                            .thenByDescending { it.activeCount > 0 }
                            .thenByDescending { it.lastSeen }
                    )
                    ProxySortMode.ActiveFirst -> list.sortedWith(
                        compareByDescending<ProxiedAppSummary> { it.activeCount > 0 }
                            .thenByDescending { it.totalBytes }
                            .thenByDescending { it.lastSeen }
                    )
                    ProxySortMode.Recent -> list.sortedWith(
                        compareByDescending<ProxiedAppSummary> { it.lastSeen }
                            .thenByDescending { it.totalBytes }
                    )
                }
            }

            Triple(availableGroups, activeGroup, apps to filteredConns)
        }

        val availableGroups = computed.first
        val resolvedActiveGroup = computed.second
        val (apps, filteredConns) = computed.third

        withContext(Dispatchers.Main) {
            if (proxySection == ProxySection.Logs) return@withContext

            if (selectedPolicyGroup != resolvedActiveGroup) {
                selectedPolicyGroup = resolvedActiveGroup
            }
            renderPolicyGroupChips(availableGroups)

            val hasAnyPersisted = rawAppGroupStats.isNotEmpty() || rawConnections.isNotEmpty()
            if (!isRunning && !hasAnyPersisted) {
                binding.proxySummaryText.text = context.getString(R.string.stopped)
            } else {
                binding.proxySummaryText.text = context.getString(R.string.format_proxy_summary, apps.size, filteredConns.size)
            }

            if (proxySection == ProxySection.ByApp) {
                proxyAdapter.submitApps(apps)
                val empty = apps.isEmpty()
                binding.proxyEmptyState.visibility = if (empty) View.VISIBLE else View.GONE
                binding.proxyEmptyState.text = context.getString(
                    if (!hasAnyPersisted) R.string.proxy_empty_stopped else R.string.proxy_empty_no_match
                )
            } else {
                proxyAdapter.submitConnections(filteredConns)
                val empty = filteredConns.isEmpty()
                binding.proxyEmptyState.visibility = if (empty) View.VISIBLE else View.GONE
                binding.proxyEmptyState.text = context.getString(
                    if (!hasAnyPersisted) R.string.proxy_empty_stopped else R.string.proxy_empty_no_match
                )
            }
        }
    }

    private fun renderPolicyGroupChips(groups: List<String>) {
        val isLogs = proxySection == ProxySection.Logs
        if (isLogs || groups.isEmpty()) {
            binding.proxyGroupFilterScroll.visibility = View.GONE
            return
        }
        binding.proxyGroupFilterScroll.visibility = View.VISIBLE

        if (groups == renderedPolicyGroups && selectedPolicyGroup == renderedSelectedPolicyGroup) {
            return
        }
        renderedPolicyGroups = groups
        renderedSelectedPolicyGroup = selectedPolicyGroup

        val container = binding.proxyGroupFilterContainer
        container.removeAllViews()

        val density = context.resources.displayMetrics.density
        val padH = (10 * density).toInt()
        val padV = (5 * density).toInt()
        val marginEndPx = (6 * density).toInt()

        fun addChip(label: String, groupValue: String?, isLast: Boolean) {
            val tv = TextView(context).apply {
                text = label
                textSize = 12f
                isClickable = true
                isFocusable = true
                setPadding(padH, padV, padH, padV)
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply {
                    if (!isLast) marginEnd = marginEndPx
                }
                setOnClickListener {
                    selectedPolicyGroup = groupValue
                    renderActiveProxySection()
                }
            }
            applyChipStyle(tv, selectedPolicyGroup == groupValue)
            container.addView(tv)
        }

        addChip(context.getString(R.string.all_policy_groups), null, groups.isEmpty())
        groups.forEachIndexed { idx, grp ->
            addChip(grp, grp, idx == groups.lastIndex)
        }
    }

    private fun showAppConnectionsDialog(summary: ProxiedAppSummary) {
        val isLanClient = summary.packageName.startsWith("lan:")
        val validPkg = !isLanClient && summary.packageName.contains('.')
        val inList = validPkg && summary.packageName in accessControlPackages
        val accessActionLabel = when (accessControlMode) {
            AccessControlMode.AcceptSelected ->
                if (inList) R.string.action_remove_from_whitelist else R.string.action_add_to_whitelist
            AccessControlMode.DenySelected ->
                if (inList) R.string.action_unbypass_app else R.string.action_bypass_app
            AccessControlMode.AcceptAll ->
                R.string.action_bypass_app
        }

        val builder = AlertDialog.Builder(context)
            .setTitle("${summary.label} · ${summary.policyGroup} (${summary.totalCount})")
            .setPositiveButton(R.string.ok, null)

        if (validPkg) {
            builder.setNegativeButton(accessActionLabel) { _, _ ->
                request(Request.ToggleAppBypass(summary.packageName, summary.label))
            }
            builder.setNeutralButton(R.string.action_copy_process_rule) { _, _ ->
                val ruleLine = "PROCESS-NAME,${summary.packageName}"
                context.getSystemService<ClipboardManager>()
                    ?.setPrimaryClip(ClipData.newPlainText("clash_rule", ruleLine))
                launch { showToast(R.string.copied, ToastDuration.Short) }
            }
        } else if (isLanClient) {
            val clientIp = summary.packageName.removePrefix("lan:").trim()
            if (clientIp.isNotBlank() && clientIp != "shared") {
                builder.setNeutralButton(R.string.action_copy_process_rule) { _, _ ->
                    val ruleLine = "SRC-IP-CIDR,$clientIp/32"
                    context.getSystemService<ClipboardManager>()
                        ?.setPrimaryClip(ClipData.newPlainText("clash_rule", ruleLine))
                    launch { showToast(R.string.copied, ToastDuration.Short) }
                }
            }
        }

        if (summary.connections.isEmpty()) {
            val msg = buildString {
                append("${context.getString(R.string.label_group_prefix, summary.policyGroup)}\n")
                append("${context.getString(R.string.label_rule_prefix, summary.primaryRule)}\n")
                if (summary.lastNode.isNotBlank()) {
                    append("${context.getString(R.string.label_node_prefix, summary.lastNode)}\n")
                }
                append("↑ ${summary.uploadBytes.formatTrafficBytes()}  ↓ ${summary.downloadBytes.formatTrafficBytes()}  (${summary.totalBytes.formatTrafficBytes()})\n")
                append(context.getString(R.string.format_app_history_count, summary.totalCount))
            }
            builder.setMessage(msg).show()
            return
        }

        val items = summary.connections.take(50).map { conn ->
            val state = if (conn.active) context.getString(R.string.status_active) else context.getString(R.string.status_closed)
            buildString {
                append("[${conn.network.uppercase()} · $state] ${conn.targetDisplay}\n")
                append("${context.getString(R.string.label_group_prefix, conn.policyGroup)}  ·  ${context.getString(R.string.label_node_prefix, conn.outboundNode.ifBlank { "-" })}\n")
                append("${context.getString(R.string.label_rule_prefix, conn.ruleDisplay)}  ·  ")
                append("↑ ${conn.upload.formatTrafficBytes()} ↓ ${conn.download.formatTrafficBytes()}")
            }
        }.toTypedArray()

        builder
            .setItems(items) { _, which ->
                val conn = summary.connections.getOrNull(which) ?: return@setItems
                copyConnectionSummary(
                    conn,
                    ResolvedAppMeta(summary.packageName, summary.label, summary.icon)
                )
            }
            .show()
    }

    private fun copyConnectionSummary(conn: ConnectionInfo, meta: ResolvedAppMeta) {
        val text = "${meta.label} (${meta.packageName}) | ${conn.targetDisplay} | ${conn.ruleDisplay} -> ${conn.chainDisplay}"
        context.getSystemService<ClipboardManager>()
            ?.setPrimaryClip(ClipData.newPlainText("connection_info", text))
        launch {
            showToast(R.string.copied, ToastDuration.Short)
        }
    }

    private fun showLogDetailDialog(msg: LogMessage) {
        val body = buildString {
            append("[${msg.level.name.uppercase()}] ${logDetailTimeFormat.format(msg.time)}\n\n")
            append(msg.message)
        }
        AlertDialog.Builder(context)
            .setTitle(R.string.log_detail_title)
            .setMessage(body)
            .setPositiveButton(R.string.copy) { _, _ -> copyLogMessage(msg) }
            .setNegativeButton(R.string.ok, null)
            .show()
    }

    private fun copyLogMessage(msg: LogMessage) {
        val text = "[${msg.level.name}] ${msg.message}"
        context.getSystemService<ClipboardManager>()
            ?.setPrimaryClip(ClipData.newPlainText("log_message", text))
        launch {
            showToast(R.string.copied, ToastDuration.Short)
        }
    }

    private fun updateProxySectionUi() {
        val isLogs = proxySection == ProxySection.Logs
        val isByApp = proxySection == ProxySection.ByApp
        binding.connFilterGroup.visibility = if (isLogs) View.GONE else View.VISIBLE
        binding.logFilterGroup.visibility = if (isLogs) View.VISIBLE else View.GONE
        binding.btnProxyClearLogs.visibility = if (isLogs) View.VISIBLE else View.GONE
        binding.chipTimeRange.visibility = if (isByApp) View.VISIBLE else View.GONE
        binding.chipSortMode.visibility = if (isLogs) View.GONE else View.VISIBLE
        binding.proxyGroupFilterScroll.visibility = if (isLogs || renderedPolicyGroups.isEmpty()) View.GONE else View.VISIBLE
        binding.proxyConnectionsList.visibility = if (isLogs) View.GONE else View.VISIBLE
        binding.proxyLogsList.visibility = if (isLogs) View.VISIBLE else View.GONE
        binding.proxySearchInput.setHint(
            if (isLogs) R.string.search_logs_hint else R.string.search_connections_hint
        )

        binding.chipTimeRange.setText(
            if (appTimeRange == AppTimeRange.Today) R.string.range_today else R.string.range_all_time
        )
        applyChipStyle(binding.chipTimeRange, appTimeRange == AppTimeRange.Today)

        binding.chipSortMode.setText(
            when (proxySortMode) {
                ProxySortMode.TotalTraffic -> R.string.sort_total_traffic
                ProxySortMode.ActiveFirst -> R.string.sort_active_first
                ProxySortMode.Recent -> R.string.sort_recent
            }
        )
        applyChipStyle(binding.chipSortMode, proxySortMode == ProxySortMode.TotalTraffic)

        applyChipStyle(binding.chipViewApps, proxySection == ProxySection.ByApp)
        applyChipStyle(binding.chipViewConns, proxySection == ProxySection.ByConnection)
        applyChipStyle(binding.chipViewLogs, proxySection == ProxySection.Logs)

        applyChipStyle(binding.chipFilterProxied, proxyFilter == ProxyFilter.Proxied)
        applyChipStyle(binding.chipFilterAll, proxyFilter == ProxyFilter.All)
        applyChipStyle(binding.chipFilterDirect, proxyFilter == ProxyFilter.Direct)
        applyChipStyle(binding.chipFilterActive, proxyFilter == ProxyFilter.Active)

        binding.chipLogPause.setText(if (logsPaused) R.string.log_resume else R.string.log_pause)
        applyChipStyle(binding.chipLogPause, logsPaused, customSelectedColor = pauseHighlightColor)
        applyChipStyle(binding.chipLogIssues, logIssuesOnly, customSelectedColor = issueHighlightColor)
        applyChipStyle(binding.chipLogAll, !logIssuesOnly && logLevelFilter == null)
        applyChipStyle(binding.chipLogInfo, !logIssuesOnly && logLevelFilter == LogMessage.Level.Info)
        applyChipStyle(binding.chipLogWarn, !logIssuesOnly && logLevelFilter == LogMessage.Level.Warning)
        applyChipStyle(binding.chipLogError, !logIssuesOnly && logLevelFilter == LogMessage.Level.Error)
        applyChipStyle(binding.chipLogDebug, !logIssuesOnly && logLevelFilter == LogMessage.Level.Debug)
        applyChipStyle(binding.chipLogExport, false)
        renderUsageChart()
    }

    private fun applyChipStyle(view: TextView, selected: Boolean, customSelectedColor: Int = primaryColor) {
        val density = context.resources.displayMetrics.density
        val bg = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = 999f * density
            if (selected) {
                setColor(customSelectedColor)
            } else {
                setColor(Color.parseColor("#18808080"))
            }
        }
        view.background = bg
        view.setTextColor(if (selected) Color.WHITE else normalTextColor)
        view.alpha = if (selected) 1.0f else 0.8f
    }

    suspend fun setProxyOverview(groups: List<ProxyGroupOverview>) {
        withContext(Dispatchers.Main) {
            val container = binding.homeProxyGroupsContainer
            container.removeAllViews()

            if (groups.isEmpty()) {
                val empty = TextView(context).apply {
                    text = context.getString(R.string.no_selectable_groups)
                    alpha = 0.6f
                    val padH = (14 * resources.displayMetrics.density).toInt()
                    val padV = (10 * resources.displayMetrics.density).toInt()
                    setPadding(padH, padV, padH, padV)
                }
                container.addView(empty)
                return@withContext
            }

            val inflater = context.layoutInflater

            groups.forEachIndexed { index, group ->
                if (index > 0) {
                    val divider = View(context).apply {
                        layoutParams = LinearLayout.LayoutParams(
                            LinearLayout.LayoutParams.MATCH_PARENT,
                            (1 * resources.displayMetrics.density).toInt().coerceAtLeast(1)
                        ).apply {
                            marginStart = (14 * resources.displayMetrics.density).toInt()
                            marginEnd = (14 * resources.displayMetrics.density).toInt()
                        }
                        setBackgroundColor(Color.parseColor("#14808080"))
                    }
                    container.addView(divider)
                }

                val row = inflater.inflate(R.layout.item_home_proxy_group, container, false)
                val groupNameTv = row.findViewById<TextView>(R.id.group_name)
                val currentNodeTv = row.findViewById<TextView>(R.id.current_node)
                val delayTv = row.findViewById<TextView>(R.id.node_delay)

                groupNameTv.text = group.groupName
                currentNodeTv.text = group.currentNode.ifBlank { "-" }

                when {
                    group.delay in 1..299 -> {
                        delayTv.text = "${group.delay} ms"
                        delayTv.setTextColor(Color.parseColor("#0F8B6D"))
                    }
                    group.delay in 300..799 -> {
                        delayTv.text = "${group.delay} ms"
                        delayTv.setTextColor(Color.parseColor("#D97706"))
                    }
                    group.delay >= 800 && group.delay < 65535 -> {
                        delayTv.text = "${group.delay} ms"
                        delayTv.setTextColor(Color.parseColor("#DC2626"))
                    }
                    else -> {
                        delayTv.text = if (group.selectable) context.getString(R.string.view_all_nodes) else "-"
                        delayTv.setTextColor(primaryColor)
                    }
                }

                row.setOnClickListener {
                    if (group.selectable && group.proxies.isNotEmpty()) {
                        showQuickNodePicker(group)
                    } else {
                        request(Action.OpenProxy)
                    }
                }

                container.addView(row)
            }
        }
    }

    private fun showQuickNodePicker(group: ProxyGroupOverview) {
        val labels = group.proxies.map { proxy ->
            val delayStr = if (proxy.delay in 1..65534) " (${proxy.delay} ms)" else ""
            "${proxy.name}$delayStr"
        }.toTypedArray()

        val checkedIndex = group.proxies.indexOfFirst { it.name == group.currentNode }

        AlertDialog.Builder(context)
            .setTitle(context.getString(R.string.select_node_for_group, group.groupName))
            .setSingleChoiceItems(labels, checkedIndex) { dialog, which ->
                val chosen = group.proxies.getOrNull(which)
                if (chosen != null) {
                    request(Request.QuickSelectProxy(group.groupName, chosen.name))
                }
                dialog.dismiss()
            }
            .setNegativeButton(R.string.cancel, null)
            .setNeutralButton(R.string.view_all_nodes) { _, _ ->
                request(Action.OpenProxy)
            }
            .show()
    }

    suspend fun showModePicker() {
        withContext(Dispatchers.Main) {
            val modes = arrayOf(
                TunnelState.Mode.Rule,
                TunnelState.Mode.Global,
                TunnelState.Mode.Direct,
            )
            val labels = arrayOf(
                context.getString(R.string.rule_mode),
                context.getString(R.string.global_mode),
                context.getString(R.string.direct_mode),
            )
            val checked = modes.indexOf(currentMode).coerceAtLeast(0)

            AlertDialog.Builder(context)
                .setTitle(R.string.mode)
                .setSingleChoiceItems(labels, checked) { dialog, which ->
                    request(Request.SetMode(modes[which]))
                    dialog.dismiss()
                }
                .setNegativeButton(R.string.cancel, null)
                .show()
        }
    }

    suspend fun confirmClearConnections(): Boolean = withContext(Dispatchers.Main) {
        kotlinx.coroutines.suspendCancellableCoroutine<Boolean> { cont ->
            val dialog = AlertDialog.Builder(context)
                .setTitle(R.string.clear_connections)
                .setMessage(R.string.clear_connections_confirm)
                .setPositiveButton(R.string.ok) { _, _ ->
                    if (cont.isActive) cont.resumeWith(Result.success(true))
                }
                .setNegativeButton(R.string.cancel) { _, _ ->
                    if (cont.isActive) cont.resumeWith(Result.success(false))
                }
                .setOnCancelListener {
                    if (cont.isActive) cont.resumeWith(Result.success(false))
                }
                .show()
            cont.invokeOnCancellation { dialog.dismiss() }
        }
    }

    suspend fun confirmResetStats(): Boolean = withContext(Dispatchers.Main) {
        kotlinx.coroutines.suspendCancellableCoroutine<Boolean> { cont ->
            val dialog = AlertDialog.Builder(context)
                .setTitle(R.string.traffic_usage_stats)
                .setMessage(R.string.reset_stats_confirm)
                .setPositiveButton(R.string.ok) { _, _ ->
                    if (cont.isActive) cont.resumeWith(Result.success(true))
                }
                .setNegativeButton(R.string.cancel) { _, _ ->
                    if (cont.isActive) cont.resumeWith(Result.success(false))
                }
                .setOnCancelListener {
                    if (cont.isActive) cont.resumeWith(Result.success(false))
                }
                .show()
            cont.invokeOnCancellation { dialog.dismiss() }
        }
    }

    suspend fun setMode(mode: TunnelState.Mode) {
        currentMode = mode
        withContext(Dispatchers.Main) {
            binding.mode = when (mode) {
                TunnelState.Mode.Direct -> context.getString(R.string.direct_mode)
                TunnelState.Mode.Global -> context.getString(R.string.global_mode)
                TunnelState.Mode.Rule -> context.getString(R.string.rule_mode)
                else -> context.getString(R.string.rule_mode)
            }
            binding.modeShort = when (mode) {
                TunnelState.Mode.Direct -> context.getString(R.string.mode_direct_short)
                TunnelState.Mode.Global -> context.getString(R.string.mode_global_short)
                TunnelState.Mode.Rule -> context.getString(R.string.mode_rule_short)
                else -> context.getString(R.string.mode_rule_short)
            }
        }
    }

    suspend fun setHasProviders(has: Boolean) {
        withContext(Dispatchers.Main) {
            binding.hasProviders = has
        }
    }

    suspend fun showAbout(versionName: String) {
        withContext(Dispatchers.Main) {
            val aboutBinding = DesignAboutBinding.inflate(context.layoutInflater).apply {
                this.versionName = versionName
            }

            AlertDialog.Builder(context)
                .setView(aboutBinding.root)
                .show()
        }
    }

    private var lanShareDialogUpdater: ((LanShareState) -> Unit)? = null

    private fun lanInterfaceLabel(type: LanInterfaceType): String = when (type) {
        LanInterfaceType.Hotspot -> context.getString(R.string.lan_share_type_hotspot)
        LanInterfaceType.UsbTethering -> context.getString(R.string.lan_share_type_usb)
        LanInterfaceType.Bluetooth -> context.getString(R.string.lan_share_type_bt)
        LanInterfaceType.Wifi -> context.getString(R.string.lan_share_type_wifi)
        LanInterfaceType.Other -> context.getString(R.string.lan_share_type_other)
    }

    private fun formatLanPortSubtitle(state: LanShareState): String = when (state.portLabelType) {
        LanShareState.PortType.Mixed -> context.getString(R.string.lan_share_port_mixed, state.port)
        LanShareState.PortType.Http -> context.getString(R.string.lan_share_port_http, state.port)
        LanShareState.PortType.Socks -> context.getString(R.string.lan_share_port_socks, state.port)
        LanShareState.PortType.Default -> context.getString(R.string.lan_share_port_default, state.port)
    }

    suspend fun setLanShareState(state: LanShareState) {
        withContext(Dispatchers.Main) {
            binding.lanShareSummary = if (!state.allowLan) {
                context.getString(R.string.lan_share_summary_disabled)
            } else {
                val primary = state.preferredEndpoint
                if (primary != null) {
                    context.getString(
                        R.string.lan_share_summary_enabled_addr,
                        lanInterfaceLabel(primary.type),
                        primary.ip,
                        state.port
                    )
                } else {
                    context.getString(R.string.lan_share_summary_enabled_no_addr, state.port)
                }
            }
            lanShareDialogUpdater?.invoke(state)
        }
    }

    suspend fun showLanShareDialog(initialState: LanShareState) {
        withContext(Dispatchers.Main) {
            val contentView = context.layoutInflater.inflate(R.layout.dialog_lan_share, null)
            val switchView = contentView.findViewById<SwitchMaterial>(R.id.lan_share_switch)
            val portSubtitle = contentView.findViewById<TextView>(R.id.lan_share_port_subtitle)
            val warningView = contentView.findViewById<TextView>(R.id.lan_share_warning)
            val deviceCountView = contentView.findViewById<TextView>(R.id.lan_share_device_count)
            val todayTotalView = contentView.findViewById<TextView>(R.id.lan_share_today_total)
            val todayDetailView = contentView.findViewById<TextView>(R.id.lan_share_today_detail)
            val allTotalView = contentView.findViewById<TextView>(R.id.lan_share_all_total)
            val allDetailView = contentView.findViewById<TextView>(R.id.lan_share_all_detail)
            val refreshBtn = contentView.findViewById<TextView>(R.id.btn_lan_share_refresh)
            val endpointsContainer = contentView.findViewById<LinearLayout>(R.id.lan_endpoints_container)
            val emptyView = contentView.findViewById<TextView>(R.id.lan_endpoints_empty)
            val tipView = contentView.findViewById<TextView>(R.id.lan_share_tip)

            var suppressSwitch = false

            fun bindState(state: LanShareState) {
                suppressSwitch = true
                switchView.isChecked = state.allowLan
                suppressSwitch = false

                portSubtitle.text = formatLanPortSubtitle(state)
                tipView.text = context.getString(R.string.lan_share_tip, state.port)

                deviceCountView.text = context.getString(R.string.lan_share_stats_devices, state.lanDeviceCount)
                todayTotalView.text = state.lanTodayTotal.formatTrafficBytes()
                todayDetailView.text = "↑ ${state.lanTodayUpload.formatTrafficBytes()}  ↓ ${state.lanTodayDownload.formatTrafficBytes()}"
                allTotalView.text = state.lanTotalBytes.formatTrafficBytes()
                allDetailView.text = "↑ ${state.lanTotalUpload.formatTrafficBytes()}  ↓ ${state.lanTotalDownload.formatTrafficBytes()}"

                val warnings = buildList {
                    if (state.allowLan && !state.clashRunning) {
                        add(context.getString(R.string.lan_share_warn_stopped))
                    }
                    if (state.allowLan && !state.bypassPrivateNetwork) {
                        add(context.getString(R.string.lan_share_warn_private_network))
                    }
                }
                if (warnings.isEmpty()) {
                    warningView.visibility = View.GONE
                } else {
                    warningView.text = warnings.joinToString("\n")
                    warningView.visibility = View.VISIBLE
                }

                endpointsContainer.removeAllViews()
                if (state.endpoints.isEmpty()) {
                    emptyView.visibility = View.VISIBLE
                } else {
                    emptyView.visibility = View.GONE
                    val density = context.resources.displayMetrics.density
                    state.endpoints.forEachIndexed { idx, ep ->
                        endpointsContainer.addView(
                            buildEndpointCard(endpointsContainer, ep, state.port, density, idx > 0)
                        )
                    }
                }
            }

            switchView.setOnCheckedChangeListener { _, isChecked ->
                if (!suppressSwitch) {
                    request(Request.ToggleLanShare(isChecked))
                }
            }

            refreshBtn.setOnClickListener {
                request(Action.RefreshSettingsData)
            }

            bindState(initialState)
            lanShareDialogUpdater = ::bindState

            val dialog = AlertDialog.Builder(context)
                .setTitle(R.string.lan_share_title)
                .setView(contentView)
                .setPositiveButton(R.string.lan_share_done, null)
                .setNeutralButton(R.string.lan_share_advanced_port) { _, _ ->
                    request(Action.OpenOverrideSettings)
                }
                .setOnDismissListener {
                    lanShareDialogUpdater = null
                }
                .show()
            dialog.setOnCancelListener {
                lanShareDialogUpdater = null
            }
        }
    }

    private fun buildEndpointCard(
        parent: LinearLayout,
        endpoint: LanEndpoint,
        port: Int,
        density: Float,
        addTopMargin: Boolean,
    ): View {
        val card = context.layoutInflater.inflate(
            R.layout.item_lan_endpoint,
            parent,
            false
        ) as MaterialCardView

        val lp = card.layoutParams as LinearLayout.LayoutParams
        lp.topMargin = if (addTopMargin) (8 * density).toInt() else 0
        card.layoutParams = lp

        val isHotspot = endpoint.type == LanInterfaceType.Hotspot
        if (isHotspot) {
            card.strokeColor = (primaryColor and 0x00FFFFFF) or 0x55000000
        }

        val badge = card.findViewById<TextView>(R.id.lan_endpoint_badge)
        val addrView = card.findViewById<TextView>(R.id.lan_endpoint_addr)
        val ifaceView = card.findViewById<TextView>(R.id.lan_endpoint_iface)

        badge.text = lanInterfaceLabel(endpoint.type)
        if (isHotspot) {
            badge.setTextColor(primaryColor)
            badge.background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = 999f * density
                setColor((primaryColor and 0x00FFFFFF) or 0x1F000000)
            }
        } else {
            val onSurface = context.resolveThemedColor(com.google.android.material.R.attr.colorOnSurface)
            if (onSurface != 0) {
                badge.setTextColor((onSurface and 0x00FFFFFF) or 0xB3000000.toInt())
            }
        }

        addrView.text = "${endpoint.ip}:$port"
        ifaceView.text = endpoint.interfaceName

        card.setOnClickListener {
            val clipboard = context.getSystemService<ClipboardManager>()
            clipboard?.setPrimaryClip(ClipData.newPlainText("proxy-ip", endpoint.ip))
            Toast.makeText(
                context,
                context.getString(R.string.lan_share_copied_ip, endpoint.ip, port),
                Toast.LENGTH_SHORT
            ).show()
        }
        card.setOnLongClickListener {
            val full = "${endpoint.ip}:$port"
            val clipboard = context.getSystemService<ClipboardManager>()
            clipboard?.setPrimaryClip(ClipData.newPlainText("proxy-host-port", full))
            Toast.makeText(
                context,
                context.getString(R.string.lan_share_copied_host_port, endpoint.ip, port),
                Toast.LENGTH_SHORT
            ).show()
            true
        }

        return card
    }

    class UpdateProgressHandle(
        private val dialog: AlertDialog,
        private val statusView: TextView,
        private val progressBar: ProgressBar,
        private val context: Context,
    ) {
        suspend fun update(downloaded: Long, total: Long) {
            withContext(Dispatchers.Main) {
                if (!dialog.isShowing) return@withContext
                if (total > 0L) {
                    val percent = ((downloaded * 100L) / total).toInt().coerceIn(0, 100)
                    progressBar.isIndeterminate = false
                    progressBar.progress = percent
                    statusView.text = context.getString(
                        R.string.update_downloading_progress,
                        downloaded.formatTrafficBytes(),
                        total.formatTrafficBytes(),
                        percent,
                    )
                } else {
                    progressBar.isIndeterminate = true
                    statusView.text = context.getString(
                        R.string.update_downloading_unknown_total,
                        downloaded.formatTrafficBytes(),
                    )
                }
            }
        }

        suspend fun dismiss() {
            withContext(Dispatchers.Main) {
                if (dialog.isShowing) {
                    dialog.dismiss()
                }
            }
        }
    }

    suspend fun setUpdateSummary(text: String) {
        withContext(Dispatchers.Main) {
            binding.updateSummary = text
        }
    }

    suspend fun showUpdateAvailableDialog(
        info: AppUpdateInfo,
        allowSkip: Boolean,
        onDownload: () -> Unit,
        onBrowser: () -> Unit,
        onSkip: () -> Unit,
    ) {
        withContext(Dispatchers.Main) {
            val sizeText = if (info.sizeBytes > 0L) {
                val abiPart = info.matchedAbi.takeIf { it.isNotBlank() }?.let { "$it · " }.orEmpty()
                "$abiPart${info.sizeBytes.formatTrafficBytes()}"
            } else {
                info.matchedAbi.ifBlank { "APK" }
            }
            val metaLine = context.getString(
                R.string.update_dialog_meta,
                info.currentVersion,
                info.latestVersion,
                sizeText,
            )
            val notes = info.releaseNotes.ifBlank {
                context.getString(R.string.update_dialog_no_notes)
            }
            val message = buildString {
                append(metaLine)
                if (info.publishedAt.isNotBlank()) {
                    append("\n")
                    append(info.publishedAt)
                }
                append("\n\n")
                append(notes)
            }

            val builder = AlertDialog.Builder(context)
                .setTitle(context.getString(R.string.update_dialog_title, info.latestVersion))
                .setMessage(message)

            if (info.hasDirectApk) {
                builder.setPositiveButton(R.string.update_now) { _, _ -> onDownload() }
                builder.setNeutralButton(R.string.update_open_browser) { _, _ -> onBrowser() }
            } else {
                builder.setPositiveButton(R.string.update_open_browser) { _, _ -> onBrowser() }
            }

            if (allowSkip) {
                builder.setNegativeButton(R.string.update_skip_version) { _, _ -> onSkip() }
            } else {
                builder.setNegativeButton(R.string.update_later, null)
            }

            builder.show()
        }
    }

    suspend fun showUpdateDownloadDialog(
        info: AppUpdateInfo,
        onCancel: () -> Unit,
    ): UpdateProgressHandle = withContext(Dispatchers.Main) {
        val view = context.layoutInflater.inflate(R.layout.dialog_update_progress, null)
        val statusView = view.findViewById<TextView>(R.id.update_progress_status)
        val progressBar = view.findViewById<ProgressBar>(R.id.update_progress_bar)

        val dialog = AlertDialog.Builder(context)
            .setTitle(context.getString(R.string.update_downloading_title, info.latestVersion))
            .setView(view)
            .setCancelable(false)
            .setNegativeButton(R.string.cancel) { _, _ -> onCancel() }
            .show()

        UpdateProgressHandle(dialog, statusView, progressBar, context)
    }

    suspend fun showUnknownSourcesPermissionDialog(onOpenSettings: () -> Unit) {
        withContext(Dispatchers.Main) {
            AlertDialog.Builder(context)
                .setTitle(R.string.update_install_permission_title)
                .setMessage(R.string.update_install_permission_message)
                .setPositiveButton(R.string.update_install_go_settings) { _, _ -> onOpenSettings() }
                .setNegativeButton(R.string.cancel, null)
                .show()
        }
    }

    private fun switchTab(tabId: Int) {
        activeTabId = tabId
        binding.tabHome.visibility = if (tabId == R.id.nav_home) View.VISIBLE else View.GONE
        binding.tabProxy.visibility = if (tabId == R.id.nav_proxy) View.VISIBLE else View.GONE
        binding.tabSettings.visibility = if (tabId == R.id.nav_settings) View.VISIBLE else View.GONE
        when (tabId) {
            R.id.nav_home -> request(Action.RefreshHomeData)
            R.id.nav_proxy -> request(Action.RefreshProxyData)
            R.id.nav_settings -> request(Action.RefreshSettingsData)
        }
    }

    init {
        binding.self = this

        binding.colorClashStarted = primaryColor
        binding.colorClashStopped = context.resolveThemedColor(R.attr.colorClashStopped)

        binding.proxyConnectionsList.layoutManager = LinearLayoutManager(context)
        binding.proxyConnectionsList.adapter = proxyAdapter

        binding.proxyLogsList.layoutManager = LinearLayoutManager(context)
        binding.proxyLogsList.adapter = logAdapter

        binding.chipViewApps.setOnClickListener {
            proxySection = ProxySection.ByApp
            updateProxySectionUi()
            renderActiveProxySection()
            request(Action.RefreshProxyData)
        }
        binding.chipViewConns.setOnClickListener {
            proxySection = ProxySection.ByConnection
            updateProxySectionUi()
            renderActiveProxySection()
            request(Action.RefreshProxyData)
        }
        binding.chipViewLogs.setOnClickListener {
            proxySection = ProxySection.Logs
            updateProxySectionUi()
            renderActiveProxySection()
            request(Action.RefreshProxyData)
        }

        binding.chipFilterProxied.setOnClickListener {
            proxyFilter = ProxyFilter.Proxied
            updateProxySectionUi()
            renderActiveProxySection()
        }
        binding.chipFilterAll.setOnClickListener {
            proxyFilter = ProxyFilter.All
            updateProxySectionUi()
            renderActiveProxySection()
        }
        binding.chipFilterDirect.setOnClickListener {
            proxyFilter = ProxyFilter.Direct
            updateProxySectionUi()
            renderActiveProxySection()
        }
        binding.chipFilterActive.setOnClickListener {
            proxyFilter = ProxyFilter.Active
            updateProxySectionUi()
            renderActiveProxySection()
        }

        binding.btnUsageChartRange.setOnClickListener { view ->
            showUsageChartRangeMenu(view)
        }

        binding.chipTimeRange.setOnClickListener {
            appTimeRange = if (appTimeRange == AppTimeRange.AllTime) AppTimeRange.Today else AppTimeRange.AllTime
            updateProxySectionUi()
            renderActiveProxySection()
        }

        binding.chipSortMode.setOnClickListener {
            proxySortMode = when (proxySortMode) {
                ProxySortMode.TotalTraffic -> ProxySortMode.ActiveFirst
                ProxySortMode.ActiveFirst -> ProxySortMode.Recent
                ProxySortMode.Recent -> ProxySortMode.TotalTraffic
            }
            updateProxySectionUi()
            renderActiveProxySection()
        }

        binding.chipLogPause.setOnClickListener {
            logsPaused = !logsPaused
            updateProxySectionUi()
            if (!logsPaused) {
                renderActiveProxySection()
            }
        }
        binding.chipLogIssues.setOnClickListener {
            logIssuesOnly = !logIssuesOnly
            if (logIssuesOnly) logLevelFilter = null
            updateProxySectionUi()
            renderActiveProxySection()
        }
        binding.chipLogAll.setOnClickListener {
            logIssuesOnly = false
            logLevelFilter = null
            updateProxySectionUi()
            renderActiveProxySection()
        }
        binding.chipLogInfo.setOnClickListener {
            logIssuesOnly = false
            logLevelFilter = LogMessage.Level.Info
            updateProxySectionUi()
            renderActiveProxySection()
        }
        binding.chipLogWarn.setOnClickListener {
            logIssuesOnly = false
            logLevelFilter = LogMessage.Level.Warning
            updateProxySectionUi()
            renderActiveProxySection()
        }
        binding.chipLogError.setOnClickListener {
            logIssuesOnly = false
            logLevelFilter = LogMessage.Level.Error
            updateProxySectionUi()
            renderActiveProxySection()
        }
        binding.chipLogDebug.setOnClickListener {
            logIssuesOnly = false
            logLevelFilter = LogMessage.Level.Debug
            updateProxySectionUi()
            renderActiveProxySection()
        }
        binding.chipLogExport.setOnClickListener {
            val logsToExport = lastFilteredLogs.take(300)
            if (logsToExport.isEmpty()) {
                launch { showToast(R.string.log_export_empty, ToastDuration.Short) }
                return@setOnClickListener
            }
            val text = buildString {
                for (m in logsToExport) {
                    append('[')
                    append(logDetailTimeFormat.format(m.time))
                    append("][")
                    append(m.level.name.uppercase())
                    append("] ")
                    append(m.message)
                    append('\n')
                }
            }
            request(Request.ExportLogs(text))
        }

        binding.proxySearchInput.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                proxySearchQuery = s?.toString().orEmpty()
                renderActiveProxySection()
            }
        })

        updateProxySectionUi()

        binding.bottomNav.setOnItemSelectedListener { item ->
            switchTab(item.itemId)
            true
        }
        binding.bottomNav.selectedItemId = R.id.nav_home
    }

    fun request(action: Action) {
        val actual = if (action == Action.ClearConnections && proxySection == ProxySection.Logs) {
            Action.ClearLogs
        } else {
            action
        }
        requests.trySend(Request.Simple(actual))
    }

    fun request(request: Request) {
        requests.trySend(request)
    }
}
