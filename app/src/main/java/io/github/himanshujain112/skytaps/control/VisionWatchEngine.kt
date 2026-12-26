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
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.atomic.AtomicInteger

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

private data class CapturedSceneFrame(
    val windowId: Int,
    val app: String,
    val frame: VisualFrame,
    val hash: Long,
    val capturedAtMs: Long
)

/**
 * Paces changed screen frames into a bounded set of concurrent scene analyses.
 * The configured watch cadence controls captures while available workers bound requests.
 */
internal class VisionWatchEngine(private val service: PhoneService) {
    private val gemini get() = (service.application as Skytaps).gemini
    private val settings get() = (service.application as Skytaps).settings
    private val snapshotFlow = MutableStateFlow<SceneSnapshot?>(null)
    val latest: StateFlow<SceneSnapshot?> = snapshotFlow.asStateFlow()

    private var job: Job? = null
    @Volatile private var generation = 0L

    fun start(scope: CoroutineScope) {
        if (job?.isActive == true) return
        stop()
        val workerCount = gemini.visionWorkerCount().coerceIn(0, 6)
        if (workerCount == 0) return
        val runGeneration = generation
        job = scope.launch(Dispatchers.Default) {
            val inFlight = AtomicInteger()
            val snapshotMutex = Mutex()
            val captureMutex = Mutex()
            var nextSequence = 0L
            var appliedSequence = -1L
            var lastSubmittedHash: Long? = null
            var lastSubmittedWindow: Int? = null
            var lastSubmittedApp: String? = null
            var lastSubmittedViewport: Box? = null
            var lastSubmittedSequence = -1L
            while (currentCoroutineContext().isActive) {
                val tickStart = System.currentTimeMillis()
                if (inFlight.get() < workerCount) {
                    val captured = try {
                        withContext(Dispatchers.Main.immediate) {
                            if (!canWatchNow()) return@withContext null
                            val root = service.rootInActiveWindow ?: return@withContext null
                            val windowId = root.windowId
                            val app = root.packageName?.toString().orEmpty()
                            val frame = service.captureFrameWithHash(windowId, allowCache = false)
                                ?: return@withContext null
                            CapturedSceneFrame(
                                windowId = windowId,
                                app = app,
                                frame = frame.first,
                                hash = frame.second,
                                capturedAtMs = System.currentTimeMillis()
                            )
                        }
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (failure: Exception) {
                        ActionTraceBus.record(
                            TraceCategory.VISION,
                            "Screen capture could not refresh",
                            detail = failure.javaClass.simpleName,
                            status = TraceStatus.FAIL,
                            keyRole = "Watch"
                        )
                        null
                    }
                    if (captured != null) {
                        val sequence = captureMutex.withLock {
                            val changed = captured.windowId != lastSubmittedWindow ||
                                captured.app != lastSubmittedApp ||
                                captured.frame.viewport != lastSubmittedViewport ||
                                DisplayCalibration.isScreenChanged(lastSubmittedHash, captured.hash, threshold = 3)
                            if (!changed) {
                                snapshotFlow.value?.takeIf {
                                    it.windowId == captured.windowId &&
                                        it.frameHash == lastSubmittedHash
                                }?.let { snapshotFlow.value = it.copy(timestampMs = captured.capturedAtMs) }
                                null
                            } else {
                                val next = nextSequence++
                                lastSubmittedWindow = captured.windowId
                                lastSubmittedApp = captured.app
                                lastSubmittedViewport = captured.frame.viewport
                                lastSubmittedHash = captured.hash
                                lastSubmittedSequence = next
                                next
                            }
                        }
                        if (sequence != null) {
                            inFlight.incrementAndGet()
                            launch(start = CoroutineStart.UNDISPATCHED) {
                                try {
                                    val analysis = gemini.analyzeScene(captured.frame.jpeg)
                                    if (analysis == null) {
                                        captureMutex.withLock {
                                            if (lastSubmittedSequence == sequence) lastSubmittedHash = null
                                        }
                                        return@launch
                                    }
                                    val mapped = analysis.targets.map { target ->
                                        CachedVisualTarget(
                                            label = target.label,
                                            nx = target.x,
                                            ny = target.y,
                                            point = DisplayCalibration.normalizedToViewportPx(
                                                target.x, target.y, captured.frame.viewport
                                            )
                                        )
                                    }
                                    snapshotMutex.withLock {
                                        if (runGeneration == generation && sequence >= appliedSequence) {
                                            appliedSequence = sequence
                                            snapshotFlow.value = SceneSnapshot(
                                                timestampMs = captured.capturedAtMs,
                                                windowId = captured.windowId,
                                                app = captured.app,
                                                frameHash = captured.hash,
                                                summary = analysis.summary,
                                                targets = mapped,
                                                viewport = captured.frame.viewport
                                            )
                                            ActionTraceBus.record(
                                                TraceCategory.VISION,
                                                "Scene indexed (${mapped.size} targets)",
                                                detail = "Updated on-device screen observation",
                                                latencyMs = (System.currentTimeMillis() - captured.capturedAtMs).toInt(),
                                                status = TraceStatus.OK,
                                                keyRole = "Watch"
                                            )
                                        }
                                    }
                                } catch (cancelled: CancellationException) {
                                    throw cancelled
                                } catch (failure: Exception) {
                                    captureMutex.withLock {
                                        if (lastSubmittedSequence == sequence) {
                                            lastSubmittedHash = null
                                        }
                                    }
                                    ActionTraceBus.record(
                                        TraceCategory.VISION,
                                        "Screen watch could not refresh",
                                        detail = failure.javaClass.simpleName,
                                        status = TraceStatus.FAIL,
                                        keyRole = "Watch"
                                    )
                                } finally {
                                    inFlight.decrementAndGet()
                                }
                            }
                        }
                    }
                }
                val adaptiveCadence = GeminiKeyPool.staggerIntervalMs(workerCount, gemini.averageVisionLatencyMs())
                val cadenceMs = minOf(
                    settings.current.watchCadenceMs.toLong(),
                    adaptiveCadence
                ).coerceIn(400L, 3_000L)
                delay((cadenceMs - (System.currentTimeMillis() - tickStart)).coerceAtLeast(50L))
            }
        }
    }

    fun stop() {
        generation++
        job?.cancel()
        job = null
        snapshotFlow.value = null
    }

    fun latestFresh(maxAgeMs: Long = 5_000L, windowId: Int? = null): SceneSnapshot? {
        val current = snapshotFlow.value ?: return null
        if (System.currentTimeMillis() - current.timestampMs > maxAgeMs) return null
        if (windowId != null && current.windowId != null && current.windowId != windowId) return null
        return current
    }

    private fun canWatchNow(): Boolean {
        if (gemini.rateLimitCooldownRemainingMs() > 0L) return false
        if (service.privateInteraction || service.visualPlanning) return false
        if (service.getSystemService(KeyguardManager::class.java).isKeyguardLocked) return false
        val pkg = service.rootInActiveWindow?.packageName?.toString().orEmpty().lowercase()
        if (pkg.isEmpty() || pkg == service.packageName.lowercase() || pkg.contains("permissioncontroller")) return false
        if (service.hasVisiblePasswordField()) return false
        return true
    }
}
