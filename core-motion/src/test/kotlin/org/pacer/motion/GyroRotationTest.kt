package org.pacer.motion

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.sqrt
import kotlin.random.Random

class GyroRotationTest {

    @Test
    fun `gyro at phase zero is pure pitch rate`() {
        val (gx, gy, gz) = SensorWaveGenerator.gyroAxes(0.0, Random(1), jitter = 0.0)
        assertEquals(0.0, gx, 1e-9) // sin(0)
        assertEquals(SensorWaveGenerator.GYRO_TILT_AMPLITUDE, gy, 1e-9) // cos(0)
        assertEquals(0.0, gz, 1e-9) // yaw sin(0)
    }

    @Test
    fun `gyro is pure zero at zero intensity with jitter off`() {
        val (gx, gy, gz) = SensorWaveGenerator.gyroAxes(1.234, Random(2), jitter = 0.0, intensity = 0.0)
        assertEquals(0.0, gx, 1e-12)
        assertEquals(0.0, gy, 1e-12)
        assertEquals(0.0, gz, 1e-12)
    }

    @Test
    fun `gyro axes stay within their amplitudes`() {
        val rng = Random(3)
        var phase = 0.0
        repeat(200) {
            val (gx, gy, gz) = SensorWaveGenerator.gyroAxes(phase, rng, jitter = 0.0)
            assertTrue(kotlin.math.abs(gx) <= SensorWaveGenerator.GYRO_TILT_AMPLITUDE + 1e-9)
            assertTrue(kotlin.math.abs(gy) <= SensorWaveGenerator.GYRO_TILT_AMPLITUDE + 1e-9)
            assertTrue(kotlin.math.abs(gz) <= SensorWaveGenerator.GYRO_YAW_AMPLITUDE + 1e-9)
            phase += 0.1
        }
    }

    @Test
    fun `rotation vector is a unit quaternion`() {
        for (phase in listOf(0.0, 0.7, PI / 2, 2.0)) {
            val q = SensorWaveGenerator.rotationVector(phase)
            val norm = sqrt((q[0] * q[0] + q[1] * q[1] + q[2] * q[2] + q[3] * q[3]).toDouble())
            assertEquals("norm at $phase", 1.0, norm, 1e-5)
            assertTrue("w>0 at $phase", q[3] > 0f)
        }
    }

    @Test
    fun `rotation vector heading changes across the step cycle`() {
        val a = SensorWaveGenerator.rotationVector(0.0)
        val b = SensorWaveGenerator.rotationVector(PI / 2)
        // At phase 0 yaw is 0 (component z == 0); a quarter cycle in, yaw is non-zero.
        assertTrue(kotlin.math.abs(a[2]) < 1e-6f)
        assertTrue(kotlin.math.abs(b[2]) > 0.05f)
    }

    @Test
    fun `live gyro and rotation are populated and bounded`() {
        val live = SensorWaveGenerator.Live(seed = 5L)
        val g = live.gyroAt(1_000L, cadenceSpm = 120.0)
        assertTrue(g.third.isFinite())
        val q = live.rotationAt(1_000L, cadenceSpm = 120.0)
        assertEquals(4, q.size)
        val norm = sqrt((q[0] * q[0] + q[1] * q[1] + q[2] * q[2] + q[3] * q[3]).toDouble())
        assertEquals(1.0, norm, 1e-4)
    }
}
