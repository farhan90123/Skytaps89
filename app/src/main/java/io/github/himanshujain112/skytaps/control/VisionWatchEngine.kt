package io.github.himanshujain112.skytaps.control

import android.app.KeyguardManager
import io.github.himanshujain112.skytaps.Skytaps
import io.github.himanshujain112.skytaps.gemini.GeminiKeyPool
import io.github.himanshujain112.skytaps.intelligence.ActionTraceBus
import io.github.himanshujain112.skytaps.intelligence.TraceCategory
import io.github.himanshujain112.skytaps.intelligence.TraceStatus
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject

internal data class CachedVisualTarget(
    val label: String,
    val nx: Int,
    val ny: Int,
    val point: ScreenPoint
)

internal data class SceneSnapshot(
    val timestampMs: Long,
    val windowId: Int?,
    val app: String,
    val frameHash: Long,
    val summary: String,
    val targets: List<CachedVisualTarget>,
    val viewport: Box
) {
    fun findBestTarget(goal: String): CachedVisualTarget? {
        val clean = goal.trim().lowercase().replace(Regex("[^a-z0-9]+"), " ").trim()
        if (clean.isEmpty()) return null
        val exact = targets.firstOrNull {
            it.label.lowercase().replace(Regex("[^a-z0-9]+"), " ").trim() == clean
        }
        if (exact != null) return exact
        val tokens = clean.split(' ').filter { it.length >= 2 }.toSet()
        if (tokens.isEmpty()) return null
        return targets.mapNotNull { candidate ->
            val labelTokens = candidate.label.lowercase().replace(Regex("[^a-z0-9]+"), " ").split(' ')
                .filter { it.length >= 2 }.toSet()
            val overlap = tokens.intersect(labelTokens).size
            val substringBonus = if (candidate.label.contains(clean, ignoreCase = true) ||
                clean.contains(candidate.label, ignoreCase = true)
            ) 2 else 0
            val score = overlap + substringBonus
            if (score > 0) score to candidate else null
        }.maxByOrNull { it.first }?.second
    }

    fun toJsonSummary(): JSONObject {
        val arr = JSONArray()
        targets.take(12).forEach { t ->
            arr.put(JSONObject().put("label", t.label).put("x", t.nx).put("y", t.ny))
        }
        return JSONObject()
            .put("summary", summary)
            .put("ageMs", (System.currentTimeMillis() - timestampMs).coerceAtLeast(0L))
            .put("targets", arr)
    }
}

/**
 * Staggered parallel live screen-watch engine.
 * With 5 API keys (1 voice + 4 vision workers), workers launch at staggered offsets
 * (e.g. t=0s, t=0.8s, t=1.6s, t=2.4s) to keep a fresh ~1 update/sec live vision map in memory.
 * With 1 key, gracefully runs 1 change-gated worker.
 */
internal class VisionWatchEngine(private val service: PhoneService) {
    private val gemini get() = (service.application as Skytaps).gemini
    private val settings get() = (service.application as Skytaps).settings
    private val snapshotFlow = MutableStateFlow<SceneSnapshot?>(null)
    val latest: StateFlow<SceneSnapshot?> = snapshotFlow.asStateFlow()

    private var job: Job? = null
    @Volatile private var lastCapturedHash: Long? = null
    @Volatile private var lastCapturedWindow: Int? = null
    @Volatile private var lastSentTimestamp = 0L

    fun start(scope: CoroutineScope) {
        stop()
        val workerCount = gemini.visionWorkerCount().coerceIn(0, 6)
        if (workerCount == 0) return
        val intervalMs = GeminiKeyPool.staggerIntervalMs(workerCount, gemini.averageVisionLatencyMs())
        job = scope.launch(Dispatchers.Default) {
            for (workerId in 0 until workerCount) {
                launch {
                    // Phase-offset each worker so completions arrive evenly like a live video feed.
                    delay(workerId * intervalMs)
                    workerLoop(workerId, workerCount)
                }
            }
        }
    }

    fun stop() {
        job?.cancel()
        job = null
        snapshotFlow.value = null
        lastCapturedHash = null
        lastCapturedWindow = null
        lastSentTimestamp = 0L
    }

    fun latestFresh(maxAgeMs: Long = 1800L, windowId: Int? = null): SceneSnapshot? {
        val current = snapshotFlow.value ?: return null
        if (System.currentTimeMillis() - current.timestampMs > maxAgeMs) return null
        if (windowId != null && current.windowId != null && current.windowId != windowId) return null
        return current
    }

    private suspend fun workerLoop(workerId: Int, workerCount: Int) {
        while (currentCoroutineContext().isActive) {
            val userCadence = settings.current.watchCadenceMs.toLong()
            val dynamicCycle = GeminiKeyPool.staggerIntervalMs(workerCount, gemini.averageVisionLatencyMs())
                .times(workerCount.coerceAtLeast(1))
            val cycleMs = maxOf(userCadence, dynamicCycle / workerCount.coerceAtLeast(1))
                .times(workerCount.coerceAtLeast(1))
                .coerceIn(700L, 7_500L)
            val tickStart = System.currentTimeMillis()
            try {
                if (canWatchNow()) {
                    val windowId = service.rootInActiveWindow?.windowId
                    val app = service.rootInActiveWindow?.packageName?.toString().orEmpty()
                    val captured = withContext(Dispatchers.Main.immediate) {
                        service.captureFrameWithHash(windowId)
                    }
                    if (captured != null) {
                        val (frame, hash) = captured
                        val age = System.currentTimeMillis() - lastSentTimestamp
                        val changed = windowId != lastCapturedWindow ||
                            DisplayCalibration.isScreenChanged(lastCapturedHash, hash, threshold = 3)
                        if (changed || age > 4_500L) {
                            lastCapturedHash = hash
                            lastCapturedWindow = windowId
                            lastSentTimestamp = System.currentTimeMillis()
                            val callStart = System.currentTimeMillis()
                            val analysis = gemini.analyzeScene(frame.jpeg)
                            val latency = (System.currentTimeMillis() - callStart).toInt()
                            if (analysis != null) {
                                val mapped = analysis.targets.map { t ->
                                    CachedVisualTarget(
                                        label = t.label,
                                        nx = t.x,
                                        ny = t.y,
                                        point = DisplayCalibration.normalizedToViewportPx(t.x, t.y, frame.viewport)
                                    )
                                }
                                val existing = snapshotFlow.value
                                // Never let a slow older worker overwrite a fresher result.
                                if (existing == null || tickStart >= existing.timestampMs - 250L) {
                                    snapshotFlow.value = SceneSnapshot(
                                        timestampMs = System.currentTimeMillis(),
                                        windowId = windowId,
                                        app = app,
                                        frameHash = hash,
                                        summary = analysis.summary,
                                        targets = mapped,
                                        viewport = frame.viewport
                                    )
                                    ActionTraceBus.record(
                                        TraceCategory.VISION,
                                        "Scene indexed (${mapped.size} targets)",
                                        detail = analysis.summary,
                                        latencyMs = latency,
                                        status = TraceStatus.OK,
                                        keyRole = "Watch"
                                    )
                                }
                            }
                        }
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                // Individual worker errors never stop sibling workers or the voice session.
            }
            val elapsed = System.currentTimeMillis() - tickStart
            delay((cycleMs - elapsed).coerceAtLeast(350L))
        }
    }

    private fun canWatchNow(): Boolean {
        if (service.privateInteraction || service.visualPlanning) return false
        if (service.getSystemService(KeyguardManager::class.java).isKeyguardLocked) return false
        val pkg = service.rootInActiveWindow?.packageName?.toString().orEmpty().lowercase()
        if (pkg.isEmpty() || pkg == service.packageName.lowercase() || pkg.contains("permissioncontroller")) return false
        if (service.hasVisiblePasswordField()) return false
        return true
    }
}
