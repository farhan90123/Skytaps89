package io.github.himanshujain112.skytaps.gemini

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class GeminiKeyPoolTest {

    private val k1 = "AIzaSyKeyOne000000001"
    private val k2 = "AIzaSyKeyTwo000000002"
    private val k3 = "AIzaSyKeyThree0000003"
    private val k4 = "AIzaSyKeyFour00000004"
    private val k5 = "AIzaSyKeyFive00000005"

    @Test
    fun migratesLegacySingleKeyJsonAndRoundTripsPoolJson() {
        val pool = GeminiKeyPool()
        pool.loadFromJson(JSONObject().put("key", k1))
        assertEquals(1, pool.size())
        assertEquals(k1, pool.pickVoiceKey()?.second)

        pool.addKeys(listOf(k2, k3))
        val serialized = pool.toJson()

        val restored = GeminiKeyPool()
        restored.loadFromJson(serialized)
        assertEquals(3, restored.size())
        assertEquals(2, restored.visionWorkerCount())
        assertEquals(pool.allEntries().map { it.second }, restored.allEntries().map { it.second })
    }

    @Test
    fun parsesBatchKeysDeduplicatesAndFiltersInvalid() {
        val raw = """
            $k1, $k2
            $k1; short
            $k3   $k2
        """.trimIndent()
        val parsed = GeminiKeyPool.parseBatchKeys(raw)
        assertEquals(listOf(k1, k2, "short", k3), parsed)

        val pool = GeminiKeyPool()
        assertEquals(3, pool.addKeys(parsed))
        assertEquals(0, pool.addKeys(listOf(k1, "tiny", "has space in key value 123")))
        assertEquals(3, pool.size())
    }

    @Test
    fun fiveKeyPoolReservesVoiceAndRotatesFourVisionWorkers() {
        val pool = GeminiKeyPool()
        assertEquals(5, pool.addKeys(listOf(k1, k2, k3, k4, k5)))
        assertEquals(4, pool.visionWorkerCount())

        val voice = pool.pickVoiceKey()
        assertEquals(k1, voice?.second)

        val visionPicks = (1..8).map { pool.pickVisionKey(preferNonVoice = true)?.second }
        assertFalse(visionPicks.contains(k1))
        assertEquals(listOf(k2, k3, k4, k5, k2, k3, k4, k5), visionPicks)

        val statuses = pool.statuses()
        assertEquals(1, statuses.count { it.role == KeyRole.VOICE })
        assertEquals(4, statuses.count { it.role == KeyRole.VISION })
        assertEquals("••••0001", statuses.first().masked)
    }

    @Test
    fun watchPinnedKeysStillKeepOneKeyReservedForVoice() {
        val pool = GeminiKeyPool()
        pool.addKeys(listOf(k1, k2, k3, k4, k5))
        pool.allEntries().forEach { (id, _) -> pool.setPinnedRole(id, PinnedRole.WATCH) }

        assertEquals(4, pool.visionWorkerCount())
        assertEquals(k1, pool.pickVoiceKey()?.second)
        val visionPicks = (1..8).map { pool.pickWatchKey()?.second }
        assertFalse(visionPicks.contains(k1))
        assertEquals(listOf(k2, k3, k4, k5, k2, k3, k4, k5), visionPicks)
    }

    @Test
    fun singleKeyPoolSharesVoiceAndVision() {
        val pool = GeminiKeyPool()
        pool.addKeys(listOf(k1))
        assertEquals(1, pool.visionWorkerCount())
        assertEquals(k1, pool.pickVoiceKey()?.second)
        assertEquals(k1, pool.pickVisionKey(preferNonVoice = true)?.second)
        assertEquals("1 key · Shared Voice + Vision", pool.capacityLabel())
    }

    @Test
    fun voiceKeyFailsOverWhenCoolingOrInvalid() {
        var now = 1_000L
        val pool = GeminiKeyPool { now }
        pool.addKeys(listOf(k1, k2, k3))

        val id1 = pool.allEntries()[0].first
        val id2 = pool.allEntries()[1].first
        pool.recordFailure(id1, 429)
        assertEquals(k2, pool.pickVoiceKey()?.second)

        pool.recordFailure(id2, 403)
        assertEquals(k3, pool.pickVoiceKey()?.second)

        val st2 = pool.statuses().first { it.id == id2 }
        assertTrue(st2.invalid)
        assertFalse(st2.healthy)

        // After cooldown expires, k1 returns as voice primary while k2 stays invalid.
        now += 5_000L
        assertEquals(k1, pool.pickVoiceKey()?.second)
    }

    @Test
    fun rateLimitBackoffRemainsSharedUntilCooldownExpires() {
        var now = 10_000L
        val pool = GeminiKeyPool { now }
        pool.addKeys(listOf(k1))
        val id1 = pool.allEntries().first().first

        pool.recordFailure(id1, 429) // 4s
        assertEquals(4, pool.statuses().first().coolingSeconds)
        assertFalse(pool.statuses().first().healthy)

        pool.recordFailure(id1, 503) // 8s
        assertEquals(8, pool.statuses().first().coolingSeconds)

        pool.recordFailure(id1, 429) // 16s
        assertEquals(16, pool.statuses().first().coolingSeconds)

        pool.recordFailure(id1, 429) // 32s
        assertEquals(32, pool.statuses().first().coolingSeconds)

        pool.recordFailure(id1, 429) // 60s cap
        pool.recordFailure(id1, 429) // still capped at 60s
        assertEquals(60, pool.statuses().first().coolingSeconds)

        pool.recordSuccess(id1, 900L)
        val recovered = pool.statuses().first()
        assertFalse(recovered.healthy)
        assertEquals(60, recovered.coolingSeconds)
        assertEquals(900, recovered.avgLatencyMs)
        assertEquals(1, recovered.successes)
        now += 60_000L
        assertTrue(pool.statuses().first().healthy)
    }

    @Test
    fun rateLimitCooldownAppliesToTheWholeConfiguredPool() {
        var now = 10_000L
        val pool = GeminiKeyPool { now }
        pool.addKeys(listOf(k1, k2, k3))
        val first = pool.allEntries()[0].first

        pool.recordFailure(first, 429)

        assertEquals(4_000L, pool.rateLimitCooldownRemainingMs())
        assertEquals(4_000L, pool.minCooldownRemainingMs())
        assertTrue(pool.statuses().all { !it.healthy && it.coolingSeconds == 4 })
        assertEquals(k2, pool.pickVoiceKey()?.second)

        now += 4_000L
        assertEquals(0L, pool.rateLimitCooldownRemainingMs())
        assertTrue(pool.statuses().all { it.healthy })
    }

    @Test
    fun authErrorsMarkKeyInvalidAndExcludeFromVision() {
        val pool = GeminiKeyPool()
        pool.addKeys(listOf(k1, k2))
        val id1 = pool.allEntries()[0].first
        val id2 = pool.allEntries()[1].first
        pool.recordFailure(id1, 401)
        assertTrue(pool.statuses().first { it.id == id1 }.invalid)
        assertEquals(k2, pool.pickVisionKey()?.second)

        pool.recordFailure(id2, 403)
        assertNull(pool.pickVisionKey())
    }

    @Test
    fun emaLatencyStaggerCadenceAndCapacityLabel() {
        val pool = GeminiKeyPool()
        assertEquals("No Gemini API keys added", pool.capacityLabel())
        pool.addKeys(listOf(k1, k2, k3, k4, k5))
        val id2 = pool.allEntries()[1].first
        pool.recordSuccess(id2, 2_000L)
        pool.recordSuccess(id2, 4_000L)
        // EMA: 2000 * 0.65 + 4000 * 0.35 = 2700
        assertEquals(2_700, pool.statuses().first { it.id == id2 }.avgLatencyMs)
        assertEquals(2_700, pool.averageVisionLatencyMs())
        assertEquals(675L, GeminiKeyPool.staggerIntervalMs(4, 2_700))
        assertEquals(450L, GeminiKeyPool.staggerIntervalMs(4, 600))
        assertEquals(2_500L, GeminiKeyPool.staggerIntervalMs(1, 5_000))
        assertTrue(pool.capacityLabel().contains("5 keys · 1 Voice + 4 Watch"))
    }

    @Test
    fun removeAndClearUpdatePool() {
        val pool = GeminiKeyPool()
        pool.addKeys(listOf(k1, k2))
        val id1 = pool.allEntries().first().first
        assertTrue(pool.removeKey(id1))
        assertFalse(pool.removeKey("missing-id"))
        assertEquals(1, pool.size())
        assertNotNull(pool.pickVoiceKey())

        pool.clear()
        assertTrue(pool.isEmpty())
        assertNull(pool.pickVoiceKey())
    }

    @Test
    fun nextVoiceKeyRotatesAndComputesMinCooldown() {
        var now = 5_000L
        val pool = GeminiKeyPool { now }
        pool.addKeys(listOf(k1, k2, k3))
        assertEquals(0L, pool.minCooldownRemainingMs())

        val first = pool.pickNextVoiceKey(emptySet())!!.second
        assertEquals(k1, first)
        val second = pool.pickNextVoiceKey(setOf(k1))!!.second
        assertEquals(k2, second)
        val third = pool.pickNextVoiceKey(setOf(k1, k2))!!.second
        assertEquals(k3, third)

        // Cooling all keys reports the shortest remaining cooldown.
        val ids = pool.allEntries().map { it.first }
        pool.recordFailure(ids[0], 429) // 4s
        pool.recordFailure(ids[1], 429) // 4s
        pool.recordFailure(ids[2], 429) // 4s
        assertEquals(16_000L, pool.minCooldownRemainingMs())
        now += 1_500L
        assertEquals(14_500L, pool.minCooldownRemainingMs())
        now += 3_000L
        assertEquals(11_500L, pool.minCooldownRemainingMs())
    }

    @Test
    fun pinnedRolesPersistAndFastLanePrefersLowestLatencyAndPinnedKey() {
        var now = 100_000L
        val pool = GeminiKeyPool { now }
        pool.addKeys(listOf(k1, k2, k3, k4))
        val ids = pool.allEntries().map { it.first }

        pool.setPinnedRole(ids[0], PinnedRole.VOICE)
        pool.setPinnedRole(ids[1], PinnedRole.FAST_TAP)
        pool.setPinnedRole(ids[2], PinnedRole.WATCH)
        pool.setPinnedRole(ids[3], PinnedRole.AUTO)

        // Latency routing among unpinned keys vs explicit FAST_TAP pin
        pool.recordSuccess(ids[1], 1200L)
        pool.recordSuccess(ids[3], 600L)
        assertEquals(k2, pool.pickFastVisionKey()?.second)
        assertEquals(k3, pool.pickWatchKey()?.second)

        // Soft failover when pinned FAST_TAP cools down
        pool.recordFailure(ids[1], 429)
        pool.recordFailover(ids[1])
        assertEquals(k4, pool.pickFastVisionKey()?.second)

        // Round-trip persistence preserves pinned roles
        val json = pool.toJson()
        val restored = GeminiKeyPool { now }
        restored.loadFromJson(json)
        assertEquals(PinnedRole.VOICE, restored.statuses()[0].pinnedRole)
        assertEquals(PinnedRole.FAST_TAP, restored.statuses()[1].pinnedRole)
        assertEquals(PinnedRole.WATCH, restored.statuses()[2].pinnedRole)

        // Rolling 60s RPM counts expire after 60s
        assertTrue(pool.statuses()[1].rpm >= 1)
        assertEquals(1, pool.statuses()[1].failovers)
        now += 61_000L
        assertEquals(0, pool.statuses()[1].rpm)
    }
}
