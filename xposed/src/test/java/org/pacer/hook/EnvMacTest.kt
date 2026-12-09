package org.pacer.hook

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.pacer.hook.hooks.env.EnvGeo
import org.pacer.motion.GeoMath

/**
 * The address format is a one-bit test, so it is worth pinning: a scan list in
 * which every BSSID carries the locally administered bit is a fabricator's
 * signature, and the three addresses detection code blacklists must not appear
 * either.
 */
class EnvMacTest {

    @Test
    fun `the metres-per-degree factor matches the core one`() {
        // Two conversions of the same metres happen in different modules now: the radio
        // environment here and the route jitter in core-motion. A `const val` cannot
        // reference across that boundary, so the equality is pinned instead of shared.
        assertEquals(GeoMath.METERS_PER_DEGREE_LAT, EnvGeo.METERS_PER_DEGREE_LAT, 0.0)
    }

    @Test
    fun `access point addresses look vendor assigned and unicast`() {
        for (seed in 0L until 200L) {
            val mac = EnvGeo.apMacForSeed(seed * 7919L)
            val first = mac.substring(0, 2).toInt(16)
            assertTrue("local bit set in $mac", (first and 0x02) == 0)
            assertTrue("multicast bit set in $mac", (first and 0x01) == 0)
            assertFalse("zero address $mac", mac == "00:00:00:00:00:00")
            assertFalse("broadcast address $mac", mac == "ff:ff:ff:ff:ff:ff")
            assertFalse("placeholder address $mac", mac == "02:00:00:00:00:00")
        }
    }

    @Test
    fun `personal area addresses stay locally administered and unicast`() {
        for (seed in 0L until 50L) {
            val first = EnvGeo.macForSeed(seed).substring(0, 2).toInt(16)
            assertTrue("local bit clear in ${EnvGeo.macForSeed(seed)}", (first and 0x02) != 0)
            assertTrue("multicast bit set in ${EnvGeo.macForSeed(seed)}", (first and 0x01) == 0)
        }
    }

    @Test
    fun `the same seed produces the same access point address`() {
        assertEquals(EnvGeo.apMacForSeed(42L), EnvGeo.apMacForSeed(42L))
    }

    @Test
    fun `generated access point addresses are valid and off the blacklist`() {
        for (seed in 0L until 500L) {
            val mac = EnvGeo.apMacForSeed(seed * 2654435761L)
            assertTrue("invalid bssid $mac (seed=$seed)", EnvGeo.isValidBssid(mac))
        }
    }

    @Test
    fun `blacklisted and malformed bssids are rejected`() {
        assertFalse(EnvGeo.isValidBssid("00:00:00:00:00:00"))
        assertFalse(EnvGeo.isValidBssid("ff:ff:ff:ff:ff:ff"))
        assertFalse(EnvGeo.isValidBssid("02:00:00:00:00:00"))
        assertFalse(EnvGeo.isValidBssid("08:00:27:11:22:33")) // VirtualBox
        assertFalse(EnvGeo.isValidBssid("00:50:56:aa:bb:cc")) // VMware
        assertFalse(EnvGeo.isValidBssid("02:42:ac:11:22:33")) // Docker
        assertFalse(EnvGeo.isValidBssid("not-a-mac"))
        assertFalse(EnvGeo.isValidBssid("00:1a:11:aa:bb")) // too short
        assertTrue(EnvGeo.isValidBssid("00:1a:11:aa:bb:cc"))
    }

    @Test
    fun `visible ssid is never a placeholder`() {
        assertTrue(EnvGeo.isPlaceholderSsid("<unknown ssid>"))
        assertFalse(EnvGeo.isPlaceholderSsid("MyWiFi"))
        assertEquals("MyWiFi", EnvGeo.visibleSsid("MyWiFi", "00:1a:11:aa:bb:cc"))
        val fromEmpty = EnvGeo.visibleSsid("", "00:1a:11:aa:bb:cc")
        assertTrue("empty ssid produced '$fromEmpty'", fromEmpty.isNotEmpty())
        assertFalse(EnvGeo.isPlaceholderSsid(fromEmpty))
        val fromPlaceholder = EnvGeo.visibleSsid("<unknown ssid>", "00:1a:11:aa:bb:cc")
        assertFalse(EnvGeo.isPlaceholderSsid(fromPlaceholder))
    }
}
