package com.github.kr328.clash.design.view

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.RectF
import android.util.AttributeSet
import android.view.View
import com.github.kr328.clash.core.util.formatTrafficBytes
import com.github.kr328.clash.design.util.resolveThemedColor
import com.github.kr328.clash.service.data.DailyTrafficPoint

class DailyTrafficBarChartView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0,
) : View(context, attrs, defStyleAttr) {

    enum class RangeMode {
        TodayHourly,
        Last7Days,
        Last30Days,
    }

    private var points: List<DailyTrafficPoint> = emptyList()
    private var rangeMode: RangeMode = RangeMode.TodayHourly
    private val density = resources.displayMetrics.density

    private val downloadColor: Int = context.resolveThemedColor(com.google.android.material.R.attr.colorPrimary)
    private val uploadColor: Int = if (isDarkTheme(context)) Color.parseColor("#2CC59B") else Color.parseColor("#0F8B6D")
    private val emptyBarColor: Int = if (isDarkTheme(context)) Color.parseColor("#1FFFFFFF") else Color.parseColor("#14000000")
    private val gridColor: Int = if (isDarkTheme(context)) Color.parseColor("#22FFFFFF") else Color.parseColor("#16000000")
    private val labelColor: Int = if (isDarkTheme(context)) Color.parseColor("#A6FFFFFF") else Color.parseColor("#8A000000")

    private val downloadPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = downloadColor
    }

    private val uploadPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = uploadColor
    }

    private val emptyBarPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = emptyBarColor
    }

    private val gridPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1f * density
        color = gridColor
        pathEffect = DashPathEffect(floatArrayOf(4f * density, 4f * density), 0f)
    }

    private val labelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = labelColor
        textSize = 10f * density
        textAlign = Paint.Align.CENTER
    }

    private val legendPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = labelColor
        textSize = 10f * density
        textAlign = Paint.Align.LEFT
    }

    private val peakPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = labelColor
        textSize = 10f * density
        textAlign = Paint.Align.RIGHT
    }

    private val valuePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = labelColor
        textSize = 9f * density
        textAlign = Paint.Align.CENTER
    }

    private val rect = RectF()

    fun setData(items: List<DailyTrafficPoint>, mode: RangeMode) {
        points = items
        rangeMode = mode
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)

        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f || points.isEmpty()) return

        val padTop = 20f * density
        val padBottom = 20f * density
        val chartH = (h - padTop - padBottom).coerceAtLeast(1f)
        val baseY = padTop + chartH

        // Top-left subtle legend (download / upload)
        val dotR = 3f * density
        val legendY = padTop - 7f * density
        canvas.drawCircle(dotR + 1f * density, legendY, dotR, downloadPaint)
        canvas.drawText("↓", dotR * 2f + 4f * density, padTop - 4f * density, legendPaint)
        val secondDotX = dotR * 2f + 20f * density
        canvas.drawCircle(secondDotX, legendY, dotR, uploadPaint)
        canvas.drawText("↑", secondDotX + dotR + 3f * density, padTop - 4f * density, legendPaint)

        // Reference dashed lines
        canvas.drawLine(0f, padTop, w, padTop, gridPaint)
        canvas.drawLine(0f, padTop + chartH / 2f, w, padTop + chartH / 2f, gridPaint)
        canvas.drawLine(0f, baseY, w, baseY, gridPaint)

        var maxData = 0L
        var peakIdx = -1
        points.forEachIndexed { i, p ->
            if (p.total > maxData) {
                maxData = p.total
                peakIdx = i
            }
        }
        val minScale = when (rangeMode) {
            RangeMode.TodayHourly -> 256L * 1024L // 256 KiB min scale for hourly
            RangeMode.Last7Days, RangeMode.Last30Days -> 1024L * 1024L // 1 MiB min scale for daily
        }
        val scalePeak = maxData.coerceAtLeast(minScale)
        val maxVal = (scalePeak * 1.15f).coerceAtLeast(1024f)

        canvas.drawText(scalePeak.formatTrafficBytes(), w - 2f * density, padTop - 4f * density, peakPaint)

        val count = points.size
        val slotW = w / count.toFloat()
        val barW = when (rangeMode) {
            RangeMode.Last7Days -> (slotW * 0.44f).coerceIn(12f * density, 24f * density)
            RangeMode.TodayHourly -> (slotW * 0.56f).coerceIn(4f * density, 10f * density)
            RangeMode.Last30Days -> (slotW * 0.58f).coerceIn(3f * density, 8f * density)
        }
        val corner = (barW * 0.35f).coerceAtMost(4f * density)

        points.forEachIndexed { idx, p ->
            val centerX = slotW * idx + slotW / 2f
            val left = centerX - barW / 2f
            val right = centerX + barW / 2f

            val total = p.total
            if (total <= 0L) {
                rect.set(left, baseY - 2.5f * density, right, baseY)
                canvas.drawRoundRect(rect, corner, corner, emptyBarPaint)
            } else {
                val totalH = ((total.toFloat() / maxVal) * chartH).coerceAtLeast(3.5f * density)
                val downRatio = (p.download.toFloat() / total.toFloat()).coerceIn(0f, 1f)
                val downH = totalH * downRatio
                val topY = baseY - totalH

                if (p.upload > 0L) {
                    rect.set(left, topY, right, baseY)
                    canvas.drawRoundRect(rect, corner, corner, uploadPaint)
                }
                if (downH > 0.5f) {
                    rect.set(left, baseY - downH, right, baseY)
                    canvas.drawRoundRect(rect, corner, corner, downloadPaint)
                }

                // Compact label on peak bar (and today bar in 7-day mode)
                val showValue = (idx == peakIdx && maxData > 0L) ||
                    (rangeMode == RangeMode.Last7Days && idx == count - 1)
                if (showValue) {
                    val labelX = centerX.coerceIn(16f * density, w - 16f * density)
                    canvas.drawText(
                        formatCompactBytes(total),
                        labelX,
                        (topY - 3f * density).coerceAtLeast(padTop + 9f * density),
                        valuePaint
                    )
                }
            }

            val axisLabel = resolveAxisLabel(idx, count, p.day)
            if (axisLabel != null) {
                val labelX = centerX.coerceIn(14f * density, w - 14f * density)
                canvas.drawText(axisLabel, labelX, h - 4f * density, labelPaint)
            }
        }
    }

    private fun resolveAxisLabel(idx: Int, count: Int, rawDay: String): String? {
        return when (rangeMode) {
            RangeMode.TodayHourly -> {
                if (idx == 0 || idx == 4 || idx == 8 || idx == 12 || idx == 16 || idx == 20 || idx == count - 1) {
                    "${rawDay}h"
                } else {
                    null
                }
            }
            RangeMode.Last7Days -> {
                if (idx == count - 1) {
                    "今天"
                } else if (rawDay.length >= 10) {
                    rawDay.substring(5).replace('-', '/')
                } else {
                    rawDay
                }
            }
            RangeMode.Last30Days -> {
                when (idx) {
                    count - 1 -> "今天"
                    0, 6, 12, 18, 24 -> if (rawDay.length >= 10) rawDay.substring(5).replace('-', '/') else rawDay
                    else -> null
                }
            }
        }
    }

    private fun formatCompactBytes(bytes: Long): String {
        return when {
            bytes >= 1024L * 1024L * 1024L -> String.format("%.1fG", bytes / (1024.0 * 1024.0 * 1024.0))
            bytes >= 1024L * 1024L -> String.format("%.0fM", bytes / (1024.0 * 1024.0))
            bytes >= 1024L -> String.format("%.0fK", bytes / 1024.0)
            else -> "${bytes}B"
        }
    }

    private fun isDarkTheme(context: Context): Boolean {
        val bg = context.resolveThemedColor(android.R.attr.windowBackground)
        val lum = (0.299 * Color.red(bg) + 0.587 * Color.green(bg) + 0.114 * Color.blue(bg)) / 255.0
        return lum < 0.5
    }
}
