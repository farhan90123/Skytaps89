package io.github.himanshujain112.skytaps.control

import android.accessibilityservice.AccessibilityService
import android.app.KeyguardManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Rect
import android.os.Build
import android.view.Display
import androidx.core.graphics.scale
import io.github.himanshujain112.skytaps.Skytaps
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.ByteArrayOutputStream
import java.util.Base64
import kotlin.coroutines.resume
import kotlin.math.roundToInt

/**
 * Serializes AccessibilityService.takeScreenshot calls across VisionWatchEngine,
 * live frames, and precision tap verification so Android's screenshot rate-limiter
 * never drops calls or returns silent nulls.
 */
private object ScreenshotCoordinator {
    val mutex = Mutex()
    @Volatile var lastCaptureMs = 0L
    @Volatile var lastWindowId: Int? = null
    @Volatile var lastResult: Pair<VisualFrame, Long>? = null
    const val MIN_INTERVAL_MS = 320L
    const val CAPTURE_TIMEOUT_MS = 3_000L
}

/**
 * Fast, change-aware in-memory live screen frames.
 * Only skips password screens, OS permission controllers, and locked states — ordinary focused
 * text fields (AI prompts, chats, search bars) stay visible for live vision.
 */
internal fun PhoneService.frames(): Flow<String> = flow {
    var lastHash: Long? = null
    var lastWindow: Int? = null
    while (currentCoroutineContext().isActive) {
        val emitted = withContext(Dispatchers.Main.immediate) {
            try {
                if (visualPlanning || privateInteraction) return@withContext null
                if (getSystemService(KeyguardManager::class.java).isKeyguardLocked) return@withContext null
                val root = rootInActiveWindow ?: return@withContext null
                val pkg = root.packageName?.toString().orEmpty().lowercase()
                if (pkg.isEmpty() || pkg == packageName.lowercase() || pkg.contains("permissioncontroller")) return@withContext null
                if (hasVisiblePasswordField()) return@withContext null
                val winId = root.windowId
                val captured = captureFrameWithHash(winId, allowCache = true) ?: return@withContext null
                val (frame, hash) = captured
                if (winId == lastWindow && !DisplayCalibration.isScreenChanged(lastHash, hash, threshold = 2)) {
                    return@withContext null
                }
                if (hasVisiblePasswordField() || privateInteraction) return@withContext null
                lastHash = hash
                lastWindow = winId
                frame.jpeg
            } catch (_: SecurityException) {
                null
            } catch (_: IllegalArgumentException) {
                null
            }
        }
        if (emitted != null) emit(emitted)
        delay(450)
    }
}

internal data class VisualFrame(val jpeg: String, val viewport: Box)

internal suspend fun PhoneService.visualFrame(screen: Screen): VisualFrame? {
    val before = readScreen()
    if (privateInteraction || !before.allowImage || before.view != screen) return null
    val captured = captureFrameWithHash(screen.window, allowCache = false) ?: return null
    val after = readScreen()
    return captured.first.takeIf { !privateInteraction && after.allowImage && after.view == screen }
}

/** Captures an in-memory screenshot for fallback vision targeting using exact physical display bounds. */
internal suspend fun PhoneService.captureFallbackFrame(windowId: Int? = rootInActiveWindow?.windowId): VisualFrame? =
    captureFrameWithHash(windowId, allowCache = false)?.first

/**
 * Captures an in-memory screenshot plus its 64-bit dHash in a single software-safe pass.
 * When [allowCache] is true, reuses a frame captured within the last 320ms on the same window
 * to avoid Android's ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT throttling.
 */
internal suspend fun PhoneService.captureFrameWithHash(
    windowId: Int? = rootInActiveWindow?.windowId,
    allowCache: Boolean = true
): Pair<VisualFrame, Long>? = ScreenshotCoordinator.mutex.withLock {
    if (privateInteraction) return@withLock null
    val pkg = rootInActiveWindow?.packageName?.toString().orEmpty().lowercase()
    if (pkg.contains("permissioncontroller")) return@withLock null

    val now = System.currentTimeMillis()
    val age = now - ScreenshotCoordinator.lastCaptureMs
    if (allowCache && age in 0..ScreenshotCoordinator.MIN_INTERVAL_MS &&
        ScreenshotCoordinator.lastWindowId == windowId && ScreenshotCoordinator.lastResult != null
    ) {
        return@withLock ScreenshotCoordinator.lastResult
    }
    if (age < ScreenshotCoordinator.MIN_INTERVAL_MS) {
        delay(ScreenshotCoordinator.MIN_INTERVAL_MS - age)
    }

    val shot = withTimeoutOrNull(ScreenshotCoordinator.CAPTURE_TIMEOUT_MS) {
        if (windowId != null) capture(windowId) else captureDisplay()
    }
    val result = shot ?: return@withLock null
    val pair = result.hardwareBuffer.use { buffer ->
        val physical = DisplayCalibration.realBounds(this)
        val viewport = if (Build.VERSION.SDK_INT >= 34 && windowId != null) {
            val rect = Rect()
            val found = windows.firstOrNull { it.id == windowId }?.getBoundsInScreen(rect)
            if (found != null && rect.width() > 0 && rect.height() > 0 &&
                kotlin.math.abs(rect.width() - buffer.width) <= 2 &&
                kotlin.math.abs(rect.height() - buffer.height) <= 2
            ) Box(rect.left, rect.top, rect.right, rect.bottom)
            else physical
        } else physical
        val quality = (application as Skytaps).settings.current.jpegQuality
        val encoded = withContext(Dispatchers.Default) { result.encodeWithHash(quality) } ?: return@withLock null
        VisualFrame(encoded.first, viewport) to encoded.second
    }
    ScreenshotCoordinator.lastCaptureMs = System.currentTimeMillis()
    ScreenshotCoordinator.lastWindowId = windowId
    ScreenshotCoordinator.lastResult = pair
    pair
}

/** Fast perceptual hash only (throttled safely via ScreenshotCoordinator) for closed-loop tap checks. */
internal suspend fun PhoneService.captureQuickHash(windowId: Int? = rootInActiveWindow?.windowId): Long? =
    ScreenshotCoordinator.mutex.withLock {
        if (privateInteraction) return@withLock null
        val age = System.currentTimeMillis() - ScreenshotCoordinator.lastCaptureMs
        if (age < ScreenshotCoordinator.MIN_INTERVAL_MS) {
            delay(ScreenshotCoordinator.MIN_INTERVAL_MS - age)
        }
        val shot = withTimeoutOrNull(ScreenshotCoordinator.CAPTURE_TIMEOUT_MS) {
            if (windowId != null) capture(windowId) else captureDisplay()
        } ?: return@withLock null
        val result = shot
        val hash = result.hardwareBuffer.use {
            withContext(Dispatchers.Default) {
                val hw = Bitmap.wrapHardwareBuffer(result.hardwareBuffer, result.colorSpace) ?: return@withContext null
                try {
                    val sw = hw.copy(Bitmap.Config.ARGB_8888, false) ?: return@withContext null
                    try {
                        DisplayCalibration.computeDHash(sw)
                    } finally {
                        sw.recycle()
                    }
                } finally {
                    hw.recycle()
                }
            }
        }
        ScreenshotCoordinator.lastCaptureMs = System.currentTimeMillis()
        hash
    }

/**
 * Crops a high-magnification sub-region from an already-captured JPEG frame (zero extra screenshot call!)
 * for Stage 2 coarse-to-fine precision visual targeting.
 */
internal suspend fun cropFrameForRefinement(
    frame: VisualFrame,
    nx: Int,
    ny: Int,
    fraction: Float = 0.34f
): Pair<String, Box>? = withContext(Dispatchers.Default) {
    val cropBox = DisplayCalibration.computeCropBox(frame.viewport, nx, ny, fraction)
    val bytes = runCatching { Base64.getDecoder().decode(frame.jpeg) }.getOrNull() ?: return@withContext null
    val full = BitmapFactory.decodeByteArray(bytes, 0, bytes.size) ?: return@withContext null
    try {
        val sx = full.width.toFloat() / frame.viewport.width.coerceAtLeast(1)
        val sy = full.height.toFloat() / frame.viewport.height.coerceAtLeast(1)
        val left = ((cropBox.left - frame.viewport.left) * sx).roundToInt().coerceIn(0, full.width - 1)
        val top = ((cropBox.top - frame.viewport.top) * sy).roundToInt().coerceIn(0, full.height - 1)
        val w = (cropBox.width * sx).roundToInt().coerceIn(1, full.width - left)
        val h = (cropBox.height * sy).roundToInt().coerceIn(1, full.height - top)
        val cropped = Bitmap.createBitmap(full, left, top, w, h)
        try {
            val scale = minOf(1.6f, 768f / maxOf(cropped.width, cropped.height))
            val outBmp = if (scale > 1.02f || maxOf(cropped.width, cropped.height) > 768) {
                cropped.scale(
                    (cropped.width * scale).roundToInt().coerceAtLeast(1),
                    (cropped.height * scale).roundToInt().coerceAtLeast(1),
                    true
                )
            } else cropped
            try {
                val out = ByteArrayOutputStream()
                if (!outBmp.compress(Bitmap.CompressFormat.JPEG, 78, out)) return@withContext null
                Base64.getEncoder().encodeToString(out.toByteArray()) to cropBox
            } finally {
                if (outBmp !== cropped) outBmp.recycle()
            }
        } finally {
            cropped.recycle()
        }
    } finally {
        full.recycle()
    }
}

private suspend fun PhoneService.captureDisplay(): AccessibilityService.ScreenshotResult? =
    suspendCancellableCoroutine { continuation ->
        val listener = object : AccessibilityService.TakeScreenshotCallback {
            override fun onSuccess(result: AccessibilityService.ScreenshotResult) {
                continuation.resume(result) { _, value, _ -> value.hardwareBuffer.close() }
            }
            override fun onFailure(errorCode: Int) = continuation.resume(null)
        }
        takeScreenshot(Display.DEFAULT_DISPLAY, mainExecutor, listener)
    }

private suspend fun PhoneService.capture(window: Int): AccessibilityService.ScreenshotResult? =
    suspendCancellableCoroutine { continuation ->
        val listener = object : AccessibilityService.TakeScreenshotCallback {
            override fun onSuccess(result: AccessibilityService.ScreenshotResult) {
                continuation.resume(result) { _, value, _ -> value.hardwareBuffer.close() }
            }
            override fun onFailure(errorCode: Int) = continuation.resume(null)
        }
        if (Build.VERSION.SDK_INT >= 34) takeScreenshotOfWindow(window, mainExecutor, listener)
        else takeScreenshot(Display.DEFAULT_DISPLAY, mainExecutor, listener)
    }

private fun AccessibilityService.ScreenshotResult.encodeWithHash(quality: Int = 68): Pair<String, Long>? {
    val hardware = Bitmap.wrapHardwareBuffer(hardwareBuffer, colorSpace) ?: return null
    val software = try {
        hardware.copy(Bitmap.Config.ARGB_8888, false)
    } finally {
        hardware.recycle()
    } ?: return null
    try {
        val scale = minOf(1f, 1024f / maxOf(software.width, software.height))
        val scaled = if (scale < 0.999f) {
            software.scale(
                (software.width * scale).roundToInt().coerceAtLeast(1),
                (software.height * scale).roundToInt().coerceAtLeast(1),
                true
            )
        } else software
        try {
            val hash = DisplayCalibration.computeDHash(scaled)
            val out = ByteArrayOutputStream()
            val q = quality.coerceIn(50, 90)
            if (!scaled.compress(Bitmap.CompressFormat.JPEG, q, out) || out.size() > 580_000) return null
            return Base64.getEncoder().encodeToString(out.toByteArray()) to hash
        } finally {
            if (scaled !== software) scaled.recycle()
        }
    } finally {
        software.recycle()
    }
}
