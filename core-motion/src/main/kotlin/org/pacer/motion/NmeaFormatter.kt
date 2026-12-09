package org.pacer.motion

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * NMEA-0183 sentence construction (GGA / RMC) for the simulated fix stream.
 * Pure and unit-testable; the Android hook just supplies coordinates and
 * forwards the strings to registered listeners.
 */
object NmeaFormatter {

    /** Builds a $GPGGA sentence. */
    fun gga(lat: Double, lon: Double, satellites: Int, altitudeMeters: Double, time: Date = Date()): String {
        val body = "GPGGA,${timeOf(time)},${formatLat(lat)},${latHemisphere(lat)}," +
            "${formatLon(lon)},${lonHemisphere(lon)},1,$satellites,0.9," +
            "${"%.1f".format(Locale.US, altitudeMeters)},M,0.0,M,,"
        return wrap(body)
    }

    /** Builds a $GPRMC sentence. */
    fun rmc(lat: Double, lon: Double, speedKnots: Double, bearingDeg: Double, date: Date = Date()): String {
        val body = "GPRMC,${timeOf(date)},A,${formatLat(lat)},${latHemisphere(lat)}," +
            "${formatLon(lon)},${lonHemisphere(lon)}," +
            "${"%.1f".format(Locale.US, speedKnots)},${"%.1f".format(Locale.US, bearingDeg)}," +
            "${dateOf(date)},,,A"
        return wrap(body)
    }

    /** Appends the NMEA XOR checksum. */
    fun wrap(body: String): String {
        var checksum = 0
        for (c in body) checksum = checksum xor c.code
        return "\$$body*${"%02X".format(checksum)}"
    }

    /** Validates a sentence's checksum; used by tests and debug tools. */
    fun checksumValid(sentence: String): Boolean {
        val star = sentence.lastIndexOf('*')
        if (star < 0 || !sentence.startsWith("$")) return false
        val body = sentence.substring(1, star)
        val expected = wrap(body).substringAfter('*')
        return expected.equals(sentence.substring(star + 1).trim(), ignoreCase = true)
    }

    // ── Extended sentence set ────────────────────────────────────────────────────────
    //
    // GGA/RMC alone describe a fix but not the sky that produced it. An SD-era SDK that
    // reads $xxGSV for "how many satellites" and $xxGSA for "3D or not" would otherwise see
    // zero satellites while GGA said nine - the contradiction the whole single-source design
    // exists to avoid. These build the rest from one satellite list so the numbers agree.

    /** One satellite as it appears in a GSV sentence. */
    data class NmeaSat(
        /** Legacy PRN: GPS 1..32, GLONASS 65..96, BeiDou 201..237, Galileo 301..336. */
        val svid: Int,
        val elevationDeg: Int,
        val azimuthDeg: Int,
        /** C/N0 in dB-Hz; 0 or less renders as a blank field (not tracked). */
        val cnrDb: Int,
    )

    /**
     * $--GSA,A,fixType,sv1..sv12,pdop,hdop,vdop
     *
     * [fixType]: 1 no fix, 2 2D, 3 3D. Empty slots are blank just like a real receiver's.
     */
    fun gsa(
        talker: String,
        fixType: Int,
        svIds: List<Int>,
        pdop: Double,
        hdop: Double,
        vdop: Double,
    ): String {
        val ids = ArrayList<String>(12)
        for (i in 0 until 12) {
            ids.add(if (i < svIds.size) "%02d".format(Locale.US, svIds[i]) else "")
        }
        val body = "${talker}GSA,A,$fixType,${ids.joinToString(",")}," +
            "${"%.1f".format(Locale.US, pdop)},${"%.1f".format(Locale.US, hdop)}," +
            "%.1f".format(Locale.US, vdop)
        return wrap(body)
    }

    /** $--GSV,totalMsgs,msgNum,totalSats,[svid,elev,azim,cnr]x1..4 */
    fun gsv(
        talker: String,
        totalMsgs: Int,
        msgNum: Int,
        totalSats: Int,
        sats: List<NmeaSat>,
    ): String {
        val body = StringBuilder()
        body.append(talker).append("GSV,")
            .append(totalMsgs).append(',').append(msgNum).append(',').append(totalSats)
        for (s in sats) {
            body.append(',').append("%02d".format(Locale.US, s.svid))
            body.append(',').append("%02d".format(Locale.US, s.elevationDeg.coerceIn(0, 90)))
            body.append(',').append("%03d".format(Locale.US, s.azimuthDeg.coerceIn(0, 359)))
            body.append(',')
            if (s.cnrDb > 0) body.append("%02d".format(Locale.US, s.cnrDb.coerceAtMost(99)))
        }
        return wrap(body.toString())
    }

    /** Splits one constellation's satellites into the 4-per-sentence GSV stream. */
    fun gsvSentences(talker: String, sats: List<NmeaSat>): List<String> {
        if (sats.isEmpty()) return emptyList()
        val per = 4
        val totalMsgs = (sats.size + per - 1) / per
        val out = ArrayList<String>(totalMsgs)
        for (m in 0 until totalMsgs) {
            val from = m * per
            val to = kotlin.math.min(from + per, sats.size)
            out.add(gsv(talker, totalMsgs, m + 1, sats.size, sats.subList(from, to)))
        }
        return out
    }

    /** $--VTG,course,T,course,M,speedKnots,N,speedKmh,K */
    fun vtg(talker: String, courseTrueDeg: Double, speedKnots: Double, speedKmh: Double): String {
        val c = "%.1f".format(Locale.US, courseTrueDeg)
        val body = "${talker}VTG,$c,T,$c,M," +
            "${"%.1f".format(Locale.US, speedKnots)},N,${"%.1f".format(Locale.US, speedKmh)},K"
        return wrap(body)
    }

    /** $--GLL,lat,N,lon,E,hhmmss.ss,A */
    fun gll(talker: String, lat: Double, lon: Double, time: Date = Date()): String {
        val body = "${talker}GLL,${formatLat(lat)},${latHemisphere(lat)}," +
            "${formatLon(lon)},${lonHemisphere(lon)},${timeOf(time)},A"
        return wrap(body)
    }

    /**
     * ddmm.mmmm for latitude, dddmm.mmmm for longitude, with degree carry.
     *
     * Naively formatting the minute remainder (`(abs - deg) * 60`) prints "60.0000" when a
     * coordinate is a hair below a whole degree (39.999999 -> "3960.0000"), which is not a
     * legal NMEA field. Round the total minutes first, then carry a full 60 into the degree.
     */
    fun formatLat(lat: Double): String = formatCoord(kotlin.math.abs(lat), degreeDigits = 2)

    /** dddmm.mmmm. See [formatLat]. */
    fun formatLon(lon: Double): String = formatCoord(kotlin.math.abs(lon), degreeDigits = 3)

    private fun formatCoord(absValue: Double, degreeDigits: Int): String {
        // Total minutes rounded to the 1e-4 minute the field prints, so the printed value and
        // the carried value are the same number.
        val roundedMinutes = Math.round(absValue * 60.0 * 10000.0) / 10000.0
        var degrees = kotlin.math.floor(roundedMinutes / 60.0).toInt()
        var minutes = roundedMinutes - degrees * 60.0
        if (minutes >= 60.0) {
            degrees += 1
            minutes -= 60.0
        }
        val degFormat = "%0${degreeDigits}d"
        return "$degFormat%07.4f".format(Locale.US, degrees, minutes)
    }

    fun latHemisphere(lat: Double): String = if (lat >= 0) "N" else "S"
    fun lonHemisphere(lon: Double): String = if (lon >= 0) "E" else "W"

    // NMEA-0183 times are UTC regardless of where the phone is.
    fun timeOf(date: Date): String = nmeaFormat("HHmmss.SSS").format(date)
    fun dateOf(date: Date): String = nmeaFormat("ddMMyy").format(date)

    private fun nmeaFormat(pattern: String): SimpleDateFormat =
        SimpleDateFormat(pattern, Locale.US).apply {
            timeZone = TimeZone.getTimeZone("UTC")
        }
}
