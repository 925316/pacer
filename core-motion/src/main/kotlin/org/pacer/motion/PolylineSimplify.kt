package org.pacer.motion

/**
 * Douglas-Peucker polyline simplification. Removes intermediate points whose
 * perpendicular distance to a straight chord is below [epsilonMeters], keeping
 * corners and endpoints. Pure Kotlin, unit-testable.
 */
object PolylineSimplify {

    fun simplify(points: List<GeoPoint>, epsilonMeters: Double): List<GeoPoint> {
        if (points.size <= 2) return points.toList()
        // Find the point farthest from the chord [first, last].
        var maxDist = 0.0
        var maxIdx = 0
        for (i in 1 until points.size - 1) {
            val d = perpendicularDistance(points[i], points[0], points.last())
            if (d > maxDist) {
                maxDist = d
                maxIdx = i
            }
        }
        return if (maxDist <= epsilonMeters) {
            listOf(points.first(), points.last())
        } else {
            val left = simplify(points.subList(0, maxIdx + 1), epsilonMeters)
            val right = simplify(points.subList(maxIdx, points.size), epsilonMeters)
            left.dropLast(1) + right
        }
    }

    private fun perpendicularDistance(p: GeoPoint, a: GeoPoint, b: GeoPoint): Double {
        // Local flat metres.
        val cosLat = kotlin.math.cos(Math.toRadians((a.lat + b.lat) / 2))
        val metPerDegLat = GeoMath.METERS_PER_DEGREE_LAT
        val metPerDegLon = metPerDegLat * cosLat
        val ax = (a.lon - p.lon) * metPerDegLon
        val ay = (a.lat - p.lat) * metPerDegLat
        val bx = (b.lon - p.lon) * metPerDegLon
        val by = (b.lat - p.lat) * metPerDegLat
        val abx = bx - ax
        val aby = by - ay
        val area = kotlin.math.abs(ax * by - ay * bx)
        val abLen = kotlin.math.sqrt(abx * abx + aby * aby)
        // A closed polyline's first and last points coincide, so the chord is a point and
        // the perpendicular formula is 0/0 -> NaN, which made maxDist stay 0 and collapsed
        // the simplification to two identical endpoints. Degenerate chord = distance to a.
        if (abLen <= 1e-9) return kotlin.math.sqrt(ax * ax + ay * ay)
        return area / abLen // not perfect but scale-invariant enough for threshold
    }
}
