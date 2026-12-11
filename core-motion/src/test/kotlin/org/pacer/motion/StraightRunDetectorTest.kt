package org.pacer.motion

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin

/** Tests for [StraightRunDetector] - it must find long straight legs and reject curves / short legs. */
class StraightRunDetectorTest {

    private val mPerDeg = GeoMath.METERS_PER_DEGREE_LAT
    private val curvatureThreshold = 0.2 // deg/m, ~radius > 286 m

    private fun shapeOf(points: List<GeoPoint>): RouteShape =
        RouteShape.from(RoutePath(SerpentineDeviation.smoothCenterline(points, 0.5, 1.0)))

    private fun straight(n: Int, lengthMeters: Double): List<GeoPoint> =
        (0..n).map { i ->
            val f = i.toDouble() / n
            GeoPoint(0.0, f * lengthMeters / mPerDeg)
        }

    private fun arc(radius: Double, sweepDeg: Double, steps: Int): List<GeoPoint> =
        (0..steps).map { i ->
            val th = Math.toRadians(sweepDeg * i / steps)
            val east = radius * sin(th)
            val north = radius * (1.0 - cos(th))
            GeoPoint(north / mPerDeg, east / mPerDeg)
        }

    @Test
    fun `detects a single long straight`() {
        val shape = shapeOf(straight(200, 600.0))
        val runs = StraightRunDetector.detect(shape, minRunMeters = 70.0, curvatureThresholdDegPerM = curvatureThreshold)
        assertEquals("expected exactly one straight run", 1, runs.size)
        val r = runs.first()
        assertEquals("start", 0.0, r.startMeters, 1.5)
        assertEquals("end", 600.0, r.endMeters, 1.5)
    }

    @Test
    fun `rejects a continuously curved path`() {
        val shape = shapeOf(arc(radius = 60.0, sweepDeg = 180.0, steps = 240))
        val runs = StraightRunDetector.detect(shape, minRunMeters = 70.0, curvatureThresholdDegPerM = curvatureThreshold)
        assertTrue("a 60 m radius arc should have no straight run: $runs", runs.isEmpty())
    }

    @Test
    fun `respects the minimum run length`() {
        val shape = shapeOf(straight(40, 40.0))
        val runs = StraightRunDetector.detect(shape, minRunMeters = 70.0, curvatureThresholdDegPerM = curvatureThreshold)
        assertTrue("a 40 m straight must not pass a 70 m gate: $runs", runs.isEmpty())
    }

    @Test
    fun `run boundaries are in arc length`() {
        val shape = shapeOf(straight(300, 500.0))
        val runs = StraightRunDetector.detect(shape, minRunMeters = 100.0, curvatureThresholdDegPerM = curvatureThreshold)
        assertTrue(runs.isNotEmpty())
        val r = runs.maxByOrNull { it.lengthMeters }!!
        assertTrue("run start not in arc length: ${r.startMeters}", abs(r.startMeters) <= 2.0)
        assertTrue("run end not in arc length: ${r.endMeters}", abs(r.endMeters - shape.totalLengthMeters) <= 2.0)
    }
}
