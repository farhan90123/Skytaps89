package io.github.himanshujain112.skytaps.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.himanshujain112.skytaps.R
import io.github.himanshujain112.skytaps.intelligence.*
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.roundToInt

private val Amber = Color(0xFFB45309)
private val AmberBg = Color(0xFFFEF3C7)
private val MintBg = Color(0xFFE6F7F1)
private val RedBg = Color(0xFFFDECEE)

@Composable
internal fun AgentTuningCard(
    tuning: AgentTuning,
    metrics: SessionMetrics,
    onPreset: (AgentPreset) -> Unit,
    onUpdate: ((AgentTuning) -> AgentTuning) -> Unit,
    onOpenCalibration: () -> Unit
) {
    Panel {
        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text("Agent Tuning", Modifier.weight(1f), fontSize = 18.sp, fontWeight = FontWeight.Bold, color = Ink)
                Text(tuning.preset.title, color = Purple, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
            }

            // Live telemetry strip
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                MetricTile("Tap Avg", if (metrics.avgTapLatencyMs > 0) "${metrics.avgTapLatencyMs}ms" else "—", Modifier.weight(1f))
                MetricTile("Vision", "${metrics.visionCount}", Modifier.weight(1f))
                MetricTile("Retries", "${metrics.retries}", Modifier.weight(1f))
                MetricTile("OK %", "${metrics.successRatePct}%", Modifier.weight(1f))
            }

            // Speed / accuracy preset chips
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                AgentPreset.entries.forEach { preset ->
                    val selected = tuning.preset == preset
                    Surface(
                        onClick = { onPreset(preset) },
                        shape = RoundedCornerShape(12.dp),
                        color = if (selected) Purple else Color(0xFFF4F5FC),
                        border = if (selected) null else BorderStroke(1.dp, Edge),
                        modifier = Modifier.weight(1f).heightIn(min = 48.dp).testTag("preset_${preset.name.lowercase()}")
                    ) {
                        Column(
                            Modifier.padding(horizontal = 6.dp, vertical = 8.dp),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.Center
                        ) {
                            Text(
                                preset.title,
                                color = if (selected) Color.White else Ink,
                                fontSize = 13.sp,
                                fontWeight = FontWeight.SemiBold,
                                maxLines = 1
                            )
                        }
                    }
                }
            }
            Text(tuning.preset.subtitle, color = Subtle, fontSize = 12.sp)

            HorizontalDivider(color = Edge)

            // Zoom-crop refinement policy
            Text("Zoom-Crop Precision", fontSize = 14.sp, fontWeight = FontWeight.SemiBold, color = Ink)
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                ZoomRefineMode.entries.forEach { mode ->
                    val selected = tuning.zoomMode == mode
                    FilterChip(
                        selected = selected,
                        onClick = { onUpdate { it.copy(zoomMode = mode) } },
                        label = { Text(mode.title, fontSize = 13.sp, maxLines = 1) },
                        modifier = Modifier.weight(1f).heightIn(min = 48.dp).testTag("zoom_${mode.name.lowercase()}")
                    )
                }
            }

            // Sliders
            TuningSlider(
                label = "Watch cadence",
                valueText = "${tuning.watchCadenceMs}ms",
                value = tuning.watchCadenceMs.toFloat(),
                range = 400f..2500f,
                onChange = { v -> onUpdate { it.copy(watchCadenceMs = (v / 50f).roundToInt() * 50) } }
            )
            TuningSlider(
                label = "Tap settle window",
                valueText = "${tuning.tapSettleMs}ms",
                value = tuning.tapSettleMs.toFloat(),
                range = 150f..1200f,
                onChange = { v -> onUpdate { it.copy(tapSettleMs = (v / 30f).roundToInt() * 30) } }
            )
            TuningSlider(
                label = "Vision JPEG quality",
                valueText = "${tuning.jpegQuality}%",
                value = tuning.jpegQuality.toFloat(),
                range = 50f..90f,
                onChange = { v -> onUpdate { it.copy(jpegQuality = v.roundToInt()) } }
            )

            HorizontalDivider(color = Edge)

            // Visual cursor switches
            ToggleRow("Cursor velocity trail", tuning.cursorTrail) { checked ->
                onUpdate { it.copy(cursorTrail = checked) }
            }
            ToggleRow("Magnetic snap halo", tuning.snapHalo) { checked ->
                onUpdate { it.copy(snapHalo = checked) }
            }
            ToggleRow("Keep cursor docked when idle", tuning.persistentDock) { checked ->
                onUpdate { it.copy(persistentDock = checked) }
            }

            OutlinedButton(
                onClick = onOpenCalibration,
                shape = RoundedCornerShape(14.dp),
                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("open_calibration_pad_button")
            ) {
                Text("Open Tap Calibration Pad", fontWeight = FontWeight.SemiBold)
            }
        }
    }
}

@Composable
private fun MetricTile(label: String, value: String, modifier: Modifier = Modifier) {
    Surface(
        shape = RoundedCornerShape(12.dp),
        color = Mist,
        border = BorderStroke(1.dp, Edge),
        modifier = modifier
    ) {
        Column(Modifier.padding(horizontal = 6.dp, vertical = 8.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            Text(value, fontSize = 15.sp, fontWeight = FontWeight.Bold, color = Ink, maxLines = 1)
            Text(label, fontSize = 10.sp, color = Subtle, maxLines = 1)
        }
    }
}

@Composable
private fun TuningSlider(
    label: String,
    valueText: String,
    value: Float,
    range: ClosedFloatingPointRange<Float>,
    onChange: (Float) -> Unit
) {
    Column(Modifier.fillMaxWidth()) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Text(label, fontSize = 13.sp, fontWeight = FontWeight.Medium, color = Ink)
            Text(valueText, fontSize = 13.sp, fontWeight = FontWeight.SemiBold, color = Purple)
        }
        Slider(value = value.coerceIn(range.start, range.endInclusive), onValueChange = onChange, valueRange = range)
    }
}

@Composable
private fun ToggleRow(title: String, checked: Boolean, onChange: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(title, Modifier.weight(1f), fontSize = 14.sp, color = Ink)
        Switch(checked = checked, onCheckedChange = onChange)
    }
}

@Composable
internal fun RoutinesCard(
    routines: List<SavedRoutine>,
    canSaveLast: Boolean,
    onRun: (SavedRoutine) -> Unit,
    onDelete: (String) -> Unit,
    onSaveLast: (name: String, trigger: String) -> Unit
) {
    var showSave by remember { mutableStateOf(false) }
    var nameInput by remember { mutableStateOf("") }
    var triggerInput by remember { mutableStateOf("") }

    Panel {
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text("Saved Routines", Modifier.weight(1f), fontSize = 18.sp, fontWeight = FontWeight.Bold, color = Ink)
                TextButton(
                    onClick = { showSave = true },
                    enabled = canSaveLast,
                    modifier = Modifier.heightIn(min = 48.dp).testTag("save_last_routine_button")
                ) {
                    Text("Save last")
                }
            }
            if (routines.isEmpty()) {
                Text(
                    "No saved routines yet. Run a multi-step command, then tap Save last or tell Nimbus “Save this routine as …”.",
                    fontSize = 13.sp,
                    color = Subtle
                )
            } else {
                routines.forEach { routine ->
                    Surface(
                        shape = RoundedCornerShape(12.dp),
                        color = Mist,
                        border = BorderStroke(1.dp, Edge),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Row(
                            Modifier.fillMaxWidth().padding(start = 12.dp, end = 4.dp, top = 6.dp, bottom = 6.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(Modifier.weight(1f)) {
                                Text(routine.name, fontSize = 14.sp, fontWeight = FontWeight.SemiBold, color = Ink, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                val meta = buildString {
                                    append("${routine.steps.size} steps")
                                    if (routine.voiceTrigger.isNotBlank()) append(" · “${routine.voiceTrigger}”")
                                    if (routine.lastOutcome.isNotBlank()) append(" · ${routine.lastOutcome}")
                                }
                                Text(meta, fontSize = 11.sp, color = Subtle, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            }
                            TextButton(
                                onClick = { onRun(routine) },
                                modifier = Modifier.heightIn(min = 48.dp).testTag("run_routine_${routine.id.take(6)}")
                            ) {
                                Text("Run", fontWeight = FontWeight.SemiBold)
                            }
                            IconButton(onClick = { onDelete(routine.id) }) {
                                Glyph(R.drawable.ic_close, Subtle, 18, "Delete routine ${routine.name}")
                            }
                        }
                    }
                }
            }
        }
    }

    if (showSave) {
        AlertDialog(
            onDismissRequest = { showSave = false },
            title = { Text("Save last workflow") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    OutlinedTextField(
                        value = nameInput,
                        onValueChange = { nameInput = it.take(48) },
                        label = { Text("Routine name") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                    OutlinedTextField(
                        value = triggerInput,
                        onValueChange = { triggerInput = it.take(64) },
                        label = { Text("Voice trigger (optional)") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                }
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        if (nameInput.isNotBlank()) {
                            onSaveLast(nameInput.trim(), triggerInput.trim())
                            nameInput = ""
                            triggerInput = ""
                            showSave = false
                        }
                    },
                    enabled = nameInput.isNotBlank()
                ) { Text("Save") }
            },
            dismissButton = { TextButton(onClick = { showSave = false }) { Text("Cancel") } }
        )
    }
}

@Composable
internal fun MemoryCard(
    entries: List<MemoryEntry>,
    onForget: (String) -> Unit,
    onClear: () -> Unit
) {
    if (entries.isEmpty()) return
    Panel {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text("Cross-App Memory", Modifier.weight(1f), fontSize = 18.sp, fontWeight = FontWeight.Bold, color = Ink)
                TextButton(onClick = onClear, modifier = Modifier.heightIn(min = 48.dp)) {
                    Text("Clear", color = Bad)
                }
            }
            entries.take(8).forEach { item ->
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(item.key, fontSize = 13.sp, fontWeight = FontWeight.SemiBold, color = Ink, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text(item.value, fontSize = 12.sp, color = Subtle, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    }
                    IconButton(onClick = { onForget(item.key) }) {
                        Glyph(R.drawable.ic_close, Subtle, 16, "Forget ${item.key}")
                    }
                }
            }
        }
    }
}

@Composable
internal fun ActionTraceCard(
    events: List<TraceEvent>,
    onCopySummary: () -> Unit,
    onClear: () -> Unit
) {
    var selectedFilter by remember { mutableStateOf("ALL") }
    val fmt = remember { SimpleDateFormat("HH:mm:ss", Locale.US) }
    val filtered = remember(events, selectedFilter) {
        when (selectedFilter) {
            "TAPS" -> events.filter { it.category == TraceCategory.TAP || it.category == TraceCategory.GESTURE }
            "VISION" -> events.filter { it.category == TraceCategory.VISION || it.category == TraceCategory.OCR || it.category == TraceCategory.WAIT }
            "KEYS" -> events.filter { it.category == TraceCategory.KEY }
            "MEMORY" -> events.filter { it.category == TraceCategory.MEMORY || it.category == TraceCategory.ROUTINE }
            "ERRORS" -> events.filter { it.status == TraceStatus.FAIL || it.status == TraceStatus.RETRY || it.status == TraceStatus.WARN }
            else -> events
        }.take(24)
    }

    Panel {
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text("Action Trace", Modifier.weight(1f), fontSize = 18.sp, fontWeight = FontWeight.Bold, color = Ink)
                TextButton(onClick = onCopySummary, modifier = Modifier.heightIn(min = 48.dp)) {
                    Text("Copy")
                }
                TextButton(onClick = onClear, modifier = Modifier.heightIn(min = 48.dp)) {
                    Text("Clear", color = Bad)
                }
            }

            Row(
                Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                listOf("ALL" to "All", "TAPS" to "Taps", "VISION" to "Vision", "KEYS" to "Keys", "MEMORY" to "Memory", "ERRORS" to "Alerts")
                    .forEach { (id, label) ->
                        FilterChip(
                            selected = selectedFilter == id,
                            onClick = { selectedFilter = id },
                            label = { Text(label, fontSize = 12.sp, maxLines = 1) },
                            modifier = Modifier.heightIn(min = 48.dp)
                        )
                    }
            }

            if (filtered.isEmpty()) {
                Text("No matching trace events yet.", fontSize = 13.sp, color = Subtle, modifier = Modifier.padding(vertical = 8.dp))
            } else {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    filtered.forEach { e ->
                        val (dot, bg) = when (e.status) {
                            TraceStatus.OK -> Good to MintBg
                            TraceStatus.RETRY -> Amber to AmberBg
                            TraceStatus.WARN -> Amber to AmberBg
                            TraceStatus.FAIL -> Bad to RedBg
                        }
                        Surface(shape = RoundedCornerShape(10.dp), color = Mist, modifier = Modifier.fillMaxWidth()) {
                            Row(
                                Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 7.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                Box(Modifier.size(8.dp).clip(CircleShape).background(dot))
                                Column(Modifier.weight(1f)) {
                                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                                        Text(
                                            e.title,
                                            fontSize = 12.sp,
                                            fontWeight = FontWeight.SemiBold,
                                            color = Ink,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                            modifier = Modifier.weight(1f)
                                        )
                                        Text(
                                            if (e.latencyMs > 0) "${e.latencyMs}ms" else fmt.format(Date(e.timestampMs)),
                                            fontSize = 11.sp,
                                            fontFamily = FontFamily.Monospace,
                                            color = Subtle
                                        )
                                    }
                                    val sub = buildString {
                                        append(e.category.label)
                                        if (e.keyRole.isNotBlank()) append(" · ${e.keyRole}")
                                        if (e.detail.isNotBlank()) append(" · ${e.detail}")
                                    }
                                    Text(sub, fontSize = 11.sp, color = Subtle, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                }
                                Surface(shape = RoundedCornerShape(6.dp), color = bg) {
                                    Text(
                                        e.status.name,
                                        color = dot,
                                        fontSize = 9.sp,
                                        fontWeight = FontWeight.Bold,
                                        modifier = Modifier.padding(horizontal = 5.dp, vertical = 2.dp)
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}
