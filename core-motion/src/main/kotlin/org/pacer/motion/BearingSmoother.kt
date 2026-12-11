package org.pacer.motion

/**
 * Makes the reported course continuous instead of a piecewise-constant polyline bearing.
 *
 * WHY. The raw bearing from [RoutePath.pointAt] is the direction of the segment the point
 * lies on: constant within a segment, then a step jump to the next segment's bearing at a
 * vertex. A 90 degree corner therefore read as one sample at 0 degrees and the next at 90.
 * Real course-over-ground sweeps through the intermediate directions over a second or two
 * and always carries a degree or so of noise, even on a straight.
 *
 * THE MODEL. The reported heading slews toward the geometric bearing at no more than
 * [maxTurnDegPerSec] per second along the shortest arc, so a corner is crossed over a few
 * one-second frames rather than a single step. On top of that base a slow value-noise
 * wobble ([-noiseAmplitudeDeg, +noiseAmplitudeDeg], cell [noiseCellSec] seconds) makes a
 * straight a gentle curve instead of a flat line. The output stays in [0, 360) and, when
 * the subject is (near-)stationary, holds the last heading instead of chasing noise.
 *
 * Pure Kotlin/JVM, seeded so the same run rebuilds the same heading series.
 */
class BearingSmoother(
    seed: Long,
    private val maxTurnDegPerSec: Double = 40.0,
    private val noiseAmplitudeDeg: Double = 1.0,
    private val noiseCellSec: Double = 8.0,
) {
    private val noiseSeed = seed xor NOISE_SALT
    private var base: Float? = null

    fun next(rawBearingDeg: Float, speedMps: Double, dtSec: Double, tSec: Double): Float {
        val prev = base
        if (prev == null) {
            base = normalize(rawBearingDeg)
        } else if (speedMps >= STATIONARY_SPEED_MPS) {
            val delta = shortestDelta(prev, rawBearingDeg)
            val maxStep = (maxTurnDegPerSec * dtSec).toFloat()
            base = normalize(prev + delta.coerceIn(-maxStep, maxStep))
        }
        val b = base ?: normalize(rawBearingDeg)
        // Standing still: hold the heading exactly; a device at rest does not chase noise.
        if (speedMps < STATIONARY_SPEED_MPS) return normalize(b)
        val wobble = (noiseAmplitudeDeg * ValueNoise1D.smooth(noiseSeed, tSec, noiseCellSec)).toFloat()
        return normalize(b + wobble)
    }

    companion object {
        /** Speed below which the heading is held rather than slewed or wobbled. */
        private const val STATIONARY_SPEED_MPS = 0.3

        private const val NOISE_SALT = 0x42454152494E4753L

        /** Wraps an angle in degrees into [0, 360). */
        fun normalize(deg: Float): Float {
            var d = deg % 360f
            if (d < 0f) d += 360f
            return d
        }

        /** Signed shortest angular difference `to - from`, in (-180, 180]. */
        fun shortestDelta(fromDeg: Float, toDeg: Float): Float {
            var d = (toDeg - fromDeg) % 360f
            if (d > 180f) d -= 360f
            if (d < -180f) d += 360f
            return d
        }
    }
}
