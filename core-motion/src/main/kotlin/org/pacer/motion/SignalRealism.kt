package org.pacer.motion

import kotlin.math.max
import kotlin.math.PI
import kotlin.math.sin
import kotlin.random.Random

/**
 * GPS signal-realism model: accuracy warmup, altitude drift, satellite count,
 * bearing hold while stationary, and random dropouts.
 *
 * Original Pacer implementation. Parameter names echo the *concepts* found in
 * public "GPS realism" discussions (warmup, drift, dropout); every formula
 * below is written from scratch for this project.
 *
 * Which of those behaviours are simulated is a user decision, so each one is gated on
 * [toggles]. A disabled behaviour reports the steady value it would have converged to,
 * not a zero: a device with a warm almanac and a recent fix is a real device too, and
 * zeroes would be a different lie rather than no lie.
 */
class SignalRealism(
    private val toggles: RealismToggles = RealismToggles(),
    private val warmupSec: Double = 30.0,
    private val warmAccuracyMeters: Float = 30f,
    private val steadyAccuracyMeters: Float = 5f,
    private val dropoutPerMinute: Double = 0.3,
    private val dropoutMaxSec: Double = 3.0,
    seed: Long = Random.nextLong(),
) {
    private val rng = Random(seed)
    private var altitudeWalk = 0.0
    private var distanceMeters = 0.0
    private var dropoutLeft = 0.0
    private var nextDropoutAt = drawNextDropout()
    private var lastBearing = 0f
    private var hasBearing = false

    data class Fix(
        val accuracyMeters: Float,
        val altitudeMeters: Double,
        val satellites: Int,
        val bearingDeg: Float,
        val dropout: Boolean,
    )

    fun next(tSec: Double, speedMps: Double, dtSec: Double, bearingDeg: Float): Fix {
        // Accuracy warmup: exponential converge warm -> steady. Once settled the value must
        // still breathe a few centimetres: a perfectly constant accuracy is a fingerprint
        // (TrackAudit's own accuracy_stability rule flags a flat accuracy series), so the
        // steady value gets a small dither rather than repeating to the last bit.
        val accuracy = if (toggles.accuracyWarmup) {
            val k = (tSec / warmupSec).coerceIn(0.0, 1.0)
            val base = steadyAccuracyMeters + (warmAccuracyMeters - steadyAccuracyMeters) * (1 - k) * (1 - k)
            (base + rng.nextDouble(-ACCURACY_DITHER, ACCURACY_DITHER)).toFloat().coerceAtLeast(0.5f)
        } else {
            steadyAccuracyMeters
        }

        // Distance travelled, integrated from speed. Altitude is a function of where the
        // subject is on the ground, so it has to know how far they have gone.
        distanceMeters += speedMps * dtSec

        // Altitude: terrain (below) plus a small cm-level walk. A flat altitude regardless of
        // position is a fingerprint - real terrain rises and falls with distance - so the
        // bulk of the value now follows distance, with the walk only adding sensor noise.
        val altitude = if (toggles.altitudeDrift) {
            // Mean-reverting (OU) barometric noise, not a pure random walk: an unbounded walk
            // drifts metres away over a long run. Stationary sd ~0.16 m, invisible next to
            // the terrain but enough that no two seconds are bit-identical.
            altitudeWalk += (-WALK_REVERSION * altitudeWalk + rng.nextDouble(-1.0, 1.0) * 0.05) * dtSec
            terrainAltitude(distanceMeters) + altitudeWalk
        } else {
            0.0
        }

        // Satellites: uniform 7..14 while moving, dips during dropout. With the jitter
        // off the count is reported steady, which is what a device with a solid fix does.
        var satellites = if (toggles.satelliteJitter) rng.nextInt(7, 15) else STEADY_SATELLITES
        var dropout = false
        if (dropoutLeft > 0) {
            dropoutLeft -= dtSec
            dropout = true
            satellites = max(3, satellites - 4)
        } else if (tSec >= nextDropoutAt) {
            dropoutLeft = rng.nextDouble(1.0, dropoutMaxSec)
            nextDropoutAt = tSec + drawNextDropout()
            dropout = true
        }

        // Bearing hold: keep last bearing when (near-)stationary. The `hasBearing` guard is
        // what makes the very first sample honest: a run that starts standing still used to
        // report bearing 0 (the field's default) instead of the bearing it was handed.
        val bearing = if (toggles.bearingHold && speedMps < 0.3 && hasBearing) {
            lastBearing
        } else {
            bearingDeg.also { lastBearing = it; hasBearing = true }
        }

        return Fix(accuracy, altitude, satellites, bearing, dropout)
    }

    private fun drawNextDropout(): Double {
        if (!toggles.signalDropout || dropoutPerMinute <= 0) return Double.POSITIVE_INFINITY
        val rate = dropoutPerMinute / 60.0
        return -kotlin.math.ln(1 - rng.nextDouble()) / rate
    }

    private companion object {
        /** Mid-band of the jittered satellite count, reported when jitter is off. */
        const val STEADY_SATELLITES = 11

        // Gentle terrain: two long-wavelength harmonics. Peak slope is
        // A1*2pi/L1 + A2*2pi/L2 = 0.0236 + 0.0314 = 0.055, under a plausible 0.08 ceiling,
        // so altitude rolls with distance without ever looking like a cliff.
        const val TERRAIN_A1 = 3.0
        const val TERRAIN_L1 = 800.0
        const val TERRAIN_A2 = 1.5
        const val TERRAIN_L2 = 300.0
        const val TERRAIN_PHASE = 0.4

        /** Mean-reversion rate of the barometric noise walk (1/s); keeps it bounded. */
        const val WALK_REVERSION = 0.05

        /** Peak dither added to the settled accuracy, in metres (removes the flat-accuracy fingerprint). */
        const val ACCURACY_DITHER = 0.35

        fun terrainAltitude(distanceMeters: Double): Double =
            TERRAIN_A1 * sin(2.0 * PI * distanceMeters / TERRAIN_L1) +
                TERRAIN_A2 * sin(2.0 * PI * distanceMeters / TERRAIN_L2 + TERRAIN_PHASE)
    }
}
