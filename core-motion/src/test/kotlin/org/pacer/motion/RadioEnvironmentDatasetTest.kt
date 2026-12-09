package org.pacer.motion

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RadioEnvironmentDatasetTest {

    private val recs = listOf(
        ApRecord("aa:bb:cc:dd:ee:01", "Home", -55, 43.8240, 87.6140),
        ApRecord("aa:bb:cc:dd:ee:02", "Cafe, Corner", -70, 43.8245, 87.6145),
    )

    @Test
    fun `json round trips records`() {
        val env = RadioEnvironment(recs)
        val back = RadioEnvironment.fromJson(env.toJson())
        assertEquals(2, back?.records?.size)
        assertEquals(recs, back?.records)
    }

    @Test
    fun `json escapes quotes and backslashes`() {
        val weird = ApRecord("aa:bb:cc:dd:ee:03", "he said \"hi\"\\path", -60, 1.0, 2.0)
        val back = RadioEnvironment.fromJson(RadioEnvironment(listOf(weird)).toJson())
        assertEquals(weird, back?.records?.get(0))
    }

    @Test
    fun `wigle csv round trips records`() {
        val env = RadioEnvironment(recs)
        val back = RadioEnvironment.fromWigleCsv(env.toWigleCsv())
        assertEquals(2, back.records.size)
        // CSV export sanitises commas in text fields to spaces; keep the SSID plain for equality.
        assertEquals("aa:bb:cc:dd:ee:01", back.records[0].bssid)
        assertEquals(-55, back.records[0].level)
        assertEquals(43.8240, back.records[0].lat, 1e-9)
        assertEquals(87.6140, back.records[0].lon, 1e-9)
    }

    @Test
    fun `mergedWith dedups same bssid and position keeping stronger level`() {
        val a = RadioEnvironment(listOf(ApRecord("aa:bb:cc:dd:ee:01", "Home", -70, 43.8240, 87.6140)))
        val b = RadioEnvironment(listOf(ApRecord("aa:bb:cc:dd:ee:01", "Home", -50, 43.8240, 87.6140)))
        val merged = a.mergedWith(b)
        assertEquals(1, merged.records.size)
        assertEquals(-50, merged.records[0].level) // stronger signal wins
    }

    @Test
    fun `mergedWith keeps distinct observations`() {
        val a = RadioEnvironment(listOf(recs[0]))
        val b = RadioEnvironment(listOf(recs[1]))
        val merged = a.mergedWith(b)
        assertEquals(2, merged.records.size)
    }

    @Test
    fun `mergedWith is order independent for the winning level`() {
        val a = RadioEnvironment(listOf(ApRecord("aa:bb:cc:dd:ee:01", "Home", -50, 43.8240, 87.6140)))
        val b = RadioEnvironment(listOf(ApRecord("aa:bb:cc:dd:ee:01", "Home", -70, 43.8240, 87.6140)))
        assertEquals(-50, a.mergedWith(b).records[0].level)
        assertEquals(-50, b.mergedWith(a).records[0].level)
    }

    @Test
    fun `fromJson tolerates missing aps and bad entries`() {
        assertEquals(0, RadioEnvironment.fromJson("{\"schemaVersion\":1}")?.records?.size)
        val env = RadioEnvironment.fromJson(
            "{\"aps\":[{\"bssid\":\"aa:bb:cc:dd:ee:09\",\"level\":-60,\"lat\":1.0,\"lon\":2.0}," +
                "{\"ssid\":\"no-bssid\"},\"junk\"]}",
        )
        assertEquals(1, env?.records?.size)
        assertEquals("", env?.records?.get(0)?.ssid)
    }

    @Test
    fun `fromJson rejects non object root`() {
        assertNull(RadioEnvironment.fromJson("[1,2,3]"))
        assertNull(RadioEnvironment.fromJson("not json"))
    }

    @Test
    fun `scan works on records parsed from json`() {
        val back = RadioEnvironment.fromJson(RadioEnvironment(recs).toJson())!!
        val hits = back.scan(43.8240, 87.6140, radiusMeters = 50.0)
        assertTrue(hits.isNotEmpty())
        assertEquals("aa:bb:cc:dd:ee:01", hits[0].bssid)
    }
}
