package org.pacer.motion

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Tests for [LateralToneField] - the sum-of-incommensurate-tones primitive and its spectral
 * probes. The key property: several irrational-ratio tones do not repeat at any short lag, and
 * their spectrum is not dominated by a single line.
 */
class LateralToneFieldTest {

    private fun acf(x: DoubleArray, lag: Int): Double {
        var mean = 0.0
        for (v in x) mean += v
        mean /= x.size
        var den = 0.0
        for (v in x) den += (v - mean) * (v - mean)
        var s = 0.0
        for (i in 0 until x.size - lag) s += (x[i] - mean) * (x[i + lag] - mean)
        return if (den > 0.0) s / den else 0.0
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

    @Test
    fun `sum of tones is bounded by the sum of amplitudes`() {
        val tones = listOf(
            LateralTone(11.0, 0.1, 0.3),
            LateralTone(29.0, 0.3, 1.1),
            LateralTone(73.0, 0.36, 2.0),
        )
        val bound = tones.sumOf { it.amplitudeMeters }
        var s = 0.0
        while (s <= 1000.0) {
            assertTrue("exceeded bound", abs(LateralToneField.evaluate(s, tones)) <= bound + 1e-9)
            s += 0.5
        }
    }

    @Test
    fun `incommensurate set does not repeat at a tone wavelength`() {
        // A single clean tone is the metronome the design fights: ACF ~1 at its own wavelength.
        val single = listOf(LateralTone(30.0, 0.5, 0.0))
        val singleSeries = DoubleArray(2001) { k -> LateralToneField.evaluate(k.toDouble(), single) }
        assertTrue("single tone ACF at lambda should be ~1", acf(singleSeries, 30) > 0.9)

        // The drawn set spreads energy so no single lag rebounds to a coherent copy.
        val tones = LateralToneField.drawIncommensurate(seed = 42L, baseWavelengthMeters = 30.0, count = 5, totalAmplitudeMeters = 0.8)
        val multiSeries = DoubleArray(2001) { k -> LateralToneField.evaluate(k.toDouble(), tones) }
        assertTrue("multi-tone ACF at 30 m too high: ${acf(multiSeries, 30)}", acf(multiSeries, 30) < 0.6)
    }

    @Test
    fun `drawn tones cross zero irregularly`() {
        val tones = LateralToneField.drawIncommensurate(seed = 7L, baseWavelengthMeters = 30.0, count = 5, totalAmplitudeMeters = 0.8)
        val series = DoubleArray(3001) { k -> LateralToneField.evaluate(k.toDouble(), tones) }
        val cv = zeroCrossCv(series)
        assertTrue("zero-crossing CV too small: $cv", cv > 0.15)
    }

    @Test
    fun `dominant wavelength stays in the family`() {
        val tones = LateralToneField.drawIncommensurate(seed = 3L, baseWavelengthMeters = 30.0, count = 5, totalAmplitudeMeters = 0.8)
        val series = DoubleArray(2001) { k -> LateralToneField.evaluate(k.toDouble(), tones) }
        val lambda = LateralToneField.dominantWavelengthMeters(series, stepMeters = 1.0)
        assertTrue("dominant wavelength out of family: $lambda", lambda in 15.0..45.0)
    }

    @Test
    fun `spectral flatness is finite and in range`() {
        val tones = LateralToneField.drawIncommensurate(seed = 5L, baseWavelengthMeters = 30.0, count = 5, totalAmplitudeMeters = 0.8)
        val series = DoubleArray(3001) { k -> LateralToneField.evaluate(k.toDouble(), tones) }
        val sf = LateralToneField.spectralFlatness(series, stepMeters = 1.0)
        assertTrue("spectral flatness not finite: $sf", !sf.isNaN())
        assertTrue("spectral flatness out of range: $sf", sf in 0.0..1.0)
    }

    @Test
    fun `evaluate is a pure function of s`() {
        val tones = LateralToneField.drawIncommensurate(seed = 9L, baseWavelengthMeters = 30.0, count = 5, totalAmplitudeMeters = 0.8)
        var s = 0.0
        while (s <= 500.0) {
            assertEquals(LateralToneField.evaluate(s, tones), LateralToneField.evaluate(s, tones), 0.0)
            s += 0.5
        }
    }
}
