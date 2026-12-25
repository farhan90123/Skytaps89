package io.github.himanshujain112.skytaps.control

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.*
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.view.animation.DecelerateInterpolator
import kotlin.math.roundToInt

internal enum class CursorAccent { TAP, HOLD, DRAW, RETRY }

/**
 * Single full-screen, hardware-accelerated, non-touchable cursor overlay.
 * - Uses LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES + live getLocationOnScreen offset subtraction
 *   so the cursor tip lands on the exact physical display pixel sent to dispatchGesture().
 * - Zero WindowManager.updateViewLayout() IPC calls during animation (invalidate only).
 * - Renders a smooth tapered trail, magnetic snap-lock halo around target bounds, and dock idle state.
 */
internal class ActionCursor(context: Context) : View(context) {
    private val manager = context.getSystemService(WindowManager::class.java)
    private val density = resources.displayMetrics.density
    private val screenOrigin = IntArray(2)
    private val params = WindowManager.LayoutParams(
        WindowManager.LayoutParams.MATCH_PARENT,
        WindowManager.LayoutParams.MATCH_PARENT,
        WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
            WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
            WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
        PixelFormat.TRANSLUCENT
    ).also {
        @Suppress("RtlHardcoded")
        it.gravity = Gravity.TOP or Gravity.LEFT
        it.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
    }

    private val ink = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        strokeJoin = Paint.Join.ROUND
        strokeCap = Paint.Cap.ROUND
    }
    private val haloPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 2.5f * density
    }
    private val arrow = Path().apply {
        moveTo(0f, 0f)
        lineTo(6f, 27f)
        lineTo(12f, 19f)
        lineTo(21f, 29f)
        lineTo(26f, 24f)
        lineTo(17f, 15f)
        lineTo(27f, 12f)
        close()
    }
    private val trail = ArrayDeque<ScreenPoint>(10)
    private val rectF = RectF()
    private var animation: ValueAnimator? = null
    private var registered = false
    private var pulse = 0f
    private var cursorAlpha = 1f
    private var xPos = -1f
    private var yPos = -1f
    private var endX = 0f
    private var endY = 0f
    private var scrollBy = 0f
    private var persistent = false
    private var showTrail = true
    private var showHalo = true
    private var dockX = -1f
    private var dockY = -1f
    private var snapBox: Box? = null
    private var accent = CursorAccent.TAP
    private val returnRunnable = Runnable {
        snapBox = null
        if (persistent && dockX >= 0f) glideToDock() else hide()
    }

    init {
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        setLayerType(LAYER_TYPE_HARDWARE, null)
    }

    private fun ensureAttached() {
        if (!registered) {
            manager.addView(this, params)
            registered = true
        }
    }

    fun setVisualOptions(trailEnabled: Boolean, haloEnabled: Boolean) {
        showTrail = trailEnabled
        showHalo = haloEnabled
        if (!trailEnabled) trail.clear()
        if (registered) postInvalidateOnAnimation()
    }

    fun setPersistent(enabled: Boolean, x: Float = dockX, y: Float = dockY) {
        persistent = enabled
        if (x >= 0f && y >= 0f) {
            dockX = x
            dockY = y
        }
        if (enabled && dockX >= 0f && dockY >= 0f) {
            removeCallbacks(returnRunnable)
            if (!registered) {
                accent = CursorAccent.TAP
                pulse = 0f
                cursorAlpha = 0.80f
                xPos = dockX
                yPos = dockY
                trail.clear()
                ensureAttached()
                postInvalidateOnAnimation()
            } else if (animation?.isRunning != true) {
                glideToDock()
            }
        } else if (!enabled && animation?.isRunning != true) {
            hide()
        }
    }

    fun dockNear(x: Float, y: Float) {
        dockX = x
        dockY = y
        if (persistent && animation?.isRunning != true) {
            pulse = 0f
            cursorAlpha = 0.80f
            snapBox = null
            xPos = x
            yPos = y
            trail.clear()
            ensureAttached()
            postInvalidateOnAnimation()
        }
    }

    fun point(bounds: Rect, kind: Kind, fromRight: Boolean, fromY: Int) {
        val display = DisplayCalibration.realBounds(context)
        val target = Rect(bounds)
        if (!target.intersect(display.left, display.top, display.right, display.bottom)) return
        val box = Box(target.left, target.top, target.right, target.bottom)
        scrollBy = when (kind) {
            Kind.UP -> target.height() * .34f
            Kind.DOWN -> -target.height() * .34f
            else -> 0f
        }
        val mode = when (kind) {
            Kind.LONG_PRESS -> CursorAccent.HOLD
            else -> CursorAccent.TAP
        }
        animateTo(
            targetX = target.exactCenterX(),
            targetY = target.exactCenterY() - scrollBy / 2f,
            snap = if (kind in setOf(Kind.TAP, Kind.LONG_PRESS)) box else null,
            mode = mode,
            fromRight = fromRight,
            fromY = fromY,
            durationMs = 150L
        )
    }

    fun pointAt(
        x: Float,
        y: Float,
        fromRight: Boolean,
        fromY: Int,
        snap: Box? = null,
        mode: CursorAccent = CursorAccent.TAP
    ) {
        val display = DisplayCalibration.realBounds(context)
        scrollBy = 0f
        animateTo(
            targetX = x.coerceIn(display.left.toFloat(), (display.right - 1).coerceAtLeast(display.left).toFloat()),
            targetY = y.coerceIn(display.top.toFloat(), (display.bottom - 1).coerceAtLeast(display.top).toFloat()),
            snap = snap,
            mode = mode,
            fromRight = fromRight,
            fromY = fromY,
            durationMs = 140L
        )
    }

    private fun animateTo(
        targetX: Float,
        targetY: Float,
        snap: Box?,
        mode: CursorAccent,
        fromRight: Boolean,
        fromY: Int,
        durationMs: Long
    ) {
        val display = DisplayCalibration.realBounds(context)
        removeCallbacks(returnRunnable)
        animation?.cancel()
        val startX = if (xPos < 0f) (if (fromRight) display.right.toFloat() else display.left.toFloat()) else xPos
        val startY = if (yPos < 0f) fromY.toFloat() else yPos
        endX = targetX
        endY = targetY
        snapBox = snap
        accent = mode
        cursorAlpha = 1f
        pulse = 0f
        trail.clear()
        recordTrail(startX, startY)
        xPos = startX
        yPos = startY
        ensureAttached()
        animation = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = durationMs
            interpolator = DecelerateInterpolator(1.35f)
            addUpdateListener {
                val t = it.animatedValue as Float
                val lift = 4f * t * (1f - t) * (14f * density)
                val nx = startX + (endX - startX) * t
                val ny = startY + (endY - startY) * t - lift
                xPos = nx
                yPos = ny
                recordTrail(nx, ny)
                postInvalidateOnAnimation()
            }
            start()
        }
    }

    fun tracePath(points: List<ScreenPoint>, durationMs: Long) {
        if (points.size < 2) return
        val display = DisplayCalibration.realBounds(context)
        val visiblePoints = points.map { GestureMath.clampToBounds(it, display) }
        removeCallbacks(returnRunnable)
        animation?.cancel()
        scrollBy = 0f
        snapBox = null
        accent = CursorAccent.DRAW
        cursorAlpha = 1f
        pulse = 0f
        trail.clear()
        endX = visiblePoints.last().x
        endY = visiblePoints.last().y
        xPos = visiblePoints.first().x
        yPos = visiblePoints.first().y
        recordTrail(xPos, yPos)
        ensureAttached()
        val clamped = durationMs.coerceIn(120L, 4000L)
        animation = ValueAnimator.ofFloat(0f, (visiblePoints.size - 1).toFloat()).apply {
            duration = clamped
            addUpdateListener {
                val f = it.animatedValue as Float
                val idx = f.toInt().coerceIn(0, visiblePoints.size - 2)
                val local = f - idx
                val a = visiblePoints[idx]
                val b = visiblePoints[idx + 1]
                xPos = a.x + (b.x - a.x) * local
                yPos = a.y + (b.y - a.y) * local
                recordTrail(xPos, yPos)
                postInvalidateOnAnimation()
            }
            start()
        }
        postDelayed(returnRunnable, clamped + 320L)
    }

    fun performed() {
        if (!registered) return
        animation?.cancel()
        trail.clear()
        animation = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 340L
            interpolator = DecelerateInterpolator()
            addUpdateListener {
                pulse = it.animatedValue as Float
                xPos = endX
                yPos = endY + scrollBy * pulse
                cursorAlpha = if (persistent) 1f - 0.20f * pulse else ((1f - pulse) * 4f).coerceAtMost(1f)
                postInvalidateOnAnimation()
            }
            start()
        }
        removeCallbacks(returnRunnable)
        postDelayed(returnRunnable, 400L)
    }

    private fun glideToDock() {
        if (!registered || dockX < 0f || dockY < 0f) return
        animation?.cancel()
        val sx = xPos
        val sy = yPos
        val tx = dockX
        val ty = dockY
        accent = CursorAccent.TAP
        trail.clear()
        animation = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 260L
            interpolator = DecelerateInterpolator()
            addUpdateListener {
                val t = it.animatedValue as Float
                pulse = 0f
                cursorAlpha = 1f - 0.22f * t
                xPos = sx + (tx - sx) * t
                yPos = sy + (ty - sy) * t
                postInvalidateOnAnimation()
            }
            start()
        }
    }

    private fun recordTrail(x: Float, y: Float) {
        trail.addLast(ScreenPoint(x, y))
        if (trail.size > 9) trail.removeFirst()
    }

    fun hide() {
        persistent = false
        snapBox = null
        trail.clear()
        animation?.cancel()
        animation = null
        removeCallbacks(returnRunnable)
        if (registered) {
            runCatching { manager.removeViewImmediate(this) }
            registered = false
        }
        xPos = -1f
        yPos = -1f
    }

    override fun onDetachedFromWindow() {
        animation?.cancel()
        registered = false
        super.onDetachedFromWindow()
    }

    private fun accentRgb(): Triple<Int, Int, Int> = when (accent) {
        CursorAccent.TAP -> Triple(96, 79, 235)
        CursorAccent.HOLD -> Triple(229, 72, 108)
        CursorAccent.DRAW -> Triple(40, 210, 170)
        CursorAccent.RETRY -> Triple(245, 166, 35)
    }

    override fun onDraw(canvas: Canvas) {
        if (xPos < 0f || yPos < 0f) return
        getLocationOnScreen(screenOrigin)
        val ox = screenOrigin[0].toFloat()
        val oy = screenOrigin[1].toFloat()
        val (ar, ag, ab) = accentRgb()

        // 1) Magnetic snap-lock halo hugging target bounds.
        if (showHalo) snapBox?.let { box ->
            val pad = (4f * density) * (1f - pulse * 0.35f)
            rectF.set(box.left - ox - pad, box.top - oy - pad, box.right - ox + pad, box.bottom - oy + pad)
            haloPaint.color = Color.argb(((195 * (1f - pulse * 0.65f)) * cursorAlpha).roundToInt().coerceIn(0, 255), ar, ag, ab)
            val corner = 12f * density
            canvas.drawRoundRect(rectF, corner, corner, haloPaint)
        }

        // 2) Subtle tapered velocity trail while gliding or drawing.
        if (showTrail && trail.size >= 2) {
            for (i in 1 until trail.size) {
                val frac = i.toFloat() / trail.size
                ink.style = Paint.Style.STROKE
                ink.strokeWidth = (1.5f + frac * 4.5f) * density
                ink.color = Color.argb((frac * 115 * cursorAlpha).roundToInt().coerceIn(0, 255), 109, 241, 202)
                canvas.drawLine(trail[i - 1].x - ox, trail[i - 1].y - oy, trail[i].x - ox, trail[i].y - oy, ink)
            }
        }

        // 3) Ripple ring + crisp vector pointer anchored EXACTLY at tip (xPos - ox, yPos - oy).
        canvas.save()
        canvas.translate(xPos - ox, yPos - oy)
        canvas.scale(density, density)

        ink.style = Paint.Style.FILL
        ink.color = Color.argb((85 * (1f - pulse) * cursorAlpha).roundToInt().coerceIn(0, 255), ar, ag, ab)
        canvas.drawCircle(0f, 0f, 9f + pulse * 20f, ink)

        ink.style = Paint.Style.STROKE
        ink.strokeWidth = 2f
        ink.color = Color.argb((225 * (1f - pulse) * cursorAlpha).roundToInt().coerceIn(0, 255), 109, 241, 202)
        canvas.drawCircle(0f, 0f, 9f + pulse * 20f, ink)

        ink.strokeWidth = 3.8f
        ink.color = Color.argb((255 * cursorAlpha).roundToInt().coerceIn(0, 255), 255, 255, 255)
        canvas.drawPath(arrow, ink)

        ink.style = Paint.Style.FILL
        ink.color = Color.argb((255 * cursorAlpha).roundToInt().coerceIn(0, 255), ar, ag, ab)
        canvas.drawPath(arrow, ink)
        canvas.restore()
    }
}
