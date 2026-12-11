package org.pacer.motion

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class WaitStopsTest {

    @Test
    fun `encode with waits round-trips through decodeWaypoints`() {
        val pts = listOf(GeoPoint(1.0, 2.0), GeoPoint(3.0, 4.0))
        val text = RouteJson.encode(pts, listOf(5.0, 0.0))
        assertEquals("[[1.0,2.0,5.0],[3.0,4.0,0.0]]", text)
        val wps = RouteJson.decodeWaypoints(text)
        assertEquals(2, wps.size)
        assertEquals(5.0, wps[0].waitSec, 1e-9)
        assertEquals(0.0, wps[1].waitSec, 1e-9)
        // decode() still returns plain points for existing callers.
        assertEquals(pts, RouteJson.decode(text))
    }

    @Test
    fun `encode with no waits is unchanged`() {
        val pts = listOf(GeoPoint(1.0, 2.0), GeoPoint(3.0, 4.0))
        assertEquals("[[1.0,2.0],[3.0,4.0]]", RouteJson.encode(pts))
        assertEquals("[[1.0,2.0],[3.0,4.0]]", RouteJson.encode(pts, listOf(0.0, 0.0)))
    }

    @Test
    fun `route path preserves waits through json`() {
        val rp = RoutePath.fromJson("[[0.0,0.0,4.0],[0.0,0.003,0.0]]")
        assertEquals(4.0, rp.totalWaitSeconds, 1e-9)
        assertEquals(1, rp.dwellPoints().size)
        assertEquals(0.0, rp.dwellPoints()[0].first, 1e-6)
        assertEquals(4.0, rp.dwellPoints()[0].second, 1e-9)
    }

    @Test
    fun `simulator inserts a stop at the dwelling waypoint`() {
        val pts = listOf(GeoPoint(0.0, 0.0), GeoPoint(0.0, 0.002), GeoPoint(0.0, 0.004))
        val noWait = RouteSimulator(RoutePath(pts), MotionConfig.run()).simulate(dtSec = 1.0, seed = 1L)
        val withWait = RouteSimulator(RoutePath(pts, listOf(0.0, 3.0, 0.0)), MotionConfig.run())
            .simulate(dtSec = 1.0, seed = 1L)

        assertTrue("withWait=${withWait.size} noWait=${noWait.size}", withWait.size > noWait.size)
        // At least three standing samples at the middle waypoint (the dwell). Bound to the
        // waypoint's distance so the run's natural end-of-route deceleration (also ~0 speed)
        // does not get counted here.
        val mid = GeoMath.haversine(pts[0], pts[1])
        val dwell = withWait.filter { it.speedMps == 0.0 && kotlin.math.abs(it.distanceMeters - mid) < 1.0 }
        assertTrue("dwell samples=${dwell.size} mid=$mid", dwell.size >= 3)
        // They all sit at the same spot.
        val d0 = dwell.first().distanceMeters
        assertTrue("dwell distances=${dwell.map { it.distanceMeters }}", dwell.all { kotlin.math.abs(it.distanceMeters - d0) < 1e-6 })
        // Time is monotonic non-decreasing across the whole stream.
        for (i in 1 until withWait.size) {
            assertTrue("t[$i] ${withWait[i].tSec} < ${withWait[i - 1].tSec}", withWait[i].tSec >= withWait[i - 1].tSec)
        }
        // The dwell pushes the run's end out by roughly the wait seconds. The length now
        // carries a small per-seed jitter (so a stop is not exactly the value the route
        // carried), and the clock advances in whole one-second samples, so allow the band
        // rather than the old exact 3.0 s.
        val added = withWait.last().tSec - noWait.last().tSec
        assertTrue("added=$added", added in 2.0..5.0)
    }
}
