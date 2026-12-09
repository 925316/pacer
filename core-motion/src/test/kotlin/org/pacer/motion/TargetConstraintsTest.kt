package org.pacer.motion

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TargetConstraintsTest {

    private fun fix(
        speed: Double = 0.0,
        bearing: Float = 0f,
        altitude: Double = 0.0,
        accuracy: Float = 5f,
        distance: Double = 0.0,
        t: Double = 0.0,
    ): FixSample = FixSample(
        tSec = t,
        point = GeoPoint(0.0, 0.0),
        speedMps = speed,
        bearingDeg = bearing,
        distanceMeters = distance,
        phase = MotionPhase.IDLE,
        accuracyMeters = accuracy,
        altitudeMeters = altitude,
        satellites = 10,
        signalDropout = false,
        cumulativeSteps = 0L,
        cadenceSpm = 0.0,
    )

    @Test
    fun `guard clamps impossible speed and accuracy`() {
        val out = TargetConstraints.guard(fix(speed = 20.0, accuracy = 250f, altitude = 5.0), null)
        assertEquals(8.0, out.speedMps, 1e-9)
        assertEquals(100f, out.accuracyMeters, 1e-6f)
        assertEquals(5.0, out.altitudeMeters, 1e-9)
    }

    @Test
    fun `guard floors the static triple-zero mock tell`() {
        val out = TargetConstraints.guard(fix(speed = 0.0, bearing = 0f, altitude = 0.0), null)
        assertEquals(1.0, out.altitudeMeters, 1e-9)
    }

    @Test
    fun `guard leaves a real standing fix alone when a course is known`() {
        val out = TargetConstraints.guard(fix(speed = 0.0, bearing = 90f, altitude = 0.0), null)
        assertEquals(0.0, out.altitudeMeters, 1e-9)
    }

    @Test
    fun `guard leaves a moving fix at ground level alone`() {
        // speed > 0 means the triple-zero combination is not present.
        val out = TargetConstraints.guard(fix(speed = 3.0, bearing = 0f, altitude = 0.0), null)
        assertEquals(0.0, out.altitudeMeters, 1e-9)
    }

    @Test
    fun `step violation flags a too-large jump`() {
        assertTrue(TargetConstraints.stepViolation(fix(distance = 40.0), 0.0))
        assertFalse(TargetConstraints.stepViolation(fix(distance = 10.0), 0.0))
        assertFalse(TargetConstraints.stepViolation(fix(distance = 10.0), null))
    }

    @Test
    fun `apply clamps every sample in the stream`() {
        val samples = listOf(
            fix(speed = 12.0, accuracy = 200f, distance = 0.0),
            fix(speed = 2.0, accuracy = 5f, distance = 2.0),
            fix(speed = 99.0, accuracy = 1f, distance = 4.0),
        )
        val out = TargetConstraints.apply(samples)
        assertTrue(out.all { it.speedMps <= 8.0 + 1e-9 })
        assertTrue(out.all { it.accuracyMeters <= 100f + 1e-6f })
    }

    @Test
    fun `route simulator applies a target profile when asked`() {
        val route = RoutePath(listOf(GeoPoint(0.0, 0.0), GeoPoint(0.0, 0.004)))
        val sim = RouteSimulator(route, MotionConfig.run())
        val raw = sim.simulate(dtSec = 1.0, seed = 1L)
        assertTrue("raw should exceed the tight cap somewhere", raw.any { it.speedMps > 0.5 })
        val guarded = sim.simulate(dtSec = 1.0, seed = 1L, targetProfile = TargetProfile(maxSpeedMps = 0.5))
        assertTrue("guarded speed=${guarded.maxOf { it.speedMps }}", guarded.all { it.speedMps <= 0.5 + 1e-9 })
    }
}
