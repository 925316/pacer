package org.pacer.motion

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs
import kotlin.random.Random

class CadenceModelTest {

    @Test
    fun `low speed cadence is continuous and no longer a 100 SPM plateau`() {
        // The old model floored every speed at 100 SPM, so 0.05..1.05 m/s was a flat wall.
        // A real shuffle is ~50-60 SPM; the physical cadence must follow speed.
        assertTrue("0.5 m/s should read below the old floor", StrideLinker.rawCadenceForSpeed(0.5) < 100.0)
        assertTrue("0.5 m/s cadence too low", StrideLinker.rawCadenceForSpeed(0.5) > 40.0)
        // Monotone increasing across the shuffle->walk band: no plateau.
        val speeds = listOf(0.2, 0.4, 0.6, 0.8, 1.0, 1.2, 1.5)
        var prev = -1.0
        for (v in speeds) {
            val c = StrideLinker.rawCadenceForSpeed(v)
            assertTrue("cadence did not rise from the previous speed at $v: $c <= $prev", c > prev)
            prev = c
        }
        // cadenceForSpeed keeps the continuous value at low speed (only the upper band clamps).
        val low = StrideLinker.cadenceForSpeed(0.5, rng = Random(1L))
        assertTrue("cadenceForSpeed floored a slow walk at $low", low < 110.0)
    }

    @Test
    fun `the wobble is smooth, not per-sample white noise`() {
        val model = CadenceModel(seed = 1L)
        val series = (0 until 200).map { model.next(3.0, 1.0) }
        // Lag-1 autocorrelation of a smooth (OU) process is high; white noise would be ~0.
        val mean = series.average()
        var num = 0.0
        var den = 0.0
        for (i in series.indices) {
            val d = series[i] - mean
            den += d * d
            if (i > 0) num += (series[i - 1] - mean) * d
        }
        val acf1 = num / den
        assertTrue("cadence wobble is white (acf1=$acf1), not slow", acf1 > 0.5)
        // Adjacent samples differ by about a step or less, not by the old +/-5 SPM every second.
        var maxAdj = 0.0
        for (i in 1 until series.size) maxAdj = maxOf(maxAdj, abs(series[i] - series[i - 1]))
        assertTrue("adjacent cadence jumped $maxAdj SPM", maxAdj < 3.0)
        // The value sits on the physical base, not a flat band.
        assertTrue("mean cadence ${series.average()} too far from the physical 171", abs(mean - 171.0) < 8.0)
    }

    @Test
    fun `reported cadence and cumulative steps describe the same motion`() {
        val route = RoutePath(listOf(GeoPoint(0.0, 0.0), GeoPoint(0.0, 0.008)))
        val fixes = RouteSimulator(route, MotionConfig.run()).simulate(dtSec = 1.0, seed = 7L)
        // Per-interval: the step delta is the same integral the cadence field claims, to
        // within the one-step rounding, so the two fields cannot contradict each other.
        for (i in 1 until fixes.size) {
            val deltaSteps = (fixes[i].cumulativeSteps - fixes[i - 1].cumulativeSteps).toDouble()
            val claimed = fixes[i].cadenceSpm / 60.0 * 1.0
            assertEquals("fix $i cadence vs steps", claimed, deltaSteps, 1.0)
        }
        // And over the whole run the step total equals the integral of the cadence to <2%.
        var integrated = 0.0
        for (i in 1 until fixes.size) integrated += fixes[i].cadenceSpm / 60.0 * (fixes[i].tSec - fixes[i - 1].tSec)
        assertEquals(integrated, fixes.last().cumulativeSteps.toDouble(), integrated * 0.02)
    }

    @Test
    fun `the same seed rebuilds the same cadence series`() {
        fun run() = RouteSimulator(
            RoutePath(listOf(GeoPoint(0.0, 0.0), GeoPoint(0.0, 0.006))),
            MotionConfig.run(),
        ).simulate(dtSec = 1.0, seed = 21L).map { it.cadenceSpm }
        assertEquals(run(), run())
    }
}
