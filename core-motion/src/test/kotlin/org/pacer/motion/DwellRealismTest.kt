package org.pacer.motion

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

/**
 * §5-8 / creative-audit TOP1: a waypoint dwell used to be a bit-for-bit freeze - the
 * coordinate repeated exactly and accuracy/altitude/satellites were copied from the
 * arriving sample. These lock in that a standing fix now behaves like a resting receiver.
 */
class DwellRealismTest {

    private val route = RoutePath(
        listOf(GeoPoint(0.0, 0.0), GeoPoint(0.0, 0.003), GeoPoint(0.0, 0.006)),
        listOf(0.0, 8.0, 0.0),
    )
    private val mid = GeoMath.haversine(route.points[0], route.points[1])
    private val waypointPoint = route.points[1]

    private fun fixes(seed: Long = 1L): List<FixSample> =
        RouteSimulator(route, MotionConfig.run()).simulate(dtSec = 1.0, seed = seed)

    private fun dwellSamples(seed: Long = 1L): List<FixSample> =
        fixes(seed).filter { it.speedMps == 0.0 && abs(it.distanceMeters - mid) < 1.0 }

    @Test
    fun `dwell coordinates wander instead of freezing`() {
        val dwell = dwellSamples()
        assertTrue("too few dwell samples: ${dwell.size}", dwell.size >= 5)
        // Not bit-identical: a resting phone still drifts a metre or so.
        assertTrue("dwell coordinates froze", dwell.map { it.point }.distinct().size > 1)
        val lons = dwell.map { it.point.lon }
        val mean = lons.average()
        val variance = lons.sumOf { (it - mean) * (it - mean) } / lons.size
        assertTrue("dwell coordinate variance was zero", variance > 0.0)
        // But it stays a receiver's error, inside a metre of the waypoint.
        assertTrue(
            "dwell left the waypoint",
            dwell.all { GeoMath.haversine(it.point, waypointPoint) < 1.0 },
        )
    }

    @Test
    fun `dwell signal fields keep evolving rather than copying the arrival fix`() {
        val dwell = dwellSamples()
        assertTrue("accuracy frozen", dwell.map { it.accuracyMeters }.distinct().size > 1)
        assertTrue("satellites frozen", dwell.map { it.satellites }.distinct().size > 1)
        assertTrue("altitude frozen", dwell.map { it.altitudeMeters }.distinct().size > 1)
        // And the count never drops to zero (target app requires satellites > 0).
        assertTrue("satellites hit zero", dwell.all { it.satellites > 0 })
    }

    @Test
    fun `dwell length is jittered per seed`() {
        // The dwell length carries a small per-seed jitter, so across seeds the number of
        // standing samples is not always the same. (The dwell pushes the clock out by an
        // integer count of one-second samples, so the counts are what vary.)
        val counts = (1L..8L).map { dwellSamples(it).size }.toSet()
        assertTrue("dwell length never varied across seeds: $counts", counts.size > 1)
    }

    @Test
    fun `a dwell does not break the speed and acceleration bounds`() {
        val out = fixes()
        val maxSpeed = out.maxOf { it.speedMps }
        var maxAccel = 0.0
        for (i in 1 until out.size) {
            val dt = out[i].tSec - out[i - 1].tSec
            if (dt > 1e-9) maxAccel = maxOf(maxAccel, abs(out[i].speedMps - out[i - 1].speedMps) / dt)
        }
        assertTrue("maxSpeed=$maxSpeed", maxSpeed < 8.0)
        // The stop/start must not read as an impossible decel/accel in one second.
        assertTrue("maxAccel=$maxAccel", maxAccel < 4.0)
    }

    @Test
    fun `dwell time is monotonic and reproducible`() {
        val a = fixes(3L)
        for (i in 1 until a.size) {
            assertTrue("time went backwards", a[i].tSec >= a[i - 1].tSec)
        }
        assertEquals(fixes(3L), a)
    }
}
