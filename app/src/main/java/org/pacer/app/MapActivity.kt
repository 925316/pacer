package org.pacer.app

import android.app.Activity
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import org.pacer.motion.GeoMath
import org.pacer.motion.GeoPoint
import org.pacer.motion.MapDefaults
import org.pacer.motion.MotionOwner
import org.pacer.motion.RouteDraft
import java.util.Locale
import kotlin.math.roundToInt

/**
 * What the map's move control can do with the run that is stored.
 *
 * A route owns its position, so moving it would only change an anchor nothing reads; a plan
 * can be moved because moving re-anchors the clock and the plan continues from the new
 * point. Kept as a pure decision so the button and the tap cannot disagree about the rule.
 */
internal enum class MoveVerdict { ALLOWED, ROUTE_OWNS_POSITION, NO_RUN }

internal fun moveVerdict(owner: MotionOwner): MoveVerdict = when (owner) {
    MotionOwner.PLAN, MotionOwner.HAND -> MoveVerdict.ALLOWED
    MotionOwner.ROUTE, MotionOwner.ROUTE_PAUSED -> MoveVerdict.ROUTE_OWNS_POSITION
    MotionOwner.NONE -> MoveVerdict.NO_RUN
}

/**
 * The operation page: a map, the waypoints placed on it, and the run's own controls.
 *
 * A route is made by dragging the map, tapping to append and dragging a handle to move one;
 * a coordinate box jumps the map to a pasted point, but there is no place-name search or road
 * routing, each of which needs a key or a network dependency.
 *
 * The live marker is derived from the same stored run the hook reads, not read back from the
 * module, so the map cannot drift from what the target app is told.
 */
class MapActivity : Activity() {

    private lateinit var store: RouteStore
    private lateinit var draft: RouteDraft
    private lateinit var settings: AppSettings
    private lateinit var strings: Strings

    private lateinit var info: TextView
    private lateinit var mapHolder: LinearLayout
    private lateinit var styleRow: LinearLayout
    private lateinit var layerRow: LinearLayout

    /** Deletes the tail waypoint; disabled while there is none to delete. */
    private lateinit var deleteLastButton: Button

    /**
     * Arms the next tap as "put the subject here" instead of "add a waypoint".
     *
     * The map used to move a running simulation on a 500 ms long press, with no gesture in
     * the hint and no confirmation: holding the map still while aiming teleported the
     * position the target app was reporting. Moving is a button now, so the one gesture
     * that changes where the phone says it is has a name on screen before it happens.
     */
    private lateinit var moveButton: Button

    /** True while the next tap on the map places the subject instead of a waypoint. */
    private var moveArmed = false

    private var style: MapStyle = MapStyle.DEFAULT
    private var layer: MapLayer = MapLayer.ROAD
    private var map: TileMapView? = null

    /** Enabled only while a waypoint is selected. */
    private lateinit var removeButton: Button

    /**
     * The waypoint last tapped, or -1.
     *
     * An index rather than a point, so a drag cannot leave the selection naming coordinates
     * that no longer exist.
     */
    private var selectedWaypoint = -1

    /**
     * A transient line above the state line.
     *
     * Separate from the state line because [updateInfo] runs once a second and would erase a
     * message before it could be read.
     */
    private var notice: String? = null

    private fun setNotice(text: String?) {
        notice = text
        updateInfo()
    }

    /** Drives the live marker, and only while this page is visible. */
    private val handler = Handler(Looper.getMainLooper())

    /**
     * Set between onResume and onPause. The tick clears its own re-post from this rather
     * than relying on removeCallbacks alone: a tick already running when the page is
     * paused would otherwise schedule the next one afterwards.
     */
    private var polling = false

    private val liveTick = object : Runnable {
        override fun run() {
            try {
                updateLivePosition()
                // The state line follows the stored run, not the last tap: a run can be
                // stopped from the other page, and a line that kept saying "Running"
                // would be the very kind of stale status this page exists to avoid.
                updateInfo()
            } catch (_: Throwable) {
            } finally {
                if (polling) handler.postDelayed(this, LIVE_POLL_MS)
            }
        }
    }

    /**
     * The stored run's position, shared with anything else that has to know where the
     * subject is. One instance per poller: it caches the lap it last built.
     */
    private val subject = LiveSubject()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Skin.applyWindow(this)
        store = RouteStore(this)
        draft = store.load()
        settings = AppSettings(this)
        strings = stringsFor(settings.language)
        style = store.mapStyle() ?: MapStyle.DEFAULT
        // A stored layer that the stored source cannot draw (satellite on Baidu) falls back
        // to roads rather than putting the page on a layer it will never show.
        layer = store.mapLayer()?.takeIf { style.supports(it) } ?: style.layers.first()
        PacerConfigClient.init()

        val column = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Skin.BG)
            setPadding(24, 16, 24, 16)
            // Edge-to-edge on API 35: the map would otherwise run under the status bar.
            fitsSystemWindows = true
        }

        info = TextView(this).apply { textSize = 14f }
        column.addView(buildTitleRow())
        column.addView(info)

        // Everything editable lives in this shelf, which is added BELOW the map and scrolls.
        // The map then owns the majority of the height and a long control set can never crush
        // it to a sliver on a small phone - the core complaint this fixes.
        val controls = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }

        // Basemaps are a row of buttons rather than a spinner: a tap is faster than opening a
        // list to pick one. Put in a horizontal scroller so five labels cannot overflow a narrow
        // phone - the row scrolls instead of clipping the last source.
        styleRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        controls.addView(
            android.widget.HorizontalScrollView(this).apply {
                isHorizontalScrollBarEnabled = false
                addView(styleRow)
            },
        )

        // Road / satellite / hybrid, for the sources that have them.
        layerRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        controls.addView(layerRow)

        val editRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        // Named for what it does. It was called "Undo", which promised to reverse the last
        // action and delivered "drop the tail point" - after a wrong drag that lost a point
        // instead of restoring one.
        deleteLastButton = editButton(strings.deleteLastPoint) { deleteLastWaypoint() }
        editRow.addView(deleteLastButton)
        editRow.addView(editButton(strings.clear) { clearDraftRoute() })
        removeButton = editButton(strings.remove) { removeSelectedWaypoint() }
        removeButton.isEnabled = false
        editRow.addView(removeButton)
        controls.addView(editRow)

        // The sample route belongs here rather than on the route page: it is a way to put
        // points down, which is what this page does.
        val sampleRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        sampleRow.addView(button(strings.loadSample) {
            editDraft {
                draft.clear()
                SAMPLE_ROUTE.forEach { draft.add(it) }
            }
        })
        controls.addView(sampleRow)

        val viewRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        viewRow.addView(button(strings.fit) { fitRoute() })
        viewRow.addView(button(strings.centre) { centreOnSubject() })
        controls.addView(viewRow)

        // Jump straight to a place by pasting coordinates or a shared map link. Panning from
        // the last point by hand to a specific track is the slowest part of picking a route;
        // this centres the map on the spot first, so subsequent taps land where intended.
        val jumpRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val jumpInput = android.widget.EditText(this).apply {
            hint = strings.jumpHint
            setSingleLine(true)
            textSize = 16f
            minimumHeight = dp(MIN_TOUCH_DP)
        }
        jumpRow.addView(
            jumpInput,
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f),
        )
        jumpRow.addView(button(strings.jumpGo) {
            val point = parseCoordinate(jumpInput.text.toString())
            if (point == null) {
                setNotice(strings.jumpBad)
            } else {
                map?.centerOn(point)
                setNotice(String.format(Locale.US, strings.jumpOk, point.lat, point.lon))
            }
        })
        controls.addView(jumpRow)

        // Moving the subject is its own control, not a press-and-hold on the map. The map's
        // one tap already means "add a waypoint", so a second meaning for a held finger was
        // both undocumented and unconfirmed; this one says what it will do, and the tap it
        // arms happens after that sentence is on screen.
        moveButton = button(strings.moveSimulationHere) { toggleMoveArmed() }
        controls.addView(
            moveButton,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ),
        )

        // The map is added FIRST after the header and takes the majority of the height (with a
        // floor), then the scrollable control shelf fills what is left. This is the whole point
        // of the page, so it must never be the thing that gets squeezed.
        mapHolder = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            minimumHeight = dp(MAP_MIN_HEIGHT_DP)
        }
        column.addView(
            mapHolder,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, MAP_WEIGHT),
        )
        column.addView(
            android.widget.ScrollView(this).apply { addView(controls) },
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, CONTROLS_WEIGHT),
        )

        // NO START, STOP, PAUSE, SPEED OR LOOP HERE.
        //
        // This page places points; the control page starts the run. Offering the same
        // actions in two places would let one run be started from either and let the speed
        // shown here disagree with the speed actually used. One action, one home.
        setContentView(column)

        buildStyleRow()
        buildLayerRow()
        installMap()

        render()
        // A route that came back from the last session is fitted once the view has a size;
        // otherwise the page opens looking at one arbitrary waypoint.
        if (draft.size >= 2) {
            mapHolder.post { if (!isFinishing && !isDestroyed) fitRoute() }
        }
        PacerConfigClient.onReady { runOnUiThread { updateInfo() } }
    }

    /**
     * Creates the map for the chosen basemap, or replaces the current one.
     *
     * The camera is carried across a switch: the user picked a place, not a projection.
     */
    private fun installMap() {
        val previous = map
        val center = previous?.let { holder ->
            // Recover the centre by asking the current grid where the middle of the view is.
            holder.centerPoint()
        }
        val created = TileMapView(
            this,
            TileMapView.TileSource(
                label = "${style.label} ${layer.label}",
                grid = style.grid,
                url = { x, y, z -> style.url(x, y, z, layer) },
                overlay = { x, y, z -> style.overlay(x, y, z, layer) },
            ),
            initialCenter = center ?: draft.points.lastOrNull() ?: MapDefaults.CENTER,
            initialZoom = previous?.zoom ?: MapDefaults.ZOOM,
        )
        created.onTap = { point ->
            if (moveArmed) moveSubjectTo(point) else editDraft { draft.add(point) }
        }
        created.onWaypointTap = { index ->
            // Armed, the map means one thing everywhere: a dot is a place too, and treating
            // the tap as a selection would leave the arming silently still waiting.
            if (moveArmed) {
                draft.points.getOrNull(index)?.let { moveSubjectTo(it) }
            } else {
                selectWaypoint(index)
            }
        }
        // Holding the map no longer moves the subject. The callback stays set because the
        // view still buzzes on a hold (and swallows the release that follows), and a haptic
        // with no consequence is worse than one that names the control that replaced it.
        // It deliberately changes no state; armed, it repeats the instruction it interrupted.
        created.onLongPress = {
            setNotice(if (moveArmed) strings.moveArmedHint else strings.longPressNoMove)
        }
        created.onWaypointMoving = { index, point ->
            // Nothing saved here: a save per motion event would write prefs hundreds of
            // times a second. The drop is the moment the route changed.
            if (index < draft.size) {
                draft.replaceAt(index, point)
                created.setRoute(draft.points.toList(), draft.points.toList())
                updateInfo()
            }
        }
        created.onWaypointDropped = { index, point ->
            // Forced: the drag has been writing the draft all along so the map and the
            // length follow the finger, so the draft already holds this point and a
            // difference check would find nothing to save. The drop is what makes it real.
            editDraft(force = true) { if (index < draft.size) draft.replaceAt(index, point) }
        }
        created.setRoute(draft.points.toList(), draft.points.toList())
        mapHolder.removeAllViews()
        mapHolder.addView(
            created,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.MATCH_PARENT,
            ),
        )
        map = created
        updateStyleButtons()
        updateLayerButtons()
    }

    /**
     * Reads a "lat, lng" pair out of an arbitrary string (a coordinate, or a shared map link).
     *
     * Links carry the numbers in a field whose name differs by site, so rather than parse a
     * URL grammar this pulls the first two decimal numbers and decides order by range: a value
     * beyond +/-90 cannot be a latitude, so the pair is (lng, lat). Anything it cannot turn
     * into a valid WGS-84 point returns null and the page says so, instead of jumping wrongly.
     */
    private fun parseCoordinate(input: String): GeoPoint? {
        val m = Regex("(-?\\d{1,3}(?:\\.\\d+)?)\\s*[,，/ ]\\s*(-?\\d{1,3}(?:\\.\\d+)?)")
            .find(input) ?: return null
        var a = m.groupValues[1].toDoubleOrNull() ?: return null
        var b = m.groupValues[2].toDoubleOrNull() ?: return null
        if (kotlin.math.abs(a) > 90.0 && kotlin.math.abs(b) <= 90.0) {
            val t = a
            a = b
            b = t
        }
        if (kotlin.math.abs(a) > 90.0 || kotlin.math.abs(b) > 180.0) return null
        return GeoPoint(a, b)
    }

    private fun buildStyleRow() {
        for (candidate in MapStyle.entries) {
            styleRow.addView(button(candidate.label) {
                if (candidate == style) return@button
                style = candidate
                store.saveMapStyle(candidate)
                // The new source may not draw the layer that was on screen. Saying so beats
                // leaving a Satellite button lit over a road map.
                val dropped = layer.takeIf { !style.supports(it) }
                if (dropped != null) {
                    layer = style.layers.first()
                    store.saveMapLayer(layer)
                }
                buildLayerRow()
                installMap()
                render()
                if (dropped != null) {
                    setNotice(
                        String.format(
                            Locale.US,
                            strings.noTilesForLayer,
                            style.label,
                            dropped.label.lowercase(),
                        ),
                    )
                }
            })
        }
    }

    private fun updateStyleButtons() {
        for (i in 0 until styleRow.childCount) {
            val b = styleRow.getChildAt(i) as? Button ?: continue
            val candidate = MapStyle.entries.getOrNull(i) ?: continue
            // The active one is disabled: a button that does nothing when tapped should look
            // like it does nothing.
            b.isEnabled = candidate != style
            b.alpha = if (candidate == style) 0.5f else 1f
        }
    }

    /**
     * Rebuilds the layer buttons for the current source.
     *
     * Rebuilt rather than disabled in place: the set differs by source, so a dead Satellite
     * button would promise a layer no tap can reach.
     */
    private fun buildLayerRow() {
        layerRow.removeAllViews()
        layerRow.visibility = if (style.layers.size > 1) View.VISIBLE else View.GONE
        for (candidate in style.layers) {
            val b = button(candidate.label) {
                if (candidate == layer) return@button
                layer = candidate
                store.saveMapLayer(candidate)
                installMap()
                render()
            }
            // Equal shares: the labels are long enough to push a third button off screen.
            b.textSize = 12f
            layerRow.addView(
                b,
                LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f),
            )
        }
        updateLayerButtons()
    }

    private fun updateLayerButtons() {
        for (i in 0 until layerRow.childCount) {
            val b = layerRow.getChildAt(i) as? Button ?: continue
            val candidate = style.layers.getOrNull(i) ?: continue
            b.isEnabled = candidate != layer
            b.alpha = if (candidate == layer) 0.5f else 1f
        }
    }

    override fun onResume() {
        super.onResume()
        // An arming from before the trip to another screen would make the first tap after
        // returning mean "move the subject" instead of "add a waypoint", and the sentence
        // that explained the arming is no longer on screen either.
        if (moveArmed) {
            setMoveArmed(false)
            setNotice(null)
        }
        // Reload in case another screen changed the draft while we were away.
        draft = store.load()
        // A waypoint index from before the reload no longer names the same point when the
        // other screen removed or reordered one; a stale Remove button would delete the
        // wrong waypoint.
        clearSelection()
        render()
        // The marker is only worth computing while this page is in front of the user; a
        // tick left running behind another screen burns a full run's rebuild for nothing.
        polling = true
        handler.removeCallbacks(liveTick)
        handler.postDelayed(liveTick, LIVE_POLL_MS)
    }

    override fun onPause() {
        polling = false
        handler.removeCallbacks(liveTick)
        super.onPause()
    }

    override fun onDestroy() {
        polling = false
        handler.removeCallbacks(liveTick)
        super.onDestroy()
    }

    /**
     * Every edit to the draft goes through here.
     *
     * One place, because saving and redrawing must happen together: a saved draft the map has
     * not drawn is invisible, and a drawn route the other screen cannot read is worse.
     *
     * [force] saves even when the JSON is unchanged, for a caller that has already mutated
     * the draft in place and now only wants it written.
     */
    private fun editDraft(force: Boolean = false, change: () -> Unit) {
        val before = draft.toJson()
        change()
        if (!force && draft.toJson() == before) return
        // An index read before the edit may now name a different point.
        clearSelection()
        store.save(draft)
        render()
    }

    private fun render() {
        val geometry = draft.points.toList()
        map?.setRoute(geometry, geometry)
        // A control that would do nothing must look like it does nothing; the same rule the
        // map-style buttons follow.
        deleteLastButton.isEnabled = geometry.isNotEmpty()
        updateInfo()
        updateLivePosition()
    }

    // ---------------------------------------------------------------------
    // Waypoint selection
    // ---------------------------------------------------------------------

    /**
     * Selects or deselects a waypoint, as the first half of "remove this one".
     *
     * A second tap deselects, so a mis-tap cannot cost the point.
     */
    private fun selectWaypoint(index: Int) {
        if (index == selectedWaypoint) {
            clearSelection()
            map?.setSelectedWaypoint(null)
            return
        }
        selectedWaypoint = index
        removeButton.isEnabled = true
        map?.setSelectedWaypoint(index)
        setNotice(
            String.format(
                Locale.US,
                strings.waypointSelected,
                index + 1,
                draft.size,
            ),
        )
    }

    private fun clearSelection() {
        selectedWaypoint = -1
        removeButton.isEnabled = false
        map?.setSelectedWaypoint(null)
    }

    /**
     * Clears every waypoint, asking first when there is more than a stray point to lose.
     *
     * Moved here from the route page, which had its own copy: clearing is an edit to the
     * points, and this page is where the points are.
     */
    private fun clearDraftRoute() {
        if (draft.size < 2) {
            editDraft { draft.clear() }
            return
        }
        android.app.AlertDialog.Builder(this)
            .setTitle(strings.clearRouteTitle)
            .setMessage(String.format(Locale.US, strings.clearRouteMessage, draft.size))
            .setPositiveButton(strings.clear) { _, _ -> editDraft { draft.clear() } }
            .setNegativeButton(strings.cancel, null)
            .show()
    }

    private fun removeSelectedWaypoint() {
        val index = selectedWaypoint
        if (index < 0 || index >= draft.size) return
        clearSelection()
        editDraft { draft.removeAt(index) }
    }

    /**
     * Drops the last placed waypoint.
     *
     * The edit row's first control is named after this action rather than after "undo":
     * the draft has no history, so it can only remove from the tail, and a label that
     * promised to reverse a drag would be wrong in exactly the case users try it.
     */
    private fun deleteLastWaypoint() {
        if (draft.size <= 0) return
        editDraft { draft.removeAt(draft.size - 1) }
    }

    // ---------------------------------------------------------------------
    // Map commands
    // ---------------------------------------------------------------------

    private fun fitRoute() {
        val points = draft.points.toList()
        if (points.isEmpty()) {
            setNotice(strings.nothingToCentre)
            return
        }
        map?.fitRoute(points)
    }

    /** Centres on the subject, or on the last waypoint when nothing is running. */
    private fun centreOnSubject() {
        val map = this.map ?: return
        val stored = PacerConfigClient.stored()
        val subject = if (stored != null && stored.active) livePoint(stored) else null
        val target = subject ?: draft.points.lastOrNull()
        if (target == null) {
            setNotice(strings.nothingToCentre)
            return
        }
        map.centerOn(target)
        setNotice(
            if (subject != null) {
                String.format(Locale.US, strings.centredOnSubject, target.lat, target.lon)
            } else {
                strings.centredOnLast
            },
        )
    }

    /**
     * Arms the map for one tap that moves the subject, or cancels that arming.
     */
    private fun toggleMoveArmed() {
        if (moveArmed) {
            setMoveArmed(false)
            setNotice(null)
            return
        }
        // Refused up front rather than armed and then refused on the tap: a button that turns
        // into "tap the map" and then answers "this run follows a route" has wasted the tap
        // and taught the user that the control is unreliable.
        when (moveVerdict(PacerConfigClient.owner())) {
            MoveVerdict.ROUTE_OWNS_POSITION -> setNotice(strings.routeCannotMove)
            MoveVerdict.NO_RUN -> setNotice(strings.moveNeedsRun)
            MoveVerdict.ALLOWED -> {
                setMoveArmed(true)
                setNotice(strings.moveArmedHint)
            }
        }
    }

    /** One label for the button and one sentence for the state line, from one flag. */
    private fun setMoveArmed(armed: Boolean) {
        moveArmed = armed
        if (::moveButton.isInitialized) {
            // Armed, the button is the way out: it says so, and the tap target that would
            // otherwise add a waypoint is a way to change one's mind, not a trap.
            moveButton.text = if (armed) strings.moveSimulationCancel else strings.moveSimulationHere
        }
    }

    /**
     * Moves a running straight-line simulation to the point under the tap.
     *
     * A route run is refused: its position comes from its geometry, so moving the anchor
     * would change nothing. The refusal names the waypoints as the next step, because the
     * user asked to change where the subject is and the route is what decides that.
     */
    private fun moveSubjectTo(point: GeoPoint) {
        setMoveArmed(false)
        // The run can end between arming and the tap, and a stored position with no run
        // behind it would leave the target app reading a place nobody is simulating.
        when (moveVerdict(PacerConfigClient.owner())) {
            MoveVerdict.ROUTE_OWNS_POSITION -> {
                setNotice(strings.routeCannotMove)
                return
            }
            MoveVerdict.NO_RUN -> {
                setNotice(strings.moveNeedsRun)
                return
            }
            MoveVerdict.ALLOWED -> Unit
        }
        PacerConfigClient.teleport(point.lat, point.lon)
        setNotice(
            String.format(Locale.US, strings.movedTo, point.lat, point.lon),
        )
        updateLivePosition()
    }

    // ---------------------------------------------------------------------
    // Live position
    // ---------------------------------------------------------------------

    /** Moves the live marker to the position the simulation is reporting now. */
    private fun updateLivePosition() {
        val map = this.map ?: return
        val stored = PacerConfigClient.stored()
        if (stored == null || !stored.active) {
            map.setLive(null)
            return
        }
        map.setLive(livePoint(stored))
    }
    /** Where the subject is, from the stored run: route passes, or the straight line. */
    private fun livePoint(stored: PacerConfigClient.Stored): GeoPoint? = subject.point(stored)

    private fun updateInfo() {
        val stored = PacerConfigClient.stored()
        // The marker walks a route; the line above it has to describe the same point, or the
        // page shows the run's start while the dot is elsewhere. The stored lat/lon is only
        // the anchor a straight run was launched from.
        val live = stored?.let { livePoint(it) }
        val point = live ?: stored?.let { GeoPoint(it.lat, it.lon) }
        val state = when {
            stored == null -> strings.statusIdle
            !stored.active -> strings.statusConfigIdle
            stored.routePaused -> "${strings.statusPaused}  ${formatPoint(point)}"
            else -> "${strings.statusRunning}  ${formatPoint(point)}"
        }
        info.text = buildString {
            val n = notice
            if (n != null) {
                appendLine(n)
            }
            append(state)
            append('\n')
            appendLine(strings.mapGestureHint)
            append(
                String.format(
                    Locale.US,
                    strings.mapRouteSummary,
                    draft.size,
                    if (draft.size < 2) "-" else String.format(Locale.US, "%.0f m", lengthOf(draft.points)),
                    style.label + " " + layer.label.lowercase(),
                ),
            )
        }
    }

    private fun formatPoint(point: GeoPoint?): String =
        if (point == null) "-" else String.format(Locale.US, "%.5f, %.5f", point.lat, point.lon)

    /** Total length of the waypoints, for the info line. */
    private fun lengthOf(points: List<GeoPoint>): Double {
        var total = 0.0
        for (i in 1 until points.size) total += GeoMath.haversine(points[i - 1], points[i])
        return total
    }

    /**
     * The page's own heading, and the only way out of it.
     *
     * The activity runs under a NoActionBar theme like the rest of the app, so the system
     * draws no title and no up arrow: without this row the page looks like a different app
     * and leaving it means knowing that the system back gesture exists.
     *
     * No separate "Done": it would call [finish] exactly like the back control, and two
     * controls for one outcome only make the user pick.
     */
    private fun buildTitleRow(): LinearLayout {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(TITLE_ROW_MIN_HEIGHT_DP)
        }
        row.addView(
            button(strings.mapBack) { finish() }.apply {
                minimumHeight = dp(TITLE_ROW_MIN_HEIGHT_DP)
            },
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ),
        )
        // Left-aligned beside the back control: centred in what the back control leaves, the
        // title would sit off the screen's middle by half that control's width.
        row.addView(
            titleView(strings.mapTitle).apply {
                gravity = Gravity.START or Gravity.CENTER_VERTICAL
                setPadding(dp(TITLE_GAP_DP), 0, 0, 0)
            },
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f),
        )
        return row
    }

    private fun button(label: String, onClick: () -> Unit): Button =
        Button(this).apply {
            text = label
            isAllCaps = false
            textSize = 15f
            setTextColor(Skin.TEXT)
            // Comfortable touch target: the default buttons were fiddly to hit on a small
            // phone. 48 dp is the platform minimum for a target you tap without aiming.
            minimumHeight = dp(MIN_TOUCH_DP)
            background = Skin.rounded(this@MapActivity, Skin.SURFACE, 12, 1, Skin.BORDER)
            setPadding(dp(12), dp(6), dp(12), dp(6))
            setOnClickListener { onClick() }
        }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).roundToInt()

    /**
     * An equal-share button for the edit row.
     *
     * The row carries three controls, and the honest "Delete last point" label is long
     * enough to push the third one off a phone screen under the default sizing. Same
     * treatment the layer row already uses.
     */
    private fun editButton(label: String, onClick: () -> Unit): Button =
        button(label, onClick).apply {
            textSize = 13f
            layoutParams = LinearLayout.LayoutParams(
                0,
                LinearLayout.LayoutParams.WRAP_CONTENT,
                1f,
            )
        }

    private companion object {
        /** How often the live marker is moved; the simulation advances in seconds. */
        const val LIVE_POLL_MS = 1000L

        /** The title row's tap targets are at least this tall, as the platform guidance asks. */
        const val TITLE_ROW_MIN_HEIGHT_DP = 48

        /** Minimum height of any tappable control: the platform's 48 dp touch-target floor. */
        const val MIN_TOUCH_DP = 48

        /** The map never gets shorter than this, however many controls there are. */
        const val MAP_MIN_HEIGHT_DP = 220

        /** Share of the stretchy space the map takes versus the control shelf (1.7 : 1). */
        const val MAP_WEIGHT = 1.7f
        const val CONTROLS_WEIGHT = 1.0f

        /** Space between the back control and the heading beside it. */
        const val TITLE_GAP_DP = 12

        /**
         * A sample loop in Urumqi, the same place the map opens on.
         *
         * Somewhere almost no user is, so it cannot be mistaken for their own position.
         * Inside China because AMap and Baidu serve blank tiles outside it. Lives here now
         * that the button that uses it is on this page.
         */
        val SAMPLE_ROUTE: List<GeoPoint> = listOf(
            GeoPoint(43.8240, 87.6140),
            GeoPoint(43.8252, 87.6152),
            GeoPoint(43.8264, 87.6166),
            GeoPoint(43.8276, 87.6182),
            GeoPoint(43.8268, 87.6198),
            GeoPoint(43.8250, 87.6188),
        )
    }
}
