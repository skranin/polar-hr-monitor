package dev.hrmonitor.ui

import androidx.compose.foundation.Canvas
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import dev.hrmonitor.HrPoint
import dev.hrmonitor.Series
import dev.hrmonitor.formatDuration
import java.util.Locale
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.log10
import kotlin.math.pow
import kotlin.math.roundToInt

fun List<HrPoint>.toSeries() = Series(
    FloatArray(size) { this[it].tSec },
    FloatArray(size) { this[it].bpm.toFloat() },
)

/**
 * Line chart over time. With [showAxes] it draws value gridlines and elapsed-time
 * labels; without, it is a bare sparkline. Gaps in x longer than [gapX]
 * (sensor dropouts, unmeasurable windows) are left open.
 */
@Composable
fun LineChart(
    series: Series,
    modifier: Modifier = Modifier,
    showAxes: Boolean = true,
    gapX: Float = Float.MAX_VALUE,
    xMin: Float? = null,
    xMax: Float? = null,
    minYSpan: Float = 0f,
    color: Color = MaterialTheme.colorScheme.primary,
    lineWidth: Dp = if (showAxes) 2.dp else 1.5.dp,
    emptyText: String = "Waiting for data…",
    /** Label for an x value (seconds since start). Default: elapsed time. */
    xLabel: (Float) -> String = { formatDuration(floor(it).toLong()) },
    /** Coloured horizontal bands (heart rate zones); their edges become the y labels. */
    zones: List<ChartBand>? = null,
    /** Marks this x with a vertical line and a dot on the curve. */
    cursorX: Float? = null,
) {
    val measurer = rememberTextMeasurer()
    val labelStyle = MaterialTheme.typography.labelSmall.copy(color = MaterialTheme.colorScheme.onSurfaceVariant)
    val gridColor = MaterialTheme.colorScheme.outlineVariant

    Canvas(modifier) {
        if (series.size < 2) {
            if (showAxes) {
                val l = measurer.measure(emptyText, labelStyle)
                drawText(l, topLeft = Offset((size.width - l.size.width) / 2f, (size.height - l.size.height) / 2f))
            }
            return@Canvas
        }
        val xs = series.xs
        val ys = series.ys

        var yMin = Float.MAX_VALUE
        var yMax = -Float.MAX_VALUE
        for (v in ys) {
            if (v < yMin) yMin = v
            if (v > yMax) yMax = v
        }
        if (yMax - yMin < minYSpan) {
            val c = (yMax + yMin) / 2
            yMin = c - minYSpan / 2
            yMax = c + minYSpan / 2
        }
        val step = niceStep((yMax - yMin) / 4)
        var lo = (floor(yMin / step) * step).toFloat()
        var hi = (ceil(yMax / step) * step).toFloat()
        if (hi <= lo) hi = lo + step.toFloat()
        val ticks: List<Float>
        if (zones != null && zones.isNotEmpty()) {
            // Show all zones, plus any data outside them.
            lo = minOf(zones.first().from, yMin) - 5f
            hi = maxOf(zones.last().to, yMax)
            ticks = (zones.map { it.from } + zones.last().to).filter { it in lo..hi }
        } else {
            ticks = generateSequence(lo.toDouble()) { it + step }
                .takeWhile { it <= hi + step / 2 }.map { it.toFloat() }.toList()
        }

        val x0 = xMin ?: xs.first()
        val x1 = (xMax ?: xs.last()).let { if (it - x0 < 1e-3f) x0 + 1f else it }

        fun yLabel(v: Float) = if (zones != null) v.roundToInt().toString() else formatTick(v.toDouble(), step)
        val left = if (showAxes) ticks.maxOf { measurer.measure(yLabel(it), labelStyle).size.width } + 8.dp.toPx() else 0f
        val bottom = if (showAxes) 22.dp.toPx() else 0f
        val top = if (showAxes) 10.dp.toPx() else 2.dp.toPx()
        val w = size.width - left
        val h = size.height - top - bottom

        fun x(t: Float) = left + (t - x0) / (x1 - x0) * w
        fun y(v: Float) = top + h - (v - lo) / (hi - lo) * h

        zones?.forEach { z ->
            val yTop = y(minOf(z.to, hi))
            val yBottom = y(maxOf(z.from, lo))
            if (yBottom > yTop) drawRect(z.color, Offset(left, yTop), Size(w, yBottom - yTop))
        }

        if (showAxes) {
            for (v in ticks) {
                val yy = y(v)
                drawLine(gridColor, Offset(left, yy), Offset(size.width, yy), 1.dp.toPx())
                val l = measurer.measure(yLabel(v), labelStyle)
                drawText(l, topLeft = Offset(left - l.size.width - 6.dp.toPx(), yy - l.size.height / 2f))
            }
            // As many time labels as fit without overlapping (2–5).
            val labelW = measurer.measure(xLabel(x1), labelStyle).size.width + 16.dp.toPx()
            val n = (w / labelW).toInt().coerceIn(2, 5)
            for (k in 0 until n) {
                val t = x0 + (x1 - x0) * k / (n - 1)
                val l = measurer.measure(xLabel(t), labelStyle)
                val xx = (x(t) - l.size.width / 2f).coerceIn(left, size.width - l.size.width)
                drawText(l, topLeft = Offset(xx, size.height - l.size.height))
            }
        }

        val path = Path()
        if (xs.size <= 3 * w) {
            var prev = Float.NaN
            for (i in xs.indices) {
                val px = x(xs[i])
                val py = y(ys[i])
                if (prev.isNaN() || xs[i] - prev > gapX) path.moveTo(px, py) else path.lineTo(px, py)
                prev = xs[i]
            }
        } else {
            // Many more points than pixels (e.g. days of heart rate): draw each pixel
            // column as a min–max stroke, so peaks stay visible and drawing stays fast.
            var col = Int.MIN_VALUE
            var lo = 0f
            var hi = 0f
            var newSegment = true
            var prev = Float.NaN
            fun flush() {
                if (col == Int.MIN_VALUE) return
                val px = left + col + 0.5f
                if (newSegment) path.moveTo(px, y(lo)) else path.lineTo(px, y(lo))
                path.lineTo(px, y(hi))
                newSegment = false
            }
            for (i in xs.indices) {
                val c = (x(xs[i]) - left).toInt()
                val gap = !prev.isNaN() && xs[i] - prev > gapX
                prev = xs[i]
                if (c != col || gap) {
                    flush()
                    if (gap) newSegment = true
                    col = c
                    lo = ys[i]
                    hi = ys[i]
                } else {
                    if (ys[i] < lo) lo = ys[i]
                    if (ys[i] > hi) hi = ys[i]
                }
            }
            flush()
        }
        clipRect(left = left, top = 0f, right = size.width, bottom = size.height - bottom) {
            drawPath(
                path,
                color,
                style = Stroke(width = lineWidth.toPx(), join = StrokeJoin.Round, cap = StrokeCap.Round),
            )
        }

        if (cursorX != null) {
            val cx = x(cursorX)
            drawLine(color.copy(alpha = 0.5f), Offset(cx, top), Offset(cx, top + h), 1.dp.toPx())
            valueAt(series, cursorX)?.let { v -> drawCircle(color, 5.dp.toPx(), Offset(cx, y(v))) }
        }
    }
}

/** A horizontal band from [from] to [to] in y units. */
class ChartBand(val from: Float, val to: Float, val color: Color)

/** Value of the sample nearest to x (binary search; xs are sorted). */
fun valueAt(s: Series, x: Float): Float? {
    if (s.size == 0) return null
    var lo = 0
    var hi = s.size - 1
    while (lo < hi) {
        val mid = (lo + hi) ushr 1
        if (s.xs[mid] < x) lo = mid + 1 else hi = mid
    }
    val i = if (lo > 0 && x - s.xs[lo - 1] < s.xs[lo] - x) lo - 1 else lo
    return s.ys[i]
}

private fun niceStep(raw: Float): Double {
    if (raw <= 0f) return 1.0
    val mag = 10.0.pow(floor(log10(raw.toDouble())))
    val n = raw / mag
    return mag * when {
        n <= 1 -> 1.0
        n <= 2 -> 2.0
        n <= 5 -> 5.0
        else -> 10.0
    }
}

private fun formatTick(v: Double, step: Double) =
    if (step >= 1) v.roundToInt().toString() else String.format(Locale.US, "%.1f", v)
