package org.pacer.motion

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin
import kotlin.random.Random

/**
 * Synthetic accelerometer waveform and step-event stream linked to cadence.
 *
 * The physics: while running the body bounces at step frequency, but a real accelerometer
 * trace is NOT a pure sine - the vertical axis carries a strong second harmonic (the
 * "double bounce" of heel-strike and toe-off), the lateral axis sways at the fundamental,
 * and there is a smaller forward/back component at twice the step frequency. A single sine
 * on every axis is a textbook fabricator tell, so the waveform is shaped from the same
 * fundamental plus its harmonics, and its amplitude scales with how fast the subject moves
 * (a walk bounces far less than a run).
 *
 * The numeric bands below are Pacer's own choices:
 * - Z amplitude 3.5 m/s^2, Y amplitude 1.5 m/s^2, forward 0.8 m/s^2, jitter +/-0.15 m/s^2
 * - harmonic mix: vertical 0.72 fundamental / 0.28 second harmonic, lateral 0.85 / 0.15.
 *   The coefficients sum to <= 1 so the composite peak never exceeds the base amplitude
 *   (measured peaks: vertical 0.868, lateral 0.897 of the nominal amplitude).
 */
class SensorWaveGenerator(
    private val zAmplitude: Double = Z_AMPLITUDE,
    private val yAmplitude: Double = Y_AMPLITUDE,
    private val jitter: Double = JITTER,
    seed: Long = Random.nextLong(),
) {
    private val rng = Random(seed)

    companion object {

        /** Z amplitude in m/s^2: the vertical bounce of a running body at full intensity. */
        const val Z_AMPLITUDE = 3.5

        /** Y amplitude in m/s^2: the lateral sway at full intensity. */
        const val Y_AMPLITUDE = 1.5

        /** Uniform jitter added to every axis, in m/s^2. */
        const val JITTER = 0.15

        /** Forward/back acceleration peak at full intensity, in m/s^2. */
        const val FORWARD_ACCEL = 0.8

        /** Peak yaw (turn) angular velocity of a walking body, rad/s. */
        const val GYRO_YAW_AMPLITUDE = 0.6

        /** Peak pitch/roll angular velocity, rad/s. */
        const val GYRO_TILT_AMPLITUDE = 0.25

        /** Uniform jitter added to every gyroscope axis, rad/s. */
        const val GYRO_JITTER = 0.03

        /** Peak heading sway encoded in the rotation vector, degrees. */
        const val ROTATION_HEADING_AMPLITUDE_DEG = 8.0

        /** Fixed forward pitch of a hand-held device, degrees. */
        const val ROTATION_PITCH_DEG = -10.0

        /** Vertical-axis harmonic mix; the two coefficients sum to 1.0 (peak <= amplitude). */
        const val VERT_FUNDAMENTAL = 0.72
        const val VERT_SECOND_HARMONIC = 0.28

        /** Lateral-axis harmonic mix; sums to 1.0. */
        const val LAT_FUNDAMENTAL = 0.85
        const val LAT_SECOND_HARMONIC = 0.15

        /** Speed at which the gait reaches full amplitude (a 3 m/s jog). */
        const val FULL_INTENSITY_SPEED_MPS = 3.0

        /** Cadence at which the live waveform reaches full amplitude. */
        const val FULL_INTENSITY_CADENCE_SPM = 180.0

        /** Gait intensity in [0,1] from speed: a walk bounces less than a run. */
        fun intensityFromSpeed(speedMps: Double): Double =
            (speedMps / FULL_INTENSITY_SPEED_MPS).coerceIn(0.0, 1.0)

        /** Gait intensity in [0,1] from cadence, for the wall-clock [Live] path. */
        fun intensityFromCadence(cadenceSpm: Double): Double =
            (cadenceSpm / FULL_INTENSITY_CADENCE_SPM).coerceIn(0.0, 1.0)

        /**
         * The three axis values at [phase] radians, in m/s^2, as (ax, ay, az).
         *
         * [generate] below and the live hook both come through here, so the waveform an app
         * receives IS the one the tests describe. [intensity] in [0,1] scales every axis by
         * how hard the subject is moving; it defaults to full amplitude. Phase offsets are
         * zero so a frozen phase (standing still) yields pure jitter on every axis.
         */
        fun axes(
            phase: Double,
            random: Random,
            zAmplitude: Double = Z_AMPLITUDE,
            yAmplitude: Double = Y_AMPLITUDE,
            jitter: Double = JITTER,
            intensity: Double = 1.0,
        ): Triple<Double, Double, Double> {
            val amp = intensity.coerceIn(0.0, 1.0)
            val vert = zAmplitude * amp
            val lat = yAmplitude * amp
            val s1 = sin(phase)
            val s2 = sin(2 * phase)
            val ax = FORWARD_ACCEL * amp * s2 + jitterOf(random, jitter)
            val ay = lat * (LAT_FUNDAMENTAL * s1 + LAT_SECOND_HARMONIC * s2) + jitterOf(random, jitter)
            val az = vert * (VERT_FUNDAMENTAL * s1 + VERT_SECOND_HARMONIC * s2) + jitterOf(random, jitter)
            return Triple(ax, ay, az)
        }

        /** A uniform draw in [-jitter, jitter]; zero (and no draw) when jitter is off. */
        private fun jitterOf(random: Random, jitter: Double): Double =
            if (jitter > 0.0) random.nextDouble(-jitter, jitter) else 0.0

        /**
         * Gyroscope angular velocity at [phase], rad/s, as (gx, gy, gz).
         *
         * A walking body turns its trunk back and forth at step frequency: the dominant
         * signal is yaw (gz) at the fundamental, with pitch/roll (gx at twice, gy at the
         * fundamental) a quarter of that. Without this a device that "walks" kilometres in
         * the app emits a flat-zero gyroscope trace, which reads as a device lying on a desk.
         * The waveform scales with [intensity] so a standstill is pure jitter and a run turns
         * more than a walk. Phase offsets stay zero so a frozen phase gives pure jitter.
         */
        fun gyroAxes(
            phase: Double,
            random: Random,
            jitter: Double = GYRO_JITTER,
            intensity: Double = 1.0,
        ): Triple<Double, Double, Double> {
            val amp = intensity.coerceIn(0.0, 1.0)
            val gx = GYRO_TILT_AMPLITUDE * amp * sin(2 * phase) + jitterOf(random, jitter)
            val gy = GYRO_TILT_AMPLITUDE * amp * cos(phase) + jitterOf(random, jitter)
            val gz = GYRO_YAW_AMPLITUDE * amp * sin(phase) + jitterOf(random, jitter)
            return Triple(gx, gy, gz)
        }

        /**
         * A unit rotation-vector quaternion (x, y, z, w) for a hand-held device walking.
         *
         * Composed from a fixed forward pitch and a heading that sways with the step cycle.
         * The result is always unit length (a normalized rotation vector is what the sensor
         * contract promises), and the yaw term makes successive samples differ, so the device
         * is not reported as perfectly still while the coordinates advance.
         */
        fun rotationVector(phase: Double, intensity: Double = 1.0): FloatArray {
            val amp = intensity.coerceIn(0.0, 1.0)
            val yaw = Math.toRadians(ROTATION_HEADING_AMPLITUDE_DEG * amp) * sin(phase)
            val pitch = Math.toRadians(ROTATION_PITCH_DEG) * amp
            val hy = yaw / 2.0
            val hp = pitch / 2.0
            val cy = cos(hy)
            val sy = sin(hy)
            val cp = cos(hp)
            val sp = sin(hp)
            // q = yaw(around Z) * pitch(around X).
            return floatArrayOf(
                (cy * sp).toFloat(),
                (sy * sp).toFloat(),
                (sy * cp).toFloat(),
                (cy * cp).toFloat(),
            )
        }
    }

    /** One accelerometer sample: axis accelerations in m/s^2 plus timestamps. */
    data class AccelSample(
        val tNanos: Long,
        val ax: Double,
        val ay: Double,
        val az: Double,
    )

    /** One step-detector event. */
    data class StepEvent(
        val tNanos: Long,
    )

    /**
     * Generate accelerometer samples and step events for a speed curve.
     *
     * @param samples speed curve from [SpeedProfile]/[Humanizer]
     * @param sampleHz accelerometer sampling rate, typical 20..50 Hz
     * @param baseTimeNanos starting timestamp (e.g. SystemClock.elapsedRealtimeNanos)
     */
    fun generate(
        samples: List<SpeedSample>,
        sampleHz: Int = 25,
        baseTimeNanos: Long = 0L,
        texture: GaitTexture? = null,
    ): Pair<List<AccelSample>, List<StepEvent>> {
        require(sampleHz in 10..200) { "sampleHz out of range" }
        if (samples.isEmpty()) return emptyList<AccelSample>() to emptyList<StepEvent>()

        val step = 1.0 / sampleHz
        val acc = ArrayList<AccelSample>()
        val events = ArrayList<StepEvent>()
        var nextStepAt = 0.0
        var t = 0.0
        var phase = 0.0
        val endT = samples.last().tSec

        while (t <= endT) {
            val speed = speedAt(samples, t)
            // The generator's own stream, so the same seed produces the same samples:
            // cadence jitter drawn from the process-wide Random made this function
            // non-reproducible despite taking a seed.
            val cadence = StrideLinker.cadenceForSpeed(speed, rng = rng) *
                (texture?.cadenceFactorAt(t) ?: 1.0)
            // Phase accumulates so cadence changes do not jump the waveform.
            val intensity = intensityFromSpeed(speed) * (texture?.intensityAt(t) ?: 1.0)
            val (ax, ay, az) = axes(phase, rng, zAmplitude, yAmplitude, jitter, intensity)
            val tNanos = baseTimeNanos + (t * 1e9).toLong()
            acc += AccelSample(tNanos, ax, ay, az)

            // Step events: fire when cadence is meaningful (moving).
            if (cadence > 0) {
                val period = 60.0 / cadence
                while (nextStepAt <= t) {
                    events += StepEvent(baseTimeNanos + (nextStepAt * 1e9).toLong())
                    nextStepAt += period
                }
            }
            phase += 2 * PI * (cadence / 60.0) * step
            t += step
        }
        return acc to events
    }

    private fun speedAt(samples: List<SpeedSample>, t: Double): Double {
        // Linear search is fine for typical run sizes; binary search for big inputs.
        if (t <= samples[0].tSec) return samples[0].speedMps
        if (t >= samples.last().tSec) return samples.last().speedMps
        var lo = 0
        var hi = samples.size - 1
        while (lo + 1 < hi) {
            val mid = (lo + hi) / 2
            if (samples[mid].tSec <= t) lo = mid else hi = mid
        }
        val span = samples[hi].tSec - samples[lo].tSec
        val f = if (span <= 0) 0.0 else (t - samples[lo].tSec) / span
        return samples[lo].speedMps + (samples[hi].speedMps - samples[lo].speedMps) * f
    }

    /**
     * The same waveform advanced by wall clock instead of precomputed over a speed
     * curve, because the hook is asked for one sample at a time as the platform
     * dispatches sensor events and has no curve to generate from.
     *
     * Stateful on purpose: the phase has to accumulate across calls, or a cadence that
     * changes mid-run would jump the waveform instead of bending it.
     */
    class Live(
        seed: Long = Random.nextLong(),
        private val zAmplitude: Double = Z_AMPLITUDE,
        private val yAmplitude: Double = Y_AMPLITUDE,
        private val jitter: Double = JITTER,
        private val texture: GaitTexture? = null,
    ) {
        private val rng = Random(seed)
        private var phase = 0.0
        private var lastMillis = 0L

        /**
         * Axis accelerations at [nowMillis], with the phase advanced by [cadenceSpm]
         * since the previous call. The first call only anchors the clock.
         */
        fun at(nowMillis: Long, cadenceSpm: Double): Triple<Double, Double, Double> {
            val tSec = nowMillis / 1000.0
            val cadence = cadenceSpm * (texture?.cadenceFactorAt(tSec) ?: 1.0)
            if (lastMillis != 0L) {
                val dtSec = ((nowMillis - lastMillis).coerceAtLeast(0L)) / 1000.0
                phase += 2 * PI * (cadence / 60.0) * dtSec
            }
            lastMillis = nowMillis
            val intensity = intensityFromCadence(cadenceSpm) * (texture?.intensityAt(tSec) ?: 1.0)
            return axes(phase, rng, zAmplitude, yAmplitude, jitter, intensity)
        }

        /**
         * Gyroscope sample at [nowMillis]. Stateless in phase (derived from the clock and
         * cadence), so the gyro/rotation streams do not disturb the accelerometer's
         * accumulated [phase] and can be read on their own event cadence.
         */
        fun gyroAt(nowMillis: Long, cadenceSpm: Double): Triple<Double, Double, Double> {
            val tSec = nowMillis / 1000.0
            val cadence = cadenceSpm * (texture?.cadenceFactorAt(tSec) ?: 1.0)
            val p = 2 * PI * (cadence / 60.0) * tSec
            val intensity = intensityFromCadence(cadenceSpm) * (texture?.intensityAt(tSec) ?: 1.0)
            return gyroAxes(p, rng, intensity = intensity)
        }

        /** Rotation-vector quaternion at [nowMillis]; same stateless phase as [gyroAt]. */
        fun rotationAt(nowMillis: Long, cadenceSpm: Double): FloatArray {
            val tSec = nowMillis / 1000.0
            val cadence = cadenceSpm * (texture?.cadenceFactorAt(tSec) ?: 1.0)
            val p = 2 * PI * (cadence / 60.0) * tSec
            val intensity = intensityFromCadence(cadenceSpm) * (texture?.intensityAt(tSec) ?: 1.0)
            return rotationVector(p, intensity)
        }
    }
}
