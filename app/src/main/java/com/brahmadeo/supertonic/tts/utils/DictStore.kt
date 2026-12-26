package com.brahmadeo.supertonic.tts.utils

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.net.Uri
import android.provider.OpenableColumns
import android.util.Log
import androidx.compose.runtime.mutableStateOf
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.zip.DeflaterOutputStream
import java.util.zip.InflaterInputStream
import java.util.zip.ZipInputStream

/**
 * 3.16: the user's offline dictionaries (StarDict, DSL, MDX — [DictFormats]). An added dictionary is written into one
 * file of our own, files/dicts/<id>.db: the headings with an index, the articles in compressed blocks of 64 KB; the files it was
 * made of are not kept. Nothing is sent anywhere.
 */
object DictStore {
    private const val TAG = "DictStore"
    private const val PREFS = "dicts"
    private const val BLOCK = 64 * 1024

    class Dict(val id: String, val title: String, val format: String, val words: Int, val bytes: Long)
    class Found(val dict: String, val word: String, val article: String)

    sealed interface Job {
        class Running(val part: Float) : Job
        class Added(val titles: List<String>) : Job
        class Failed(val code: String) : Job
    }

    /** A dictionary being added: it goes on when the settings are closed (a big one takes a minute or two). */
    val job = mutableStateOf<Job?>(null)

    fun start(context: Context, uris: List<Uri>) {
        if (job.value is Job.Running) return
        job.value = Job.Running(0f)
        val app = context.applicationContext
        Thread {
            var shown = 0f
            job.value = try { Job.Added(add(app, uris) { p -> if (p - shown > 0.01f) { shown = p; job.value = Job.Running(p) } }) }
                catch (e: DictFormats.DictError) { Log.w(TAG, "add: ${e.message}"); Job.Failed(e.code) }
                catch (e: Throwable) { Log.w(TAG, "add: $e"); Job.Failed(if (e is OutOfMemoryError) "too_big" else "broken") }
        }.start()
    }

    private fun dir(context: Context) = File(context.filesDir, "dicts").apply { mkdirs() }

    /** The dictionaries in the order they are shown (the order they were added). */
    fun list(context: Context): List<Dict> {
        val p = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        return dir(context).listFiles { f -> f.name.endsWith(".db") }.orEmpty().sortedBy { it.name }.map { f ->
            val v = p.getString(f.name, null)?.split('\t').orEmpty()
            Dict(f.name, v.getOrNull(0) ?: f.name, v.getOrNull(1).orEmpty(), v.getOrNull(2)?.toIntOrNull() ?: 0, f.length())
        }
    }

    fun any(context: Context) = dir(context).listFiles { f -> f.name.endsWith(".db") }.orEmpty().isNotEmpty()

    fun delete(context: Context, id: String) {
        SQLiteDatabase.deleteDatabase(File(dir(context), id))
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().remove(id).apply()
    }

    /** Adds the dictionaries of the chosen files (several at once: StarDict's three, a .zip with them). The titles of those added. */
    fun add(context: Context, uris: List<Uri>, progress: (Float) -> Unit): List<String> {
        val work = File(context.cacheDir, "dict_in").apply { deleteRecursively(); mkdirs() }
        // what a stopped app left half written
        dir(context).listFiles { f -> ".db.part" in f.name }.orEmpty().forEach { it.delete() }
        try {
            for ((i, u) in uris.withIndex()) {
                val name = safe(nameOf(context, u) ?: "file$i")
                val input = context.contentResolver.openInputStream(u) ?: continue
                if (name.lowercase().endsWith(".zip")) ZipInputStream(input.buffered()).use { z ->
                    val subs = HashMap<String, File>()      // a folder of the archive — a folder here (the names may repeat)
                    while (true) {
                        val e = z.nextEntry ?: break
                        val n = safe(e.name)
                        // sounds and pictures of a dictionary are not used
                        if (!e.isDirectory && KNOWN.containsMatchIn(n)) File(subs.getOrPut(e.name.substringBeforeLast('/', "")) { File(work, "z${i}_${subs.size}").apply { mkdirs() } }, n).outputStream().use { copy(context, z, it) }
                    }
                } else input.use { s -> File(work, name).outputStream().use { copy(context, s, it) } }
            }
            val folders = listOf(work) + work.listFiles { f -> f.isDirectory }.orEmpty()
            val mains = folders.flatMap { d ->
                val fs = d.listFiles { f -> f.isFile }.orEmpty().sortedBy { it.name }
                fs.filter { DictFormats.mainFile(listOf(it)) != null }
            }
            if (mains.isEmpty()) throw DictFormats.DictError(if (folders.any { d -> d.listFiles().orEmpty().any { Regex("(?i)\\.(idx|dict)(\\.dz|\\.gz)?$").containsMatchIn(it.name) } }) "no_ifo" else "unknown")
            var first: Throwable? = null
            val done = mains.mapIndexedNotNull { i, m -> try { import(context, m) { progress((i + it) / mains.size) } } catch (e: Exception) { if (first == null) first = e; null } }
            if (done.isEmpty()) throw first!!
            return done
        } finally { work.deleteRecursively() }
    }

    private val KNOWN = Regex("(?i)\\.(ifo|idx|syn|dict|mdx|dsl)(\\.dz|\\.gz)?$")
    private fun safe(n: String) = n.substringAfterLast('/').substringAfterLast('\\').replace(Regex("[^\\p{L}\\p{N}._ ()-]"), "_").takeLast(120).ifBlank { "file" }

    private fun copy(context: Context, from: java.io.InputStream, to: java.io.OutputStream) {
        val b = ByteArray(1 shl 16); var n = 0L
        while (true) {
            val r = from.read(b); if (r < 0) break
            to.write(b, 0, r); n += r
            if (n % (16L shl 20) < r) room(context)
        }
    }

    private fun room(context: Context) { if (context.filesDir.usableSpace < 100L shl 20) throw DictFormats.DictError("no_space") }

    private fun nameOf(context: Context, uri: Uri): String? = try {
        context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c -> if (c.moveToFirst()) c.getString(0) else null }
    } catch (e: Exception) { null } ?: uri.lastPathSegment

    private fun import(context: Context, main: File, progress: (Float) -> Unit): String {
        val id = "%013d.db".format(System.currentTimeMillis().let { t -> generateSequence(t) { it + 1 }.first { !File(dir(context), "%013d.db".format(it)).exists() } })
        val tmp = File(dir(context), "$id.part")
        SQLiteDatabase.deleteDatabase(tmp)
        var words = 0
        val info: DictFormats.Info
        try {
            val db = SQLiteDatabase.openOrCreateDatabase(tmp, null)
            try {
                db.execSQL("CREATE TABLE b (id INTEGER PRIMARY KEY, z BLOB)")
                db.execSQL("CREATE TABLE w (k TEXT, word TEXT, b INTEGER, at INTEGER, n INTEGER, link TEXT)")
                db.beginTransaction()
                try {
                    val ins = db.compileStatement("INSERT INTO w VALUES (?,?,?,?,?,?)")
                    var block = 0L
                    val buf = ByteArrayOutputStream(BLOCK * 2)
                    fun flush() {
                        if (buf.size() == 0) return
                        val z = ByteArrayOutputStream(); DeflaterOutputStream(z).use { buf.writeTo(it) }
                        // a row over 2 MB cannot be read back on Android
                        if (z.size() < 1_900_000) db.insertOrThrow("b", null, ContentValues().apply { put("id", block); put("z", z.toByteArray()) })
                        buf.reset(); block++
                        if (block % 64 == 0L) room(context)
                    }
                    info = DictFormats.read(main, { heads, article, link ->
                        val a = if (link == null) article.toByteArray(Charsets.UTF_8) else ByteArray(0)
                        val at = buf.size(); buf.write(a)
                        for (h in heads.distinct()) {
                            val k = WordForms.key(h); if (k.isEmpty() || k.length > 200) continue
                            ins.clearBindings()
                            ins.bindString(1, k); ins.bindString(2, h); ins.bindLong(3, block); ins.bindLong(4, at.toLong()); ins.bindLong(5, a.size.toLong())
                            if (link != null) ins.bindString(6, link)
                            ins.executeInsert(); words++
                        }
                        if (buf.size() >= BLOCK) flush()
                    }, progress)
                    flush()
                    if (words == 0) throw DictFormats.DictError("no_entries")
                    db.execSQL("CREATE INDEX wk ON w(k)")
                    db.setTransactionSuccessful()
                } finally { db.endTransaction() }
            } finally { db.close() }
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                .putString(id, listOf(info.title.replace('\t', ' '), info.format, words.toString()).joinToString("\t")).commit()
            if (!tmp.renameTo(File(dir(context), id))) throw DictFormats.DictError("broken")
            File(tmp.path + "-journal").delete()
            return info.title
        } catch (e: OutOfMemoryError) {
            SQLiteDatabase.deleteDatabase(tmp); throw DictFormats.DictError("too_big")
        } catch (e: Exception) {
            Log.w(TAG, "import: $e")
            SQLiteDatabase.deleteDatabase(tmp)
            throw if (e is DictFormats.DictError || e is java.io.IOException) e else DictFormats.DictError("broken", e.toString())
        }
    }

    /** The articles for [word] of a text: by the word itself, then by what it is a form of. In every dictionary. */
    fun find(context: Context, word: String): List<Found> {
        val k = WordForms.key(word)
        if (k.isEmpty()) return emptyList()
        // (.bin: the Android build unpacks an asset called .gz and takes the ending off its name)
        val forms = try { context.assets.open("dict/lemmas.bin").use { WordForms.russian(it, k) } } catch (e: Exception) { Log.w(TAG, "word forms: $e"); emptyList() }
        val sure = WordForms.english(k); val guess = WordForms.englishGuess(k)
        val out = ArrayList<Found>()
        for (d in list(context)) {
            try {
                SQLiteDatabase.openDatabase(File(dir(context), d.id).path, null, SQLiteDatabase.OPEN_READONLY).use { db ->
                    val seen = HashSet<String>()
                    val before = out.size
                    look(db, d.title, k, word.trim(), seen, out, 0)
                    val exact = out.size > before
                    for (f in forms + sure) look(db, d.title, f, f, seen, out, 0)
                    // «water» is not «wat»: the doubtful endings only when the word itself is not there
                    if (!exact) for (f in guess) look(db, d.title, f, f, seen, out, 0)
                }
            } catch (e: Exception) { Log.w(TAG, "find in ${d.id}: $e") }
        }
        return out
    }

    private fun look(db: SQLiteDatabase, title: String, k: String, exact: String, seen: HashSet<String>, out: ArrayList<Found>, depth: Int) {
        val links = ArrayList<String>()
        db.rawQuery("SELECT word, b, at, n, link FROM w WHERE k = ? ORDER BY word = ? DESC, rowid LIMIT 60", arrayOf(k, exact)).use { c ->
            while (c.moveToNext()) {
                val link = c.getString(4)
                if (link != null) { links += link; continue }
                val b = c.getLong(1); val at = c.getInt(2); val n = c.getInt(3)
                if (!seen.add("$b:$at")) continue
                article(db, b, at, n)?.let { out += Found(title, c.getString(0), it) }
            }
        }
        if (depth < 8) for (l in links) { val t = WordForms.key(l); if (seen.add("→$t")) look(db, title, t, l, seen, out, depth + 1) }
    }

    private fun article(db: SQLiteDatabase, b: Long, at: Int, n: Int): String? =
        db.rawQuery("SELECT z FROM b WHERE id = ?", arrayOf(b.toString())).use { c ->
            if (!c.moveToFirst()) return null
            val u = InflaterInputStream(ByteArrayInputStream(c.getBlob(0))).use { it.readBytes() }
            if (at + n > u.size) null else String(u, at, n, Charsets.UTF_8)
        }
}
