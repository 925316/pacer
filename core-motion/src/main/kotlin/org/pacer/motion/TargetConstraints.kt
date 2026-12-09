package org.pacer.motion

/**
 * Per-target sanity limits, applied to a [FixSample] stream so that no single fix reports a
 * combination a server-side mock check would flag. Different target apps tolerate different
 * things; the defaults follow what a phone GPS should look like and what the common checks
 * reject.
 *
 * This is an engine-side guard, not a detector: it clamps a fix so the stream it produces
 * stays physically plausible to the app that receives it. [RouteSimulator] can apply it with
 * [TargetConstraints.apply] when a caller passes a profile.
 */
data class TargetProfile(
    /** Fastest a person (or the simulated subject) is expected to move, m/s. */
    val maxSpeedMps: Double = 8.0,
    /** Worst horizontal accuracy a fix may advertise, metres. */
    val maxAccuracyMeters: Float = 100f,
    /**
     * Altitude to report when a fix would otherwise carry speed 0, bearing 0 AND altitude 0
     * at the same instant - the "nothing moved and nothing is known" triple that some SDKs
     * treat as a spoofed report. Only that exact combination is floored.
     */
    val minAltitudeMetersWhenStatic: Double = 1.0,
    /** Largest expected distance between two consecutive fixes, metres (audit/report use). */
    val maxStepMeters: Double = 30.0,
) {
    companion object {
        val DEFAULT = TargetProfile()
    }
}

object TargetConstraints {

    /** Guards every sample against [profile], using the previous sample's distance for step. */
    fun apply(samples: List<FixSample>, profile: TargetProfile = TargetProfile.DEFAULT): List<FixSample> {
        if (samples.isEmpty()) return samples
        val out = ArrayList<FixSample>(samples.size)
        var previousDistance: Double? = null
        for (fix in samples) {
            out += guard(fix, previousDistance, profile)
            previousDistance = fix.distanceMeters
        }
        return out
    }

    /**
     * Clamps one fix's scalars so it cannot describe an impossible or mock-tripping state.
     *
     * Only the fix's own numeric fields are touched; the point, distance and geometry are
     * left alone, because clamping distance alone would desynchronise it from the reported
     * point. A too-large step is surfaced by [stepViolation] for a caller that wants to
     * report it rather than silently rewrite the trajectory.
     */
    fun guard(
        fix: FixSample,
        previousDistanceMeters: Double?,
        profile: TargetProfile = TargetProfile.DEFAULT,
    ): FixSample {
        val speed = fix.speedMps.coerceIn(0.0, profile.maxSpeedMps)
        val accuracy = fix.accuracyMeters.coerceIn(0f, profile.maxAccuracyMeters)
        var altitude = fix.altitudeMeters
        if (speed == 0.0 && fix.bearingDeg == 0f && altitude == 0.0) {
            altitude = profile.minAltitudeMetersWhenStatic
        }
        @Suppress("UNUSED_PARAMETER")
        val ignored = previousDistanceMeters
        if (speed != fix.speedMps || accuracy != fix.accuracyMeters || altitude != fix.altitudeMeters) {
            return fix.copy(speedMps = speed, accuracyMeters = accuracy, altitudeMeters = altitude)
        }
        return fix
    }

    /** True when the distance between two consecutive fixes exceeds the profile's maximum. */
    fun stepViolation(
        fix: FixSample,
        previousDistanceMeters: Double?,
        profile: TargetProfile = TargetProfile.DEFAULT,
    ): Boolean {
        val prev = previousDistanceMeters ?: return false
        return kotlin.math.abs(fix.distanceMeters - prev) > profile.maxStepMeters
    }
}
