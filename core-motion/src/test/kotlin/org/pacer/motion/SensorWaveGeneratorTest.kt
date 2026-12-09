package org.pacer.motion

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SensorWaveGeneratorTest {

    private fun curve(): List<SpeedSample> =
        Humanizer.simulate(MotionConfig.run(), distanceMeters = 800.0, seed = 5L).samples

    @Test
    fun `accel timestamps are monotonic`() {
        val (acc, _) = SensorWaveGenerator(seed = 1L).generate(curve(), baseTimeNanos = 1_000_000_000L)
        assertTrue(acc.size > 100)
        for (i in 1 until acc.size) {
            assertTrue(acc[i].tNanos > acc[i - 1].tNanos)
        }
    }

    @Test
    fun `step events are monotonic and positive count`() {
        val (_, events) = SensorWaveGenerator(seed = 1L).generate(curve())
        assertTrue(events.isNotEmpty())
        for (i in 1 until events.size) {
            assertTrue(events[i].tNanos >= events[i - 1].tNanos)
        }
    }

    @Test
    fun `step count roughly matches reported run steps`() {
        val s = curve()
        val run = Humanizer.simulate(MotionConfig.run(), distanceMeters = 800.0, seed = 5L)
        val (_, events) = SensorWaveGenerator(seed = 1L).generate(s)
        val expected = run.totalSteps
        val ratio = events.size.toDouble() / expected.coerceAtLeast(1)
        assertTrue("events=${events.size} expected=$expected ratio=$ratio", ratio in 0.8..1.2)
    }

    @Test
    fun `accel amplitude stays bounded`() {
        val (acc, _) = SensorWaveGenerator(seed = 1L).generate(curve())
        val maxAz = acc.maxOf { kotlin.math.abs(it.az) }
        assertTrue("maxAz=$maxAz", maxAz < 5.5)
        val maxAy = acc.maxOf { kotlin.math.abs(it.ay) }
        assertTrue("maxAy=$maxAy", maxAy < 3.0)
    }

    @Test
    fun `the same seed generates the same waveform`() {
        // The class takes a seed, so a rebuild from it must be reproducible. The step
        // schedule is where that can leak: cadence jitter taken from the process-wide
        // Random makes two generators with one seed produce different step times.
        val c = curve()
        val (accA, eventsA) = SensorWaveGenerator(seed = 7L).generate(c)
        val (accB, eventsB) = SensorWaveGenerator(seed = 7L).generate(c)
        assertEquals(eventsA, eventsB)
        assertEquals(accA, accB)
    }

    @Test
    fun `empty curve yields empty outputs`() {
        val (acc, events) = SensorWaveGenerator(seed = 1L).generate(emptyList())
        assertTrue(acc.isEmpty() && events.isEmpty())
    }

    @Test
    fun `sample rate controls output density`() {
        val c = curve()
        val (low, _) = SensorWaveGenerator(seed = 1L).generate(c, sampleHz = 20)
        val (high, _) = SensorWaveGenerator(seed = 1L).generate(c, sampleHz = 50)
        assertTrue(high.size > low.size * 2)
        assertEquals(0L, low.first().tNanos)
    }

    // The live waveform is what the hook actually ships, so these assert the property
    // the app relies on rather than the internal shape.

    @Test
    fun `live waveform stays inside its amplitude plus jitter`() {
        val live = SensorWaveGenerator.Live(seed = 11L)
        var maxZ = 0.0
        var maxY = 0.0
        for (i in 0 until 2000) {
            val (_, ay, az) = live.at(i * 20L, cadenceSpm = 180.0)
            maxZ = maxOf(maxZ, kotlin.math.abs(az))
            maxY = maxOf(maxY, kotlin.math.abs(ay))
        }
        assertTrue("maxZ=$maxZ", maxZ <= SensorWaveGenerator.Z_AMPLITUDE + SensorWaveGenerator.JITTER + 1e-9)
        assertTrue("maxY=$maxY", maxY <= SensorWaveGenerator.Y_AMPLITUDE + SensorWaveGenerator.JITTER + 1e-9)
    }

    @Test
    fun `live waveform advances smoothly instead of jumping`() {
        val live = SensorWaveGenerator.Live(seed = 3L)
        // The first call only anchors the clock; the second is one millisecond later at
        // a running cadence, so it must land near the same phase.
        val first = live.at(0L, cadenceSpm = 170.0)
        val next = live.at(1L, cadenceSpm = 170.0)
        assertTrue(kotlin.math.abs(next.third - first.third) < 1.0)
    }

    @Test
    fun `live waveform is frozen without cadence`() {
        val live = SensorWaveGenerator.Live(seed = 3L)
        live.at(0L, cadenceSpm = 0.0)
        val still = (1..5).map { live.at(it * 1000L, cadenceSpm = 0.0) }
        // With no cadence the sine term stays at phase zero, so only jitter is left.
        assertTrue(still.all { kotlin.math.abs(it.third) <= SensorWaveGenerator.JITTER })
    }

    @Test
    fun `live waveform skips backwards time without corrupting the phase`() {
        val live = SensorWaveGenerator.Live(seed = 4L)
        live.at(10_000L, cadenceSpm = 170.0)
        val afterBackwards = live.at(9_000L, cadenceSpm = 170.0)
        assertTrue(kotlin.math.abs(afterBackwards.third) <= SensorWaveGenerator.Z_AMPLITUDE + SensorWaveGenerator.JITTER)
    }

    // --- gait shaping (harmonic content, intensity scaling, forward axis) ----------------

    @Test
    fun `gait folds a second harmonic into the vertical axis`() {
        val rng = kotlin.random.Random(1)
        // At phase pi/2 the fundamental peaks but sin(2*phase)=0, so a shaped wave reads
        // 0.72 * amplitude instead of the full amplitude a pure sine would show.
        val azAtPeak = SensorWaveGenerator.axes(kotlin.math.PI / 2, rng, jitter = 0.0).third
        assertEquals(SensorWaveGenerator.VERT_FUNDAMENTAL * SensorWaveGenerator.Z_AMPLITUDE, azAtPeak, 1e-9)
        // At phase 0 every harmonic term is zero.
        assertEquals(0.0, SensorWaveGenerator.axes(0.0, rng, jitter = 0.0).third, 1e-9)
    }

    @Test
    fun `gait intensity scales the bounce and yields zero at rest`() {
        val rng = kotlin.random.Random(2)
        val full = SensorWaveGenerator.axes(kotlin.math.PI / 2, rng, jitter = 0.0, intensity = 1.0).third
        val half = SensorWaveGenerator.axes(kotlin.math.PI / 2, rng, jitter = 0.0, intensity = 0.5).third
        val none = SensorWaveGenerator.axes(kotlin.math.PI / 2, rng, jitter = 0.0, intensity = 0.0)
        assertEquals(full / 2, half, 1e-9)
        assertEquals(0.0, none.first, 1e-9)
        assertEquals(0.0, none.second, 1e-9)
        assertEquals(0.0, none.third, 1e-9)
    }

    @Test
    fun `gait adds a forward acceleration component`() {
        val rng = kotlin.random.Random(3)
        // Forward axis is sin(2*phase); it peaks at phase pi/4.
        val ax = SensorWaveGenerator.axes(kotlin.math.PI / 4, rng, jitter = 0.0, intensity = 1.0).first
        assertEquals(SensorWaveGenerator.FORWARD_ACCEL, ax, 1e-9)
    }

    @Test
    fun `gait intensity rises with speed`() {
        assertEquals(0.0, SensorWaveGenerator.intensityFromSpeed(0.0), 1e-9)
        assertTrue(SensorWaveGenerator.intensityFromSpeed(3.0) > SensorWaveGenerator.intensityFromSpeed(1.0))
        assertEquals(1.0, SensorWaveGenerator.intensityFromSpeed(10.0), 1e-9)
    }
}
