package com.github.kr328.clash.design.view

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Shader
import android.util.AttributeSet
import android.view.View
import androidx.annotation.ColorInt
import com.github.kr328.clash.core.util.formatTrafficBytes
import com.github.kr328.clash.design.util.resolveThemedColor
import kotlin.math.max

class TrafficChartView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0,
) : View(context, attrs, defStyleAttr) {

    private val capacity = 60
    private val uploadSamples = LongArray(capacity)
    private val downloadSamples = LongArray(capacity)
    private var sampleCount = 0

    private val density = resources.displayMetrics.density

    private val downloadColor: Int = context.resolveThemedColor(com.google.android.material.R.attr.colorPrimary)
    private val uploadColor: Int = if (isDarkTheme(context)) Color.parseColor("#2CC59B") else Color.parseColor("#0F8B6D")
    private val gridColor: Int = if (isDarkTheme(context)) Color.parseColor("#26FFFFFF") else Color.parseColor("#1A000000")
    private val labelColor: Int = if (isDarkTheme(context)) Color.parseColor("#99FFFFFF") else Color.parseColor("#80000000")

    private val downloadLinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 2.2f * density
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
        color = downloadColor
    }

    private val uploadLinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1.8f * density
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
        color = uploadColor
    }

    private val downloadFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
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
        textAlign = Paint.Align.RIGHT
    }

    private val linePath = Path()
    private val fillPath = Path()

    fun addSample(uploadBytesPerSec: Long, downloadBytesPerSec: Long) {
        if (sampleCount < capacity) {
            uploadSamples[sampleCount] = uploadBytesPerSec.coerceAtLeast(0L)
            downloadSamples[sampleCount] = downloadBytesPerSec.coerceAtLeast(0L)
            sampleCount++
        } else {
            System.arraycopy(uploadSamples, 1, uploadSamples, 0, capacity - 1)
            System.arraycopy(downloadSamples, 1, downloadSamples, 0, capacity - 1)
            uploadSamples[capacity - 1] = uploadBytesPerSec.coerceAtLeast(0L)
            downloadSamples[capacity - 1] = downloadBytesPerSec.coerceAtLeast(0L)
        }
        invalidate()
    }

    fun setSamples(uploads: List<Long>, downloads: List<Long>) {
        val size = minOf(uploads.size, downloads.size)
        if (size <= 0) {
            reset()
            return
        }
        val start = (size - capacity).coerceAtLeast(0)
        val count = size - start
        uploadSamples.fill(0L)
        downloadSamples.fill(0L)
        for (i in 0 until count) {
            uploadSamples[i] = uploads[start + i].coerceAtLeast(0L)
            downloadSamples[i] = downloads[start + i].coerceAtLeast(0L)
        }
        sampleCount = count
        invalidate()
    }

    fun reset() {
        uploadSamples.fill(0L)
        downloadSamples.fill(0L)
        sampleCount = 0
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)

        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        val padTop = 14f * density
        val padBottom = 6f * density
        val chartH = (h - padTop - padBottom).coerceAtLeast(1f)

        // Subtle horizontal reference grid (3 lines)
        for (i in 0..2) {
            val y = padTop + chartH * (i / 2f)
            canvas.drawLine(0f, y, w, y, gridPaint)
        }

        // Peak scale calculation (min 16 KiB/s so flatline looks clean)
        var peak = 16L * 1024L
        for (i in 0 until sampleCount) {
            if (uploadSamples[i] > peak) peak = uploadSamples[i]
            if (downloadSamples[i] > peak) peak = downloadSamples[i]
        }
        // Nice headroom (+15%)
        val maxVal = (peak * 1.15f).coerceAtLeast(1024f)

        // Draw peak label top-right
        val peakText = "${peak.formatTrafficBytes()}/s"
        canvas.drawText(peakText, w - 4f * density, padTop - 3f * density, labelPaint)

        if (sampleCount < 2) return

        val stepX = w / (capacity - 1).toFloat()
        val startOffset = capacity - sampleCount

        // Draw download area + curve
        buildSeriesPath(downloadSamples, sampleCount, startOffset, stepX, padTop, chartH, maxVal, withFill = true, bottomY = padTop + chartH)
        downloadFillPaint.shader = LinearGradient(
            0f, padTop, 0f, padTop + chartH,
            adjustAlpha(downloadColor, 0.20f),
            adjustAlpha(downloadColor, 0.01f),
            Shader.TileMode.CLAMP
        )
        canvas.drawPath(fillPath, downloadFillPaint)
        canvas.drawPath(linePath, downloadLinePaint)

        // Draw upload curve
        buildSeriesPath(uploadSamples, sampleCount, startOffset, stepX, padTop, chartH, maxVal, withFill = false, bottomY = padTop + chartH)
        canvas.drawPath(linePath, uploadLinePaint)
    }

    private fun buildSeriesPath(
        samples: LongArray,
        count: Int,
        startOffset: Int,
        stepX: Float,
        padTop: Float,
        chartH: Float,
        maxVal: Float,
        withFill: Boolean,
        bottomY: Float,
    ) {
        linePath.reset()
        if (withFill) fillPath.reset()

        var prevX = 0f
        var prevY = 0f
        var firstX = 0f

        for (i in 0 until count) {
            val x = (startOffset + i) * stepX
            val ratio = (samples[i].toFloat() / maxVal).coerceIn(0f, 1f)
            val y = padTop + chartH * (1f - ratio)

            if (i == 0) {
                linePath.moveTo(x, y)
                if (withFill) {
                    fillPath.moveTo(x, bottomY)
                    fillPath.lineTo(x, y)
                }
                firstX = x
            } else {
                val midX = (prevX + x) / 2f
                linePath.cubicTo(midX, prevY, midX, y, x, y)
                if (withFill) {
                    fillPath.cubicTo(midX, prevY, midX, y, x, y)
                }
            }
            prevX = x
            prevY = y
        }

        if (withFill && count > 1) {
            fillPath.lineTo(prevX, bottomY)
            fillPath.lineTo(firstX, bottomY)
            fillPath.close()
        }
    }

    @ColorInt
    private fun adjustAlpha(@ColorInt color: Int, factor: Float): Int {
        val alpha = (Color.alpha(color) * factor).toInt().coerceIn(0, 255)
        return Color.argb(alpha, Color.red(color), Color.green(color), Color.blue(color))
    }

    private fun isDarkTheme(context: Context): Boolean {
        val bg = context.resolveThemedColor(android.R.attr.windowBackground)
        val lum = (0.299 * Color.red(bg) + 0.587 * Color.green(bg) + 0.114 * Color.blue(bg)) / 255.0
        return lum < 0.5
    }
}
