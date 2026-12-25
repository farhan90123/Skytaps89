package io.github.himanshujain112.skytaps.control

import android.content.Context
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.*
import androidx.core.view.isEmpty
import io.github.himanshujain112.skytaps.R
import io.github.himanshujain112.skytaps.live.ListeningService
import io.github.himanshujain112.skytaps.ui.NimbusView
import io.github.himanshujain112.skytaps.ui.NimbusView.Mood
import kotlin.math.abs
import kotlin.math.roundToInt

/** One focus-free accessory at the edge of the display. Only the bubble and mascot intercept touches. */
internal class FloatingControls(private val context: Context) {
    private val wm = context.getSystemService(WindowManager::class.java)
    private val ink = Color.rgb(29, 30, 54)
    private val purple = Color.rgb(96, 79, 235)
    private val red = Color.rgb(193, 41, 68)
    private val metrics get() = context.resources.displayMetrics
    private fun dp(n: Int) = (n * metrics.density).roundToInt()
    private fun pill(color: Int) = GradientDrawable().apply {
        cornerRadius = dp(21).toFloat()
        setColor(color)
    }
    private fun params() = WindowManager.LayoutParams(
        WindowManager.LayoutParams.WRAP_CONTENT, WindowManager.LayoutParams.WRAP_CONTENT,
        WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
        PixelFormat.TRANSLUCENT
    ).apply { gravity = Gravity.TOP or Gravity.START }
    private val position = params().apply { x = dp(4); y = dp(110) }
    private var onRight = true
    private val row = LinearLayout(context).apply {
        gravity = Gravity.CENTER_VERTICAL
        layoutDirection = View.LAYOUT_DIRECTION_LTR
    }
    private val nimbus = NimbusView(context)
    private val cursor = ActionCursor(context)
    private fun dockCoords(): Pair<Float, Float> {
        val real = DisplayCalibration.realBounds(context)
        val x = if (onRight) (real.right - dp(86)).toFloat() else (real.left + dp(76)).toFloat()
        val y = (position.y + dp(34)).toFloat().coerceIn((real.top + dp(56)).toFloat(), (real.bottom - dp(84)).toFloat())
        return x to y
    }
    fun setCursorPersistent(enabled: Boolean) {
        val (x, y) = dockCoords()
        cursor.setPersistent(enabled, x, y)
    }
    fun setCursorOptions(showTrail: Boolean, showHalo: Boolean) {
        cursor.setVisualOptions(showTrail, showHalo)
    }
    fun dockCursor() {
        val (x, y) = dockCoords()
        cursor.dockNear(x, y)
    }
    fun point(bounds: String?, kind: Kind) {
        val target = bounds?.let(Rect::unflattenFromString) ?: return
        cursor.point(target, kind, onRight, position.y + dp(32))
    }
    fun pointAt(point: ScreenPoint, snap: Box? = null, mode: CursorAccent = CursorAccent.TAP) =
        cursor.pointAt(point.x, point.y, onRight, position.y + dp(32), snap, mode)
    fun traceCursor(points: List<ScreenPoint>, durationMs: Long) = cursor.tracePath(points, durationMs)
    fun acted() = cursor.performed()
    fun clearPointer() = cursor.hide()
    private val handle = DragHandle(context).apply { addView(nimbus, dp(65), dp(65)) }
    private val bubble = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        gravity = Gravity.CENTER
        setPadding(dp(8), dp(7), dp(8), dp(7))
        background = pill(ink)
    }
    private val tail = View(context).apply { setBackgroundColor(ink); rotation = 45f }
    private val outline = View(context).apply {
        background = pill(Color.TRANSPARENT).apply { cornerRadius = dp(6).toFloat(); setStroke(dp(3), purple) }
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
    }
    private val label = TextView(context).apply {
        textSize = 15f
        setTextColor(Color.WHITE)
        setPadding(dp(7), dp(4), dp(7), dp(4))
        accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
    }
    private val scroll = ScrollView(context).apply { addView(label) }
    private val menu = LinearLayout(context).apply { gravity = Gravity.CENTER }
    private var folded = true
    private var expanded = false
    private var done: (() -> Unit)? = null
    private val collapse = Runnable {
        if (!expanded && row.isAttachedToWindow && nimbus.mood != Mood.ASKING) {
            folded = true
            positionBubble()
        }
    }

    fun avoidPoint(point: ScreenPoint) {
        if (!row.isAttachedToWindow) return
        val real = DisplayCalibration.realBounds(context)
        val loc = IntArray(2)
        row.getLocationOnScreen(loc)
        val w = row.width.coerceAtLeast(dp(65))
        val h = row.height.coerceAtLeast(dp(65))
        val pad = dp(24)
        if (point.x in (loc[0] - pad).toFloat()..(loc[0] + w + pad).toFloat() &&
            point.y in (loc[1] - pad).toFloat()..(loc[1] + h + pad).toFloat()
        ) {
            val targetY = if (point.y > real.centerY) real.top + dp(56) else (real.bottom - h - dp(96)).coerceAtLeast(real.top)
            position.y = targetY
            runCatching { wm.updateViewLayout(row, position) }
            dockCursor()
        }
    }

    private fun highlight(bounds: String?) {
        if (outline.parent != null) wm.removeViewImmediate(outline)
        if (bounds == null) return
        val r = Rect.unflattenFromString(bounds) ?: return
        if (r.isEmpty) return
        val real = DisplayCalibration.realBounds(context)
        if (r.height() < real.height * .65 && position.y + dp(190) > r.top && position.y < r.bottom) {
            position.y = if (r.centerY() > real.centerY) real.top + dp(36)
                else (real.bottom - dp(275)).coerceAtLeast(real.top)
        }
        wm.addView(outline, params().apply {
            flags = flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS
            layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            x = r.left
            y = r.top
            width = r.width()
            height = r.height()
        })
    }

    fun hide() {
        clearPointer()
        row.removeCallbacks(collapse)
        expanded = false
        done = null
        highlight(null)
        if (row.parent != null) wm.removeViewImmediate(row)
        bubble.removeAllViews()
    }

    fun idle(speak: () -> Unit, type: () -> Unit, close: () -> Unit) =
        display("Tap Nimbus for controls", Mood.RESTING) {
            icon(R.drawable.ic_mic, "Speak", purple, speak)
            icon(R.drawable.ic_keyboard, "Type a command", ink, type)
            icon(R.drawable.ic_close, "Hide Nimbus", ink, close)
        }

    fun busy(status: String, stop: () -> Unit, bounds: String? = null) = display(status, Mood.THINKING, bounds) {
        if (ListeningService.active.value) button("Pause", purple, ListeningService::pause)
        button("Stop", red, stop)
    }

    fun listening(text: String, stop: () -> Unit) = display(text, Mood.LISTENING) {
        button("Pause", purple, ListeningService::pause)
        button("Stop", red, stop)
    }

    fun paused(resume: () -> Unit, stop: () -> Unit) = display("Paused · Tap Nimbus to resume", Mood.RESTING) {
        button("Resume", purple, resume)
        button("Stop", red, stop)
    }

    fun review(label: String, bounds: String?, allow: () -> Unit, stop: () -> Unit,
        approveLabel: String = "Allow", cancelLabel: String = "Stop") =
        display(label, Mood.ASKING, bounds) {
            button(approveLabel, if (approveLabel == "Delete") red else purple, allow)
            button(cancelLabel, if (cancelLabel == "Keep") purple else red, stop)
        }

    fun result(text: String, done: () -> Unit) {
        display(text, Mood.HAPPY) {}
        this.done = done
    }

    private fun display(message: String?, mood: Mood, bounds: String? = null, actions: LinearLayout.() -> Unit) {
        row.removeCallbacks(collapse)
        done = null
        if (nimbus.mood == Mood.ASKING || mood == Mood.ASKING || mood == Mood.RESTING || mood == Mood.HAPPY)
            expanded = mood == Mood.ASKING
        val refreshActions = menu.isEmpty() || nimbus.mood != mood || mood == Mood.ASKING
        highlight(bounds)
        nimbus.mood = mood
        folded = false
        handle.contentDescription = if (expanded) "Nimbus, hide controls" else "Nimbus, show controls"
        if (scroll.parent == null) {
            bubble.addView(scroll)
            bubble.addView(menu, LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT)
        }
        label.text = message
        val width = dp(222).coerceAtMost((metrics.widthPixels - dp(116)).coerceAtLeast(dp(120)))
        label.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.AT_MOST), 0)
        scroll.layoutParams = LinearLayout.LayoutParams(label.measuredWidth, label.measuredHeight.coerceAtMost(dp(136)))
        if (mood == Mood.LISTENING) scroll.post { scroll.fullScroll(View.FOCUS_DOWN) }
        else scroll.scrollTo(0, 0)
        if (refreshActions) {
            menu.removeAllViews()
            menu.actions()
        }
        menu.visibility = if (expanded) View.VISIBLE else View.GONE
        positionBubble()
        if (mood != Mood.ASKING && mood != Mood.THINKING) row.postDelayed(collapse, 5000)
    }

    private fun positionBubble() {
        // Keep the mascot attached while dragging so Android keeps dispatching touch events.
        if (handle.parent == null) row.addView(handle, dp(65), dp(65))
        if (folded || (row.indexOfChild(bubble) == 0) != onRight) {
            row.removeView(tail)
            row.removeView(bubble)
        }
        if (!folded && bubble.parent == null) {
            row.addView(tail, if (onRight) 0 else 1, LinearLayout.LayoutParams(dp(12), dp(12)).apply {
                if (onRight) leftMargin = -dp(7) else rightMargin = -dp(7)
            })
            row.addView(bubble, if (onRight) 0 else 2)
        }
        position.gravity = Gravity.TOP or if (onRight) Gravity.END else Gravity.START
        if (row.parent == null) wm.addView(row, position) else wm.updateViewLayout(row, position)
    }

    private fun LinearLayout.icon(icon: Int, label: String, color: Int, action: () -> Unit) {
        addView(ImageButton(context).apply {
            background = pill(color)
            setImageResource(icon)
            contentDescription = label
            setOnClickListener { action() }
        }, dp(48), dp(48))
    }

    private fun LinearLayout.button(title: String, color: Int, action: () -> Unit) {
        addView(TextView(context).apply {
            background = pill(color)
            setTextColor(Color.WHITE)
            text = title
            textSize = 15f
            gravity = Gravity.CENTER
            setOnClickListener { isEnabled = false; action() }
        }, LinearLayout.LayoutParams(dp(81), dp(48)).apply { marginStart = dp(4) })
    }

    private inner class DragHandle(context: Context) : FrameLayout(context) {
        private var startX = 0f
        private var startY = 0f
        private var startTop = 0
        private var moved = false
        init { isClickable = true }

        override fun performClick(): Boolean {
            super.performClick()
            row.removeCallbacks(collapse)
            done?.invoke()
            if (!row.isAttachedToWindow) return true
            folded = false
            expanded = !expanded
            menu.visibility = if (expanded) VISIBLE else GONE
            contentDescription = if (expanded) "Nimbus, hide controls" else "Nimbus, show controls"
            positionBubble()
            if (!expanded) row.postDelayed(collapse, 3000)
            return true
        }

        override fun onTouchEvent(event: MotionEvent): Boolean {
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    row.removeCallbacks(collapse)
                    startX = event.rawX
                    startY = event.rawY
                    startTop = position.y
                    moved = false
                }
                MotionEvent.ACTION_MOVE -> {
                    if (!moved && abs(event.rawX - startX) < dp(5) && abs(event.rawY - startY) < dp(5)) return true
                    moved = true
                    val real = DisplayCalibration.realBounds(context)
                    position.y = (startTop + event.rawY - startY).roundToInt()
                        .coerceIn(real.top, (real.bottom - row.height).coerceAtLeast(real.top))
                    val right = event.rawX > real.centerX
                    if (right != onRight) {
                        onRight = right
                        positionBubble()
                    } else wm.updateViewLayout(row, position)
                    dockCursor()
                }
                MotionEvent.ACTION_UP -> if (!moved) performClick()
            }
            return true
        }
    }
}
