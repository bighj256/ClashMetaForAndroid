package com.github.kr328.clash

import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.result.contract.ActivityResultContracts.RequestPermission
import androidx.core.content.ContextCompat
import androidx.core.content.pm.ShortcutInfoCompat
import androidx.core.content.pm.ShortcutManagerCompat
import androidx.core.graphics.drawable.IconCompat
import com.github.kr328.clash.common.constants.Intents
import com.github.kr328.clash.common.util.intent
import com.github.kr328.clash.core.Clash
import com.github.kr328.clash.core.bridge.Bridge
import com.github.kr328.clash.core.model.LogRecord
import com.github.kr328.clash.design.MainDesign
import com.github.kr328.clash.design.model.AppUpdateInfo
import com.github.kr328.clash.design.model.LanNetworkDetector
import com.github.kr328.clash.design.model.LanShareState
import com.github.kr328.clash.design.ui.ToastDuration
import com.github.kr328.clash.service.data.ProxyHistorySnapshot
import com.github.kr328.clash.service.data.TrafficHistorySnapshot
import com.github.kr328.clash.service.data.TrafficStatsSummary
import com.github.kr328.clash.service.model.AccessControlMode
import com.github.kr328.clash.service.remote.IClashManager
import com.github.kr328.clash.service.remote.IProfileManager
import com.github.kr328.clash.service.store.ServiceStore
import com.github.kr328.clash.util.AppUpdater
import com.github.kr328.clash.util.startClashService
import com.github.kr328.clash.util.stopClashService
import com.github.kr328.clash.util.withClash
import com.github.kr328.clash.util.withProfile
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.util.concurrent.TimeUnit
import com.github.kr328.clash.design.R as DesignR

class MainActivity : BaseActivity<MainDesign>() {
    private var fetchJob: Job? = null
    private var homeRefreshJob: Job? = null
    private var proxyRefreshJob: Job? = null
    private var updateCheckJob: Job? = null
    private var updateDownloadJob: Job? = null
    private var pendingInstallApk: File? = null

    private suspend fun <T> withClashSafe(
        timeoutMs: Long = 2500L,
        block: suspend IClashManager.() -> T,
    ): T? {
        return runCatching {
            withTimeoutOrNull(timeoutMs) {
                withClash(block = block)
            }
        }.getOrNull()
    }

    private suspend fun <T> withProfileSafe(
        timeoutMs: Long = 2500L,
        block: suspend IProfileManager.() -> T,
    ): T? {
        return runCatching {
            withTimeoutOrNull(timeoutMs) {
                withProfile(block = block)
            }
        }.getOrNull()
    }

    private fun triggerFetch(design: MainDesign) {
        fetchJob?.cancel()
        fetchJob = launch {
            design.fetch()
        }
    }

    private fun triggerHomeRefresh(design: MainDesign) {
        homeRefreshJob?.cancel()
        homeRefreshJob = launch {
            if (clashRunning) {
                design.fetchTrafficHistory()
            }
            design.fetchTrafficStats()
        }
    }

    private fun triggerProxyRefresh(design: MainDesign) {
        proxyRefreshJob?.cancel()
        proxyRefreshJob = launch {
            if (design.isViewingLogs) {
                if (clashRunning) {
                    design.fetchLogs()
                }
            } else {
                design.fetchProxyHistory()
            }
        }
    }

    override suspend fun main() {
        val design = MainDesign(this)

        setContentDesign(design)

        val currentVersion = AppUpdater.normalizeVersion(queryAppVersionName())
        design.setUpdateSummary(getString(DesignR.string.check_update_current_version, currentVersion))

        triggerFetch(design)

        // Lightweight silent update check at most once every 24h
        if (AppUpdater.shouldAutoCheck(this)) {
            launch {
                AppUpdater.markAutoChecked(this@MainActivity)
                checkForUpdates(design, manual = false)
            }
        }

        val pollJob = launch {
            var tickCounter = 0
            while (isActive) {
                delay(TimeUnit.SECONDS.toMillis(1))
                if (!activityStarted || !clashRunning) {
                    continue
                }
                tickCounter++
                if (design.isOnHomeTab) {
                    design.fetchTrafficHistory()
                    if (tickCounter % 3 == 0) {
                        design.fetchTrafficStats()
                    }
                } else if (design.isOnProxyTab && tickCounter % 2 == 0) {
                    if (design.isViewingLogs) {
                        design.fetchLogs()
                    } else {
                        design.fetchProxyHistory()
                    }
                }
            }
        }

        try {
            while (isActive) {
                select<Unit> {
                    events.onReceive {
                        when (it) {
                            Event.ActivityStart -> {
                                design.setClashRunning(clashRunning)
                                triggerFetch(design)
                                resumePendingUpdateInstall(design)
                            }
                            Event.ServiceRecreated,
                            Event.ClashStop, Event.ClashStart,
                            Event.ProfileLoaded, Event.ProfileChanged -> {
                                design.setClashRunning(clashRunning)
                                triggerFetch(design)
                            }
                            else -> Unit
                        }
                    }
                    design.requests.onReceive {
                        when (it) {
                            is MainDesign.Request.Simple -> when (it.action) {
                                MainDesign.Action.ToggleStatus -> {
                                    if (clashRunning) {
                                        stopClashService()
                                        design.setClashRunning(false)
                                    } else {
                                        launch { design.startClash() }
                                    }
                                }
                                MainDesign.Action.SwitchMode -> {
                                    design.showModePicker()
                                }
                                MainDesign.Action.RefreshHomeData -> {
                                    triggerHomeRefresh(design)
                                }
                                MainDesign.Action.RefreshProxyData -> {
                                    triggerProxyRefresh(design)
                                }
                                MainDesign.Action.RefreshSettingsData -> {
                                    launch { design.fetchLanShareStatus() }
                                }
                                MainDesign.Action.OpenLanShare -> {
                                    launch {
                                        val state = fetchLanShareState()
                                        design.setLanShareState(state)
                                        design.showLanShareDialog(state)
                                    }
                                }
                                MainDesign.Action.QuickSwitchProfile -> {
                                    launch {
                                        val all = withProfileSafe { queryAll() }.orEmpty()
                                            .filter { it.imported }
                                        val active = withProfileSafe { queryActive() }
                                        design.showProfilePicker(
                                            all.map { it.uuid to it.name },
                                            active?.uuid
                                        )
                                    }
                                }
                                MainDesign.Action.HealthCheckOverview -> {
                                    launch {
                                        if (!clashRunning) return@launch
                                        design.setHealthChecking(true)
                                        try {
                                            val names = withClashSafe {
                                                queryProxyGroupNames(uiStore.proxyExcludeNotSelectable)
                                            }.orEmpty().take(6)
                                            coroutineScope {
                                                names.map { groupName ->
                                                    async {
                                                        withClashSafe(timeoutMs = 8000L) {
                                                            healthCheck(groupName)
                                                        }
                                                    }
                                                }.awaitAll()
                                            }
                                            design.fetchProxyOverview()
                                            design.showToast(DesignR.string.speed_test_done, ToastDuration.Short)
                                        } finally {
                                            design.setHealthChecking(false)
                                        }
                                    }
                                }
                                MainDesign.Action.ResetTrafficStats -> {
                                    launch {
                                        if (design.confirmResetStats()) {
                                            withClashSafe {
                                                clearTrafficStats()
                                            }
                                            design.setTrafficStats(TrafficStatsSummary())
                                            design.showToast(DesignR.string.stats_cleared, ToastDuration.Short)
                                        }
                                    }
                                }
                                MainDesign.Action.ClearConnections -> {
                                    launch {
                                        if (design.confirmClearConnections()) {
                                            withClashSafe {
                                                clearConnectionHistory()
                                            }
                                            design.setProxyHistory(ProxyHistorySnapshot())
                                            design.showToast(DesignR.string.connections_cleared, ToastDuration.Short)
                                        }
                                    }
                                }
                                MainDesign.Action.ClearLogs -> {
                                    launch {
                                        withClashSafe {
                                            clearLogs()
                                        }
                                        design.setLogs(emptyList())
                                        design.showToast(DesignR.string.logs_cleared, ToastDuration.Short)
                                    }
                                }
                                MainDesign.Action.OpenProxy ->
                                    startActivity(ProxyActivity::class.intent)
                                MainDesign.Action.OpenAccessControl ->
                                    startActivity(AccessControlActivity::class.intent)
                                MainDesign.Action.OpenProfiles ->
                                    startActivity(ProfilesActivity::class.intent)
                                MainDesign.Action.OpenNewProfile ->
                                    startActivity(NewProfileActivity::class.intent)
                                MainDesign.Action.OpenProviders ->
                                    startActivity(ProvidersActivity::class.intent)
                                MainDesign.Action.OpenLogs -> {
                                    if (LogcatService.running) {
                                        startActivity(LogcatActivity::class.intent)
                                    } else {
                                        startActivity(LogsActivity::class.intent)
                                    }
                                }
                                MainDesign.Action.OpenAppSettings ->
                                    startActivity(AppSettingsActivity::class.intent)
                                MainDesign.Action.OpenNetworkSettings ->
                                    startActivity(NetworkSettingsActivity::class.intent)
                                MainDesign.Action.OpenOverrideSettings ->
                                    startActivity(OverrideSettingsActivity::class.intent)
                                MainDesign.Action.OpenMetaFeatureSettings ->
                                    startActivity(MetaFeatureSettingsActivity::class.intent)
                                MainDesign.Action.OpenHelp ->
                                    startActivity(HelpActivity::class.intent)
                                MainDesign.Action.CheckUpdate -> {
                                    updateCheckJob?.cancel()
                                    updateCheckJob = launch {
                                        checkForUpdates(design, manual = true)
                                    }
                                }
                                MainDesign.Action.OpenAbout ->
                                    launch { design.showAbout(queryAppVersionName()) }
                            }
                            is MainDesign.Request.SetMode -> {
                                launch {
                                    val ok = withClashSafe {
                                        val override = queryOverride(Clash.OverrideSlot.Session)
                                        override.mode = it.mode
                                        patchOverride(Clash.OverrideSlot.Session, override)
                                        true
                                    } == true
                                    if (ok) {
                                        design.setMode(it.mode)
                                        design.fetchProxyOverview()
                                    }
                                }
                            }
                            is MainDesign.Request.QuickSelectProxy -> {
                                launch {
                                    val ok = withClashSafe {
                                        patchSelector(it.groupName, it.proxyName)
                                        true
                                    } == true
                                    if (ok) {
                                        design.fetchProxyOverview()
                                    }
                                }
                            }
                            is MainDesign.Request.SelectProfile -> {
                                launch {
                                    val switched = withProfileSafe {
                                        val target = queryByUUID(it.uuid) ?: return@withProfileSafe null
                                        setActive(target)
                                        target.name
                                    }
                                    if (switched != null) {
                                        design.setProfileName(switched)
                                        design.fetchProxyHistory()
                                        design.showToast(
                                            getString(DesignR.string.format_profile_activated, switched),
                                            ToastDuration.Short
                                        )
                                    }
                                }
                            }
                            is MainDesign.Request.ToggleAppBypass -> {
                                launch {
                                    toggleAppBypass(design, it.packageName, it.appLabel)
                                }
                            }
                            is MainDesign.Request.ToggleLanShare -> {
                                launch {
                                    toggleLanShare(design, it.enabled)
                                }
                            }
                            is MainDesign.Request.ExportLogs -> {
                                val sendIntent = Intent(Intent.ACTION_SEND).apply {
                                    type = "text/plain"
                                    putExtra(Intent.EXTRA_SUBJECT, "MyMetaClash Logs")
                                    putExtra(Intent.EXTRA_TEXT, it.content)
                                }
                                runCatching {
                                    startActivity(Intent.createChooser(sendIntent, getString(DesignR.string.log_export_title)))
                                }
                            }
                        }
                    }
                }
            }
        } finally {
            pollJob.cancel()
        }
    }

    private suspend fun MainDesign.fetch() {
        val running = clashRunning
        setClashRunning(running)
        refreshAccessControlState()

        val state = withClashSafe {
            queryTunnelState()
        }
        val providers = withClashSafe {
            queryProviders()
        }

        if (state != null) {
            setMode(state.mode)
        }
        if (providers != null) {
            setHasProviders(providers.isNotEmpty())
        }

        val activeResult = withProfileSafe {
            true to queryActive()?.name
        }
        if (activeResult != null) {
            setProfileName(activeResult.second)
        }

        fetchTrafficStats()
        fetchProxyHistory()
        fetchLanShareStatus()

        if (clashRunning) {
            fetchTrafficHistory()
            fetchProxyOverview()
            if (isOnProxyTab && isViewingLogs) {
                fetchLogs()
            }
        }
    }

    private suspend fun MainDesign.fetchProxyHistory() {
        val raw = withClashSafe { queryProxyHistoryJson() } ?: return
        setProxyHistory(ProxyHistorySnapshot.fromJson(raw))
    }

    private suspend fun MainDesign.fetchLogs() {
        val raw = withClashSafe { queryLogsJson() } ?: return
        setLogs(LogRecord.listFromJson(raw).map { it.toLogMessage() })
    }

    private suspend fun MainDesign.fetchTrafficHistory() {
        val raw = withClashSafe { queryTrafficHistoryJson() }
        if (raw != null) {
            setTrafficHistory(TrafficHistorySnapshot.fromJson(raw))
            return
        }
        val pair = withClashSafe {
            queryTrafficTotal() to queryTrafficNow()
        } ?: return
        setForwarded(pair.first)
        setTrafficNow(pair.second)
    }

    private suspend fun MainDesign.fetchTrafficStats() {
        val raw = withClashSafe { queryTrafficStatsJson() } ?: return
        setTrafficStats(TrafficStatsSummary.fromJson(raw))
    }

    private suspend fun fetchLanShareState(): LanShareState {
        val override = withClashSafe { queryOverride(Clash.OverrideSlot.Persist) }
        val allowLan = override?.allowLan == true
        val (port, portType) = when {
            (override?.mixedPort ?: 0) > 0 -> override!!.mixedPort!! to LanShareState.PortType.Mixed
            (override?.httpPort ?: 0) > 0 -> override!!.httpPort!! to LanShareState.PortType.Http
            (override?.socksPort ?: 0) > 0 -> override!!.socksPort!! to LanShareState.PortType.Socks
            else -> 7890 to LanShareState.PortType.Default
        }
        val bypassPrivate = runCatching { ServiceStore(this).bypassPrivateNetwork }.getOrDefault(true)
        val endpoints = LanNetworkDetector.detectEndpoints()

        val historySnapshot = withClashSafe { queryProxyHistoryJson() }
            ?.let { ProxyHistorySnapshot.fromJson(it) }
        val lanStats = historySnapshot?.appGroupStats
            ?.filter { it.packageKey.startsWith("lan:") }
            .orEmpty()
        val lanTodayUp = lanStats.sumOf { it.todayUploadBytes }
        val lanTodayDown = lanStats.sumOf { it.todayDownloadBytes }
        val lanTotalUp = lanStats.sumOf { it.uploadBytes }
        val lanTotalDown = lanStats.sumOf { it.downloadBytes }
        val lanDeviceCount = lanStats.map { it.packageKey }.distinct().size

        return LanShareState(
            allowLan = allowLan,
            port = port,
            portLabelType = portType,
            bindAddress = override?.bindAddress,
            bypassPrivateNetwork = bypassPrivate,
            clashRunning = clashRunning,
            endpoints = endpoints,
            lanTodayUpload = lanTodayUp,
            lanTodayDownload = lanTodayDown,
            lanTotalUpload = lanTotalUp,
            lanTotalDownload = lanTotalDown,
            lanDeviceCount = lanDeviceCount,
        )
    }

    private suspend fun MainDesign.fetchLanShareStatus() {
        setLanShareState(fetchLanShareState())
    }

    private suspend fun toggleLanShare(design: MainDesign, enabled: Boolean) {
        val appliedPort = withClashSafe {
            val cfg = queryOverride(Clash.OverrideSlot.Persist)
            if (enabled) {
                cfg.allowLan = true
                val hasPort = (cfg.mixedPort ?: 0) > 0 ||
                    (cfg.httpPort ?: 0) > 0 ||
                    (cfg.socksPort ?: 0) > 0
                if (!hasPort) {
                    cfg.mixedPort = 7890
                }
                val bind = cfg.bindAddress?.trim()
                if (bind == "127.0.0.1" || bind == "localhost") {
                    cfg.bindAddress = "*"
                }
            } else {
                cfg.allowLan = false
            }
            patchOverride(Clash.OverrideSlot.Persist, cfg)
            when {
                (cfg.mixedPort ?: 0) > 0 -> cfg.mixedPort!!
                (cfg.httpPort ?: 0) > 0 -> cfg.httpPort!!
                (cfg.socksPort ?: 0) > 0 -> cfg.socksPort!!
                else -> 7890
            }
        }

        val updated = fetchLanShareState()
        design.setLanShareState(updated)

        if (appliedPort != null) {
            val msg = if (enabled) {
                getString(DesignR.string.lan_share_enabled_toast, appliedPort)
            } else {
                getString(DesignR.string.lan_share_disabled_toast)
            }
            withContext(Dispatchers.Main) {
                Toast.makeText(this@MainActivity, msg, Toast.LENGTH_SHORT).show()
            }
        }
    }

    private suspend fun MainDesign.fetchProxyOverview() {
        if (!clashRunning) {
            setProxyOverview(emptyList())
            return
        }

        val overview = withClashSafe(timeoutMs = 4000L) {
            val names = queryProxyGroupNames(uiStore.proxyExcludeNotSelectable)
            names.take(6).map { groupName ->
                val group = queryProxyGroup(groupName, uiStore.proxySort)
                val activeProxy = group.proxies.firstOrNull { it.name == group.now }
                MainDesign.ProxyGroupOverview(
                    groupName = groupName,
                    currentNode = group.now,
                    delay = activeProxy?.delay ?: -1,
                    selectable = group.type == "Selector",
                    proxies = group.proxies,
                )
            }
        } ?: return

        setProxyOverview(overview)
    }

    private suspend fun MainDesign.startClash() {
        val active = withProfileSafe { queryActive() }

        if (active == null || !active.imported) {
            showToast(DesignR.string.no_profile_selected, ToastDuration.Long) {
                setAction(DesignR.string.profiles) {
                    startActivity(ProfilesActivity::class.intent)
                }
            }

            return
        }

        val vpnRequest = startClashService()

        try {
            if (vpnRequest != null) {
                val result = startActivityForResult(
                    ActivityResultContracts.StartActivityForResult(),
                    vpnRequest
                )

                if (result.resultCode == RESULT_OK)
                    startClashService()
            }
        } catch (e: Exception) {
            design?.showToast(DesignR.string.unable_to_start_vpn, ToastDuration.Long)
        }
    }

    private suspend fun MainDesign.refreshAccessControlState() {
        val (mode, packages) = withContext(Dispatchers.IO) {
            runCatching {
                val store = ServiceStore(this@MainActivity)
                store.accessControlMode to store.accessControlPackages
            }.getOrDefault(AccessControlMode.AcceptAll to emptySet())
        }
        setAccessControlState(mode, packages)
    }

    private suspend fun toggleAppBypass(design: MainDesign, pkg: String, label: String) {
        if (!pkg.contains('.')) {
            design.showToast(DesignR.string.bypass_invalid_pkg, ToastDuration.Short)
            return
        }
        val toastRes = withContext(Dispatchers.IO) {
            val store = ServiceStore(this@MainActivity)
            val current = store.accessControlPackages.toMutableSet()
            when (store.accessControlMode) {
                AccessControlMode.AcceptAll -> {
                    store.accessControlMode = AccessControlMode.DenySelected
                    current.add(pkg)
                    store.accessControlPackages = current
                    DesignR.string.bypass_switched_and_added_toast
                }
                AccessControlMode.DenySelected -> {
                    val res = if (pkg in current) {
                        current.remove(pkg)
                        DesignR.string.bypass_removed_toast
                    } else {
                        current.add(pkg)
                        DesignR.string.bypass_added_toast
                    }
                    store.accessControlPackages = current
                    res
                }
                AccessControlMode.AcceptSelected -> {
                    val res = if (pkg in current) {
                        current.remove(pkg)
                        DesignR.string.whitelist_removed_toast
                    } else {
                        current.add(pkg)
                        DesignR.string.whitelist_added_toast
                    }
                    store.accessControlPackages = current
                    res
                }
            }
        }
        design.refreshAccessControlState()
        design.showToast(getString(toastRes, label), ToastDuration.Long)
    }

    private suspend fun checkForUpdates(design: MainDesign, manual: Boolean) {
        val currentVersion = AppUpdater.normalizeVersion(queryAppVersionName())
        if (manual) {
            withContext(Dispatchers.Main) {
                Toast.makeText(
                    this@MainActivity,
                    DesignR.string.check_update_checking,
                    Toast.LENGTH_SHORT
                ).show()
            }
        }

        when (val result = AppUpdater.checkLatestRelease(currentVersion)) {
            is AppUpdater.CheckResult.UpdateAvailable -> {
                val info = result.info
                design.setUpdateSummary(
                    getString(DesignR.string.check_update_new_available, info.latestVersion)
                )
                if (!manual && AppUpdater.isVersionSkipped(this, info.latestVersion)) {
                    return
                }
                design.showUpdateAvailableDialog(
                    info = info,
                    allowSkip = !manual,
                    onDownload = { startApkDownload(design, info) },
                    onBrowser = { openUrlInBrowser(info.releasePageUrl) },
                    onSkip = { AppUpdater.skipVersion(this, info.latestVersion) },
                )
            }
            is AppUpdater.CheckResult.UpToDate -> {
                design.setUpdateSummary(
                    getString(DesignR.string.check_update_current_version, result.currentVersion)
                )
                if (manual) {
                    val msg = if (result.noReleasePublished) {
                        getString(DesignR.string.check_update_no_release)
                    } else {
                        getString(DesignR.string.check_update_up_to_date, result.currentVersion)
                    }
                    withContext(Dispatchers.Main) {
                        Toast.makeText(this@MainActivity, msg, Toast.LENGTH_SHORT).show()
                    }
                }
            }
            is AppUpdater.CheckResult.Error -> {
                if (manual) {
                    withContext(Dispatchers.Main) {
                        Toast.makeText(
                            this@MainActivity,
                            getString(DesignR.string.check_update_failed, result.message),
                            Toast.LENGTH_LONG
                        ).show()
                    }
                }
            }
        }
    }

    private fun startApkDownload(design: MainDesign, info: AppUpdateInfo) {
        updateDownloadJob?.cancel()
        updateDownloadJob = launch {
            var cancelledByUser = false
            val progressHandle = design.showUpdateDownloadDialog(info) {
                cancelledByUser = true
                updateDownloadJob?.cancel()
            }
            try {
                val apkFile = AppUpdater.downloadApk(this@MainActivity, info) { downloaded, total ->
                    progressHandle.update(downloaded, total)
                }
                progressHandle.dismiss()
                triggerApkInstall(design, apkFile)
            } catch (e: CancellationException) {
                progressHandle.dismiss()
                if (cancelledByUser) {
                    withContext(Dispatchers.Main) {
                        Toast.makeText(
                            this@MainActivity,
                            DesignR.string.update_download_cancelled,
                            Toast.LENGTH_SHORT
                        ).show()
                    }
                }
            } catch (e: Exception) {
                progressHandle.dismiss()
                val errMsg = e.localizedMessage ?: e.javaClass.simpleName
                withContext(Dispatchers.Main) {
                    Toast.makeText(
                        this@MainActivity,
                        getString(DesignR.string.update_download_failed, errMsg),
                        Toast.LENGTH_LONG
                    ).show()
                }
            }
        }
    }

    private suspend fun triggerApkInstall(design: MainDesign, apkFile: File) {
        when (AppUpdater.installApk(this, apkFile)) {
            AppUpdater.InstallOutcome.Launched -> {
                pendingInstallApk = null
            }
            AppUpdater.InstallOutcome.NeedUnknownSourcesPermission -> {
                pendingInstallApk = apkFile
                design.showUnknownSourcesPermissionDialog {
                    runCatching {
                        startActivity(AppUpdater.buildUnknownSourcesSettingsIntent(this))
                    }
                }
            }
            AppUpdater.InstallOutcome.Failed -> {
                pendingInstallApk = null
                withContext(Dispatchers.Main) {
                    Toast.makeText(
                        this@MainActivity,
                        DesignR.string.update_install_failed,
                        Toast.LENGTH_LONG
                    ).show()
                }
            }
        }
    }

    private fun resumePendingUpdateInstall(design: MainDesign) {
        val pending = pendingInstallApk ?: return
        if (!pending.exists()) {
            pendingInstallApk = null
            return
        }
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O || packageManager.canRequestPackageInstalls()) {
            pendingInstallApk = null
            launch { triggerApkInstall(design, pending) }
        }
    }

    private fun openUrlInBrowser(url: String) {
        runCatching {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
        }
    }

    private suspend fun queryAppVersionName(): String {
        return withContext(Dispatchers.IO) {
            packageManager.getPackageInfo(packageName, 0).versionName + "\n" + Bridge.nativeCoreVersion().replace("_", "-")
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val requestPermissionLauncher =
                registerForActivityResult(RequestPermission()) { _: Boolean ->
                }
            if (ContextCompat.checkSelfPermission(
                    this,
                    android.Manifest.permission.POST_NOTIFICATIONS
                ) != PackageManager.PERMISSION_GRANTED
            ) {
                requestPermissionLauncher.launch(android.Manifest.permission.POST_NOTIFICATIONS)
            }
        }
        setupShortcuts()
    }

    private fun setupShortcuts() {
        if (uiStore.hideAppIcon) return

        val flags = Intent.FLAG_ACTIVITY_NEW_TASK or
            Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS or
            Intent.FLAG_ACTIVITY_NO_ANIMATION

        val toggle = ShortcutInfoCompat.Builder(this, "toggle_clash")
            .setShortLabel(getString(DesignR.string.shortcut_toggle_short))
            .setLongLabel(getString(DesignR.string.shortcut_toggle_long))
            .setIcon(IconCompat.createWithResource(this, R.drawable.ic_toggle_all))
            .setIntent(
                Intent(Intents.ACTION_TOGGLE_CLASH)
                    .setClassName(this, ExternalControlActivity::class.java.name)
                    .addFlags(flags)
            )
            .setRank(0)
            .build()

        val start = ShortcutInfoCompat.Builder(this, "start_clash")
            .setShortLabel(getString(DesignR.string.shortcut_start_short))
            .setLongLabel(getString(DesignR.string.shortcut_start_long))
            .setIcon(IconCompat.createWithResource(this, R.drawable.ic_toggle_on))
            .setIntent(
                Intent(Intents.ACTION_START_CLASH)
                    .setClassName(this, ExternalControlActivity::class.java.name)
                    .addFlags(flags)
            )
            .setRank(1)
            .build()

        val stop = ShortcutInfoCompat.Builder(this, "stop_clash")
            .setShortLabel(getString(DesignR.string.shortcut_stop_short))
            .setLongLabel(getString(DesignR.string.shortcut_stop_long))
            .setIcon(IconCompat.createWithResource(this, R.drawable.ic_toggle_off))
            .setIntent(
                Intent(Intents.ACTION_STOP_CLASH)
                    .setClassName(this, ExternalControlActivity::class.java.name)
                    .addFlags(flags)
            )
            .setRank(2)
            .build()

        ShortcutManagerCompat.setDynamicShortcuts(this, listOf(toggle, start, stop))
    }
}
