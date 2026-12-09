package org.pacer.motion

import kotlin.math.roundToInt
import kotlin.math.roundToLong

/**
 * One observed access point at a known position, as a WiGLE/WarDrive export would carry it.
 */
data class ApRecord(
    val bssid: String,
    val ssid: String,
    val level: Int,
    val lat: Double,
    val lon: Double,
)

/** An interpolated access point answer at a query position. */
data class ScannedAp(
    val bssid: String,
    val ssid: String,
    val level: Int,
    val distanceMeters: Double,
)

/**
 * A lightweight, purely local environment data layer (§5-7 phase 1).
 *
 * It holds real-world AP observations (imported from a WiGLE CSV export or added directly)
 * and answers "what does a scan look like here?" by inverse-distance weighting the levels of
 * every observation of the same BSSID within a radius: `w = 1 / max(d, 1)^2`. No database or
 * platform service is consulted, and the result is a pure function of the imported records
 * and the query point, so it can be unit-tested and shipped inside the pure-Kotlin core.
 *
 * This is the data model the synthetic grid in the hook layer can fall back to; importing a
 * coarse real survey makes a place answer with the APs that actually exist there instead of
 * generated ones.
 */
class RadioEnvironment(val records: List<ApRecord> = emptyList()) {

    /** True when nothing has been imported, so callers can keep the synthetic grid. */
    fun isEmpty(): Boolean = records.isEmpty()

    /**
     * Visible access points at ([lat], [lon]), strongest first, interpolated by IDW over
     * observations of the same BSSID within [radiusMeters]. A BSSID with no observation in
     * range is not reported (an imported survey never invents an AP that was not seen near).
     */
    fun scan(
        lat: Double,
        lon: Double,
        radiusMeters: Double = DEFAULT_RADIUS_METERS,
        maxResults: Int = DEFAULT_MAX_RESULTS,
    ): List<ScannedAp> {
        if (records.isEmpty()) return emptyList()
        val query = GeoPoint(lat, lon)
        // Group in-range observations by BSSID, remembering each one's distance.
        val grouped = LinkedHashMap<String, MutableList<Pair<Double, ApRecord>>>()
        for (r in records) {
            val d = GeoMath.haversine(query, GeoPoint(r.lat, r.lon))
            if (d <= radiusMeters) grouped.getOrPut(r.bssid) { ArrayList() }.add(d to r)
        }
        val out = ArrayList<ScannedAp>(grouped.size)
        for ((bssid, samples) in grouped) {
            var num = 0.0
            var den = 0.0
            var nearest = samples[0].second
            var nearestD = samples[0].first
            for ((d, r) in samples) {
                val base = maxOf(d, 1.0)
                val w = 1.0 / (base * base)
                num += w * r.level
                den += w
                if (d < nearestD) {
                    nearestD = d
                    nearest = r
                }
            }
            if (den <= 0.0) continue
            out.add(ScannedAp(bssid, nearest.ssid, (num / den).roundToInt(), nearestD))
        }
        out.sortWith(compareByDescending { it.level })
        return if (out.size > maxResults) ArrayList(out.subList(0, maxResults)) else out
    }

    /**
     * Serialises the records to Pacer's neutral JSON (`{"schemaVersion":1,"aps":[...]}`),
     * the built-in, offline counterpart to the competitor's cloud WiFi/cell database. Round
     * trips through [fromJson]; the file can be bundled, exported, or shared.
     */
    fun toJson(): String {
        val sb = StringBuilder()
        sb.append("{\"schemaVersion\":1,\"aps\":[")
        records.forEachIndexed { i, r ->
            if (i > 0) sb.append(',')
            sb.append("{\"bssid\":\"").append(jsonEscape(r.bssid)).append('"')
            sb.append(",\"ssid\":\"").append(jsonEscape(r.ssid)).append('"')
            sb.append(",\"level\":").append(r.level)
            sb.append(",\"lat\":").append(r.lat)
            sb.append(",\"lon\":").append(r.lon)
            sb.append('}')
        }
        sb.append("]}")
        return sb.toString()
    }

    /** Serialises to a WiGLE-style CSV that [fromWigleCsv] reads back. */
    fun toWigleCsv(): String {
        val sb = StringBuilder()
        sb.append("MAC,SSID,RSSI,CurrentLatitude,CurrentLongitude\n")
        for (r in records) {
            sb.append(csvField(r.bssid)).append(',')
                .append(csvField(r.ssid)).append(',')
                .append(r.level).append(',')
                .append(r.lat).append(',').append(r.lon).append('\n')
        }
        return sb.toString()
    }

    /**
     * Union of two surveys with duplicate observations collapsed.
     *
     * Two observations are "the same" when they share a BSSID at the same 5-decimal position
     * (~1 m). On a conflict the stronger (higher) level wins. This is the "去重合并" the
     * competitor uses when restoring a cloud backup over current device data, implemented
     * offline.
     */
    fun mergedWith(other: RadioEnvironment): RadioEnvironment {
        val byKey = LinkedHashMap<String, ApRecord>()
        for (r in records) byKey[dedupKey(r)] = r
        for (r in other.records) {
            val k = dedupKey(r)
            val existing = byKey[k]
            if (existing == null || r.level > existing.level) byKey[k] = r
        }
        return RadioEnvironment(byKey.values.toList())
    }

    companion object {
        const val DEFAULT_RADIUS_METERS = 200.0
        const val DEFAULT_MAX_RESULTS = 32

        /** Builds an environment from a WiGLE CSV export. Empty/unparseable text → empty env. */
        fun fromWigleCsv(text: String): RadioEnvironment {
            val lines = text.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.toList()
            val headerIdx = lines.indexOfFirst { it.contains("MAC") && it.contains("CurrentLatitude") }
            if (headerIdx < 0) return RadioEnvironment(emptyList())
            val cols = splitCsv(lines[headerIdx]).map { it.trim().trim('"') }
            fun idx(name: String) = cols.indexOfFirst { it.equals(name, ignoreCase = true) }
            val macI = idx("MAC")
            val ssidI = idx("SSID")
            val rssiI = idx("RSSI")
            val latI = idx("CurrentLatitude")
            val lonI = idx("CurrentLongitude")
            if (macI < 0 || latI < 0 || lonI < 0) return RadioEnvironment(emptyList())
            val recs = ArrayList<ApRecord>()
            for (i in headerIdx + 1 until lines.size) {
                val parts = splitCsv(lines[i])
                if (parts.size <= maxOf(macI, latI, lonI)) continue
                val bssid = parts[macI].trim().trim('"')
                if (bssid.isEmpty()) continue
                val lat = parts[latI].trim().toDoubleOrNull() ?: continue
                val lon = parts[lonI].trim().toDoubleOrNull() ?: continue
                val level = if (rssiI in 0 until parts.size) {
                    parts[rssiI].trim().toIntOrNull() ?: -80
                } else {
                    -80
                }
                val ssid = if (ssidI in 0 until parts.size) parts[ssidI].trim().trim('"') else ""
                recs.add(ApRecord(bssid, ssid, level, lat, lon))
            }
            return RadioEnvironment(recs)
        }

        /** Parses Pacer's neutral JSON; null on a non-object root, empty env when "aps" is absent. */
        fun fromJson(text: String): RadioEnvironment? {
            val root = Json.parseOrNull(text) as? JsonValue.Obj ?: return null
            val aps = root.entries["aps"] as? JsonValue.Arr ?: return RadioEnvironment(emptyList())
            val recs = ArrayList<ApRecord>()
            for (item in aps.items) {
                val o = item as? JsonValue.Obj ?: continue
                val bssid = (o.entries["bssid"] as? JsonValue.Str)?.value ?: continue
                if (bssid.isEmpty()) continue
                val ssid = (o.entries["ssid"] as? JsonValue.Str)?.value ?: ""
                val level = (o.entries["level"] as? JsonValue.Num)?.value?.toInt() ?: -80
                val lat = (o.entries["lat"] as? JsonValue.Num)?.value ?: continue
                val lon = (o.entries["lon"] as? JsonValue.Num)?.value ?: continue
                recs.add(ApRecord(bssid, ssid, level, lat, lon))
            }
            return RadioEnvironment(recs)
        }

        private fun dedupKey(r: ApRecord): String =
            r.bssid.trim().lowercase() + "|" + (r.lat * 100000).roundToLong() + "|" + (r.lon * 100000).roundToLong()

        private fun csvField(s: String): String = s.replace(",", " ").replace("\n", " ").replace("\r", " ")

        private fun jsonEscape(s: String): String {
            val sb = StringBuilder(s.length + 8)
            for (c in s) when (c) {
                '"' -> sb.append("\\\"")
                '\\' -> sb.append("\\\\")
                '\n' -> sb.append("\\n")
                '\r' -> sb.append("\\r")
                '\t' -> sb.append("\\t")
                else -> if (c < ' ') sb.append("\\u").append(c.code.toString(16).padStart(4, '0')) else sb.append(c)
            }
            return sb.toString()
        }

        /**
         * Minimal CSV split: WiGLE exports do not quote fields that contain commas (SSIDs with
         * commas are rare), so a plain split is enough and avoids a CSV dependency in core.
         */
        private fun splitCsv(line: String): List<String> = line.split(',')
    }
}
