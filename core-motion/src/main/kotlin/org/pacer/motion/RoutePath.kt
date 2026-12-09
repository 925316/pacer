package org.pacer.motion

import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.random.Random

/**
 * Immutable geographic point.
 */
data class GeoPoint(val lat: Double, val lon: Double)

/**
 * Minimal route geometry, all original math:
 * haversine distance, point-at-distance interpolation, and polyline sampling
 * with bearings. Pure Kotlin, no Android or map SDK dependency.
 */
object GeoMath {
    const val EARTH_RADIUS_METERS = 6_371_000.0

    fun haversine(a: GeoPoint, b: GeoPoint): Double {
        val dLat = Math.toRadians(b.lat - a.lat)
        val dLon = Math.toRadians(b.lon - a.lon)
        val s1 = sin(dLat / 2) * sin(dLat / 2) +
            cos(Math.toRadians(a.lat)) * cos(Math.toRadians(b.lat)) *
            sin(dLon / 2) * sin(dLon / 2)
        // Near-antipodal points: floating error can push s1 just above 1, and sqrt(1 - s1)
        // then returns NaN, poisoning the distance. Clamp to the valid haversine domain.
        val s = s1.coerceIn(0.0, 1.0)
        return 2 * EARTH_RADIUS_METERS * atan2(sqrt(s), sqrt(1 - s))
    }

    fun bearing(a: GeoPoint, b: GeoPoint): Float {
        val phi1 = Math.toRadians(a.lat)
        val phi2 = Math.toRadians(b.lat)
        val dLon = Math.toRadians(b.lon - a.lon)
        val y = sin(dLon) * cos(phi2)
        val x = cos(phi1) * sin(phi2) - sin(phi1) * cos(phi2) * cos(dLon)
        return Math.toDegrees(atan2(y, x)).toFloat().let { if (it < 0) (it + 360f) else it }
    }

    /**
     * Interpolate a point [fraction] of the way from [a] to [b].
     * Uses linear interpolation on lat/lon, accurate enough for short segments.
     */
    fun interpolate(a: GeoPoint, b: GeoPoint, fraction: Double): GeoPoint {
        val f = fraction.coerceIn(0.0, 1.0)
        return GeoPoint(a.lat + (b.lat - a.lat) * f, a.lon + (b.lon - a.lon) * f)
    }

    /**
     * [point] moved by a local east/north offset in meters.
     *
     * The one place meters become degrees: the injected fix, the route simulator's
     * position noise and the self-check all have to agree on the conversion, and two
     * copies of these two factors had already drifted apart once.
     */
    fun offsetMeters(point: GeoPoint, eastMeters: Double, northMeters: Double): GeoPoint {
        val lat = point.lat + northMeters / METERS_PER_DEGREE_LAT
        val lon = point.lon + eastMeters / (METERS_PER_DEGREE_LAT * cos(Math.toRadians(point.lat)))
        return GeoPoint(lat, lon)
    }

    /** Metres in one degree of latitude. Good enough over the scale a single fix moves. */
    const val METERS_PER_DEGREE_LAT = 111_320.0
}

/**
 * A polyline of waypoints with cached cumulative segment lengths.
 */
class RoutePath(points: List<GeoPoint>, waits: List<Double> = List(points.size) { 0.0 }) {
    val points: List<GeoPoint> = points.toList()

    /** Optional dwell seconds per vertex; same length as [points], 0 means pass through. */
    val waits: List<Double> = waits.toList()
    private val cumLen: List<Double>

    init {
        require(this.points.size >= 2) { "route needs at least 2 points" }
        require(this.waits.size == this.points.size) { "waits must match points" }
        val acc = ArrayList<Double>(this.points.size)
        var total = 0.0
        acc.add(0.0)
        for (i in 1 until this.points.size) {
            total += GeoMath.haversine(this.points[i - 1], this.points[i])
            acc.add(total)
        }
        cumLen = acc
    }

    val totalLengthMeters: Double get() = cumLen.last()

    /** Sum of every per-vertex dwell, in seconds. */
    val totalWaitSeconds: Double get() = waits.sum()

    /** Vertices with a positive dwell, as (distanceAlongRouteMeters, seconds), in route order. */
    fun dwellPoints(): List<Pair<Double, Double>> =
        waits.indices
            .filter { waits[it] > 0.0 }
            .map { cumLen[it] to waits[it] }

    fun toJson(): String = RoutePath.toJson(this)

    /**
     * Point and bearing at [distanceMeters] along the route; clamps to endpoints.
     */
    fun pointAt(distanceMeters: Double): Pair<GeoPoint, Float> {
        val d = distanceMeters.coerceIn(0.0, totalLengthMeters)
        // Binary search for the segment containing d.
        var lo = 0
        var hi = cumLen.size - 1
        while (lo + 1 < hi) {
            val mid = (lo + hi) / 2
            if (cumLen[mid] <= d) lo = mid else hi = mid
        }
        val segLen = cumLen[lo + 1] - cumLen[lo]
        val frac = if (segLen <= 1e-9) 0.0 else (d - cumLen[lo]) / segLen
        val p = GeoMath.interpolate(points[lo], points[lo + 1], frac)
        val brg = GeoMath.bearing(points[lo], points[lo + 1])
        return p to brg
    }

    /**
     * Closest point on the route to [target], as distance-along-route plus the
     * perpendicular offset in meters. Linear scan over segments: fine for
     * typical campus routes (tens to low hundreds of waypoints).
     *
     * Used by UI snapping: tap a position on the map, get the nearest spot on
     * the route and how far off it was.
     */
    fun nearestPoint(target: GeoPoint): NearestOnRoute {
        val seg = nearestSegment(target)
        return NearestOnRoute(seg.point, seg.distanceAlongMeters, seg.offsetMeters)
    }

    /**
     * Closest point on the route to [target], additionally carrying WHICH segment it landed on.
     *
     * Same local flat-frame projection as [nearestPoint] (that method now delegates here, so the
     * two can never drift apart), but the winning segment index is recorded. Segment-level
     * callers (insert-between-two-points, snapping, segment highlighting) need that index; the
     * along-route distance alone cannot tell them where an insert would go.
     */
    fun nearestSegment(target: GeoPoint): NearestSegment {
        var bestDist = Double.MAX_VALUE
        var bestAlong = 0.0
        var bestPoint = points.first()
        var bestIndex = 0
        for (i in 0 until points.size - 1) {
            val a = points[i]
            val b = points[i + 1]
            // Approximate the projection in a local flat frame (meters).
            val lonScale = GeoMath.METERS_PER_DEGREE_LAT * Math.cos(Math.toRadians(target.lat))
            val metersPerDegLat = GeoMath.METERS_PER_DEGREE_LAT
            val ax = (a.lon - target.lon) * lonScale
            val ay = (a.lat - target.lat) * metersPerDegLat
            val bx = (b.lon - target.lon) * lonScale
            val by = (b.lat - target.lat) * metersPerDegLat
            val abx = bx - ax
            val aby = by - ay
            val abLen2 = abx * abx + aby * aby
            val t = if (abLen2 <= 1e-12) 0.0 else (-(ax * abx + ay * aby) / abLen2).coerceIn(0.0, 1.0)
            val px = ax + abx * t
            val py = ay + aby * t
            val d = kotlin.math.sqrt(px * px + py * py)
            if (d < bestDist) {
                bestDist = d
                bestAlong = cumLen[i] + (cumLen[i + 1] - cumLen[i]) * t
                bestPoint = GeoMath.interpolate(a, b, t)
                bestIndex = i
            }
        }
        return NearestSegment(bestIndex, bestPoint, bestAlong, bestDist)
    }

    data class NearestOnRoute(
        val point: GeoPoint,
        val distanceAlongMeters: Double,
        val offsetMeters: Double,
    )

    data class NearestSegment(
        val segmentIndex: Int,
        val point: GeoPoint,
        val distanceAlongMeters: Double,
        val offsetMeters: Double,
    )

    companion object {
        fun fromPoints(points: List<GeoPoint>): RoutePath = RoutePath(points)

        /** Builds from decoded waypoints, preserving their dwell times. */
        fun fromWaypoints(waypoints: List<RouteJson.RouteWaypoint>): RoutePath =
            RoutePath(waypoints.map { it.point }, waypoints.map { it.waitSec })

        /** Parses the shared [RouteJson] wire format, preserving any dwell times. Throws on malformed text. */
        fun fromJson(text: String): RoutePath = fromWaypoints(RouteJson.decodeWaypoints(text))

        fun toJson(route: RoutePath): String = RouteJson.encode(route.points, route.waits)

        fun toJson(points: List<GeoPoint>): String = RouteJson.encode(points)
    }
}
