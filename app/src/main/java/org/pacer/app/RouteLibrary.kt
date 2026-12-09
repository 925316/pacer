package org.pacer.app

import android.content.ContentUris
import android.content.Context
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import org.pacer.motion.GeoPoint
import org.pacer.motion.RouteJson
import java.io.File

/**
 * Reads route files back from the shared Download/Pacer folder.
 *
 * [RouteExport] writes routes out so they can be backed up or moved, but until now there was
 * no way back: the app's saved list lived only in its private preferences, so a route the user
 * exported (or copied in by hand) never reappeared after a reinstall or on another device -
 * "save it and it never scans my history". This is the missing read side.
 *
 * It returns plain `name -> points` pairs; the merge/dedupe decision lives in the core
 * ([org.pacer.motion.SavedRoutes.importAll]) so it can be tested without a device. Reading is
 * best-effort: any permission or IO problem yields an empty list rather than a crash.
 */
object RouteLibrary {

    data class Found(val name: String, val points: List<GeoPoint>)

    fun scan(context: Context): List<Found> = try {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) scanMediaStore(context) else scanLegacy()
    } catch (_: Throwable) {
        emptyList()
    }

    /** API 29+: ask the Downloads collection for our folder and read each JSON entry. */
    private fun scanMediaStore(context: Context): List<Found> {
        val resolver = context.contentResolver
        val collection = MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        val projection = arrayOf(MediaStore.Downloads._ID, MediaStore.Downloads.DISPLAY_NAME)
        // A LIKE on the folder, not the exact path: MediaStore stores "Download/Pacer/".
        val selection = "${MediaStore.Downloads.RELATIVE_PATH} LIKE ?"
        val args = arrayOf("%${RouteExport.FOLDER}%")
        val out = ArrayList<Found>()
        val seen = HashSet<String>()
        resolver.query(collection, projection, selection, args, null)?.use { cursor ->
            val idCol = cursor.getColumnIndexOrThrow(MediaStore.Downloads._ID)
            val nameCol = cursor.getColumnIndexOrThrow(MediaStore.Downloads.DISPLAY_NAME)
            while (cursor.moveToNext()) {
                val fileName = cursor.getString(nameCol) ?: continue
                if (!fileName.endsWith(".json", ignoreCase = true)) continue
                val uri = ContentUris.withAppendedId(collection, cursor.getLong(idCol))
                val text = runCatching {
                    resolver.openInputStream(uri)?.bufferedReader()?.use { it.readText() }
                }.getOrNull() ?: continue
                val points = RouteJson.decodeOrNull(text) ?: continue
                val name = fileName.substringBeforeLast('.')
                if (points.size >= 2 && seen.add(name)) out.add(Found(name, points))
            }
        }
        return out
    }

    /** API 26-28: the folder is a real directory we can list directly. */
    private fun scanLegacy(): List<Found> {
        val dir = File(
            Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS),
            RouteExport.FOLDER,
        )
        if (!dir.isDirectory) return emptyList()
        val out = ArrayList<Found>()
        val seen = HashSet<String>()
        for (file in dir.listFiles() ?: return out) {
            if (!file.isFile || !file.name.endsWith(".json", ignoreCase = true)) continue
            val points = runCatching { RouteJson.decode(file.readText()) }.getOrNull() ?: continue
            val name = file.name.substringBeforeLast('.')
            if (points.size >= 2 && seen.add(name)) out.add(Found(name, points))
        }
        return out
    }
}
