package io.github.himanshujain112.skytaps.control

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Path
import android.graphics.Rect
import io.github.himanshujain112.skytaps.chat.UserNotice
import kotlinx.coroutines.suspendCancellableCoroutine
import org.json.JSONArray
import kotlin.coroutines.resume
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin

internal data class ScreenPoint(val x: Float, val y: Float)

internal object GestureMath {
    fun normalizedToPx(nx: Number, ny: Number, width: Int, height: Int): ScreenPoint {
        val x = nx.toDouble().coerceIn(0.0, 1000.0) / 1000.0 * width.coerceAtLeast(1)
        val y = ny.toDouble().coerceIn(0.0, 1000.0) / 1000.0 * height.coerceAtLeast(1)
        return ScreenPoint(x.toFloat(), y.toFloat())
    }

    fun clampToBounds(point: ScreenPoint, bounds: Box): ScreenPoint = ScreenPoint(
        point.x.coerceIn(bounds.left.toFloat(), (bounds.right - 1).coerceAtLeast(bounds.left).toFloat()),
        point.y.coerceIn(bounds.top.toFloat(), (bounds.bottom - 1).coerceAtLeast(bounds.top).toFloat())
    )

    fun pinchStrokes(
        center: ScreenPoint,
        direction: String,
        spreadPx: Float,
        bounds: Box
    ): Pair<Pair<ScreenPoint, ScreenPoint>, Pair<ScreenPoint, ScreenPoint>> {
        val localCenter = ScreenPoint(center.x - bounds.left, center.y - bounds.top)
        val local = ShapeMath.pinchStrokes(localCenter, direction, spreadPx, bounds.width, bounds.height)
        fun physical(point: ScreenPoint) = clampToBounds(
            ScreenPoint(point.x + bounds.left, point.y + bounds.top), bounds
        )
        return (physical(local.first.first) to physical(local.first.second)) to
            (physical(local.second.first) to physical(local.second.second))
    }

    fun parseCoords(text: String, expectedCount: Int, width: Int, height: Int): List<ScreenPoint>? {
        val parts = text.split(',', ';', ' ').mapNotNull { it.trim().toDoubleOrNull() }
        if (parts.size != expectedCount * 2) return null
        return (0 until expectedCount).map { i ->
            normalizedToPx(parts[i * 2], parts[i * 2 + 1], width, height)
        }
    }

    fun parsePolyline(text: String, width: Int, height: Int): List<ScreenPoint>? {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return null
        if (trimmed.startsWith("[")) {
            val arr = runCatching { JSONArray(trimmed) }.getOrNull() ?: return null
            val pts = mutableListOf<ScreenPoint>()
            for (i in 0 until arr.length()) {
                val item = arr.opt(i)
                when (item) {
                    is JSONArray -> if (item.length() >= 2) {
                        val x = item.optDouble(0, Double.NaN)
                        val y = item.optDouble(1, Double.NaN)
                        if (!x.isNaN() && !y.isNaN()) pts.add(normalizedToPx(x, y, width, height))
                    }
                    is org.json.JSONObject -> {
                        val x = item.optDouble("x", Double.NaN)
                        val y = item.optDouble("y", Double.NaN)
                        if (!x.isNaN() && !y.isNaN()) pts.add(normalizedToPx(x, y, width, height))
                    }
                }
            }
            return pts.takeIf { it.size >= 2 }
        }
        val nums = trimmed.split(',', ';', ' ').mapNotNull { it.trim().toDoubleOrNull() }
        if (nums.size < 4 || nums.size % 2 != 0) return null
        return (nums.indices step 2).map { normalizedToPx(nums[it], nums[it + 1], width, height) }
    }

    fun circlePoints(cx: Float, cy: Float, radius: Float, steps: Int = 24): List<ScreenPoint> =
        (0..steps).map { i ->
            val angle = 2.0 * PI * i / steps
            ScreenPoint(cx + (cos(angle) * radius).toFloat(), cy + (sin(angle) * radius).toFloat())
        }

    fun arrowPoints(start: ScreenPoint, end: ScreenPoint, headLength: Float = 28f): Pair<List<ScreenPoint>, List<List<ScreenPoint>>> {
        val dx = end.x - start.x
        val dy = end.y - start.y
        val angle = kotlin.math.atan2(dy.toDouble(), dx.toDouble())
        val spread = Math.toRadians(28.0)
        val wing1 = ScreenPoint(
            (end.x - headLength * cos(angle - spread)).toFloat(),
            (end.y - headLength * sin(angle - spread)).toFloat()
        )
        val wing2 = ScreenPoint(
            (end.x - headLength * cos(angle + spread)).toFloat(),
            (end.y - headLength * sin(angle + spread)).toFloat()
        )
        return listOf(start, end) to listOf(listOf(wing1, end, wing2))
    }

    fun isInsideBox(point: ScreenPoint, box: Box): Boolean =
        point.x >= box.left && point.x <= box.right && point.y >= box.top && point.y <= box.bottom
}

/** Coordinates-based gestures routed through AccessibilityService.dispatchGesture. */
internal class GestureExecutor(private val service: AccessibilityService) {
    private val bounds get() = DisplayCalibration.realBounds(service)
    private val width get() = bounds.width.coerceAtLeast(1)
    private val height get() = bounds.height.coerceAtLeast(1)

    fun pointFromNormalized(nx: Number, ny: Number) = DisplayCalibration.normalizedToViewportPx(nx, ny, bounds)

    fun guardProtectedBounds(points: List<ScreenPoint>, screen: Screen?) {
        val pkg = (screen?.app ?: service.rootInActiveWindow?.packageName?.toString().orEmpty()).lowercase()
        if (pkg.contains("permissioncontroller")) {
            throw UserNotice("OS permission prompts must be handled by hand.")
        }
        if (screen == null) return
        val passwordBoxes = screen.items.filter { it.password }.mapNotNull { it.box() }
        if (points.any { pt -> passwordBoxes.any { box -> GestureMath.isInsideBox(pt, box) } }) {
            throw UserNotice("Password fields must be handled by hand.")
        }
    }

    suspend fun tapAt(point: ScreenPoint, screen: Screen? = null, durationMs: Long = 55L): Boolean {
        val target = GestureMath.clampToBounds(point, bounds)
        guardProtectedBounds(listOf(target), screen)
        val path = Path().apply { moveTo(target.x, target.y) }
        return dispatch(path, durationMs.coerceIn(25L, 250L))
    }

    suspend fun tapRectCenter(bounds: String, screen: Screen? = null): Boolean {
        val rect = Rect.unflattenFromString(bounds) ?: return false
        if (rect.isEmpty) return false
        return tapAt(ScreenPoint(rect.exactCenterX(), rect.exactCenterY()), screen)
    }

    suspend fun longPressAt(point: ScreenPoint, screen: Screen? = null, durationMs: Long = 650L): Boolean {
        val target = GestureMath.clampToBounds(point, bounds)
        guardProtectedBounds(listOf(target), screen)
        val path = Path().apply { moveTo(target.x, target.y) }
        return dispatch(path, durationMs.coerceIn(450L, 2500L))
    }

    suspend fun swipe(start: ScreenPoint, end: ScreenPoint, screen: Screen? = null, durationMs: Long = 320L): Boolean =
        stroke(listOf(start, end), screen, durationMs.coerceIn(100L, 2000L))

    suspend fun drag(start: ScreenPoint, end: ScreenPoint, screen: Screen? = null, durationMs: Long = 680L): Boolean =
        stroke(listOf(start, end), screen, durationMs.coerceIn(300L, 3000L))

    suspend fun drawPath(points: List<ScreenPoint>, screen: Screen? = null, durationMs: Long = 650L): Boolean =
        stroke(points, screen, durationMs.coerceIn(120L, 4000L))

    suspend fun drawStrokes(segments: List<StrokeSegment>, screen: Screen? = null, durationPerStrokeMs: Long = 380L): Boolean {
        val valid = segments.filter { it.points.size >= 2 }
        if (valid.isEmpty()) return false
        val safeSegments = valid.take(8).map { segment ->
            segment.copy(points = segment.points.map { GestureMath.clampToBounds(it, bounds) })
        }
        guardProtectedBounds(safeSegments.flatMap { it.points }, screen)
        val builder = GestureDescription.Builder()
        var offset = 0L
        val dur = durationPerStrokeMs.coerceIn(120L, 2500L)
        for (segment in safeSegments) {
            val path = Path().apply {
                moveTo(segment.points.first().x.roundToInt().toFloat(), segment.points.first().y.roundToInt().toFloat())
                for (i in 1 until segment.points.size) {
                    lineTo(segment.points[i].x.roundToInt().toFloat(), segment.points[i].y.roundToInt().toFloat())
                }
            }
            builder.addStroke(GestureDescription.StrokeDescription(path, offset, dur))
            offset += dur + 45L
        }
        return dispatch(builder.build())
    }

    suspend fun pinch(
        center: ScreenPoint,
        direction: String,
        screen: Screen? = null,
        spreadPx: Float = minOf(width, height) * 0.28f,
        durationMs: Long = 420L
    ): Boolean {
        val display = bounds
        val strokes = GestureMath.pinchStrokes(center, direction, spreadPx, display)
        val (f1a, f1b) = strokes.first
        val (f2a, f2b) = strokes.second
        guardProtectedBounds(listOf(center, f1a, f1b, f2a, f2b), screen)
        val path1 = Path().apply { moveTo(f1a.x, f1a.y); lineTo(f1b.x, f1b.y) }
        val path2 = Path().apply { moveTo(f2a.x, f2a.y); lineTo(f2b.x, f2b.y) }
        val dur = durationMs.coerceIn(180L, 2000L)
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path1, 0L, dur))
            .addStroke(GestureDescription.StrokeDescription(path2, 0L, dur))
            .build()
        return dispatch(gesture)
    }

    private suspend fun stroke(points: List<ScreenPoint>, screen: Screen?, durationMs: Long): Boolean {
        if (points.size < 2) return false
        val safePoints = points.map { GestureMath.clampToBounds(it, bounds) }
        guardProtectedBounds(safePoints, screen)
        val path = Path().apply {
            moveTo(safePoints.first().x.roundToInt().toFloat(), safePoints.first().y.roundToInt().toFloat())
            for (i in 1 until safePoints.size) {
                lineTo(safePoints[i].x.roundToInt().toFloat(), safePoints[i].y.roundToInt().toFloat())
            }
        }
        return dispatch(path, durationMs)
    }

    private suspend fun dispatch(path: Path, durationMs: Long): Boolean =
        dispatch(
            GestureDescription.Builder()
                .addStroke(GestureDescription.StrokeDescription(path, 0L, durationMs))
                .build()
        )

    private suspend fun dispatch(gesture: GestureDescription): Boolean = suspendCancellableCoroutine { cont ->
        val accepted = service.dispatchGesture(gesture, object : AccessibilityService.GestureResultCallback() {
            override fun onCompleted(gestureDescription: GestureDescription?) {
                if (cont.isActive) cont.resume(true)
            }

            override fun onCancelled(gestureDescription: GestureDescription?) {
                if (cont.isActive) cont.resume(false)
            }
        }, null)
        if (!accepted && cont.isActive) cont.resume(false)
    }
}
