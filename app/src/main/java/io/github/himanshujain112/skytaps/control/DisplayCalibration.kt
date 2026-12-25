package io.github.himanshujain112.skytaps.control

import android.content.Context
import android.graphics.Bitmap
import android.view.WindowManager
import kotlin.math.hypot
import kotlin.math.min
import kotlin.math.roundToInt

internal data class SnappedTarget(
    val point: ScreenPoint,
    val snapBox: Box?,
    val label: String,
    val itemIndex: Int?,
    val labelMatched: Boolean = false
)

/**
 * Physical display coordinate calibration, goal-aware precision snapping,
 * coarse-to-fine zoom crop geometry, and fast 64-bit perceptual frame hashing.
 */
internal object DisplayCalibration {
    /** Returns the full physical screen bounds (including nav/status bars & cutouts). */
    fun realBounds(context: Context): Box {
        val wm = context.getSystemService(WindowManager::class.java)
        val rect = wm.currentWindowMetrics.bounds
        return if (rect.width() > 0 && rect.height() > 0) {
            Box(rect.left, rect.top, rect.right, rect.bottom)
        } else {
            val dm = context.resources.displayMetrics
            Box(0, 0, dm.widthPixels.coerceAtLeast(1), dm.heightPixels.coerceAtLeast(1))
        }
    }

    /** Converts normalized 0..1000 coordinates into exact physical display pixels inside [viewport]. */
    fun normalizedToViewportPx(nx: Number, ny: Number, viewport: Box): ScreenPoint {
        val cx = nx.toDouble().coerceIn(0.0, 1000.0) / 1000.0 * viewport.width.coerceAtLeast(1)
        val cy = ny.toDouble().coerceIn(0.0, 1000.0) / 1000.0 * viewport.height.coerceAtLeast(1)
        return ScreenPoint((viewport.left + cx).toFloat(), (viewport.top + cy).toFloat())
    }

    /** Computes a clamped zoom-crop region inside [viewport] centered around normalized ([nx], [ny]). */
    fun computeCropBox(viewport: Box, nx: Int, ny: Int, fraction: Float = 0.34f): Box {
        val f = fraction.coerceIn(0.18f, 0.70f)
        val cropW = (viewport.width * f).roundToInt().coerceIn(1, viewport.width.coerceAtLeast(1))
        val cropH = (viewport.height * f).roundToInt().coerceIn(1, viewport.height.coerceAtLeast(1))
        val center = normalizedToViewportPx(nx, ny, viewport)
        val left = (center.x - cropW / 2f).roundToInt()
            .coerceIn(viewport.left, (viewport.right - cropW).coerceAtLeast(viewport.left))
        val top = (center.y - cropH / 2f).roundToInt()
            .coerceIn(viewport.top, (viewport.bottom - cropH).coerceAtLeast(viewport.top))
        return Box(left, top, left + cropW, top + cropH)
    }

    /** Maps normalized 0..1000 coordinates inside [cropBox] back to exact physical display pixels. */
    fun cropNormalizedToViewportPx(cropNx: Number, cropNy: Number, cropBox: Box): ScreenPoint =
        normalizedToViewportPx(cropNx, cropNy, cropBox)

    /**
     * Precision snapping:
     * - Refuses to snap onto password fields.
     * - Excludes giant root containers covering >55% of the screen span.
     * - For raw coordinate taps (tolerancePx == 0f): snaps ONLY when strictly inside a compact
     *   control (within [maxSnapWidthPx] x [maxSnapHeightPx]), preserving exact canvas/custom coords.
     * - For vision taps (goalHint non-blank): prefers label-matching nodes and never snaps across
     *   an edge gap onto a control whose label contradicts [goalHint].
     */
    fun snapToClickableTarget(
        raw: ScreenPoint,
        screen: Screen?,
        tolerancePx: Float = 0f,
        goalHint: String = "",
        maxSnapWidthPx: Int = Int.MAX_VALUE,
        maxSnapHeightPx: Int = Int.MAX_VALUE
    ): SnappedTarget {
        if (screen == null) return SnappedTarget(raw, null, "", null)
        // Refuse to snap onto password fields even if raw is right on top of one.
        val insidePassword = screen.items.any { item ->
            item.password && item.box()?.let { GestureMath.isInsideBox(raw, it) } == true
        }
        if (insidePassword) return SnappedTarget(raw, null, "", null)

        val candidates = screen.items.mapIndexedNotNull { index, item ->
            if (!item.clickable || item.password) return@mapIndexedNotNull null
            val box = item.box() ?: return@mapIndexedNotNull null
            if (box.area <= 0L) return@mapIndexedNotNull null
            Triple(index, item, box)
        }
        if (candidates.isEmpty()) return SnappedTarget(raw, null, "", null)

        // Infer screen span so giant root containers are excluded without dropping normal sibling buttons.
        val allBoxes = screen.items.mapNotNull { it.box() }
        val spanArea = if (allBoxes.isNotEmpty()) {
            val w = (allBoxes.maxOf { it.right } - allBoxes.minOf { it.left }).toLong().coerceAtLeast(1L)
            val h = (allBoxes.maxOf { it.bottom } - allBoxes.minOf { it.top }).toLong().coerceAtLeast(1L)
            w * h
        } else 0L
        val maxReasonableArea = if (spanArea > 0L) (spanArea * 0.55).toLong() else Long.MAX_VALUE
        val eligible = candidates.filter { (_, _, box) ->
            (box.area <= maxReasonableArea || candidates.size == 1) &&
                box.width <= maxSnapWidthPx &&
                box.height <= maxSnapHeightPx
        }
        val goalTokens = tokenize(goalHint)

        // 1) Prefer the smallest eligible clickable box that strictly contains raw.
        val containing = eligible.filter { (_, _, box) -> GestureMath.isInsideBox(raw, box) }
        if (containing.isNotEmpty()) {
            val best = if (goalTokens.isNotEmpty()) {
                val matching = containing.filter { (_, item, _) -> labelScore(item.label, goalTokens) > 0 }
                matching.maxWithOrNull(compareBy({ labelScore(it.second.label, goalTokens) }, { -it.third.area }))
                    ?: containing.minByOrNull { it.third.area }
            } else {
                containing.minByOrNull { it.third.area }
            }
            if (best != null) {
                val (idx, item, box) = best
                val matched = goalTokens.isNotEmpty() && labelScore(item.label, goalTokens) > 0
                // If vision gave a goalHint and a large unlabeled/mismatched container contains raw,
                // keep the exact raw coordinate instead of jumping to the container's geometric center!
                val mismatchWide = goalTokens.isNotEmpty() && !matched &&
                    item.label.isNotBlank() && labelScore(item.label, goalTokens) == 0 &&
                    (box.width > maxSnapWidthPx * 0.65 || box.height > maxSnapHeightPx * 0.65)
                return if (mismatchWide) {
                    SnappedTarget(raw, null, "", null, labelMatched = false)
                } else {
                    SnappedTarget(
                        ScreenPoint(box.centerX.toFloat(), box.centerY.toFloat()),
                        box,
                        item.label,
                        idx,
                        labelMatched = matched
                    )
                }
            }
        }

        // 2) Only snap across a gap when tolerancePx > 0 and (if goalHint given) the label actually matches.
        if (tolerancePx > 0f) {
            val nearest = eligible.mapNotNull { entry ->
                val (_, item, box) = entry
                val score = if (goalTokens.isNotEmpty()) labelScore(item.label, goalTokens) else 0
                if (goalTokens.isNotEmpty() && item.label.isNotBlank() && score == 0) {
                    return@mapNotNull null
                }
                val dx = when {
                    raw.x < box.left -> box.left - raw.x
                    raw.x > box.right -> raw.x - box.right
                    else -> 0f
                }
                val dy = when {
                    raw.y < box.top -> box.top - raw.y
                    raw.y > box.bottom -> raw.y - box.bottom
                    else -> 0f
                }
                val dist = hypot(dx, dy)
                if (dist <= tolerancePx) Triple(dist, score, entry) else null
            }.minWithOrNull(compareBy({ -it.second }, { it.first }))?.third

            if (nearest != null) {
                val (idx, item, box) = nearest
                val matched = goalTokens.isNotEmpty() && labelScore(item.label, goalTokens) > 0
                return SnappedTarget(
                    ScreenPoint(box.centerX.toFloat(), box.centerY.toFloat()),
                    box,
                    item.label,
                    idx,
                    labelMatched = matched
                )
            }
        }
        return SnappedTarget(raw, null, "", null, labelMatched = false)
    }

    private fun tokenize(text: String): Set<String> =
        text.lowercase()
            .replace(Regex("[^a-z0-9]+"), " ")
            .split(' ')
            .filter { it.length >= 2 }
            .toSet()

    private fun labelScore(label: String, goalTokens: Set<String>): Int {
        if (label.isBlank() || goalTokens.isEmpty()) return 0
        val tokens = tokenize(label)
        return tokens.intersect(goalTokens).size
    }

    /** Fast 64-bit difference hash (dHash) over a 9x8 downscaled bitmap for instant change detection. */
    fun computeDHash(bitmap: Bitmap): Long {
        val scaled = Bitmap.createScaledBitmap(bitmap, 9, 8, false)
        return try {
            var hash = 0L
            var bit = 0
            for (y in 0 until 8) {
                for (x in 0 until 8) {
                    val left = luminance(scaled.getPixel(x, y))
                    val right = luminance(scaled.getPixel(x + 1, y))
                    if (left > right) hash = hash or (1L shl bit)
                    bit++
                }
            }
            hash
        } finally {
            if (scaled !== bitmap) scaled.recycle()
        }
    }

    /** Hamming distance between two 64-bit dHashes (0 = identical, >3 = meaningful visual change). */
    fun hashDistance(a: Long, b: Long): Int = java.lang.Long.bitCount(a xor b)

    fun isScreenChanged(beforeHash: Long?, afterHash: Long?, threshold: Int = 3): Boolean {
        if (beforeHash == null || afterHash == null) return true
        return hashDistance(beforeHash, afterHash) >= threshold
    }

    private fun luminance(color: Int): Int {
        val r = (color shr 16) and 0xFF
        val g = (color shr 8) and 0xFF
        val b = color and 0xFF
        return (r * 30 + g * 59 + b * 11) / 100
    }

    /** Converts a target rect center clipped to real screen bounds into a safe tap point. */
    fun safeRectCenter(box: Box, screenBounds: Box): ScreenPoint {
        val left = maxOf(box.left, screenBounds.left)
        val top = maxOf(box.top, screenBounds.top)
        val right = min(box.right, screenBounds.right)
        val bottom = min(box.bottom, screenBounds.bottom)
        if (right <= left || bottom <= top) return ScreenPoint(box.centerX.toFloat(), box.centerY.toFloat())
        return ScreenPoint((left + right) / 2f, (top + bottom) / 2f)
    }
}
