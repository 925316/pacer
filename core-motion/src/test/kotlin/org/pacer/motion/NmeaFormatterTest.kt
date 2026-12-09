package org.pacer.motion

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Date
import java.util.TimeZone

class NmeaFormatterTest {

    private val fixedTime: Date = Date(1_700_000_000_000L)

    @Test
    fun `gga has valid checksum and talker id`() {
        val s = NmeaFormatter.gga(39.9042, 116.4074, satellites = 9, altitudeMeters = 10.0, time = fixedTime)
        assertTrue(s.startsWith("\$GPGGA,"))
        assertTrue(NmeaFormatter.checksumValid(s))
    }

    @Test
    fun `rmc has valid checksum`() {
        val s = NmeaFormatter.rmc(39.9042, 116.4074, speedKnots = 5.8, bearingDeg = 45.0, date = fixedTime)
        assertTrue(s.startsWith("\$GPRMC,"))
        assertTrue(NmeaFormatter.checksumValid(s))
    }

    @Test
    fun `corrupted sentence fails checksum`() {
        val s = NmeaFormatter.gga(39.9042, 116.4074, 9, 10.0, fixedTime)
        val broken = s.replaceFirst("GPGGA", "GPGGB")
        assertFalse(NmeaFormatter.checksumValid(broken))
    }

    @Test
    fun `latitude and longitude formatting uses ddmm`() {
        assertEquals("3954.2520", NmeaFormatter.formatLat(39.9042))
        assertEquals("11624.4440", NmeaFormatter.formatLon(116.4074))
    }

    @Test
    fun `hemispheres switch on sign`() {
        assertEquals("S", NmeaFormatter.latHemisphere(-1.0))
        assertEquals("W", NmeaFormatter.lonHemisphere(-1.0))
    }

    @Test
    fun `south west hemisphere sentence is valid`() {
        val s = NmeaFormatter.gga(-33.8688, -151.2093, 7, 5.0, fixedTime)
        assertTrue(NmeaFormatter.checksumValid(s))
        assertTrue(s.contains(",S,"))
        assertTrue(s.contains(",W,"))
    }

    @Test
    fun `time and date formatting are UTC even on a local clock`() {
        val old = TimeZone.getDefault()
        // A zone far from UTC: formatting with the device default would shift both
        // fields, and setting the default to UTC would hide that.
        TimeZone.setDefault(TimeZone.getTimeZone("Asia/Shanghai"))
        try {
            val d = Date(0L)
            assertEquals("000000.000", NmeaFormatter.timeOf(d))
            assertEquals("010170", NmeaFormatter.dateOf(d))
        } finally {
            TimeZone.setDefault(old)
        }
    }

    @Test
    fun `minute overflow carries into the degree`() {
        // A coordinate a hair under a whole degree must not render as "...60.0000": that is a
        // 60-minute field, which no receiver emits and most parsers reject.
        assertEquals("4000.0000", NmeaFormatter.formatLat(39.9999999))
        assertEquals("18000.0000", NmeaFormatter.formatLat(179.9999999))
        assertEquals("1100.0000", NmeaFormatter.formatLat(10.9999999))
        assertFalse(NmeaFormatter.gga(39.9999999, 116.4074, 9, 10.0, fixedTime).contains("60.0000,"))
        // The ordinary case is unchanged.
        assertEquals("3954.2520", NmeaFormatter.formatLat(39.9042))
        assertEquals("11624.4440", NmeaFormatter.formatLon(116.4074))
    }

    @Test
    fun `gsa is well formed with blank unused slots`() {
        val s = NmeaFormatter.gsa("GP", 3, listOf(1, 2, 3, 4), 1.2, 0.8, 0.9)
        assertTrue(s.startsWith("\$GPGSA,A,3,01,02,03,04,"))
        assertTrue(NmeaFormatter.checksumValid(s))
        val fields = s.substringAfter('$').substringBefore('*').split(",")
        // GPGSA,A,3 + 12 id slots + pdop,hdop,vdop = 18
        assertEquals(18, fields.size)
        assertEquals("01", fields[3])
        assertEquals("04", fields[6])
        assertEquals("", fields[7]) // first empty id slot
        assertEquals("1.2", fields[15])
        assertEquals("0.9", fields[17])
    }

    @Test
    fun `gsv splits into four per sentence and stays valid`() {
        val sats = (1..6).map { NmeaFormatter.NmeaSat(it, 20 + it, it * 30, 30 + it) }
        val lines = NmeaFormatter.gsvSentences("GP", sats)
        assertEquals(2, lines.size)
        assertTrue(lines[0].startsWith("\$GPGSV,2,1,6,"))
        assertTrue(lines[1].startsWith("\$GPGSV,2,2,6,"))
        lines.forEach { assertTrue(NmeaFormatter.checksumValid(it)) }
        assertTrue(NmeaFormatter.gsvSentences("GP", emptyList()).isEmpty())
    }

    @Test
    fun `vtg and gll have valid checksums`() {
        val vtg = NmeaFormatter.vtg("GP", 45.0, 5.8, 10.7)
        assertTrue(vtg.startsWith("\$GPVTG,"))
        assertTrue(NmeaFormatter.checksumValid(vtg))
        val gll = NmeaFormatter.gll("GP", 39.9042, 116.4074, fixedTime)
        assertTrue(gll.startsWith("\$GPGLL,"))
        assertTrue(NmeaFormatter.checksumValid(gll))
    }
}
