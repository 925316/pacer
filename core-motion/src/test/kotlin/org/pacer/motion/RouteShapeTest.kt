package org.pacer.motion

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs
import kotlin.math.sin

/** Tests for [RouteShape] - the arc-length curvature / heading profile and its density invariance. */
class RouteShapeTest {

    private val mPerDeg = GeoMath.METERS_PER_DEGREE_LAT

    private fun denseStraight(n: Int, lengthMeters: Double = 600.0): List<GeoPoint> =
        (0..n).map { i ->
            val f = i.toDouble() / n
            GeoPoint(0.12 * sin(i * 1.7) / mPerDeg, f * lengthMeters / mPerDeg)
        }

    private fun shapeOf(points: List<GeoPoint>): RouteShape =
        RouteShape.from(RoutePath(SerpentineDeviation.smoothCenterline(points, 0.5, 1.0)))

    @Test
    fun `a straight line has near-zero curvature`() {
        val shape = shapeOf(denseStraight(200, 600.0))
        var s = 0.0
        while (s <= shape.totalLengthMeters) {
            assertTrue("curvature too high on a straight line: ${shape.curvatureAt(s)}", abs(shape.curvatureAt(s)) < 0.05)
            s += 5.0
        }
    }

    @Test
    fun `a right-angle corner has a signed curvature spike`() {
        // East then north: a left turn (bearing 90 -> 0), so the signed curvature is negative.
        val pts = listOf(
            GeoPoint(0.0, 0.0),
            GeoPoint(0.0, 300.0 / mPerDeg),
            GeoPoint(300.0 / mPerDeg, 300.0 / mPerDeg),
        )
        val shape = shapeOf(pts)
        var minCurv = 0.0
        var s = 0.0
        while (s <= shape.totalLengthMeters) {
            minCurv = minOf(minCurv, shape.curvatureAt(s))
            s += 0.5
        }
        assertTrue("no sharp corner found: minCurv=$minCurv", minCurv < -10.0)
        val corners = shape.corners(15.0)
        assertTrue("expected one turn", corners.isNotEmpty())
        assertEquals("left turn should be sign -1", -1, corners.first().sign)
        assertTrue("turn should be ~90 deg: ${corners.first().turnDeg}", abs(corners.first().turnDeg - 90.0) < 15.0)
    }

    @Test
    fun `heading change ahead matches the turn model on a corner`() {
        val pts = listOf(
            GeoPoint(0.0, 0.0),
            GeoPoint(0.0, 300.0 / mPerDeg),
            GeoPoint(300.0 / mPerDeg, 300.0 / mPerDeg),
        )
        val shape = shapeOf(pts)
        val cornerS = shape.corners(15.0).first().sMeters
        // A 20 m window straddling the corner should integrate the whole ~90 degree bend.
        val change = shape.headingChangeAhead(cornerS - 10.0, 20.0)
        assertTrue("heading change=$change", abs(abs(change) - 90.0) < 20.0)
        // Same bend measured the other way must agree in magnitude.
        val turn = TurnModel.headingChangeDegrees(90.0, 0.0)
        assertTrue("TurnModel disagrees: $turn", abs(turn - abs(change)) < 20.0)
    }

    @Test
    fun `shape is density invariant`() {
        val a = shapeOf(denseStraight(100, 600.0))
        val b = shapeOf(denseStraight(300, 600.0))
        assertEquals("total length differs by density", a.totalLengthMeters, b.totalLengthMeters, 1e-4)
        var s = 0.0
        while (s <= a.totalLengthMeters) {
            assertEquals("curvature differs by density at $s", a.curvatureAt(s), b.curvatureAt(s), 1e-6)
            s += 7.0
        }
    }
}
