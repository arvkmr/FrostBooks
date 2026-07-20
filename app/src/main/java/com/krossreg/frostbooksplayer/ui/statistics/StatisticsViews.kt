package com.krossreg.frostbooksplayer.ui.statistics

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.util.AttributeSet
import android.util.TypedValue
import android.view.View
import androidx.core.content.ContextCompat
import androidx.core.graphics.ColorUtils
import com.krossreg.frostbooksplayer.R
import kotlin.math.ceil
import kotlin.math.max

private fun Context.themeAccent(): Int {
    val value = TypedValue()
    return if (theme.resolveAttribute(android.R.attr.colorAccent, value, true)) value.data
    else ContextCompat.getColor(this, R.color.colorAccentGold)
}

private fun Context.sp(value: Float): Float = value * resources.displayMetrics.scaledDensity
private fun Context.dp(value: Float): Float = value * resources.displayMetrics.density

class ListeningTimeChartView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {
    private val gridPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = ContextCompat.getColor(context, R.color.colorDivider)
        strokeWidth = context.dp(1f)
    }
    private val barPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = context.themeAccent() }
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = ContextCompat.getColor(context, R.color.colorTextSecondary)
        textSize = context.sp(11f)
    }
    private var bins: List<StatisticsChartBin> = emptyList()

    fun submitBins(value: List<StatisticsChartBin>) {
        bins = value
        contentDescription = if (value.any { it.durationMs > 0 }) {
            value.filter { it.durationMs > 0 }.joinToString { "${it.label}: ${formatAxis(it.durationMs)}" }
        } else context.getString(R.string.statistics_no_activity)
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val left = context.dp(58f)
        val right = width - context.dp(8f)
        val top = context.dp(8f)
        val bottom = height - context.dp(30f)
        if (right <= left || bottom <= top) return

        val rawMax = bins.maxOfOrNull { it.durationMs } ?: 0L
        val axisMax = niceDurationMax(rawMax)
        for (tick in 0..3) {
            val fraction = tick / 3f
            val y = bottom - (bottom - top) * fraction
            canvas.drawLine(left, y, right, y, gridPaint)
            val label = formatAxis((axisMax * fraction).toLong())
            canvas.drawText(label, context.dp(2f), y + context.dp(4f), textPaint)
        }

        if (bins.isEmpty()) return
        val slot = (right - left) / bins.size
        val barWidth = minOf(slot * 0.72f, context.dp(34f))
        val radius = context.dp(5f)
        bins.forEachIndexed { index, bin ->
            val center = left + slot * index + slot / 2f
            val fraction = if (axisMax <= 0L) 0f else bin.durationMs.toFloat() / axisMax
            val barTop = bottom - (bottom - top) * fraction.coerceIn(0f, 1f)
            if (bin.durationMs > 0L) {
                canvas.drawRoundRect(
                    RectF(center - barWidth / 2f, barTop, center + barWidth / 2f, bottom),
                    radius,
                    radius,
                    barPaint
                )
            }
            if (bin.label.isNotEmpty()) {
                val textWidth = textPaint.measureText(bin.label)
                canvas.drawText(bin.label, center - textWidth / 2f, height - context.dp(8f), textPaint)
            }
        }
    }

    private fun niceDurationMax(value: Long): Long {
        if (value <= 0) return 60 * 60 * 1000L
        val step = when {
            value <= 15 * 60 * 1000L -> 5 * 60 * 1000L
            value <= 60 * 60 * 1000L -> 15 * 60 * 1000L
            value <= 6 * 60 * 60 * 1000L -> 60 * 60 * 1000L
            else -> 3 * 60 * 60 * 1000L
        }
        return (ceil(value.toDouble() / step).toLong() * step).coerceAtLeast(step)
    }

    private fun formatAxis(durationMs: Long): String {
        val totalMinutes = durationMs / 60_000L
        val hours = totalMinutes / 60
        val minutes = totalMinutes % 60
        return when {
            hours > 0 && minutes > 0 -> "${hours}h ${minutes}m"
            hours > 0 -> "${hours}h"
            else -> "${minutes}m"
        }
    }
}

class ListeningHeatmapView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = ContextCompat.getColor(context, R.color.colorTextSecondary)
        textSize = context.sp(10f)
    }
    private val cellPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val emptyColor = ContextCompat.getColor(context, R.color.colorSurfaceElevated)
    private val accentColor = context.themeAccent()
    private var cells: List<StatisticsHeatmapCell> = emptyList()

    fun submitCells(value: List<StatisticsHeatmapCell>) {
        cells = value
        contentDescription = context.getString(
            R.string.statistics_heatmap_description,
            value.count { it.durationMs > 0 }
        )
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val labels = arrayOf("M", "T", "W", "T", "F", "S", "S")
        val left = context.dp(24f)
        val top = context.dp(5f)
        val gap = context.dp(2f)
        val usableWidth = width - left - context.dp(4f)
        val cellWidth = (usableWidth - gap * 23) / 24f
        val cellHeight = minOf(context.dp(14f), (height - top - context.dp(22f) - gap * 6) / 7f)
        val radius = context.dp(2.5f)

        for (day in 0 until 7) {
            val y = top + day * (cellHeight + gap)
            canvas.drawText(labels[day], context.dp(2f), y + cellHeight - context.dp(2f), textPaint)
            for (hour in 0 until 24) {
                val cell = cells.firstOrNull { it.dayIndex == day && it.hour == hour }
                val intensity = cell?.intensity?.coerceIn(0f, 1f) ?: 0f
                cellPaint.color = if (intensity <= 0f) emptyColor else ColorUtils.blendARGB(
                    emptyColor,
                    accentColor,
                    max(0.22f, intensity)
                )
                val x = left + hour * (cellWidth + gap)
                canvas.drawRoundRect(RectF(x, y, x + cellWidth, y + cellHeight), radius, radius, cellPaint)
            }
        }
        val labelY = top + 7 * (cellHeight + gap) + context.dp(11f)
        listOf(0, 6, 12, 18).forEach { hour ->
            val x = left + hour * (cellWidth + gap)
            canvas.drawText(hour.toString(), x, labelY, textPaint)
        }
    }
}

class ActivityStreakView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = context.themeAccent() }
    private val emptyPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = ContextCompat.getColor(context, R.color.colorSurfaceElevated)
        style = Paint.Style.FILL
    }
    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = ContextCompat.getColor(context, R.color.colorDivider)
        style = Paint.Style.STROKE
        strokeWidth = context.dp(1f)
    }
    private var days = List(30) { false }

    fun submitDays(value: List<Boolean>) {
        days = value.takeLast(30).let { List(30 - it.size) { false } + it }
        contentDescription = context.resources.getQuantityString(
            R.plurals.statistics_active_days_description,
            days.count { it },
            days.count { it }
        )
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val count = days.size
        if (count == 0) return
        val slot = width / count.toFloat()
        val radius = minOf(context.dp(5f), slot * 0.33f)
        val cy = height / 2f
        days.forEachIndexed { index, active ->
            val cx = slot * index + slot / 2f
            canvas.drawCircle(cx, cy, radius, if (active) fillPaint else emptyPaint)
            if (!active) canvas.drawCircle(cx, cy, radius, strokePaint)
        }
    }
}
