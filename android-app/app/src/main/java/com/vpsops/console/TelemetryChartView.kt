package com.vpsops.console

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.view.MotionEvent
import android.view.View
import android.view.animation.DecelerateInterpolator
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.floor
import kotlin.math.log10
import kotlin.math.pow
import kotlin.math.roundToInt

data class ChartSeries(
    val label: String,
    val color: Int,
    val accessor: (MetricPoint) -> Float,
)

/**
 * Native Canvas time-series chart adhering to dataviz specs:
 * 2dp lines, 10% area wash, 4dp end-dot + 2dp surface ring, solid hairline gridlines,
 * single Y-axis, and interactive touch crosshair + tooltip readout.
 */
class TelemetryChartView(context: Context) : View(context) {
    private val dp = resources.displayMetrics.density
    private val sp = resources.displayMetrics.scaledDensity

    private var data: List<MetricPoint> = emptyList()
    private var series: List<ChartSeries> = emptyList()
    private var fixedYMax: Float? = 100f
    private var unitSuffix: String = "%"
    private var formatVal: (Float) -> String = { "${it.roundToInt()}" }
    private var touchIdx: Int? = null

    private val surfaceColor = 0xFF191919.toInt()
    private val gridColor = 0xFF303030.toInt()
    private val axisColor = 0xFF474747.toInt()
    private val textPrimary = 0xFFEFEFEF.toInt()
    private val textSecondary = 0xFF9C9C9C.toInt()
    private val borderColor = 0x33FFFFFF

    private val gridPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        strokeWidth = 1f * dp
        style = Paint.Style.STROKE
    }
    private val tickPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = textSecondary
        textSize = 10f * sp
        fontFeatureSettings = "tnum"
    }
    private val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 2f * dp
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val areaPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val dotFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val dotRingPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = surfaceColor
        strokeWidth = 2f * dp
    }
    private val tipBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = surfaceColor
    }
    private val tipBorderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1f * dp
        color = borderColor
    }
    private val tipTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = textPrimary
        textSize = 11f * sp
        fontFeatureSettings = "tnum"
    }

    private val linePath = Path()
    private val areaPath = Path()
    private val tipRect = RectF()
    private val timeFmt = SimpleDateFormat("HH:mm:ss", Locale.US)

    private var cachedYMax = 10f
    private var cachedTimeLabels: Array<String> = emptyArray()
    private var cachedYTickLabels: Array<String> = emptyArray()
    private var animProgress = 1f
    private var enterAnimator: ValueAnimator? = null

    fun setChartData(
        points: List<MetricPoint>,
        seriesDefs: List<ChartSeries>,
        yMaxFixed: Float? = 100f,
        unit: String = "%",
        formatter: (Float) -> String = { "${it.roundToInt()}" },
    ) {
        val wasEmpty = data.size <= 1 && points.size > 1
        data = points
        series = seriesDefs
        fixedYMax = yMaxFixed
        unitSuffix = unit
        formatVal = formatter

        var maxRaw = 0f
        for (pt in points) {
            for (s in seriesDefs) {
                val v = s.accessor(pt)
                if (v > maxRaw) maxRaw = v
            }
        }
        cachedYMax = niceMax(maxRaw * 1.15f)
        cachedYTickLabels = Array(5) { i -> formatVal(cachedYMax * (i / 4f)) }
        cachedTimeLabels = Array(points.size) { i -> timeFmt.format(Date((points[i].tsSec * 1000).toLong())) }

        if (wasEmpty) {
            enterAnimator?.cancel()
            enterAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
                duration = 480L
                interpolator = DecelerateInterpolator()
                addUpdateListener {
                    animProgress = it.animatedValue as Float
                    invalidate()
                }
                start()
            }
        } else {
            invalidate()
        }
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val w = MeasureSpec.getSize(widthMeasureSpec)
        val h = (170f * dp).toInt()
        setMeasuredDimension(w, resolveSize(h, heightMeasureSpec))
    }

    private fun niceMax(raw: Float): Float {
        fixedYMax?.let { return it }
        if (raw <= 0f) return 10f
        val exp = 10.0.pow(floor(log10(raw.toDouble()))).toFloat()
        val frac = raw / exp
        val nice = when {
            frac <= 1f -> 1f
            frac <= 2f -> 2f
            frac <= 5f -> 5f
            else -> 10f
        }
        return nice * exp
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        val padL = 38f * dp
        val padR = 12f * dp
        val padT = 10f * dp
        val padB = 22f * dp
        val plotW = (w - padL - padR).coerceAtLeast(10f)
        val plotH = (h - padT - padB).coerceAtLeast(10f)

        if (data.isEmpty() || series.isEmpty()) {
            tickPaint.textAlign = Paint.Align.CENTER
            canvas.drawText("Waiting for telemetry samples…", w / 2f, h / 2f, tickPaint)
            return
        }

        val yMax = cachedYMax

        // Gridlines + Y ticks
        tickPaint.textAlign = Paint.Align.RIGHT
        val ticks = 4
        for (i in 0..ticks) {
            val ratio = i.toFloat() / ticks
            val y = padT + plotH - ratio * plotH
            gridPaint.color = if (i == 0) axisColor else gridColor
            canvas.drawLine(padL, y, w - padR, y, gridPaint)
            val tickLbl = cachedYTickLabels.getOrNull(i) ?: formatVal(yMax * ratio)
            canvas.drawText(tickLbl, padL - 6f * dp, y + 3.5f * dp, tickPaint)
        }

        val n = data.size
        fun xAt(idx: Int): Float = if (n == 1) padL + plotW else padL + (idx.toFloat() / (n - 1)) * plotW
        fun yAt(v: Float): Float = padT + plotH - (v.coerceIn(0f, yMax) / yMax) * plotH

        // X time labels (zero-allocation cached strings)
        if (cachedTimeLabels.isNotEmpty()) {
            tickPaint.textAlign = Paint.Align.LEFT
            canvas.drawText(cachedTimeLabels.first(), padL, h - 5f * dp, tickPaint)
            if (n > 1) {
                tickPaint.textAlign = Paint.Align.RIGHT
                canvas.drawText(cachedTimeLabels.last(), w - padR, h - 5f * dp, tickPaint)
            }
        }

        canvas.save()
        if (animProgress < 1f) {
            canvas.clipRect(padL, 0f, padL + plotW * animProgress + 8f * dp, h)
        }

        // Primary area wash (~10% opacity)
        if (n > 1) {
            val primary = series[0]
            areaPath.reset()
            areaPath.moveTo(xAt(0), yAt(primary.accessor(data[0])))
            for (i in 1 until n) {
                areaPath.lineTo(xAt(i), yAt(primary.accessor(data[i])))
            }
            areaPath.lineTo(xAt(n - 1), padT + plotH)
            areaPath.lineTo(xAt(0), padT + plotH)
            areaPath.close()
            areaPaint.color = (primary.color and 0x00FFFFFF) or 0x1A000000
            canvas.drawPath(areaPath, areaPaint)
        }

        // Series lines + 8dp end-dot with 2dp surface ring
        val dotR = 4f * dp
        for (s in series) {
            if (n > 1) {
                linePath.reset()
                linePath.moveTo(xAt(0), yAt(s.accessor(data[0])))
                for (i in 1 until n) {
                    linePath.lineTo(xAt(i), yAt(s.accessor(data[i])))
                }
                linePaint.color = s.color
                canvas.drawPath(linePath, linePaint)
            }
            val cx = xAt(n - 1)
            val cy = yAt(s.accessor(data.last()))
            dotFillPaint.color = s.color
            canvas.drawCircle(cx, cy, dotR, dotFillPaint)
            canvas.drawCircle(cx, cy, dotR, dotRingPaint)
        }
        canvas.restore()

        // Touch crosshair + floating tooltip
        val idx = touchIdx?.coerceIn(0, n - 1) ?: return
        val x = xAt(idx)
        val pt = data[idx]
        gridPaint.color = axisColor
        canvas.drawLine(x, padT, x, padT + plotH, gridPaint)

        for (s in series) {
            val cy = yAt(s.accessor(pt))
            dotFillPaint.color = s.color
            canvas.drawCircle(x, cy, dotR, dotFillPaint)
            canvas.drawCircle(x, cy, dotR, dotRingPaint)
        }

        // Tooltip box
        val rowH = 15f * dp
        val tipW = 118f * dp
        val tipH = (series.size + 1) * rowH + 10f * dp
        val tipX = if (x + 10f * dp + tipW > w) (x - tipW - 10f * dp).coerceAtLeast(4f * dp) else x + 10f * dp
        val tipY = padT + 4f * dp
        tipRect.set(tipX, tipY, tipX + tipW, tipY + tipH)
        canvas.drawRoundRect(tipRect, 5f * dp, 5f * dp, tipBgPaint)
        canvas.drawRoundRect(tipRect, 5f * dp, 5f * dp, tipBorderPaint)

        tickPaint.textAlign = Paint.Align.LEFT
        canvas.drawText(cachedTimeLabels.getOrNull(idx) ?: "", tipX + 8f * dp, tipY + 14f * dp, tickPaint)
        series.forEachIndexed { si, s ->
            val ry = tipY + 14f * dp + (si + 1) * rowH
            linePaint.color = s.color
            canvas.drawLine(tipX + 8f * dp, ry - 4f * dp, tipX + 18f * dp, ry - 4f * dp, linePaint)
            tipTextPaint.textAlign = Paint.Align.LEFT
            tipTextPaint.color = textSecondary
            canvas.drawText(s.label, tipX + 23f * dp, ry, tipTextPaint)
            tipTextPaint.textAlign = Paint.Align.RIGHT
            tipTextPaint.color = textPrimary
            canvas.drawText("${formatVal(s.accessor(pt))}$unitSuffix", tipX + tipW - 8f * dp, ry, tipTextPaint)
        }
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (data.isEmpty()) return super.onTouchEvent(event)
        val padL = 38f * dp
        val padR = 12f * dp
        val plotW = (width - padL - padR).coerceAtLeast(10f)
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_MOVE -> {
                parent?.requestDisallowInterceptTouchEvent(true)
                val ratio = ((event.x - padL) / plotW).coerceIn(0f, 1f)
                touchIdx = ((data.size - 1) * ratio).roundToInt()
                invalidate()
                return true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                parent?.requestDisallowInterceptTouchEvent(false)
                touchIdx = null
                invalidate()
                return true
            }
        }
        return super.onTouchEvent(event)
    }
}
