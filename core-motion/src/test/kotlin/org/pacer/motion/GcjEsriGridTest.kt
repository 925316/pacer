package org.pacer.motion

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [GcjEsriGrid] must place waypoints exactly like AMap (so they match 高德) while still
 * fetching the true-WGS Esri tile that actually shows that place. Getting either half wrong
 * is invisible until someone compares the sharp imagery to a 高德 point and finds it hundreds
 * of metres off - the exact bug this grid exists to fix.
 */
class GcjEsriGridTest {

    private val beijing = GeoPoint(39.9042, 116.4074)

    @Test
    fun `places a point on the GCJ plane exactly like AMap`() {
        val amap = GcjTileGrid()
        val esri = GcjEsriGrid()
        for (zoom in intArrayOf(12, 16, 18)) {
            val a = amap.pixel(beijing, zoom)
            val b = esri.pixel(beijing, zoom)
            assertEquals("x@$zoom", a.x, b.x, 1e-9)
            assertEquals("y@$zoom", a.y, b.y, 1e-9)
        }
    }

    @Test
    fun `fetches the true-WGS esri tile that covers the point`() {
        val esri = GcjEsriGrid()
        val wgs = WebMercatorGrid("Esri")
        val zoom = 18
        val screenPixel = esri.pixel(beijing, zoom)
        val ref = esri.tile(screenPixel, zoom)
        val trueRef = wgs.tile(wgs.pixel(beijing, zoom), zoom)
        assertEquals("tile x", trueRef.x, ref.x)
        assertEquals("tile y", trueRef.y, ref.y)
    }

    @Test
    fun `applies a non-zero datum shift so imagery moves onto the GCJ plane`() {
        // At z18 a tile is ~150 m, so Beijing's few-hundred-metre GCJ offset is more than a
        // tile: the GCJ-plane tile index and the true-WGS one must differ, or the imagery
        // would still sit under the waypoint unshifted.
        val esri = GcjEsriGrid()
        val amap = GcjTileGrid()
        val zoom = 18
        val pixel = esri.pixel(beijing, zoom)
        val esriRef = esri.tile(pixel, zoom)
        val gcjRef = amap.tile(pixel, zoom)
        assertTrue(
            "esri tile ${esriRef.x},${esriRef.y} should differ from gcj ${gcjRef.x},${gcjRef.y}",
            esriRef.x != gcjRef.x || esriRef.y != gcjRef.y,
        )
    }
}
