package com.github.kr328.clash.design

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.text.Editable
import android.text.TextWatcher
import android.view.View
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.core.content.getSystemService
import androidx.recyclerview.widget.LinearLayoutManager
import com.github.kr328.clash.core.model.LogMessage
import com.github.kr328.clash.design.adapter.EnhancedLogAdapter
import com.github.kr328.clash.design.databinding.DesignLogcatBinding
import com.github.kr328.clash.design.ui.ToastDuration
import com.github.kr328.clash.design.util.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Locale

class LogcatDesign(
    context: Context,
    private val streaming: Boolean,
) : Design<LogcatDesign.Request>(context) {
    enum class Request {
        Close, Delete, Export
    }

    private val binding = DesignLogcatBinding
        .inflate(context.layoutInflater, context.root, false)

    private val primaryColor = context.resolveThemedColor(com.google.android.material.R.attr.colorPrimary)
    private val normalTextColor = context.resolveThemedColor(android.R.attr.textColor)
    private val detailTimeFormat = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US)

    private var allMessages: List<LogMessage> = emptyList()
    private var selectedLevel: LogMessage.Level? = null
    private var searchQuery: String = ""

    private val adapter = EnhancedLogAdapter(
        context = context,
        onClick = { msg -> showLogDetail(msg) },
        onLongClick = { msg -> copyLog(msg) },
    )

    suspend fun patchMessages(messages: List<LogMessage>, removed: Int, appended: Int) {
        allMessages = if (streaming) messages.asReversed() else messages
        applyFilterAndSubmit()
    }

    private suspend fun applyFilterAndSubmit() {
        val raw = allMessages
        val level = selectedLevel
        val query = searchQuery.trim().lowercase()

        val filtered = withContext(Dispatchers.Default) {
            raw.filter { msg ->
                val matchesLevel = level == null || msg.level == level
                if (!matchesLevel) return@filter false
                if (query.isEmpty()) return@filter true
                msg.message.lowercase().contains(query) || msg.level.name.lowercase().contains(query)
            }
        }

        withContext(Dispatchers.Main) {
            adapter.submit(filtered)
            binding.logcatCountText.text = context.getString(R.string.format_logs_summary, filtered.size, raw.size)
        }
    }

    private fun showLogDetail(msg: LogMessage) {
        val body = buildString {
            append("[${msg.level.name.uppercase()}] ${detailTimeFormat.format(msg.time)}\n\n")
            append(msg.message)
        }
        AlertDialog.Builder(context)
            .setTitle(R.string.log_detail_title)
            .setMessage(body)
            .setPositiveButton(R.string.copy) { _, _ -> copyLog(msg) }
            .setNegativeButton(R.string.ok, null)
            .show()
    }

    private fun copyLog(msg: LogMessage) {
        val data = ClipData.newPlainText("log_message", "[${msg.level.name}] ${msg.message}")
        context.getSystemService<ClipboardManager>()?.setPrimaryClip(data)
        launch {
            showToast(R.string.copied, ToastDuration.Short)
        }
    }

    private fun updateChipStyles() {
        applyChip(binding.logcatChipAll, selectedLevel == null)
        applyChip(binding.logcatChipInfo, selectedLevel == LogMessage.Level.Info)
        applyChip(binding.logcatChipWarn, selectedLevel == LogMessage.Level.Warning)
        applyChip(binding.logcatChipError, selectedLevel == LogMessage.Level.Error)
        applyChip(binding.logcatChipDebug, selectedLevel == LogMessage.Level.Debug)
    }

    private fun applyChip(view: TextView, selected: Boolean) {
        val density = context.resources.displayMetrics.density
        view.background = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = 999f * density
            setColor(if (selected) primaryColor else Color.parseColor("#18808080"))
        }
        view.setTextColor(if (selected) Color.WHITE else normalTextColor)
        view.alpha = if (selected) 1.0f else 0.8f
    }

    override val root: View
        get() = binding.root

    init {
        binding.self = this
        binding.streaming = streaming

        binding.activityBarLayout.applyFrom(context)

        binding.recyclerList.layoutManager = LinearLayoutManager(context)
        binding.recyclerList.adapter = adapter

        binding.logcatChipAll.setOnClickListener {
            selectedLevel = null
            updateChipStyles()
            launch { applyFilterAndSubmit() }
        }
        binding.logcatChipInfo.setOnClickListener {
            selectedLevel = LogMessage.Level.Info
            updateChipStyles()
            launch { applyFilterAndSubmit() }
        }
        binding.logcatChipWarn.setOnClickListener {
            selectedLevel = LogMessage.Level.Warning
            updateChipStyles()
            launch { applyFilterAndSubmit() }
        }
        binding.logcatChipError.setOnClickListener {
            selectedLevel = LogMessage.Level.Error
            updateChipStyles()
            launch { applyFilterAndSubmit() }
        }
        binding.logcatChipDebug.setOnClickListener {
            selectedLevel = LogMessage.Level.Debug
            updateChipStyles()
            launch { applyFilterAndSubmit() }
        }

        binding.logcatSearchInput.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                searchQuery = s?.toString().orEmpty()
                launch { applyFilterAndSubmit() }
            }
        })

        updateChipStyles()
    }
}
