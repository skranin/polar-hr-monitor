package dev.hrmonitor.ui

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.material.icons.filled.Share
import dev.hrmonitor.Exporter
import dev.hrmonitor.RecordInfo
import dev.hrmonitor.RecordStore
import dev.hrmonitor.Series
import dev.hrmonitor.formatClock
import dev.hrmonitor.formatDuration
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.time.Instant
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit
import java.util.Locale
import kotlin.math.roundToInt

private suspend fun loadHrSeries(rec: RecordInfo): Series = withContext(Dispatchers.IO) {
    RecordStore.loadHr(rec.hrFile).points.toSeries()
}

private val dayFormat = DateTimeFormatter.ofPattern("d MMMM yyyy", Locale.getDefault())

/** Analysis of one saved record. Swipe left/right to move between records. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun RecordScreen(records: List<RecordInfo>, initialIndex: Int, onBack: () -> Unit) {
    val context = LocalContext.current
    val pager = rememberPagerState(initialPage = initialIndex) { records.size }
    val current = records.getOrNull(pager.currentPage)
    var confirmDelete by remember { mutableStateOf(false) }
    // Folder path of the record being exported while the file picker is open.
    var pendingExport by rememberSaveable { mutableStateOf<String?>(null) }
    fun pending() = records.firstOrNull { it.dir.path == pendingExport }.also { pendingExport = null }

    val zipLauncher = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/zip")) { uri ->
        val rec = pending()
        if (uri != null && rec != null) {
            Exporter.exportZip(context, listOf(rec), uri)
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                // No title: the record itself shows its date and times.
                title = {},
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back")
                    }
                },
                actions = {
                    current?.let { key(it.dir) { ActivityButton(it) } }
                    // Export: always the whole record (heart rate, HRV, breathing, ECG, motion) as one ZIP.
                    IconButton(onClick = {
                        val rec = current ?: return@IconButton
                        pendingExport = rec.dir.path
                        zipLauncher.launch("record_${rec.id}.zip")
                    }) {
                        Icon(Icons.Filled.Share, contentDescription = "Export")
                    }
                    IconButton(onClick = { confirmDelete = true }) {
                        Icon(Icons.Default.Delete, contentDescription = "Delete")
                    }
                },
            )
        },
    ) { padding ->
        HorizontalPager(
            state = pager,
            modifier = Modifier.fillMaxSize().padding(padding),
            key = { records[it].dir.path },
        ) { page ->
            RecordDetail(records[page], page, records.size)
        }
    }

    if (confirmDelete && current != null) {
        AlertDialog(
            onDismissRequest = { confirmDelete = false },
            title = { Text("Delete record?") },
            text = { Text(current.name) },
            confirmButton = {
                TextButton(onClick = {
                    confirmDelete = false
                    RecordStore.delete(current)
                    onBack()
                }) { Text("Delete") }
            },
            dismissButton = {
                TextButton(onClick = { confirmDelete = false }) { Text("Cancel") }
            },
        )
    }
}

@Composable
private fun RecordDetail(rec: RecordInfo, page: Int, total: Int) {
    val hr by produceState<Series?>(null, rec.dir) { value = loadHrSeries(rec) }
    val s = rec.summary
    val clockLabel: (Float) -> String = { t -> formatClock(rec.startMs + (t * 1000).toLong(), rec.zone, s.durationSec < 600) }

    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        val sectionModifier = Modifier.widthIn(max = 900.dp).fillMaxWidth()

        // ---- When ----
        Column(sectionModifier) {
            val startDay = Instant.ofEpochMilli(rec.startMs).atZone(rec.zone).toLocalDate()
            val mins = s.durationSec / 60
            Text(
                "${dayFormat.format(startDay)}  ·  ${mins / 60}:${"%02d".format(mins % 60)} h",
                maxLines = 1,
                style = MaterialTheme.typography.titleMedium,
            )
        }

        // ---- Heart rate ----
        Section("Heart rate", sectionModifier) {
            StatRow(
                "Time" to formatDuration(s.durationSec),
                "Average" to "${s.avg}",
                "Min" to "${s.min}",
                "Max" to "${s.max}",
            )
            HeartRateChart(rec, hr)
        }

        // ---- HRV ----
        Section("Heart rate variability", sectionModifier) {
            val h = s.hrv
            if (h == null) {
                Caption("Not enough clean beats.")
            } else {
                ValueRow("RMSSD", "${h.rmssdMs} ms")
                ValueRow("SDNN", "${h.sdnnMs} ms")
                ValueRow("pNN50", "${h.pnn50Pct}%")
                ValueRow("Mean RR", "${h.meanRrMs} ms")
            }
        }

        // ---- Breathing ----
        Section("Breathing rate", sectionModifier) {
            val b = s.breathing
            when {
                b == null -> Caption("Not recorded.")
                b.avgPerMin == null -> Caption("Not measurable.")
                else -> {
                    ValueRow("Average", "${b.avgPerMin.roundToInt()} /min")
                    ValueRow("Min", "${b.rate.ys.min().roundToInt()} /min")
                    ValueRow("Max", "${b.rate.ys.max().roundToInt()} /min")
                    ValueRow("Measurable", "${(b.measurable * 100).roundToInt()}%")
                }
            }
        }

        if (total > 1) {
            Text(
                "Record ${page + 1} of $total · swipe for others",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center,
            )
        }
    }
}

@Composable
private fun Section(title: String, modifier: Modifier, content: @Composable () -> Unit) {
    ElevatedCard(modifier) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(title, style = MaterialTheme.typography.titleMedium)
            content()
        }
    }
}

@Composable
private fun StatRow(vararg stats: Pair<String, String>) {
    Row(Modifier.fillMaxWidth()) {
        for ((label, value) in stats) {
            Column(Modifier.weight(1f), horizontalAlignment = Alignment.CenterHorizontally) {
                Text(value, style = MaterialTheme.typography.titleMedium, maxLines = 1, textAlign = TextAlign.Center)
                Text(
                    label,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    textAlign = TextAlign.Center,
                )
            }
        }
    }
}

/** One line: name on the left, value on the right. */
@Composable
private fun ValueRow(name: String, value: String) {
    Row(Modifier.fillMaxWidth()) {
        Text(name, style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.weight(1f))
        Text(value, style = MaterialTheme.typography.titleMedium)
    }
}

@Composable
private fun Caption(text: String) {
    Text(text, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
}
