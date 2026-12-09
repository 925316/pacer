package org.pacer.motion

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class RemoteConfigTest {

    @Test
    fun `defaults are sane`() {
        val d = RemoteConfig.defaults()
        assertEquals(RemoteConfig(), d)
        assertEquals(true, d.enabled)
        assertEquals(true, d.mockWifi)
        assertEquals(50, d.sensorRateHz)
        assertEquals(1.5, d.accuracyFloorMeters, 1e-9)
        assertEquals(3.5, d.accuracyCeilingMeters, 1e-9)
        assertNull(d.freeDailyQuota)
        assertEquals(StartupReadiness.DEFAULT_GRACE_MS, d.gnssFirstFrameDelayMillis)
    }

    @Test
    fun `empty object yields defaults`() {
        assertEquals(RemoteConfig.defaults(), RemoteConfig.fromJson("{}"))
    }

    @Test
    fun `partial object overrides only the given keys`() {
        val c = RemoteConfig.fromJson("""{"enabled":false,"sensorRateHz":10}""")!!
        assertEquals(false, c.enabled)
        assertEquals(10, c.sensorRateHz)
        // untouched keys keep defaults
        assertEquals(true, c.mockCell)
        assertEquals(3.5, c.accuracyCeilingMeters, 1e-9)
    }

    @Test
    fun `sensor rate is clamped`() {
        assertEquals(1, RemoteConfig.fromJson("""{"sensorRateHz":0}""")!!.sensorRateHz)
        assertEquals(1, RemoteConfig.fromJson("""{"sensorRateHz":-40}""")!!.sensorRateHz)
        assertEquals(200, RemoteConfig.fromJson("""{"sensorRateHz":9999}""")!!.sensorRateHz)
    }

    @Test
    fun `noise and frame delay are clamped`() {
        assertEquals(0.0, RemoteConfig.fromJson("""{"sensorNoise":-1.0}""")!!.sensorNoise, 1e-9)
        assertEquals(5.0, RemoteConfig.fromJson("""{"sensorNoise":99}""")!!.sensorNoise, 1e-9)
        assertEquals(0L, RemoteConfig.fromJson("""{"gnssFirstFrameDelayMillis":-5}""")!!.gnssFirstFrameDelayMillis)
        assertEquals(10_000L, RemoteConfig.fromJson("""{"gnssFirstFrameDelayMillis":999999}""")!!.gnssFirstFrameDelayMillis)
    }

    @Test
    fun `ceiling is raised to the floor when inverted`() {
        val c = RemoteConfig.fromJson("""{"accuracyFloorMeters":8.0,"accuracyCeilingMeters":2.0}""")!!
        assertEquals(8.0, c.accuracyFloorMeters, 1e-9)
        assertEquals(8.0, c.accuracyCeilingMeters, 1e-9)
    }

    @Test
    fun `wrong type for a key keeps its default`() {
        val c = RemoteConfig.fromJson("""{"enabled":"yes","sensorRateHz":true}""")!!
        assertEquals(true, c.enabled) // "yes" is not a Bool literal -> default
        assertEquals(50, c.sensorRateHz) // true is not a number -> default
    }

    @Test
    fun `invalid json returns null and fromJsonOr falls back`() {
        assertNull(RemoteConfig.fromJson("{not json"))
        val fb = RemoteConfig.defaults().copy(enabled = false)
        assertEquals(fb, RemoteConfig.fromJsonOr("{oops", fallback = fb))
    }

    @Test
    fun `non-object root returns null`() {
        assertNull(RemoteConfig.fromJson("[1,2,3]"))
        assertNull(RemoteConfig.fromJson("\"hello\""))
        assertNull(RemoteConfig.fromJson("42"))
    }

    @Test
    fun `quota is optional and non-negative`() {
        assertNull(RemoteConfig.fromJson("{}")!!.freeDailyQuota)
        assertEquals(0, RemoteConfig.fromJson("""{"freeDailyQuota":0}""")!!.freeDailyQuota)
        assertEquals(0, RemoteConfig.fromJson("""{"freeDailyQuota":-10}""")!!.freeDailyQuota)
        assertEquals(100, RemoteConfig.fromJson("""{"freeDailyQuota":100}""")!!.freeDailyQuota)
    }

    @Test
    fun `schema version and tri-state booleans parse`() {
        val c = RemoteConfig.fromJson(
            """{"schemaVersion":2,"mockWifi":false,"mockCell":false,"mockBluetooth":true}""",
        )!!
        assertEquals(2, c.schemaVersion)
        assertEquals(false, c.mockWifi)
        assertEquals(false, c.mockCell)
        assertEquals(true, c.mockBluetooth)
    }
}
