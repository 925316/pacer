package org.pacer.motion

import kotlin.math.abs
import kotlin.math.floor

/** A run of (nearly) straight centreline, expressed as an arc-length interval. */
data class StraightRun(val startMeters: Double, val endMeters: Double) {
    val lengthMeters: Double get() = endMeters - startMeters
}

/** A turn on the centreline: where it happens (arc length), how sharp (deg) and which way. */
data class RouteCorner(val sMeters: Double, val turnDeg: Double, val sign: Int)

/**
 * A precomputed geometric profile of a smoothed, arc-length-parameterised centreline: signed
 * curvature and cumulative heading change as functions of arc length, plus the straight runs
 * and turns derived from them.
 *
 * WHY PRECOMPUTE. The lateral offset has to depend on distance only, never on the vertex count,
 * so that 100 points and 300 points marking the same line give the same wiggle. The centreline
 * is therefore resampled to a uniform [knotMeters] spacing once here; every query below is then
 * indexed by arc length and is independent of how the original polyline was tapped out. Building
 * is O(n); querying (curvature/heading interpolation) is O(1) or O(window/knot); the straight
 * runs and corners are found once.
 *
 * Curvature is signed degrees per metre: a right turn (bearing increasing) is positive, a left
 * turn negative - the same sign convention the corner-cut model uses to pick the inside edge.
 */
class RouteShape private constructor(
    val totalLengthMeters: Double,
    val knotMeters: Double,
    private val knotDistances: DoubleArray,      // cumulative arc length at each knot
    private val curvatureDegPerM: DoubleArray,   // signed curvature at each knot (deg/m)
    private val points: List<GeoPoint>,
) {
    val knotCount: Int get() = knotDistances.size

    /** Cumulative arc length at knot [index] (clamped). Internal knot-level accessor for the detector. */
    internal fun knotDistance(index: Int): Double =
        knotDistances[index.coerceIn(0, knotDistances.size - 1)]

    /** Signed curvature (deg/m) at knot [index]. */
    internal fun curvatureAtIndex(index: Int): Double =
        curvatureDegPerM[index.coerceIn(0, curvatureDegPerM.size - 1)]

    /** Signed curvature (deg/m) at arc length [sMeters], linearly interpolated between knots. */
    fun curvatureAt(sMeters: Double): Double {
        if (knotCount == 0) return 0.0
        val u = (sMeters / knotMeters).coerceIn(0.0, (knotCount - 1).toDouble())
        val i = floor(u).toInt().coerceIn(0, knotCount - 1)
        val j = (i + 1).coerceAtMost(knotCount - 1)
        val f = u - i
        return curvatureDegPerM[i] + (curvatureDegPerM[j] - curvatureDegPerM[i]) * f
    }

    /**
     * Signed cumulative heading change (degrees, + = right) over the window [sMeters, sMeters+window].
     * This is the integral of curvature, i.e. how much the direction bends across the window.
     */
    fun headingChangeAhead(sMeters: Double, windowMeters: Double): Double {
        if (knotCount < 2) return 0.0
        val from = (sMeters / knotMeters).coerceIn(0.0, (knotCount - 1).toDouble())
        val to = ((sMeters + windowMeters) / knotMeters).coerceIn(0.0, (knotCount - 1).toDouble())
        var sum = 0.0
        var k = floor(from).toInt()
        val kEnd = floor(to).toInt()
        while (k <= kEnd) {
            val ds = (knotDistance(k + 1).coerceAtMost(totalLengthMeters) - knotDistance(k))
                .coerceAtLeast(0.0)
            sum += curvatureDegPerM[k.coerceIn(0, knotCount - 1)] * ds
            k++
        }
        return sum
    }

    /** 0 = sharp bend, 1 = dead straight, over [windowMeters] around [sMeters]. */
    fun straightnessAt(sMeters: Double, windowMeters: Double): Double {
        val turn = abs(headingChangeAhead(sMeters, windowMeters))
        return (1.0 - turn / 45.0).coerceIn(0.0, 1.0)
    }

    /** All straight runs at least [minRunMeters] long whose |curvature| stays under [curvatureThresholdDegPerM]. */
    fun straightRuns(minRunMeters: Double, curvatureThresholdDegPerM: Double): List<StraightRun> =
        StraightRunDetector.detect(this, minRunMeters, curvatureThresholdDegPerM)

    /**
     * Turns of at least [minTurnDeg] total. Consecutive same-direction sub-threshold bends are
     * grouped and summed, so a sharp polyline corner (one knot carrying the whole angle) and a
     * smooth arc that bends the same total over many knots both produce one corner, centred on
     * the group and carrying the total angle. Sign: +1 right, -1 left.
     */
    fun corners(minTurnDeg: Double): List<RouteCorner> {
        if (knotCount < 3) return emptyList()
        val n = knotCount
        val deltas = DoubleArray(n)
        val bearings = DoubleArray(n - 1)
        for (i in 0 until n - 1) {
            bearings[i] = GeoMath.bearing(points[i], points[i + 1]).toDouble()
        }
        for (k in 1 until n - 1) {
            deltas[k] = signedDeltaDeg(bearings[k - 1], bearings[k])
        }
        val out = ArrayList<RouteCorner>()
        var i = 1
        while (i < n - 1) {
            if (abs(deltas[i]) < MIN_SEGMENT_DEG) {
                i++
                continue
            }
            val sign = if (deltas[i] > 0) 1 else -1
            var sum = 0.0
            var weighted = 0.0
            var weight = 0.0
            var j = i
            while (j < n - 1 && deltas[j] * sign > 0 && abs(deltas[j]) >= MIN_SEGMENT_DEG) {
                sum += deltas[j]
                weighted += knotDistance(j) * abs(deltas[j])
                weight += abs(deltas[j])
                j++
            }
            if (abs(sum) >= minTurnDeg && weight > 0.0) {
                out += RouteCorner(weighted / weight, abs(sum), sign)
            }
            i = j
        }
        return out
    }

    companion object {
        /** Below this a per-knot turn is treated as resampling noise, not part of a bend. */
        private const val MIN_SEGMENT_DEG = 0.05

        /**
         * Builds the profile from an already smoothed / approx-uniform centreline. Internally
         * resamples to [knotMeters] so the result is density invariant even if a raw polyline is
         * passed. A degenerate input (fewer than two distinct points) yields an empty profile.
         */
        fun from(centerline: RoutePath, knotMeters: Double = 1.0, lookaheadMeters: Double = 20.0): RouteShape {
            require(knotMeters > 0.0) { "knotMeters must be positive" }
            val resampled = RouteResampler.resample(centerline.points, knotMeters)
            if (resampled.size < 2) {
                return RouteShape(0.0, knotMeters, doubleArrayOf(0.0), doubleArrayOf(0.0), resampled)
            }
            val cum = RouteResampler.cumulativeDistances(resampled)
            val n = resampled.size
            val total = cum[n - 1]
            val bearings = DoubleArray(n - 1)
            for (i in 0 until n - 1) {
                bearings[i] = GeoMath.bearing(resampled[i], resampled[i + 1]).toDouble()
            }
            // Signed curvature at each knot from the heading change between the segments that
            // meet there, divided by the local knot spacing.
            val curvature = DoubleArray(n)
            for (k in 1 until n - 1) {
                val segLen = (cum[k] - cum[k - 1]).let { if (it <= 1e-9) knotMeters else it }
                curvature[k] = signedDeltaDeg(bearings[k - 1], bearings[k]) / segLen
            }
            return RouteShape(total, knotMeters, cum, curvature, resampled)
        }

        /** Signed smallest difference bOut - bIn in (-180, 180]; + = clockwise = right turn. */
        private fun signedDeltaDeg(bIn: Double, bOut: Double): Double {
            var d = (bOut - bIn) % 360.0
            if (d > 180.0) d -= 360.0
            if (d <= -180.0) d += 360.0
            return d
        }
    }
}
