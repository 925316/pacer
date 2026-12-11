package org.pacer.motion

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The signal-realism switches are user-facing, so each one gets both halves of the
 * assertion: the behaviour is present when it is on, and absent when it is off. A test
 * that only checked the "off" case could not tell a working switch from a model that
 * never did anything.
 */
class SignalRealismTest {

    @Test
    fun `accuracy ramps down while warmup is on`() {
        val realism = SignalRealism(seed = 1L)
        val early = realism.next(0.0, 3.0, 1.0, 45f)
        val settled = realism.next(120.0, 3.0, 1.0, 45f)
        assertTrue("early=${early.accuracyMeters} settled=${settled.accuracyMeters}", early.accuracyMeters > settled.accuracyMeters)
    }

    @Test
    fun `accuracy is steady from the first sample when warmup is off`() {
        val realism = SignalRealism(toggles = RealismToggles(accuracyWarmup = false), seed = 1L)
        val first = realism.next(0.0, 3.0, 1.0, 45f)
        val later = realism.next(120.0, 3.0, 1.0, 45f)
        assertEquals(first.accuracyMeters, later.accuracyMeters, 1e-6f)
        // The steady accuracy, not the wide one a cold fix reports.
        assertTrue("accuracy=${first.accuracyMeters}", first.accuracyMeters < 10f)
    }

    @Test
    fun `steady accuracy breathes so it is not a constant fingerprint`() {
        val realism = SignalRealism(seed = 9L)
        // Past the warmup the base value is settled, but the fix must still vary a little or
        // the accuracy field repeats to the last bit and TrackAudit's own accuracy_stability
        // rule (rightly) flags the track as synthetic.
        val vals = (0 until 200).map { realism.next(it.toDouble(), 3.0, 1.0, 0f).accuracyMeters.toDouble() }
        val steadied = vals.drop(60)
        val mean = steadied.average()
        val sd = kotlin.math.sqrt(steadied.sumOf { (it - mean) * (it - mean) } / steadied.size)
        assertTrue("sd=$sd", sd > 0.05)
        // ...but stays a plausible steady figure, not a volatile one.
        assertTrue("sd=$sd", sd < 1.0)
    }

    @Test
    fun `altitude walks while the drift is on`() {
        val realism = SignalRealism(seed = 2L)
        repeat(120) { realism.next(it.toDouble(), 3.0, 1.0, 0f) }
        assertTrue(kotlin.math.abs(realism.next(121.0, 3.0, 1.0, 0f).altitudeMeters) > 0.001)
    }

    @Test
    fun `altitude stays at zero when the drift is off`() {
        val realism = SignalRealism(toggles = RealismToggles(altitudeDrift = false), seed = 2L)
        repeat(120) { realism.next(it.toDouble(), 3.0, 1.0, 0f) }
        assertEquals(0.0, realism.next(121.0, 3.0, 1.0, 0f).altitudeMeters, 0.0)
    }

    @Test
    fun `satellite count varies while the jitter is on`() {
        val realism = SignalRealism(seed = 3L)
        val counts = (0 until 40).map { realism.next(it.toDouble(), 3.0, 1.0, 0f).satellites }
        assertTrue("counts=${counts.toSet()}", counts.toSet().size > 1)
    }

    @Test
    fun `satellite count is steady and plausible when the jitter is off`() {
        val realism = SignalRealism(toggles = RealismToggles(satelliteJitter = false), seed = 3L)
        val counts = (0 until 40).map { realism.next(it.toDouble(), 3.0, 1.0, 0f).satellites }
        assertEquals(1, counts.toSet().size)
        assertTrue("satellites=${counts.first()}", counts.first() in 7..14)
    }

    @Test
    fun `bearing is held while standing still`() {
        val realism = SignalRealism(seed = 4L)
        realism.next(0.0, 3.0, 1.0, 90f)
        val held = realism.next(1.0, 0.0, 1.0, 0f)
        assertEquals(90f, held.bearingDeg, 1e-6f)
    }

    @Test
    fun `bearing follows the movement when the hold is off`() {
        val realism = SignalRealism(toggles = RealismToggles(bearingHold = false), seed = 4L)
        realism.next(0.0, 3.0, 1.0, 90f)
        assertEquals(0f, realism.next(1.0, 0.0, 1.0, 0f).bearingDeg, 1e-6f)
    }

    @Test
    fun `dropout fires with the default switches`() {
        // The counterpart of the test below: the switch must not be hiding a model that
        // never drops out in the first place.
        val realism = SignalRealism(seed = 5L)
        val dropped = (0 until 6000).any { realism.next(it * 0.1, 3.0, 0.1, 0f).dropout }
        assertTrue(dropped)
    }

    @Test
    fun `dropout never fires when switched off`() {
        val realism = SignalRealism(toggles = RealismToggles(signalDropout = false), seed = 5L)
        val dropped = (0 until 6000).any { realism.next(it * 0.1, 3.0, 0.1, 0f).dropout }
        assertFalse(dropped)
    }

    @Test
    fun `all switches off still reports a usable fix`() {
        // A track with every embellishment off has to remain a valid fix: the toggles
        // remove realism, not the data.
        val realism = SignalRealism(
            toggles = RealismToggles(
                bearingHold = false,
                altitudeDrift = false,
                accuracyWarmup = false,
                satelliteJitter = false,
                signalDropout = false,
            ),
            seed = 6L,
        )
        val fix = realism.next(0.0, 3.0, 1.0, 123f)
        assertTrue(fix.accuracyMeters > 0f)
        assertEquals(123f, fix.bearingDeg, 1e-6f)
        assertFalse(fix.dropout)
    }

    @Test
    fun `altitude follows terrain and stays bounded`() {
        val realism = SignalRealism(seed = 21L)
        var maxAbs = 0.0
        repeat(1500) { i ->
            val a = realism.next(i.toDouble(), 3.0, 1.0, 0f).altitudeMeters
            maxAbs = maxOf(maxAbs, kotlin.math.abs(a))
        }
        // Terrain peaks at A1+A2 = 4.5 m plus a bounded barometric walk; a drifting random
        // walk (the old model) would exceed this over 25 minutes.
        assertTrue("maxAbs=$maxAbs", maxAbs <= 5.8)
        assertTrue("altitude never left zero: $maxAbs", maxAbs > 0.5)
    }

    @Test
    fun `altitude depends on distance travelled, not just elapsed time`() {
        // Same seed and same number of steps, different speeds => different distance travelled
        // => different terrain. A model that keyed altitude off time/pure noise would match.
        val slow = SignalRealism(seed = 30L)
        val fast = SignalRealism(seed = 30L)
        repeat(120) { slow.next(it.toDouble(), 1.0, 1.0, 0f) }
        repeat(120) { fast.next(it.toDouble(), 4.0, 1.0, 0f) }
        val aSlow = slow.next(121.0, 1.0, 1.0, 0f).altitudeMeters
        val aFast = fast.next(121.0, 4.0, 1.0, 0f).altitudeMeters
        assertTrue("slow=$aSlow fast=$aFast", kotlin.math.abs(aSlow - aFast) > 0.2)
    }

    @Test
    fun `the first stationary sample keeps its real bearing`() {
        // Regression: with no previous bearing the hold used to report the default 0f and
        // throw away the bearing it was handed.
        val realism = SignalRealism(seed = 8L)
        assertEquals(123f, realism.next(0.0, 0.0, 1.0, 123f).bearingDeg, 1e-6f)
    }

    @Test
    fun `satellites rise from a cold start instead of starting full`() {
        // A cold receiver acquires a handful of satellites and the count climbs toward the
        // steady band as it locks on; it does not start at 11 while accuracy reads 30 m.
        val realism = SignalRealism(toggles = RealismToggles(signalDropout = false), seed = 1L)
        val counts = (0..120).map { realism.next(it.toDouble(), 3.0, 1.0, 0f).satellites }
        val first = counts.first()
        val last = counts.last()
        assertTrue("cold start satellite count too high: $first", first <= 6)
        assertTrue("never rose to a steady sky: first=$first last=$last", last >= 8)
        assertTrue("satellite count fell during lock-on", last > first)
        assertTrue("a satellite count hit zero", counts.all { it > 0 })
        // The early window is clearly lower than the settled window (a trend, not white noise).
        val earlyMean = counts.take(5).average()
        val lateMean = counts.takeLast(5).average()
        assertTrue("no upward trend: early=$earlyMean late=$lateMean", lateMean > earlyMean + 2.0)
    }

    @Test
    fun `satellite changes are slow, not per-frame white noise`() {
        val realism = SignalRealism(toggles = RealismToggles(signalDropout = false), seed = 2L)
        val counts = (0..200).map { realism.next(it.toDouble(), 3.0, 1.0, 0f).satellites }
        // Settled sky: adjacent samples rarely jump by more than one satellite.
        val jumps = counts.takeLast(120).zipWithNext { a, b -> kotlin.math.abs(a - b) }
        val bigJumps = jumps.count { it > 2 }
        assertTrue("satellite count churned every frame: bigJumps=$bigJumps", bigJumps <= 6)
    }

    @Test
    fun `settled accuracy breathes over a plausible band, not a constant 5`() {
        val realism = SignalRealism(seed = 4L)
        val settled = (60..200).map { realism.next(it.toDouble(), 3.0, 1.0, 0f).accuracyMeters.toDouble() }
        val mean = settled.average()
        val sd = kotlin.math.sqrt(settled.sumOf { (it - mean) * (it - mean) } / settled.size)
        // A steady fix still wanders a few hundred millimetres around ~5 m (4..7 band, not flat).
        assertTrue("settled accuracy mean=$mean out of band", mean in 4.0..7.0)
        assertTrue("settled accuracy is a constant", sd > 0.1)
        assertTrue("settled accuracy too volatile: sd=$sd", sd < 1.0)
        assertTrue("accuracy never left ~5.0", settled.distinct().size > 10)
    }
}
