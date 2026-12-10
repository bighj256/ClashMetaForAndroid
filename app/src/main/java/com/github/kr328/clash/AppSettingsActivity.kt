package com.github.kr328.clash

import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.core.content.getSystemService
import com.github.kr328.clash.common.util.componentName
import com.github.kr328.clash.design.AppSettingsDesign
import com.github.kr328.clash.design.model.Behavior
import com.github.kr328.clash.design.store.UiStore.Companion.mainActivityAlias
import com.github.kr328.clash.design.ui.ToastDuration
import com.github.kr328.clash.service.store.ServiceStore
import com.github.kr328.clash.util.ApplicationObserver
import com.github.kr328.clash.util.withClash
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withTimeoutOrNull
import com.github.kr328.clash.design.R as DesignR

class AppSettingsActivity : BaseActivity<AppSettingsDesign>(), Behavior {
    override suspend fun main() {
        val design = AppSettingsDesign(
            this,
            uiStore,
            ServiceStore(this),
            this,
            clashRunning,
            ::onHideIconChange,
        )

        setContentDesign(design)
        design.refreshKeepAliveStatus()

        while (isActive) {
            select<Unit> {
                events.onReceive {
                    when (it) {
                        Event.ActivityStart -> {
                            launch { design.refreshKeepAliveStatus() }
                        }
                        Event.ClashStart, Event.ClashStop, Event.ServiceRecreated ->
                            recreate()
                        else -> Unit
                    }
                }
                design.requests.onReceive {
                    when (it) {
                        AppSettingsDesign.Request.ReCreateAllActivities -> {
                            ApplicationObserver.createdActivities.forEach { act ->
                                act.recreate()
                            }
                        }
                        AppSettingsDesign.Request.RequestNotificationPermission -> {
                            openNotificationSettings()
                        }
                        AppSettingsDesign.Request.RequestIgnoreBatteryOpt -> {
                            openBatteryOptimizationSettings()
                        }
                        AppSettingsDesign.Request.ResetTrafficStats -> {
                            launch {
                                if (design.confirmResetStats()) {
                                    runCatching {
                                        withTimeoutOrNull(3000L) {
                                            withClash { clearTrafficStats() }
                                        }
                                    }
                                    design.showToast(DesignR.string.stats_cleared, ToastDuration.Short)
                                }
                            }
                        }
                        AppSettingsDesign.Request.ClearAppTrafficHistory -> {
                            launch {
                                if (design.confirmClearAppTraffic()) {
                                    runCatching {
                                        withTimeoutOrNull(3000L) {
                                            withClash { clearConnectionHistory() }
                                        }
                                    }
                                    design.showToast(DesignR.string.connections_cleared, ToastDuration.Short)
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    private suspend fun AppSettingsDesign.refreshKeepAliveStatus() {
        val notifOk = runCatching {
            val enabled = NotificationManagerCompat.from(this@AppSettingsActivity).areNotificationsEnabled()
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                enabled && ContextCompat.checkSelfPermission(
                    this@AppSettingsActivity,
                    android.Manifest.permission.POST_NOTIFICATIONS
                ) == PackageManager.PERMISSION_GRANTED
            } else {
                enabled
            }
        }.getOrDefault(true)

        val batteryOk = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            runCatching {
                getSystemService<PowerManager>()?.isIgnoringBatteryOptimizations(packageName) == true
            }.getOrDefault(false)
        } else {
            true
        }

        updateKeepAliveStatus(notifOk, batteryOk)
    }

    private fun openNotificationSettings() {
        val intent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).apply {
                putExtra(Settings.EXTRA_APP_PACKAGE, packageName)
            }
        } else {
            Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                data = Uri.parse("package:$packageName")
            }
        }
        runCatching { startActivity(intent) }
    }

    private fun openBatteryOptimizationSettings() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            val direct = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
                data = Uri.parse("package:$packageName")
            }
            if (runCatching { startActivity(direct) }.isSuccess) return
            val fallback = Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)
            if (runCatching { startActivity(fallback) }.isSuccess) return
        }
        runCatching {
            startActivity(
                Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                    data = Uri.parse("package:$packageName")
                }
            )
        }
    }

    override var autoRestart: Boolean
        get() {
            val status = packageManager.getComponentEnabledSetting(
                RestartReceiver::class.componentName
            )

            return status == PackageManager.COMPONENT_ENABLED_STATE_ENABLED
        }
        set(value) {
            val status = if (value)
                PackageManager.COMPONENT_ENABLED_STATE_ENABLED
            else
                PackageManager.COMPONENT_ENABLED_STATE_DISABLED

            packageManager.setComponentEnabledSetting(
                RestartReceiver::class.componentName,
                status,
                PackageManager.DONT_KILL_APP,
            )
        }

    private fun onHideIconChange(hide: Boolean) {
        val newState = if (hide) {
            PackageManager.COMPONENT_ENABLED_STATE_DISABLED
        } else {
            PackageManager.COMPONENT_ENABLED_STATE_ENABLED
        }
        packageManager.setComponentEnabledSetting(
            mainActivityAlias,
            newState,
            PackageManager.DONT_KILL_APP
        )
    }
}
