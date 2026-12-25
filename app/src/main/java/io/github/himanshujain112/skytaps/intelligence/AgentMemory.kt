package io.github.himanshujain112.skytaps.intelligence

import android.content.Context
import androidx.core.content.edit
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject

data class MemoryEntry(
    val key: String,
    val value: String,
    val sourceApp: String = "",
    val updatedAtMs: Long = System.currentTimeMillis()
)

/**
 * Cross-app working memory scratchpad so the agent can remember prices, numbers,
 * links, or notes in one app and paste/use them in another. Strictly blocks passwords/OTPs/cards.
 */
class AgentMemory(context: Context? = null, private val clock: () -> Long = System::currentTimeMillis) {
    private val prefs = context?.getSharedPreferences("agent_memory", Context.MODE_PRIVATE)
    private val map = linkedMapOf<String, MemoryEntry>()
    private val flow = MutableStateFlow<List<MemoryEntry>>(emptyList())
    val entries: StateFlow<List<MemoryEntry>> = flow.asStateFlow()

    init {
        load()
    }

    @Synchronized
    fun remember(rawKey: String, rawValue: String, sourceApp: String = ""): MemoryEntry {
        val key = rawKey.trim().take(64)
        val value = rawValue.trim().take(1200)
        require(key.isNotEmpty()) { "Memory key cannot be empty." }
        require(value.isNotEmpty()) { "Memory value cannot be empty." }
        require(!looksSensitive(key, value)) { "Cannot store passwords, OTPs, PINs, or payment credentials in memory." }

        val entry = MemoryEntry(key = key, value = value, sourceApp = sourceApp.take(80), updatedAtMs = clock())
        map[key.lowercase()] = entry
        while (map.size > MAX_ENTRIES) {
            val firstKey = map.keys.first()
            map.remove(firstKey)
        }
        persist()
        return entry
    }

    @Synchronized
    fun recall(rawKey: String = ""): List<MemoryEntry> {
        val query = rawKey.trim().lowercase()
        if (query.isEmpty()) return map.values.toList().reversed()
        val exact = map[query]
        if (exact != null) return listOf(exact)
        return map.values.filter {
            it.key.lowercase().contains(query) || it.value.lowercase().contains(query)
        }.reversed()
    }

    @Synchronized
    fun forget(rawKey: String): Boolean {
        val removed = map.remove(rawKey.trim().lowercase()) != null
        if (removed) persist()
        return removed
    }

    @Synchronized
    fun clear() {
        map.clear()
        persist()
    }

    @Synchronized
    fun asJson(query: String = ""): JSONArray {
        val arr = JSONArray()
        recall(query).forEach { e ->
            arr.put(JSONObject().put("key", e.key).put("value", e.value).put("sourceApp", e.sourceApp))
        }
        return arr
    }

    private fun load() {
        val raw = prefs?.getString("items", null) ?: return
        val arr = runCatching { JSONArray(raw) }.getOrNull() ?: return
        for (i in 0 until arr.length()) {
            val obj = arr.optJSONObject(i) ?: continue
            val k = obj.optString("key").trim()
            val v = obj.optString("value").trim()
            if (k.isNotEmpty() && v.isNotEmpty() && !looksSensitive(k, v)) {
                map[k.lowercase()] = MemoryEntry(k, v, obj.optString("sourceApp"), obj.optLong("updatedAtMs", clock()))
            }
        }
        flow.value = map.values.toList().reversed()
    }

    private fun persist() {
        val list = map.values.toList()
        flow.value = list.reversed()
        val arr = JSONArray()
        list.forEach { e ->
            arr.put(
                JSONObject()
                    .put("key", e.key)
                    .put("value", e.value)
                    .put("sourceApp", e.sourceApp)
                    .put("updatedAtMs", e.updatedAtMs)
            )
        }
        prefs?.edit { putString("items", arr.toString()) }
    }

    companion object {
        private const val MAX_ENTRIES = 32
        private val sensitiveTerm = Regex(
            """(?:^|[^a-z])(?:pass[-_ ]?(?:word|code|phrase)|m?pin|otp|one[-_ ]time|cvv|cvc|card[-_ ]?number|seed[-_ ]?phrase|api[-_ ]?key|secret[-_ ]?key)(?:$|[^a-z])""",
            RegexOption.IGNORE_CASE
        )

        fun looksSensitive(key: String, value: String): Boolean =
            sensitiveTerm.containsMatchIn(key) || sensitiveTerm.containsMatchIn(value.take(120))
    }
}
