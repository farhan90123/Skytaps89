package io.github.himanshujain112.skytaps.control

import android.content.Context
import android.graphics.Color
import android.graphics.PixelFormat
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import io.github.himanshujain112.skytaps.skydive.Annotations
import org.json.JSONObject
import kotlin.math.max
import kotlin.math.min

/** Non-touchable full-screen annotation overlay reusing SkyTaps' Annotations renderer. */
internal class OverlayAnnotations(context: Context) {
    private val wm = context.getSystemService(WindowManager::class.java)
    private val view = Annotations(context).apply {
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
    }
    private val density = context.resources.displayMetrics.density
    private var attached = false

    private val defaultPurple = Color.rgb(96, 79, 235)
    private val defaultMint = Color.rgb(109, 241, 202)

    private fun params() = WindowManager.LayoutParams(
        WindowManager.LayoutParams.MATCH_PARENT,
        WindowManager.LayoutParams.MATCH_PARENT,
        WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
            WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
            WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
        PixelFormat.TRANSLUCENT
    ).apply {
        @Suppress("RtlHardcoded")
        gravity = Gravity.TOP or Gravity.LEFT
        layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
    }

    private fun ensureAttached() {
        if (!attached) {
            wm.addView(view, params())
            attached = true
        }
    }

    fun show(arguments: JSONObject, screen: Screen? = null) {
        val bounds = DisplayCalibration.realBounds(view.context)
        val w = bounds.width.coerceAtLeast(1)
        val h = bounds.height.coerceAtLeast(1)
        val shape = arguments.optString("shape", "circle").trim().lowercase()
        val label = arguments.optString("label").ifBlank { arguments.optString("text") }.trim().take(120)
        val color = parseColor(arguments.optString("color"))
        val strokeWidth = (arguments.optDouble("width", 4.5).toFloat().coerceIn(2f, 16f)) * density

        val targetBox = arguments.index("target")?.let { id -> screen?.items?.getOrNull(id)?.box() }
        val point = when {
            arguments.has("x") && arguments.has("y") ->
                DisplayCalibration.normalizedToViewportPx(arguments.optDouble("x", 500.0), arguments.optDouble("y", 500.0), bounds)
            targetBox != null -> ScreenPoint(targetBox.centerX.toFloat(), targetBox.centerY.toFloat())
            else -> ScreenPoint(bounds.centerX.toFloat(), bounds.centerY.toFloat())
        }

        ensureAttached()
        when (shape) {
            "circle", "ring" -> {
                val radius = if (targetBox != null) max(targetBox.width, targetBox.height) * 0.55f + 8 * density
                    else min(w, h) * 0.11f
                view.stroke(toFloatArray(GestureMath.circlePoints(point.x, point.y, radius)), color, strokeWidth)
                if (label.isNotEmpty()) view.note(label, point.x - radius * 0.6f, point.y - radius - 34 * density, color, 16 * density)
            }
            "arrow" -> {
                val start = if (arguments.has("x1") && arguments.has("y1")) {
                    GestureMath.normalizedToPx(arguments.optDouble("x1", 500.0), arguments.optDouble("y1", 300.0), w, h)
                } else ScreenPoint((point.x - 95 * density).coerceIn(24 * density, w - 24 * density),
                    (point.y - 95 * density).coerceIn(60 * density, h - 24 * density))
                val end = if (arguments.has("x2") && arguments.has("y2")) {
                    GestureMath.normalizedToPx(arguments.optDouble("x2", 500.0), arguments.optDouble("y2", 500.0), w, h)
                } else point
                val (shaft, heads) = GestureMath.arrowPoints(start, end, 24 * density)
                view.stroke(toFloatArray(shaft), color, strokeWidth)
                heads.forEach { view.stroke(toFloatArray(it), color, strokeWidth) }
                if (label.isNotEmpty()) view.note(label, start.x, start.y - 32 * density, color, 16 * density)
            }
            "rect", "box", "highlight" -> {
                val pad = 8 * density
                val l = (targetBox?.left?.toFloat() ?: (point.x - 70 * density)) - pad
                val t = (targetBox?.top?.toFloat() ?: (point.y - 34 * density)) - pad
                val r = (targetBox?.right?.toFloat() ?: (point.x + 70 * density)) + pad
                val b = (targetBox?.bottom?.toFloat() ?: (point.y + 34 * density)) + pad
                val pts = listOf(ScreenPoint(l, t), ScreenPoint(r, t), ScreenPoint(r, b), ScreenPoint(l, b), ScreenPoint(l, t))
                val strokeColor = if (shape == "highlight") Color.argb(180, Color.red(color), Color.green(color), Color.blue(color)) else color
                view.stroke(toFloatArray(pts), strokeColor, strokeWidth)
                if (label.isNotEmpty()) view.note(label, l, t - 36 * density, color, 16 * density)
            }
            "underline" -> {
                val half = targetBox?.width?.let { it * 0.5f } ?: (75 * density)
                val y = targetBox?.bottom?.toFloat()?.plus(4 * density) ?: (point.y + 18 * density)
                view.stroke(floatArrayOf(point.x - half, y, point.x + half, y), color, strokeWidth)
                if (label.isNotEmpty()) view.note(label, point.x - half, y + 10 * density, color, 15 * density)
            }
            "stroke", "path" -> {
                val raw = arguments.optString("points")
                val pts = GestureMath.parsePolyline(raw, w, h) ?: return
                view.stroke(toFloatArray(pts), color, strokeWidth)
                if (label.isNotEmpty()) view.note(label, pts.first().x, pts.first().y - 32 * density, color, 15 * density)
            }
            "note", "callout" -> {
                if (label.isNotEmpty()) view.note(label, point.x, point.y, color, 17 * density)
            }
            else -> {
                val radius = min(w, h) * 0.08f
                view.stroke(toFloatArray(GestureMath.circlePoints(point.x, point.y, radius)), color, strokeWidth)
                if (label.isNotEmpty()) view.note(label, point.x, point.y - radius - 30 * density, color, 16 * density)
            }
        }
    }

    fun clear() {
        view.clear()
        if (attached) {
            runCatching { wm.removeViewImmediate(view) }
            attached = false
        }
    }

    private fun parseColor(name: String): Int = when (name.trim().lowercase()) {
        "mint", "green", "teal" -> defaultMint
        "red", "coral" -> Color.rgb(255, 92, 117)
        "yellow", "gold", "amber" -> Color.rgb(255, 214, 70)
        "blue", "cyan" -> Color.rgb(90, 190, 255)
        "white" -> Color.WHITE
        "purple", "nimbus", "" -> defaultPurple
        else -> runCatching { Color.parseColor(name.trim()) }.getOrDefault(defaultPurple)
    }

    private fun toFloatArray(points: List<ScreenPoint>): FloatArray {
        val out = FloatArray(points.size * 2)
        for (i in points.indices) {
            out[i * 2] = points[i].x
            out[i * 2 + 1] = points[i].y
        }
        return out
    }
}
