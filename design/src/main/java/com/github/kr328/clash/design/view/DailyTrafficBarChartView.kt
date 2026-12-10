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

    private var points: List<DailyTrafficPoint> = emptyList()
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

    fun setPoints(days: List<DailyTrafficPoint>) {
        points = days
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)

        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f || points.isEmpty()) return

        val padTop = 18f * density
        val padBottom = 20f * density
        val chartH = (h - padTop - padBottom).coerceAtLeast(1f)
        val baseY = padTop + chartH

        // Reference dashed lines
        canvas.drawLine(0f, padTop, w, padTop, gridPaint)
        canvas.drawLine(0f, padTop + chartH / 2f, w, padTop + chartH / 2f, gridPaint)
        canvas.drawLine(0f, baseY, w, baseY, gridPaint)

        var peak = 1024L * 1024L // min 1 MiB scale
        for (p in points) {
            if (p.total > peak) peak = p.total
        }
        val maxVal = (peak * 1.15f).coerceAtLeast(1024f)

        canvas.drawText(peak.formatTrafficBytes(), w - 2f * density, padTop - 4f * density, peakPaint)

        val count = points.size
        val slotW = w / count.toFloat()
        val barW = (slotW * 0.44f).coerceIn(10f * density, 26f * density)
        val corner = 4f * density

        points.forEachIndexed { idx, p ->
            val centerX = slotW * idx + slotW / 2f
            val left = centerX - barW / 2f
            val right = centerX + barW / 2f

            val total = p.total
            if (total <= 0L) {
                rect.set(left, baseY - 3f * density, right, baseY)
                canvas.drawRoundRect(rect, corner, corner, emptyBarPaint)
            } else {
                val totalH = ((total.toFloat() / maxVal) * chartH).coerceAtLeast(4f * density)
                val downRatio = (p.download.toFloat() / total.toFloat()).coerceIn(0f, 1f)
                val downH = totalH * downRatio
                val topY = baseY - totalH

                // Stacked bar: download on bottom, upload on top
                if (p.upload > 0L) {
                    rect.set(left, topY, right, baseY)
                    canvas.drawRoundRect(rect, corner, corner, uploadPaint)
                }
                if (downH > 0.5f) {
                    rect.set(left, baseY - downH, right, baseY)
                    canvas.drawRoundRect(rect, corner, corner, downloadPaint)
                }

                // Compact label on peak or today's bar
                if (total == peak || idx == count - 1) {
                    val shortVal = formatCompactBytes(total)
                    canvas.drawText(shortVal, centerX, (topY - 3f * density).coerceAtLeast(10f * density), valuePaint)
                }
            }

            val dayLabel = if (idx == count - 1) {
                "今天"
            } else if (p.day.length >= 10) {
                p.day.substring(5).replace('-', '/')
            } else {
                p.day
            }
            canvas.drawText(dayLabel, centerX, h - 4f * density, labelPaint)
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
