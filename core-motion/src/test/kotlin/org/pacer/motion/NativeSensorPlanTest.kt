package org.pacer.motion

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class NativeSensorPlanTest {

    // jitter 0 for the accel stream so values are deterministic; gyro has its own internal
    // jitter default, so those asserts use a tolerance.
    private fun live() = SensorWaveGenerator.Live(seed = 1L, jitter = 0.0)

    @Test
    fun `sensor type mapping`() {
        assertEquals(NativeSensorPlan.Kind.ACCELEROMETER, NativeSensorPlan.kindOf(1))
        assertEquals(NativeSensorPlan.Kind.GYROSCOPE, NativeSensorPlan.kindOf(4))
        assertEquals(NativeSensorPlan.Kind.LINEAR_ACCELERATION, NativeSensorPlan.kindOf(10))
        assertEquals(NativeSensorPlan.Kind.ROTATION_VECTOR, NativeSensorPlan.kindOf(11))
        assertEquals(NativeSensorPlan.Kind.STEP_COUNTER, NativeSensorPlan.kindOf(19))
        assertEquals(NativeSensorPlan.Kind.STEP_DETECTOR, NativeSensorPlan.kindOf(18))
        assertEquals(NativeSensorPlan.Kind.UNMANAGED, NativeSensorPlan.kindOf(999))
    }

    @Test
    fun `managed and value lengths`() {
        assertTrue(NativeSensorPlan.isManaged(1))
        assertEquals(false, NativeSensorPlan.isManaged(999))
        assertEquals(3, NativeSensorPlan.valueLength(NativeSensorPlan.Kind.ACCELEROMETER))
        assertEquals(3, NativeSensorPlan.valueLength(NativeSensorPlan.Kind.GYROSCOPE))
        assertEquals(3, NativeSensorPlan.valueLength(NativeSensorPlan.Kind.LINEAR_ACCELERATION))
        assertEquals(4, NativeSensorPlan.valueLength(NativeSensorPlan.Kind.ROTATION_VECTOR))
        assertEquals(1, NativeSensorPlan.valueLength(NativeSensorPlan.Kind.STEP_COUNTER))
        assertEquals(0, NativeSensorPlan.valueLength(NativeSensorPlan.Kind.UNMANAGED))
    }

    @Test
    fun `accelerometer carries gravity on the vertical axis at rest`() {
        val v = NativeSensorPlan.rewrite(NativeSensorPlan.Kind.ACCELEROMETER, live(), 0L, 0.0)!!
        assertEquals(3, v.size)
        assertEquals(0.0, v[0].toDouble(), 1e-6)
        assertEquals(0.0, v[1].toDouble(), 1e-6)
        assertEquals(NativeSensorPlan.GRAVITY, v[2].toDouble(), 1e-6)
    }

    @Test
    fun `linear acceleration has gravity removed`() {
        val v = NativeSensorPlan.rewrite(NativeSensorPlan.Kind.LINEAR_ACCELERATION, live(), 0L, 0.0)!!
        assertEquals(3, v.size)
        assertEquals(0.0, v[2].toDouble(), 1e-6)
    }

    @Test
    fun `gyroscope returns three axes near zero at rest`() {
        val v = NativeSensorPlan.rewrite(NativeSensorPlan.Kind.GYROSCOPE, live(), 0L, 0.0)!!
        assertEquals(3, v.size)
        for (x in v) assertTrue("gyro within jitter band: $x", kotlin.math.abs(x) <= 0.05)
    }

    @Test
    fun `rotation vector is a unit quaternion`() {
        val v = NativeSensorPlan.rewrite(NativeSensorPlan.Kind.ROTATION_VECTOR, live(), 0L, 0.0)!!
        assertEquals(4, v.size)
        val norm = kotlin.math.sqrt(v[0] * v[0] + v[1] * v[1] + v[2] * v[2] + v[3] * v[3])
        assertEquals(1.0, norm.toDouble(), 1e-5)
    }

    @Test
    fun `rotation vector stays unit length while moving`() {
        val v = NativeSensorPlan.rewrite(NativeSensorPlan.Kind.ROTATION_VECTOR, live(), 1234L, 180.0)!!
        val norm = kotlin.math.sqrt(v[0] * v[0] + v[1] * v[1] + v[2] * v[2] + v[3] * v[3])
        assertEquals(1.0, norm.toDouble(), 1e-5)
    }

    @Test
    fun `moving accelerometer oscillates around gravity`() {
        val v = NativeSensorPlan.rewrite(NativeSensorPlan.Kind.ACCELEROMETER, live(), 800L, 180.0)!!
        // Vertical deviates from pure gravity because the gait bounce is now non-zero.
        assertTrue("az=${v[2]}", kotlin.math.abs(v[2] - NativeSensorPlan.GRAVITY) > 0.0)
    }

    @Test
    fun `steps and unmanaged types return null`() {
        assertNull(NativeSensorPlan.rewrite(NativeSensorPlan.Kind.STEP_COUNTER, live(), 0L, 120.0))
        assertNull(NativeSensorPlan.rewrite(NativeSensorPlan.Kind.STEP_DETECTOR, live(), 0L, 120.0))
        assertNull(NativeSensorPlan.rewrite(NativeSensorPlan.Kind.UNMANAGED, live(), 0L, 120.0))
    }
}
