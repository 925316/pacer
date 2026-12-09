package org.pacer.motion

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PolylineEditTest {

    // A ~111 m cast-west line, then a second segment continuing the same line.
    private val a = GeoPoint(0.0, 0.000)
    private val b = GeoPoint(0.0, 0.001)
    private val c = GeoPoint(0.0, 0.002)

    @Test
    fun `fewer than two points has no insertion`() {
        assertNull(PolylineEdit.nearestInsertion(emptyList(), a))
        assertNull(PolylineEdit.nearestInsertion(listOf(a), a))
    }

    @Test
    fun `midpoint of the only segment inserts at index one`() {
        val target = GeoPoint(0.0, 0.0005)
        val ins = PolylineEdit.nearestInsertion(listOf(a, b), target)!!
        assertEquals(0, ins.segmentIndex)
        assertEquals(1, ins.insertAt)
        assertTrue("offset=${ins.offsetMeters}", ins.offsetMeters < 1.0)
        // Halfway along a ~111 m segment.
        assertTrue("along=${ins.distanceAlongMeters}", ins.distanceAlongMeters in 40.0..70.0)
        // Projected point sits on the segment, i.e. on the same latitude line.
        assertEquals(0.0, ins.projected.lat, 1e-9)
    }

    @Test
    fun `target before the start clamps to the first endpoint`() {
        val target = GeoPoint(0.0, -0.001)
        val ins = PolylineEdit.nearestInsertion(listOf(a, b), target)!!
        assertEquals(0, ins.segmentIndex)
        assertEquals(1, ins.insertAt)
        assertEquals(0.0, ins.distanceAlongMeters, 1.0)
        // Clamped to the start vertex.
        assertEquals(a.lon, ins.projected.lon, 1e-9)
        // Offset equals the whole distance from target to the start (~111 m).
        assertTrue("offset=${ins.offsetMeters}", ins.offsetMeters > 100.0)
    }

    @Test
    fun `target beyond the end clamps to the last endpoint`() {
        val target = GeoPoint(0.0, 0.002)
        val ins = PolylineEdit.nearestInsertion(listOf(a, b), target)!!
        assertEquals(0, ins.segmentIndex)
        assertEquals(1, ins.insertAt)
        val total = GeoMath.haversine(a, b)
        assertEquals(total, ins.distanceAlongMeters, 1.0)
        assertEquals(b.lon, ins.projected.lon, 1e-9)
    }

    @Test
    fun `target exactly on an endpoint projects with zero offset`() {
        val atStart = PolylineEdit.nearestInsertion(listOf(a, b), a)!!
        assertEquals(0, atStart.segmentIndex)
        assertEquals(1, atStart.insertAt)
        assertEquals(0.0, atStart.offsetMeters, 1e-6)
        assertEquals(0.0, atStart.distanceAlongMeters, 1e-6)

        val atEnd = PolylineEdit.nearestInsertion(listOf(a, b), b)!!
        assertEquals(0, atEnd.segmentIndex)
        assertEquals(1, atEnd.insertAt)
        assertEquals(0.0, atEnd.offsetMeters, 1e-6)
        assertEquals(GeoMath.haversine(a, b), atEnd.distanceAlongMeters, 1e-6)
    }

    @Test
    fun `reports the correct segment index on a multi-segment line`() {
        // Target sits on the SECOND segment, near its midpoint.
        val target = GeoPoint(0.0, 0.0015)
        val ins = PolylineEdit.nearestInsertion(listOf(a, b, c), target)!!
        assertEquals(1, ins.segmentIndex)
        assertEquals(2, ins.insertAt)
        assertTrue("offset=${ins.offsetMeters}", ins.offsetMeters < 1.0)
    }

    @Test
    fun `offset is the perpendicular distance in metres`() {
        // 0.0005 deg of latitude north of the line ~ 55.7 m.
        val target = GeoPoint(0.0005, 0.0005)
        val ins = PolylineEdit.nearestInsertion(listOf(a, b), target)!!
        assertTrue("offset=${ins.offsetMeters}", ins.offsetMeters in 40.0..70.0)
    }

    @Test
    fun `duplicate endpoints do not crash`() {
        val ins = PolylineEdit.nearestInsertion(listOf(a, a), a)!!
        assertEquals(0, ins.segmentIndex)
        assertEquals(1, ins.insertAt)
        assertEquals(0.0, ins.offsetMeters, 1e-6)
    }

    @Test
    fun `closed loop with coincident first and last does not crash`() {
        val ins = PolylineEdit.nearestInsertion(listOf(a, b, a), GeoPoint(0.0, 0.0005))!!
        assertTrue(ins.segmentIndex in 0..1)
        assertTrue(ins.insertAt in 1..2)
    }
}
