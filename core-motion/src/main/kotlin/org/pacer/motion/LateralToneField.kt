package org.pacer.motion

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.sin
import kotlin.random.Random

/** One sinusoidal lateral tone: [amplitudeMeters] * sin(2*pi*s/[wavelengthMeters] + [phaseRad]). */
data class LateralTone(
    val wavelengthMeters: Double,
    val amplitudeMeters: Double,
    val phaseRad: Double,
)

/**
 * A field of lateral sine tones and the spectral probes used to judge how "irregular" a
 * sampled offset sequence is.
 *
 * WHY MULTIPLE INCOMMENSURATE TONES. A single sine of wavelength lambda is a metronome: its
 * autocorrelation returns to +1 every lambda metres and its spectrum is one spike. Summing
 * several sines whose frequencies stand in no simple integer ratio gives an almost-periodic
 * signal whose exact repeat needs every `f_i * tau` to be integral at once - impossible except
 * at tau = 0 in exact arithmetic, and astronomically far away in floating point. The energy is
 * spread across several spectral lines, so no lag shows a dominant rebound. The residual
 * "single tone feel" is only removed once each component's energy share is under ~0.35, which
 * the caller guarantees by weighting amplitude roughly with sqrt(wavelength).
 *
 * Pure Kotlin/JVM, no allocation beyond the tone list built once at construction.
 */
object LateralToneField {

    private const val TWO_PI = 2.0 * PI

    /** Sum of `A_i * sin(2*pi*s/lambda_i + phi_i)`. Pure in `(sMeters, tones)`. */
    fun evaluate(sMeters: Double, tones: List<LateralTone>): Double {
        var sum = 0.0
        for (t in tones) {
            sum += t.amplitudeMeters * sin(TWO_PI * sMeters / t.wavelengthMeters + t.phaseRad)
        }
        return sum
    }

    /**
     * Draws [count] tones whose wavelengths are related by irrational ratios of the given
     * [baseWavelengthMeters], with a small per-tone jitter that makes every pairwise frequency
     * ratio irrational. Amplitudes are split so the total is [totalAmplitudeMeters], weighted by
     * `ratio^(-amplitudeDecay)` (default flat). Phases are uniform in [0, 2*pi).
     */
    fun drawIncommensurate(
        seed: Long,
        baseWavelengthMeters: Double,
        count: Int,
        totalAmplitudeMeters: Double,
        amplitudeDecay: Double = 1.0,
    ): List<LateralTone> {
        require(baseWavelengthMeters > 0.0) { "baseWavelengthMeters must be positive" }
        require(count >= 1) { "count must be >= 1" }
        val rng = Random(seed)
        // Irrational ratios: 1, golden ratio, sqrt2, sqrt3, sqrt5, ... never two of these
        // form a low-order rational pair, so the sum has no short common period.
        val ratios = doubleArrayOf(
            1.0,
            (1.0 + kotlin.math.sqrt(5.0)) / 2.0,
            kotlin.math.sqrt(2.0),
            kotlin.math.sqrt(3.0),
            kotlin.math.sqrt(5.0),
            kotlin.math.sqrt(7.0),
        )
        val weights = DoubleArray(count) { i ->
            val r = ratios[i % ratios.size]
            Math.pow(r, -amplitudeDecay)
        }
        val weightSum = weights.sum()
        val tones = ArrayList<LateralTone>(count)
        for (i in 0 until count) {
            val ratio = ratios[i % ratios.size]
            // base/ratio * (1 +/- 8%) keeps the nominal family but breaks integer ties.
            val jitter = 1.0 + 0.08 * (2.0 * rng.nextDouble() - 1.0)
            val wavelength = baseWavelengthMeters / ratio * jitter
            val amplitude = totalAmplitudeMeters * weights[i] / weightSum
            val phase = rng.nextDouble(0.0, TWO_PI)
            tones += LateralTone(wavelength, amplitude, phase)
        }
        return tones
    }

    // --- spectral probes (shared by tests and diagnostics) -------------------

    /**
     * One-sided power spectrum of a mean-removed, Hann-windowed signal sampled every
     * [stepMeters]. Bins run from the first positive frequency up to [maxFreqCyclesPerM].
     */
    fun powerSpectrum(
        samples: DoubleArray,
        stepMeters: Double,
        maxFreqCyclesPerM: Double = 0.5,
        bins: Int = 400,
    ): DoubleArray {
        require(stepMeters > 0.0) { "stepMeters must be positive" }
        val n = samples.size
        if (n < 4) return DoubleArray(bins)
        var mean = 0.0
        for (v in samples) mean += v
        mean /= n
        val out = DoubleArray(bins)
        for (b in 0 until bins) {
            val f = maxFreqCyclesPerM * (b + 1.0) / bins
            val w = TWO_PI * f * stepMeters
            var re = 0.0
            var im = 0.0
            for (k in 0 until n) {
                val win = 0.5 - 0.5 * cos(TWO_PI * k / (n - 1).toDouble())
                val a = w * k
                val v = (samples[k] - mean) * win
                re += v * cos(a)
                im -= v * sin(a)
            }
            out[b] = re * re + im * im
        }
        return out
    }

    /** Wavelength (metres) of the strongest spectral bin of [samples]. */
    fun dominantWavelengthMeters(
        samples: DoubleArray,
        stepMeters: Double,
        maxWavelengthMeters: Double = 400.0,
        minWavelengthMeters: Double = 4.0,
    ): Double {
        val maxFreq = 1.0 / minWavelengthMeters
        val bins = 600
        val ps = powerSpectrum(samples, stepMeters, maxFreqCyclesPerM = maxFreq, bins = bins)
        var bestBin = 0
        var best = -1.0
        for (b in ps.indices) {
            if (ps[b] > best) {
                best = ps[b]
                bestBin = b
            }
        }
        val f = maxFreq * (bestBin + 1.0) / bins
        return if (f <= 0.0) maxWavelengthMeters else (1.0 / f).coerceIn(minWavelengthMeters, maxWavelengthMeters)
    }

    /**
     * Band-limited spectral flatness = geometric mean / arithmetic mean of the power spectrum
     * over [minFreqCyclesPerM, maxFreqCyclesPerM], in [0,1]. Restricting to the band the macro
     * motion lives in keeps the many near-empty high-frequency bins from driving the geometric
     * mean to zero. Near 0 is a tonal (spiky) spectrum; higher is flatter / more noise-like.
     */
    fun spectralFlatness(
        samples: DoubleArray,
        stepMeters: Double = 1.0,
        minFreqCyclesPerM: Double = 0.01,
        maxFreqCyclesPerM: Double = 0.15,
    ): Double {
        val bins = 200
        val ps = powerSpectrum(samples, stepMeters, maxFreqCyclesPerM = maxFreqCyclesPerM, bins = bins)
        var logSum = 0.0
        var arith = 0.0
        var count = 0
        for (b in ps.indices) {
            val f = maxFreqCyclesPerM * (b + 1.0) / bins
            if (f < minFreqCyclesPerM) continue
            val v = ps[b] + 1e-12
            logSum += ln(v)
            arith += v
            count++
        }
        if (count == 0) return 0.0
        val geo = exp(logSum / count)
        val am = arith / count
        return if (am <= 0.0) 0.0 else (geo / am).coerceIn(0.0, 1.0)
    }

    /**
     * Ratio of the strongest spectral bin's power to the total power sum, in [0,1]. A single
     * clean tone concentrates most of its power near one bin; a spread multi-tone leaves any
     * one bin a small fraction.
     */
    fun spectralPeakRatio(samples: DoubleArray, stepMeters: Double = 1.0): Double {
        val ps = powerSpectrum(samples, stepMeters)
        var total = 0.0
        var peak = 0.0
        for (p in ps) {
            total += p
            if (p > peak) peak = p
        }
        return if (total <= 0.0) 0.0 else (peak / total).coerceIn(0.0, 1.0)
    }

    /** Peak-to-RMS ratio helper: |max| / rms, useful for diagnosing overshoot. */
    fun crestFactor(samples: DoubleArray): Double {
        if (samples.isEmpty()) return 0.0
        var ss = 0.0
        var peak = 0.0
        for (v in samples) {
            ss += v * v
            peak = max(peak, abs(v))
        }
        val rms = kotlin.math.sqrt(ss / samples.size)
        return if (rms <= 0.0) 0.0 else peak / rms
    }
}
