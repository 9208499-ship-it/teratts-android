package com.brahmadeo.supertonic.tts.utils

import android.content.ContentValues
import android.content.Context
import android.media.MediaScannerConnection
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.util.Log
import java.io.File

/**
 * A finished audio file into the phone's Music folder ("Music/Supertonic Audio/…").
 *
 * The file is made in the app's own cache first and handed over complete. Writing straight
 * into Music with plain file paths works only on Android 11 and later: on Android 10 such a
 * write is refused (scoped storage), and up to Android 9 it needs a storage permission the app
 * did not have — "Ошибка экспорта" at once, before a single phrase. From Android 10 on the
 * file goes through MediaStore (no permission needed for the app's own files); before that,
 * by path, with WRITE_EXTERNAL_STORAGE asked for by the player.
 */
object AudioPublisher {
    private const val TAG = "TeraExport"

    private fun musicDir(): File = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MUSIC)

    /** "Supertonic Audio/Книга" — the folder of [path] inside Music (paths outside it: the app's folder). */
    fun relDirOf(path: File): String {
        val music = musicDir().absolutePath.trimEnd('/')
        val dir = path.absolutePath.trimEnd('/')
        return if (dir.startsWith("$music/")) dir.removePrefix("$music/") else "Supertonic Audio"
    }

    /** What this phone calls an .m4b; null — it does not know the extension (and would put «.m4a» after it). */
    val M4B_MIME: String? by lazy { try { android.webkit.MimeTypeMap.getSingleton().getMimeTypeFromExtension("m4b") } catch (e: Exception) { null } }

    private fun mimeOf(name: String) = when {
        name.endsWith(".wav", true) -> "audio/x-wav"
        name.endsWith(".m4b", true) -> M4B_MIME ?: "audio/mp4"
        else -> "audio/mp4"
    }

    /**
     * 3.28: a whole book in one file into Music/Supertonic Audio; on a phone that does not take an .m4b for
     * sound (Music accepts nothing else) — into Download. Returns the path to show, or null. As in
     * [AudioFolder.publishBook], only this book's own earlier file gives way, when the new one is whole.
     */
    fun publishBook(context: Context, tmp: File, stem: String, keep: BookFile.Kept, go: () -> Boolean): String? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return publishBookByPath(context, tmp, stem, keep, go)
        if (M4B_MIME?.startsWith("audio/") == true) {
            bookInto(context, tmp, stem, keep, go, MediaStore.Audio.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY),
                "${Environment.DIRECTORY_MUSIC}/Supertonic Audio", M4B_MIME!!)?.let { return it }
            if (!go()) return null
        }
        return bookInto(context, tmp, stem, keep, go, MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY),
            Environment.DIRECTORY_DOWNLOADS, "application/octet-stream")
    }

    @androidx.annotation.RequiresApi(Build.VERSION_CODES.Q)
    private fun bookInto(context: Context, tmp: File, stem: String, keep: BookFile.Kept, go: () -> Boolean,
                         base: android.net.Uri, dir: String, mime: String): String? {
        val resolver = context.contentResolver
        /** The size, the name, the folder of an entry. */
        fun look(u: android.net.Uri): Triple<Long, String, String>? = try {
            resolver.query(u, arrayOf(MediaStore.MediaColumns.SIZE, MediaStore.MediaColumns.DISPLAY_NAME, MediaStore.MediaColumns.RELATIVE_PATH), null, null, null)
                ?.use { if (it.moveToFirst()) Triple(it.getLong(0), it.getString(1) ?: "", (it.getString(2) ?: "").trimEnd('/')) else null }
        } catch (e: Exception) { null }
        fun taken(n: String) = File(Environment.getExternalStorageDirectory(), "$dir/$n").exists() || try {
            resolver.query(base, arrayOf(MediaStore.MediaColumns._ID), "${MediaStore.MediaColumns.RELATIVE_PATH}=? AND ${MediaStore.MediaColumns.DISPLAY_NAME}=?",
                arrayOf("$dir/", n), null)?.use { it.count > 0 } ?: false
        } catch (e: Exception) { false }
        var made: android.net.Uri? = null
        return try {
            val old = keep.saved()?.takeIf { it.first.authority == base.authority }
                ?.let { (u, size) -> look(u)?.takeIf { it.first == size && it.third == dir }?.let { u to it.second } }
            val name = old?.second?.takeIf { it.isNotEmpty() } ?: BookFile.freeName(stem, ::taken)
            val uri = resolver.insert(base, ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, BookFile.partName(name))
                put(MediaStore.MediaColumns.MIME_TYPE, mime)
                put(MediaStore.MediaColumns.RELATIVE_PATH, dir)
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            }) ?: throw IllegalStateException("MediaStore insert returned null")
            made = uri
            keep.writing(uri)
            val n = (resolver.openOutputStream(uri) ?: throw IllegalStateException("no output stream")).use { BookFile.copy(tmp, it, go) }
            if (n < 0 || !go()) { resolver.delete(uri, null, null); made = null; keep.writing(null); return null }
            if (n != tmp.length()) throw java.io.IOException("$n bytes of ${tmp.length()}")
            if (resolver.update(uri, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null) < 1)
                throw IllegalStateException("the file was not finished")
            keep.writing(null)     // (whole: it stays whatever happens next)
            if (old != null) try { resolver.delete(old.first, null, null) } catch (e: Exception) { Log.w(TAG, "the old file stays: ${e.message}") }
            // (a phone that will not rename: it stays, whole, under the name it has)
            try { resolver.update(uri, ContentValues().apply { put(MediaStore.MediaColumns.DISPLAY_NAME, name) }, null, null) }
            catch (e: Exception) { Log.w(TAG, "not renamed: ${e.message}") }
            made = null
            keep.done(uri, n)
            "$dir/${look(uri)?.second?.takeIf { it.isNotEmpty() } ?: name}"
        } catch (e: Throwable) {
            Log.e(TAG, "cannot save the book $stem into $dir", e)
            made?.let { try { resolver.delete(it, null, null) } catch (_: Exception) { }; keep.writing(null) }
            null
        }
    }

    /** Up to Android 9: by path. */
    private fun publishBookByPath(context: Context, tmp: File, stem: String, keep: BookFile.Kept, go: () -> Boolean): String? {
        var part: File? = null
        return try {
            val dir = File(musicDir(), "Supertonic Audio")
            if (!dir.exists() && !dir.mkdirs()) throw IllegalStateException("cannot create $dir")
            val old = keep.saved()?.takeIf { it.first.scheme == "file" }?.let { (u, size) -> u.path?.let { File(it) }?.takeIf { it.parentFile == dir && it.isFile && it.length() == size } }
            val out = old ?: File(dir, BookFile.freeName(stem) { File(dir, it).exists() })
            val p = File(dir, BookFile.partName(out.name)).also { part = it }
            keep.writing(android.net.Uri.fromFile(p))
            val n = p.outputStream().use { BookFile.copy(tmp, it, go) }
            if (n < 0 || !go()) { p.delete(); keep.writing(null); return null }
            if (n != tmp.length() || !p.renameTo(out)) throw IllegalStateException("$n bytes of ${tmp.length()}, or not renamed")
            keep.done(android.net.Uri.fromFile(out), n)
            MediaScannerConnection.scanFile(context, arrayOf(out.absolutePath), null, null)
            "${Environment.DIRECTORY_MUSIC}/Supertonic Audio/${out.name}"
        } catch (e: Throwable) {
            Log.e(TAG, "cannot save the book $stem", e)
            part?.delete(); keep.writing(null)
            null
        }
    }

    /** What a copying cut short by the app's end left ([uri], written by [publishBook]). */
    fun drop(context: Context, uri: android.net.Uri) {
        try { if (uri.scheme == "file") uri.path?.let { File(it).delete() } else context.contentResolver.delete(uri, null, null) } catch (_: Exception) { }
    }

    /** Is there already a file [name] in Music/[relDir] (saved before by this app)? */
    fun exists(context: Context, relDir: String, name: String): Boolean {
        val f = File(File(musicDir(), relDir), name)
        if (f.exists() && f.length() > 0) return true
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return false
        return try {
            context.contentResolver.query(
                MediaStore.Audio.Media.EXTERNAL_CONTENT_URI,
                arrayOf(MediaStore.MediaColumns._ID),
                "${MediaStore.MediaColumns.RELATIVE_PATH}=? AND ${MediaStore.MediaColumns.DISPLAY_NAME}=? AND ${MediaStore.MediaColumns.SIZE}>0",
                arrayOf("${Environment.DIRECTORY_MUSIC}/$relDir/", name), null
            )?.use { it.count > 0 } ?: false
        } catch (e: Exception) { false }
    }

    /** The same chapter saved before: under this name or as the other kind of file (.m4a / .wav). */
    internal fun variants(name: String): List<String> {
        val stem = name.substringBeforeLast('.', "")
        return if (stem.isEmpty() || !(name.endsWith(".m4a") || name.endsWith(".wav"))) listOf(name) else listOf("$stem.m4a", "$stem.wav")
    }

    /** The name of a file while the one it replaces is still there: "05 - Глава~new.m4a". */
    internal fun tempName(name: String): String {
        val dot = name.lastIndexOf('.')
        return if (dot <= 0) "$name~new" else name.substring(0, dot) + "~new" + name.substring(dot)
    }

    /** What [publish] of [name] replaces in the phone's Music (the entries, not the names: a new file is never among them). */
    @androidx.annotation.RequiresApi(Build.VERSION_CODES.Q)
    private fun saved(context: Context, base: android.net.Uri, relDir: String, name: String): List<android.net.Uri> {
        val out = ArrayList<android.net.Uri>()
        for (n in variants(name)) context.contentResolver.query(base, arrayOf(MediaStore.MediaColumns._ID),
            "${MediaStore.MediaColumns.RELATIVE_PATH}=? AND ${MediaStore.MediaColumns.DISPLAY_NAME}=?",
            arrayOf("${Environment.DIRECTORY_MUSIC}/$relDir/", n), null)?.use { q ->
            while (q.moveToNext()) out.add(android.content.ContentUris.withAppendedId(base, q.getLong(0)))
        }
        return out
    }

    /** [s] fit for a file or folder name: no slashes, colons, quotes and the like, no control characters, not too long. */
    fun safeName(s: String, max: Int = 80): String =
        s.replace(Regex("""[\\/:*?"<>|\u0000-\u001F]"""), " ").replace(Regex("\\s+"), " ").trim()
            .take(max).trim().trimEnd('.')

    /**
     * Copies [tmp] to Music/[relDir]/[name]; returns the path to show ("Music/Supertonic Audio/x.m4a"),
     * or null if it could not be saved (the reason goes to the log).
     * 3.5: a chapter saved again replaces the old file only once the new one is whole and in its place —
     * the old one used to be deleted before the new was made, and a failure left neither.
     */
    fun publish(context: Context, tmp: File, relDir: String, name: String): String? {
        val shown = "${Environment.DIRECTORY_MUSIC}/$relDir/$name"
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val resolver = context.contentResolver
                val base = MediaStore.Audio.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
                val old = try { saved(context, base, relDir, name) } catch (_: Exception) { emptyList() }
                /** [tmp] whole in Music under the name [n], or an exception and nothing left behind. */
                fun put(n: String): android.net.Uri {
                    val uri = resolver.insert(base, ContentValues().apply {
                        put(MediaStore.MediaColumns.DISPLAY_NAME, n)
                        put(MediaStore.MediaColumns.MIME_TYPE, mimeOf(n))
                        put(MediaStore.MediaColumns.RELATIVE_PATH, "${Environment.DIRECTORY_MUSIC}/$relDir")
                        put(MediaStore.MediaColumns.IS_PENDING, 1)
                    }) ?: throw IllegalStateException("MediaStore insert returned null")
                    try {
                        resolver.openOutputStream(uri)?.use { out -> tmp.inputStream().use { it.copyTo(out, 1 shl 16) } }
                            ?: throw IllegalStateException("no output stream")
                        val done = resolver.update(uri, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null)
                        if (done < 1) throw IllegalStateException("the file was not finished")
                    } catch (e: Exception) {
                        try { resolver.delete(uri, null, null) } catch (_: Exception) { }
                        throw e
                    }
                    return uri
                }
                if (old.isEmpty()) put(name) else {
                    val uri = put(tempName(name))
                    // the new file is there, whole: the old one goes, the new one takes its name
                    for (u in old) try { resolver.delete(u, null, null) } catch (e: Exception) { Log.w(TAG, "the old file stays: ${e.message}") }
                    val renamed = try {
                        resolver.update(uri, ContentValues().apply { put(MediaStore.MediaColumns.DISPLAY_NAME, name) }, null, null) > 0
                    } catch (e: Exception) { Log.w(TAG, "not renamed: ${e.message}"); false }
                    // a phone that will not rename: once more under its own name (the first copy goes only then)
                    if (!renamed) { put(name); try { resolver.delete(uri, null, null) } catch (_: Exception) { } }
                }
            } else {
                val dir = File(musicDir(), relDir)
                if (!dir.exists() && !dir.mkdirs()) throw IllegalStateException("cannot create $dir")
                val out = File(dir, name)
                val part = File(dir, ".$name.part")
                try {
                    tmp.copyTo(part, overwrite = true)
                    if (!part.renameTo(out)) throw IllegalStateException("cannot rename to $out")
                } finally { part.delete() }
                val other = variants(name).filter { it != name }.map { File(dir, it) }.filter { it.exists() && it.delete() }
                MediaScannerConnection.scanFile(context, (listOf(out) + other).map { it.absolutePath }.toTypedArray(), null, null)
            }
            shown
        } catch (e: Throwable) {
            Log.e(TAG, "cannot save $shown", e)
            null
        }
    }
}
