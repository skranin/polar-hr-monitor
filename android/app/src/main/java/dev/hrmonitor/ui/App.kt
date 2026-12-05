package dev.hrmonitor.ui

import dev.hrmonitor.AppExit
import androidx.compose.material.icons.filled.PowerSettingsNew
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.combinedClickable
import androidx.compose.material.icons.filled.Checklist
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.DeleteForever
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.SelectAll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.clickable
import androidx.compose.material.icons.outlined.DarkMode
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.List
import androidx.compose.material.icons.filled.Battery1Bar
import androidx.compose.material.icons.filled.Battery2Bar
import androidx.compose.material.icons.filled.Battery3Bar
import androidx.compose.material.icons.filled.Battery4Bar
import androidx.compose.material.icons.filled.Battery5Bar
import androidx.compose.material.icons.filled.BatteryFull
import androidx.compose.material.icons.filled.Favorite
import androidx.compose.material.icons.filled.FiberManualRecord
import androidx.compose.material.icons.filled.LightMode
import androidx.compose.material.icons.filled.Share
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material.icons.outlined.LightMode
import androidx.compose.material3.FilterChip
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.OutlinedButton
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.style.TextAlign
import dev.hrmonitor.HrZones
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.DirectionsRun
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.FitnessCenter
import androidx.compose.material.icons.filled.MonitorHeart
import androidx.compose.material.icons.filled.SelfImprovement
import androidx.compose.material.icons.filled.SportsKabaddi
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.foundation.layout.Box
import dev.hrmonitor.Activity
import dev.hrmonitor.RecordStore
import android.bluetooth.BluetoothAdapter
import android.content.Intent
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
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
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.hrmonitor.HeartRateMonitor
import dev.hrmonitor.HeartRateMonitor.Status
import dev.hrmonitor.LiveBreathing
import dev.hrmonitor.RecordInfo
import dev.hrmonitor.Recorder
import dev.hrmonitor.Settings
import dev.hrmonitor.StrapBackup
import dev.hrmonitor.formatClock
import dev.hrmonitor.formatDuration
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlin.math.roundToInt

@Composable
fun App(onRequestPermissions: () -> Unit, onOpenSettings: () -> Unit) {
    val context = LocalContext.current
    val version by RecordStore.version.collectAsState()
    // null while loading (the first load after an update analyzes older records).
    val records by produceState<List<RecordInfo>?>(null, version) {
        value = withContext(Dispatchers.IO) { RecordStore.list(context) }
    }
    // "home", "records", "export", or "rec:<folder path>"
    var screen by rememberSaveable { mutableStateOf("home") }
    val list = records.orEmpty()
    val openIndex = list.indexOfFirst { "rec:" + it.dir.path == screen }

    // Keep the display on, on every screen, while the toggle is on.
    val keepOn by Settings.keepScreenOn.collectAsState()
    val view = LocalView.current
    DisposableEffect(keepOn) {
        view.keepScreenOn = keepOn
        onDispose { view.keepScreenOn = false }
    }

    when {
        screen == "export" -> {
            BackHandler { screen = "records" }
            ExportScreen(list, onBack = { screen = "records" })
        }
        openIndex >= 0 -> {
            BackHandler { screen = "records" }
            RecordScreen(list, openIndex, onBack = { screen = "records" })
        }
        screen == "records" -> {
            BackHandler { screen = "home" }
            RecordsScreen(
                records,
                onOpen = { screen = "rec:" + it.dir.path },
                onExport = { screen = "export" },
                onBack = { screen = "home" },
            )
        }
        else -> HomeScreen(
            recordCount = records?.size,
            onShowRecords = { screen = "records" },
            onRequestPermissions,
            onOpenSettings,
        )
    }
}

/** Live view: one big heart rate card, with Start/Stop and the way to the records. */
@Composable
private fun HomeScreen(
    recordCount: Int?,
    onShowRecords: () -> Unit,
    onRequestPermissions: () -> Unit,
    onOpenSettings: () -> Unit,
) {
    val context = LocalContext.current
    val status by HeartRateMonitor.status.collectAsState()
    val active by Recorder.active.collectAsState()
    val keepOn by Settings.keepScreenOn.collectAsState()

    Scaffold { padding ->
        Column(
            Modifier.fillMaxSize().padding(padding).padding(horizontal = 16.dp, vertical = 8.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            // ---- Top row ----
            Row(Modifier.widthIn(max = 720.dp).fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text("HR Monitor", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.weight(1f))
                ScreenOnToggle(keepOn) { Settings.setKeepScreenOn(!keepOn) }
                ExitButton()
            }

            // ---- Live card: takes all the free space ----
            HeroCard(Modifier.widthIn(max = 720.dp).fillMaxWidth().weight(1f), onRequestPermissions, onOpenSettings)

            // ---- Actions ----
            Column(Modifier.widthIn(max = 720.dp).fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (active != null) {
                    Button(
                        onClick = { Recorder.stop(context) },
                        colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error),
                        modifier = Modifier.fillMaxWidth().height(60.dp),
                    ) {
                        Icon(Icons.Filled.Stop, contentDescription = null)
                        Spacer(Modifier.width(8.dp))
                        Text("Stop recording", style = MaterialTheme.typography.titleMedium)
                    }
                } else {
                    Button(
                        onClick = { Recorder.start(context) },
                        enabled = status == Status.Connected,
                        colors = ButtonDefaults.buttonColors(containerColor = HeartRed, contentColor = Color.White),
                        modifier = Modifier.fillMaxWidth().height(60.dp),
                    ) {
                        Icon(Icons.Filled.FiberManualRecord, contentDescription = null)
                        Spacer(Modifier.width(8.dp))
                        Text("Start recording", style = MaterialTheme.typography.titleMedium)
                    }
                }
                OutlinedButton(onClick = onShowRecords, modifier = Modifier.fillMaxWidth().height(52.dp)) {
                    Icon(Icons.AutoMirrored.Filled.List, contentDescription = null)
                    Spacer(Modifier.width(8.dp))
                    Text(if (recordCount != null && recordCount > 0) "Show records ($recordCount)" else "Show records")
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun RecordsScreen(
    records: List<RecordInfo>?,
    onOpen: (RecordInfo) -> Unit,
    onExport: () -> Unit,
    onBack: () -> Unit,
) {
    // Folder paths of selected records; selection mode while not empty. Long-press starts it.
    var selected by rememberSaveable { mutableStateOf(setOf<String>()) }
    val list = records.orEmpty()
    // Drop selections of records that no longer exist.
    val sel = selected.filter { p -> list.any { it.dir.path == p } }.toSet()
    val selecting = sel.isNotEmpty()
    var menu by remember { mutableStateOf(false) }
    // What the confirmation dialog would delete; null = no dialog.
    var confirm by remember { mutableStateOf<List<RecordInfo>?>(null) }

    BackHandler(enabled = selecting) { selected = emptySet() }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(if (selecting) "${sel.size} selected" else "Records") },
                navigationIcon = {
                    if (selecting) {
                        IconButton(onClick = { selected = emptySet() }) { Icon(Icons.Filled.Close, contentDescription = "Cancel selection") }
                    } else {
                        IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back") }
                    }
                },
                actions = {
                    if (selecting) {
                        IconButton(onClick = { selected = list.map { it.dir.path }.toSet() }) {
                            Icon(Icons.Filled.SelectAll, contentDescription = "Select all")
                        }
                        IconButton(onClick = { confirm = list.filter { it.dir.path in sel } }) {
                            Icon(Icons.Filled.Delete, contentDescription = "Delete selected")
                        }
                    } else {
                        IconButton(onClick = onExport, enabled = list.isNotEmpty()) {
                            Icon(Icons.Filled.Share, contentDescription = "Export")
                        }
                        Box {
                            IconButton(onClick = { menu = true }, enabled = list.isNotEmpty()) {
                                Icon(Icons.Filled.MoreVert, contentDescription = "More")
                            }
                            DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                                DropdownMenuItem(
                                    text = { Text("Select records") },
                                    leadingIcon = { Icon(Icons.Filled.Checklist, contentDescription = null) },
                                    onClick = { menu = false; list.firstOrNull()?.let { selected = setOf(it.dir.path) } },
                                )
                                DropdownMenuItem(
                                    text = { Text("Delete all records…", color = MaterialTheme.colorScheme.error) },
                                    leadingIcon = { Icon(Icons.Filled.DeleteForever, contentDescription = null, tint = MaterialTheme.colorScheme.error) },
                                    onClick = { menu = false; confirm = list },
                                )
                            }
                        }
                    }
                },
            )
        },
    ) { padding ->
        LazyColumn(
            modifier = Modifier.fillMaxSize().padding(padding),
            contentPadding = PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            val itemModifier = Modifier.widthIn(max = 720.dp).fillMaxWidth()
            if (records == null) {
                item { CircularProgressIndicator() }
            } else if (records.isEmpty()) {
                item {
                    Text(
                        "No records yet. Press Start recording to save one.",
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = itemModifier,
                    )
                }
            } else if (!selecting) {
                item {
                    Text(
                        "Long-press a record to select several.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = itemModifier,
                    )
                }
            }
            items(list, key = { it.dir.path }) { rec ->
                val path = rec.dir.path
                RecordRow(
                    rec, itemModifier,
                    selecting = selecting,
                    selected = path in sel,
                    onClick = {
                        if (selecting) selected = if (path in sel) sel - path else sel + path
                        else onOpen(rec)
                    },
                    onLongClick = { selected = sel + path },
                )
            }
        }
    }

    confirm?.let { toDelete ->
        val hours = toDelete.sumOf { it.summary.durationSec } / 3600.0
        AlertDialog(
            onDismissRequest = { confirm = null },
            title = { Text(if (toDelete.size == list.size && list.size > 1) "Delete all records?" else "Delete ${toDelete.size} record(s)?") },
            text = {
                Text(
                    "${toDelete.size} record(s), ${String.format(java.util.Locale.US, "%.1f", hours)} hours, " +
                        "including their ECG and motion data. This can't be undone; export them first " +
                        "if you want to keep a copy."
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    confirm = null
                    selected = emptySet()
                    Thread { RecordStore.delete(toDelete) }.start()
                }) { Text("Delete", color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = { TextButton(onClick = { confirm = null }) { Text("Cancel") } },
        )
    }
}

@Composable
private fun HeroCard(modifier: Modifier, onRequestPermissions: () -> Unit, onOpenSettings: () -> Unit) {
    val context = LocalContext.current
    val status by HeartRateMonitor.status.collectAsState()
    val latest by HeartRateMonitor.latest.collectAsState()
    val battery by HeartRateMonitor.battery.collectAsState()
    val pmdAvailable by HeartRateMonitor.pmdAvailable.collectAsState()
    val streamError by HeartRateMonitor.streamError.collectAsState()
    val active by Recorder.active.collectAsState()
    val points by Recorder.points.collectAsState()
    val maxHr by Settings.maxHr.collectAsState()
    val breathing by LiveBreathing.reading.collectAsState()
    val bpm = latest?.bpm?.takeIf { status == Status.Connected }

    Box(modifier.clip(RoundedCornerShape(28.dp)).background(MaterialTheme.colorScheme.surfaceContainer)) {
        Column(Modifier.fillMaxSize().padding(20.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            // ---- Status pills ----
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                val (dot, label) = when (status) {
                    Status.Connected -> Color(0xFF4CAF50) to (if (latest?.contact == false) "No skin contact" else "Connected")
                    Status.Connecting -> Color(0xFFFFC107) to "Connecting…"
                    Status.Scanning -> Color(0xFFFFC107) to "Searching…"
                    Status.BluetoothOff -> MaterialTheme.colorScheme.error to "Bluetooth off"
                    Status.NoPermission -> MaterialTheme.colorScheme.error to "No permission"
                }
                Pill {
                    Box(Modifier.size(8.dp).clip(CircleShape).background(dot))
                    Text(label, style = MaterialTheme.typography.labelLarge)
                }
                Spacer(Modifier.weight(1f))
                if (status == Status.Connected) battery?.let { b ->
                    Pill {
                        Icon(batteryIcon(b), contentDescription = null, modifier = Modifier.size(16.dp),
                            tint = if (b <= 15) MaterialTheme.colorScheme.error else LocalContentColor.current)
                        Text("$b%", style = MaterialTheme.typography.labelLarge)
                    }
                }
            }

            // ---- Problems that need an action ----
            when (status) {
                Status.NoPermission -> Row(Modifier.padding(top = 12.dp)) {
                    Button(onClick = onRequestPermissions) { Text("Grant") }
                    TextButton(onClick = onOpenSettings) { Text("App settings") }
                }
                Status.BluetoothOff -> Button(
                    onClick = {
                        try {
                            context.startActivity(Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE))
                        } catch (_: SecurityException) {
                        }
                    },
                    modifier = Modifier.padding(top = 12.dp),
                ) { Text("Turn on Bluetooth") }
                else -> {}
            }

            // ---- Heart rate ----
            Column(
                Modifier.fillMaxWidth().weight(1f),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center,
            ) {
                BeatingHeart(bpm)
                Row(verticalAlignment = Alignment.Bottom) {
                    Text(
                        bpm?.toString() ?: "--",
                        fontSize = if (active != null) 88.sp else 128.sp,
                        fontWeight = FontWeight.Bold,
                        lineHeight = if (active != null) 88.sp else 128.sp,
                    )
                    Text(
                        "bpm",
                        style = MaterialTheme.typography.headlineSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(start = 4.dp, bottom = if (active != null) 14.dp else 22.dp),
                    )
                }
                if (bpm != null) ZonePill(bpm, maxHr)
                if (status == Status.Scanning) {
                    Text(
                        "Wear the strap and moisten the electrodes.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        textAlign = TextAlign.Center,
                    )
                }
                if (status == Status.Connected && pmdAvailable != false) {
                    Spacer(Modifier.height(16.dp))
                    BreathingLine(breathing)
                }
                streamError?.let {
                    Text("Sensor refused a stream: $it", color = MaterialTheme.colorScheme.error,
                        style = MaterialTheme.typography.bodySmall)
                }
            }

            // ---- While recording: timer and graph ----
            val rec = active
            if (rec != null) {
                val elapsed by produceState(0L, rec) {
                    while (true) {
                        value = (System.currentTimeMillis() - rec.startMs) / 1000
                        delay(1000)
                    }
                }
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Box(Modifier.size(10.dp).clip(CircleShape).background(MaterialTheme.colorScheme.error))
                    Text("REC  ${formatHms(elapsed.toFloat())}", style = MaterialTheme.typography.titleMedium,
                        color = MaterialTheme.colorScheme.error)
                }
                BackupNote()
                Spacer(Modifier.height(8.dp))
                val hrSeries = remember(points) { points.toSeries() }
                LineChart(
                    hrSeries,
                    Modifier.fillMaxWidth().height(170.dp),
                    gapX = 5f,
                    color = HeartRed,
                    xLabel = { formatHms(it) },
                    zones = zoneBands(maxHr),
                )
            } else if (pmdAvailable == false) {
                Text(
                    "This sensor has no ECG/motion data; only heart rate will be recorded.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

/**
 * Closes the app completely (asks first if recording). Shows progress while it saves and
 * finishes the sensor backup.
 */
@Composable
private fun ExitButton() {
    val context = LocalContext.current
    val recording by Recorder.active.collectAsState()
    val step by AppExit.step.collectAsState()
    var confirm by remember { mutableStateOf(false) }
    IconButton(onClick = { if (recording != null) confirm = true else AppExit.exit(context) }) {
        Icon(Icons.Filled.PowerSettingsNew, contentDescription = "Exit app")
    }
    if (confirm) {
        AlertDialog(
            onDismissRequest = { confirm = false },
            title = { Text("Stop recording and exit?") },
            text = { Text("The recording is saved, and the app disconnects from the strap and closes completely.") },
            confirmButton = {
                TextButton(onClick = { confirm = false; AppExit.exit(context) }) { Text("Stop & exit") }
            },
            dismissButton = { TextButton(onClick = { confirm = false }) { Text("Cancel") } },
        )
    }
    step?.let { s ->
        AlertDialog(
            onDismissRequest = {},
            confirmButton = {},
            title = { Text("Exiting") },
            text = {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                    CircularProgressIndicator(Modifier.size(24.dp), strokeWidth = 3.dp)
                    Text(s)
                }
            },
        )
    }
}

/**
 * Keep-screen-on switch. Off: plain outline, grey "Auto-off". On: filled amber, "Screen on".
 */
@Composable
private fun ScreenOnToggle(on: Boolean, onToggle: () -> Unit) {
    val amber = Color(0xFFFFC107)
    val bg = if (on) amber else Color.Transparent
    val fg = if (on) Color.Black else MaterialTheme.colorScheme.onSurfaceVariant
    Row(
        Modifier
            .clip(CircleShape)
            .background(bg)
            .border(1.dp, if (on) amber else MaterialTheme.colorScheme.outline, CircleShape)
            .clickable(onClick = onToggle)
            .padding(horizontal = 14.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Icon(
            if (on) Icons.Filled.LightMode else Icons.Outlined.DarkMode,
            contentDescription = null,
            tint = fg,
            modifier = Modifier.size(18.dp),
        )
        Text(if (on) "Screen on" else "Auto-off", style = MaterialTheme.typography.labelLarge, color = fg)
    }
}

/** One line about the sensor's own backup of the recording (fills gaps when out of range). */
@Composable
private fun BackupNote() {
    val state by StrapBackup.state.collectAsState()
    val filled by StrapBackup.lastFilled.collectAsState()
    val text = when (val s = state) {
        StrapBackup.State.On -> "Sensor backup on" + if (filled > 0) " · last gap filled ($filled beats)" else ""
        is StrapBackup.State.Busy -> "Sensor backup: ${s.what}…"
        is StrapBackup.State.Error -> "Sensor backup: ${s.message}"
        StrapBackup.State.Unsupported -> "Sensor has no internal backup"
        StrapBackup.State.Off -> "Sensor backup: out of range, will fill the gap on return"
    }
    Text(
        text,
        style = MaterialTheme.typography.bodySmall,
        color = if (state is StrapBackup.State.Error) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
        textAlign = TextAlign.Center,
    )
}

@Composable
private fun Pill(content: @Composable RowScope.() -> Unit) {
    Row(
        Modifier.clip(CircleShape).background(MaterialTheme.colorScheme.surfaceContainerHighest)
            .padding(horizontal = 12.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        content = content,
    )
}

/** A heart that beats at the measured rate. */
@Composable
private fun BeatingHeart(bpm: Int?) {
    val scale = remember { Animatable(1f) }
    val rate by rememberUpdatedState(bpm)
    LaunchedEffect(bpm != null) {
        while (rate != null) {
            val period = (60_000 / rate!!.coerceIn(30, 220)).toLong()
            scale.animateTo(1.18f, tween(110))
            scale.animateTo(1f, tween(220))
            delay((period - 330).coerceAtLeast(0))
        }
        scale.snapTo(1f)
    }
    Icon(
        Icons.Filled.Favorite,
        contentDescription = null,
        tint = if (bpm != null) HeartRed else MaterialTheme.colorScheme.outline,
        modifier = Modifier.size(56.dp).graphicsLayer { scaleX = scale.value; scaleY = scale.value },
    )
}

/** Which zone the current heart rate is in, in that zone's colour. */
@Composable
private fun ZonePill(bpm: Int, maxHr: Int) {
    val z = HrZones.zoneOf(bpm.toFloat(), HrZones.edges(maxHr))
    val (label, color) = if (z < 0) "Resting" to MaterialTheme.colorScheme.outline
        else "Zone ${z + 1} · ${HrZones.names[z]}" to zoneColor(z)
    Row(
        Modifier.padding(top = 4.dp).clip(CircleShape).background(color.copy(alpha = 0.22f))
            .padding(horizontal = 14.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Box(Modifier.size(8.dp).clip(CircleShape).background(color))
        Text(label, style = MaterialTheme.typography.labelLarge)
    }
}

private fun batteryIcon(pct: Int): ImageVector = when {
    pct >= 90 -> Icons.Filled.BatteryFull
    pct >= 70 -> Icons.Filled.Battery5Bar
    pct >= 50 -> Icons.Filled.Battery4Bar
    pct >= 30 -> Icons.Filled.Battery3Bar
    pct >= 15 -> Icons.Filled.Battery2Bar
    else -> Icons.Filled.Battery1Bar
}

@Composable
private fun BreathingLine(reading: LiveBreathing.Reading) {
    val muted = MaterialTheme.colorScheme.onSurfaceVariant
    val (value, note) = when (reading) {
        is LiveBreathing.Reading.Rate -> "${reading.perMin.roundToInt()}" to null
        is LiveBreathing.Reading.Measuring -> "--" to "measuring… ${reading.seconds}/${reading.needed} s, keep still"
        LiveBreathing.Reading.Moving -> "--" to "moving: can't read breathing"
        LiveBreathing.Reading.Unclear -> "--" to "no clear rhythm, keep still"
        LiveBreathing.Reading.Unavailable -> "--" to "waiting for motion data…"
    }
    Row(verticalAlignment = Alignment.Bottom) {
        Text(
            value,
            fontSize = 40.sp,
            fontWeight = FontWeight.SemiBold,
            color = MaterialTheme.colorScheme.secondary,
        )
        Text(
            " breaths/min",
            style = MaterialTheme.typography.titleMedium,
            color = MaterialTheme.colorScheme.secondary,
            modifier = Modifier.padding(bottom = 8.dp),
        )
    }
    if (note != null) Text(note, style = MaterialTheme.typography.bodySmall, color = muted)
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun RecordRow(
    rec: RecordInfo,
    modifier: Modifier,
    selecting: Boolean,
    selected: Boolean,
    onClick: () -> Unit,
    onLongClick: () -> Unit,
) {
    Card(
        modifier = modifier.clip(CardDefaults.shape).combinedClickable(onClick = onClick, onLongClick = onLongClick),
        colors = if (selected) CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.primaryContainer)
            else CardDefaults.cardColors(),
    ) {
        Row(Modifier.fillMaxWidth().padding(start = if (selecting) 4.dp else 16.dp, end = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            if (selecting) Checkbox(checked = selected, onCheckedChange = { onClick() })
            Text(
                rec.name,
                style = MaterialTheme.typography.titleMedium,
                maxLines = 1,
                modifier = Modifier.weight(1f).padding(vertical = 14.dp),
            )
            ActivityButton(rec)
        }
    }
}

/** The record's activity icon; tap to pick another. Saved to the record at once. */
@Composable
fun ActivityButton(rec: RecordInfo) {
    // Follows the stored value whenever the list reloads; set at once on a tap.
    var activity by remember(rec.dir, rec.meta.activity) { mutableStateOf(rec.meta.activity) }
    var menu by remember { mutableStateOf(false) }
    Box {
        IconButton(onClick = { menu = true }) {
            Box(
                Modifier.size(36.dp).clip(CircleShape).background(activity.color.copy(alpha = 0.18f)),
                contentAlignment = Alignment.Center,
            ) {
                Icon(activity.icon, contentDescription = activity.label, tint = activity.color, modifier = Modifier.size(22.dp))
            }
        }
        DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
            for (a in Activity.entries) {
                DropdownMenuItem(
                    text = { Text(a.label) },
                    leadingIcon = { Icon(a.icon, contentDescription = null, tint = a.color) },
                    trailingIcon = if (a == activity) ({ Icon(Icons.Filled.Check, contentDescription = "selected") }) else null,
                    onClick = {
                        menu = false
                        if (a != activity) {
                            activity = a
                            // Small file; written off the main thread.
                            Thread { RecordStore.setActivity(rec, a) }.start()
                        }
                    },
                )
            }
        }
    }
}

val Activity.color: Color
    @Composable get() = when (this) {
        Activity.Generic -> Color(0xFF9E9E9E) // grey
        Activity.Wrestle -> Color(0xFFE53935) // red
        Activity.Run -> Color(0xFF43A047) // green
        Activity.Yoga -> Color(0xFF1E88E5) // blue
        // White; on a light theme white would be invisible, so use the text colour there.
        Activity.Weights -> if (isSystemInDarkTheme()) Color.White else MaterialTheme.colorScheme.onSurface
    }

val Activity.icon: ImageVector
    get() = when (this) {
        Activity.Generic -> Icons.Filled.MonitorHeart
        Activity.Run -> Icons.AutoMirrored.Filled.DirectionsRun
        Activity.Wrestle -> Icons.Filled.SportsKabaddi
        Activity.Yoga -> Icons.Filled.SelfImprovement
        Activity.Weights -> Icons.Filled.FitnessCenter
    }
