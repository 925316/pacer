package org.pacer.motion

import kotlin.math.roundToLong

/**
 * One observed cell tower at a known position, as a self-collected CSV/JSON export would carry.
 * Keyed by the GSM/LTE identity tuple (mcc, mnc, lac/tac, cid).
 */
data class CellRecord(
    val mcc: Int,
    val mnc: Int,
    val lac: Int,
    val cid: Int,
    val level: Int, // dBm
    val lat: Double,
    val lon: Double,
)

/** An interpolated cell answer at a query position. */
data class ScannedCell(
    val mcc: Int,
    val mnc: Int,
    val lac: Int,
    val cid: Int,
    val level: Int,
    val distanceMeters: Double,
)

/**
 * Offline cell-tower environment data layer (the cell counterpart to [RadioEnvironment]).
 *
 * The competitor's cloud "crowd" database covers both Wi-Fi and cells; Pacer has no backend,
 * so this is the built-in, self-collected equivalent: import a CSV/JSON survey of observed
 * towers and answer "what does the cell scan look like here?" with the nearest observation of
 * each tower within a radius. Pure function of imported records + query point, so unit-tested
 * and shippable inside the pure-Kotlin core.
 *
 * Unlike Wi-Fi, a single cell macro covers a wide area, so a query reports the single nearest
 * observation per tower (id-weighting adds nothing at macro-cell scale) sorted strongest-first.
 */
class CellEnvironment(val records: List<CellRecord> = emptyList()) {

    fun isEmpty(): Boolean = records.isEmpty()

    /**
     * Towers visible at ([lat], [lon]): nearest observation of each identity tuple within
     * [radiusMeters], strongest first, at most [maxResults]. A tower not observed nearby is
     * never invented.
     */
    fun scan(
        lat: Double,
        lon: Double,
        radiusMeters: Double = DEFAULT_RADIUS_METERS,
        maxResults: Int = DEFAULT_MAX_RESULTS,
    ): List<ScannedCell> {
        if (records.isEmpty()) return emptyList()
        val query = GeoPoint(lat, lon)
        val nearestByTower = LinkedHashMap<String, Pair<Double, CellRecord>>()
        for (r in records) {
            val d = GeoMath.haversine(query, GeoPoint(r.lat, r.lon))
            if (d > radiusMeters) continue
            val key = identityKey(r.mcc, r.mnc, r.lac, r.cid)
            val cur = nearestByTower[key]
            if (cur == null || d < cur.first) nearestByTower[key] = d to r
        }
        val out = ArrayList<ScannedCell>(nearestByTower.size)
        for ((_, pair) in nearestByTower) {
            val (d, r) = pair
            out.add(ScannedCell(r.mcc, r.mnc, r.lac, r.cid, r.level, d))
        }
        out.sortWith(compareByDescending { it.level })
        return if (out.size > maxResults) ArrayList(out.subList(0, maxResults)) else out
    }

    /** Serialises to Pacer's neutral JSON (`{"schemaVersion":1,"cells":[...]}`). Round trips. */
    fun toJson(): String {
        val sb = StringBuilder()
        sb.append("{\"schemaVersion\":1,\"cells\":[")
        records.forEachIndexed { i, r ->
            if (i > 0) sb.append(',')
            sb.append("{\"mcc\":").append(r.mcc)
            sb.append(",\"mnc\":").append(r.mnc)
            sb.append(",\"lac\":").append(r.lac)
            sb.append(",\"cid\":").append(r.cid)
            sb.append(",\"level\":").append(r.level)
            sb.append(",\"lat\":").append(r.lat)
            sb.append(",\"lon\":").append(r.lon)
            sb.append('}')
        }
        sb.append("]}")
        return sb.toString()
    }

    /** Serialises to a plain CSV (`mcc,mnc,lac,cid,level,lat,lon`) that [fromCsv] reads back. */
    fun toCsv(): String {
        val sb = StringBuilder()
        sb.append("mcc,mnc,lac,cid,level,lat,lon\n")
        for (r in records) {
            sb.append(r.mcc).append(',').append(r.mnc).append(',')
                .append(r.lac).append(',').append(r.cid).append(',')
                .append(r.level).append(',').append(r.lat).append(',').append(r.lon).append('\n')
        }
        return sb.toString()
    }

    /** Union of two surveys; same tower at the same ~1 m position keeps the stronger level. */
    fun mergedWith(other: CellEnvironment): CellEnvironment {
        val byKey = LinkedHashMap<String, CellRecord>()
        for (r in records) byKey[dedupKey(r)] = r
        for (r in other.records) {
            val k = dedupKey(r)
            val existing = byKey[k]
            if (existing == null || r.level > existing.level) byKey[k] = r
        }
        return CellEnvironment(byKey.values.toList())
    }

    companion object {
        const val DEFAULT_RADIUS_METERS = 3000.0
        const val DEFAULT_MAX_RESULTS = 16

        private fun identityKey(mcc: Int, mnc: Int, lac: Int, cid: Int): String =
            "$mcc|$mnc|$lac|$cid"

        private fun dedupKey(r: CellRecord): String =
            identityKey(r.mcc, r.mnc, r.lac, r.cid) + "|" +
                (r.lat * 100000).roundToLong() + "|" + (r.lon * 100000).roundToLong()

        /** Parses Pacer's neutral JSON; null on non-object root, empty env when "cells" absent. */
        fun fromJson(text: String): CellEnvironment? {
            val root = Json.parseOrNull(text) as? JsonValue.Obj ?: return null
            val cells = root.entries["cells"] as? JsonValue.Arr ?: return CellEnvironment(emptyList())
            val recs = ArrayList<CellRecord>()
            for (item in cells.items) {
                val o = item as? JsonValue.Obj ?: continue
                val mcc = (o.entries["mcc"] as? JsonValue.Num)?.value?.toInt() ?: continue
                val mnc = (o.entries["mnc"] as? JsonValue.Num)?.value?.toInt() ?: continue
                val lac = (o.entries["lac"] as? JsonValue.Num)?.value?.toInt() ?: continue
                val cid = (o.entries["cid"] as? JsonValue.Num)?.value?.toInt() ?: continue
                val level = (o.entries["level"] as? JsonValue.Num)?.value?.toInt() ?: -100
                val lat = (o.entries["lat"] as? JsonValue.Num)?.value ?: continue
                val lon = (o.entries["lon"] as? JsonValue.Num)?.value ?: continue
                recs.add(CellRecord(mcc, mnc, lac, cid, level, lat, lon))
            }
            return CellEnvironment(recs)
        }

        /** Builds from a CSV export; empty env when the header is not recognised. */
        fun fromCsv(text: String): CellEnvironment {
            val lines = text.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.toList()
            val headerIdx = lines.indexOfFirst { it.contains("mcc", ignoreCase = true) && it.contains("lat", ignoreCase = true) }
            if (headerIdx < 0) return CellEnvironment(emptyList())
            val cols = lines[headerIdx].split(',').map { it.trim() }
            fun idx(name: String) = cols.indexOfFirst { it.equals(name, ignoreCase = true) }
            val mccI = idx("mcc"); val mncI = idx("mnc"); val lacI = idx("lac")
            val cidI = idx("cid"); val lvlI = idx("level"); val latI = idx("lat"); val lonI = idx("lon")
            if (listOf(mccI, mncI, lacI, cidI, latI, lonI).any { it < 0 }) return CellEnvironment(emptyList())
            val recs = ArrayList<CellRecord>()
            for (i in headerIdx + 1 until lines.size) {
                val p = lines[i].split(',')
                if (p.size <= maxOf(mccI, mncI, lacI, cidI, latI, lonI)) continue
                val mcc = p[mccI].trim().toIntOrNull() ?: continue
                val mnc = p[mncI].trim().toIntOrNull() ?: continue
                val lac = p[lacI].trim().toIntOrNull() ?: continue
                val cid = p[cidI].trim().toIntOrNull() ?: continue
                val lat = p[latI].trim().toDoubleOrNull() ?: continue
                val lon = p[lonI].trim().toDoubleOrNull() ?: continue
                val level = if (lvlI in 0 until p.size) p[lvlI].trim().toIntOrNull() ?: -100 else -100
                recs.add(CellRecord(mcc, mnc, lac, cid, level, lat, lon))
            }
            return CellEnvironment(recs)
        }
    }
}
