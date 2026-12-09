package org.pacer.motion

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Edge-case hardening for the geometry primitives, each guarding a previously NaN/0-division path. */
class GeometryHardeningTest {

    @Test
    fun `haversine across antipodes is finite`() {
        val d = GeoMath.haversine(GeoPoint(0.0, 0.0), GeoPoint(0.0, 180.0))
        assertTrue("antipodal distance was $d", d.isFinite())
        assertEquals(Math.PI * GeoMath.EARTH_RADIUS_METERS, d, 1000.0)
    }

    @Test
    fun `polyline simplify survives a closed loop without NaN`() {
        val a = GeoPoint(0.0, 0.0)
        val b = GeoPoint(0.0, 0.01)
        val c = GeoPoint(0.01, 0.01)
        // First and last coincide: the Douglas-Peucker chord is a single point, which used to
        // make perpendicularDistance return 0/0 = NaN and collapse the whole line.
        val simplified = PolylineSimplify.simplify(listOf(a, b, c, a), epsilonMeters = 5.0)
        assertTrue("closed loop over-simplified: ${simplified.size}", simplified.size >= 3)
        simplified.forEach { assertTrue(it.lat.isFinite() && it.lon.isFinite()) }
    }

    @Test
    fun `a repeated point route still yields a usable nearest point`() {
        val route = RoutePath(listOf(GeoPoint(1.0, 2.0), GeoPoint(1.0, 2.0)))
        val near = route.nearestPoint(GeoPoint(1.0001, 2.0001))
        assertTrue(near.offsetMeters.isFinite())
    }
}
