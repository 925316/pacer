package org.pacer.motion

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

class BearingSmootherTest {

    @Test
    fun `a stationary sampler holds the raw bearing exactly`() {
        val smoother = BearingSmoother(seed = 1L)
        // Below the hold speed the smoother must not slew or wobble: it repeats the bearing.
        assertEquals(123f, smoother.next(123f, speedMps = 0.0, dtSec = 1.0, tSec = 0.0), 1e-6f)
        assertEquals(123f, smoother.next(0f, speedMps = 0.0, dtSec = 1.0, tSec = 5.0), 1e-6f)
    }

    @Test
    fun `normalize and shortestDelta wrap correctly`() {
        assertEquals(10f, BearingSmoother.normalize(-350f), 1e-4f)
        assertEquals(0f, BearingSmoother.normalize(360f), 1e-4f)
        // 350 -> 10 is a +20 short arc, not a -340 one.
        assertEquals(20f, BearingSmoother.shortestDelta(350f, 10f), 1e-4f)
        assertEquals(-90f, BearingSmoother.shortestDelta(0f, 270f), 1e-4f)
    }

    @Test
    fun `a constant heading carries a small slow wobble but stays bounded`() {
        val smoother = BearingSmoother(seed = 3L, maxTurnDegPerSec = 40.0)
        val out = (0..120).map { smoother.next(90f, speedMps = 3.0, dtSec = 1.0, tSec = it.toDouble()) }
        // Never drifts away from the line by more than the noise amplitude plus nothing else.
        assertTrue("out of band: ${out.minOrNull()}..${out.maxOrNull()}", out.all { it in 88.5f..91.5f })
        // ...and it is not a flat constant: the straight carries a degree or so of noise.
        assertTrue("no wobble on a straight", out.distinct().size > 5)
        var maxStep = 0.0
        for (i in 1 until out.size) {
            maxStep = maxOf(maxStep, abs(BearingSmoother.shortestDelta(out[i - 1], out[i])).toDouble())
        }
        assertTrue("a straight must not jump: maxStep=$maxStep", maxStep < 3.0)
    }

    @Test
    fun `a corner is slewed over several frames and never steps in one`() {
        val smoother = BearingSmoother(seed = 5L, maxTurnDegPerSec = 40.0)
        // 0 deg for six frames, then a 90 deg corner.
        val out = ArrayList<Float>()
        for (t in 0..6) out += smoother.next(0f, speedMps = 3.0, dtSec = 1.0, tSec = t.toDouble())
        for (t in 7..30) out += smoother.next(90f, speedMps = 3.0, dtSec = 1.0, tSec = t.toDouble())
        var maxStep = 0.0
        for (i in 1 until out.size) {
            maxStep = maxOf(maxStep, abs(BearingSmoother.shortestDelta(out[i - 1], out[i])).toDouble())
        }
        // Rate limited to ~40 deg/s at 1 Hz, plus a fraction of a degree of wobble.
        assertTrue("step jump $maxStep deg in one frame", maxStep < 45.0)
        // The turn passes through intermediate headings instead of teleporting 0 -> 90.
        val intermediates = out.count { it > 5f && it < 85f }
        assertTrue("no intermediate headings: $intermediates", intermediates >= 2)
        // And it does arrive at the new heading.
        assertTrue("did not reach the new heading: ${out.last()}", abs(out.last() - 90f) < 2.0f)
    }

    @Test
    fun `the simulator's reported heading sweeps a corner instead of stepping`() {
        val corner = RoutePath(
            listOf(GeoPoint(0.0, 0.0), GeoPoint(0.0, 0.05), GeoPoint(0.05, 0.05)),
        )
        val fixes = RouteSimulator(corner, MotionConfig(baseSpeedMps = 3.0, pausesPerMinute = 0.0))
            .simulate(dtSec = 1.0, seed = 6L)
        var maxStep = 0.0
        for (i in 1 until fixes.size) {
            maxStep = maxOf(
                maxStep,
                abs(BearingSmoother.shortestDelta(fixes[i - 1].bearingDeg, fixes[i].bearingDeg)).toDouble(),
            )
        }
        assertTrue("max frame bearing change $maxStep deg", maxStep < 60.0)
        val intermediates = fixes.filter { it.speedMps > 0.3f }.count { it.bearingDeg > 10f && it.bearingDeg < 80f }
        assertTrue("corner did not pass through intermediate headings: $intermediates", intermediates >= 1)
    }

    @Test
    fun `the simulator's straight heading is jittered rather than a flat constant`() {
        val line = RoutePath(listOf(GeoPoint(0.0, 0.0), GeoPoint(0.0, 0.01)))
        val fixes = RouteSimulator(line, MotionConfig.run()).simulate(dtSec = 1.0, seed = 8L)
        val headings = fixes.filter { it.speedMps > 1.0 }.map { it.bearingDeg }
        assertTrue("straight heading never varied", headings.distinct().size > 1)
        val p2p = headings.max() - headings.min()
        assertTrue("p2p=$p2p", p2p in 0.1f..6.0f)
        var maxStep = 0.0
        for (i in 1 until headings.size) {
            maxStep = maxOf(maxStep, abs(BearingSmoother.shortestDelta(headings[i - 1], headings[i])).toDouble())
        }
        assertTrue("a straight wobbles, it does not jump: maxStep=$maxStep", maxStep < 5.0)
    }
}
