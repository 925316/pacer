package org.pacer.motion

/**
 * Polyline editing helpers: "where would a new point go?".
 *
 * All geometry is in WGS-84 and measured in METRES (via [RoutePath.nearestSegment]), never in
 * screen pixels: how close is "close enough to insert" must not change with the zoom level, and
 * a pixel threshold means a different real-world distance on every tile source.
 */
object PolylineEdit {

    data class Insertion(
        val segmentIndex: Int,          // 0..points.size-2, the segment the point would split
        val insertAt: Int,              // = segmentIndex + 1, index to call RouteDraft.insertAt with
        val projected: GeoPoint,        // target's foot on that segment (the snap point)
        val offsetMeters: Double,       // perpendicular distance from target to the segment
        val distanceAlongMeters: Double,// cumulative distance along the line to the foot
    )

    /**
     * The segment nearest [target] and where to insert on it; null when there are fewer than two
     * points (no segment exists). Callers decide whether [Insertion.offsetMeters] is close enough
     * to actually allow the insert; this just reports the geometry.
     */
    fun nearestInsertion(points: List<GeoPoint>, target: GeoPoint): Insertion? {
        if (points.size < 2) return null
        val seg = RoutePath(points).nearestSegment(target)
        return Insertion(
            segmentIndex = seg.segmentIndex,
            insertAt = seg.segmentIndex + 1,
            projected = seg.point,
            offsetMeters = seg.offsetMeters,
            distanceAlongMeters = seg.distanceAlongMeters,
        )
    }
}
