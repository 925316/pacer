package org.pacer.motion

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CellEnvironmentTest {

    private val records = listOf(
        CellRecord(460, 0, 100, 1001, -70, 43.8240, 87.6140),
        CellRecord(460, 0, 100, 1001, -60, 43.8300, 87.6200), // same tower, farther
        CellRecord(460, 0, 100, 1002, -90, 43.8241, 87.6141),
    )

    @Test
    fun `json round trips`() {
        val back = CellEnvironment.fromJson(CellEnvironment(records).toJson())
        assertEquals(records, back?.records)
    }

    @Test
    fun `csv round trips`() {
        val back = CellEnvironment.fromCsv(CellEnvironment(records).toCsv())
        assertEquals(records, back.records)
    }

    @Test
    fun `scan reports nearest observation per tower, strongest first`() {
        val hits = CellEnvironment(records).scan(43.8240, 87.6140, radiusMeters = 5000.0)
        assertEquals(2, hits.size) // two distinct towers
        assertEquals(1001, hits[0].cid)
        assertEquals(-70, hits[0].level) // nearest obs of that tower
        assertEquals(1002, hits[1].cid)
    }

    @Test
    fun `scan respects radius`() {
        val far = listOf(CellRecord(460, 0, 100, 2001, -80, 44.0, 88.0))
        assertTrue(CellEnvironment(far).scan(43.8240, 87.6140, radiusMeters = 500.0).isEmpty())
    }

    @Test
    fun `empty environment scans empty`() {
        assertTrue(CellEnvironment().isEmpty())
        assertTrue(CellEnvironment().scan(0.0, 0.0).isEmpty())
    }

    @Test
    fun `mergedWith dedups same tower and position keeping stronger level`() {
        val a = CellEnvironment(listOf(CellRecord(460, 0, 100, 1001, -70, 43.8240, 87.6140)))
        val b = CellEnvironment(listOf(CellRecord(460, 0, 100, 1001, -50, 43.8240, 87.6140)))
        val merged = a.mergedWith(b)
        assertEquals(1, merged.records.size)
        assertEquals(-50, merged.records[0].level)
    }

    @Test
    fun `mergedWith keeps distinct towers`() {
        val a = CellEnvironment(listOf(records[0]))
        val b = CellEnvironment(listOf(records[2]))
        assertEquals(2, a.mergedWith(b).records.size)
    }

    @Test
    fun `fromJson tolerates missing cells and bad entries`() {
        assertEquals(0, CellEnvironment.fromJson("{\"schemaVersion\":1}")?.records?.size)
        val env = CellEnvironment.fromJson("{\"cells\":[{\"mcc\":460,\"mnc\":0,\"lac\":1,\"cid\":2,\"lat\":1.0,\"lon\":2.0},{\"junk\":true}]}")
        assertEquals(1, env?.records?.size)
        assertEquals(-100, env?.records?.get(0)?.level) // default level when key missing
    }

    @Test
    fun `fromJson rejects non object and bad csv header is empty`() {
        assertNull(CellEnvironment.fromJson("[]"))
        assertNull(CellEnvironment.fromJson("nope"))
        assertTrue(CellEnvironment.fromCsv("foo,bar\n1,2").isEmpty())
    }
}
