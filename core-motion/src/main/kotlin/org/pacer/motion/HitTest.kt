package org.pacer.motion

import kotlin.math.hypot

/**
 * Screen-space hit testing for waypoints.
 *
 * Waypoints are drawn in SCREEN pixels, so the pick must happen there too: a fixed pixel radius
 * is scale-correct (the drawing radius is in dp/pixels), whereas a geographic radius would pick
 * wildly different numbers of points at different zooms. The caller converts dp to px.
 */
object HitTest {

    /**
     * Index of the waypoint nearest to ([x], [y]) within [radius] pixels, or -1 when none is in
     * range. Ties keep the FIRST matching index: overlapping points should resolve to the one the
     * caller drew first, not to whichever the loop happens to reach last.
     */
    fun nearestIndex(waypoints: List<PixelPoint>, x: Float, y: Float, radius: Float): Int {
        var best = -1
        var bestD = Float.MAX_VALUE
        for ((i, p) in waypoints.withIndex()) {
            val d = hypot((p.x - x).toFloat(), (p.y - y).toFloat())
            if (d <= radius && d < bestD) {
                bestD = d
                best = i
            }
        }
        return best
    }
}
