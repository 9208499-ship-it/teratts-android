package com.brahmadeo.supertonic.tts.utils

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.DocumentsContract
import android.util.Log
import java.io.File

/**
 * The user's own folder for saved audiobooks (any storage: the phone's memory, the memory card),
 * chosen with Android's folder picker — instead of Music/Supertonic Audio. A book being saved is
 * written into a hidden folder «.Название книги» (with .nomedia in it): players do not see a book
 * half made (Lecron, dullish, 4PDA), file managers and space counters show it as it is. When the last
 * chapter is done the folder is renamed «Название книги» — at once, nothing is copied — and a player
 * finds the whole book.
 */
object AudioFolder {
    private const val TAG = "TeraAudioFolder"
    private const val PREFS = "TeraAudioFolder"
    private const val KEY = "tree"
    private const val NOMEDIA = ".nomedia"

    private fun p(c: Context) = c.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun tree(c: Context): Uri? = p(c).getString(KEY, null)?.let { Uri.parse(it) }

    /** A short name of the folder to show. */
    fun label(c: Context): String? = tree(c)?.let { u ->
        try {
            val id = DocumentsContract.getTreeDocumentId(u)
            val vol = id.substringBefore(':')
            val path = id.substringAfter(':', "")
            (if (vol.equals("primary", true)) "" else "$vol:") + path.ifEmpty { "/" }
        } catch (e: Exception) { null }
    }

    fun set(c: Context, uri: Uri) {
        val flags = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
        try { c.contentResolver.takePersistableUriPermission(uri, flags) } catch (e: Exception) { Log.w(TAG, "permission: ${e.message}") }
        tree(c)?.takeIf { it != uri }?.let { old -> try { c.contentResolver.releasePersistableUriPermission(old, flags) } catch (_: Exception) { } }
        p(c).edit().putString(KEY, uri.toString()).apply()
    }

    fun clear(c: Context) {
        tree(c)?.let { old ->
            try { c.contentResolver.releasePersistableUriPermission(old, Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION) } catch (_: Exception) { }
        }
        p(c).edit().remove(KEY).apply()
    }

    private fun root(tree: Uri) = DocumentsContract.buildDocumentUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree))

    /** The child [name] of the folder [parent] (a document in [tree]), or null. */
    private fun child(c: Context, tree: Uri, parent: Uri, name: String): Uri? {
        val kids = DocumentsContract.buildChildDocumentsUriUsingTree(tree, DocumentsContract.getDocumentId(parent))
        c.contentResolver.query(kids, arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID, DocumentsContract.Document.COLUMN_DISPLAY_NAME),
            null, null, null)?.use { cur ->
            while (cur.moveToNext()) if (cur.getString(1) == name) return DocumentsContract.buildDocumentUriUsingTree(tree, cur.getString(0))
        }
        return null
    }

    private fun children(c: Context, tree: Uri, parent: Uri): List<Pair<Uri, String>> {
        val kids = DocumentsContract.buildChildDocumentsUriUsingTree(tree, DocumentsContract.getDocumentId(parent))
        val out = ArrayList<Pair<Uri, String>>()
        c.contentResolver.query(kids, arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID, DocumentsContract.Document.COLUMN_DISPLAY_NAME),
            null, null, null)?.use { cur ->
            while (cur.moveToNext()) out.add(DocumentsContract.buildDocumentUriUsingTree(tree, cur.getString(0)) to (cur.getString(1) ?: ""))
        }
        return out
    }

    private fun dir(c: Context, tree: Uri, name: String, create: Boolean): Uri? {
        val r = root(tree)
        return child(c, tree, r, name)
            ?: if (create) DocumentsContract.createDocument(c.contentResolver, r, DocumentsContract.Document.MIME_TYPE_DIR, name) else null
    }

    // (an .m4b: a type of no extension, or some storages would name it «….m4b.m4a»)
    private fun mimeOf(name: String) = when {
        name.endsWith(".wav", true) -> "audio/x-wav"
        name.endsWith(".m4b", true) -> AudioPublisher.M4B_MIME ?: "application/octet-stream"
        else -> "audio/mp4"
    }

    /** Shown to the user: "<folder>/<book>/<name>". */
    fun shown(c: Context, book: String?, name: String? = null) = listOfNotNull(label(c), book, name).joinToString("/")

    /** Is [name] of [book] saved already (in the finished folder or the hidden one)? */
    fun exists(c: Context, book: String, name: String): Boolean {
        val t = tree(c) ?: return false
        return try {
            listOf(book, ".$book").any { d -> dir(c, t, d, false)?.let { child(c, t, it, name) } != null }
        } catch (e: Exception) { false }
    }

    private fun delete(c: Context, doc: Uri) = try { DocumentsContract.deleteDocument(c.contentResolver, doc) } catch (e: Exception) { false }

    /** [from] as a new file [name] in [dir]; null — not written whole (nothing is left behind). */
    private fun put(c: Context, dir: Uri, name: String, size: Long, from: () -> java.io.InputStream?): Uri? {
        val f = DocumentsContract.createDocument(c.contentResolver, dir, mimeOf(name), name) ?: return null
        try {
            val out = c.contentResolver.openOutputStream(f, "w") ?: throw java.io.IOException("no output stream")
            val n = out.use { o -> (from() ?: throw java.io.IOException("no input stream")).use { it.copyTo(o, 1 shl 16) } }
            if (size >= 0 && n != size) throw java.io.IOException("$n bytes of $size")
            return f
        } catch (e: Exception) {
            Log.w(TAG, "$name not written: ${e.message}")
            delete(c, f)
            return null
        }
    }

    /**
     * [tmp] saved as [name] in the folder of [book]: the hidden one while the whole book is being
     * saved ([hidden]), else the book's own. Returns what to show, or null (the reason in the log).
     * 3.5: written under a temporary name (a copy cut short is never taken for a chapter); the file saved
     * before — here, as .wav, in the other folder — goes only when the new one is whole.
     */
    fun publish(c: Context, tmp: File, book: String, name: String, hidden: Boolean): String? {
        val t = tree(c) ?: return null
        return try {
            val d = dir(c, t, if (hidden) ".$book" else book, true) ?: throw IllegalStateException("no folder")
            if (hidden && child(c, t, d, NOMEDIA) == null)
                try { DocumentsContract.createDocument(c.contentResolver, d, "application/octet-stream", NOMEDIA) } catch (_: Exception) { }
            val temp = AudioPublisher.tempName(name)
            val stale = child(c, t, d, temp)     // left by a copying cut short
            val f = put(c, d, temp, tmp.length()) { tmp.inputStream() } ?: throw IllegalStateException("no file")
            if (stale != null && stale != f) delete(c, stale)
            val variants = AudioPublisher.variants(name)
            for (n in variants) child(c, t, d, n)?.let { delete(c, it) }
            // the new one is whole: the same chapter in the book's other folder is out of date
            if (!hidden) dir(c, t, ".$book", false)?.let { o -> for (n in variants) child(c, t, o, n)?.let { delete(c, it) } }
            val renamed = try { DocumentsContract.renameDocument(c.contentResolver, f, name) } catch (e: Exception) { null }
            // a storage that cannot rename: copied once more under its own name (the first copy goes only then)
            if (renamed == null) {
                if (child(c, t, d, name) != null || put(c, d, name, tmp.length()) { tmp.inputStream() } == null)
                    throw IllegalStateException("the new file keeps its temporary name $temp")
                delete(c, f)
            }
            shown(c, book, name)
        } catch (e: Throwable) {
            Log.e(TAG, "cannot save $book/$name", e)
            null
        }
    }

    /** The size and the name of [doc] if it is there, else null. */
    private fun look(c: Context, doc: Uri): Pair<Long, String>? = try {
        c.contentResolver.query(doc, arrayOf(DocumentsContract.Document.COLUMN_SIZE, DocumentsContract.Document.COLUMN_DISPLAY_NAME), null, null, null)
            ?.use { if (it.moveToFirst()) it.getLong(0) to (it.getString(1) ?: "") else null }
    } catch (e: Exception) { null }

    /**
     * 3.28: a whole book in one file ([BookFile]) into the chosen folder itself. Nobody else's file is touched: only the one
     * this book was saved as before ([keep]) gives way, and only when the new one is there whole; any other file of
     * that name stays, and the new one is called «… (2)».
     */
    fun publishBook(c: Context, tmp: File, stem: String, keep: BookFile.Kept, go: () -> Boolean): String? {
        val t = tree(c) ?: return null
        var made: Uri? = null
        return try {
            val d = root(t)
            val old = keep.saved()?.let { (u, size) -> look(c, u)?.takeIf { it.first == size }?.let { u to it.second } }
                ?.takeIf { (u, _) -> u.authority == d.authority && children(c, t, d).any { it.first == u } }
            val taken = children(c, t, d).map { it.second.lowercase() }.toSet()
            val name = old?.second?.takeIf { it.isNotEmpty() } ?: BookFile.freeName(stem) { it.lowercase() in taken }
            val f = DocumentsContract.createDocument(c.contentResolver, d, mimeOf(name), BookFile.partName(name)) ?: throw IllegalStateException("no file")
            made = f
            keep.writing(f)
            val n = (c.contentResolver.openOutputStream(f, "w") ?: throw java.io.IOException("no output stream")).use { o -> BookFile.copy(tmp, o, go) }
            if (n < 0 || !go()) { delete(c, f); made = null; keep.writing(null); return null }
            // (a storage that tells no size, or another one: the file is read back)
            val size = look(c, f)?.first?.takeIf { it == n }
                ?: c.contentResolver.openInputStream(f)?.use { i -> val b = ByteArray(1 shl 16); var all = 0L; while (go()) { val r = i.read(b); if (r < 0) break; all += r }; all }
            if (!go()) { delete(c, f); made = null; keep.writing(null); return null }
            if (n != tmp.length() || size != n) throw java.io.IOException("$n bytes ($size) of ${tmp.length()}")
            keep.writing(null)     // (whole: it stays whatever happens next)
            if (old != null) delete(c, old.first)
            // (a storage that cannot rename: it stays, whole, under the name it has)
            val u = try { DocumentsContract.renameDocument(c.contentResolver, f, name) } catch (e: Exception) { Log.w(TAG, "not renamed: ${e.message}"); null } ?: f
            made = null
            keep.done(u, n)
            shown(c, null, look(c, u)?.second?.takeIf { it.isNotEmpty() } ?: name)
        } catch (e: Throwable) {
            Log.e(TAG, "cannot save the book $stem", e)
            made?.let { delete(c, it); keep.writing(null) }
            null
        }
    }

    /** What a copying cut short by the app's end left ([doc], written by [publishBook]). */
    fun drop(c: Context, doc: Uri) { if (look(c, doc) != null) delete(c, doc) }

    /**
     * The whole book is saved: «.book» becomes «book» (renamed; if «book» is there already, from
     * chapters saved one by one, the files are moved into it). True if done.
     */
    fun finish(c: Context, book: String): Boolean {
        val t = tree(c) ?: return false
        return try {
            val hidden = dir(c, t, ".$book", false) ?: return true
            child(c, t, hidden, NOMEDIA)?.let { DocumentsContract.deleteDocument(c.contentResolver, it) }
            val final = dir(c, t, book, false)
            if (final == null) {
                DocumentsContract.renameDocument(c.contentResolver, hidden, book) != null
            } else {
                var left = false
                for ((u, n) in children(c, t, hidden)) {
                    child(c, t, final, n)?.let { DocumentsContract.deleteDocument(c.contentResolver, it) }
                    val moved = try { DocumentsContract.moveDocument(c.contentResolver, u, hidden, final) != null } catch (e: Exception) { false }
                    if (!moved) {
                        // a storage that cannot move: copied, then removed
                        // (3.5: only what was copied whole is removed; the hidden folder stays while anything is in it)
                        if (put(c, final, n, -1L) { c.contentResolver.openInputStream(u) } != null) delete(c, u) else left = true
                    }
                }
                !left && DocumentsContract.deleteDocument(c.contentResolver, hidden)
            }
        } catch (e: Exception) {
            Log.e(TAG, "cannot finish $book", e); false
        }
    }
}
