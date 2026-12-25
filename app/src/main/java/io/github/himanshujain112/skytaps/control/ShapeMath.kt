package io.github.himanshujain112.skytaps.control

import kotlin.math.PI
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin

internal data class StrokeSegment(val points: List<ScreenPoint>)

/**
 * Pure-Kotlin geometry generator for smart drawing shapes and two-finger pinch/zoom strokes.
 * Operates strictly in pixel coordinates clamped safely inside the active display bounds.
 */
internal object ShapeMath {
    val supportedShapes = setOf(
        "circle", "rect", "rectangle", "square", "triangle",
        "line", "arrow", "star", "heart", "spiral", "grid"
    )

    fun clamp(pt: ScreenPoint, width: Int, height: Int, margin: Float = 8f): ScreenPoint {
        val maxX = (width - margin).coerceAtLeast(margin)
        val maxY = (height - margin).coerceAtLeast(margin)
        return ScreenPoint(pt.x.coerceIn(margin, maxX), pt.y.coerceIn(margin, maxY))
    }

    /** Generates one or more gesture strokes for a named geometric shape centered at (cx, cy). */
    fun shapeStrokes(
        shape: String,
        cx: Float,
        cy: Float,
        radiusPx: Float,
        width: Int,
        height: Int,
        endPoint: ScreenPoint? = null
    ): List<StrokeSegment>? {
        val r = radiusPx.coerceIn(20f, min(width, height) * 0.45f)
        fun p(x: Float, y: Float) = clamp(ScreenPoint(x, y), width, height)

        return when (shape.trim().lowercase()) {
            "circle" -> listOf(StrokeSegment(GestureMath.circlePoints(cx, cy, r, steps = 32).map { clamp(it, width, height) }))

            "rect", "rectangle" -> {
                val rx = r * 1.25f
                val ry = r * 0.85f
                listOf(StrokeSegment(listOf(p(cx - rx, cy - ry), p(cx + rx, cy - ry), p(cx + rx, cy + ry), p(cx - rx, cy + ry), p(cx - rx, cy - ry))))
            }

            "square" -> listOf(
                StrokeSegment(listOf(p(cx - r, cy - r), p(cx + r, cy - r), p(cx + r, cy + r), p(cx - r, cy + r), p(cx - r, cy - r)))
            )

            "triangle" -> {
                val pts = (0..3).map { i ->
                    val angle = -PI / 2.0 + 2.0 * PI * (i % 3) / 3.0
                    p(cx + (cos(angle) * r).toFloat(), cy + (sin(angle) * r).toFloat())
                }
                listOf(StrokeSegment(pts))
            }

            "line" -> {
                val a = if (endPoint != null) p(cx, cy) else p(cx - r, cy)
                val b = endPoint?.let { clamp(it, width, height) } ?: p(cx + r, cy)
                listOf(StrokeSegment(listOf(a, b)))
            }

            "arrow" -> {
                val a = if (endPoint != null) p(cx, cy) else p(cx - r, cy)
                val b = endPoint?.let { clamp(it, width, height) } ?: p(cx + r, cy)
                val headLen = (r * 0.35f).coerceIn(18f, 64f)
                val angle = atan2((b.y - a.y).toDouble(), (b.x - a.x).toDouble())
                val spread = Math.toRadians(30.0)
                val w1 = p((b.x - headLen * cos(angle - spread)).toFloat(), (b.y - headLen * sin(angle - spread)).toFloat())
                val w2 = p((b.x - headLen * cos(angle + spread)).toFloat(), (b.y - headLen * sin(angle + spread)).toFloat())
                listOf(StrokeSegment(listOf(a, b)), StrokeSegment(listOf(w1, b, w2)))
            }

            "star" -> {
                val inner = r * 0.42f
                val pts = (0..10).map { i ->
                    val rad = if (i % 2 == 0) r else inner
                    val angle = -PI / 2.0 + PI * i / 5.0
                    p(cx + (cos(angle) * rad).toFloat(), cy + (sin(angle) * rad).toFloat())
                }
                listOf(StrokeSegment(pts))
            }

            "heart" -> {
                val scale = r / 16f
                val pts = (0..36).map { i ->
                    val t = 2.0 * PI * i / 36.0
                    val x = 16.0 * sin(t) * sin(t) * sin(t)
                    val y = 13.0 * cos(t) - 5.0 * cos(2.0 * t) - 2.0 * cos(3.0 * t) - cos(4.0 * t)
                    p(cx + (x * scale).toFloat(), cy - (y * scale).toFloat())
                }
                listOf(StrokeSegment(pts))
            }

            "spiral" -> {
                val steps = 48
                val turns = 2.5
                val pts = (0..steps).map { i ->
                    val frac = i.toDouble() / steps
                    val angle = turns * 2.0 * PI * frac
                    val rad = r * frac
                    p(cx + (cos(angle) * rad).toFloat(), cy + (sin(angle) * rad).toFloat())
                }
                listOf(StrokeSegment(pts))
            }

            "grid" -> {
                val left = cx - r
                val right = cx + r
                val top = cy - r
                val bottom = cy + r
                val step = (r * 2f) / 3f
                val lines = mutableListOf<StrokeSegment>()
                for (i in 1..2) {
                    val x = left + step * i
                    lines.add(StrokeSegment(listOf(p(x, top), p(x, bottom))))
                    val y = top + step * i
                    lines.add(StrokeSegment(listOf(p(left, y), p(right, y))))
                }
                lines
            }

            else -> null
        }
    }

    /**
     * Generates two symmetric finger strokes for pinching IN (zoom out) or OUT (zoom in).
     * Returns (finger1Start -> finger1End) and (finger2Start -> finger2End).
     */
    fun pinchStrokes(
        center: ScreenPoint,
        direction: String,
        spreadPx: Float,
        width: Int,
        height: Int
    ): Pair<Pair<ScreenPoint, ScreenPoint>, Pair<ScreenPoint, ScreenPoint>> {
        val far = spreadPx.coerceIn(60f, min(width, height) * 0.42f)
        val near = (far * 0.18f).coerceAtLeast(18f)
        val zoomIn = direction.trim().lowercase() in setOf("out", "zoom_in", "expand", "spread", "bigger")
        val startOffset = if (zoomIn) near else far
        val endOffset = if (zoomIn) far else near

        // Diagonal orientation avoids horizontal edge-back system gestures.
        val diag = 0.7071f
        val f1Start = clamp(ScreenPoint(center.x - startOffset * diag, center.y - startOffset * diag), width, height)
        val f1End = clamp(ScreenPoint(center.x - endOffset * diag, center.y - endOffset * diag), width, height)
        val f2Start = clamp(ScreenPoint(center.x + startOffset * diag, center.y + startOffset * diag), width, height)
        val f2End = clamp(ScreenPoint(center.x + endOffset * diag, center.y + endOffset * diag), width, height)
        return (f1Start to f1End) to (f2Start to f2End)
    }
}
