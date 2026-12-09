package org.pacer.motion

import kotlin.math.PI
import kotlin.math.sin
import kotlin.random.Random

/**
 * Smooth physiological variability layered on top of the deterministic gait waveform.
 *
 * The base waveform ([SensorWaveGenerator]) is a fixed-shape harmonic at the current cadence;
 * on its own every stride is identical, which is the "too perfect" tell a real trace never has.
 * A runner's effort and pace wander on a scale of seconds to a minute: breathing, a rough patch
 * of ground, a slight surge and settle. This model produces that as a sum of a few slow
 * sinusoids with seeded phases, so the variation is:
 *
 *  - bounded: intensity in [1 - depth, 1], cadence factor in [1 - depth, 1 + depth] - never a
 *    spike, so no sample can exceed the amplitude the base waveform already guarantees;
 *  - smooth: every component has a period of many seconds, so at 20-50 Hz sampling the value
 *    moves a fraction of a percent per sample - correlated texture, not white noise (uniform
 *    per-sample jitter is exactly what made the fabricated trace read as synthetic);
 *  - reproducible: same seed, same curve.
 *
 * It is applied as a multiplier, so a null texture leaves the waveform byte-for-byte as it was;
 * the numeric tests that pin the base waveform therefore stand unchanged.
 */
class GaitTexture(
    seed: Long = Random.nextLong(),
    /** How far intensity dips below full: 0.12 means it ranges over [0.88, 1.0]. */
    private val intensityDepth: Double = 0.12,
    /** How far cadence wobbles either side: 0.035 means +/-3.5%. */
    private val cadenceDepth: Double = 0.035,
) {
    private val iFreq = DoubleArray(3)
    private val iPhase = DoubleArray(3)
    private val cFreq = DoubleArray(2)
    private val cPhase = DoubleArray(2)

    init {
        require(intensityDepth in 0.0..0.5) { "intensityDepth out of range" }
        require(cadenceDepth in 0.0..0.2) { "cadenceDepth out of range" }
        val rng = Random(seed)
        // Intensities: periods ~8 s, ~21 s, ~55 s. Incommensurate on purpose so the combined
        // pattern does not visibly repeat inside a normal run.
        iFreq[0] = 0.11 + rng.nextDouble(-0.02, 0.02)
        iFreq[1] = 0.045 + rng.nextDouble(-0.01, 0.01)
        iFreq[2] = 0.017 + rng.nextDouble(-0.004, 0.004)
        for (k in iFreq.indices) iPhase[k] = rng.nextDouble(0.0, 2 * PI)
        // Cadence: periods ~17 s and ~40 s.
        cFreq[0] = 0.06 + rng.nextDouble(-0.01, 0.01)
        cFreq[1] = 0.025 + rng.nextDouble(-0.005, 0.005)
        for (k in cFreq.indices) cPhase[k] = rng.nextDouble(0.0, 2 * PI)
    }

    /**
     * Amplitude multiplier in [1 - intensityDepth, 1]. 1.0 is full effort; the dip models the
     * softer strides of a tired or rough moment. Never above 1, so it can only make the
     * waveform gentler, never exceed the base amplitude.
     */
    fun intensityAt(tSec: Double): Double {
        val s = 0.55 * sin(2 * PI * iFreq[0] * tSec + iPhase[0]) +
            0.30 * sin(2 * PI * iFreq[1] * tSec + iPhase[1]) +
            0.15 * sin(2 * PI * iFreq[2] * tSec + iPhase[2])
        val norm = (0.5 + 0.5 * s).coerceIn(0.0, 1.0)
        return 1.0 - intensityDepth * norm
    }

    /** Cadence multiplier in [1 - cadenceDepth, 1 + cadenceDepth]: a slow pace wobble. */
    fun cadenceFactorAt(tSec: Double): Double {
        val s = 0.7 * sin(2 * PI * cFreq[0] * tSec + cPhase[0]) +
            0.3 * sin(2 * PI * cFreq[1] * tSec + cPhase[1])
        return 1.0 + cadenceDepth * s.coerceIn(-1.0, 1.0)
    }
}
