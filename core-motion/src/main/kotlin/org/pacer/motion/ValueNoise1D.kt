package org.pacer.motion

import kotlin.math.floor

/**
 * Stateless, seed-deterministic 1D value noise and its fractal (1/f) sum.
 *
 * WHY IT EXISTS. The lateral "human" model needs a slow, broadband drift that is a *pure
 * function of distance* so that (a) two samples at nearly the same arc length get nearly the
 * same offset and (b) the app's live marker and the module rebuild the exact same curve from
 * the seed. A stateful random walk cannot do that. Value noise can: the value in any cell is
 * read straight out of a hash of `(seed, octave, cellIndex)` and interpolated, so nothing is
 * carried between calls and memory is O(1) regardless of how long the route is.
 *
 * WHY SMOOTHSTEP. Interpolating the lattice linearly would leave a kink (a non-differentiable
 * corner) at every cell boundary, which a curvature/acceleration audit reads as a data fault.
 * `t*t*(3-2t)` has zero derivative at both ends, so the joined curve is C1 with no visible
 * joint - the same property the serpentine relies on for continuity.
 *
 * The lattice hash is SplitMix64 (the finalizer used by `java.util.SplittableRandom`),
 * fed a mixed `seed + index*golden + octave*salt` so neighbouring cells and octaves are
 * uncorrelated. Pure Kotlin/JVM: no Android, no allocation per sample, unit-testable.
 */
object ValueNoise1D {
    /** 2^53 as a Double, the denominator that maps the top 53 hash bits into [0,1). */
    private const val TWO_POW_53 = 9007199254740992.0

    private const val GOLDEN = 0x9E3779B97F4A7C15uL.toLong()
    private const val OCTAVE_SALT = 0xD1B54A32D192ED03uL.toLong()

    /**
     * SplitMix64 finalizer. Deterministic, avalanches every input bit into every output bit.
     */
    private fun mix64(z0: Long): Long {
        var z = z0
        z = (z xor (z ushr 30)) * 0xBF58476D1CE4E5B9uL.toLong()
        z = (z xor (z ushr 27)) * 0x94D049BB133111EBuL.toLong()
        return z xor (z ushr 31)
    }

    /** Hash of `(seed, index)` mapped to [0,1). Pure, same inputs -> same output, always. */
    fun hash01(seed: Long, index: Long): Double {
        val z = mix64(seed + index * GOLDEN)
        val u = (z ushr 11).toDouble() / TWO_POW_53 // top 53 bits -> [0,1)
        return u
    }

    /** Hash of `(seed, index)` mapped to [-1,1). */
    fun signed01(seed: Long, index: Long): Double = 2.0 * hash01(seed, index) - 1.0

    /**
     * Smooth 1D value noise in [-1,1]; [x] and [cellMeters] are in metres so the caller never
     * has to think in cell units. Lattice values are interpolated with a smoothstep, giving a
     * C1 curve whose derivative vanishes at each cell boundary.
     */
    fun smooth(seed: Long, x: Double, cellMeters: Double): Double {
        require(cellMeters > 0.0) { "cellMeters must be positive" }
        val u = x / cellMeters
        val j = floor(u).toLong()
        val t = u - j
        val s = t * t * (3.0 - 2.0 * t) // smoothstep: s'(0)=s'(1)=0 -> no kink at cell joins
        val a = signed01(seed, j)
        val b = signed01(seed, j + 1)
        return a + (b - a) * s
    }

    /**
     * Fractal sum of [octaves] value-noise layers, each at [lacunarity]x the frequency and
     * [gain]x the amplitude of the one below it. With the defaults (2.0 / 0.5) the power
     * spectrum approximates 1/f (pink): slow structure dominates, fine detail rides on top.
     * Result stays in [-1,1] because it is a normalised sum of [-1,1] layers.
     */
    fun fbm(
        seed: Long,
        x: Double,
        cellMeters: Double,
        octaves: Int,
        lacunarity: Double = 2.0,
        gain: Double = 0.5,
    ): Double {
        require(cellMeters > 0.0) { "cellMeters must be positive" }
        require(octaves >= 1) { "octaves must be >= 1" }
        require(lacunarity > 0.0) { "lacunarity must be positive" }
        var sum = 0.0
        var norm = 0.0
        var amp = 1.0
        var cell = cellMeters
        for (o in 0 until octaves) {
            sum += amp * smooth(seed + o * OCTAVE_SALT, x, cell)
            norm += amp
            amp *= gain
            cell /= lacunarity
        }
        return if (norm > 0.0) sum / norm else 0.0
    }
}
