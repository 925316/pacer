package org.pacer.motion

import kotlin.math.abs

/**
 * Finds the long straight stretches of a [RouteShape]: contiguous arcs where the signed
 * curvature stays within a small threshold, long enough to be worth injecting a one-off lateral
 * shift into.
 *
 * WHY A SEPARATE OBJECT. "Straight" is a geometric property the lateral model wants but the
 * shape itself should not hard-code a policy for. Keeping detection here lets the threshold and
 * minimum length be tuned (and unit-tested) without touching the geometry profile. It works on
 * the arc-length curvature series, so it is density invariant by construction.
 */
object StraightRunDetector {

    /**
     * Returns every maximal run of knots whose |curvature| <= [curvatureThresholdDegPerM],
     * where the run's arc length is at least [minRunMeters]. A knot above the threshold breaks
     * the run; the boundary is placed at that knot's arc length, so a bend correctly terminates
     * the straight interval just before it.
     */
    fun detect(
        shape: RouteShape,
        minRunMeters: Double,
        curvatureThresholdDegPerM: Double,
    ): List<StraightRun> {
        val n = shape.knotCount
        if (n < 2) return emptyList()
        val out = ArrayList<StraightRun>()
        var runStart = Double.NaN
        for (k in 0 until n) {
            val straight = abs(shape.curvatureAtIndex(k)) <= curvatureThresholdDegPerM
            if (straight) {
                if (runStart.isNaN()) runStart = shape.knotDistance(k)
                if (k == n - 1) {
                    val end = shape.totalLengthMeters
                    if (end - runStart >= minRunMeters) out += StraightRun(runStart, end)
                }
            } else {
                if (!runStart.isNaN()) {
                    val end = shape.knotDistance(k)
                    if (end - runStart >= minRunMeters) out += StraightRun(runStart, end)
                    runStart = Double.NaN
                }
            }
        }
        return out
    }
}
