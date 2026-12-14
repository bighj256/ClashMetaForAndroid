package com.github.kr328.clash.design

import android.content.Context
import android.view.View
import androidx.appcompat.app.AlertDialog
import com.github.kr328.clash.design.databinding.DesignSettingsCommonBinding
import com.github.kr328.clash.design.model.Behavior
import com.github.kr328.clash.design.model.DarkMode
import com.github.kr328.clash.design.preference.*
import com.github.kr328.clash.design.store.UiStore
import com.github.kr328.clash.design.util.applyFrom
import com.github.kr328.clash.design.util.bindAppBarElevation
import com.github.kr328.clash.design.util.layoutInflater
import com.github.kr328.clash.design.util.root
import com.github.kr328.clash.service.store.ServiceStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext

class AppSettingsDesign(
    context: Context,
    uiStore: UiStore,
    srvStore: ServiceStore,
    behavior: Behavior,
    running: Boolean,
    onHideIconChange: (hide: Boolean) -> Unit,
) : Design<AppSettingsDesign.Request>(context) {
    enum class Request {
        ReCreateAllActivities,
        RequestNotificationPermission,
        RequestIgnoreBatteryOpt,
        ResetTrafficStats,
        ClearAppTrafficHistory,
    }

    private val binding = DesignSettingsCommonBinding
        .inflate(context.layoutInflater, context.root, false)

    private lateinit var notifPreference: ClickablePreference
    private lateinit var batteryPreference: ClickablePreference

    override val root: View
        get() = binding.root

    suspend fun updateKeepAliveStatus(notifGranted: Boolean, batteryIgnored: Boolean) {
        withContext(Dispatchers.Main) {
            val notifStatus = context.getString(
                if (notifGranted) R.string.status_ok_enabled else R.string.status_need_setup
            )
            notifPreference.summary = "$notifStatus · ${context.getString(R.string.keepalive_notification_desc)}"

            val batteryStatus = context.getString(
                if (batteryIgnored) R.string.status_ok_allowed else R.string.status_need_setup
            )
            batteryPreference.summary = "$batteryStatus · ${context.getString(R.string.keepalive_battery_desc)}"
        }
    }

    suspend fun confirmResetStats(): Boolean = confirmAction(
        titleRes = R.string.reset_traffic_stats_title,
        messageRes = R.string.reset_stats_confirm,
    )

    suspend fun confirmClearAppTraffic(): Boolean = confirmAction(
        titleRes = R.string.clear_app_traffic_title,
        messageRes = R.string.clear_connections_confirm,
    )

    private suspend fun confirmAction(titleRes: Int, messageRes: Int): Boolean = withContext(Dispatchers.Main) {
        suspendCancellableCoroutine { cont ->
            val dialog = AlertDialog.Builder(context)
                .setTitle(titleRes)
                .setMessage(messageRes)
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

    init {
        binding.surface = surface

        binding.activityBarLayout.applyFrom(context)

        binding.scrollRoot.bindAppBarElevation(binding.activityBarLayout)

        val screen = preferenceScreen(context) {
            category(R.string.behavior)

            switch(
                value = behavior::autoRestart,
                icon = R.drawable.ic_baseline_restore,
                title = R.string.auto_restart,
                summary = R.string.allow_clash_auto_restart,
            )

            switch(
                value = uiStore::autoCheckUpdate,
                icon = R.drawable.ic_outline_update,
                title = R.string.auto_check_update_title,
                summary = R.string.auto_check_update_summary,
            )

            category(R.string.interface_)

            selectableList(
                value = uiStore::darkMode,
                values = DarkMode.values(),
                valuesText = arrayOf(
                    R.string.follow_system_android_10,
                    R.string.always_light,
                    R.string.always_dark
                ),
                icon = R.drawable.ic_baseline_brightness_4,
                title = R.string.dark_mode
            ) {
                listener = OnChangedListener {
                    requests.trySend(Request.ReCreateAllActivities)
                }
            }

            switch(
                value = uiStore::hideAppIcon,
                icon = R.drawable.ic_baseline_hide,
                title = R.string.hide_app_icon_title,
                summary = R.string.hide_app_icon_desc,
            ) {
                listener = OnChangedListener {
                    onHideIconChange(uiStore::hideAppIcon.get())
                }
            }

            switch(
                value = uiStore::hideFromRecents,
                icon = R.drawable.ic_baseline_stack,
                title = R.string.hide_from_recents_title,
                summary = R.string.hide_from_recents_desc,
            ) {
                listener = OnChangedListener {
                    requests.trySend(Request.ReCreateAllActivities)
                }
            }

            category(R.string.service)

            switch(
                value = srvStore::dynamicNotification,
                icon = R.drawable.ic_baseline_domain,
                title = R.string.show_traffic,
                summary = R.string.show_traffic_summary
            ) {
                enabled = !running
            }

            category(R.string.settings_keepalive_section)

            notifPreference = clickable(
                title = R.string.keepalive_notification_title,
                icon = R.drawable.ic_outline_check_circle,
                summary = R.string.keepalive_notification_desc,
            ) {
                clicked {
                    requests.trySend(Request.RequestNotificationPermission)
                }
            }

            batteryPreference = clickable(
                title = R.string.keepalive_battery_title,
                icon = R.drawable.ic_baseline_flash_on,
                summary = R.string.keepalive_battery_desc,
            ) {
                clicked {
                    requests.trySend(Request.RequestIgnoreBatteryOpt)
                }
            }

            category(R.string.data_management)

            clickable(
                title = R.string.reset_traffic_stats_title,
                icon = R.drawable.ic_baseline_delete,
                summary = R.string.reset_traffic_stats_summary,
            ) {
                clicked {
                    requests.trySend(Request.ResetTrafficStats)
                }
            }

            clickable(
                title = R.string.clear_app_traffic_title,
                icon = R.drawable.ic_baseline_clear_all,
                summary = R.string.clear_app_traffic_summary,
            ) {
                clicked {
                    requests.trySend(Request.ClearAppTrafficHistory)
                }
            }
        }

        binding.content.addView(screen.root)
    }
}