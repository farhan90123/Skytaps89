package io.github.himanshujain112.skytaps.control

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DisplayCalibrationTest {

    private fun item(
        label: String,
        bounds: String,
        clickable: Boolean = true,
        password: Boolean = false
    ) = Item(
        label = label,
        clickable = clickable,
        editable = password,
        scrollable = false,
        bounds = bounds,
        viewId = "",
        password = password
    )

    @Test
    fun normalizedToViewportPxRespectsNonZeroOriginAndClamps() {
        val viewport = Box(left = 120, top = 80, right = 1120, bottom = 2080)
        val center = DisplayCalibration.normalizedToViewportPx(500, 500, viewport)
        assertEquals(620f, center.x, 0.5f)
        assertEquals(1080f, center.y, 0.5f)

        val clamped = DisplayCalibration.normalizedToViewportPx(-50, 1500, viewport)
        assertEquals(120f, clamped.x, 0.5f)
        assertEquals(2080f, clamped.y, 0.5f)
    }

    @Test
    fun snapToClickableTargetPicksTightestContainingBoxAndExcludesRootContainer() {
        val screen = Screen(
            app = "com.example.app",
            window = 1,
            items = listOf(
                item("Root", "0 0 1000 2000"),
                item("Card", "100 200 900 600"),
                item("Install", "600 320 840 440")
            )
        )
        val snapped = DisplayCalibration.snapToClickableTarget(ScreenPoint(625f, 340f), screen)
        assertEquals("Install", snapped.label)
        assertEquals(2, snapped.itemIndex)
        assertNotNull(snapped.snapBox)
        assertEquals(720f, snapped.point.x, 0.5f)
        assertEquals(380f, snapped.point.y, 0.5f)
    }

    @Test
    fun snapToClickableTargetSnapsWithinToleranceAndKeepsFarPointExact() {
        val screen = Screen(
            app = "com.example.app",
            window = 1,
            items = listOf(
                item("Root", "0 0 1000 2000"),
                item("Send", "400 500 600 580")
            )
        )
        val near = DisplayCalibration.snapToClickableTarget(ScreenPoint(410f, 482f), screen, tolerancePx = 28f)
        assertEquals("Send", near.label)
        assertEquals(500f, near.point.x, 0.5f)
        assertEquals(540f, near.point.y, 0.5f)

        val far = DisplayCalibration.snapToClickableTarget(ScreenPoint(100f, 100f), screen, tolerancePx = 28f)
        assertNull(far.snapBox)
        assertEquals(100f, far.point.x, 0.5f)
        assertEquals(100f, far.point.y, 0.5f)

        val siblings = Screen(
            app = "com.example.app",
            window = 1,
            items = listOf(
                item("Cancel", "100 500 200 540"),
                item("Send", "400 500 600 580")
            )
        )
        val snappedSend = DisplayCalibration.snapToClickableTarget(ScreenPoint(420f, 520f), siblings)
        assertEquals("Send", snappedSend.label)
    }

    @Test
    fun goalHintPreventsSnappingAcrossGapOntoWrongButton() {
        val screen = Screen(
            app = "com.example.app",
            window = 1,
            items = listOf(
                item("Root", "0 0 1000 2000"),
                item("Cancel", "400 500 600 580")
            )
        )
        val raw = ScreenPoint(410f, 482f)
        // Searching for "Install" must NEVER yank onto a neighboring "Cancel" button.
        val wrongBlocked = DisplayCalibration.snapToClickableTarget(
            raw = raw,
            screen = screen,
            tolerancePx = 28f,
            goalHint = "Install"
        )
        assertNull(wrongBlocked.snapBox)
        assertEquals(raw.x, wrongBlocked.point.x, 0.5f)
        assertEquals(raw.y, wrongBlocked.point.y, 0.5f)

        // Matching goalHint snaps cleanly and marks labelMatched = true.
        val matched = DisplayCalibration.snapToClickableTarget(
            raw = raw,
            screen = screen,
            tolerancePx = 28f,
            goalHint = "Cancel"
        )
        assertEquals("Cancel", matched.label)
        assertTrue(matched.labelMatched)
    }

    @Test
    fun goalHintKeepsExactVisionPointInsideDifferentlyLabeledControl() {
        val screen = Screen(
            app = "com.example.app",
            window = 1,
            items = listOf(
                item("Root", "0 0 1000 2000"),
                item("Cancel", "400 500 600 580")
            )
        )
        val raw = ScreenPoint(425f, 520f)
        val result = DisplayCalibration.snapToClickableTarget(
            raw = raw,
            screen = screen,
            tolerancePx = 28f,
            goalHint = "Install"
        )
        assertNull(result.snapBox)
        assertEquals(raw.x, result.point.x, 0f)
        assertEquals(raw.y, result.point.y, 0f)
    }

    @Test
    fun rawCoordinateTapDoesNotSnapOutsideOrIntoLargeCards() {
        val screen = Screen(
            app = "com.example.app",
            window = 1,
            items = listOf(
                item("Root", "0 0 1080 2400"),
                item("Big Card", "40 200 1040 900"),
                item("Icon", "800 300 920 420")
            )
        )
        // Inside Big Card, outside Icon -> maxSnap limits keep exact raw coordinate!
        val rawOnCard = ScreenPoint(220f, 350f)
        val result = DisplayCalibration.snapToClickableTarget(
            raw = rawOnCard,
            screen = screen,
            tolerancePx = 0f,
            maxSnapWidthPx = 400,
            maxSnapHeightPx = 220
        )
        assertNull(result.snapBox)
        assertEquals(rawOnCard.x, result.point.x, 0.5f)
        assertEquals(rawOnCard.y, result.point.y, 0.5f)
    }

    @Test
    fun zoomCropBoxClampsAndMapsNormalizedCoordsBackToExactPhysicalPixels() {
        val viewport = Box(left = 0, top = 100, right = 1000, bottom = 2100)
        val crop = DisplayCalibration.computeCropBox(viewport, nx = 500, ny = 500, fraction = 0.40f)
        assertEquals(300, crop.left)
        assertEquals(700, crop.right)
        assertEquals(700, crop.top)
        assertEquals(1500, crop.bottom)

        val exactCenter = DisplayCalibration.cropNormalizedToViewportPx(500, 500, crop)
        assertEquals(500f, exactCenter.x, 0.5f)
        assertEquals(1100f, exactCenter.y, 0.5f)

        // Edge target clamps cleanly inside viewport.
        val edgeCrop = DisplayCalibration.computeCropBox(viewport, nx = 10, ny = 990, fraction = 0.30f)
        assertEquals(viewport.left, edgeCrop.left)
        assertEquals(viewport.bottom, edgeCrop.bottom)
    }

    @Test
    fun snapToClickableTargetRefusesPasswordBoxes() {
        val screen = Screen(
            app = "com.example.app",
            window = 1,
            items = listOf(
                item("Container", "0 0 1000 2000"),
                item("Password", "100 400 900 520", clickable = true, password = true)
            )
        )
        val raw = ScreenPoint(250f, 460f)
        val result = DisplayCalibration.snapToClickableTarget(raw, screen)
        assertNull(result.snapBox)
        assertNull(result.itemIndex)
        assertEquals(raw.x, result.point.x, 0.5f)
        assertEquals(raw.y, result.point.y, 0.5f)
    }

    @Test
    fun safeRectCenterClipsToScreenBounds() {
        val screenBounds = Box(0, 0, 1080, 2400)
        val offscreenBottom = Box(100, 2300, 300, 2600)
        val safe = DisplayCalibration.safeRectCenter(offscreenBottom, screenBounds)
        assertEquals(200f, safe.x, 0.5f)
        assertEquals(2350f, safe.y, 0.5f)
    }

    @Test
    fun hashDistanceAndScreenChangeThresholdsWork() {
        val base = 0b1010_1100L
        assertEquals(0, DisplayCalibration.hashDistance(base, base))
        assertFalse(DisplayCalibration.isScreenChanged(base, base, threshold = 3))

        val twoBits = base xor 0b0000_0011L
        assertEquals(2, DisplayCalibration.hashDistance(base, twoBits))
        assertFalse(DisplayCalibration.isScreenChanged(base, twoBits, threshold = 3))

        val threeBits = base xor 0b0000_0111L
        assertEquals(3, DisplayCalibration.hashDistance(base, threeBits))
        assertTrue(DisplayCalibration.isScreenChanged(base, threeBits, threshold = 3))

        assertTrue(DisplayCalibration.isScreenChanged(null, base))
        assertTrue(DisplayCalibration.isScreenChanged(base, null))
    }
}
