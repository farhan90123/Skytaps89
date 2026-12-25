package io.github.himanshujain112.skytaps.intelligence

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class IntelligenceTest {

    @Test
    fun agentTuningPresetsAndClamping() {
        val turbo = AgentTuning.fromPreset(AgentPreset.TURBO)
        assertEquals(ZoomRefineMode.OFF, turbo.zoomMode)
        val precision = AgentTuning.fromPreset(AgentPreset.PRECISION)
        assertEquals(ZoomRefineMode.ALWAYS, precision.zoomMode)

        val clamped = AgentTuning(watchCadenceMs = 50, tapSettleMs = 9999, jpegQuality = 10).clamped()
        assertEquals(400, clamped.watchCadenceMs)
        assertEquals(1200, clamped.tapSettleMs)
        assertEquals(50, clamped.jpegQuality)
    }

    @Test
    fun agentMemoryCrudAndSensitiveBlocking() {
        var now = 1_000L
        val memory = AgentMemory(context = null) { now }
        memory.remember("hotel price", "$149 per night", "com.example.travel")
        now += 500L
        memory.remember("flight code", "AI-204", "com.example.mail")

        assertEquals(2, memory.recall().size)
        assertEquals("flight code", memory.recall().first().key)
        assertEquals("$149 per night", memory.recall("hotel").single().value)
        assertTrue(memory.asJson("AI-204").length() == 1)

        assertTrue(memory.forget("hotel price"))
        assertFalse(memory.forget("missing"))
        assertEquals(1, memory.recall().size)

        listOf(
            "password" to "hunter2",
            "bank_otp" to "123456",
            "note" to "my cvv is 999",
            "pin" to "0000"
        ).forEach { (k, v) ->
            var rejected = false
            try {
                memory.remember(k, v)
            } catch (_: IllegalArgumentException) {
                rejected = true
            }
            assertTrue("Expected sensitive block for $k=$v", rejected)
        }
    }

    @Test
    fun routineStoreRecordsSavesFindsAndDeduplicatesRecent() {
        val store = RoutineStore(context = null)
        store.recordCommand("Open Maps")
        store.recordCommand("Set alarm 07:00")
        store.recordCommand("open maps")
        assertEquals(listOf("open maps", "Set alarm 07:00"), store.recentCommands.value)

        store.recordExecutedStep("observe", JSONObject(), "") // ignored
        store.recordExecutedStep("open_settings", JSONObject().put("setting", "wifi"), "wifi settings")
        store.recordExecutedStep("brightness", JSONObject().put("value", "80"), "")
        assertEquals(2, store.lastExecutedSnapshot().size)

        val saved = store.saveLastExecuted("Morning Prep", voiceTrigger = "good morning")
        assertNotNull(store.find("morning prep"))
        assertNotNull(store.find("Good Morning"))
        assertNotNull(store.find("please run good morning now"))
        assertEquals(2, saved.steps.size)

        store.markRan(saved.id, "OK")
        assertEquals(1, store.routines.value.first().runCount)
        assertEquals("OK", store.routines.value.first().lastOutcome)

        assertTrue(store.remove(saved.id))
        assertTrue(store.routines.value.isEmpty())
    }

    @Test
    fun actionTraceBusTracksMetricsAndCapsBuffer() {
        ActionTraceBus.clear()
        ActionTraceBus.record(TraceCategory.TAP, "Tap Install", latencyMs = 300, status = TraceStatus.OK)
        ActionTraceBus.record(TraceCategory.TAP, "Tap Confirm", latencyMs = 500, status = TraceStatus.RETRY)
        ActionTraceBus.record(TraceCategory.KEY, "429 rotating", status = TraceStatus.RETRY, keyRole = "Fast")
        ActionTraceBus.record(TraceCategory.OCR, "OCR read", latencyMs = 420, status = TraceStatus.OK)

        val m = ActionTraceBus.metrics.value
        assertEquals(3, m.totalActions)
        assertEquals(2, m.tapCount)
        assertEquals(1, m.visionCount)
        assertEquals(2, m.retries)
        assertEquals(1, m.failovers)
        assertTrue(m.avgTapLatencyMs in 300..500)
        assertEquals(100, m.successRatePct)

        assertTrue(ActionTraceBus.formatSummary().contains("Tap Install"))

        repeat(200) { i ->
            ActionTraceBus.record(TraceCategory.GESTURE, "Step $i")
        }
        assertEquals(150, ActionTraceBus.events.value.size)
        ActionTraceBus.clear()
    }
}
