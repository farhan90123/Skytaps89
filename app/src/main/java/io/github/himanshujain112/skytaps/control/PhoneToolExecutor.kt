package io.github.himanshujain112.skytaps.control

import android.graphics.Rect
import android.view.accessibility.AccessibilityNodeInfo
import io.github.himanshujain112.skytaps.Skytaps
import io.github.himanshujain112.skytaps.chat.UserNotice
import io.github.himanshujain112.skytaps.intelligence.ActionTraceBus
import io.github.himanshujain112.skytaps.intelligence.SavedRoutine
import io.github.himanshujain112.skytaps.intelligence.TraceCategory
import io.github.himanshujain112.skytaps.intelligence.TraceStatus
import io.github.himanshujain112.skytaps.intelligence.ZoomRefineMode
import kotlinx.coroutines.delay
import org.json.JSONObject

internal val instantToolActions = setOf(
    "open_store", "open_settings", "open_maps", "open_url", "set_alarm", "set_timer",
    "volume", "brightness", "flashlight", "media",
    "copy", "paste", "select_all", "undo", "press_enter", "read_clipboard",
    "tap_xy", "long_press_xy", "swipe", "drag", "draw", "pinch", "draw_shape", "vision_tap",
    "read_screen_text", "wait_for_change",
    "remember", "recall", "forget", "run_routine", "save_routine",
    "annotate", "clear_annotations"
)

/** Actions that are naturally repeatable (drawing strokes, swiping, scrolling, adjusting volume, editing, etc.). */
internal val repeatableToolActions = setOf(
    "draw", "draw_shape", "pinch", "swipe", "drag", "tap_xy", "long_press_xy",
    "down", "up", "back", "wait", "wait_for_change",
    "volume", "brightness", "flashlight", "media",
    "copy", "paste", "select_all", "undo", "press_enter", "clear_text", "append_text",
    "remember", "recall", "forget",
    "annotate", "clear_annotations", "batch"
)

internal fun kindFromActionName(action: String): Kind? = when (action) {
    "open_store" -> Kind.OPEN_STORE
    "open_settings" -> Kind.OPEN_SETTINGS
    "open_maps" -> Kind.OPEN_MAPS
    "open_url" -> Kind.OPEN_URL
    "set_alarm" -> Kind.SET_ALARM
    "set_timer" -> Kind.SET_TIMER
    "volume" -> Kind.VOLUME
    "brightness" -> Kind.BRIGHTNESS
    "flashlight" -> Kind.FLASHLIGHT
    "media" -> Kind.MEDIA
    "copy" -> Kind.COPY
    "paste" -> Kind.PASTE
    "select_all" -> Kind.SELECT_ALL
    "undo" -> Kind.UNDO
    "press_enter" -> Kind.PRESS_ENTER
    "clear_text" -> Kind.CLEAR_TEXT
    "append_text" -> Kind.APPEND_TEXT
    "read_clipboard" -> Kind.READ_CLIPBOARD
    "tap_xy" -> Kind.TAP_XY
    "long_press_xy" -> Kind.LONG_PRESS_XY
    "swipe" -> Kind.SWIPE
    "drag" -> Kind.DRAG
    "draw" -> Kind.DRAW
    "pinch" -> Kind.PINCH
    "draw_shape" -> Kind.DRAW_SHAPE
    "vision_tap" -> Kind.VISION_TAP
    "read_screen_text" -> Kind.READ_SCREEN_TEXT
    "wait_for_change" -> Kind.WAIT_FOR_CHANGE
    "remember" -> Kind.REMEMBER
    "recall" -> Kind.RECALL
    "forget" -> Kind.FORGET
    "run_routine" -> Kind.RUN_ROUTINE
    "save_routine" -> Kind.SAVE_ROUTINE
    "annotate" -> Kind.ANNOTATE
    "clear_annotations" -> Kind.CLEAR_ANNOTATIONS
    else -> null
}

/** Runs instant intent, device, clipboard, calibrated gesture, OCR, watcher, memory, routine, and vision tools. */
internal suspend fun PhoneService.runExtendedAction(
    action: String,
    args: JSONObject,
    screen: Screen?,
    node: AccessibilityNodeInfo? = null,
    recordStep: Boolean = true,
    guard: () -> Unit = {}
): String {
    guard()
    val app = application as Skytaps
    val tuning = app.settings.current
    overlay.setCursorOptions(tuning.cursorTrail, tuning.snapHalo)
    val density = resources.displayMetrics.density
    val bounds = DisplayCalibration.realBounds(this)
    val text = args.optString("text")
    val value = args.optString("value").ifBlank { text }
    val label = args.optString("label")
    val duration = args.optLong("duration_ms", 0L)
    val rawMaxW = (220f * density).toInt()
    val rawMaxH = (84f * density).toInt()
    val startedAt = System.currentTimeMillis()

    val outcome = when (action) {
        "open_store" -> {
            suppressOwnEvents(900)
            IntentTools.openStore(this, text).also { delay(480) }
        }
        "open_settings" -> {
            suppressOwnEvents(900)
            val section = args.optString("setting").ifBlank { text }
            IntentTools.openSettings(this, section).also { delay(380) }
        }
        "open_maps" -> {
            suppressOwnEvents(900)
            IntentTools.openMaps(this, text).also { delay(480) }
        }
        "open_url" -> {
            suppressOwnEvents(900)
            IntentTools.openUrl(this, text).also { delay(480) }
        }
        "set_alarm" -> IntentTools.setAlarm(this, text, label)
        "set_timer" -> IntentTools.setTimer(this, text, label)
        "volume" -> deviceHub.volume(value)
        "brightness" -> deviceHub.brightness(value)
        "flashlight" -> deviceHub.flashlight(value)
        "media" -> deviceHub.media(value)
        "read_clipboard" -> {
            val clip = deviceHub.readClipboard()
            if (clip.isEmpty()) "Clipboard is empty." else "Clipboard: $clip"
        }
        "copy" -> deviceHub.editCommand(Kind.COPY, node)
        "paste" -> deviceHub.editCommand(Kind.PASTE, node)
        "select_all" -> deviceHub.editCommand(Kind.SELECT_ALL, node)
        "undo" -> deviceHub.editCommand(Kind.UNDO, node)
        "press_enter" -> deviceHub.editCommand(Kind.PRESS_ENTER, node)
        "clear_text" -> deviceHub.editCommand(Kind.CLEAR_TEXT, node)
        "append_text" -> deviceHub.editCommand(Kind.APPEND_TEXT, node, text)
        "tap_xy" -> {
            val raw = resolvePoint(args, text, bounds)
                ?: throw UserNotice("Provide x and y coordinates (0..1000) to tap.")
            val snapped = DisplayCalibration.snapToClickableTarget(
                raw = raw,
                screen = screen,
                tolerancePx = 0f,
                goalHint = label,
                maxSnapWidthPx = rawMaxW,
                maxSnapHeightPx = rawMaxH
            )
            val accessibleTarget = snapped.itemIndex?.let { index ->
                screen?.let { it to index }
            }
            if (accessibleTarget != null) {
                val (currentScreen, index) = accessibleTarget
                val targetLabel = currentScreen.items[index].label
                val after = act(currentScreen, Step(Kind.TAP, index), guard)
                val verified = after != currentScreen
                ActionTraceBus.record(
                    TraceCategory.TAP,
                    "Coordinate request used Accessibility",
                    detail = "Accessible target selected",
                    latencyMs = (System.currentTimeMillis() - startedAt).toInt(),
                    status = if (verified) TraceStatus.OK else TraceStatus.WARN,
                    keyRole = "Accessibility"
                )
                if (verified) "Tapped “${targetLabel.take(48)}”." else "Tap sent; no visible change."
            } else {
                if (requiresExplicitConfirmation(label.ifBlank { text })) {
                    throw UserNotice("That action needs confirmation, but no matching Accessibility control is available. Handle it on screen.")
                }
                runCalibratedTap(
                    snapped.point,
                    snapped.snapBox,
                    screen,
                    if (duration > 0) duration else 60L,
                    CursorAccent.TAP,
                    if (snapped.label.isNotBlank()) "Tapped “${snapped.label.take(48)}”." else "Tapped target."
                ).also {
                    ActionTraceBus.record(
                        TraceCategory.TAP,
                        it,
                        detail = "(${snapped.point.x.toInt()},${snapped.point.y.toInt()})",
                        latencyMs = (System.currentTimeMillis() - startedAt).toInt(),
                        status = TraceStatus.OK
                    )
                }
            }
        }
        "long_press_xy" -> {
            val raw = resolvePoint(args, text, bounds)
                ?: throw UserNotice("Provide x and y coordinates (0..1000) to hold.")
            val snapped = DisplayCalibration.snapToClickableTarget(
                raw = raw,
                screen = screen,
                tolerancePx = 0f,
                goalHint = label,
                maxSnapWidthPx = rawMaxW,
                maxSnapHeightPx = rawMaxH
            )
            val ms = if (duration > 0) duration else 680L
            overlay.avoidPoint(snapped.point)
            overlay.pointAt(snapped.point, snapped.snapBox, CursorAccent.HOLD)
            delay(150)
            suppressOwnEvents(ms + 950L)
            val ok = gestures.longPressAt(snapped.point, screen, ms)
            overlay.acted()
            if (!ok) throw UserNotice("The gesture was cancelled.")
            delay(220)
            "Pressed and held target."
        }
        "swipe", "drag" -> {
            val pair = resolvePair(args, text, bounds)
                ?: throw UserNotice("Provide start (x1,y1) and end (x2,y2) coordinates.")
            val ms = if (duration > 0) duration else if (action == "drag") 680L else 340L
            overlay.avoidPoint(pair.first)
            overlay.traceCursor(listOf(pair.first, pair.second), ms)
            suppressOwnEvents(ms + 950L)
            val ok = if (action == "drag") gestures.drag(pair.first, pair.second, screen, ms)
                else gestures.swipe(pair.first, pair.second, screen, ms)
            overlay.acted()
            if (!ok) throw UserNotice("The gesture was cancelled.")
            delay(240)
            val msg = if (action == "drag") "Dragged." else "Swiped."
            ActionTraceBus.record(TraceCategory.GESTURE, msg, latencyMs = (System.currentTimeMillis() - startedAt).toInt())
            msg
        }
        "draw" -> {
            val rawPoints = args.optString("points").ifBlank { text }
            val pts = GestureMath.parsePolyline(rawPoints, bounds.width, bounds.height)
                ?.map { ScreenPoint(it.x + bounds.left, it.y + bounds.top) }
                ?: throw UserNotice("Provide at least two points to draw.")
            val ms = if (duration > 0) duration else (pts.size * 90L).coerceIn(260L, 2800L)
            overlay.avoidPoint(pts.first())
            overlay.traceCursor(pts, ms)
            suppressOwnEvents(ms + 950L)
            val ok = gestures.drawPath(pts, screen, ms)
            overlay.acted()
            if (!ok) throw UserNotice("Drawing gesture was cancelled.")
            delay(180)
            ActionTraceBus.record(TraceCategory.GESTURE, "Drew freehand path (${pts.size} pts)", latencyMs = (System.currentTimeMillis() - startedAt).toInt())
            "Drew path."
        }
        "pinch" -> {
            val center = resolvePoint(args, "", bounds)
                ?: ScreenPoint(bounds.centerX.toFloat(), bounds.centerY.toFloat())
            val dir = args.optString("direction").ifBlank { text }.ifBlank { "out" }
            val spreadNorm = args.optDouble("spread", 260.0).coerceIn(80.0, 450.0)
            val spreadPx = (spreadNorm / 1000.0 * minOf(bounds.width, bounds.height)).toFloat()
            val ms = if (duration > 0) duration else 440L
            overlay.avoidPoint(center)
            overlay.pointAt(center, null, CursorAccent.DRAW)
            suppressOwnEvents(ms + 950L)
            val ok = gestures.pinch(center, dir, screen, spreadPx, ms)
            overlay.acted()
            if (!ok) throw UserNotice("Pinch gesture was cancelled.")
            delay(220)
            val msg = if (dir.lowercase() in setOf("in", "zoom_out", "shrink", "smaller")) "Zoomed out." else "Zoomed in."
            ActionTraceBus.record(TraceCategory.GESTURE, "Pinch ($dir) — $msg", latencyMs = (System.currentTimeMillis() - startedAt).toInt())
            msg
        }
        "draw_shape" -> {
            val shapeName = args.optString("shape").ifBlank { text }.trim()
            if (shapeName.isEmpty()) throw UserNotice("Specify a shape: circle, rectangle, square, triangle, line, arrow, star, heart, spiral, or grid.")
            val center = resolvePoint(args, "", bounds)
                ?: ScreenPoint(bounds.centerX.toFloat(), bounds.centerY.toFloat())
            val endPt = if (args.has("x2") && args.has("y2")) {
                DisplayCalibration.normalizedToViewportPx(args.optDouble("x2"), args.optDouble("y2"), bounds)
            } else null
            val radiusNorm = args.optDouble("spread", 180.0).coerceIn(50.0, 420.0)
            val radiusPx = (radiusNorm / 1000.0 * minOf(bounds.width, bounds.height)).toFloat()
            val localCenter = ScreenPoint(center.x - bounds.left, center.y - bounds.top)
            val localEnd = endPt?.let { ScreenPoint(it.x - bounds.left, it.y - bounds.top) }
            val segments = ShapeMath.shapeStrokes(shapeName, localCenter.x, localCenter.y, radiusPx, bounds.width, bounds.height, localEnd)
                ?.map { seg -> StrokeSegment(seg.points.map { ScreenPoint(it.x + bounds.left, it.y + bounds.top) }) }
                ?: throw UserNotice("Unknown shape “$shapeName”. Try circle, rectangle, triangle, star, heart, arrow, spiral, or grid.")
            val perStroke = if (duration > 0) duration else 360L
            overlay.avoidPoint(center)
            overlay.traceCursor(segments.first().points, perStroke)
            suppressOwnEvents((perStroke + 80L) * segments.size + 950L)
            val ok = gestures.drawStrokes(segments, screen, perStroke)
            overlay.acted()
            if (!ok) throw UserNotice("Shape drawing was cancelled.")
            delay(200)
            val msg = "Drew $shapeName."
            ActionTraceBus.record(TraceCategory.GESTURE, msg, detail = "${segments.size} stroke(s)", latencyMs = (System.currentTimeMillis() - startedAt).toInt())
            msg
        }
        "vision_tap" -> {
            val goal = text.ifBlank { label }.trim()
            if (goal.isEmpty()) throw UserNotice("Describe the target to tap by seeing.")
            visionTapTarget(goal, screen, guard)
        }
        "read_screen_text" -> {
            val focus = text.ifBlank { label }.trim()
            if (hasVisiblePasswordField()) throw UserNotice("Can’t read text on a screen with a password field.")
            val winId = screen?.window ?: rootInActiveWindow?.windowId
            val frame = captureFallbackFrame(winId)
                ?: throw UserNotice("Couldn’t capture the screen for OCR.")
            guard()
            val ocr = app.gemini.readScreenText(frame.jpeg, focus)
            val latency = (System.currentTimeMillis() - startedAt).toInt()
            ActionTraceBus.record(TraceCategory.OCR, "Read screen text", detail = "Text returned to the current request",
                latencyMs = latency, keyRole = "Fast")
            if (ocr.isBlank()) "No readable text found on screen." else "Screen text: $ocr"
        }
        "wait_for_change" -> {
            val targetText = text.trim()
            val timeoutMs = args.optLong("timeout_ms", 5_000L).coerceIn(500L, 15_000L)
            val winId = screen?.window ?: rootInActiveWindow?.windowId
            val startHash = if (!hasVisiblePasswordField()) captureQuickHash(winId) else null
            val beforeScreen = screen ?: runCatching { readScreen().view }.getOrNull()
            var matched = false
            var changed = false
            val deadline = System.currentTimeMillis() + timeoutMs
            while (System.currentTimeMillis() < deadline) {
                delay(380)
                guard()
                val nowScreen = runCatching { readScreen().view }.getOrNull()
                if (targetText.isNotEmpty() && nowScreen != null) {
                    val found = nowScreen.items.any { it.label.contains(targetText, ignoreCase = true) }
                    if (found) {
                        matched = true
                        changed = true
                        break
                    }
                }
                if (targetText.isEmpty() && beforeScreen != null && nowScreen != null && nowScreen != beforeScreen) {
                    changed = true
                    break
                }
                val nowHash = if (!hasVisiblePasswordField()) captureQuickHash(winId) else null
                if (startHash != null && nowHash != null && DisplayCalibration.isScreenChanged(startHash, nowHash, threshold = 3)) {
                    changed = true
                    if (targetText.isEmpty()) break
                }
            }
            val waited = (System.currentTimeMillis() - startedAt).toInt()
            val msg = when {
                matched -> "Found “${targetText.take(40)}” after ${waited}ms."
                changed && targetText.isNotEmpty() -> "Screen updated after ${waited}ms (didn’t see “${targetText.take(36)}”)."
                changed -> "Screen updated after ${waited}ms."
                targetText.isNotEmpty() -> "Timed out waiting for “${targetText.take(36)}”."
                else -> "Screen didn’t change within ${waited}ms."
            }
            ActionTraceBus.record(TraceCategory.WAIT, msg, latencyMs = waited, status = if (changed) TraceStatus.OK else TraceStatus.WARN)
            msg
        }
        "remember" -> {
            val rawKey = args.optString("key").ifBlank { text.substringBefore('=', "").trim() }
            val rawVal = args.optString("value").ifBlank {
                if (text.contains('=')) text.substringAfter('=').trim() else ""
            }
            val saved = try {
                app.memory.remember(rawKey, rawVal, screen?.app.orEmpty())
            } catch (e: IllegalArgumentException) {
                throw UserNotice(e.message ?: "Couldn’t save that memory item.")
            }
            ActionTraceBus.record(TraceCategory.MEMORY, "Saved “${saved.key}”", detail = saved.value.take(60))
            "Remembered “${saved.key}”."
        }
        "recall" -> {
            val query = args.optString("key").ifBlank { text }.trim()
            val items = app.memory.recall(query)
            ActionTraceBus.record(TraceCategory.MEMORY, "Recalled ${items.size} item(s)", detail = query)
            if (items.isEmpty()) {
                if (query.isEmpty()) "Memory is empty." else "Nothing saved matching “$query”."
            } else {
                "Memory: " + items.take(10).joinToString("; ") { "${it.key}=${it.value}" }
            }
        }
        "forget" -> {
            val key = args.optString("key").ifBlank { text }.trim()
            val ok = app.memory.forget(key)
            ActionTraceBus.record(TraceCategory.MEMORY, if (ok) "Forgot “$key”" else "No memory “$key”")
            if (ok) "Forgot “$key”." else "Nothing found for “$key”."
        }
        "save_routine" -> {
            val name = args.optString("name").ifBlank { text }.trim()
            val trigger = args.optString("trigger").trim()
            val saved = try {
                app.routines.saveLastExecuted(name, trigger)
            } catch (e: IllegalArgumentException) {
                throw UserNotice(e.message ?: "Run a few steps first before saving a routine.")
            }
            ActionTraceBus.record(TraceCategory.ROUTINE, "Saved routine “${saved.name}”", detail = "${saved.steps.size} steps")
            "Saved routine “${saved.name}” (${saved.steps.size} steps)."
        }
        "run_routine" -> {
            val query = args.optString("name").ifBlank { text }.trim()
            val routine = app.routines.find(query)
                ?: throw UserNotice("No saved routine matches “$query”.")
            replayRoutine(routine, guard)
        }
        "annotate" -> {
            overlayAnnotations.show(args, screen)
            if (label.isNotBlank()) "Highlighted “$label”." else "Added on-screen highlight."
        }
        "clear_annotations" -> {
            overlayAnnotations.clear()
            "Cleared on-screen highlights."
        }
        else -> throw UserNotice("Unsupported action: $action")
    }

    if (recordStep) {
        app.routines.recordExecutedStep(action, args, fallbackGoal = label.ifBlank { text.take(60) })
    }
    return outcome
}

/** Replays a saved routine with self-healing: if a step fails, retries via visionTapTarget when a fallback label exists. */
internal suspend fun PhoneService.replayRoutine(routine: SavedRoutine, guard: () -> Unit): String {
    val app = application as Skytaps
    var succeeded = 0
    var healed = 0
    val start = System.currentTimeMillis()
    ActionTraceBus.record(TraceCategory.ROUTINE, "Running “${routine.name}”", detail = "${routine.steps.size} steps")
    for ((idx, step) in routine.steps.withIndex()) {
        guard()
        overlay.busy("Routine ${routine.name} · ${idx + 1}/${routine.steps.size}", ::cancelAction)
        val stepArgs = step.toArgs()
        val current = runCatching { readScreen().view }.getOrNull()
        try {
            if (step.action == "wait") {
                delay(stepArgs.optLong("duration_ms", 500L).coerceIn(100L, 4000L))
            } else if (step.action in instantToolActions) {
                runExtendedAction(step.action, stepArgs, current, recordStep = false, guard = guard)
            } else {
                val decoded = kindFromActionName(step.action)
                if (decoded != null) {
                    runExtendedAction(step.action, stepArgs, current, recordStep = false, guard = guard)
                }
            }
            succeeded++
        } catch (e: Exception) {
            if (e is kotlinx.coroutines.CancellationException) throw e
            val fallback = step.fallbackGoal.ifBlank { stepArgs.optString("label").ifBlank { stepArgs.optString("text") } }
            if (fallback.isNotBlank()) {
                val fresh = runCatching { readScreen().view }.getOrNull()
                val healedMsg = runCatching { visionTapTarget(fallback, fresh, guard) }.getOrNull()
                if (healedMsg != null) {
                    healed++
                    succeeded++
                    ActionTraceBus.record(TraceCategory.ROUTINE, "Self-healed step ${idx + 1}", detail = fallback, status = TraceStatus.RETRY)
                    continue
                }
            }
            val msg = "Routine “${routine.name}” stopped at step ${idx + 1}: ${e.message.orEmpty().take(60)}"
            app.routines.markRan(routine.id, "Stopped @ ${idx + 1}")
            ActionTraceBus.record(TraceCategory.ROUTINE, msg, status = TraceStatus.WARN)
            return msg
        }
    }
    val elapsed = (System.currentTimeMillis() - start).toInt()
    val summary = buildString {
        append("Finished “${routine.name}” ($succeeded/${routine.steps.size} steps")
        if (healed > 0) append(", $healed self-healed")
        append(").")
    }
    app.routines.markRan(routine.id, if (healed > 0) "OK ($healed healed)" else "OK")
    ActionTraceBus.record(TraceCategory.ROUTINE, summary, latencyMs = elapsed, status = TraceStatus.OK)
    return summary
}

internal suspend fun PhoneService.runExtendedStep(
    step: Step,
    screen: Screen?,
    node: AccessibilityNodeInfo?,
    guard: () -> Unit
): String {
    val args = JSONObject().put("action", step.kind.name.lowercase()).put("text", step.text)
    if (step.target >= 0) args.put("target", step.target)
    return runExtendedAction(step.kind.name.lowercase(), args, screen, node, guard = guard)
}

/**
 * Closed-loop, two-stage coarse-to-fine precision vision tapper:
 * Honors AgentSettings (zoomMode: AUTO / ALWAYS / OFF, tapSettleMs).
 */
internal suspend fun PhoneService.visionTapTarget(goal: String, screen: Screen?, guard: () -> Unit): String {
    guard()
    val app = application as Skytaps
    val tuning = app.settings.current
    val settleBase = tuning.tapSettleMs.toLong()
    val startedAt = System.currentTimeMillis()
    val density = resources.displayMetrics.density
    val windowId = screen?.window ?: rootInActiveWindow?.windowId
    val snapTolerance = 8f * density
    val maxSnapW = (320f * density).toInt()
    val maxSnapH = (120f * density).toInt()

    // Only trust cached live-watch coordinates when the screen pixels genuinely still match.
    val candidateSnapshot = visionWatch.latestFresh(maxAgeMs = 5_000L, windowId = windowId)
    val cachedTarget = candidateSnapshot?.findBestTarget(goal)
    val currentHash = if (cachedTarget != null) captureQuickHash(windowId) else null
    val cacheStillValid = cachedTarget != null && candidateSnapshot != null &&
        currentHash != null && DisplayCalibration.hashDistance(candidateSnapshot.frameHash, currentHash) <= 2

    var beforeHash: Long? = if (cacheStillValid) currentHash else null
    val firstPoint = if (cacheStillValid && cachedTarget != null) {
        cachedTarget.point
    } else {
        val (frame, hash) = captureFrameWithHash(windowId, allowCache = false)
            ?: throw UserNotice("Couldn’t capture the screen for vision targeting.")
        beforeHash = hash
        guard()
        val coarse = app.gemini.locateTarget(goal, frame.jpeg)
            ?: throw UserNotice("Couldn’t locate “${goal.take(50)}” on screen.")
        guard()
        val coarsePx = DisplayCalibration.normalizedToViewportPx(coarse.first, coarse.second, frame.viewport)
        val probeSnap = DisplayCalibration.snapToClickableTarget(
            raw = coarsePx,
            screen = screen,
            tolerancePx = snapTolerance,
            goalHint = goal,
            maxSnapWidthPx = maxSnapW,
            maxSnapHeightPx = maxSnapH
        )
        val shouldZoom = when (tuning.zoomMode) {
            ZoomRefineMode.ALWAYS -> true
            ZoomRefineMode.OFF -> false
            ZoomRefineMode.AUTO -> !probeSnap.labelMatched
        }
        if (!shouldZoom && probeSnap.labelMatched) {
            probeSnap.point
        } else if (!shouldZoom) {
            coarsePx
        } else {
            val crop = cropFrameForRefinement(frame, coarse.first, coarse.second, fraction = 0.34f)
            if (crop != null) {
                val refined = runCatching { app.gemini.refineTarget(goal, crop.first) }.getOrNull()
                if (refined != null) {
                    DisplayCalibration.cropNormalizedToViewportPx(refined.first, refined.second, crop.second)
                } else coarsePx
            } else coarsePx
        }
    }

    val firstSnap = DisplayCalibration.snapToClickableTarget(
        raw = firstPoint,
        screen = screen,
        tolerancePx = snapTolerance,
        goalHint = goal,
        maxSnapWidthPx = maxSnapW,
        maxSnapHeightPx = maxSnapH
    )
    ensureVisionTargetStillCurrent(screen, windowId, beforeHash, guard)
    if (screen != null && firstSnap.itemIndex != null) {
        val target = screen.items[firstSnap.itemIndex]
        val after = act(screen, Step(Kind.TAP, firstSnap.itemIndex), guard)
        val verified = after != screen
        ActionTraceBus.record(
            TraceCategory.TAP,
            "Vision target used Accessibility",
            latencyMs = (System.currentTimeMillis() - startedAt).toInt(),
            status = if (verified) TraceStatus.OK else TraceStatus.WARN,
            keyRole = "Accessibility"
        )
        return if (verified) "Tapped “${target.label.take(50)}”."
        else "Tap sent to “${target.label.take(50)}”; the screen didn’t visibly change."
    }
    if (requiresExplicitConfirmation(goal)) {
        throw UserNotice("That action needs confirmation, but no matching Accessibility control is available. Handle it on screen.")
    }
    runCalibratedTap(firstSnap.point, firstSnap.snapBox, screen, 65L, CursorAccent.TAP, "")
    val delays1 = listOf((settleBase * 0.45).toLong().coerceAtLeast(100L), (settleBase * 0.75).toLong(), settleBase)
    if (waitForScreenChange(screen, windowId, beforeHash, guard, delays1)) {
        val elapsed = (System.currentTimeMillis() - startedAt).toInt()
        ActionTraceBus.record(
            TraceCategory.TAP,
            "Vision tap completed",
            detail = if (cacheStillValid) "cached dHash hit" else "zoom=${tuning.zoomMode.title}",
            latencyMs = elapsed,
            status = TraceStatus.OK,
            keyRole = "Fast"
        )
        return "Tapped “${goal.take(50)}”."
    }

    // Attempt 2: Fresh screenshot + forced Stage 2 Zoom-Crop refinement with amber retry halo.
    guard()
    overlay.busy("Refining tap on “${goal.take(36)}”…", ::cancelAction)
    val freshWin = rootInActiveWindow?.windowId ?: windowId
    val (freshFrame, freshHash) = captureFrameWithHash(freshWin, allowCache = false)
        ?: return "Tapped “${goal.take(50)}”. Check the screen."
    val freshScreen = runCatching { readScreen().view }.getOrNull()
    guard()
    val retryCoarse = app.gemini.locateTarget(goal, freshFrame.jpeg)
        ?: return "Tapped “${goal.take(50)}”. Couldn’t confirm a screen change."
    guard()
    val retryPoint = cropFrameForRefinement(freshFrame, retryCoarse.first, retryCoarse.second, fraction = 0.30f)?.let { crop ->
        val fine = runCatching { app.gemini.refineTarget(goal, crop.first) }.getOrNull()
        if (fine != null) DisplayCalibration.cropNormalizedToViewportPx(fine.first, fine.second, crop.second)
        else DisplayCalibration.normalizedToViewportPx(retryCoarse.first, retryCoarse.second, freshFrame.viewport)
    } ?: DisplayCalibration.normalizedToViewportPx(retryCoarse.first, retryCoarse.second, freshFrame.viewport)

    val refinedSnap = DisplayCalibration.snapToClickableTarget(
        raw = retryPoint,
        screen = freshScreen,
        tolerancePx = snapTolerance,
        goalHint = goal,
        maxSnapWidthPx = maxSnapW,
        maxSnapHeightPx = maxSnapH
    )
    ensureVisionTargetStillCurrent(freshScreen, freshWin, freshHash, guard)
    runCalibratedTap(refinedSnap.point, refinedSnap.snapBox, freshScreen, 70L, CursorAccent.RETRY, "")
    val delays2 = listOf((settleBase * 0.5).toLong().coerceAtLeast(140L), settleBase, (settleBase * 1.35).toLong())
    val changedOnRetry = waitForScreenChange(freshScreen, freshWin, freshHash, guard, delays2)
    val totalMs = (System.currentTimeMillis() - startedAt).toInt()
    ActionTraceBus.record(
        TraceCategory.TAP,
        "Vision tap recovery",
        detail = if (changedOnRetry) "confirmed on retry" else "no visual diff",
        latencyMs = totalMs,
        status = if (changedOnRetry) TraceStatus.RETRY else TraceStatus.WARN,
        keyRole = "Fast"
    )
    return if (changedOnRetry) "Tapped “${goal.take(50)}”."
    else "Tapped “${goal.take(50)}”, but the screen didn’t visibly change."
}

private suspend fun PhoneService.ensureVisionTargetStillCurrent(
    expectedScreen: Screen?,
    windowId: Int?,
    expectedHash: Long?,
    guard: () -> Unit
) {
    guard()
    if (expectedHash == null) throw UserNotice("Couldn’t verify the screen before tapping.")
    if (expectedScreen != null && runCatching { readScreen().view }.getOrNull() != expectedScreen)
        throw UserNotice("The screen changed while locating the target. Observe it again before tapping.")
    val currentHash = captureQuickHash(windowId)
    if (currentHash == null || DisplayCalibration.isScreenChanged(expectedHash, currentHash, threshold = 3))
        throw UserNotice("The screen changed while locating the target. Observe it again before tapping.")
}

private suspend fun PhoneService.waitForScreenChange(
    beforeScreen: Screen?,
    windowId: Int?,
    beforeHash: Long?,
    guard: () -> Unit,
    delays: List<Long>
): Boolean {
    for (wait in delays) {
        delay(wait)
        guard()
        val nowScreen = runCatching { readScreen().view }.getOrNull()
        if (beforeScreen != null && nowScreen != null && nowScreen != beforeScreen) return true
        val nowHash = captureQuickHash(windowId)
        if (beforeHash != null && nowHash != null &&
            DisplayCalibration.isScreenChanged(beforeHash, nowHash, threshold = 3)
        ) return true
    }
    return false
}

private suspend fun PhoneService.runCalibratedTap(
    point: ScreenPoint,
    snapBox: Box?,
    screen: Screen?,
    durationMs: Long,
    mode: CursorAccent,
    successMessage: String
): String {
    overlay.avoidPoint(point)
    overlay.pointAt(point, snapBox, mode)
    delay(145)
    suppressOwnEvents(durationMs + 900L)
    val ok = gestures.tapAt(point, screen, durationMs)
    overlay.acted()
    if (!ok) throw UserNotice("The tap gesture was cancelled.")
    return successMessage
}

internal suspend fun PhoneService.retryClickAsGesture(bounds: String, screen: Screen): Boolean {
    val rect = Rect.unflattenFromString(bounds) ?: return false
    if (rect.isEmpty) return false
    val real = DisplayCalibration.realBounds(this)
    val box = Box(rect.left, rect.top, rect.right, rect.bottom)
    val pt = DisplayCalibration.safeRectCenter(box, real)
    overlay.avoidPoint(pt)
    overlay.pointAt(pt, box, CursorAccent.RETRY)
    delay(130)
    suppressOwnEvents(950)
    val ok = gestures.tapAt(pt, screen, 65L)
    overlay.acted()
    return ok
}

private fun resolvePoint(args: JSONObject, text: String, bounds: Box): ScreenPoint? {
    if (args.has("x") && args.has("y")) {
        val x = args.optDouble("x", Double.NaN)
        val y = args.optDouble("y", Double.NaN)
        if (!x.isNaN() && !y.isNaN()) return DisplayCalibration.normalizedToViewportPx(x, y, bounds)
    }
    return GestureMath.parseCoords(text, 1, bounds.width, bounds.height)
        ?.singleOrNull()
        ?.let { ScreenPoint(it.x + bounds.left, it.y + bounds.top) }
}

private fun resolvePair(args: JSONObject, text: String, bounds: Box): Pair<ScreenPoint, ScreenPoint>? {
    if (args.has("x1") && args.has("y1") && args.has("x2") && args.has("y2")) {
        val x1 = args.optDouble("x1", Double.NaN)
        val y1 = args.optDouble("y1", Double.NaN)
        val x2 = args.optDouble("x2", Double.NaN)
        val y2 = args.optDouble("y2", Double.NaN)
        if (!x1.isNaN() && !y1.isNaN() && !x2.isNaN() && !y2.isNaN()) {
            return DisplayCalibration.normalizedToViewportPx(x1, y1, bounds) to
                DisplayCalibration.normalizedToViewportPx(x2, y2, bounds)
        }
    }
    val pts = GestureMath.parseCoords(text, 2, bounds.width, bounds.height) ?: return null
    return ScreenPoint(pts[0].x + bounds.left, pts[0].y + bounds.top) to
        ScreenPoint(pts[1].x + bounds.left, pts[1].y + bounds.top)
}
