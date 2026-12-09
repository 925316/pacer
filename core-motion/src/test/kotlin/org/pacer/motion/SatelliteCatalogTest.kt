package org.pacer.motion

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SatelliteCatalogTest {

    @Test
    fun `same seed and count give the same sky`() {
        val a = SatelliteCatalog.build(42L, 20, 0.0)
        val b = SatelliteCatalog.build(42L, 20, 0.0)
        assertEquals(a.sats, b.sats)
    }

    @Test
    fun `count is clamped to the ceiling and floor`() {
        assertEquals(32, SatelliteCatalog.build(1L, 100).inView)
        assertEquals(0, SatelliteCatalog.build(1L, 0).inView)
        assertEquals(7, SatelliteCatalog.build(1L, 7).inView)
    }

    @Test
    fun `counts and per-satellite bands are always self-consistent`() {
        for (seed in listOf(1L, 2L, 99L, 123456L, -7L)) {
            for (n in 1..32) {
                val sky = SatelliteCatalog.build(seed, n, tSec = 3.0)
                assertEquals("seed=$seed n=$n", n, sky.inView)
                assertTrue("used=${sky.usedInFix} inView=${sky.inView}", sky.usedInFix in 0..sky.inView)
                val status = sky.toStatus()
                assertTrue(status.usedInFix <= status.inView)
                for (s in sky.sats) {
                    assertTrue("elev ${s.elevationDeg}", s.elevationDeg in 16f..88f)
                    assertTrue("az ${s.azimuthDeg}", s.azimuthDeg in 0f..360f)
                    assertTrue("cnr ${s.cnrDbHz}", s.cnrDbHz in 30f..43.5f)
                }
            }
        }
    }

    @Test
    fun `svid stays within its constellation slot range`() {
        val sky = SatelliteCatalog.build(7L, 32, 0.0)
        for (s in sky.sats) {
            val slot = s.svid - s.constellation.svidOffset
            assertTrue("svid=${s.svid} const=${s.constellation}", slot in 1..32)
        }
        // A full sky mixes more than one constellation.
        assertTrue(sky.byConstellation().size >= 2)
        assertTrue(sky.byConstellation().containsKey(Constellation.BEIDOU))
    }

    @Test
    fun `nmea projection preserves every satellite`() {
        val sky = SatelliteCatalog.build(5L, 20, 0.0)
        val projected = sky.forNmea()
        assertEquals(sky.sats.size, projected.values.sumOf { it.size })
        // The flat GSV stream for each constellation is checksum-valid.
        for ((constellation, sats) in projected) {
            for (line in NmeaFormatter.gsvSentences(constellation.talker, sats)) {
                assertTrue(NmeaFormatter.checksumValid(line))
            }
        }
    }

    @Test
    fun `azimuth drifts with the clock but stays deterministic`() {
        val t0 = SatelliteCatalog.build(11L, 12, tSec = 0.0)
        val t1 = SatelliteCatalog.build(11L, 12, tSec = 30.0)
        val again = SatelliteCatalog.build(11L, 12, tSec = 30.0)
        assertEquals(t1.sats, again.sats)
        assertTrue("azimuth should drift between t=0 and t=30", t0.sats != t1.sats)
        for (s in t1.sats) assertTrue(s.azimuthDeg in 0f..360f)
    }

    @Test
    fun `usedInFixTarget forces an exact used count`() {
        for (seed in listOf(3L, 77L)) {
            val sky = SatelliteCatalog.build(seed, 20, tSec = 5.0, usedInFixTarget = 9)
            assertEquals(20, sky.inView)
            assertEquals(9, sky.usedInFix)
            // The highest-elevation satellites are the ones a receiver uses; every used
            // satellite must be at least as high as every unused one.
            val usedElev = sky.sats.filter { it.usedInFix }.map { it.elevationDeg }
            val unusedElev = sky.sats.filter { !it.usedInFix }.map { it.elevationDeg }
            if (usedElev.isNotEmpty() && unusedElev.isNotEmpty()) {
                assertTrue("used=${usedElev.min()} unused=${unusedElev.max()}", usedElev.min() >= unusedElev.max())
            }
        }
    }

    @Test
    fun `usedInFixTarget clamps to the sky size and to zero`() {
        assertEquals(20, SatelliteCatalog.build(1L, 20, usedInFixTarget = 100).usedInFix)
        assertEquals(0, SatelliteCatalog.build(1L, 20, usedInFixTarget = 0).usedInFix)
        assertEquals(0, SatelliteCatalog.build(1L, 20, usedInFixTarget = -5).usedInFix)
    }
}
