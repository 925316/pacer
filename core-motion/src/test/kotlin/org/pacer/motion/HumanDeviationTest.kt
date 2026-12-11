package org.pacer.motion

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Tests for [HumanDeviation] - the composed human lateral model.
 *
 * The core acceptance is quantitative irregularity on a >=1.5 km straight line: the autocorrelation
 * must not rebound at a fixed lag, the spectrum must not be dominated by one line, zero-crossing
 * gaps must vary, and no single period must fit. At the same time the offset must stay continuous,
 * reproducible, density invariant, and grow the measured path by under 2%.
 */
class HumanDeviationTest {

    private val mPerDeg = GeoMath.METERS_PER_DEGREE_LAT

    private fun denseStraight(n: Int, lengthMeters: Double = 1500.0): List<GeoPoint> =
        (0..n).map { i ->
            val f = i.toDouble() / n
            GeoPoint(0.12 * sin(i * 1.7) / mPerDeg, f * lengthMeters / mPerDeg)
        }

    private fun centerline(points: List<GeoPoint>): RoutePath =
        RoutePath(SerpentineDeviation.smoothCenterline(points, 0.5, 1.0))

    private fun humanFor(seed: Long, points: List<GeoPoint>): HumanDeviation =
        HumanDeviation(seed, RouteShape.from(centerline(points)), 1.0)

    private fun series(human: HumanDeviation, total: Double, step: Double = 1.0): DoubleArray {
        val n = (total / step).toInt().coerceAtLeast(1)
        return DoubleArray(n + 1) { k -> human.deviationAt((k * step).coerceAtMost(total)) }
    }

    private fun acf(x: DoubleArray, maxLag: Int): DoubleArray {
        val n = x.size
        var mean = 0.0
        for (v in x) mean += v
        mean /= n
        var den = 0.0
        for (v in x) den += (v - mean) * (v - mean)
        val r = DoubleArray(maxLag + 1)
        for (lag in 0..maxLag) {
            var s = 0.0
            for (i in 0 until n - lag) s += (x[i] - mean) * (x[i + lag] - mean)
            r[lag] = if (den > 0.0) s / den else 0.0
        }
        return r
    }

    private fun zeroCrossCv(x: DoubleArray): Double {
        val zc = ArrayList<Int>()
        for (i in 1 until x.size) {
            if ((x[i - 1] <= 0.0 && x[i] > 0.0) || (x[i - 1] >= 0.0 && x[i] < 0.0)) zc.add(i)
        }
        if (zc.size < 3) return 0.0
        val gaps = DoubleArray(zc.size - 1) { (zc[it + 1] - zc[it]).toDouble() }
        val mean = gaps.average()
        var v = 0.0
        for (g in gaps) v += (g - mean) * (g - mean)
        return if (mean > 0.0) sqrt(v / gaps.size) / mean else 0.0
    }

    private fun rms(x: DoubleArray): Double = sqrt(x.sumOf { it * it } / x.size)

    // --- determinism -------------------------------------------------------

    @Test
    fun `same seed rebuilds an identical curve`() {
        val shape = RouteShape.from(centerline(denseStraight(200)))
        val a = HumanDeviation(7L, shape, 1.0)
        val b = HumanDeviation(7L, shape, 1.0)
        var s = 0.0
        while (s <= 1500.0) {
            assertEquals(a.deviationAt(s), b.deviationAt(s), 0.0)
            s += 0.5
        }
    }

    @Test
    fun `different seeds give different curves`() {
        val shape = RouteShape.from(centerline(denseStraight(200)))
        val a = HumanDeviation(1L, shape, 1.0)
        val b = HumanDeviation(2L, shape, 1.0)
        var diff = 0.0
        var s = 0.0
        while (s <= 1500.0) {
            diff += abs(a.deviationAt(s) - b.deviationAt(s))
            s += 0.5
        }
        assertTrue("two seeds produced the same curve", diff > 1e-3)
    }

    // --- continuity / amplitude -------------------------------------------

    @Test
    fun `the offset is continuous with a bounded step between adjacent samples`() {
        val human = humanFor(5L, denseStraight(200))
        var maxJump = 0.0
        var prev = human.deviationAt(0.0)
        var s = 0.25
        while (s <= 1500.0) {
            val d = human.deviationAt(s)
            maxJump = maxOf(maxJump, abs(d - prev))
            prev = d
            s += 0.25
        }
        assertTrue("maxJump=$maxJump", maxJump < 0.30)
    }

    @Test
    fun `the offset stays within the soft clamp and the amplitude band`() {
        val human = humanFor(3L, denseStraight(200))
        var s = 0.0
        while (s <= 1500.0) {
            assertTrue("offset exceeded soft clamp: ${human.deviationAt(s)}", abs(human.deviationAt(s)) <= 0.95 + 1e-9)
            val amp = human.amplitudeAt(s)
            assertTrue("amplitude out of band: $amp", amp in 0.2..1.0)
            s += 0.5
        }
    }

    // --- length budget -----------------------------------------------------

    @Test
    fun `the offset grows the measured path by less than two percent`() {
        val lengthMeters = 900.0
        val base = RoutePath(listOf(GeoPoint(0.0, 0.0), GeoPoint(0.0, lengthMeters / mPerDeg)))
        val human = HumanDeviation(99L, RouteShape.from(centerline(base.points)), 1.0)
        val total = base.totalLengthMeters
        val step = 0.5
        val steps = (total / step).toInt()

        fun offsetPoint(s: Double): GeoPoint {
            val (p, brg) = base.pointAt(s)
            val d = human.deviationAt(s)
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
        assertTrue("path barely grew, model may be flat: growth=$growth", growth > 0.0)
        assertTrue("path grew too much: growth=$growth", growth < 0.02)
    }

    // --- density invariance ------------------------------------------------

    @Test
    fun `the profile is invariant to point density`() {
        val shape100 = RouteShape.from(centerline(denseStraight(100, 600.0)))
        val shape300 = RouteShape.from(centerline(denseStraight(300, 600.0)))
        val a = HumanDeviation(2024L, shape100, 1.0)
        val b = HumanDeviation(2024L, shape300, 1.0)
        var s = 0.0
        while (s <= 600.0) {
            assertEquals("density changed the profile at $s", a.deviationAt(s), b.deviationAt(s), 1e-6)
            s += 1.0
        }
    }

    // --- visible swing -----------------------------------------------------

    @Test
    fun `the swing is visible on a dense near-straight route`() {
        val human = humanFor(2024L, denseStraight(200))
        val d = series(human, 1500.0, 1.0)
        val r = rms(d)
        val p2p = (d.maxOrNull() ?: 0.0) - (d.minOrNull() ?: 0.0)
        assertTrue("RMS too small: $r", r in 0.35..0.85)
        assertTrue("peak-to-peak too small: $p2p", p2p >= 1.0)
    }

    // --- the core: irregularity metrics -----------------------------------

    @Test
    fun `the lateral signal is irregular on a long straight line`() {
        val human = humanFor(2024L, denseStraight(200))
        val d = series(human, 1500.0, 1.0)
        val r = acf(d, 120)

        // M1: no strong local autocorrelation rebound at any fixed lag in (10, 100].
        var maxLocal = -1.0
        var maxLocalLag = 0
        for (lag in 11 until 100) {
            if (r[lag] > r[lag - 1] && r[lag] >= r[lag + 1] && r[lag] > maxLocal) {
                maxLocal = r[lag]
                maxLocalLag = lag
            }
        }
        assertTrue("autocorrelation rebounds at lag $maxLocalLag: $maxLocal", maxLocal < 0.40)

        // M1b: for tau >= 15 m the correlation stays weak (positive or negative).
        var maxAbs = 0.0
        var maxAbsLag = 0
        for (lag in 15..120) {
            if (abs(r[lag]) > maxAbs) {
                maxAbs = abs(r[lag])
                maxAbsLag = lag
            }
        }
        assertTrue("|ACF| too high at lag $maxAbsLag: $maxAbs", maxAbs < 0.5)

        // M3: no single spectral line dominates the band.
        val peak = LateralToneField.spectralPeakRatio(d, stepMeters = 1.0)
        assertTrue("spectral peak ratio too high: $peak", peak < 0.35)

        // M6: zero-crossing gaps vary (a pure sine has ~constant gaps).
        val cv = zeroCrossCv(d)
        assertTrue("zero-crossing CV too small: $cv", cv > 0.25)

        // M9: no single period P in [15, 60] m fits the long straight.
        var bestPeriod = 0.0
        var bestPeriodLag = 0
        for (p in 15..60) {
            if (abs(r[p]) > bestPeriod) {
                bestPeriod = abs(r[p])
                bestPeriodLag = p
            }
        }
        assertTrue("a $bestPeriodLag m period fits too well: $bestPeriod", bestPeriod < 0.5)
    }

    @Test
    fun `a plain single tone would fail the irregularity bar`() {
        // Contrast that proves the metrics have teeth: the old single-tone model rebounds at ~lambda.
        val serpentine = SerpentineDeviation(seed = 2024L)
        val d = DoubleArray(1501) { k -> serpentine.deviationAt(k.toDouble()) }
        val r = acf(d, 120)
        var maxLocal = -1.0
        for (lag in 11 until 100) {
            if (r[lag] > r[lag - 1] && r[lag] >= r[lag + 1]) maxLocal = maxOf(maxLocal, r[lag])
        }
        assertTrue("single tone should rebound hard: $maxLocal", maxLocal > 0.6)
    }

    // --- geometric events --------------------------------------------------

    @Test
    fun `a long straight gets a sparse lateral offset`() {
        val points = denseStraight(200)
        val center = centerline(points)
        val withShape = HumanDeviation(2024L, RouteShape.from(center), 1.0)
        val withoutShape = HumanDeviation(2024L, null, 1.0)
        // Difference isolates the bumped straight-run contribution (no corners on a straight line).
        var maxDiff = 0.0
        var s = 0.0
        while (s <= center.totalLengthMeters) {
            maxDiff = maxOf(maxDiff, abs(withShape.deviationAt(s) - withoutShape.deviationAt(s)))
            s += 2.0
        }
        assertTrue("no straight-run offset appeared: maxDiff=$maxDiff", maxDiff > 0.1)
    }

    @Test
    fun `a turn gets an inward cut`() {
        // East then north: a left turn, so the inside is to the left (a negative offset).
        val pts = listOf(
            GeoPoint(0.0, 0.0),
            GeoPoint(0.0, 300.0 / mPerDeg),
            GeoPoint(300.0 / mPerDeg, 300.0 / mPerDeg),
        )
        val center = centerline(pts)
        val shape = RouteShape.from(center)
        val corners = shape.corners(15.0)
        assertTrue("expected a turn", corners.isNotEmpty())
        val corner = corners.first()
        assertEquals("left turn sign", -1, corner.sign)
        val withShape = HumanDeviation(9L, shape, 1.0)
        val withoutShape = HumanDeviation(9L, null, 1.0)
        val cut = withShape.deviationAt(corner.sMeters) - withoutShape.deviationAt(corner.sMeters)
        assertTrue("no inward cut at the corner: cut=$cut", cut < -0.1)
    }
}
