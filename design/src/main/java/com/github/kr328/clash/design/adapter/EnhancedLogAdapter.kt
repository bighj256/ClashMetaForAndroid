package com.github.kr328.clash.design.adapter

import android.content.Context
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView
import com.github.kr328.clash.core.model.LogMessage
import com.github.kr328.clash.design.R
import com.github.kr328.clash.design.util.resolveThemedColor
import java.text.SimpleDateFormat
import java.util.Locale

class EnhancedLogAdapter(
    private val context: Context,
    private val onClick: (LogMessage) -> Unit,
    private val onLongClick: (LogMessage) -> Unit,
) : RecyclerView.Adapter<EnhancedLogAdapter.Holder>() {

    data class ParsedMeta(
        val tag: String?,
        val target: String?,
        val rule: String?,
        val proxy: String?,
    )

    private var items: List<LogMessage> = emptyList()

    private val timeFormat = SimpleDateFormat("HH:mm:ss.SSS", Locale.US)
    private val density = context.resources.displayMetrics.density

    private val colorPrimary = context.resolveThemedColor(com.google.android.material.R.attr.colorPrimary)
    private val colorError = Color.parseColor("#DC2626")
    private val colorWarn = Color.parseColor("#D97706")
    private val colorDebug = Color.parseColor("#64748B")
    private val colorDirect = Color.parseColor("#0F8B6D")

    fun submit(messages: List<LogMessage>) {
        items = messages
        notifyDataSetChanged()
    }

    override fun getItemCount(): Int = items.size

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
        val view = LayoutInflater.from(parent.context)
            .inflate(R.layout.item_enhanced_log, parent, false)
        return Holder(view)
    }

    override fun onBindViewHolder(holder: Holder, position: Int) {
        holder.bind(items[position])
    }

    inner class Holder(view: View) : RecyclerView.ViewHolder(view) {
        private val levelBadge: TextView = view.findViewById(R.id.log_level_badge)
        private val tagBadge: TextView = view.findViewById(R.id.log_tag_badge)
        private val timeTv: TextView = view.findViewById(R.id.log_time)
        private val structuredBox: View = view.findViewById(R.id.log_structured_box)
        private val targetHostTv: TextView = view.findViewById(R.id.log_target_host)
        private val routeMetaTv: TextView = view.findViewById(R.id.log_route_meta)
        private val messageTv: TextView = view.findViewById(R.id.log_message)

        fun bind(msg: LogMessage) {
            val (label, color) = when (msg.level) {
                LogMessage.Level.Error -> "ERROR" to colorError
                LogMessage.Level.Warning -> "WARN" to colorWarn
                LogMessage.Level.Info -> "INFO" to colorPrimary
                LogMessage.Level.Debug -> "DEBUG" to colorDebug
                else -> msg.level.name.uppercase() to colorDebug
            }

            levelBadge.text = label
            levelBadge.setTextColor(color)
            levelBadge.background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = 999f * density
                setColor(Color.argb(32, Color.red(color), Color.green(color), Color.blue(color)))
            }

            timeTv.text = timeFormat.format(msg.time)

            val parsed = parseLogMessage(msg.message)
            if (parsed.tag != null) {
                tagBadge.visibility = View.VISIBLE
                tagBadge.text = parsed.tag
            } else {
                tagBadge.visibility = View.GONE
            }

            if (parsed.target != null && (parsed.rule != null || parsed.proxy != null)) {
                structuredBox.visibility = View.VISIBLE
                targetHostTv.text = parsed.target
                val parts = buildList {
                    parsed.proxy?.let { add(context.getString(R.string.label_node_prefix, it)) }
                    parsed.rule?.let { add(context.getString(R.string.label_rule_prefix, it)) }
                }
                routeMetaTv.text = parts.joinToString("  ·  ")
                val proxyLower = parsed.proxy?.lowercase().orEmpty()
                routeMetaTv.setTextColor(
                    when {
                        proxyLower.contains("direct") -> colorDirect
                        proxyLower.contains("reject") -> colorError
                        else -> colorPrimary
                    }
                )
                messageTv.alpha = 0.72f
            } else {
                structuredBox.visibility = View.GONE
                messageTv.alpha = 0.92f
            }

            messageTv.text = msg.message

            itemView.setOnClickListener { onClick(msg) }
            itemView.setOnLongClickListener {
                onLongClick(msg)
                true
            }
        }
    }

    companion object {
        private val TAG_REGEX = Regex("^\\[([A-Za-z0-9_-]{2,12})]\\s*")
        private val ROUTE_REGEX = Regex("-->\\s*(\\S+)\\s+match\\s+(.+?)\\s+using\\s+(.+)$")

        fun parseLogMessage(raw: String): ParsedMeta {
            val tagMatch = TAG_REGEX.find(raw)
            val tag = tagMatch?.groupValues?.getOrNull(1)

            val routeMatch = ROUTE_REGEX.find(raw)
            if (routeMatch != null) {
                val target = routeMatch.groupValues[1].trim()
                val rule = routeMatch.groupValues[2].trim()
                val proxy = routeMatch.groupValues[3].trim()
                return ParsedMeta(tag = tag, target = target, rule = rule, proxy = proxy)
            }
            return ParsedMeta(tag = tag, target = null, rule = null, proxy = null)
        }
    }
}
