package org.pacer.motion

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

/**
 * Tests for [ValueNoise1D] - the stateless, seed-deterministic noise the slow drift rides on.
 * It must be a pure function of (seed, s), stay bounded, and be C1 continuous (no kinks).
 */
class ValueNoise1DTest {

    @Test
    fun `hash01 is deterministic and in unit range`() {
        for (seed in longArrayOf(0L, 1L, -7L, 123456789L)) {
            for (index in 0L..50L) {
                val a = ValueNoise1D.hash01(seed, index)
                val b = ValueNoise1D.hash01(seed, index)
                assertEquals("same inputs must hash identically", a, b, 0.0)
                assertTrue("hash01 out of [0,1): $a", a in 0.0..1.0 && a < 1.0)
            }
        }
    }

    @Test
    fun `smooth is continuous with a bounded step`() {
        val seed = 12345L
        val cell = 30.0
        var maxJump = 0.0
        var prev = ValueNoise1D.smooth(seed, 0.0, cell)
        var x = 0.25
        while (x <= 2000.0) {
            val v = ValueNoise1D.smooth(seed, x, cell)
            maxJump = maxOf(maxJump, abs(v - prev))
            prev = v
            x += 0.25
        }
        // Smoothstep slope is bounded by ~3.0/cell; at 0.25 m spacing the jump is a few cm.
        assertTrue("maxJump=$maxJump", maxJump < 0.2)
    }

    @Test
    fun `smooth is roughly zero mean and bounded`() {
        val seed = 77L
        val cell = 40.0
        var sum = 0.0
        var n = 0
        var x = 0.0
        while (x <= 4000.0) {
            val v = ValueNoise1D.smooth(seed, x, cell)
            assertTrue("smooth out of [-1,1]: $v", abs(v) <= 1.0 + 1e-9)
            sum += v
            n++
            x += 1.0
        }
        val mean = sum / n
        assertTrue("mean too far from zero: $mean", abs(mean) < 0.15)
    }

    @Test
    fun `fbm stays within its amplitude envelope`() {
        val seed = 555L
        val cell = 120.0
        var x = 0.0
        while (x <= 5000.0) {
            val v = ValueNoise1D.fbm(seed, x, cell, octaves = 2)
            assertTrue("fbm out of [-1,1]: $v", abs(v) <= 1.0 + 1e-9)
            x += 1.0
        }
    }

    @Test
    fun `different seeds diverge`() {
        var diff = 0.0
        var x = 0.0
        while (x <= 2000.0) {
            diff += abs(ValueNoise1D.smooth(1L, x, 50.0) - ValueNoise1D.smooth(2L, x, 50.0))
            x += 1.0
        }
        assertTrue("two seeds produced the same noise: diff=$diff", diff > 1.0)
    }
}
