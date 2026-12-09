package org.pacer.motion

/**
 * Decides which `ASensorEvent` types the native injector rewrites, and produces the values.
 *
 * This is the pure heart of the native global-sensor injector (item ①). The native layer
 * hooks `SensorService` dispatch and, for each event, asks here: is this a type we manage,
 * how many floats does it carry, and what should its values be for a body walking at
 * [cadenceSpm]? The waveform math is reused from [SensorWaveGenerator] so the native output
 * is identical to the Java-layer sensor hooks - one source of truth, two injection points.
 *
 * Android's `Sensor.TYPE_*` constants are duplicated as ints on purpose: this class is in
 * pure-Kotlin `core-motion` and must not reference `android.hardware.Sensor`.
 */
object NativeSensorPlan {

    // Mirrors android.hardware.Sensor type ids (kept in sync by the native bridge test).
    const val TYPE_ACCELEROMETER = 1
    const val TYPE_GYROSCOPE = 4
    const val TYPE_LINEAR_ACCELERATION = 10
    const val TYPE_ROTATION_VECTOR = 11
    const val TYPE_STEP_COUNTER = 19
    const val TYPE_STEP_DETECTOR = 18

    /** Standard gravity, m/s^2, added to the accelerometer's vertical axis. */
    const val GRAVITY = 9.80665

    enum class Kind { ACCELEROMETER, GYROSCOPE, LINEAR_ACCELERATION, ROTATION_VECTOR, STEP_COUNTER, STEP_DETECTOR, UNMANAGED }

    /** Which family [sensorType] belongs to; UNMANAGED means "leave the real event alone". */
    fun kindOf(sensorType: Int): Kind = when (sensorType) {
        TYPE_ACCELEROMETER -> Kind.ACCELEROMETER
        TYPE_GYROSCOPE -> Kind.GYROSCOPE
        TYPE_LINEAR_ACCELERATION -> Kind.LINEAR_ACCELERATION
        TYPE_ROTATION_VECTOR -> Kind.ROTATION_VECTOR
        TYPE_STEP_COUNTER -> Kind.STEP_COUNTER
        TYPE_STEP_DETECTOR -> Kind.STEP_DETECTOR
        else -> Kind.UNMANAGED
    }

    fun isManaged(sensorType: Int): Boolean = kindOf(sensorType) != Kind.UNMANAGED

    /** Number of float values the event carries for [kind]; 0 for unmanaged. */
    fun valueLength(kind: Kind): Int = when (kind) {
        Kind.ACCELEROMETER, Kind.LINEAR_ACCELERATION, Kind.GYROSCOPE -> 3
        Kind.ROTATION_VECTOR -> 4
        Kind.STEP_COUNTER, Kind.STEP_DETECTOR -> 1
        Kind.UNMANAGED -> 0
    }

    /**
     * The replacement values for one event of [kind] at [nowMillis] for a body at
     * [cadenceSpm], or null when the event must be left untouched.
     *
     * ACCELEROMETER carries gravity on the vertical axis (a device at rest reads ~9.8 on Z),
     * LINEAR_ACCELERATION does not (gravity removed). GYROSCOPE and ROTATION_VECTOR use the
     * generator's gyro/quaternion streams. Steps are counted by the native layer (a cumulative
     * value cannot be derived from a cadence alone), so they return null here.
     */
    fun rewrite(
        kind: Kind,
        live: SensorWaveGenerator.Live,
        nowMillis: Long,
        cadenceSpm: Double,
    ): FloatArray? = when (kind) {
        Kind.ACCELEROMETER -> {
            val (ax, ay, az) = live.at(nowMillis, cadenceSpm)
            floatArrayOf(ax.toFloat(), ay.toFloat(), (az + GRAVITY).toFloat())
        }
        Kind.LINEAR_ACCELERATION -> {
            val (ax, ay, az) = live.at(nowMillis, cadenceSpm)
            floatArrayOf(ax.toFloat(), ay.toFloat(), az.toFloat())
        }
        Kind.GYROSCOPE -> {
            val (gx, gy, gz) = live.gyroAt(nowMillis, cadenceSpm)
            floatArrayOf(gx.toFloat(), gy.toFloat(), gz.toFloat())
        }
        Kind.ROTATION_VECTOR -> live.rotationAt(nowMillis, cadenceSpm)
        Kind.STEP_COUNTER, Kind.STEP_DETECTOR, Kind.UNMANAGED -> null
    }
}
