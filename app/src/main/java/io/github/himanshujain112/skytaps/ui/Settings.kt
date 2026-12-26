package io.github.himanshujain112.skytaps.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.TextObfuscationMode
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.himanshujain112.skytaps.GeminiVision
import io.github.himanshujain112.skytaps.GeminiVoice
import io.github.himanshujain112.skytaps.Mode
import io.github.himanshujain112.skytaps.OpenAiVoice
import io.github.himanshujain112.skytaps.Provider
import io.github.himanshujain112.skytaps.R

import android.content.ClipData
import android.content.ClipboardManager
import android.widget.Toast
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.himanshujain112.skytaps.Skytaps
import io.github.himanshujain112.skytaps.control.PhoneService
import io.github.himanshujain112.skytaps.intelligence.ActionTraceBus
import io.github.himanshujain112.skytaps.intelligence.TraceCategory
import io.github.himanshujain112.skytaps.intelligence.TraceStatus
import androidx.compose.ui.platform.testTag

@Composable
fun SettingsScreen(access: Access, connection: Connection, back: () -> Unit) {
    BackHandler(onBack = back)
    val context = LocalContext.current
    val app = context.applicationContext as Skytaps
    val version = remember { context.installedVersion() }
    val tuning by app.settings.tuning.collectAsStateWithLifecycle()
    val metrics by ActionTraceBus.metrics.collectAsStateWithLifecycle()
    val traceEvents by ActionTraceBus.events.collectAsStateWithLifecycle()
    val savedRoutines by app.routines.routines.collectAsStateWithLifecycle()
    val memoryEntries by app.memory.entries.collectAsStateWithLifecycle()
    var showCalibration by remember { mutableStateOf(false) }

    Column(Modifier.fillMaxSize().padding(horizontal = 24.dp)) {
        Row(Modifier.fillMaxWidth().heightIn(min = 72.dp), verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = back) { Glyph(R.drawable.ic_back, Ink, label = "Back") }
            Text("Settings", Modifier.weight(1f), fontSize = 24.sp, fontWeight = FontWeight.Bold, color = Ink)
            Text("v$version", fontSize = 13.sp, color = Subtle)
        }
        Column(Modifier.verticalScroll(rememberScrollState()).padding(vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp)) {
            ModeSettings(connection)
            AgentTuningCard(
                tuning = tuning,
                metrics = metrics,
                onPreset = { preset ->
                    app.settings.applyPreset(preset)
                    PhoneService.current.value?.overlay?.let {
                        it.setCursorOptions(preset.cursorTrail, preset.snapHalo)
                    }
                },
                onUpdate = { transform ->
                    app.settings.update(transform)
                    val next = app.settings.current
                    PhoneService.current.value?.overlay?.setCursorOptions(next.cursorTrail, next.snapHalo)
                },
                onOpenCalibration = { showCalibration = true }
            )
            RoutinesCard(
                routines = savedRoutines,
                canSaveLast = app.routines.lastExecutedSnapshot().isNotEmpty(),
                onRun = { routine ->
                    val svc = PhoneService.current.value
                    if (svc == null) Toast.makeText(context, "Enable Accessibility first.", Toast.LENGTH_SHORT).show()
                    else {
                        svc.runSavedRoutine(routine)
                        back()
                    }
                },
                onDelete = { app.routines.remove(it) },
                onSaveLast = { name, trigger ->
                    runCatching { app.routines.saveLastExecuted(name, trigger) }
                        .onSuccess {
                            ActionTraceBus.record(TraceCategory.ROUTINE, "Saved “${it.name}”", status = TraceStatus.OK)
                            Toast.makeText(context, "Saved “${it.name}”.", Toast.LENGTH_SHORT).show()
                        }
                        .onFailure {
                            Toast.makeText(context, it.message ?: "Run a task first.", Toast.LENGTH_SHORT).show()
                        }
                }
            )
            MemoryCard(
                entries = memoryEntries,
                onForget = { app.memory.forget(it) },
                onClear = { app.memory.clear() }
            )
            ActionTraceCard(
                events = traceEvents,
                onCopySummary = {
                    val cm = context.getSystemService(ClipboardManager::class.java)
                    cm?.setPrimaryClip(ClipData.newPlainText("Skytaps Trace", ActionTraceBus.formatSummary()))
                    Toast.makeText(context, "Trace copied.", Toast.LENGTH_SHORT).show()
                },
                onClear = { ActionTraceBus.clear() }
            )
            Text("Permissions", fontSize = 18.sp, fontWeight = FontWeight.Bold)
            Permissions(access)
            Panel { UpdatePreference() }
            connection.disconnectPreviousLogin?.let { disconnect ->
                TextButton(onClick = disconnect, enabled = !connection.busy) {
                    Text("Disconnect previous ChatGPT login")
                }
            }
            OpenSourceLicenses()
        }
    }
    if (showCalibration) TapCalibrationDialog(onDismiss = { showCalibration = false })
}

@Composable
fun ModeSettings(connection: Connection) {
    Panel {
        ModeSelector(connection)
        HorizontalDivider(color = Edge)
        Spacer(Modifier.height(12.dp))
        if (connection.mode == Mode.SKYDIVE) SkydiveSettings(connection)
        else when (connection.provider) {
            Provider.LOCAL -> Body("Speech stays on this phone. Try “Open Clock” or “Go home”.")
            Provider.OPENAI, Provider.GEMINI -> ApiSettings(connection)
        }
        if (connection.busy) {
            LinearProgressIndicator(Modifier.fillMaxWidth().padding(top = 12.dp))
            TextButton(onClick = connection.cancel) { Text("Cancel") }
        }
        connection.message?.let { Text(it, color = Bad, modifier = Modifier.padding(vertical = 8.dp)) }
        Spacer(Modifier.height(8.dp))
    }
}

@Composable
private fun ApiSettings(connection: Connection) {
    val openAI = connection.provider == Provider.OPENAI
    val company = if (openAI) "OpenAI" else "Google"
    Body("$company receives live audio and visible screen labels. API charges apply.")
    if (connection.mode.gemini == GeminiVoice.DUPLEX)
        Body("Duplex listens while replying. Connected time, including silence, and reasoning can cost extra.")
    if (connection.mode.openAi == OpenAiVoice.LIVE)
        Body("Phone actions use a separate Responses model. Both models can incur charges.")
    ApiKey(connection)
    if (!openAI) {
        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth().padding(top = 8.dp)) {
            Text("Speak replies", Modifier.weight(1f), fontWeight = FontWeight.Medium)
            Switch(connection.speak, onCheckedChange = connection.setSpeak)
        }
        Text("Nimbus stays quiet during actions. Muting playback does not reduce audio charges.",
            color = Subtle, fontSize = 13.sp)
    }
    if (!openAI || connection.mode.openAi == OpenAiVoice.REALTIME) {
        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth().padding(top = 8.dp)) {
            Text("Share screen images", Modifier.weight(1f), fontWeight = FontWeight.Medium)
            Switch(connection.images, onCheckedChange = connection.shareImages)
        }
        Text("During live sessions only. Images can contain private information.",
            color = Subtle, fontSize = 13.sp)
        if (!openAI && connection.images) {
            Text("Visual planning", fontWeight = FontWeight.SemiBold, modifier = Modifier.padding(top = 12.dp))
            GeminiVision.entries.forEach { choice ->
                Row(Modifier.fillMaxWidth().heightIn(min = 44.dp).selectable(
                    selected = connection.vision == choice, enabled = !connection.busy,
                    onClick = { connection.setVision(choice) }
                ), verticalAlignment = Alignment.CenterVertically) {
                    RadioButton(selected = connection.vision == choice, onClick = null)
                    Spacer(Modifier.width(10.dp))
                    Text(choice.title, color = Ink, fontSize = 15.sp)
                }
            }
            Text("Computer Use sends eligible screenshots and commands to a separate Gemini model for complex tasks. Extra API charges apply.",
                color = Subtle, fontSize = 13.sp)
        }
    }
}

@Composable
internal fun ChatGptSignIn(signIn: () -> Unit) {
    Button(onClick = signIn, modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp),
        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 3.dp),
        shape = RoundedCornerShape(18.dp), colors = ButtonDefaults.buttonColors(containerColor = Color.Black)) {
        Glyph(R.drawable.ic_openai, Color.White, 48)
        Text(stringResource(R.string.skydive_sign_in), color = Color.White, fontSize = 16.sp,
            fontWeight = FontWeight.SemiBold, modifier = Modifier.padding(end = 12.dp))
    }
}

@Composable
internal fun ApiKey(connection: Connection) {
    if (connection.provider == Provider.GEMINI) {
        GeminiKeyPoolSection(connection)
        return
    }
    if (connection.configured) {
        TextButton(onClick = { connection.key(connection.provider, "") }, enabled = !connection.busy) { Text("Remove API key") }
    } else {
        val handler = LocalUriHandler.current
        val key = remember(connection.provider) { TextFieldState() }
        TextButton(onClick = { handler.openUri("https://platform.openai.com/api-keys") }) { Text("Get an API key") }
        OutlinedSecureTextField(key, enabled = !connection.busy,
            label = { Text("Your API key") }, modifier = Modifier.fillMaxWidth(),
            textObfuscationMode = TextObfuscationMode.Hidden, shape = RoundedCornerShape(14.dp))
        Text("Encrypted on this device", color = Subtle, fontSize = 13.sp, modifier = Modifier.padding(vertical = 9.dp))
        if (!connection.busy) Primary("Connect ${connection.provider.title}", enabled = key.text.isNotBlank(), icon = null) {
            connection.key(connection.provider, key.text.toString())
        }
    }
}

@Composable
private fun GeminiKeyPoolSection(connection: Connection) {
    val handler = LocalUriHandler.current
    var batchInput by remember { mutableStateOf("") }
    Column(verticalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
        Surface(shape = RoundedCornerShape(12.dp), color = Lilac) {
            Text(
                text = connection.geminiCapacity,
                color = Purple,
                fontSize = 13.sp,
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp)
            )
        }
        if (connection.geminiKeys.isNotEmpty()) {
            connection.geminiKeys.forEach { status ->
                val stateLabel = when {
                    status.invalid -> "Invalid"
                    status.coolingSeconds > 0 -> "Cooling ${status.coolingSeconds}s"
                    status.avgLatencyMs > 0 -> "${status.avgLatencyMs}ms"
                    else -> "Ready"
                }
                val stateColor = when {
                    status.invalid -> Bad
                    status.coolingSeconds > 0 -> Color(0xFFB45309)
                    else -> Color(0xFF0E8A6E)
                }
                Surface(shape = RoundedCornerShape(12.dp), color = Color(0xFFF6F7FB), modifier = Modifier.fillMaxWidth()) {
                    Column(Modifier.fillMaxWidth().padding(start = 12.dp, end = 4.dp, top = 6.dp, bottom = 6.dp)) {
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                            Column(Modifier.weight(1f)) {
                                Text(
                                    "${status.masked} · ${status.role.title}",
                                    fontSize = 14.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    color = Ink
                                )
                                val detail = buildString {
                                    append(stateLabel)
                                    append(" · ${status.rpm} RPM")
                                    if (status.failovers > 0) append(" · ${status.failovers} failover")
                                }
                                Text(detail, fontSize = 12.sp, color = stateColor)
                            }
                            Surface(
                                onClick = { connection.pinGeminiKeyRole(status.id, status.pinnedRole.next()) },
                                enabled = !connection.busy,
                                shape = RoundedCornerShape(10.dp),
                                color = if (status.pinnedRole.name == "AUTO") Color.White else Lilac,
                                modifier = Modifier.heightIn(min = 48.dp).padding(end = 2.dp).testTag("pin_role_${status.id.take(6)}")
                            ) {
                                Box(contentAlignment = Alignment.Center, modifier = Modifier.padding(horizontal = 10.dp)) {
                                    Text(
                                        status.pinnedRole.title,
                                        color = if (status.pinnedRole.name == "AUTO") Subtle else Purple,
                                        fontSize = 12.sp,
                                        fontWeight = FontWeight.SemiBold
                                    )
                                }
                            }
                            IconButton(
                                onClick = { connection.removeGeminiKey(status.id) },
                                enabled = !connection.busy
                            ) {
                                Glyph(R.drawable.ic_close, Subtle, 18, "Remove key ${status.masked}")
                            }
                        }
                        // Rolling 60s quota utilization indicator (relative to typical 15 RPM free-tier ceiling)
                        LinearProgressIndicator(
                            progress = { (status.rpm / 15f).coerceIn(0f, 1f) },
                            color = if (status.rpm >= 12) Color(0xFFB45309) else Purple,
                            trackColor = Edge,
                            modifier = Modifier.fillMaxWidth().padding(end = 8.dp, top = 2.dp).height(4.dp)
                        )
                    }
                }
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                TextButton(onClick = connection.testGeminiKeys, enabled = !connection.busy) {
                    Text("Test All")
                }
                TextButton(onClick = { connection.key(Provider.GEMINI, "") }, enabled = !connection.busy) {
                    Text("Clear all", color = Bad)
                }
            }
        }
        TextButton(onClick = { handler.openUri("https://aistudio.google.com/apikey") }) {
            Text("Get Gemini API keys")
        }
        OutlinedTextField(
            value = batchInput,
            onValueChange = { batchInput = it },
            enabled = !connection.busy,
            label = { Text(if (connection.geminiKeys.isEmpty()) "Paste 1 or more API keys" else "Add more keys (faster vision)") },
            placeholder = { Text("Paste one per line or comma-separated") },
            minLines = 2,
            maxLines = 4,
            shape = RoundedCornerShape(14.dp),
            modifier = Modifier.fillMaxWidth()
        )
        Text(
            "One key shares Voice + Vision. Extra keys enable concurrent vision workers, subject to your Gemini account quotas. A quota limit pauses requests across the key pool. Encrypted on this device.",
            color = Subtle, fontSize = 12.sp
        )
        if (!connection.busy) {
            Primary(
                if (connection.geminiKeys.isEmpty()) "Connect Gemini" else "Add Key(s)",
                enabled = batchInput.isNotBlank(),
                icon = null
            ) {
                val payload = batchInput
                batchInput = ""
                connection.addGeminiKeys(payload)
            }
        }
    }
}
