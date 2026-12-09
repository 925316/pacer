package org.pacer.motion

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Tests for [SerpentineDeviation] - the directional S-shape that makes a dense, near-straight
 * route visibly bend instead of reading as a perfect line.
 *
 * The five properties the product needs, each pinned here:
 *  (a) a near-straight dense polyline actually bends (RMS and peak-to-peak above a threshold);
 *  (b) the swing is continuous, with bounded step between adjacent samples;
 *  (c) the same seed reproduces the same curve;
 *  (d) the added lateral motion grows the measured path by less than 2%;
 *  (e) the primary amplitude stays inside the 0.2..1.0 m band;
 *  plus the density-invariance the whole design exists for: 100 points and 300 points marking
 *  the same straight line give the same lateral profile.
 */
class SerpentineDeviationTest {

    private val metersPerDegLat = GeoMath.METERS_PER_DEGREE_LAT

    /**
     * A hand-marked near-straight line heading east along the equator, with [n] segments and a
     * sub-decimetre lateral wiggle on each vertex - the "dense, close points that look like a
     * straight line" case the fix targets.
     */
    private fun denseStraight(n: Int, lengthMeters: Double = 600.0): List<GeoPoint> {
        val lonPerMeter = 1.0 / metersPerDegLat
        return (0..n).map { i ->
            val f = i.toDouble() / n
            val latNoise = 0.12 * sin(i * 1.7) / metersPerDegLat
            GeoPoint(latNoise, f * lengthMeters * lonPerMeter)
        }
    }

    /** Signed lateral offset (metres) sampled every [stepMeters] of the smoothed centreline. */
    private fun lateralSeries(
        points: List<GeoPoint>,
        deviation: SerpentineDeviation,
        stepMeters: Double = 0.5,
    ): DoubleArray {
        val center = RoutePath(SerpentineDeviation.smoothCenterline(points))
        val total = center.totalLengthMeters
        val n = (total / stepMeters).toInt().coerceAtLeast(1)
        return DoubleArray(n + 1) { k ->
            deviation.deviationAt((k * stepMeters).coerceAtMost(total))
        }
    }

    private fun rms(x: DoubleArray): Double = sqrt(x.sumOf { it * it } / x.size)
    private fun peakToPeak(x: DoubleArray): Double = (x.maxOrNull() ?: 0.0) - (x.minOrNull() ?: 0.0)

    // (c) determinism -------------------------------------------------------

    @Test
    fun `the same seed rebuilds the same serpentine`() {
        val a = SerpentineDeviation(seed = 7L)
        val b = SerpentineDeviation(seed = 7L)
        var s = 0.0
        while (s <= 800.0) {
            assertEquals(a.deviationAt(s), b.deviationAt(s), 0.0)
            s += 0.5
        }
    }

    @Test
    fun `different seeds give different serpentines`() {
        val a = SerpentineDeviation(seed = 1L)
        val b = SerpentineDeviation(seed = 2L)
        var diff = 0.0
        var s = 0.0
        while (s <= 800.0) {
            diff += abs(a.deviationAt(s) - b.deviationAt(s))
            s += 0.5
        }
        assertTrue("two seeds produced the same curve", diff > 1e-3)
    }

    // (b) continuity --------------------------------------------------------

    @Test
    fun `the swing is continuous with a bounded step between adjacent samples`() {
        val deviation = SerpentineDeviation(seed = 5L)
        var maxJump = 0.0
        var previous = deviation.deviationAt(0.0)
        var s = 0.25
        while (s <= 2000.0) {
            val d = deviation.deviationAt(s)
            maxJump = maxOf(maxJump, abs(d - previous))
            previous = d
            s += 0.25
        }
        // At 0.25 m spacing the smooth S can only move a few centimetres; a segment joint or a
        // phase discontinuity would show up as a much larger jump.
        assertTrue("maxJump=$maxJump", maxJump < 0.25)
    }

    // (e) amplitude band ----------------------------------------------------

    @Test
    fun `the primary amplitude stays inside the 0_2 to 1_0 metre band`() {
        val deviation = SerpentineDeviation(seed = 3L)
        var lo = Double.MAX_VALUE
        var hi = -Double.MAX_VALUE
        var s = 0.0
        while (s <= 3000.0) {
            val a = deviation.amplitudeAt(s)
            assertTrue("amplitude $a below 0.2", a >= 0.2 - 1e-9)
            assertTrue("amplitude $a above 1.0", a <= 1.0 + 1e-9)
            lo = minOf(lo, a)
            hi = maxOf(hi, a)
            s += 0.5
        }
        // It must actually undulate around the ~0.8 m primary swing, not sit at one width.
        assertTrue("envelope never reached its high side: hi=$hi", hi > 0.9)
        assertTrue("envelope never reached its low side: lo=$lo", lo < 0.7)
        assertTrue("envelope did not undulate", hi - lo > 0.1)
    }

    @Test
    fun `the primary wavelength sits near thirty metres`() {
        for (seed in 1L..20L) {
            val lambda = SerpentineDeviation(seed = seed).wavelengthMeters
            assertTrue("lambda=$lambda", lambda >= SerpentineDeviation.DEFAULT_MIN_WAVELENGTH_METERS - 1e-9)
            assertTrue("lambda=$lambda", lambda <= SerpentineDeviation.DEFAULT_MAX_WAVELENGTH_METERS + 1e-9)
        }
    }

    // (a) it actually bends a dense near-straight line ----------------------

    @Test
    fun `a dense near-straight route bends into a visible S`() {
        val deviation = SerpentineDeviation(seed = 2024L)
        val series = lateralSeries(denseStraight(100), deviation)
        val r = rms(series)
        val p2p = peakToPeak(series)
        // Product acceptance: RMS at least 0.25 m (target ~0.57), peak-to-peak at least 1.0 m.
        assertTrue("RMS too small: rms=$r", r >= 0.25)
        assertTrue("RMS not near the ~0.57 target: rms=$r", r >= 0.45)
        assertTrue("peak-to-peak too small: p2p=$p2p", p2p >= 1.0)
    }

    // density invariance: 100 vs 300 points on the same line -----------------

    @Test
    fun `point density does not change the lateral profile`() {
        val deviation = SerpentineDeviation(seed = 2024L)
        val coarse = lateralSeries(denseStraight(100), deviation)
        val dense = lateralSeries(denseStraight(300), deviation)
        assertEquals(coarse.size, dense.size)
        for (i in coarse.indices) {
            assertEquals("sample $i differs by density", coarse[i], dense[i], 1e-6)
        }
        assertTrue(abs(rms(coarse) - rms(dense)) < 1e-6)
        assertTrue(abs(peakToPeak(coarse) - peakToPeak(dense)) < 1e-6)
    }

    @Test
    fun `smoothing collapses the hand-tap jitter but keeps the endpoints`() {
        val points = denseStraight(200, 500.0)
        val center = SerpentineDeviation.smoothCenterline(points, epsilonMeters = 0.5, spacingMeters = 1.0)
        assertTrue("needs at least two points", center.size >= 2)
        assertEquals(points.first(), center.first())
        assertEquals(points.last(), center.last())
        // The raw line wiggled +/-0.12 m; after Douglas-Peucker the centreline is essentially
        // straight, so no interior point sits more than a few centimetres off the chord.
        val a = center.first()
        val b = center.last()
        val maxOff = center.maxOf { perpendicularMeters(it, a, b) }
        assertTrue("smoothed centreline still wiggles: maxOff=$maxOff", maxOff < 0.05)
    }

    // (d) length budget -----------------------------------------------------

    @Test
    fun `the serpentine grows the measured path by less than two percent`() {
        val deviation = SerpentineDeviation(seed = 99L)
        val lengthMeters = 900.0
        val base = RoutePath(
            listOf(
                GeoPoint(0.0, 0.0),
                GeoPoint(0.0, lengthMeters / metersPerDegLat),
            ),
        )
        val step = 0.5
        val total = base.totalLengthMeters
        val steps = (total / step).toInt()

        fun offsetPoint(s: Double): GeoPoint {
            val (p, brg) = base.pointAt(s)
            val d = deviation.deviationAt(s)
            val rad = Math.toRadians(brg.toDouble())
            return GeoMath.offsetMeters(p, d * cos(rad), -d * sin(rad))
        }

        var previous = offsetPoint(0.0)
        var length = 0.0
        for (k in 1..steps) {
            val p = offsetPoint((k * step).coerceAtMost(total))
            length += GeoMath.haversine(previous, p)
            previous = p
        }
        val growth = length / total - 1.0
        assertTrue("path barely grew, serpentine may be flat: growth=$growth", growth > 0.0)
        assertTrue("path grew too much: growth=$growth", growth < 0.02)
    }

    /** Perpendicular distance from [p] to the chord [a]-[b] in local flat metres. */
    private fun perpendicularMeters(p: GeoPoint, a: GeoPoint, b: GeoPoint): Double {
        val cosLat = cos(Math.toRadians((a.lat + b.lat) / 2))
        val ax = (a.lon - p.lon) * metersPerDegLat * cosLat
        val ay = (a.lat - p.lat) * metersPerDegLat
        val bx = (b.lon - p.lon) * metersPerDegLat * cosLat
        val by = (b.lat - p.lat) * metersPerDegLat
        val abx = bx - ax
        val aby = by - ay
        val abLen = sqrt(abx * abx + aby * aby)
        if (abLen <= 1e-9) return sqrt(ax * ax + ay * ay)
        return abs(ax * by - ay * bx) / abLen
    }
}
