package io.github.himanshujain112.skytaps

import android.Manifest.permission.RECORD_AUDIO
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager.PERMISSION_GRANTED
import android.os.Build
import android.os.Bundle
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.view.WindowCompat
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.launch
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextOverflow
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.himanshujain112.skytaps.control.SpeechHints
import io.github.himanshujain112.skytaps.control.PhoneService
import io.github.himanshujain112.skytaps.intelligence.ActionTraceBus
import io.github.himanshujain112.skytaps.intelligence.TraceStatus
import io.github.himanshujain112.skytaps.ui.*

class CommandActivity : ComponentActivity() {
    companion object {
        fun intent(context: Context, voice: Boolean, fromHome: Boolean = false) =
            Intent(context, CommandActivity::class.java)
                .putExtra("voice", voice).putExtra("home", fromHome)
                .apply { if (!fromHome) addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) }
    }

    private var draft by mutableStateOf("")
    private var listening by mutableStateOf(false)
    private var error by mutableStateOf<String?>(null)
    private var speech: SpeechRecognizer? = null
    private var submitted = false
    private val fromHome get() = intent.getBooleanExtra("home", false)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        WindowCompat.getInsetsController(window, window.decorView).isAppearanceLightStatusBars = false
        val voice = intent.getBooleanExtra("voice", false)
        setContent {
            SkyTheme {
                Box(Modifier.fillMaxSize().background(Ink.copy(alpha = .45f)).safeDrawingPadding().imePadding(),
                    contentAlignment = Alignment.BottomCenter) {
                    Surface(Modifier.widthIn(max = 520.dp).fillMaxWidth(),
                        shape = RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp)) {
                        Composer(voice)
                    }
                }
            }
        }
    }

    @Composable
    private fun Composer(voice: Boolean) {
        val focus = remember { FocusRequester() }
        val app = application as Skytaps
        val provider by app.planner.selected.collectAsStateWithLifecycle()
        val keyStatuses by app.gemini.keyStatuses.collectAsStateWithLifecycle()
        val routines by app.routines.routines.collectAsStateWithLifecycle()
        val recent by app.routines.recentCommands.collectAsStateWithLifecycle()
        val trace by ActionTraceBus.events.collectAsStateWithLifecycle()
        val healthyKeys = keyStatuses.count { it.healthy }
        val tuning by app.settings.tuning.collectAsStateWithLifecycle()

        LaunchedEffect(Unit) {
            if (voice) listen() else focus.requestFocus()
        }
        Column(Modifier.verticalScroll(rememberScrollState()).padding(24.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(if (listening) "Listening…" else "Your command", Modifier.weight(1f),
                    fontWeight = FontWeight.Bold, fontSize = 23.sp)
                IconButton(onClick = { finish() }) { Glyph(R.drawable.ic_close, Ink, label = "Cancel") }
            }

            // Live status pill
            val statusText = when (provider) {
                Provider.LOCAL -> "On-device · ${tuning.preset.title}"
                Provider.OPENAI -> "OpenAI · ${tuning.preset.title}"
                Provider.GEMINI -> if (keyStatuses.isEmpty()) "Gemini · No keys" else "Gemini · $healthyKeys/${keyStatuses.size} keys · ${tuning.preset.title}"
            }
            Surface(
                shape = RoundedCornerShape(999.dp),
                color = Lilac,
                modifier = Modifier.padding(top = 4.dp, bottom = 10.dp)
            ) {
                Row(
                    Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Box(Modifier.size(7.dp).clip(CircleShape).background(if (healthyKeys > 0 || provider != Provider.GEMINI) Good else Bad))
                    Text(statusText, fontSize = 12.sp, fontWeight = FontWeight.SemiBold, color = Purple)
                }
            }

            Body(when (provider) {
                Provider.LOCAL -> "Try “Open Clock”, “Go back”, “Scroll down” or “Tap Alarm”."
                Provider.OPENAI -> "Using the OpenAI API. Tasks can share visible screen labels with OpenAI."
                Provider.GEMINI -> "Using Gemini multi-key routing. Vision, OCR, shapes, pinch, memory & routines ready."
            })

            // Quick Routine chips
            if (routines.isNotEmpty()) {
                Spacer(Modifier.height(10.dp))
                Text("Quick routines", fontSize = 12.sp, fontWeight = FontWeight.SemiBold, color = Subtle)
                Row(
                    Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(top = 4.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    routines.take(6).forEach { routine ->
                        Surface(
                            onClick = {
                                val service = PhoneService.current.value
                                if (service == null) {
                                    error = "Enable Skytaps in Accessibility settings first."
                                } else {
                                    submitted = true
                                    if (fromHome) moveTaskToBack(true)
                                    finish()
                                    service.runSavedRoutine(routine)
                                }
                            },
                            shape = RoundedCornerShape(12.dp),
                            color = Mist,
                            border = BorderStroke(1.dp, Edge),
                            modifier = Modifier.heightIn(min = 48.dp).testTag("cmd_routine_${routine.id.take(6)}")
                        ) {
                            Box(contentAlignment = Alignment.Center, modifier = Modifier.padding(horizontal = 12.dp)) {
                                Text(routine.name, fontSize = 13.sp, fontWeight = FontWeight.SemiBold, color = Purple, maxLines = 1)
                            }
                        }
                    }
                }
            }

            // Recent command chips
            if (recent.isNotEmpty()) {
                Spacer(Modifier.height(10.dp))
                Text("Recent", fontSize = 12.sp, fontWeight = FontWeight.SemiBold, color = Subtle)
                Row(
                    Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(top = 4.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    recent.take(5).forEach { cmd ->
                        Surface(
                            onClick = { draft = cmd.take(600) },
                            shape = RoundedCornerShape(12.dp),
                            color = Color.White,
                            border = BorderStroke(1.dp, Edge),
                            modifier = Modifier.heightIn(min = 48.dp)
                        ) {
                            Box(contentAlignment = Alignment.Center, modifier = Modifier.padding(horizontal = 12.dp)) {
                                Text(cmd, fontSize = 12.sp, color = Ink, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.widthIn(max = 180.dp))
                            }
                        }
                    }
                }
            }

            Spacer(Modifier.height(14.dp))
            OutlinedTextField(
                value = draft, onValueChange = { draft = it.take(600) }, readOnly = listening,
                placeholder = { Text("What should I do?") }, shape = RoundedCornerShape(18.dp),
                modifier = Modifier.fillMaxWidth().focusRequester(focus).testTag("command_input"), maxLines = 5,
                trailingIcon = {
                    IconButton(onClick = { if (listening) speech?.stopListening() else listen() }) {
                        if (listening) Glyph(R.drawable.ic_stop, Bad, label = "Finish speaking")
                        else Glyph(R.drawable.ic_mic, label = "Speak")
                    }
                }
            )

            // Live streaming step chips from ActionTraceBus
            if (trace.isNotEmpty()) {
                Spacer(Modifier.height(10.dp))
                Row(
                    Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    trace.take(4).forEach { event ->
                        val dotColor = when (event.status) {
                            TraceStatus.OK -> Good
                            TraceStatus.RETRY, TraceStatus.WARN -> Color(0xFFB45309)
                            TraceStatus.FAIL -> Bad
                        }
                        Surface(shape = RoundedCornerShape(10.dp), color = Mist, border = BorderStroke(1.dp, Edge)) {
                            Row(
                                Modifier.padding(horizontal = 8.dp, vertical = 5.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(5.dp)
                            ) {
                                Box(Modifier.size(6.dp).clip(CircleShape).background(dotColor))
                                Text(event.title, fontSize = 11.sp, color = Subtle, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.widthIn(max = 140.dp))
                            }
                        }
                    }
                }
            }

            error?.let { Text(it, color = Bad, modifier = Modifier.padding(top = 10.dp)) }
            Spacer(Modifier.height(16.dp))
            Primary("Run command", !listening && draft.isNotBlank(), R.drawable.ic_up) {
                val service = PhoneService.current.value
                if (service == null) {
                    error = "Enable Skytaps in Accessibility settings first."
                } else {
                    submitted = true
                    if (fromHome) moveTaskToBack(true)
                    finish()
                    service.runCommand(draft.trim())
                }
            }
        }
    }

    private fun listen() {
        if (checkSelfPermission(RECORD_AUDIO) != PERMISSION_GRANTED) {
            error = "Allow microphone access in Skytaps, or type your command."
            return
        }
        if (!SpeechRecognizer.isRecognitionAvailable(this)) {
            error = "No speech service found. You can type instead."
            return
        }
        stopVoice()
        error = null
        listening = true
        try {
            val onDevice = Build.VERSION.SDK_INT >= 31 && SpeechRecognizer.isOnDeviceRecognitionAvailable(this)
            val recognizer = if (Build.VERSION.SDK_INT >= 31 && onDevice)
                SpeechRecognizer.createOnDeviceSpeechRecognizer(this)
            else SpeechRecognizer.createSpeechRecognizer(this)
            speech = recognizer
            var hints = SpeechHints(emptyList())
            recognizer.setRecognitionListener(object : RecognitionListener {
                override fun onResults(results: Bundle) {
                    if (speech !== recognizer) return
                    val text = hints.draft(results.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION).orEmpty())
                    if (text.isNullOrBlank()) error = "No speech detected. Try again." else draft = text.take(600)
                    stopVoice()
                }
                override fun onError(code: Int) {
                    if (speech !== recognizer) return
                    error = "Couldn’t hear a command. Try the mic again or type."
                    stopVoice()
                }
                override fun onReadyForSpeech(params: Bundle?) = Unit
                override fun onBeginningOfSpeech() = Unit
                override fun onRmsChanged(rmsdB: Float) = Unit
                override fun onBufferReceived(buffer: ByteArray?) = Unit
                override fun onEndOfSpeech() = Unit
                override fun onPartialResults(partialResults: Bundle?) = Unit
                override fun onEvent(eventType: Int, params: Bundle?) = Unit
            })
            lifecycleScope.launch {
                hints = PhoneService.current.value?.speechHints() ?: hints
                if (speech !== recognizer) return@launch
                val request = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
                    .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                    .putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 5)
                if (Build.VERSION.SDK_INT >= 33) {
                    request.putStringArrayListExtra(RecognizerIntent.EXTRA_BIASING_STRINGS, hints.phrases(onDevice))
                    request.putExtra(RecognizerIntent.EXTRA_ENABLE_BIASING_DEVICE_CONTEXT, true)
                }
                try {
                    recognizer.startListening(request)
                } catch (_: RuntimeException) {
                    stopVoice()
                    error = "Speech input is unavailable. You can type instead."
                }
            }
        } catch (_: RuntimeException) {
            stopVoice()
            error = "Speech input is unavailable. You can type instead."
        }
    }

    private fun stopVoice() {
        val previous = speech
        speech = null
        previous?.destroy()
        listening = false
    }

    override fun onStop() {
        stopVoice()
        super.onStop()
        if (!isChangingConfigurations && !fromHome && !submitted) PhoneService.current.value?.showControls()
        if (!isChangingConfigurations && !isFinishing) finish()
    }
}
