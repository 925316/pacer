package org.pacer.motion

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * [GcjTmsGrid] must place points like AMap (GCJ) but number its rows from the SOUTH (TMS).
 * The flip is the whole reason the Tencent URL works; get it wrong and every tile is fetched
 * from the mirror-image row, drawing the map upside-down in latitude bands.
 */
class GcjTmsGridTest {

    private val beijing = GeoPoint(39.9042, 116.4074)

    @Test
    fun `places a point on the GCJ plane exactly like AMap`() {
        val amap = GcjTileGrid()
        val tencent = GcjTmsGrid()
        for (zoom in intArrayOf(12, 16, 18)) {
            val a = amap.pixel(beijing, zoom)
            val b = tencent.pixel(beijing, zoom)
            assertEquals("x@$zoom", a.x, b.x, 1e-9)
            assertEquals("y@$zoom", a.y, b.y, 1e-9)
        }
    }

    @Test
    fun `flips the vertical tile index to TMS order`() {
        val tencent = GcjTmsGrid()
        val zoom = 10
        // A pixel exactly on the corner of screen-order tile (100, 200).
        val pixel = PixelPoint(100.0 * TileGrid.TILE_SIZE, 200.0 * TileGrid.TILE_SIZE)
        val ref = tencent.tile(pixel, zoom)
        assertEquals(100, ref.x)
        // TMS row = 2^zoom - 1 - xyzRow.
        assertEquals((1 shl zoom) - 1 - 200, ref.y)
    }

    @Test
    fun `stops at z18 because Tencent serves only a placeholder above it`() {
        assertEquals(18, GcjTmsGrid().maxZoom)
    }
}
