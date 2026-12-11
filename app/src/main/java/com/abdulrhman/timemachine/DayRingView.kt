package com.abdulrhman.timemachine

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.util.AttributeSet
import android.view.View
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 1.0.0: the last-24-hours ring on the main screen.
 *
 * It draws only real data: teal arcs for the finished segments that
 * actually exist in the last 24 hours, a red arc for the segment
 * still being recorded (from its start until now), and gaps where
 * nothing was recorded. Top of the ring is 24 hours ago, going
 * clockwise to "now" at the top. No coverage is invented.
 */
class DayRingView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : View(context, attrs) {

    private var recorded: List<Pair<Long, Long>> = emptyList()
    private var live: Pair<Long, Long>? = null
    private var nowMillis: Long = System.currentTimeMillis()

    private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 22f
        color = Color.parseColor("#2A4A63")
    }
    private val recordedPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 22f
        strokeCap = Paint.Cap.ROUND
        color = Color.parseColor("#2DD4D6")
    }
    private val livePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 22f
        strokeCap = Paint.Cap.ROUND
        color = Color.parseColor("#FF6B6B")
    }
    private val tickPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        strokeWidth = 3f
        color = Color.parseColor("#5E7E94")
    }
    private val timePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#EAF6F8")
        textAlign = Paint.Align.CENTER
        isFakeBoldText = true
    }
    private val labelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#A8C6D4")
        textAlign = Paint.Align.CENTER
    }

    /** [recorded] finished intervals, [live] in-progress interval or null. */
    fun setData(recorded: List<Pair<Long, Long>>, live: Pair<Long, Long>?, nowMillis: Long) {
        this.recorded = recorded
        this.live = live
        this.nowMillis = nowMillis
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val size = minOf(width, height).toFloat()
        val cx = width / 2f
        val cy = height / 2f
        val inset = size * 0.09f
        val rect = RectF(cx - size / 2 + inset, cy - size / 2 + inset,
            cx + size / 2 - inset, cy + size / 2 - inset)
        canvas.drawArc(rect, 0f, 360f, false, trackPaint)
        // Hour ticks.
        val rOut = size / 2 - inset + 20f
        val rIn = rOut - 10f
        for (h in 0 until 24) {
            val a = Math.toRadians((h * 15 - 90).toDouble())
            canvas.drawLine(
                cx + (rIn * Math.cos(a)).toFloat(), cy + (rIn * Math.sin(a)).toFloat(),
                cx + (rOut * Math.cos(a)).toFloat(), cy + (rOut * Math.sin(a)).toFloat(),
                tickPaint,
            )
        }
        val windowStart = nowMillis - DAY_MS
        fun arc(interval: Pair<Long, Long>, paint: Paint) {
            val start = interval.first.coerceIn(windowStart, nowMillis)
            val end = interval.second.coerceIn(windowStart, nowMillis)
            if (end <= start) return
            val startAngle = -90f + 360f * (start - windowStart).toFloat() / DAY_MS
            val sweep = maxOf(1.5f, 360f * (end - start).toFloat() / DAY_MS)
            canvas.drawArc(rect, startAngle, sweep, false, paint)
        }
        for (interval in recorded) arc(interval, recordedPaint)
        live?.let { arc(it, livePaint) }
        timePaint.textSize = size * 0.17f
        labelPaint.textSize = size * 0.075f
        val nowText = SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date(nowMillis))
        canvas.drawText(nowText, cx, cy + size * 0.03f, timePaint)
        canvas.drawText("24h", cx, cy + size * 0.15f, labelPaint)
    }

    companion object {
        private const val DAY_MS = 24L * 60 * 60 * 1000
    }
}
