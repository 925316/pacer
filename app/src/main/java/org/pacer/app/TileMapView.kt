package org.pacer.app

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PointF
import android.graphics.Rect
import android.util.Log
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import org.pacer.motion.GeoPoint
import org.pacer.motion.MapDefaults
import org.pacer.motion.PixelPoint
import org.pacer.motion.TileGrid
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * A map view that draws raster tiles itself.
 *
 * WHY NOT A MAP SDK. The three sources Pacer needs - AMap, Baidu and Google - do not agree
 * on what a tile index means, and Baidu's is not even a Web Mercator grid. osmdroid and the
 * vendor SDKs each hardcode one grid, so serving all three through one of them needs either
 * an offset hack or three map widgets with three interaction models. A view that takes a
 * [TileGrid] as a parameter draws all three correctly with one set of gestures, and pulls in
 * no proprietary dependency at all.
 *
 * WHAT IT IS NOT. Not a map library: one zoom step per pinch, no rotation, no tile
 * prediction, and a small in-memory cache. It exists to place waypoints.
 *
 * THE GRID OWNS THE MATHS. This class converts screen pixels to grid pixels and back, and
 * nothing else. Which datum a tile is drawn in, and whether its y index counts up or down,
 * are questions the [TileGrid] answers.
 */
internal class TileMapView(
    context: Context,
    private val source: TileSource,
    initialCenter: GeoPoint = MapDefaults.CENTER,
    initialZoom: Int = MapDefaults.ZOOM,
) : View(context) {

    /** One raster source: where its tiles live, and on which grid they are cut. */
    data class TileSource(
        val label: String,
        val grid: TileGrid,
        /** The URL of one tile; null means this source cannot serve that tile. */
        val url: (x: Int, y: Int, zoom: Int) -> String?,
        /** Drawn over [url] when the source keeps its labels in a separate transparent tile. */
        val overlay: ((x: Int, y: Int, zoom: Int) -> String?)? = null,
    )

    /** Where the view is looking: the grid pixel at the CENTRE of the view. */
    private var centerPixel: PixelPoint

    var zoom: Int = initialZoom
        private set

    private val tiles = TileCache(MAX_CACHED_TILES)

    /** Repaints when a tile arrives, coalesced onto the UI thread. */
    private val invalidatePending = AtomicBoolean(false)

    /** A redraw after a failed fetch is already scheduled; one per window is enough. */
    @Volatile
    private var retryPosted = false

    private val tilePaint = Paint(Paint.FILTER_BITMAP_FLAG or Paint.DITHER_FLAG)

    private val routePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = ROUTE_COLOR
        style = Paint.Style.STROKE
        strokeWidth = 8f
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }

    /**
     * A wider, darker copy drawn underneath the route.
     *
     * A shadow layer would be one line, but it only renders on text under hardware
     * acceleration, so a route drawn with a shadow is a route with no shadow. Two strokes
     * cost one more draw call and actually work.
     */
    private val routeUnderlayPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0x66000000
        style = Paint.Style.STROKE
        strokeWidth = 12f
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }

    private val waypointPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = WAYPOINT_COLOR
        style = Paint.Style.FILL
    }

    private val selectedPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = SELECTED_COLOR
        style = Paint.Style.FILL
    }

    private val livePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = LIVE_COLOR
        style = Paint.Style.FILL
    }

    private val haloPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        style = Paint.Style.STROKE
        strokeWidth = 3f
    }

    private val emptyPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = EMPTY_COLOR
        style = Paint.Style.FILL
    }

    /**
     * The centre crosshair: a white halo underneath a high-contrast stroke so it stays legible
     * on pale road tiles and on dark satellite imagery alike.
     */
    private val crosshairHaloPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        style = Paint.Style.STROKE
        strokeWidth = 7f
        strokeCap = Paint.Cap.ROUND
    }

    private val crosshairPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = CROSSHAIR_COLOR
        style = Paint.Style.STROKE
        strokeWidth = 3f
        strokeCap = Paint.Cap.ROUND
    }

    /** Redraws the segment the insert point would fall into, so the user sees where it lands. */
    private val highlightPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = HIGHLIGHT_COLOR
        style = Paint.Style.STROKE
        strokeWidth = 10f
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }

    private var geometry: List<GeoPoint> = emptyList()
    private var waypoints: List<GeoPoint> = emptyList()
    private var livePoint: GeoPoint? = null
    private var selectedWaypoint = -1

    /** Segment (index i, meaning i -> i+1) to redraw in the insert-highlight colour, or -1. */
    private var highlightSegment = -1

    /**
     * When true, a press that lands on a waypoint grabs and drags it; when false the map only
     * pans. The page turns this off while "move the simulation" is armed so a press there still
     * selects a destination instead of silently relocating a point.
     */
    var waypointDragEnabled = true

    /** A tap on the map away from every waypoint. */
    var onTap: ((GeoPoint) -> Unit)? = null

    /** A tap on a waypoint, with its index. */
    var onWaypointTap: ((Int) -> Unit)? = null

    /** A press landed on a waypoint and a drag is about to begin; the page should select it. */
    var onWaypointGrab: ((Int) -> Unit)? = null

    /** A waypoint was dragged to a new place, while the drag is still in progress. */
    var onWaypointMoving: ((Int, GeoPoint) -> Unit)? = null

    /** A waypoint drag finished; this is the point that must be persisted. */
    var onWaypointDropped: ((Int, GeoPoint) -> Unit)? = null

    /** A finger held still on the map, away from every waypoint. */
    var onLongPress: ((GeoPoint) -> Unit)? = null

    /** The camera moved (pan/zoom/centre); the page recomputes the insert highlight from this. */
    var onCameraMoved: (() -> Unit)? = null

    /**
     * A tile fetch failed.
     *
     * Fired from the fetch thread for every failed tile; a page uses a running count to show a
     * one-off hint ("basemap may not be loading") without interrupting with a dialog. Purely
     * observational - it does not change retrying, which [TileCache] still spreads out.
     */
    var onTileFailure: (() -> Unit)? = null

    /** Which source this is, for the page to say out loud. */
    val label: String get() = source.label

    init {
        centerPixel = source.grid.pixel(initialCenter, zoom)
    }

    fun setRoute(geometry: List<GeoPoint>, waypoints: List<GeoPoint>) {
        this.geometry = geometry
        this.waypoints = waypoints
        if (selectedWaypoint >= waypoints.size) selectedWaypoint = -1
        invalidate()
    }

    fun setSelectedWaypoint(index: Int?) {
        selectedWaypoint = index ?: -1
        invalidate()
    }

    /** Highlights the segment the next insert would land in; null clears the highlight. */
    fun setHighlightSegment(index: Int?) {
        val next = index ?: -1
        if (next != highlightSegment) {
            highlightSegment = next
            invalidate()
        }
    }

    fun setLive(point: GeoPoint?) {
        livePoint = point
        invalidate()
    }

    // ---------------------------------------------------------------------
    // Drawing
    // ---------------------------------------------------------------------

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        canvas.drawColor(BACKGROUND_COLOR)
        if (width == 0 || height == 0) return
        drawTiles(canvas)
        drawGeometry(canvas)
        drawWaypoints(canvas)
        drawLive(canvas)
        // Last, so the reticle sits above every other layer and is always visible.
        drawCrosshair(canvas)
    }

    private fun drawTiles(canvas: Canvas) {
        val topLeft = screenToPixel(0f, 0f)
        val firstX = floor(topLeft.x / TILE_SIZE).toInt()
        val firstY = floor(topLeft.y / TILE_SIZE).toInt()
        // The screen position of tile (firstX, firstY)'s corner: the view's left edge is
        // part-way into that tile.
        val originX = -(topLeft.x - firstX * TILE_SIZE.toDouble())
        val originY = -(topLeft.y - firstY * TILE_SIZE.toDouble())
        val cols = width / TILE_SIZE + 2
        val rows = height / TILE_SIZE + 2
        val destination = Rect()
        for (row in 0 until rows) {
            for (col in 0 until cols) {
                // The pixel plane and the service's tile index are not the same numbers:
                // Baidu's index counts north while its pixel plane grows south, so the sign
                // has to be undone. Asking the grid is the only way to be right for all
                // three; taking firstX + col straight to the URL drew a whole screen of
                // blank Baidu tiles with negative y.
                val ref = source.grid.tile(
                    PixelPoint(
                        (firstX + col) * TILE_SIZE.toDouble(),
                        (firstY + row) * TILE_SIZE.toDouble(),
                    ),
                    zoom,
                )
                // `inside` is the sub-tile offset of the fetched tile's content: zero for a
                // grid whose tiles are cut in the very plane they are drawn in (every source
                // but the GCJ-placed Esri imagery), and the datum shift for that one.
                // Subtracting it slides the true-WGS imagery onto the GCJ plane seamlessly,
                // tile after tile, instead of hundreds of metres off from the waypoints.
                val left = (originX + col * TILE_SIZE).roundToInt() - ref.insideX.roundToInt()
                val top = (originY + row * TILE_SIZE).roundToInt() - ref.insideY.roundToInt()
                destination.set(left, top, left + TILE_SIZE, top + TILE_SIZE)
                val bitmap = tiles.bitmap(ref.x, ref.y, zoom, source.url)
                if (bitmap != null) {
                    canvas.drawBitmap(bitmap, null, destination, tilePaint)
                } else {
                    canvas.drawRect(destination, emptyPaint)
                    tiles.request(ref.x, ref.y, zoom, source.url, ::onTileArrived, ::onTileFailed)
                }
                // A hybrid source (AMap) keeps its labels in a second, transparent tile. It
                // is fetched independently: waiting for it before showing the imagery would
                // make the map arrive a whole request later for no reason.
                val overlay = source.overlay
                if (overlay != null) {
                    val labels = tiles.bitmap(ref.x, ref.y, zoom, overlay)
                    if (labels != null) {
                        canvas.drawBitmap(labels, null, destination, tilePaint)
                    } else {
                        tiles.request(ref.x, ref.y, zoom, overlay, ::onTileArrived, ::onTileFailed)
                    }
                }
            }
        }
    }

    private fun onTileArrived() {
        if (invalidatePending.compareAndSet(false, true)) {
            post {
                invalidatePending.set(false)
                invalidate()
            }
        }
    }

    /**
     * A tile did not arrive.
     *
     * Nothing asks for it again until a draw runs, and a draw only runs when something
     * moves. A network that was not ready on the first frame would therefore leave the map
     * blank until the user touched it, so one redraw is scheduled per retry window;
     * [TileCache] then spreads the new attempts out and stops asking for tiles that keep
     * failing.
     */
    private fun onTileFailed() {
        // Observational only: let the page count failures for a one-off hint. The retry
        // scheduling below is unrelated and unchanged.
        onTileFailure?.invoke()
        if (retryPosted) return
        retryPosted = true
        postDelayed(retryRedraw, TileCache.RETRY_AFTER_MS)
    }

    private val retryRedraw = Runnable {
        retryPosted = false
        invalidate()
    }

    private fun drawGeometry(canvas: Canvas) {
        if (geometry.size < 2) return
        val path = Path()
        geometry.forEachIndexed { index, point ->
            val p = pixelToScreen(source.grid.pixel(point, zoom))
            if (index == 0) path.moveTo(p.x, p.y) else path.lineTo(p.x, p.y)
        }
        canvas.drawPath(path, routeUnderlayPaint)
        canvas.drawPath(path, routePaint)
        // The segment an insert would split, drawn on top and in a distinct colour.
        if (highlightSegment in 0 until geometry.size - 1) {
            val a = pixelToScreen(source.grid.pixel(geometry[highlightSegment], zoom))
            val b = pixelToScreen(source.grid.pixel(geometry[highlightSegment + 1], zoom))
            canvas.drawLine(a.x, a.y, b.x, b.y, highlightPaint)
        }
    }

    private fun drawWaypoints(canvas: Canvas) {
        for ((index, point) in waypoints.withIndex()) {
            val p = pixelToScreen(source.grid.pixel(point, zoom))
            val selected = index == selectedWaypoint
            val radius = dp(if (selected) SELECTED_RADIUS_DP else WAYPOINT_RADIUS_DP)
            canvas.drawCircle(p.x, p.y, radius, if (selected) selectedPaint else waypointPaint)
            canvas.drawCircle(p.x, p.y, radius, haloPaint)
        }
    }

    private fun drawLive(canvas: Canvas) {
        val point = livePoint ?: return
        val p = pixelToScreen(source.grid.pixel(point, zoom))
        val r = dp(LIVE_RADIUS_DP)
        canvas.drawCircle(p.x, p.y, r, livePaint)
        canvas.drawCircle(p.x, p.y, r, haloPaint)
    }

    /**
     * The fixed reticle at the exact centre of the view: a ring plus four crosshair arms.
     *
     * Stateless by design - it is always at (width/2, height/2), which is [centerPoint], so
     * panning the map moves the world under a stationary mark. Each element is stroked twice:
     * a wide white halo first (legible on any basemap), then the high-contrast colour.
     */
    private fun drawCrosshair(canvas: Canvas) {
        val cx = width / 2f
        val cy = height / 2f
        val r = dp(CROSSHAIR_RING_DP)
        val arm = dp(CROSSHAIR_ARM_DP)
        val gap = dp(CROSSHAIR_GAP_DP)
        canvas.drawCircle(cx, cy, r, crosshairHaloPaint)
        canvas.drawCircle(cx, cy, r, crosshairPaint)
        drawCrosshairArms(canvas, cx, cy, arm, gap, crosshairHaloPaint)
        drawCrosshairArms(canvas, cx, cy, arm, gap, crosshairPaint)
    }

    private fun drawCrosshairArms(canvas: Canvas, cx: Float, cy: Float, arm: Float, gap: Float, paint: Paint) {
        canvas.drawLine(cx - arm, cy, cx - gap, cy, paint)
        canvas.drawLine(cx + gap, cy, cx + arm, cy, paint)
        canvas.drawLine(cx, cy - arm, cx, cy - gap, paint)
        canvas.drawLine(cx, cy + gap, cx, cy + arm, paint)
    }

    /** Density-independent pixels to this view's pixels. */
    private fun dp(value: Float): Float = value * resources.displayMetrics.density

    // ---------------------------------------------------------------------
    // Camera
    // ---------------------------------------------------------------------

    /** Where the view is looking, as a WGS-84 coordinate; for a basemap switch. */
    fun centerPoint(): GeoPoint = source.grid.point(centerPixel, zoom)

    /** The point under the centre crosshair, as WGS-84: the same as [centerPoint]. */
    fun crosshairPoint(): GeoPoint = centerPoint()

    /** Centres the map on [point], leaving the zoom alone. */
    fun centerOn(point: GeoPoint) {
        centerPixel = source.grid.pixel(point, zoom)
        onCameraMoved?.invoke()
        invalidate()
    }

    /**
     * Zooms so that every one of [points] is on screen, then centres on their middle.
     *
     * Chosen by search rather than by a bounding-box formula: the three grids do not share a
     * metres-per-pixel function, and the search is over at most seventeen zooms.
     */
    fun fitRoute(points: List<GeoPoint>) {
        if (points.isEmpty()) return
        if (width == 0 || height == 0) {
            // No size yet, so no fit can be computed. The page calls this again from a
            // layout listener once the view has one.
            centerOn(points.first())
            return
        }
        var best = source.grid.minZoom
        for (z in source.grid.minZoom..source.grid.maxZoom) {
            val box = bounds(points, z)
            val fits = box.width <= width - FIT_PADDING * 2 && box.height <= height - FIT_PADDING * 2
            if (!fits) break
            best = z
        }
        zoom = best
        val box = bounds(points, zoom)
        centerPixel = PixelPoint(box.left + box.width / 2, box.top + box.height / 2)
        onCameraMoved?.invoke()
        invalidate()
    }

    private class Box(val left: Double, val top: Double, val width: Double, val height: Double)

    private fun bounds(points: List<GeoPoint>, zoom: Int): Box {
        var minX = Double.MAX_VALUE
        var maxX = -Double.MAX_VALUE
        var minY = Double.MAX_VALUE
        var maxY = -Double.MAX_VALUE
        for (point in points) {
            val px = source.grid.pixel(point, zoom)
            minX = min(minX, px.x)
            maxX = max(maxX, px.x)
            minY = min(minY, px.y)
            maxY = max(maxY, px.y)
        }
        return Box(minX, minY, maxX - minX, maxY - minY)
    }

    /** Where a grid pixel lands on screen, given the current camera. */
    private fun pixelToScreen(p: PixelPoint): PointF {
        val left = centerPixel.x - width / 2.0
        val top = centerPixel.y - height / 2.0
        return PointF((p.x - left).toFloat(), (p.y - top).toFloat())
    }

    private fun screenToPixel(x: Float, y: Float): PixelPoint {
        val left = centerPixel.x - width / 2.0
        val top = centerPixel.y - height / 2.0
        return PixelPoint(left + x, top + y)
    }

    private fun screenToGeo(x: Float, y: Float): GeoPoint =
        source.grid.point(screenToPixel(x, y), zoom)

    // ---------------------------------------------------------------------
    // Gestures
    // ---------------------------------------------------------------------

    private enum class Mode { IDLE, PAN, WAYPOINT, PINCH }

    private var mode = Mode.IDLE
    private var lastX = 0f
    private var lastY = 0f
    private var downX = 0f
    private var downY = 0f
    private var draggedWaypoint = -1
    private var movedFar = false
    /** The current press has actually moved the grabbed waypoint (so release is a drop, not a tap). */
    private var dragMoved = false
    /** The most recent geo point a drag produced, so a cancelled gesture can still commit it. */
    private var lastDragPoint: GeoPoint? = null
    private var longPressFired = false
    private var pinchStartSpan = 0f
    private var pinchStartZoom = 0

    /** Fires while the finger is down, so the lift that follows is not read as a tap. */
    private val longPress = Runnable {
        if (mode == Mode.PAN && !movedFar) {
            longPressFired = true
            performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
            onLongPress?.invoke(screenToGeo(downX, downY))
        }
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                // The page may sit in a scrollable parent; a map that hands its drags to it
                // would pan the screen instead of the map.
                parent?.requestDisallowInterceptTouchEvent(true)
                downX = event.x
                downY = event.y
                lastX = event.x
                lastY = event.y
                movedFar = false
                dragMoved = false
                lastDragPoint = null
                longPressFired = false
                // Any press on a point grabs and drags it: the crosshair editor trusts the undo
                // stack to cover a wrong drag, so requiring a prior tap to select first is gone.
                // The grab radius is tightened (16 dp, nearest only) so dense points stay sane.
                // While the page has "move the simulation" armed, dragging is off: a press then
                // means "put the subject here", which the tap path below still routes correctly.
                val near = if (waypointDragEnabled) waypointNear(event.x, event.y) else -1
                if (near >= 0) {
                    selectedWaypoint = near
                    draggedWaypoint = near
                    mode = Mode.WAYPOINT
                    onWaypointGrab?.invoke(near)
                } else {
                    draggedWaypoint = -1
                    mode = Mode.PAN
                }
                if (mode == Mode.PAN) postDelayed(longPress, LONG_PRESS_MS)
                return true
            }

            MotionEvent.ACTION_POINTER_DOWN -> {
                removeCallbacks(longPress)
                if (event.pointerCount >= 2) {
                    pinchStartSpan = span(event)
                    pinchStartZoom = zoom
                    mode = Mode.PINCH
                }
                return true
            }

            MotionEvent.ACTION_MOVE -> {
                if (mode == Mode.PINCH && event.pointerCount >= 2) {
                    val scale = span(event) / pinchStartSpan
                    if (scale > 0f && !scale.isNaN()) {
                        // Rounded, not truncated: a 1.9x pinch is zero steps when truncated.
                        val steps = kotlin.math.round(ln(scale.toDouble()) / LN_2).toInt()
                        val target = (pinchStartZoom + steps)
                            .coerceIn(source.grid.minZoom, source.grid.maxZoom)
                        if (target != zoom) {
                            // Zoom around the midpoint of the fingers, not the view centre,
                            // or the place being pinched slides off screen. The anchor is
                            // read in the old grid, before the zoom changes.
                            val focalX = (event.getX(0) + event.getX(1)) / 2f
                            val focalY = (event.getY(0) + event.getY(1)) / 2f
                            val anchor = source.grid.point(screenToPixel(focalX, focalY), zoom)
                            val screenFocal = PixelPoint(focalX.toDouble(), focalY.toDouble())
                            zoom = target
                            // Centre that puts the anchor back under the fingers.
                            val anchorPixel = source.grid.pixel(anchor, target)
                            centerPixel = PixelPoint(
                                anchorPixel.x - screenFocal.x + width / 2.0,
                                anchorPixel.y - screenFocal.y + height / 2.0,
                            )
                            pinchStartSpan = span(event)
                            pinchStartZoom = target
                            onCameraMoved?.invoke()
                            invalidate()
                        }
                    }
                    return true
                }
                if (mode == Mode.WAYPOINT && draggedWaypoint >= 0) {
                    dragMoved = true
                    val point = screenToGeo(event.x, event.y)
                    lastDragPoint = point
                    // Move the handle locally first: waiting for the page would make it lag
                    // a frame behind the finger at every step.
                    if (draggedWaypoint < waypoints.size) {
                        waypoints = waypoints.toMutableList().also { it[draggedWaypoint] = point }
                    }
                    onWaypointMoving?.invoke(draggedWaypoint, point)
                    invalidate()
                    return true
                }
                val dx = event.x - lastX
                val dy = event.y - lastY
                lastX = event.x
                lastY = event.y
                if (hypot(event.x - downX, event.y - downY) > dp(TOUCH_SLOP_DP)) {
                    movedFar = true
                    removeCallbacks(longPress)
                }
                centerPixel = PixelPoint(centerPixel.x - dx, centerPixel.y - dy)
                onCameraMoved?.invoke()
                invalidate()
                return true
            }

            MotionEvent.ACTION_POINTER_UP -> {
                // Lifting one finger of a pinch must not read as a tap.
                if (mode == Mode.PINCH) movedFar = true
                return true
            }

            MotionEvent.ACTION_UP -> {
                removeCallbacks(longPress)
                val wasWaypoint = mode == Mode.WAYPOINT
                val index = draggedWaypoint
                mode = Mode.IDLE
                draggedWaypoint = -1
                if (wasWaypoint && index >= 0) {
                    if (dragMoved) {
                        // The page has been following the drag; this hands it the final point
                        // and is what makes the change persist.
                        onWaypointDropped?.invoke(index, screenToGeo(event.x, event.y))
                    } else {
                        // A press that never moved is a plain tap: select or deselect, as before.
                        onWaypointTap?.invoke(index)
                    }
                    return true
                }
                if (movedFar || longPressFired) return true
                val hit = waypointNear(event.x, event.y)
                if (hit >= 0) onWaypointTap?.invoke(hit) else onTap?.invoke(screenToGeo(event.x, event.y))
                return true
            }

            MotionEvent.ACTION_CANCEL -> {
                removeCallbacks(longPress)
                // A cancelled drag (a parent stole the gesture) must still persist the point it
                // already moved, or the draft and the stack diverge from the map.
                if (mode == Mode.WAYPOINT && draggedWaypoint >= 0 && dragMoved) {
                    lastDragPoint?.let { onWaypointDropped?.invoke(draggedWaypoint, it) }
                }
                mode = Mode.IDLE
                draggedWaypoint = -1
                dragMoved = false
                lastDragPoint = null
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    override fun onDetachedFromWindow() {
        // A long press that is still pending would fire against a view the page has thrown
        // away, for example when the basemap is switched under the finger.
        removeCallbacks(longPress)
        removeCallbacks(retryRedraw)
        // The page builds a new view per basemap switch; without this each switch leaves
        // four idle fetch threads behind.
        tiles.close()
        super.onDetachedFromWindow()
    }

    /** The index of a waypoint under the finger, or -1. */
    private fun waypointNear(x: Float, y: Float): Int {
        var best = -1
        var bestDistance = dp(WAYPOINT_GRAB_DP)
        for ((index, point) in waypoints.withIndex()) {
            val p = pixelToScreen(source.grid.pixel(point, zoom))
            val d = hypot(p.x - x, p.y - y)
            if (d <= bestDistance) {
                bestDistance = d
                best = index
            }
        }
        return best
    }

    private fun span(event: MotionEvent): Float {
        if (event.pointerCount < 2) return 0f
        return hypot(event.getX(0) - event.getX(1), event.getY(0) - event.getY(1))
    }

    private companion object {
        const val TILE_SIZE = TileGrid.TILE_SIZE

        // 256x256 ARGB tiles are 256 KiB each, so this is a ~38 MiB ceiling.
        const val MAX_CACHED_TILES = 150
        const val FIT_PADDING = 48
        const val TOUCH_SLOP_DP = 4f
        const val LONG_PRESS_MS = 500L
        // Density-independent pixels, converted on use. Raw pixels were correct only on a
        // 1x screen; on a 3x phone a waypoint was a 3 dp dot with an 11 dp grab radius.
        const val WAYPOINT_RADIUS_DP = 3.5f
        const val SELECTED_RADIUS_DP = 5f
        const val LIVE_RADIUS_DP = 3f

        /**
         * The grab radius, in dp. Deliberately larger than the drawn size: a dot has to be
         * easier to hit than it looks, never harder. Tightened from 20 dp now that ANY point
         * can be grabbed - 16 dp keeps dense points from stealing each other's press.
         */
        const val WAYPOINT_GRAB_DP = 16f
        val LN_2 = ln(2.0)

        // The centre reticle: outer ring radius, half-length of each arm, and the clear gap
        // left at the very centre so the exact point stays visible.
        const val CROSSHAIR_RING_DP = 11f
        const val CROSSHAIR_ARM_DP = 16f
        const val CROSSHAIR_GAP_DP = 4f

        const val ROUTE_COLOR = 0xFF1E88E5.toInt()
        const val WAYPOINT_COLOR = 0xFF37474F.toInt()
        const val SELECTED_COLOR = 0xFFD81B60.toInt()
        const val LIVE_COLOR = 0xFFE53935.toInt()
        const val CROSSHAIR_COLOR = 0xFF00E5FF.toInt()
        const val HIGHLIGHT_COLOR = 0xFFFFC107.toInt()
        const val EMPTY_COLOR = 0xFFE8E8E8.toInt()
        const val BACKGROUND_COLOR = 0xFFF5F5F5.toInt()
    }
}

/**
 * Decoded tiles by URL, in memory only, capped at [capacity].
 *
 * Not persisted: a disk cache would be a record of every place the user has looked at, and
 * a tile cache buys nothing for the minute or two a route takes to build.
 */
private class TileCache(private val capacity: Int) {

    private val entries = object : LinkedHashMap<String, Bitmap>(capacity, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Bitmap>): Boolean =
            size > capacity
    }

    /** URLs currently being fetched, so a tile is never requested twice at once. */
    private val inFlight = HashSet<String>()

    /**
     * When each failed URL was last attempted.
     *
     * Without this, a tile the service refuses is asked for again on the very next frame:
     * a draw runs sixty times a second, so one bad tile becomes sixty requests a second
     * until the user pans away. A failure is remembered for a while and then forgotten, so
     * a temporary outage still recovers on its own.
     */
    private val failedAt = HashMap<String, Long>()

    private val workers = Executors.newFixedThreadPool(FETCH_THREADS)

    /** The tile if it is already decoded and in memory. */
    fun bitmap(
        x: Int,
        y: Int,
        zoom: Int,
        url: (Int, Int, Int) -> String?,
    ): Bitmap? {
        val key = url(x, y, zoom) ?: return null
        return synchronized(entries) { entries[key] }
    }

    /** Starts a fetch unless the tile is cached, already on its way, or recently failed. */
    fun request(
        x: Int,
        y: Int,
        zoom: Int,
        url: (Int, Int, Int) -> String?,
        onLoaded: () -> Unit,
        onFailed: () -> Unit,
    ) {
        if (workers.isShutdown) return
        val key = url(x, y, zoom) ?: return
        val now = System.currentTimeMillis()
        synchronized(failedAt) {
            val at = failedAt[key]
            if (at != null) {
                if (now - at < RETRY_AFTER_MS) return
                failedAt.remove(key)
            }
        }
        synchronized(inFlight) {
            if (!inFlight.add(key)) return
        }
        workers.execute {
            try {
                val bytes = Http.getBytes(key)
                val bitmap = bytes?.let { BitmapFactory.decodeByteArray(it, 0, it.size) }
                if (bitmap != null) {
                    synchronized(entries) { entries[key] = bitmap }
                    onLoaded()
                } else {
                    // A missing tile is not an error worth a stack trace: a zoom level the
                    // source does not serve, or a transient failure.
                    Log.d(TAG, "tile unavailable: $key")
                    synchronized(failedAt) { failedAt[key] = System.currentTimeMillis() }
                    onFailed()
                }
            } catch (t: Throwable) {
                Log.w(TAG, "tile failed: $key", t)
                synchronized(failedAt) { failedAt[key] = System.currentTimeMillis() }
                onFailed()
            } finally {
                synchronized(inFlight) { inFlight.remove(key) }
            }
        }
    }

    /** Stops the workers; called when the view is thrown away, since nothing can use it then. */
    fun close() {
        workers.shutdownNow()
    }

    companion object {
        const val FETCH_THREADS = 4
        const val TAG = "Pacer"

        /** How long a tile that failed is left alone before it is tried again. */
        const val RETRY_AFTER_MS = 15_000L
    }
}
