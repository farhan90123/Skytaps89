package io.github.himanshujain112.skytaps.intelligence

import android.content.Context
import androidx.core.content.edit
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

enum class AgentPreset(
    val title: String,
    val subtitle: String,
    val watchCadenceMs: Int,
    val zoomMode: ZoomRefineMode,
    val tapSettleMs: Int,
    val jpegQuality: Int,
    val cursorTrail: Boolean,
    val snapHalo: Boolean,
    val persistentDock: Boolean
) {
    TURBO("Turbo", "Fastest taps & watching", 550, ZoomRefineMode.OFF, 280, 58, true, true, true),
    BALANCED("Balanced", "Fast & self-correcting", 900, ZoomRefineMode.AUTO, 420, 68, true, true, true),
    PRECISION("Precision", "Always zoom-refines taps", 1200, ZoomRefineMode.ALWAYS, 650, 82, true, true, true)
}

enum class ZoomRefineMode(val title: String) {
    AUTO("Auto"),
    ALWAYS("Always"),
    OFF("Off")
}

data class AgentTuning(
    val preset: AgentPreset = AgentPreset.BALANCED,
    val watchCadenceMs: Int = AgentPreset.BALANCED.watchCadenceMs,
    val zoomMode: ZoomRefineMode = AgentPreset.BALANCED.zoomMode,
    val tapSettleMs: Int = AgentPreset.BALANCED.tapSettleMs,
    val jpegQuality: Int = AgentPreset.BALANCED.jpegQuality,
    val cursorTrail: Boolean = true,
    val snapHalo: Boolean = true,
    val persistentDock: Boolean = true
) {
    fun clamped(): AgentTuning = copy(
        watchCadenceMs = watchCadenceMs.coerceIn(400, 3000),
        tapSettleMs = tapSettleMs.coerceIn(150, 1200),
        jpegQuality = jpegQuality.coerceIn(50, 90)
    )

    companion object {
        fun fromPreset(preset: AgentPreset): AgentTuning = AgentTuning(
            preset = preset,
            watchCadenceMs = preset.watchCadenceMs,
            zoomMode = preset.zoomMode,
            tapSettleMs = preset.tapSettleMs,
            jpegQuality = preset.jpegQuality,
            cursorTrail = preset.cursorTrail,
            snapHalo = preset.snapHalo,
            persistentDock = preset.persistentDock
        )
    }
}

/** Local persistent tuning store read live by VisionWatch, ScreenFrames, ActionCursor, and PhoneToolExecutor. */
class AgentSettings(context: Context) {
    private val prefs = context.getSharedPreferences("agent_tuning", Context.MODE_PRIVATE)
    private val state = MutableStateFlow(load())
    val tuning: StateFlow<AgentTuning> = state.asStateFlow()

    val current: AgentTuning get() = state.value

    private fun load(): AgentTuning {
        val presetName = prefs.getString("preset", AgentPreset.BALANCED.name)
        val preset = AgentPreset.entries.firstOrNull { it.name == presetName } ?: AgentPreset.BALANCED
        val zoomName = prefs.getString("zoom", preset.zoomMode.name)
        val zoom = ZoomRefineMode.entries.firstOrNull { it.name == zoomName } ?: preset.zoomMode
        return AgentTuning(
            preset = preset,
            watchCadenceMs = prefs.getInt("watch_cadence", preset.watchCadenceMs),
            zoomMode = zoom,
            tapSettleMs = prefs.getInt("tap_settle", preset.tapSettleMs),
            jpegQuality = prefs.getInt("jpeg_quality", preset.jpegQuality),
            cursorTrail = prefs.getBoolean("cursor_trail", true),
            snapHalo = prefs.getBoolean("snap_halo", true),
            persistentDock = prefs.getBoolean("persistent_dock", true)
        ).clamped()
    }

    fun applyPreset(preset: AgentPreset) = save(AgentTuning.fromPreset(preset))

    fun update(transform: (AgentTuning) -> AgentTuning) = save(transform(state.value).clamped())

    private fun save(next: AgentTuning) {
        state.value = next
        prefs.edit {
            putString("preset", next.preset.name)
            putInt("watch_cadence", next.watchCadenceMs)
            putString("zoom", next.zoomMode.name)
            putInt("tap_settle", next.tapSettleMs)
            putInt("jpeg_quality", next.jpegQuality)
            putBoolean("cursor_trail", next.cursorTrail)
            putBoolean("snap_halo", next.snapHalo)
            putBoolean("persistent_dock", next.persistentDock)
        }
    }
}
