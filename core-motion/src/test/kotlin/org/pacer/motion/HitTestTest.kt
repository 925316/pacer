package org.pacer.motion

import org.junit.Assert.assertEquals
import org.junit.Test

class HitTestTest {

    @Test
    fun `returns nearest waypoint within the radius`() {
        val points = listOf(PixelPoint(0.0, 0.0), PixelPoint(100.0, 0.0), PixelPoint(30.0, 40.0))
        // Tap near the third point (30,40): distance 0-ish, within a 20px radius.
        assertEquals(2, HitTest.nearestIndex(points, 30f, 40f, 20f))
        // Tap near origin: index 0.
        assertEquals(0, HitTest.nearestIndex(points, 5f, 5f, 20f))
    }

    @Test
    fun `returns minus one when nothing is within the radius`() {
        val points = listOf(PixelPoint(0.0, 0.0), PixelPoint(100.0, 0.0))
        assertEquals(-1, HitTest.nearestIndex(points, 50f, 50f, 10f))
    }

    @Test
    fun `equidistant points resolve to the first drawn`() {
        // Both points are 25px from the tap, inside a 30px radius.
        val points = listOf(PixelPoint(0.0, 0.0), PixelPoint(50.0, 0.0))
        assertEquals(0, HitTest.nearestIndex(points, 25f, 0f, 30f))
    }

    @Test
    fun `empty list has no hit`() {
        assertEquals(-1, HitTest.nearestIndex(emptyList(), 0f, 0f, 100f))
    }

    @Test
    fun `a point exactly at the radius is still a hit`() {
        val points = listOf(PixelPoint(20.0, 0.0))
        assertEquals(0, HitTest.nearestIndex(points, 0f, 0f, 20f))
    }
}
