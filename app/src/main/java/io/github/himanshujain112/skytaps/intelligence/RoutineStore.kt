package io.github.himanshujain112.skytaps.intelligence

import android.content.Context
import androidx.core.content.edit
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

data class RoutineStep(
    val action: String,
    val argsJson: String = "{}",
    val fallbackGoal: String = ""
) {
    fun toArgs(): JSONObject = runCatching { JSONObject(argsJson) }.getOrDefault(JSONObject())

    fun toJson(): JSONObject = JSONObject()
        .put("action", action)
        .put("args", toArgs())
        .put("fallbackGoal", fallbackGoal)

    companion object {
        fun fromJson(obj: JSONObject): RoutineStep? {
            val action = obj.optString("action").trim()
            if (action.isEmpty()) return null
            val args = obj.optJSONObject("args")?.toString() ?: "{}"
            return RoutineStep(action, args, obj.optString("fallbackGoal").trim())
        }
    }
}

data class SavedRoutine(
    val id: String,
    val name: String,
    val voiceTrigger: String = "",
    val steps: List<RoutineStep>,
    val createdAtMs: Long = System.currentTimeMillis(),
    val runCount: Int = 0,
    val lastOutcome: String = ""
)

/**
 * Local persistent library of saved multi-step routines/macros with optional voice triggers,
 * plus recent typed/spoken command chips for the upgraded Command Bar.
 */
class RoutineStore(context: Context? = null, private val clock: () -> Long = System::currentTimeMillis) {
    private val prefs = context?.getSharedPreferences("agent_routines", Context.MODE_PRIVATE)
    private val list = mutableListOf<SavedRoutine>()
    private val routinesFlow = MutableStateFlow<List<SavedRoutine>>(emptyList())
    val routines: StateFlow<List<SavedRoutine>> = routinesFlow.asStateFlow()

    private val recent = ArrayDeque<String>()
    private val recentFlow = MutableStateFlow<List<String>>(emptyList())
    val recentCommands: StateFlow<List<String>> = recentFlow.asStateFlow()

    // Ephemeral record of the most recent multi-step sequence so "Save Last Task" works instantly.
    private val lastExecuted = mutableListOf<RoutineStep>()

    init {
        load()
    }

    @Synchronized
    fun recordExecutedStep(action: String, args: JSONObject, fallbackGoal: String = "") {
        if (action in setOf("observe", "read_clipboard", "read_screen_text", "recall", "run_routine", "save_routine")) return
        val copy = JSONObject(args.toString()).apply {
            remove("revision")
            put("action", action)
        }
        lastExecuted.add(RoutineStep(action, copy.toString(), fallbackGoal))
        while (lastExecuted.size > 24) lastExecuted.removeAt(0)
    }

    @Synchronized
    fun clearLastExecuted() {
        lastExecuted.clear()
    }

    @Synchronized
    fun lastExecutedSnapshot(): List<RoutineStep> = lastExecuted.toList()

    @Synchronized
    fun recordCommand(command: String) {
        val clean = command.trim().take(240)
        if (clean.isEmpty()) return
        recent.removeAll { it.equals(clean, ignoreCase = true) }
        recent.addFirst(clean)
        while (recent.size > MAX_RECENT) recent.removeLast()
        recentFlow.value = recent.toList()
        prefs?.edit {
            putString("recent", JSONArray(recent.toList()).toString())
        }
    }

    @Synchronized
    fun save(name: String, steps: List<RoutineStep>, voiceTrigger: String = ""): SavedRoutine {
        val cleanName = name.trim().take(48)
        require(cleanName.isNotEmpty()) { "Routine name is required." }
        require(steps.isNotEmpty()) { "Add at least one step to save a routine." }
        val existingIdx = list.indexOfFirst { it.name.equals(cleanName, ignoreCase = true) }
        val routine = SavedRoutine(
            id = if (existingIdx >= 0) list[existingIdx].id else UUID.randomUUID().toString(),
            name = cleanName,
            voiceTrigger = voiceTrigger.trim().take(64),
            steps = steps.take(30),
            createdAtMs = clock(),
            runCount = if (existingIdx >= 0) list[existingIdx].runCount else 0,
            lastOutcome = if (existingIdx >= 0) list[existingIdx].lastOutcome else ""
        )
        if (existingIdx >= 0) list[existingIdx] = routine else list.add(0, routine)
        while (list.size > MAX_ROUTINES) list.removeAt(list.lastIndex)
        persistRoutines()
        return routine
    }

    @Synchronized
    fun saveLastExecuted(name: String, voiceTrigger: String = ""): SavedRoutine =
        save(name, lastExecuted.toList(), voiceTrigger)

    @Synchronized
    fun remove(id: String): Boolean {
        val removed = list.removeAll { it.id == id }
        if (removed) persistRoutines()
        return removed
    }

    @Synchronized
    fun markRan(id: String, outcome: String) {
        val idx = list.indexOfFirst { it.id == id }
        if (idx < 0) return
        val r = list[idx]
        list[idx] = r.copy(runCount = r.runCount + 1, lastOutcome = outcome.take(80))
        persistRoutines()
    }

    @Synchronized
    fun find(query: String): SavedRoutine? {
        val clean = query.trim().lowercase()
        if (clean.isEmpty()) return null
        return list.firstOrNull { it.id == query }
            ?: list.firstOrNull { it.name.lowercase() == clean }
            ?: list.firstOrNull { it.voiceTrigger.isNotBlank() && it.voiceTrigger.lowercase() == clean }
            ?: list.firstOrNull {
                it.name.lowercase().contains(clean) ||
                    (it.voiceTrigger.isNotBlank() && clean.contains(it.voiceTrigger.lowercase()))
            }
    }

    private fun load() {
        val raw = prefs?.getString("routines", null)
        if (!raw.isNullOrBlank()) {
            val arr = runCatching { JSONArray(raw) }.getOrNull()
            if (arr != null) {
                for (i in 0 until arr.length()) {
                    val obj = arr.optJSONObject(i) ?: continue
                    val stepsArr = obj.optJSONArray("steps") ?: continue
                    val steps = (0 until stepsArr.length()).mapNotNull { j ->
                        stepsArr.optJSONObject(j)?.let(RoutineStep::fromJson)
                    }
                    val name = obj.optString("name").trim()
                    if (name.isNotEmpty() && steps.isNotEmpty()) {
                        list.add(
                            SavedRoutine(
                                id = obj.optString("id").ifBlank { UUID.randomUUID().toString() },
                                name = name,
                                voiceTrigger = obj.optString("voiceTrigger"),
                                steps = steps,
                                createdAtMs = obj.optLong("createdAtMs", clock()),
                                runCount = obj.optInt("runCount", 0),
                                lastOutcome = obj.optString("lastOutcome")
                            )
                        )
                    }
                }
            }
        }
        routinesFlow.value = list.toList()

        val recentRaw = prefs?.getString("recent", null)
        if (!recentRaw.isNullOrBlank()) {
            val arr = runCatching { JSONArray(recentRaw) }.getOrNull()
            if (arr != null) {
                for (i in 0 until arr.length()) {
                    val cmd = arr.optString(i).trim()
                    if (cmd.isNotEmpty()) recent.addLast(cmd)
                }
            }
        }
        recentFlow.value = recent.toList()
    }

    private fun persistRoutines() {
        routinesFlow.value = list.toList()
        val arr = JSONArray()
        list.forEach { r ->
            val stepsArr = JSONArray()
            r.steps.forEach { stepsArr.put(it.toJson()) }
            arr.put(
                JSONObject()
                    .put("id", r.id)
                    .put("name", r.name)
                    .put("voiceTrigger", r.voiceTrigger)
                    .put("steps", stepsArr)
                    .put("createdAtMs", r.createdAtMs)
                    .put("runCount", r.runCount)
                    .put("lastOutcome", r.lastOutcome)
            )
        }
        prefs?.edit { putString("routines", arr.toString()) }
    }

    companion object {
        private const val MAX_ROUTINES = 25
        private const val MAX_RECENT = 10
    }
}
