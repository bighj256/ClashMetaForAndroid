package com.github.kr328.clash

import android.widget.Toast
import com.github.kr328.clash.core.Clash
import com.github.kr328.clash.design.ProxyShareDesign
import com.github.kr328.clash.design.model.LanNetworkDetector
import com.github.kr328.clash.design.model.LanShareState
import com.github.kr328.clash.service.data.LanDevicesSnapshot
import com.github.kr328.clash.service.remote.IClashManager
import com.github.kr328.clash.service.store.ServiceStore
import com.github.kr328.clash.util.withClash
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import com.github.kr328.clash.design.R as DesignR

class ProxyShareActivity : BaseActivity<ProxyShareDesign>() {
    private var lastUsername: String = ""
    private var lastPassword: String = ""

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

    override suspend fun main() {
        val design = ProxyShareDesign(this)
        setContentDesign(design)

        refreshState(design)

        val pollJob = launch {
            while (isActive) {
                delay(3000L)
                if (activityStarted && clashRunning) {
                    refreshState(design)
                }
            }
        }

        try {
            while (isActive) {
                select<Unit> {
                    events.onReceive {
                        when (it) {
                            Event.ActivityStart,
                            Event.ClashStart, Event.ClashStop,
                            Event.ServiceRecreated -> {
                                launch { refreshState(design) }
                            }
                            else -> Unit
                        }
                    }
                    design.requests.onReceive { req ->
                        when (req) {
                            ProxyShareDesign.Request.Refresh -> {
                                launch { refreshState(design) }
                            }
                            is ProxyShareDesign.Request.ToggleAllowLan -> {
                                launch { toggleAllowLan(design, req.enabled) }
                            }
                            is ProxyShareDesign.Request.SetPort -> {
                                launch { updatePort(design, req.port) }
                            }
                            is ProxyShareDesign.Request.ToggleAuth -> {
                                launch { toggleAuth(design, req.enabled) }
                            }
                            is ProxyShareDesign.Request.SetAuthCredentials -> {
                                launch { updateAuthCredentials(design, req.username, req.password) }
                            }
                            is ProxyShareDesign.Request.RenameDevice -> {
                                launch {
                                    withClashSafe { renameLanDevice(req.deviceKey, req.customName) }
                                    refreshState(design)
                                    showShortToast(getString(DesignR.string.proxy_share_device_renamed_toast))
                                }
                            }
                            is ProxyShareDesign.Request.DeleteDevice -> {
                                launch {
                                    withClashSafe { deleteLanDevice(req.deviceKey) }
                                    refreshState(design)
                                    showShortToast(getString(DesignR.string.proxy_share_device_deleted_toast))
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

    private suspend fun buildState(): LanShareState {
        val override = withClashSafe { queryOverride(Clash.OverrideSlot.Persist) }
        val allowLan = override?.allowLan == true
        val (port, portType) = when {
            (override?.mixedPort ?: 0) > 0 -> override!!.mixedPort!! to LanShareState.PortType.Mixed
            (override?.httpPort ?: 0) > 0 -> override!!.httpPort!! to LanShareState.PortType.Http
            (override?.socksPort ?: 0) > 0 -> override!!.socksPort!! to LanShareState.PortType.Socks
            else -> 7890 to LanShareState.PortType.Default
        }

        val firstAuth = override?.authentication?.firstOrNull { it.contains(':') }.orEmpty()
        val authEnabled = firstAuth.isNotBlank()
        val authUser = if (authEnabled) firstAuth.substringBefore(':') else lastUsername
        val authPass = if (authEnabled) firstAuth.substringAfter(':') else lastPassword
        if (authEnabled) {
            lastUsername = authUser
            lastPassword = authPass
        }

        val bypassPrivate = runCatching { ServiceStore(this).bypassPrivateNetwork }.getOrDefault(true)
        val endpoints = LanNetworkDetector.detectEndpoints()
        val devicesSnapshot = withClashSafe { queryLanDevicesJson() }
            ?.let { LanDevicesSnapshot.fromJson(it) }
            ?: LanDevicesSnapshot()

        return LanShareState(
            allowLan = allowLan,
            port = port,
            portLabelType = portType,
            bindAddress = override?.bindAddress,
            authEnabled = authEnabled,
            authUsername = authUser,
            authPassword = authPass,
            bypassPrivateNetwork = bypassPrivate,
            clashRunning = clashRunning,
            endpoints = endpoints,
            devices = devicesSnapshot.devices,
            lanTodayUpload = devicesSnapshot.todayUpload,
            lanTodayDownload = devicesSnapshot.todayDownload,
            lanTotalUpload = devicesSnapshot.totalUpload,
            lanTotalDownload = devicesSnapshot.totalDownload,
            lanActiveDeviceCount = devicesSnapshot.activeDeviceCount,
            lanDeviceCount = devicesSnapshot.devices.size,
        )
    }

    private suspend fun refreshState(design: ProxyShareDesign) {
        design.applyState(buildState())
    }

    private suspend fun toggleAllowLan(design: ProxyShareDesign, enabled: Boolean) {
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

        refreshState(design)

        if (appliedPort != null) {
            val msg = if (enabled) {
                getString(DesignR.string.lan_share_enabled_toast, appliedPort)
            } else {
                getString(DesignR.string.lan_share_disabled_toast)
            }
            showShortToast(msg)
        }
    }

    private suspend fun updatePort(design: ProxyShareDesign, port: Int) {
        val ok = withClashSafe {
            val cfg = queryOverride(Clash.OverrideSlot.Persist)
            cfg.mixedPort = port
            patchOverride(Clash.OverrideSlot.Persist, cfg)
            true
        } == true
        refreshState(design)
        if (ok) {
            showShortToast(getString(DesignR.string.proxy_share_port_updated, port))
        }
    }

    private suspend fun toggleAuth(design: ProxyShareDesign, enabled: Boolean) {
        if (enabled) {
            if (lastUsername.isNotBlank() && lastPassword.isNotBlank()) {
                updateAuthCredentials(design, lastUsername, lastPassword)
            } else {
                withContext(Dispatchers.Main) {
                    design.showAuthCredentialsDialog(
                        currentUser = lastUsername,
                        currentPass = lastPassword,
                        onCancelled = { launch { refreshState(design) } }
                    )
                }
            }
        } else {
            val ok = withClashSafe {
                val cfg = queryOverride(Clash.OverrideSlot.Persist)
                cfg.authentication = null
                patchOverride(Clash.OverrideSlot.Persist, cfg)
                true
            } == true
            refreshState(design)
            if (ok) {
                showShortToast(getString(DesignR.string.proxy_share_auth_disabled_toast))
            }
        }
    }

    private suspend fun updateAuthCredentials(
        design: ProxyShareDesign,
        username: String,
        password: String,
    ) {
        lastUsername = username
        lastPassword = password
        val ok = withClashSafe {
            val cfg = queryOverride(Clash.OverrideSlot.Persist)
            cfg.authentication = listOf("$username:$password")
            patchOverride(Clash.OverrideSlot.Persist, cfg)
            true
        } == true
        refreshState(design)
        if (ok) {
            showShortToast(getString(DesignR.string.proxy_share_auth_enabled_toast, username))
        }
    }

    private suspend fun showShortToast(msg: String) {
        withContext(Dispatchers.Main) {
            Toast.makeText(this@ProxyShareActivity, msg, Toast.LENGTH_SHORT).show()
        }
    }
}
