package org.pacer.motion

import org.junit.Assert.assertEquals
import org.junit.Test

class RemoteConfigApplyTest {

    private fun base() = RemoteConfig.Controls(
        sensorRateHz = 25,
        sensorNoise = 0.0,
        gnssFirstFrameDelayMillis = 500L,
        mockWifi = true,
        mockCell = true,
        mockBluetooth = true,
        accuracyMeters = 5f,
    )

    @Test
    fun `disabled config leaves base untouched`() {
        val cfg = RemoteConfig(enabled = false, sensorRateHz = 120, mockWifi = false)
        assertEquals(base(), cfg.applyTo(base()))
    }

    @Test
    fun `sensor and frame-delay settings are applied`() {
        val cfg = RemoteConfig(sensorRateHz = 120, sensorNoise = 0.4, gnssFirstFrameDelayMillis = 250L)
        val out = cfg.applyTo(base())
        assertEquals(120, out.sensorRateHz)
        assertEquals(0.4, out.sensorNoise, 1e-9)
        assertEquals(250L, out.gnssFirstFrameDelayMillis)
    }

    @Test
    fun `sensor values are clamped through sanitized`() {
        val cfg = RemoteConfig(sensorRateHz = 9999, sensorNoise = 99.0, gnssFirstFrameDelayMillis = 999_999L)
        val out = cfg.applyTo(base())
        assertEquals(RemoteConfig.MAX_SENSOR_HZ, out.sensorRateHz)
        assertEquals(RemoteConfig.MAX_SENSOR_NOISE, out.sensorNoise, 1e-9)
        assertEquals(RemoteConfig.MAX_FRAME_DELAY_MS, out.gnssFirstFrameDelayMillis)
    }

    @Test
    fun `accuracy is clamped into the config band`() {
        val cfg = RemoteConfig(accuracyFloorMeters = 1.5, accuracyCeilingMeters = 3.5)
        assertEquals(3.5f, cfg.applyTo(base().copy(accuracyMeters = 20f)).accuracyMeters, 1e-4f)
        assertEquals(1.5f, cfg.applyTo(base().copy(accuracyMeters = 0.1f)).accuracyMeters, 1e-4f)
        // Inside the band it is preserved.
        assertEquals(2.5f, cfg.applyTo(base().copy(accuracyMeters = 2.5f)).accuracyMeters, 1e-4f)
    }

    @Test
    fun `config can only turn channels off never on`() {
        val cfg = RemoteConfig(mockWifi = false, mockCell = false, mockBluetooth = false)
        val off = cfg.applyTo(base())
        assertEquals(false, off.mockWifi)
        assertEquals(false, off.mockCell)
        assertEquals(false, off.mockBluetooth)

        // Base already off + config on stays off (user setting is the ceiling).
        val baseOff = base().copy(mockWifi = false)
        val cfgOn = RemoteConfig(mockWifi = true)
        assertEquals(false, cfgOn.applyTo(baseOff).mockWifi)
    }

    @Test
    fun `default controls are a sane baseline`() {
        val c = RemoteConfig.Controls()
        assertEquals(50, c.sensorRateHz)
        assertEquals(true, c.mockWifi)
    }
}
