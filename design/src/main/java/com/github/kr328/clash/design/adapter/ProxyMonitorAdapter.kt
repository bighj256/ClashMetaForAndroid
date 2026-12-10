package com.github.kr328.clash.design.adapter

import android.content.Context
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView
import com.github.kr328.clash.core.model.ConnectionInfo
import com.github.kr328.clash.core.util.formatTrafficBytes
import com.github.kr328.clash.design.R
import com.github.kr328.clash.design.model.ProxiedAppSummary
import com.github.kr328.clash.design.model.ResolvedAppMeta
import com.github.kr328.clash.design.util.resolveThemedColor

class ProxyMonitorAdapter(
    private val context: Context,
    private val onAppClick: (ProxiedAppSummary) -> Unit,
    private val onConnectionClick: (ConnectionInfo, ResolvedAppMeta) -> Unit,
) : RecyclerView.Adapter<RecyclerView.ViewHolder>() {

    enum class Mode {
        ByApp,
        ByConnection,
    }

    private var mode: Mode = Mode.ByApp
    private var appItems: List<ProxiedAppSummary> = emptyList()
    private var connItems: List<Pair<ConnectionInfo, ResolvedAppMeta>> = emptyList()

    private val primaryColor = context.resolveThemedColor(com.google.android.material.R.attr.colorPrimary)
    private val directColor = Color.parseColor("#0F8B6D")
    private val rejectColor = Color.parseColor("#DC2626")
    private val activeDotColor = Color.parseColor("#10B981")
    private val idleDotColor = Color.parseColor("#64748B")

    fun submitApps(items: List<ProxiedAppSummary>) {
        mode = Mode.ByApp
        appItems = items
        notifyDataSetChanged()
    }

    fun submitConnections(items: List<Pair<ConnectionInfo, ResolvedAppMeta>>) {
        mode = Mode.ByConnection
        connItems = items
        notifyDataSetChanged()
    }

    override fun getItemViewType(position: Int): Int = mode.ordinal

    override fun getItemCount(): Int {
        return when (mode) {
            Mode.ByApp -> appItems.size
            Mode.ByConnection -> connItems.size
        }
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
        val inflater = LayoutInflater.from(parent.context)
        return if (viewType == Mode.ByApp.ordinal) {
            AppViewHolder(inflater.inflate(R.layout.item_proxied_app, parent, false))
        } else {
            ConnViewHolder(inflater.inflate(R.layout.item_connection_record, parent, false))
        }
    }

    override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
        when (holder) {
            is AppViewHolder -> holder.bind(appItems[position])
            is ConnViewHolder -> {
                val (conn, meta) = connItems[position]
                holder.bind(conn, meta)
            }
        }
    }

    inner class AppViewHolder(view: View) : RecyclerView.ViewHolder(view) {
        private val icon: ImageView = view.findViewById(R.id.app_icon)
        private val activeDot: View = view.findViewById(R.id.active_dot)
        private val name: TextView = view.findViewById(R.id.app_name)
        private val totalTraffic: TextView = view.findViewById(R.id.app_traffic_total)
        private val pkgMeta: TextView = view.findViewById(R.id.app_package_meta)
        private val connCount: TextView = view.findViewById(R.id.app_conn_count)
        private val nodeBadge: TextView = view.findViewById(R.id.app_node_badge)
        private val ruleBadge: TextView = view.findViewById(R.id.app_rule_badge)

        fun bind(item: ProxiedAppSummary) {
            icon.setImageDrawable(item.icon)
            name.text = item.label
            totalTraffic.text = item.totalBytes.formatTrafficBytes()
            pkgMeta.text = "${item.packageName}  ·  ↑ ${item.uploadBytes.formatTrafficBytes()} ↓ ${item.downloadBytes.formatTrafficBytes()}"
            connCount.text = if (item.activeCount > 0) {
                context.getString(R.string.format_app_conn_count, item.activeCount, item.totalCount)
            } else {
                context.getString(R.string.format_app_history_count, item.totalCount)
            }

            activeDot.background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(if (item.activeCount > 0) activeDotColor else idleDotColor)
            }

            nodeBadge.text = context.getString(R.string.label_group_prefix, item.policyGroup)
            nodeBadge.setTextColor(
                when {
                    item.hasProxied -> primaryColor
                    item.isReject || item.policyGroup.contains("REJECT", ignoreCase = true) -> rejectColor
                    else -> directColor
                }
            )

            ruleBadge.text = context.getString(R.string.label_rule_prefix, item.primaryRule.ifBlank { "-" })

            itemView.setOnClickListener { onAppClick(item) }
        }
    }

    inner class ConnViewHolder(view: View) : RecyclerView.ViewHolder(view) {
        private val appIcon: ImageView = view.findViewById(R.id.conn_app_icon)
        private val appName: TextView = view.findViewById(R.id.conn_app_name)
        private val networkBadge: TextView = view.findViewById(R.id.conn_network_badge)
        private val traffic: TextView = view.findViewById(R.id.conn_traffic)
        private val host: TextView = view.findViewById(R.id.conn_host)
        private val node: TextView = view.findViewById(R.id.conn_node)
        private val rule: TextView = view.findViewById(R.id.conn_rule)

        fun bind(conn: ConnectionInfo, meta: ResolvedAppMeta) {
            appIcon.setImageDrawable(meta.icon)
            appName.text = meta.label
            val stateText = if (conn.active) context.getString(R.string.status_active) else context.getString(R.string.status_closed)
            networkBadge.text = "${conn.network.uppercase()} · $stateText"
            networkBadge.setTextColor(if (conn.active) activeDotColor else idleDotColor)
            traffic.text = "↑ ${conn.upload.formatTrafficBytes()}  ↓ ${conn.download.formatTrafficBytes()}"
            host.text = conn.targetDisplay
            val groupLabel = if (conn.outboundNode.isNotBlank() && conn.outboundNode != conn.policyGroup) {
                "${conn.policyGroup} (${conn.outboundNode})"
            } else {
                conn.policyGroup
            }
            node.text = context.getString(R.string.label_group_prefix, groupLabel)
            node.setTextColor(
                when {
                    conn.isProxied -> primaryColor
                    conn.isReject -> rejectColor
                    else -> directColor
                }
            )
            rule.text = context.getString(R.string.label_rule_prefix, conn.ruleDisplay)

            itemView.setOnClickListener { onConnectionClick(conn, meta) }
        }
    }
}
