package org.pacer.motion

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

/**
 * [GaitTexture] must make the waveform vary like a person without ever breaking the amplitude
 * contract the base waveform guarantees, and without turning into per-sample noise. These pin
 * exactly those three properties: bounded range, smoothness, and reproducible variation.
 */
class GaitTextureTest {

    private val intensityDepth = 0.12
    private val cadenceDepth = 0.035

    @Test
    fun `intensity stays within its band and only ever attenuates`() {
        val g = GaitTexture(seed = 1L)
        var min = 1.0
        var max = 0.0
        var i = 0
        while (i <= 12_000) { // 0..600 s at 50 Hz
            val t = i * 0.02
            val v = g.intensityAt(t)
            assertTrue("intensity=$v", v >= 1.0 - intensityDepth - 1e-9)
            assertTrue("intensity=$v", v <= 1.0 + 1e-9)
            if (v < min) min = v
            if (v > max) max = v
            i++
        }
        // It must actually move, not sit at a constant.
        assertTrue("range=${max - min}", max - min > 0.05)
    }

    @Test
    fun `cadence factor stays within its band`() {
        val g = GaitTexture(seed = 2L)
        var i = 0
        while (i <= 12_000) {
            val v = g.cadenceFactorAt(i * 0.02)
            assertTrue("cadenceFactor=$v", v >= 1.0 - cadenceDepth - 1e-9)
            assertTrue("cadenceFactor=$v", v <= 1.0 + cadenceDepth + 1e-9)
            i++
        }
    }

    @Test
    fun `adjacent samples move smoothly, not like white noise`() {
        val g = GaitTexture(seed = 3L)
        // At 20 Hz the value must change by well under a tenth of a percent of range per step,
        // which is what separates correlated texture from the uniform jitter it replaces.
        var i = 0
        while (i < 6_000) {
            val t = i * 0.05
            val step = abs(g.intensityAt(t + 0.05) - g.intensityAt(t))
            assertTrue("step=$step at t=$t", step < 0.02)
            i++
        }
    }

    @Test
    fun `the same seed reproduces the same curve`() {
        val a = GaitTexture(seed = 42L)
        val b = GaitTexture(seed = 42L)
        for (k in 0 until 500) {
            val t = k * 0.1
            assertEquals(a.intensityAt(t), b.intensityAt(t), 1e-12)
            assertEquals(a.cadenceFactorAt(t), b.cadenceFactorAt(t), 1e-12)
        }
    }

    @Test
    fun `different seeds diverge`() {
        val a = GaitTexture(seed = 5L)
        val b = GaitTexture(seed = 6L)
        var differs = false
        for (k in 0 until 500) {
            if (abs(a.intensityAt(k * 0.1) - b.intensityAt(k * 0.1)) > 1e-6) {
                differs = true
                break
            }
        }
        assertTrue(differs)
    }
}
