package dev.hrmonitor.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.hrmonitor.HrZones
import dev.hrmonitor.RecordInfo
import dev.hrmonitor.Series
import dev.hrmonitor.Settings
import dev.hrmonitor.formatClock
import dev.hrmonitor.formatDuration
import java.util.Locale
import kotlin.math.roundToInt

/** Heart rate red, as in sports apps. */
val HeartRed = Color(0xFFD50032)

/** Zone colours: grey, blue, green, yellow, red. */
private val zoneColors = listOf(
    Color(0xFF9E9E9E), Color(0xFF29B6F6), Color(0xFF66BB6A), Color(0xFFFFCA28), Color(0xFFEF5350),
)

/** The full colour of zone [z] (0..4). */
fun zoneColor(z: Int) = zoneColors[z]

/** The faint colour of zone [z] (0..4), as on the chart. */
fun zoneBandColor(z: Int) = zoneColors[z].copy(alpha = 0.18f)

fun zoneBands(maxHr: Int): List<ChartBand> {
    val e = HrZones.edges(maxHr)
    return (0 until 5).map { ChartBand(e[it].toFloat(), e[it + 1].toFloat(), zoneBandColor(it)) }
}

/** Elapsed time as h:mm:ss with hours always shown, e.g. 00:20:00. */
fun formatHms(sec: Float): String {
    val t = sec.toLong().coerceAtLeast(0)
    return String.format(Locale.US, "%02d:%02d:%02d", t / 3600, (t % 3600) / 60, t % 60)
}

/**
 * A recording's heart rate: red header with the value at the selected moment,
 * the curve over coloured zone bands, and a scrubber. Drag or tap the chart, or
 * move the slider, to pick a moment.
 */
@Composable
fun HeartRateChart(rec: RecordInfo, hr: Series?) {
    val maxHr by Settings.maxHr.collectAsState()
    val data = hr ?: Series.Empty
    val tMin = if (data.size > 0) data.xs.first() else 0f
    val tMax = if (data.size > 0) data.xs.last() else 1f
    var cursor by remember(rec.dir) { mutableFloatStateOf(Float.NaN) }
    val at = if (cursor.isNaN()) tMin else cursor
    val value = valueAt(data, at)
    var editMax by remember { mutableStateOf(false) }

    Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp))) {
        // ---- Header ----
        Column(
            Modifier.fillMaxWidth().background(HeartRed).padding(vertical = 8.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Row(verticalAlignment = Alignment.Bottom) {
                Text(value?.roundToInt()?.toString() ?: "--", color = Color.White, fontSize = 44.sp, fontWeight = FontWeight.Bold)
                Text("bpm", color = Color.White, fontSize = 24.sp, modifier = Modifier.padding(bottom = 6.dp, start = 2.dp))
            }
            Text("Heart rate", color = Color.White, style = MaterialTheme.typography.titleMedium)
            Text(
                "${formatHms(at)}  ·  ${formatClock(rec.startMs + (at * 1000).toLong(), rec.zone, true)}",
                color = Color.White.copy(alpha = 0.85f),
                style = MaterialTheme.typography.bodySmall,
            )
        }

        // ---- Chart ----
        Row(
            Modifier.fillMaxWidth().padding(top = 8.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text("[bpm]", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            TextButton(onClick = { editMax = true }) { Text("Max HR $maxHr", style = MaterialTheme.typography.labelMedium) }
        }
        var widthPx by remember { mutableFloatStateOf(1f) }
        val leftPx = with(androidx.compose.ui.platform.LocalDensity.current) { 40.dp.toPx() }
        fun xToT(px: Float) = (tMin + (px - leftPx) / (widthPx - leftPx) * (tMax - tMin)).coerceIn(tMin, tMax)
        LineChart(
            data,
            Modifier
                .fillMaxWidth()
                .height(300.dp)
                .pointerInput(rec.dir, tMin, tMax) {
                    widthPx = size.width.toFloat()
                    detectTapGestures { cursor = xToT(it.x) }
                }
                .pointerInput(rec.dir, tMin, tMax) {
                    widthPx = size.width.toFloat()
                    detectHorizontalDragGestures { change, _ ->
                        change.consume()
                        cursor = xToT(change.position.x)
                    }
                },
            gapX = 5f,
            color = HeartRed,
            emptyText = "Loading…",
            xLabel = { formatHms(it) },
            zones = zoneBands(maxHr),
            cursorX = if (data.size > 1) at else null,
        )
        if (tMax > tMin) {
            @Suppress("DEPRECATION")
            Slider(value = at, onValueChange = { cursor = it }, valueRange = tMin..tMax)
        }

        // ---- Time in zones ----
        if (data.size > 1) {
            val peak = remember(data) {
                HrZones.sustainedMax(List(data.size) { dev.hrmonitor.HrPoint(data.xs[it], data.ys[it].roundToInt()) })
            }
            if (peak > maxHr) {
                Row(Modifier.fillMaxWidth().padding(top = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        "This recording reached $peak bpm, above your max HR of $maxHr. " +
                            "Your real max is at least $peak.",
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.weight(1f),
                    )
                    TextButton(onClick = { Settings.setMaxHr(peak) }) { Text("Set $peak") }
                }
            }
            TimeInZones(data, maxHr)
        }
    }

    if (editMax) MaxHrDialog(maxHr, onDismiss = { editMax = false }) {
        Settings.setMaxHr(it)
        editMax = false
    }
}

@Composable
private fun TimeInZones(hr: Series, maxHr: Int) {
    val times = remember(hr, maxHr) { HrZones.timeInZones(hr, maxHr) }
    val total = remember(hr) { recordedSeconds(hr) }
    val below = (total - times.sum()).coerceAtLeast(0f)
    val edges = HrZones.edges(maxHr)
    val denom = total.coerceAtLeast(1f)
    Column(Modifier.fillMaxWidth().padding(top = 8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text("Time in heart rate zones", style = MaterialTheme.typography.labelLarge)
        for (z in 4 downTo 0) {
            // The top zone also holds anything above max HR.
            val label = if (z == 4) "${edges[z]}+" else "${edges[z]}–${edges[z + 1]}"
            ZoneRow(label, times[z], denom, zoneColors[z], zoneBandColor(z))
        }
        ZoneRow("Below ${edges[0]}", below, denom, MaterialTheme.colorScheme.outline, Color.Transparent)
    }
}

@Composable
private fun ZoneRow(label: String, seconds: Float, total: Float, color: Color, background: Color) {
    Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(6.dp)).background(background).padding(horizontal = 8.dp, vertical = 6.dp)) {
        Row(Modifier.fillMaxWidth()) {
            Text(label, style = MaterialTheme.typography.labelMedium, maxLines = 1, modifier = Modifier.weight(1f))
            Text(
                "${formatDuration(seconds.toLong())} · ${(seconds / total * 100).roundToInt()}%",
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
            )
        }
        Box(Modifier.fillMaxWidth().height(10.dp).clip(RoundedCornerShape(4.dp)).background(MaterialTheme.colorScheme.surfaceVariant)) {
            Box(Modifier.fillMaxWidth((seconds / total).coerceIn(0f, 1f)).height(10.dp).background(color))
        }
    }
}

/** Seconds covered by readings, not counting dropouts longer than 5 s. */
private fun recordedSeconds(hr: Series): Float {
    var sum = 0f
    for (i in 1 until hr.size) {
        val dt = hr.xs[i] - hr.xs[i - 1]
        if (dt > 0f && dt <= 5f) sum += dt
    }
    return sum
}

@Composable
private fun MaxHrDialog(current: Int, onDismiss: () -> Unit, onSave: (Int) -> Unit) {
    var text by remember { mutableStateOf(current.toString()) }
    val value = text.toIntOrNull()
    val valid = value != null && value in 100..230
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Maximum heart rate") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    "Zones are 50/60/70/80/90% of this. Use your measured max if you know it " +
                        "(a rough estimate is 220 − age). It also goes up by itself when a " +
                        "recording goes higher for at least 5 seconds.",
                    style = MaterialTheme.typography.bodyMedium,
                )
                OutlinedTextField(
                    value = text,
                    onValueChange = { text = it.filter(Char::isDigit).take(3) },
                    label = { Text("bpm") },
                    singleLine = true,
                    isError = !valid,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                )
            }
        },
        confirmButton = { TextButton(enabled = valid, onClick = { onSave(value!!) }) { Text("Save") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}
