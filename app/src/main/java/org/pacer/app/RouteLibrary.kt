package org.pacer.app

import android.content.ContentUris
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.DocumentsContract
import android.provider.MediaStore
import org.pacer.motion.GeoPoint
import org.pacer.motion.RouteJson
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * Reads route files back from the shared Download/Pacer folder.
 *
 * [RouteExport] writes routes out so they can be backed up or moved, but until now there was
 * no way back: the saved list lived only in private preferences, so an exported (or copied-in)
 * route never reappeared after a reinstall or on another device.
 *
 * The hard part is Android 11+ scoped storage: a normal MediaStore query only sees files the
 * app itself wrote. A route the user drops into the folder from a file manager is owned by a
 * *different* app, so MediaStore alone misses it - which is exactly why a manually placed
 * `main.json` "wouldn't scan". So we read three ways and take whichever works:
 *
 *   1. MediaStore Downloads (what this app exported itself);
 *   2. a direct [File] listing (works on older Android, or when all-files access is held);
 *   3. a root `su` listing + read (this device is rooted - the app already shells `su` for
 *      its root check - so this reliably sees files placed by any app).
 *
 * Merge/dedupe is by name in the core ([org.pacer.motion.SavedRoutes.importAll]) so it stays
 * testable; this object only does IO. Every path is best-effort: any failure yields whatever
 * the other paths found, never a crash.
 */
object RouteLibrary {

    data class Found(val name: String, val points: List<GeoPoint>)

    /**
     * Shell metacharacters and path separators a route filename must never contain.
     *
     * The root path turns a filename from `ls` into a shell word; the folder under Download is
     * writable by other apps and by anything the user unpacks there, so a name like
     * `'; rm -rf /sdcard; #.json` used to close the quote and run arbitrary root commands.
     */
    private val UNSAFE_NAME_CHARS = charArrayOf(
        '\'', '"', '`', '$', ';', '&', '|', '<', '>', '(', ')', '{', '}', '[', ']',
        '*', '?', '!', '#', '~', '\\', '/',
    )

    /**
     * Collects route files from every source we can reach. [treeUri] is the folder the user
     * granted via SAF (the reliable path for files placed by other apps); the rest are
     * best-effort supplements.
     */
    fun scan(context: Context, treeUri: Uri? = null): List<Found> {
        val byName = LinkedHashMap<String, List<GeoPoint>>()
        fun absorb(list: List<Found>) {
            for (found in list) {
                if (found.points.size >= 2) byName.putIfAbsent(found.name, found.points)
            }
        }
        if (treeUri != null) {
            absorb(runCatching { scanFolder(context, treeUri) }.getOrDefault(emptyList()))
        }
        absorb(runCatching { scanMediaStore(context) }.getOrDefault(emptyList()))
        absorb(runCatching { scanDirectFiles() }.getOrDefault(emptyList()))
        absorb(runCatching { scanRootShell() }.getOrDefault(emptyList()))
        return byName.map { Found(it.key, it.value) }
    }

    // --- 0. SAF folder grant (works for files any app placed) ------------------------

    private fun scanFolder(context: Context, treeUri: Uri): List<Found> {
        val resolver = context.contentResolver
        val treeDocId = DocumentsContract.getTreeDocumentId(treeUri)
        val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, treeDocId)
        val projection = arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            DocumentsContract.Document.COLUMN_DISPLAY_NAME,
        )
        val out = ArrayList<Found>()
        val seen = HashSet<String>()
        resolver.query(childrenUri, projection, null, null, null)?.use { cursor ->
            val idCol = cursor.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_DOCUMENT_ID)
            val nameCol = cursor.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
            while (cursor.moveToNext()) {
                val fileName = cursor.getString(nameCol) ?: continue
                if (!fileName.endsWith(".json", ignoreCase = true)) continue
                val docId = cursor.getString(idCol) ?: continue
                val fileUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, docId)
                val text = runCatching {
                    resolver.openInputStream(fileUri)?.bufferedReader()?.use { it.readText() }
                }.getOrNull() ?: continue
                addParsed(out, seen, fileName, text)
            }
        }
        return out
    }

    // --- 1. MediaStore (this app's own exported files) -------------------------------

    private fun scanMediaStore(context: Context): List<Found> {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return emptyList()
        val resolver = context.contentResolver
        val collection = MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        val projection = arrayOf(MediaStore.Downloads._ID, MediaStore.Downloads.DISPLAY_NAME)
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
                addParsed(out, seen, fileName, text)
            }
        }
        return out
    }

    // --- 2. Direct file listing ------------------------------------------------------

    private fun scanDirectFiles(): List<Found> {
        val dirs = listOf(
            File(Environment.getExternalStorageDirectory(), "Download/${RouteExport.FOLDER}"),
            File("/sdcard/Download/${RouteExport.FOLDER}"),
            File(Environment.getExternalStorageDirectory(), RouteExport.FOLDER),
        )
        val out = ArrayList<Found>()
        val seen = HashSet<String>()
        for (dir in dirs) {
            val files = runCatching { dir.listFiles() }.getOrNull() ?: continue
            for (file in files) {
                if (!file.isFile || !file.name.endsWith(".json", ignoreCase = true)) continue
                val text = runCatching { file.readText() }.getOrNull() ?: continue
                addParsed(out, seen, file.name, text)
            }
        }
        return out
    }

    // --- 3. Root shell (files owned by any app) --------------------------------------

    private fun scanRootShell(): List<Found> {
        val dir = "/sdcard/Download/${RouteExport.FOLDER}"
        val listing = execSu("ls -1 -- ${shQuote(dir)} 2>/dev/null") ?: return emptyList()
        val out = ArrayList<Found>()
        val seen = HashSet<String>()
        for (raw in listing.lineSequence()) {
            val fileName = raw.trim()
            if (fileName.isEmpty() || !fileName.endsWith(".json", ignoreCase = true)) continue
            // A filename here is untrusted input (any app can drop a file in the folder), so
            // validate it before it touches a shell, and quote it even so.
            if (!isSafeFileName(fileName)) continue
            val text = execSu("cat -- ${shQuote("$dir/$fileName")} 2>/dev/null") ?: continue
            addParsed(out, seen, fileName, text)
        }
        return out
    }

    /** Rejects names containing a shell metacharacter, a path separator or a control char. */
    private fun isSafeFileName(name: String): Boolean {
        if (name == "." || name == "..") return false
        if (name.any { it.isISOControl() }) return false
        return name.none { it in UNSAFE_NAME_CHARS }
    }

    /** POSIX single-quote: wrap in '...' and turn every ' into '\'' so it stays literal. */
    private fun shQuote(value: String): String = "'" + value.replace("'", "'\\''") + "'"

    /** Runs `su -c <cmd>`; null on any failure, timeout, or non-zero exit. */
    private fun execSu(cmd: String): String? = try {
        val process = ProcessBuilder("su", "-c", cmd).redirectErrorStream(true).start()
        val finished = process.waitFor(4, TimeUnit.SECONDS)
        if (!finished) {
            process.destroyForcibly()
            null
        } else if (process.exitValue() != 0) {
            process.inputStream.close()
            null
        } else {
            process.inputStream.bufferedReader().use { it.readText() }
        }
    } catch (_: Throwable) {
        null
    }

    /** Shared tail: parse one file's text and record it if it is a real, unseen route. */
    private fun addParsed(out: MutableList<Found>, seen: MutableSet<String>, fileName: String, text: String) {
        val points = RouteJson.decodeOrNull(text) ?: return
        if (points.size < 2) return
        val name = fileName.substringBeforeLast('.')
        if (seen.add(name)) out.add(Found(name, points))
    }
}
