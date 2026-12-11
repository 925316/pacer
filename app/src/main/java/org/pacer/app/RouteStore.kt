package org.pacer.app

import android.content.Context
import android.net.Uri
import org.pacer.motion.GeoPoint
import org.pacer.motion.RouteDraft
import org.pacer.motion.SavedRoutes

/**
 * Keeps the in-progress route across launches, and which basemap is being drawn.
 *
 * The draft is the handful of waypoints the user tapped on the map; it is the only thing
 * that describes a route, and [RouteDraft.toJson] is the wire format the module also reads.
 * There is no second layer any more: road routing is gone with the routing service, so the
 * waypoints ARE the geometry, and what the map draws is exactly what will be simulated.
 */
class RouteStore(context: Context) {

    private val prefs = context.getSharedPreferences("pacer_routes", Context.MODE_PRIVATE)

    fun load(): RouteDraft =
        RouteDraft.parse(prefs.getString(KEY_DRAFT, "") ?: "")

    fun save(draft: RouteDraft) {
        prefs.edit().putString(KEY_DRAFT, draft.toJson()).apply()
    }

    /** The basemap last chosen, or null when the user has never chosen one. */
    fun mapStyle(): MapStyle? =
        MapStyle.byName(prefs.getString(KEY_MAP, "") ?: "")

    fun saveMapStyle(style: MapStyle) {
        prefs.edit().putString(KEY_MAP, style.name).apply()
    }

    /** The layer last chosen, or null when the user has never chosen one. */
    fun mapLayer(): MapLayer? =
        prefs.getString(KEY_LAYER, "")?.let { name ->
            MapLayer.entries.firstOrNull { it.name.equals(name, ignoreCase = true) }
        }

    fun saveMapLayer(layer: MapLayer) {
        prefs.edit().putString(KEY_LAYER, layer.name).apply()
    }

    /**
     * The folder the user granted (via SAF) for route import, or null.
     *
     * A persisted tree URI is the only way to read files another app dropped into Download
     * on Android 11+ without all-files access or root: MediaStore only shows our own files.
     * Once granted, the scanner lists this folder on every launch, so imports are automatic.
     */
    fun routeFolderUri(): Uri? =
        (prefs.getString(KEY_FOLDER_URI, "") ?: "").takeIf { it.isNotEmpty() }
            ?.let { runCatching { Uri.parse(it) }.getOrNull() }

    fun saveRouteFolderUri(uri: Uri?) {
        prefs.edit().putString(KEY_FOLDER_URI, uri?.toString() ?: "").apply()
    }

    /**
     * The geometry a run follows: the draft's own points.
     *
     * A method rather than handing the list out from the page, so both screens keep asking
     * one object what a route is. Copied, because the map keeps what it is given and a live
     * view over the editable waypoints would change underneath it.
     */
    fun geometry(draft: RouteDraft): List<GeoPoint> = draft.points.toList()

    /**
     * The named routes, loaded on demand.
     *
     * Kept separate from the draft: the draft is what is being edited and the named list
     * is what has been kept. Reading is cheap (one preference, a few dozen entries), so
     * there is no cache to invalidate when the other screen saves something.
     */
    fun savedRoutes(): SavedRoutes = SavedRoutes.parse(rawSavedRoutes())

    /** The raw stored route JSON, so a caller can tell a corrupt store from an empty one. */
    fun rawSavedRoutes(): String = prefs.getString(KEY_SAVED, "") ?: ""

    /**
     * True when the stored list exists but decodes to nothing.
     *
     * [SavedRoutes.parse] is deliberately tolerant - any unreadable byte becomes an empty
     * list - so without this check a corrupt store looks exactly like "no routes yet", and
     * the next save would overwrite it with a single route, losing the rest. A blank value or
     * `[]` is genuinely empty; anything else that parses to zero entries is unreadable.
     */
    fun savedRoutesCorrupted(): Boolean {
        val raw = rawSavedRoutes()
        if (raw.isBlank() || raw.trim() == "[]") return false
        return SavedRoutes.parse(raw).size == 0
    }

    fun saveNamedRoutes(routes: SavedRoutes) {
        // Keep the original bytes before overwriting a store this app could not read: the
        // first save/import after a corrupt upgrade would otherwise silently destroy every
        // named route. The backup lives under its own key, so it is preserved, not shown.
        if (savedRoutesCorrupted()) {
            prefs.edit()
                .putString(KEY_SAVED_BACKUP, rawSavedRoutes())
                .putString(KEY_SAVED, routes.toJson())
                .apply()
        } else {
            prefs.edit().putString(KEY_SAVED, routes.toJson()).apply()
        }
    }

    private companion object {
        const val KEY_DRAFT = "draft"
        const val KEY_MAP = "map_style"
        const val KEY_LAYER = "map_layer"

        /** Persisted SAF tree URI for the route-import folder. */
        const val KEY_FOLDER_URI = "route_folder_uri"

        /** The named-route list; separate from the draft on purpose. */
        const val KEY_SAVED = "saved_routes"

        /** Where a corrupt saved-route store is kept before it is ever overwritten. */
        const val KEY_SAVED_BACKUP = "saved_routes_backup"
    }
}
