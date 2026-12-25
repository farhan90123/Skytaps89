package io.github.himanshujain112.skytaps.control

import org.junit.Assert.*
import org.junit.Test

class GestureMathTest {
    @Test fun normalizedCoordinatesScaleAndClamp() {
        val center = GestureMath.normalizedToPx(500, 500, 1080, 2400)
        assertEquals(540f, center.x, 0.5f)
        assertEquals(1200f, center.y, 0.5f)

        val clamped = GestureMath.normalizedToPx(1500, -100, 1000, 2000)
        assertEquals(1000f, clamped.x, 0.5f)
        assertEquals(0f, clamped.y, 0.5f)
    }

    @Test fun clampsGesturePointsToExclusiveDisplayEdgesAndNonZeroOrigins() {
        val bounds = Box(100, 40, 1100, 2040)
        val clamped = GestureMath.clampToBounds(ScreenPoint(1200f, -10f), bounds)
        assertEquals(1099f, clamped.x, 0f)
        assertEquals(40f, clamped.y, 0f)
    }

    @Test fun pinchStrokesPreserveNonZeroDisplayOrigin() {
        val bounds = Box(100, 50, 1180, 2450)
        val local = ShapeMath.pinchStrokes(ScreenPoint(500f, 950f), "out", 300f, 1080, 2400)
        val physical = GestureMath.pinchStrokes(ScreenPoint(600f, 1000f), "out", 300f, bounds)
        assertEquals(local.first.first.x + 100f, physical.first.first.x, 0f)
        assertEquals(local.first.first.y + 50f, physical.first.first.y, 0f)
        assertEquals(local.second.second.x + 100f, physical.second.second.x, 0f)
        assertEquals(local.second.second.y + 50f, physical.second.second.y, 0f)
    }

    @Test fun parsesCoordsAndPolylines() {
        val pts = GestureMath.parseCoords("250, 500, 750, 500", 2, 1000, 2000)
        assertNotNull(pts)
        assertEquals(250f, pts!![0].x, 0.5f)
        assertEquals(1000f, pts[0].y, 0.5f)
        assertEquals(750f, pts[1].x, 0.5f)

        val poly = GestureMath.parsePolyline("[[0,0],[500,500],[1000,1000]]", 1000, 1000)
        assertNotNull(poly)
        assertEquals(3, poly!!.size)
        assertEquals(500f, poly[1].x, 0.5f)
        assertNull(GestureMath.parsePolyline("500", 1000, 1000))
    }

    @Test fun generatesCircleArrowAndBoxHitTest() {
        val circle = GestureMath.circlePoints(100f, 100f, 50f, steps = 16)
        assertEquals(17, circle.size)
        val (shaft, heads) = GestureMath.arrowPoints(ScreenPoint(0f, 0f), ScreenPoint(100f, 0f), 20f)
        assertEquals(2, shaft.size)
        assertEquals(1, heads.size)
        assertEquals(3, heads[0].size)

        val box = Box(100, 200, 300, 400)
        assertTrue(GestureMath.isInsideBox(ScreenPoint(150f, 250f), box))
        assertFalse(GestureMath.isInsideBox(ScreenPoint(50f, 250f), box))
    }
}
