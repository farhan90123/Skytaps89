package io.github.himanshujain112.skytaps.control

import android.accessibilityservice.AccessibilityService
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.media.AudioManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.KeyEvent
import android.view.accessibility.AccessibilityNodeInfo
import io.github.himanshujain112.skytaps.chat.UserNotice
import io.github.himanshujain112.skytaps.skydive.KeyChord
import io.github.himanshujain112.skytaps.skydive.Outcome
import io.github.himanshujain112.skytaps.skydive.Typist
import kotlin.math.roundToInt

/** Local device controls and rich text/clipboard actions that strictly skip password editors. */
internal class DeviceHub(private val service: AccessibilityService) {
    private val typist = Typist(service)
    private var torchEnabled = false

    fun volume(value: String): String {
        val audio = service.getSystemService(AudioManager::class.java)
            ?: throw UserNotice("Audio controls are unavailable.")
        val cmd = value.trim().lowercase()
        val stream = AudioManager.STREAM_MUSIC
        val max = audio.getStreamMaxVolume(stream).coerceAtLeast(1)
        when {
            cmd in setOf("up", "louder", "increase", "+") ->
                audio.adjustStreamVolume(stream, AudioManager.ADJUST_RAISE, AudioManager.FLAG_SHOW_UI)
            cmd in setOf("down", "quieter", "lower", "decrease", "-") ->
                audio.adjustStreamVolume(stream, AudioManager.ADJUST_LOWER, AudioManager.FLAG_SHOW_UI)
            cmd in setOf("mute", "silent", "off") ->
                audio.adjustStreamVolume(stream, AudioManager.ADJUST_MUTE, AudioManager.FLAG_SHOW_UI)
            cmd in setOf("unmute", "on") ->
                audio.adjustStreamVolume(stream, AudioManager.ADJUST_UNMUTE, AudioManager.FLAG_SHOW_UI)
            else -> {
                val pct = cmd.removeSuffix("%").toIntOrNull()?.coerceIn(0, 100)
                    ?: throw UserNotice("Use volume up, down, mute, unmute, or 0–100.")
                val level = ((pct / 100f) * max).roundToInt().coerceIn(0, max)
                audio.setStreamVolume(stream, level, AudioManager.FLAG_SHOW_UI)
                return "Volume set to $pct%."
            }
        }
        val currentPct = (audio.getStreamVolume(stream) * 100f / max).roundToInt()
        return "Volume is now $currentPct%."
    }

    fun brightness(value: String): String {
        if (!Settings.System.canWrite(service)) {
            val intent = Intent(Settings.ACTION_MANAGE_WRITE_SETTINGS, Uri.parse("package:${service.packageName}"))
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            runCatching { service.startActivity(intent) }
            throw UserNotice("Grant “Modify system settings” once to adjust brightness.")
        }
        val resolver = service.contentResolver
        val current = runCatching {
            Settings.System.getInt(resolver, Settings.System.SCREEN_BRIGHTNESS)
        }.getOrDefault(128).coerceIn(1, 255)
        val cmd = value.trim().lowercase()
        val target = when (cmd) {
            "up", "brighter", "increase", "+" -> (current + 45).coerceIn(1, 255)
            "down", "dimmer", "lower", "decrease", "-" -> (current - 45).coerceIn(1, 255)
            "max", "full", "high" -> 255
            "min", "low", "dim" -> 15
            else -> {
                val pct = cmd.removeSuffix("%").toIntOrNull()?.coerceIn(1, 100)
                    ?: throw UserNotice("Use brightness up, down, or 1–100.")
                (pct * 255f / 100f).roundToInt().coerceIn(1, 255)
            }
        }
        Settings.System.putInt(resolver, Settings.System.SCREEN_BRIGHTNESS_MODE, Settings.System.SCREEN_BRIGHTNESS_MODE_MANUAL)
        Settings.System.putInt(resolver, Settings.System.SCREEN_BRIGHTNESS, target)
        val pct = (target * 100f / 255f).roundToInt()
        return "Brightness set to $pct%."
    }

    fun flashlight(value: String): String {
        val manager = service.getSystemService(CameraManager::class.java)
            ?: throw UserNotice("Flashlight is unavailable.")
        val cameraId = manager.cameraIdList.firstOrNull { id ->
            val chars = manager.getCameraCharacteristics(id)
            chars.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true &&
                chars.get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_BACK
        } ?: manager.cameraIdList.firstOrNull { id ->
            manager.getCameraCharacteristics(id).get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
        } ?: throw UserNotice("No flashlight found on this device.")
        val cmd = value.trim().lowercase()
        val desired = when (cmd) {
            "on", "enable", "true" -> true
            "off", "disable", "false" -> false
            "toggle", "" -> !torchEnabled
            else -> !torchEnabled
        }
        return try {
            manager.setTorchMode(cameraId, desired)
            torchEnabled = desired
            if (desired) "Flashlight turned on." else "Flashlight turned off."
        } catch (_: Exception) {
            throw UserNotice("Couldn’t switch the flashlight right now.")
        }
    }

    fun media(value: String): String {
        val audio = service.getSystemService(AudioManager::class.java)
            ?: throw UserNotice("Media controls are unavailable.")
        val keyCode = when (value.trim().lowercase().replace(' ', '_')) {
            "play", "resume" -> KeyEvent.KEYCODE_MEDIA_PLAY
            "pause" -> KeyEvent.KEYCODE_MEDIA_PAUSE
            "play_pause", "toggle" -> KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE
            "next", "skip", "forward" -> KeyEvent.KEYCODE_MEDIA_NEXT
            "previous", "prev", "back" -> KeyEvent.KEYCODE_MEDIA_PREVIOUS
            "stop" -> KeyEvent.KEYCODE_MEDIA_STOP
            else -> throw UserNotice("Use media play, pause, play_pause, next, or previous.")
        }
        audio.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, keyCode))
        audio.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_UP, keyCode))
        return "Media: ${value.trim().lowercase()}."
    }

    fun readClipboard(): String {
        val cm = service.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
            ?: throw UserNotice("Clipboard is unavailable.")
        val text = cm.primaryClip?.getItemAt(0)?.coerceToText(service)?.toString().orEmpty()
        return text.take(1500)
    }

    fun writeClipboard(text: String) {
        val cm = service.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return
        cm.setPrimaryClip(ClipData.newPlainText("SkyTaps", text))
    }

    fun editCommand(kind: Kind, node: AccessibilityNodeInfo? = null, text: String = ""): String {
        if (node?.isPassword == true) throw UserNotice("Password fields must be handled by hand.")
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val conn = Typist.connection as? Typist.Connection
            val editor = conn?.editor
            if (conn != null && conn.currentInputStarted && editor != null && Typist.sensitive(editor.inputType)) {
                throw UserNotice("Password fields must be handled by hand.")
            }
        }
        val ok = when (kind) {
            Kind.COPY -> typist.key(KeyChord("c", ctrl = true)) == Outcome.DONE ||
                node?.performAction(AccessibilityNodeInfo.ACTION_COPY) == true
            Kind.PASTE -> typist.key(KeyChord("v", ctrl = true)) == Outcome.DONE ||
                node?.performAction(AccessibilityNodeInfo.ACTION_PASTE) == true
            Kind.SELECT_ALL -> typist.key(KeyChord("a", ctrl = true)) == Outcome.DONE ||
                (node != null && node.performAction(AccessibilityNodeInfo.ACTION_SET_SELECTION, Bundle().apply {
                    val len = if (node.isShowingHintText) 0 else node.text?.length ?: 0
                    putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, 0)
                    putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, len)
                }))
            Kind.UNDO -> typist.key(KeyChord("z", ctrl = true)) == Outcome.DONE
            Kind.PRESS_ENTER -> typist.key(KeyChord("enter")) == Outcome.DONE ||
                node?.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id) == true
            Kind.CLEAR_TEXT -> {
                if (node != null) {
                    node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, Bundle().apply {
                        putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, "")
                    })
                } else {
                    typist.key(KeyChord("a", ctrl = true)) == Outcome.DONE &&
                        typist.key(KeyChord("backspace")) == Outcome.DONE
                }
            }
            Kind.APPEND_TEXT -> {
                if (node != null) {
                    val existing = if (node.isShowingHintText) "" else node.text?.toString().orEmpty()
                    val combined = if (existing.isEmpty()) text else "$existing$text"
                    node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, Bundle().apply {
                        putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, combined)
                    }) || typist.type(text) == Outcome.DONE
                } else typist.type(text) == Outcome.DONE
            }
            else -> false
        }
        if (!ok) throw UserNotice("Couldn’t perform ${kind.name.lowercase().replace('_', ' ')} here.")
        return when (kind) {
            Kind.COPY -> "Copied."
            Kind.PASTE -> "Pasted."
            Kind.SELECT_ALL -> "Selected all."
            Kind.UNDO -> "Undid last edit."
            Kind.PRESS_ENTER -> "Pressed Enter."
            Kind.CLEAR_TEXT -> "Cleared field."
            Kind.APPEND_TEXT -> "Appended text."
            else -> "Done."
        }
    }
}
