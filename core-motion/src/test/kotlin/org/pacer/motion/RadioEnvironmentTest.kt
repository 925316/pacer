package org.pacer.motion

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class RadioEnvironmentTest {

    @Test
    fun `idw pulls the level toward the nearest observation`() {
        val env = RadioEnvironment(
            listOf(
                ApRecord("aa:bb:cc:dd:ee:01", "Home", -60, 0.0, 0.0),
                ApRecord("aa:bb:cc:dd:ee:01", "Home", -80, 0.0, 0.001),
            ),
        )
        val atFirst = env.scan(0.0, 0.0)
        assertEquals(1, atFirst.size)
        assertEquals("aa:bb:cc:dd:ee:01", atFirst[0].bssid)
        assertTrue("atFirst=${atFirst[0].level}", atFirst[0].level <= -59 && atFirst[0].level >= -61)
    }

    @Test
    fun `idw at the midpoint averages two observations`() {
        val env = RadioEnvironment(
            listOf(
                ApRecord("aa:bb:cc:dd:ee:02", "Cafe", -60, 0.0, 0.0),
                ApRecord("aa:bb:cc:dd:ee:02", "Cafe", -80, 0.0, 0.001),
            ),
        )
        // Midpoint (0, 0.0005) is equidistant from both, so IDW averages them.
        val mid = env.scan(0.0, 0.0005)
        assertEquals(1, mid.size)
        assertTrue("mid=${mid[0].level}", mid[0].level <= -69 && mid[0].level >= -71)
    }

    @Test
    fun `observation outside the radius is not reported`() {
        val env = RadioEnvironment(
            listOf(ApRecord("aa:bb:cc:dd:ee:03", "Far", -55, 0.0, 0.0)),
        )
        assertTrue(env.scan(0.0, 0.01).isEmpty()) // ~1.1 km away
    }

    @Test
    fun `multiple bssids are sorted strongest first`() {
        val env = RadioEnvironment(
            listOf(
                ApRecord("aa:00", "weak", -85, 0.0, 0.0),
                ApRecord("bb:00", "strong", -45, 0.0, 0.0),
            ),
        )
        val out = env.scan(0.0, 0.0)
        assertEquals(listOf("bb:00", "aa:00"), out.map { it.bssid })
    }

    @Test
    fun `wigle csv import remembers the access points`() {
        val csv = """
            WigleWifi-1.4,appRelease=1
            MAC,SSID,AuthMode,FirstSeen,Channel,RSSI,CurrentLatitude,CurrentLongitude,AltitudeMeters,AccuracyMeters,Type
            aa:bb:cc:11:22:33,Office,WPA2,2024-01-01 00:00:00,6,-58,39.9000,116.4000,20,5,WIFI
            aa:bb:cc:44:55:66,Shop,WPA2,2024-01-01 00:00:00,11,-72,39.9001,116.4001,20,5,WIFI
        """.trimIndent()
        val env = RadioEnvironment.fromWigleCsv(csv)
        assertEquals(2, env.records.size)
        val out = env.scan(39.9000, 116.4000)
        assertEquals(2, out.size)
        assertEquals("aa:bb:cc:11:22:33", out[0].bssid) // strongest first
        assertEquals("Office", out[0].ssid)
    }

    @Test
    fun `empty or unparseable csv yields an empty environment`() {
        assertTrue(RadioEnvironment.fromWigleCsv("not a wigle file").isEmpty())
        assertTrue(RadioEnvironment().isEmpty())
    }
}
