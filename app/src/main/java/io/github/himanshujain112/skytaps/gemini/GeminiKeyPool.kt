package io.github.himanshujain112.skytaps.gemini

import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID
import kotlin.math.min

enum class KeyRole(val title: String) {
    VOICE("Voice"),
    VISION("Vision")
}

enum class PinnedRole(val title: String) {
    AUTO("Auto"),
    VOICE("Voice"),
    FAST_TAP("Fast Tap"),
    WATCH("Watch");

    fun next(): PinnedRole {
        val list = entries
        return list[(ordinal + 1) % list.size]
    }
}

data class KeyStatus(
    val id: String,
    val masked: String,
    val role: KeyRole,
    val healthy: Boolean,
    val coolingSeconds: Int,
    val invalid: Boolean,
    val avgLatencyMs: Int,
    val successes: Int,
    val errors: Int,
    val pinnedRole: PinnedRole = PinnedRole.AUTO,
    val rpm: Int = 0,
    val failovers: Int = 0
)

/**
 * Thread-safe, pure-Kotlin multi-API-key pool with:
 * - Auto latency routing + manual role pinning (Auto, Voice, Fast Tap, Watch)
 * - 1 dedicated primary voice key (with failover for invalid keys; quota cooldown is shared)
 * - Fastest-key lane for urgent taps/OCR/planning & round-robin watch lane for background screen watching
 * - Rolling 60s RPM counter, failover counter, exponential backoff cooldowns, and EMA latency tracking
 */
class GeminiKeyPool(private val clock: () -> Long = System::currentTimeMillis) {
    private class Entry(
        val id: String,
        val key: String,
        var pinnedRole: PinnedRole = PinnedRole.AUTO,
        var avgLatencyMs: Double = 0.0,
        var successes: Int = 0,
        var errors: Int = 0,
        var failovers: Int = 0,
        var consecutiveRateLimits: Int = 0,
        var cooldownUntilMs: Long = 0L,
        var invalid: Boolean = false,
        var lastUsedMs: Long = 0L,
        val requestTimestamps: ArrayDeque<Long> = ArrayDeque()
    )

    private val entries = mutableListOf<Entry>()
    private var visionCursor = 0
    private var consecutiveAccountRateLimits = 0
    private var accountRateLimitUntilMs = 0L

    private fun pruneRpm(entry: Entry, now: Long) {
        val cutoff = now - 60_000L
        while (entry.requestTimestamps.isNotEmpty() && entry.requestTimestamps.first() < cutoff) {
            entry.requestTimestamps.removeFirst()
        }
    }

    private fun markUsed(entry: Entry, now: Long) {
        entry.lastUsedMs = now
        pruneRpm(entry, now)
        entry.requestTimestamps.addLast(now)
    }

    @Synchronized
    fun loadFromJson(json: JSONObject) {
        entries.clear()
        consecutiveAccountRateLimits = 0
        accountRateLimitUntilMs = 0L
        val array = json.optJSONArray("keys")
        if (array != null) {
            val seen = HashSet<String>()
            for (i in 0 until array.length()) {
                val obj = array.optJSONObject(i) ?: continue
                val key = obj.optString("key").trim()
                if (isValidFormat(key) && seen.add(key)) {
                    val roleName = obj.optString("pinnedRole", PinnedRole.AUTO.name)
                    val pinned = PinnedRole.entries.firstOrNull { it.name == roleName } ?: PinnedRole.AUTO
                    entries.add(
                        Entry(
                            id = obj.optString("id").ifBlank { UUID.randomUUID().toString() },
                            key = key,
                            pinnedRole = pinned
                        )
                    )
                }
            }
        } else {
            // Migrate legacy single-key storage seamlessly.
            val single = (json.opt("key") as? String)?.trim().orEmpty()
            if (isValidFormat(single)) entries.add(Entry(UUID.randomUUID().toString(), single))
        }
        visionCursor = 0
    }

    @Synchronized
    fun toJson(): JSONObject {
        val array = JSONArray()
        for (entry in entries) {
            array.put(
                JSONObject()
                    .put("id", entry.id)
                    .put("key", entry.key)
                    .put("pinnedRole", entry.pinnedRole.name)
            )
        }
        return JSONObject().put("keys", array)
    }

    @Synchronized
    fun setPinnedRole(id: String, role: PinnedRole): Boolean {
        val entry = entries.firstOrNull { it.id == id } ?: return false
        entry.pinnedRole = role
        return true
    }

    @Synchronized
    fun size(): Int = entries.size

    @Synchronized
    fun isEmpty(): Boolean = entries.isEmpty()

    @Synchronized
    fun visionWorkerCount(): Int = when {
        entries.isEmpty() -> 0
        entries.size == 1 -> 1
        else -> {
            val now = clock()
            val voiceId = resolveVoiceEntry(now)?.id
            val watchPinned = entries.count {
                it.id != voiceId && it.pinnedRole == PinnedRole.WATCH && !it.invalid
            }
            if (watchPinned > 0) watchPinned else {
                val nonVoice = entries.filter {
                    it.id != voiceId && it.pinnedRole != PinnedRole.FAST_TAP && !it.invalid
                }.ifEmpty {
                    entries.filter { it.id != voiceId && !it.invalid }
                }
                nonVoice.size.takeIf { it > 0 } ?: 1
            }
        }
    }

    @Synchronized
    fun allEntries(): List<Pair<String, String>> = entries.map { it.id to it.key }

    @Synchronized
    fun addKeys(rawKeys: List<String>): Int {
        val existing = entries.map { it.key }.toMutableSet()
        var added = 0
        for (raw in rawKeys) {
            val clean = raw.trim()
            if (isValidFormat(clean) && existing.add(clean)) {
                entries.add(Entry(UUID.randomUUID().toString(), clean))
                added++
            }
        }
        return added
    }

    @Synchronized
    fun removeKey(id: String): Boolean {
        val removed = entries.removeAll { it.id == id }
        if (entries.isEmpty()) {
            visionCursor = 0
            consecutiveAccountRateLimits = 0
            accountRateLimitUntilMs = 0L
        }
        return removed
    }

    @Synchronized
    fun clear() {
        entries.clear()
        visionCursor = 0
        consecutiveAccountRateLimits = 0
        accountRateLimitUntilMs = 0L
    }

    private fun resolveVoiceEntry(now: Long): Entry? =
        entries.firstOrNull { it.pinnedRole == PinnedRole.VOICE && !it.invalid && it.cooldownUntilMs <= now }
            ?: entries.firstOrNull { !it.invalid && it.cooldownUntilMs <= now && it.pinnedRole == PinnedRole.AUTO }
            ?: entries.firstOrNull { !it.invalid && it.cooldownUntilMs <= now }
            ?: entries.firstOrNull { it.pinnedRole == PinnedRole.VOICE && !it.invalid }
            ?: entries.firstOrNull { !it.invalid }
            ?: entries.firstOrNull()

    @Synchronized
    fun pickVoiceKey(): Pair<String, String>? = pickNextVoiceKey(emptySet())

    @Synchronized
    fun pickNextVoiceKey(excludeKeys: Set<String>): Pair<String, String>? {
        if (entries.isEmpty()) return null
        val now = clock()
        val chosen =
            entries.firstOrNull { it.pinnedRole == PinnedRole.VOICE && !it.invalid && it.cooldownUntilMs <= now && it.key !in excludeKeys }
                ?: entries.firstOrNull { !it.invalid && it.cooldownUntilMs <= now && it.key !in excludeKeys }
                ?: entries.firstOrNull { !it.invalid && it.key !in excludeKeys }
                ?: entries.firstOrNull { !it.invalid && it.cooldownUntilMs <= now }
                ?: entries.firstOrNull { !it.invalid }
                ?: entries.first()
        markUsed(chosen, now)
        return chosen.id to chosen.key
    }

    @Synchronized
    fun minCooldownRemainingMs(): Long {
        if (entries.isEmpty()) return rateLimitCooldownRemainingMs()
        val now = clock()
        val active = entries.filter { !it.invalid }
        if (active.isEmpty()) return rateLimitCooldownRemainingMs()
        val keyCooldown = if (active.any { it.cooldownUntilMs <= now }) 0L
            else active.minOf { (it.cooldownUntilMs - now).coerceAtLeast(0L) }
        return maxOf(keyCooldown, rateLimitCooldownRemainingMs())
    }

    @Synchronized
    fun rateLimitCooldownRemainingMs(): Long =
        (accountRateLimitUntilMs - clock()).coerceAtLeast(0L)

    @Synchronized
    fun recordAccountRateLimit() {
        consecutiveAccountRateLimits++
        val backoffMs = min(60_000L, 4_000L * (1L shl (consecutiveAccountRateLimits - 1).coerceAtMost(4)))
        accountRateLimitUntilMs = maxOf(accountRateLimitUntilMs, clock() + backoffMs)
    }

    /** Urgent lane: prefers FAST_TAP-pinned healthy keys, then lowest measured latency (avoiding VOICE when N > 1). */
    @Synchronized
    fun pickFastVisionKey(preferNonVoice: Boolean = true, excludeIds: Set<String> = emptySet()): Pair<String, String>? {
        if (entries.isEmpty()) return null
        val now = clock()
        val voiceId = resolveVoiceEntry(now)?.id

        fun healthy(predicate: (Entry) -> Boolean) =
            entries.filter { !it.invalid && it.cooldownUntilMs <= now && it.id !in excludeIds && predicate(it) }

        val pinnedFast = healthy { it.pinnedRole == PinnedRole.FAST_TAP }
        val autoNonVoice = if (preferNonVoice && entries.size > 1) {
            healthy { it.id != voiceId && it.pinnedRole != PinnedRole.WATCH }
        } else emptyList()
        val anyNonVoice = if (preferNonVoice && entries.size > 1) healthy { it.id != voiceId } else emptyList()
        val anyHealthy = healthy { true }
        val fallbackAnyHealthy = entries.filter { !it.invalid && it.cooldownUntilMs <= now }
        val fallbackValid = entries.filter { !it.invalid && it.id !in excludeIds }.ifEmpty { entries.filter { !it.invalid } }

        val pool = when {
            pinnedFast.isNotEmpty() -> pinnedFast
            autoNonVoice.isNotEmpty() -> autoNonVoice
            anyNonVoice.isNotEmpty() -> anyNonVoice
            anyHealthy.isNotEmpty() -> anyHealthy
            fallbackAnyHealthy.isNotEmpty() -> fallbackAnyHealthy
            fallbackValid.isNotEmpty() -> fallbackValid
            else -> return null
        }

        // Favor measured fastest latency; among unmeasured keys spread by least-recently-used.
        val picked = pool.minWithOrNull(
            compareBy<Entry>(
                { if (it.avgLatencyMs > 0.0) 0 else 1 },
                { if (it.avgLatencyMs > 0.0) it.avgLatencyMs else Double.MAX_VALUE },
                { it.lastUsedMs }
            )
        ) ?: return null
        markUsed(picked, now)
        return picked.id to picked.key
    }

    /** Background watch lane: round-robins across WATCH-pinned keys, then AUTO non-voice keys. */
    @Synchronized
    fun pickWatchKey(preferNonVoice: Boolean = true): Pair<String, String>? {
        if (entries.isEmpty()) return null
        val now = clock()
        val voiceId = resolveVoiceEntry(now)?.id

        val nonVoiceEntries = entries.filter { it.id != voiceId && !it.invalid }
        val pinnedWatch = nonVoiceEntries.filter {
            it.pinnedRole == PinnedRole.WATCH && it.cooldownUntilMs <= now
        }
        val nonVoice = if (preferNonVoice && entries.size > 1) {
            nonVoiceEntries.filter { it.pinnedRole != PinnedRole.FAST_TAP && it.cooldownUntilMs <= now }
                .ifEmpty { nonVoiceEntries.filter { it.cooldownUntilMs <= now } }
        } else emptyList()
        val anyHealthy = nonVoiceEntries.filter { it.cooldownUntilMs <= now }
        val anyValid = entries.filter { !it.invalid }

        val candidates = when {
            pinnedWatch.isNotEmpty() -> pinnedWatch
            nonVoice.isNotEmpty() -> nonVoice
            anyHealthy.isNotEmpty() -> anyHealthy
            nonVoiceEntries.isNotEmpty() -> nonVoiceEntries
            anyValid.isNotEmpty() -> anyValid
            else -> return null
        }
        val idx = (visionCursor++).mod(candidates.size)
        val picked = candidates[idx]
        markUsed(picked, now)
        return picked.id to picked.key
    }

    @Synchronized
    fun pickVisionKey(preferNonVoice: Boolean = true): Pair<String, String>? =
        pickWatchKey(preferNonVoice)

    @Synchronized
    fun recordSuccess(id: String, latencyMs: Long) {
        val entry = entries.firstOrNull { it.id == id } ?: return
        entry.successes++
        entry.consecutiveRateLimits = 0
        consecutiveAccountRateLimits = 0
        entry.cooldownUntilMs = 0L
        entry.invalid = false
        val sample = latencyMs.coerceAtLeast(1L).toDouble()
        entry.avgLatencyMs = if (entry.avgLatencyMs == 0.0) sample else entry.avgLatencyMs * 0.65 + sample * 0.35
    }

    @Synchronized
    fun recordFailover(id: String) {
        entries.firstOrNull { it.id == id }?.let { it.failovers++ }
    }

    @Synchronized
    fun recordFailure(id: String, httpCode: Int?) {
        val entry = entries.firstOrNull { it.id == id } ?: return
        entry.errors++
        val now = clock()
        when (httpCode) {
            401, 403 -> entry.invalid = true
            429 -> {
                recordAccountRateLimit()
                entry.consecutiveRateLimits++
                entry.cooldownUntilMs = now + min(60_000L, 4_000L * (1L shl (entry.consecutiveRateLimits - 1).coerceAtMost(4)))
            }
            503 -> {
                entry.consecutiveRateLimits++
                val backoffMs = min(60_000L, 4_000L * (1L shl (entry.consecutiveRateLimits - 1).coerceAtMost(4)))
                entry.cooldownUntilMs = now + backoffMs
            }
            else -> {
                if (httpCode != null && httpCode >= 500) {
                    entry.cooldownUntilMs = now + 3_000L
                }
            }
        }
    }

    @Synchronized
    fun statuses(): List<KeyStatus> {
        val now = clock()
        val voiceId = resolveVoiceEntry(now)?.id
        return entries.map { entry ->
            pruneRpm(entry, now)
            val remaining = ((maxOf(entry.cooldownUntilMs, accountRateLimitUntilMs) - now).coerceAtLeast(0L) + 999L) / 1000L
            KeyStatus(
                id = entry.id,
                masked = maskKey(entry.key),
                role = if (entry.id == voiceId) KeyRole.VOICE else KeyRole.VISION,
                healthy = !entry.invalid && entry.cooldownUntilMs <= now && accountRateLimitUntilMs <= now,
                coolingSeconds = remaining.toInt(),
                invalid = entry.invalid,
                avgLatencyMs = entry.avgLatencyMs.toInt(),
                successes = entry.successes,
                errors = entry.errors,
                pinnedRole = entry.pinnedRole,
                rpm = entry.requestTimestamps.size,
                failovers = entry.failovers
            )
        }
    }

    @Synchronized
    fun averageVisionLatencyMs(): Int {
        val measured = entries.filter { it.avgLatencyMs > 0.0 }
        if (measured.isEmpty()) return 3200
        return measured.map { it.avgLatencyMs }.average().toInt().coerceAtLeast(400)
    }

    @Synchronized
    fun capacityLabel(): String {
        val n = entries.size
        return when {
            n == 0 -> "No Gemini API keys added"
            n == 1 -> "1 key · Shared Voice + Vision"
            else -> {
                val workers = visionWorkerCount()
                val cadenceSec = (staggerIntervalMs(workers, averageVisionLatencyMs()) / 1000.0)
                "$n keys · 1 Voice + $workers Watch (~${"%.1f".format(cadenceSec)}s updates)"
            }
        }
    }

    companion object {
        fun isValidFormat(key: String): Boolean =
            key.length >= 16 && key.none { it !in '!'..'~' }

        fun maskKey(key: String): String =
            if (key.length <= 6) "••••" else "••••${key.takeLast(4)}"

        fun parseBatchKeys(raw: String): List<String> =
            raw.split(Regex("[\\s,;]+"))
                .map { it.trim() }
                .filter { it.isNotEmpty() }
                .distinct()

        fun staggerIntervalMs(workerCount: Int, avgLatencyMs: Int): Long {
            if (workerCount <= 0) return 2_000L
            val estimate = avgLatencyMs.coerceIn(600, 6_000) / workerCount
            return estimate.toLong().coerceIn(450L, 2_500L)
        }
    }
}
