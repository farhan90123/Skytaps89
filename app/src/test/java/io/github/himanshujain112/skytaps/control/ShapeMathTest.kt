package io.github.himanshujain112.skytaps.control

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.hypot

class ShapeMathTest {

    @Test
    fun generatesAllSupportedShapesWithinDisplayBounds() {
        val w = 1080
        val h = 2400
        for (shape in ShapeMath.supportedShapes) {
            val segments = ShapeMath.shapeStrokes(shape, 540f, 1200f, 220f, w, h)
            assertNotNull("Expected strokes for $shape", segments)
            assertTrue("Expected non-empty strokes for $shape", segments!!.isNotEmpty())
            for (seg in segments) {
                assertTrue("Expected >= 2 pts for $shape", seg.points.size >= 2)
                for (pt in seg.points) {
                    assertTrue("$shape x out of bounds: ${pt.x}", pt.x in 0f..w.toFloat())
                    assertTrue("$shape y out of bounds: ${pt.y}", pt.y in 0f..h.toFloat())
                }
            }
        }
    }

    @Test
    fun unknownShapeReturnsNull() {
        assertNull(ShapeMath.shapeStrokes("tesseract", 500f, 500f, 150f, 1080, 2400))
    }

    @Test
    fun arrowAndGridProduceMultiStrokeSegments() {
        val arrow = ShapeMath.shapeStrokes("arrow", 200f, 500f, 180f, 1080, 2400, ScreenPoint(700f, 500f))!!
        assertEquals(2, arrow.size)
        val grid = ShapeMath.shapeStrokes("grid", 540f, 1200f, 240f, 1080, 2400)!!
        assertEquals(4, grid.size)
    }

    @Test
    fun pinchOutExpandsAndPinchInContractsSymmetrically() {
        val center = ScreenPoint(540f, 1200f)
        val (out1, out2) = ShapeMath.pinchStrokes(center, "out", 300f, 1080, 2400)
        val outStartDist = hypot((out2.first.x - out1.first.x).toDouble(), (out2.first.y - out1.first.y).toDouble())
        val outEndDist = hypot((out2.second.x - out1.second.x).toDouble(), (out2.second.y - out1.second.y).toDouble())
        assertTrue("Pinch out should expand fingers ($outStartDist -> $outEndDist)", outEndDist > outStartDist * 3.0)

        val (in1, in2) = ShapeMath.pinchStrokes(center, "in", 300f, 1080, 2400)
        val inStartDist = hypot((in2.first.x - in1.first.x).toDouble(), (in2.first.y - in1.first.y).toDouble())
        val inEndDist = hypot((in2.second.x - in1.second.x).toDouble(), (in2.second.y - in1.second.y).toDouble())
        assertTrue("Pinch in should contract fingers ($inStartDist -> $inEndDist)", inStartDist > inEndDist * 3.0)
    }

    @Test
    fun pinchClampsNearEdges() {
        val corner = ScreenPoint(10f, 10f)
        val (f1, f2) = ShapeMath.pinchStrokes(corner, "out", 260f, 1080, 2400)
        listOf(f1.first, f1.second, f2.first, f2.second).forEach { pt ->
            assertTrue(pt.x in 8f..1072f)
            assertTrue(pt.y in 8f..2392f)
        }
    }
}
