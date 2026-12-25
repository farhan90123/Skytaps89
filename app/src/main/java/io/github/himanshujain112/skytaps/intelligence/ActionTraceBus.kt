package io.github.himanshujain112.skytaps.intelligence

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicLong

enum class TraceCategory(val label: String) {
    TAP("Taps"),
    VISION("Vision"),
    GESTURE("Gestures"),
    OCR("OCR"),
    WAIT("Watch"),
    KEY("Keys"),
    MEMORY("Memory"),
    ROUTINE("Routines"),
    ERROR("Errors")
}

enum class TraceStatus { OK, RETRY, WARN, FAIL }

data class TraceEvent(
    val id: Long,
    val timestampMs: Long,
    val category: TraceCategory,
    val title: String,
    val detail: String = "",
    val latencyMs: Int = 0,
    val status: TraceStatus = TraceStatus.OK,
    val keyRole: String = ""
)

data class SessionMetrics(
    val totalActions: Int = 0,
    val tapCount: Int = 0,
    val visionCount: Int = 0,
    val retries: Int = 0,
    val failovers: Int = 0,
    val avgTapLatencyMs: Int = 0,
    val successRatePct: Int = 100
)

/**
 * Bounded in-memory telemetry ring buffer powering the Settings Action Trace Console,
 * Live Metrics Strip, and Command Bar streaming step chips.
 */
object ActionTraceBus {
    private const val MAX_EVENTS = 150
    private val seq = AtomicLong(1L)
    private val lock = Any()
    private val buffer = ArrayDeque<TraceEvent>(MAX_EVENTS)
    private val eventsFlow = MutableStateFlow<List<TraceEvent>>(emptyList())
    val events: StateFlow<List<TraceEvent>> = eventsFlow.asStateFlow()

    private val metricsFlow = MutableStateFlow(SessionMetrics())
    val metrics: StateFlow<SessionMetrics> = metricsFlow.asStateFlow()

    private var totalCount = 0
    private var okCount = 0
    private var tapCount = 0
    private var visionCount = 0
    private var retryCount = 0
    private var failoverCount = 0
    private var tapLatencyEma = 0.0

    fun record(
        category: TraceCategory,
        title: String,
        detail: String = "",
        latencyMs: Int = 0,
        status: TraceStatus = TraceStatus.OK,
        keyRole: String = ""
    ) {
        val event = TraceEvent(
            id = seq.getAndIncrement(),
            timestampMs = System.currentTimeMillis(),
            category = category,
            title = title.take(80),
            detail = detail.take(180),
            latencyMs = latencyMs.coerceAtLeast(0),
            status = status,
            keyRole = keyRole.take(24)
        )
        synchronized(lock) {
            buffer.addFirst(event)
            while (buffer.size > MAX_EVENTS) buffer.removeLast()
            eventsFlow.value = buffer.toList()

            if (category != TraceCategory.KEY) {
                totalCount++
                if (status != TraceStatus.FAIL) okCount++
            }
            if (category == TraceCategory.TAP) {
                tapCount++
                if (latencyMs > 0) {
                    val sample = latencyMs.toDouble()
                    tapLatencyEma = if (tapLatencyEma == 0.0) sample else tapLatencyEma * 0.7 + sample * 0.3
                }
            }
            if (category == TraceCategory.VISION || category == TraceCategory.OCR) visionCount++
            if (status == TraceStatus.RETRY) retryCount++
            if (category == TraceCategory.KEY && status == TraceStatus.RETRY) failoverCount++

            val rate = if (totalCount == 0) 100 else ((okCount * 100) / totalCount).coerceIn(0, 100)
            metricsFlow.value = SessionMetrics(
                totalActions = totalCount,
                tapCount = tapCount,
                visionCount = visionCount,
                retries = retryCount,
                failovers = failoverCount,
                avgTapLatencyMs = tapLatencyEma.toInt(),
                successRatePct = rate
            )
        }
    }

    fun clear() {
        synchronized(lock) {
            buffer.clear()
            eventsFlow.value = emptyList()
            totalCount = 0
            okCount = 0
            tapCount = 0
            visionCount = 0
            retryCount = 0
            failoverCount = 0
            tapLatencyEma = 0.0
            metricsFlow.value = SessionMetrics()
        }
    }

    fun formatSummary(limit: Int = 30): String {
        val fmt = SimpleDateFormat("HH:mm:ss", Locale.US)
        val snapshot = synchronized(lock) { buffer.take(limit) }
        if (snapshot.isEmpty()) return "No actions recorded yet."
        return snapshot.joinToString("\n") { e ->
            val t = fmt.format(Date(e.timestampMs))
            val ms = if (e.latencyMs > 0) " (${e.latencyMs}ms)" else ""
            val role = if (e.keyRole.isNotBlank()) " [${e.keyRole}]" else ""
            val d = if (e.detail.isNotBlank()) " — ${e.detail}" else ""
            "$t [${e.status}] ${e.category.label}: ${e.title}$ms$role$d"
        }
    }
}
