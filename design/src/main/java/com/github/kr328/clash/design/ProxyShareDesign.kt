package com.github.kr328.clash.design

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.drawable.GradientDrawable
import android.text.InputType
import android.view.View
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.core.content.getSystemService
import com.github.kr328.clash.core.util.formatTrafficBytes
import com.github.kr328.clash.design.databinding.DesignProxyShareBinding
import com.github.kr328.clash.design.model.LanEndpoint
import com.github.kr328.clash.design.model.LanInterfaceType
import com.github.kr328.clash.design.model.LanShareState
import com.github.kr328.clash.design.preference.*
import com.github.kr328.clash.design.util.applyFrom
import com.github.kr328.clash.design.util.bindAppBarElevation
import com.github.kr328.clash.design.util.layoutInflater
import com.github.kr328.clash.design.util.resolveThemedColor
import com.github.kr328.clash.design.util.root
import com.github.kr328.clash.service.data.LanDeviceStat
import com.google.android.material.card.MaterialCardView
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class ProxyShareDesign(context: Context) : Design<ProxyShareDesign.Request>(context) {
    sealed class Request {
        data class ToggleAllowLan(val enabled: Boolean) : Request()
        data class SetPort(val port: Int) : Request()
        data class ToggleAuth(val enabled: Boolean) : Request()
        data class SetAuthCredentials(val username: String, val password: String) : Request()
        data class RenameDevice(val deviceKey: String, val customName: String) : Request()
        data class DeleteDevice(val deviceKey: String) : Request()
        object Refresh : Request()
    }

    private val binding = DesignProxyShareBinding
        .inflate(context.layoutInflater, context.root, false)

    override val root: View
        get() = binding.root

    private val primaryColor = context.resolveThemedColor(com.google.android.material.R.attr.colorPrimary)
    private val dateTimeFormat = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US)

    private var allowLanBacking: Boolean = false
    private var authEnabledBacking: Boolean = false
    private var suppressPreferenceCallbacks: Boolean = false
    private var currentState: LanShareState? = null

    private lateinit var allowLanPref: SwitchPreference
    private lateinit var portPref: ClickablePreference
    private lateinit var authSwitchPref: SwitchPreference
    private lateinit var authCredPref: ClickablePreference

    private fun lanInterfaceLabel(type: LanInterfaceType): String = when (type) {
        LanInterfaceType.Hotspot -> context.getString(R.string.lan_share_type_hotspot)
        LanInterfaceType.UsbTethering -> context.getString(R.string.lan_share_type_usb)
        LanInterfaceType.Bluetooth -> context.getString(R.string.lan_share_type_bt)
        LanInterfaceType.Wifi -> context.getString(R.string.lan_share_type_wifi)
        LanInterfaceType.Other -> context.getString(R.string.lan_share_type_other)
    }

    private fun formatPortSummary(state: LanShareState): String = when (state.portLabelType) {
        LanShareState.PortType.Mixed -> context.getString(R.string.lan_share_port_mixed, state.port)
        LanShareState.PortType.Http -> context.getString(R.string.lan_share_port_http, state.port)
        LanShareState.PortType.Socks -> context.getString(R.string.lan_share_port_socks, state.port)
        LanShareState.PortType.Default -> context.getString(R.string.lan_share_port_default, state.port)
    }

    private fun formatDeviceDisplayName(device: LanDeviceStat): String {
        if (device.customName.isNotBlank()) return device.customName
        val idPart = device.lastIp.ifBlank {
            device.macAddress.ifBlank { device.deviceKey }
        }
        return if (idPart.isBlank() || idPart == "shared") {
            context.getString(R.string.lan_client_default_label)
        } else {
            context.getString(R.string.lan_client_label_format, idPart)
        }
    }

    suspend fun applyState(state: LanShareState) {
        currentState = state
        withContext(Dispatchers.Main) {
            suppressPreferenceCallbacks = true
            allowLanBacking = state.allowLan
            allowLanPref.summary = context.getString(
                if (state.allowLan) R.string.proxy_share_switch_summary_on
                else R.string.proxy_share_switch_summary_off
            )
            // Update switch visual without firing loop
            (allowLanPref.view.findViewById<View>(R.id.switch_view) as? android.widget.CompoundButton)
                ?.isChecked = state.allowLan

            portPref.summary = formatPortSummary(state)

            authEnabledBacking = state.authEnabled
            authSwitchPref.summary = context.getString(
                if (state.authEnabled) R.string.proxy_share_auth_switch_summary_on
                else R.string.proxy_share_auth_switch_summary_off
            )
            (authSwitchPref.view.findViewById<View>(R.id.switch_view) as? android.widget.CompoundButton)
                ?.isChecked = state.authEnabled

            authCredPref.summary = if (state.authUsername.isNotBlank()) {
                context.getString(R.string.proxy_share_auth_cred_summary_set, state.authUsername)
            } else {
                context.getString(R.string.proxy_share_auth_cred_summary_empty)
            }
            suppressPreferenceCallbacks = false

            val warnings = buildList {
                if (state.allowLan && !state.clashRunning) {
                    add(context.getString(R.string.lan_share_warn_stopped))
                }
                if (state.allowLan && !state.bypassPrivateNetwork) {
                    add(context.getString(R.string.lan_share_warn_private_network))
                }
            }
            if (warnings.isEmpty()) {
                binding.proxyShareWarning.visibility = View.GONE
            } else {
                binding.proxyShareWarning.text = warnings.joinToString("\n")
                binding.proxyShareWarning.visibility = View.VISIBLE
            }

            binding.proxyShareTip.text = context.getString(R.string.lan_share_tip, state.port)

            // Endpoints
            val density = context.resources.displayMetrics.density
            binding.proxyShareEndpointsContainer.removeAllViews()
            if (state.endpoints.isEmpty()) {
                binding.proxyShareEndpointsEmpty.visibility = View.VISIBLE
            } else {
                binding.proxyShareEndpointsEmpty.visibility = View.GONE
                state.endpoints.forEachIndexed { idx, ep ->
                    binding.proxyShareEndpointsContainer.addView(
                        buildEndpointCard(binding.proxyShareEndpointsContainer, ep, state.port, density, idx > 0)
                    )
                }
            }

            // Traffic summary
            binding.proxyShareDeviceCount.text = context.getString(
                R.string.lan_share_stats_devices,
                state.lanActiveDeviceCount,
                state.lanDeviceCount,
            )
            binding.proxyShareTodayTotal.text = state.lanTodayTotal.formatTrafficBytes()
            binding.proxyShareTodayDetail.text =
                "↑ ${state.lanTodayUpload.formatTrafficBytes()}  ↓ ${state.lanTodayDownload.formatTrafficBytes()}"
            binding.proxyShareAllTotal.text = state.lanTotalBytes.formatTrafficBytes()
            binding.proxyShareAllDetail.text =
                "↑ ${state.lanTotalUpload.formatTrafficBytes()}  ↓ ${state.lanTotalDownload.formatTrafficBytes()}"

            // Devices list
            binding.proxyShareDevicesContainer.removeAllViews()
            if (state.devices.isEmpty()) {
                binding.proxyShareDevicesEmpty.visibility = View.VISIBLE
            } else {
                binding.proxyShareDevicesEmpty.visibility = View.GONE
                state.devices.forEachIndexed { idx, device ->
                    binding.proxyShareDevicesContainer.addView(
                        buildDeviceCard(binding.proxyShareDevicesContainer, device, density, idx > 0)
                    )
                }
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
            context.getSystemService<ClipboardManager>()
                ?.setPrimaryClip(ClipData.newPlainText("proxy-ip", endpoint.ip))
            Toast.makeText(
                context,
                context.getString(R.string.lan_share_copied_ip, endpoint.ip, port),
                Toast.LENGTH_SHORT
            ).show()
        }
        card.setOnLongClickListener {
            val full = "${endpoint.ip}:$port"
            context.getSystemService<ClipboardManager>()
                ?.setPrimaryClip(ClipData.newPlainText("proxy-host-port", full))
            Toast.makeText(
                context,
                context.getString(R.string.lan_share_copied_host_port, endpoint.ip, port),
                Toast.LENGTH_SHORT
            ).show()
            true
        }

        return card
    }

    private fun buildDeviceCard(
        parent: LinearLayout,
        device: LanDeviceStat,
        density: Float,
        addTopMargin: Boolean,
    ): View {
        val card = context.layoutInflater.inflate(
            R.layout.item_lan_device,
            parent,
            false
        ) as MaterialCardView

        val lp = card.layoutParams as LinearLayout.LayoutParams
        lp.topMargin = if (addTopMargin) (8 * density).toInt() else 0
        card.layoutParams = lp

        val online = device.activeCount > 0
        if (online) {
            card.strokeColor = (primaryColor and 0x00FFFFFF) or 0x55000000
        }

        val nameView = card.findViewById<TextView>(R.id.lan_device_name)
        val statusView = card.findViewById<TextView>(R.id.lan_device_status)
        val subtitleView = card.findViewById<TextView>(R.id.lan_device_subtitle)
        val todayView = card.findViewById<TextView>(R.id.lan_device_today)
        val totalView = card.findViewById<TextView>(R.id.lan_device_total)

        nameView.text = formatDeviceDisplayName(device)
        statusView.text = context.getString(
            if (online) R.string.proxy_share_device_online else R.string.proxy_share_device_offline
        )
        if (online) {
            statusView.setTextColor(0xFF16A34A.toInt())
            statusView.background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = 999f * density
                setColor(0x1F16A34A)
            }
        } else {
            val onSurface = context.resolveThemedColor(com.google.android.material.R.attr.colorOnSurface)
            if (onSurface != 0) {
                statusView.setTextColor((onSurface and 0x00FFFFFF) or 0x99000000.toInt())
            }
        }

        subtitleView.text = if (device.macAddress.isNotBlank()) {
            context.getString(
                R.string.proxy_share_device_mac_ip,
                device.macAddress,
                device.lastIp.ifBlank { "-" }
            )
        } else {
            context.getString(
                R.string.proxy_share_device_ip_only,
                device.lastIp.ifBlank { device.deviceKey }
            )
        }

        todayView.text = context.getString(
            R.string.proxy_share_device_today_fmt,
            device.todayTotal.formatTrafficBytes()
        )
        totalView.text = context.getString(
            R.string.proxy_share_device_total_fmt,
            device.totalBytes.formatTrafficBytes()
        )

        card.setOnClickListener {
            showDeviceDetailDialog(device)
        }

        return card
    }

    private fun showPortDialog() {
        val state = currentState
        val density = context.resources.displayMetrics.density
        val container = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            val padH = (20 * density).toInt()
            val padV = (12 * density).toInt()
            setPadding(padH, padV, padH, padV)
        }

        val input = EditText(context).apply {
            inputType = InputType.TYPE_CLASS_NUMBER
            hint = context.getString(R.string.proxy_share_port_hint)
            setText((state?.port ?: 7890).toString())
            setSelection(text.length)
        }

        // Quick preset chips row (7890 / 7891 / 10809)
        val presetsRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                bottomMargin = (10 * density).toInt()
            }
        }
        listOf(7890, 7891, 10809).forEachIndexed { idx, preset ->
            val chip = TextView(context).apply {
                text = preset.toString()
                textSize = 12f
                setTextColor(primaryColor)
                setBackgroundResource(R.drawable.bg_pill_chip)
                setPadding((12 * density).toInt(), (5 * density).toInt(), (12 * density).toInt(), (5 * density).toInt())
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply {
                    if (idx > 0) marginStart = (8 * density).toInt()
                }
                setOnClickListener {
                    input.setText(preset.toString())
                    input.setSelection(input.text.length)
                }
            }
            presetsRow.addView(chip)
        }

        container.addView(presetsRow)
        container.addView(input)

        AlertDialog.Builder(context)
            .setTitle(R.string.proxy_share_port_dialog_title)
            .setView(container)
            .setPositiveButton(R.string.ok) { _, _ ->
                val p = input.text.toString().trim().toIntOrNull()
                if (p == null || p !in 1024..65535) {
                    Toast.makeText(context, R.string.proxy_share_port_invalid, Toast.LENGTH_SHORT).show()
                } else {
                    requests.trySend(Request.SetPort(p))
                }
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    fun showAuthCredentialsDialog(
        currentUser: String,
        currentPass: String,
        onCancelled: (() -> Unit)? = null,
    ) {
        val density = context.resources.displayMetrics.density
        val container = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            val padH = (20 * density).toInt()
            val padV = (12 * density).toInt()
            setPadding(padH, padV, padH, padV)
        }

        val userInput = EditText(context).apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
            hint = context.getString(R.string.proxy_share_auth_user_hint)
            setText(currentUser.ifBlank { "admin" })
        }

        val passInput = EditText(context).apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
            hint = context.getString(R.string.proxy_share_auth_pass_hint)
            setText(currentPass)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = (8 * density).toInt()
            }
        }

        container.addView(userInput)
        container.addView(passInput)

        var submitted = false
        val dialog = AlertDialog.Builder(context)
            .setTitle(R.string.proxy_share_auth_dialog_title)
            .setView(container)
            .setPositiveButton(R.string.ok) { _, _ ->
                val u = userInput.text.toString().trim()
                val p = passInput.text.toString().trim()
                if (u.isEmpty() || p.isEmpty() || u.contains(':') || p.contains(':')) {
                    Toast.makeText(context, R.string.proxy_share_auth_invalid, Toast.LENGTH_SHORT).show()
                    onCancelled?.invoke()
                } else {
                    submitted = true
                    requests.trySend(Request.SetAuthCredentials(u, p))
                }
            }
            .setNegativeButton(R.string.cancel) { _, _ ->
                onCancelled?.invoke()
            }
            .setOnCancelListener {
                if (!submitted) onCancelled?.invoke()
            }
            .show()
        dialog.setCanceledOnTouchOutside(true)
    }

    private fun showDeviceDetailDialog(device: LanDeviceStat) {
        val displayName = formatDeviceDisplayName(device)
        val macDisplay = device.macAddress.ifBlank {
            context.getString(R.string.proxy_share_device_mac_restricted)
        }
        val lastSeenStr = if (device.lastSeen > 0L) {
            dateTimeFormat.format(Date(device.lastSeen))
        } else {
            "-"
        }

        val metaBlock = context.getString(
            R.string.proxy_share_device_detail_meta,
            macDisplay,
            device.lastIp.ifBlank { "-" },
            device.activeCount,
            device.totalConns,
            lastSeenStr,
        )
        val usageBlock = context.getString(
            R.string.proxy_share_device_usage_block,
            device.todayTotal.formatTrafficBytes(),
            device.todayUpload.formatTrafficBytes(),
            device.todayDownload.formatTrafficBytes(),
            device.last7DaysTotal.formatTrafficBytes(),
            device.last30DaysTotal.formatTrafficBytes(),
            device.totalBytes.formatTrafficBytes(),
            device.totalUpload.formatTrafficBytes(),
            device.totalDownload.formatTrafficBytes(),
        )

        val historyText = if (device.recentDays.isEmpty()) {
            context.getString(R.string.proxy_share_device_no_daily)
        } else {
            device.recentDays.take(15).joinToString("\n") { pt ->
                "${pt.day}   ${pt.total.formatTrafficBytes()}（↑ ${pt.upload.formatTrafficBytes()} / ↓ ${pt.download.formatTrafficBytes()}）"
            }
        }

        val fullMessage = buildString {
            append(metaBlock)
            append("\n\n")
            append(usageBlock)
            append("\n\n")
            append(context.getString(R.string.proxy_share_device_history_title))
            append("\n")
            append(historyText)
        }

        AlertDialog.Builder(context)
            .setTitle(displayName)
            .setMessage(fullMessage)
            .setPositiveButton(R.string.proxy_share_device_rename) { _, _ ->
                showRenameDeviceDialog(device)
            }
            .setNeutralButton(R.string.proxy_share_device_delete) { _, _ ->
                confirmDeleteDevice(device, displayName)
            }
            .setNegativeButton(R.string.close, null)
            .show()
    }

    private fun showRenameDeviceDialog(device: LanDeviceStat) {
        val density = context.resources.displayMetrics.density
        val container = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            val padH = (20 * density).toInt()
            val padV = (10 * density).toInt()
            setPadding(padH, padV, padH, padV)
        }

        val input = EditText(context).apply {
            hint = context.getString(R.string.proxy_share_device_rename_hint)
            setText(device.customName)
            setSelection(text.length)
            isSingleLine = true
        }
        container.addView(input)

        AlertDialog.Builder(context)
            .setTitle(R.string.proxy_share_device_rename_title)
            .setView(container)
            .setPositiveButton(R.string.ok) { _, _ ->
                requests.trySend(Request.RenameDevice(device.deviceKey, input.text.toString().trim()))
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun confirmDeleteDevice(device: LanDeviceStat, displayName: String) {
        AlertDialog.Builder(context)
            .setTitle(R.string.proxy_share_device_delete)
            .setMessage(context.getString(R.string.proxy_share_device_delete_confirm, displayName))
            .setPositiveButton(R.string.ok) { _, _ ->
                requests.trySend(Request.DeleteDevice(device.deviceKey))
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    init {
        binding.surface = surface
        binding.activityBarLayout.applyFrom(context)
        binding.scrollRoot.bindAppBarElevation(binding.activityBarLayout)

        val screen = preferenceScreen(context) {
            category(R.string.proxy_share_basic_section)

            allowLanPref = switch(
                value = ::allowLanBacking,
                icon = R.drawable.ic_baseline_wifi_tethering,
                title = R.string.lan_share_switch_title,
                summary = R.string.proxy_share_switch_summary_off,
            ) {
                listener = OnChangedListener {
                    if (!suppressPreferenceCallbacks) {
                        requests.trySend(Request.ToggleAllowLan(allowLanBacking))
                    }
                }
            }

            portPref = clickable(
                title = R.string.proxy_share_port_title,
                icon = R.drawable.ic_baseline_dns,
                summary = R.string.lan_share_port_default,
            ) {
                clicked { showPortDialog() }
            }

            authSwitchPref = switch(
                value = ::authEnabledBacking,
                icon = R.drawable.ic_baseline_key,
                title = R.string.proxy_share_auth_switch_title,
                summary = R.string.proxy_share_auth_switch_summary_off,
            ) {
                listener = OnChangedListener {
                    if (!suppressPreferenceCallbacks) {
                        requests.trySend(Request.ToggleAuth(authEnabledBacking))
                    }
                }
            }

            authCredPref = clickable(
                title = R.string.proxy_share_auth_cred_title,
                icon = R.drawable.ic_baseline_edit,
                summary = R.string.proxy_share_auth_cred_summary_empty,
            ) {
                clicked {
                    val state = currentState
                    showAuthCredentialsDialog(
                        currentUser = state?.authUsername.orEmpty(),
                        currentPass = state?.authPassword.orEmpty(),
                    )
                }
            }
        }

        binding.preferencesContainer.addView(screen.root)

        binding.btnProxyShareRefresh.setOnClickListener {
            requests.trySend(Request.Refresh)
        }
    }
}
