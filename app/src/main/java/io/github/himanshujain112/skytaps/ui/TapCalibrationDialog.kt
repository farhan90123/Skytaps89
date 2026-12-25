package io.github.himanshujain112.skytaps.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import io.github.himanshujain112.skytaps.R
import io.github.himanshujain112.skytaps.control.DisplayCalibration
import io.github.himanshujain112.skytaps.control.PhoneService
import io.github.himanshujain112.skytaps.control.ScreenPoint
import kotlin.math.roundToInt

/**
 * Full-bleed interactive tap calibration pad to verify display coordinates, cutout alignment,
 * and normalized (0..1000) -> physical pixel mapping against the live cursor overlay.
 */
@Composable
internal fun TapCalibrationDialog(onDismiss: () -> Unit) {
    val context = LocalContext.current
    val realBounds = remember { DisplayCalibration.realBounds(context) }
    var lastLocal by remember { mutableStateOf<Offset?>(null) }
    var lastScreen by remember { mutableStateOf<ScreenPoint?>(null) }
    var padOrigin by remember { mutableStateOf(Offset.Zero) }
    var padWidth by remember { mutableIntStateOf(1) }
    var padHeight by remember { mutableIntStateOf(1) }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false)
    ) {
        Box(
            Modifier
                .fillMaxSize()
                .background(Ink)
                .onGloballyPositioned { coords ->
                    padOrigin = coords.positionInRoot()
                    padWidth = coords.size.width.coerceAtLeast(1)
                    padHeight = coords.size.height.coerceAtLeast(1)
                }
                .pointerInput(Unit) {
                    detectTapGestures { offset ->
                        lastLocal = offset
                        lastScreen = ScreenPoint(padOrigin.x + offset.x, padOrigin.y + offset.y)
                    }
                }
        ) {
            Canvas(Modifier.fillMaxSize()) {
                val cols = 5
                val rows = 10
                val stepX = size.width / cols
                val stepY = size.height / rows
                val gridColor = Color.White.copy(alpha = 0.14f)
                for (c in 1 until cols) {
                    drawLine(gridColor, Offset(stepX * c, 0f), Offset(stepX * c, size.height), strokeWidth = 1f)
                }
                for (r in 1 until rows) {
                    drawLine(gridColor, Offset(0f, stepY * r), Offset(size.width, stepY * r), strokeWidth = 1f)
                }

                // Target bullseyes at corners and center
                val targets = listOf(
                    Offset(size.width * 0.2f, size.height * 0.25f),
                    Offset(size.width * 0.8f, size.height * 0.25f),
                    Offset(size.width * 0.5f, size.height * 0.5f),
                    Offset(size.width * 0.2f, size.height * 0.75f),
                    Offset(size.width * 0.8f, size.height * 0.75f)
                )
                targets.forEach { pt ->
                    drawCircle(Color(0xFF6DF1CA).copy(alpha = 0.5f), radius = 26f, center = pt, style = Stroke(width = 2.5f))
                    drawCircle(Color(0xFF6DF1CA), radius = 5f, center = pt)
                }

                lastLocal?.let { pt ->
                    drawLine(Color(0xFFFFC857), Offset(pt.x - 42f, pt.y), Offset(pt.x + 42f, pt.y), strokeWidth = 3f)
                    drawLine(Color(0xFFFFC857), Offset(pt.x, pt.y - 42f), Offset(pt.x, pt.y + 42f), strokeWidth = 3f)
                    drawCircle(Color(0xFFFFC857), radius = 22f, center = pt, style = Stroke(width = 3f))
                }
            }

            Surface(
                shape = RoundedCornerShape(20.dp),
                color = Color.White.copy(alpha = 0.95f),
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .padding(horizontal = 20.dp, vertical = 32.dp)
                    .safeDrawingPadding()
                    .widthIn(max = 460.dp)
                    .fillMaxWidth()
            ) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Text("Tap Calibration Pad", Modifier.weight(1f), fontWeight = FontWeight.Bold, fontSize = 17.sp, color = Ink)
                        IconButton(onClick = onDismiss) {
                            Glyph(R.drawable.ic_close, Ink, 20, "Close calibration pad")
                        }
                    }
                    Text(
                        "Display ${realBounds.width}×${realBounds.height}px · Tap any bullseye to inspect coordinates.",
                        fontSize = 12.sp,
                        color = Subtle
                    )
                    lastScreen?.let { pt ->
                        val nx = ((pt.x - realBounds.left) / realBounds.width.coerceAtLeast(1) * 1000f).roundToInt().coerceIn(0, 1000)
                        val ny = ((pt.y - realBounds.top) / realBounds.height.coerceAtLeast(1) * 1000f).roundToInt().coerceIn(0, 1000)
                        Surface(shape = RoundedCornerShape(10.dp), color = Mist, modifier = Modifier.fillMaxWidth()) {
                            Text(
                                "Raw: (${pt.x.roundToInt()}, ${pt.y.roundToInt()}) px   ·   Norm: ($nx, $ny) / 1000",
                                fontFamily = FontFamily.Monospace,
                                fontSize = 12.sp,
                                color = Purple,
                                modifier = Modifier.padding(10.dp)
                            )
                        }
                    }
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(
                            onClick = {
                                val target = lastScreen ?: ScreenPoint(
                                    (padOrigin.x + padWidth * 0.5f),
                                    (padOrigin.y + padHeight * 0.5f)
                                )
                                PhoneService.current.value?.testCursorTapAt(target)
                            },
                            enabled = PhoneService.current.value != null,
                            shape = RoundedCornerShape(12.dp),
                            modifier = Modifier.weight(1f).heightIn(min = 48.dp).testTag("calibration_test_pointer_button")
                        ) {
                            Text("Test Cursor", fontWeight = FontWeight.SemiBold)
                        }
                        OutlinedButton(
                            onClick = onDismiss,
                            shape = RoundedCornerShape(12.dp),
                            modifier = Modifier.heightIn(min = 48.dp)
                        ) {
                            Text("Done")
                        }
                    }
                }
            }
        }
    }
}
