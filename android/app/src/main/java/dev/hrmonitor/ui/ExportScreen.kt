package dev.hrmonitor.ui

import androidx.compose.material3.SelectableDates
import androidx.compose.material.icons.filled.Close
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.Dialog
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.Button
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.RadioButton
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.ui.semantics.Role
import androidx.compose.material3.OutlinedCard
import androidx.compose.foundation.layout.Box
import androidx.compose.material.icons.filled.ArrowDropDown
import androidx.compose.material3.DateRangePicker
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.rememberDateRangePickerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import dev.hrmonitor.Exporter
import dev.hrmonitor.RecordInfo
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import java.util.Locale
import java.time.format.DateTimeFormatter

private enum class RangePreset(val label: String) {
    All("All"), Week("Last 7 days"), Month("Last 30 days"), Year("This year"), LastYear("Last year"), Custom("Custom…")
}

/** Export records in a date range to one ZIP file. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ExportScreen(records: List<RecordInfo>, onBack: () -> Unit) {
    val context = LocalContext.current
    val today = LocalDate.now()
    var preset by rememberSaveable { mutableStateOf(RangePreset.All) }
    // Custom range, as ISO dates (rememberSaveable-friendly).
    var customFrom by rememberSaveable { mutableStateOf<String?>(null) }
    var customTo by rememberSaveable { mutableStateOf<String?>(null) }
    var menuOpen by remember { mutableStateOf(false) }
    // Keep the records on the phone unless asked otherwise (not remembered: always starts at keep).
    var deleteAfter by rememberSaveable { mutableStateOf(false) }
    var showPicker by remember { mutableStateOf(false) }
    val exportState by Exporter.state.collectAsState()

    val firstDay = records.minOfOrNull { it.startDate } ?: today
    val (from, to) = when (preset) {
        RangePreset.All -> firstDay to today
        RangePreset.Week -> today.minusDays(6) to today
        RangePreset.Month -> today.minusDays(29) to today
        RangePreset.Year -> today.withDayOfYear(1) to today
        RangePreset.LastYear -> today.minusYears(1).withDayOfYear(1) to today.withDayOfYear(1).minusDays(1)
        RangePreset.Custom -> (customFrom?.let(LocalDate::parse) ?: firstDay) to (customTo?.let(LocalDate::parse) ?: today)
    }
    val selected = remember(records, from, to) { records.filter { it.startDate in from..to } }

    // Size of all data files, before compression.
    val rawBytes by produceState(0L, selected) {
        value = withContext(Dispatchers.IO) {
            selected.sumOf { r ->
                r.hrFile.length() + r.breathingFile.length() +
                    (if (r.hasEcg) r.ecgFile.length() else 0) + (if (r.hasAcc) r.accFile.length() else 0)
            }
        }
    }

    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/zip")) { uri ->
        if (uri != null) Exporter.exportZip(context, selected, uri, deleteAfter)
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Export") },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back")
                    }
                },
            )
        },
    ) { padding ->
        Column(
            Modifier.fillMaxSize().padding(padding).verticalScroll(rememberScrollState()).padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            val cardModifier = Modifier.widthIn(max = 720.dp).fillMaxWidth()

            ElevatedCard(cardModifier) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    // Range picker: a field-like button that opens a menu.
                    Box {
                        OutlinedCard(onClick = { menuOpen = true }, modifier = Modifier.fillMaxWidth()) {
                            Row(Modifier.padding(horizontal = 16.dp, vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                                Column(Modifier.weight(1f)) {
                                    Text("Date range", style = MaterialTheme.typography.labelMedium,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                                    Text(preset.label, style = MaterialTheme.typography.titleMedium)
                                }
                                Icon(Icons.Filled.ArrowDropDown, contentDescription = null)
                            }
                        }
                        DropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
                            for (p in RangePreset.entries) {
                                DropdownMenuItem(
                                    text = { Text(p.label) },
                                    onClick = {
                                        menuOpen = false
                                        if (p == RangePreset.Custom) showPicker = true else preset = p
                                    },
                                )
                            }
                        }
                    }
                    InfoRow("From", dateFormat.format(from))
                    InfoRow("To", dateFormat.format(to))
                    InfoRow("Records", "${selected.size}")
                    InfoRow("Hours", String.format(Locale.US, "%.1f", selected.sumOf { it.summary.durationSec } / 3600.0))
                    InfoRow("Size", "≈ ${formatBytes(rawBytes / 3)}")
                    if (preset == RangePreset.Custom) {
                        TextButton(onClick = { showPicker = true }) { Text("Change dates") }
                    }
                }
            }

            ElevatedCard(cardModifier) {
                Column(Modifier.padding(vertical = 8.dp).selectableGroup()) {
                    Text(
                        "After export",
                        style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
                    )
                    ChoiceRow("Keep records on the phone", !deleteAfter) { deleteAfter = false }
                    ChoiceRow("Delete them from the phone", deleteAfter) { deleteAfter = true }
                    if (deleteAfter) {
                        Text(
                            "Deleted only if the export finishes successfully. Make sure the file is " +
                                "saved somewhere safe (e.g. a cloud folder or your computer).",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error,
                            modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
                        )
                    }
                }
            }

            when (val st = exportState) {
                is Exporter.State.Running -> ElevatedCard(cardModifier) {
                    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text("Exporting… ${st.done} / ${st.total}", style = MaterialTheme.typography.titleMedium)
                        LinearProgressIndicator(
                            progress = { if (st.total == 0) 0f else st.done.toFloat() / st.total },
                            modifier = Modifier.fillMaxWidth(),
                        )
                        Text(st.step, style = MaterialTheme.typography.bodySmall)
                        Text(
                            "You can leave the app; the export continues in the background.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        OutlinedButton(onClick = { Exporter.cancel() }) { Text("Cancel") }
                    }
                }
                is Exporter.State.Finished -> ElevatedCard(cardModifier) {
                    Row(Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            st.message,
                            Modifier.weight(1f),
                            color = if (st.ok) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error,
                        )
                        TextButton(onClick = { Exporter.dismiss() }) { Text("OK") }
                    }
                }
                Exporter.State.Idle -> {}
            }

            Button(
                onClick = {
                    Exporter.dismiss()
                    val name = if (preset == RangePreset.All) "hr-export_all_$today.zip"
                    else "hr-export_${from}_to_$to.zip"
                    launcher.launch(name)
                },
                enabled = selected.isNotEmpty() && exportState !is Exporter.State.Running,
                modifier = cardModifier.height(56.dp),
            ) { Text(
                    if (deleteAfter) "Export and delete ${selected.size} record(s)…" else "Export ${selected.size} record(s)…",
                    style = MaterialTheme.typography.titleMedium,
                ) }
        }
    }

    if (showPicker) {
        val utc = { d: LocalDate -> d.atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli() }
        val pickerState = rememberDateRangePickerState(
            initialSelectedStartDateMillis = utc(from),
            initialSelectedEndDateMillis = utc(to),
            // No records in the future: only days up to today can be picked.
            yearRange = firstDay.year..today.year,
            selectableDates = object : SelectableDates {
                override fun isSelectableDate(utcTimeMillis: Long) = utcTimeMillis <= utc(today)
                override fun isSelectableYear(year: Int) = year <= today.year
            },
        )
        // Full screen, as Material recommends for range pickers: a dialog is too small on the cover screen.
        Dialog(
            onDismissRequest = { showPicker = false },
            properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false),
        ) {
            Scaffold(
                topBar = {
                    TopAppBar(
                        title = {},
                        navigationIcon = {
                            IconButton(onClick = { showPicker = false }) { Icon(Icons.Filled.Close, contentDescription = "Cancel") }
                        },
                        actions = {
                            TextButton(
                                enabled = pickerState.selectedStartDateMillis != null,
                                onClick = {
                        val toDate = { ms: Long -> Instant.ofEpochMilli(ms).atZone(ZoneOffset.UTC).toLocalDate() }
                        val start = toDate(pickerState.selectedStartDateMillis!!)
                        customFrom = start.toString()
                        customTo = (pickerState.selectedEndDateMillis?.let(toDate) ?: start).toString()
                        preset = RangePreset.Custom
                        showPicker = false
                                },
                            ) { Text("Save") }
                        },
                    )
                },
            ) { padding ->
                val toDay = { ms: Long? -> ms?.let { java.time.Instant.ofEpochMilli(it).atZone(ZoneOffset.UTC).toLocalDate() } }
                val start = toDay(pickerState.selectedStartDateMillis)
                val end = toDay(pickerState.selectedEndDateMillis)
                val long = java.time.format.DateTimeFormatter.ofPattern("d MMM yyyy", Locale.getDefault())
                val short = java.time.format.DateTimeFormatter.ofPattern("d MMM", Locale.getDefault())
                // "3 Dec – 4 Dec 2026": the year once, so it fits on narrow screens.
                val headline = when {
                    start == null -> "Start  –  End"
                    end == null -> "${start.format(long)}  –  End"
                    start.year == end.year -> "${start.format(short)}  –  ${end.format(long)}"
                    else -> "${start.format(long)} – ${end.format(long)}"
                }
                DateRangePicker(
                    state = pickerState,
                    modifier = Modifier.fillMaxSize().padding(padding),
                    title = {
                        Text("Select dates", style = MaterialTheme.typography.labelLarge,
                            modifier = Modifier.padding(start = 24.dp, end = 12.dp, top = 8.dp))
                    },
                    headline = {
                        Text(
                            headline,
                            style = MaterialTheme.typography.titleLarge,
                            overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                            maxLines = 1,
                            modifier = Modifier.padding(start = 24.dp, end = 12.dp, bottom = 12.dp),
                        )
                    },
                    showModeToggle = false,
                )
            }
        }
    }
}

@Composable
private fun ChoiceRow(label: String, selected: Boolean, onClick: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().selectable(selected = selected, onClick = onClick, role = Role.RadioButton)
            .padding(horizontal = 8.dp, vertical = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        RadioButton(selected = selected, onClick = null, modifier = Modifier.padding(8.dp))
        Text(label)
    }
}

@Composable
private fun InfoRow(name: String, value: String) {
    Row(Modifier.fillMaxWidth()) {
        Text(name, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.weight(1f))
        Text(value, style = MaterialTheme.typography.titleMedium)
    }
}

private val dateFormat = DateTimeFormatter.ofPattern("d MMM yyyy", Locale.getDefault())

private fun formatBytes(b: Long): String = when {
    b >= 1L shl 30 -> String.format(Locale.US, "%.1f GB", b / (1L shl 30).toDouble())
    b >= 1L shl 20 -> String.format(Locale.US, "%.0f MB", b / (1L shl 20).toDouble())
    b >= 1L shl 10 -> String.format(Locale.US, "%.0f KB", b / (1L shl 10).toDouble())
    else -> "$b B"
}
