package org.pacer.motion

import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Locks in that the signal-realism behaviours are ON by default.
 *
 * These switches are no longer surfaced in the app's settings screen - the product decided
 * the settings page should ship hard-coded, realistic defaults - so the defaults themselves
 * are now the contract. A silent flip to false here would make every generated track look
 * machine-made again, with no UI to notice it from.
 */
class RealismDefaultsTest {

    @Test
    fun `every realism toggle defaults on`() {
        val toggles = RealismToggles()
        assertTrue("bearingHold off by default", toggles.bearingHold)
        assertTrue("altitudeDrift off by default", toggles.altitudeDrift)
        assertTrue("accuracyWarmup off by default", toggles.accuracyWarmup)
        assertTrue("satelliteJitter off by default", toggles.satelliteJitter)
        assertTrue("signalDropout off by default", toggles.signalDropout)
        assertTrue("positionNoise off by default", toggles.positionNoise)
    }

    @Test
    fun `the signal model varies the satellite count by default`() {
        val realism = SignalRealism(seed = 1L)
        val sats = (0 until 60).map { realism.next(it.toDouble(), 3.0, 1.0, 90f).satellites }
        assertTrue("satellite count never varied with default toggles", sats.distinct().size > 1)
        assertTrue("satellite count left the plausible band", sats.all { it in 3..14 })
    }

    @Test
    fun `the motion presets keep cruise noise on`() {
        assertTrue(MotionConfig.walk().cruiseNoiseFraction > 0.0)
        assertTrue(MotionConfig.run().cruiseNoiseFraction > 0.0)
        assertTrue(MotionConfig.ride().cruiseNoiseFraction > 0.0)
    }
}
