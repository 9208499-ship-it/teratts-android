package com.brahmadeo.supertonic.tts.utils

import android.content.Context
import android.content.Intent
import android.os.Build
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

/**
 * 2.03: a book voiced on one's own server (the author's personal setting, not in the menus): the
 * phone prepares every chapter's text as for BookPrep (roles, voices, pace, dictionaries) and sends
 * the pieces; the server voices them with the same engine and gives the chapter back as .m4a with
 * every piece's length — the chapter is kept exactly like one made on the phone (BookPrep).
 * Switched on by tapping the version (About) seven times and giving the server's address and key.
 */
object RemotePrep {
    private const val PREFS = "RemotePrep"
    const val ACTION = "REMOTE_PREPARE_BOOK"

    /** What the server voicing does right now (for the settings); null — nothing. */
    val now = androidx.compose.runtime.mutableStateOf<String?>(null)

    /** 2.05: the book (its path) the server voices now; null — none. */
    val nowBook = androidx.compose.runtime.mutableStateOf<String?>(null)

    /** 2.05: books waiting their turn (paths), the next one first: one book after another, each into its own folder. */
    val queued = androidx.compose.runtime.mutableStateOf<List<String>>(emptyList())
    const val ACTION_DEQUEUE = "REMOTE_PREPARE_DEQUEUE"
    const val ACTION_STOP = "REMOTE_PREPARE_STOP"

    fun url(c: Context) = c.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString("url", "") ?: ""
    fun key(c: Context) = c.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString("key", "") ?: ""
    fun configured(c: Context) = url(c).isNotEmpty() && key(c).isNotEmpty()

    fun set(c: Context, url: String, key: String) {
        val u = url.trim().trimEnd('/').let { if (it.isNotEmpty() && !it.startsWith("http")) "https://$it" else it }
        c.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString("url", u).putString("key", key.trim()).apply()
    }

    /** 2.05: what came of the book's last server voicing (each book its own). */
    fun note(c: Context, book: String): String? = c.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString("note:$book", null)
    fun setNote(c: Context, book: String, s: String?) =
        c.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString("note:$book", s).apply()

    /**
     * 2.36: «Озвучить на сервере заново» no longer throws the made chapters away first: the book is voiced
     * anew and each chapter's old audio stays (and reads) until the server's new one has come and been
     * checked. The moment it was asked for is kept: a chapter made after it counts as done (also after
     * a stop or the app closed), one made before is voiced again. 0 — not asked.
     */
    fun redoSince(c: Context, book: String): Long = c.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getLong("redo:$book", 0L)
    fun setRedo(c: Context, book: String, since: Long) {
        val e = c.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
        if (since > 0) e.putLong("redo:$book", since) else e.remove("redo:$book")
        e.apply()
    }

    /** [book]: the one asked for in the library; null — the open one. */
    fun start(c: Context, book: String? = null) {
        val i = Intent(c, com.brahmadeo.supertonic.tts.service.PlaybackService::class.java).setAction(ACTION).putExtra("book", book)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) c.startForegroundService(i) else c.startService(i)
    }

    /** 2.07: the books for the server (the one being voiced first) kept over the app being closed. */
    fun saveQueue(c: Context, books: List<Pair<String, Int>>) {
        val a = org.json.JSONArray()
        books.forEach { (path, from) -> a.put(org.json.JSONArray().put(path).put(from)) }
        c.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString("queue", a.toString()).apply()
    }

    fun savedQueue(c: Context): List<Pair<String, Int>> = try {
        val a = org.json.JSONArray(c.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString("queue", "[]"))
        (0 until a.length()).map { a.getJSONArray(it).let { e -> e.getString(0) to e.getInt(1) } }.filter { File(it.first).exists() }
    } catch (e: Exception) { emptyList() }

    /**
     * 3.23: the chapter the server is making, kept over the app being closed or the phone switched off: at the
     * next start it is asked for by its number, not sent anew (prepared again, its text could come out a hair
     * different — another stress, a fresh dictionary — and the server made the same chapter a second time).
     * [what]: all that must be the same for the chapter to be taken (book, text, voice, settings).
     */
    class Sent(val what: String, val id: String, val pieceOf: IntArray, val marks: IntArray) {
        fun json(): String = JSONObject().put("what", what).put("id", id)
            .put("pieceOf", org.json.JSONArray(pieceOf.toList())).put("marks", org.json.JSONArray(marks.toList())).toString()

        companion object {
            /** null — not one (nothing kept, a damaged record). */
            fun of(s: String?): Sent? = try {
                val o = JSONObject(s ?: "")
                fun ints(k: String) = o.getJSONArray(k).let { a -> IntArray(a.length()) { a.getInt(it) } }
                Sent(o.getString("what"), o.getString("id"), ints("pieceOf"), ints("marks"))
                    .takeIf { it.id.isNotEmpty() && it.pieceOf.isNotEmpty() && it.pieceOf.size == it.marks.size }
            } catch (e: Exception) { null }
        }
    }

    fun saveSent(c: Context, s: Sent?) {
        val e = c.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
        if (s == null) e.remove("sent") else e.putString("sent", s.json())
        e.commit()
    }

    fun sent(c: Context, what: String): Sent? =
        Sent.of(c.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString("sent", null))?.takeIf { it.what == what }

    /** At the app's start: the books left unfinished when it was closed go on (what is done is not redone). */
    fun resume(c: Context) {
        if (!configured(c) || nowBook.value != null || savedQueue(c).isEmpty()) return
        val i = Intent(c, com.brahmadeo.supertonic.tts.service.PlaybackService::class.java).setAction(ACTION).putExtra("resume", true)
        try { if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) c.startForegroundService(i) else c.startService(i) } catch (_: Exception) { }
    }

    /** The book [book] out of the queue (not the one being voiced). */
    fun dequeue(c: Context, book: String) {
        c.startService(Intent(c, com.brahmadeo.supertonic.tts.service.PlaybackService::class.java)
            .setAction(ACTION_DEQUEUE).putExtra("book", book))
    }

    /** Stops the server voicing: the book being voiced and the queue (the phone's own preparing goes on). */
    fun stop(c: Context) {
        c.startService(Intent(c, com.brahmadeo.supertonic.tts.service.PlaybackService::class.java).setAction(ACTION_STOP))
    }

    class HttpError(val code: Int, val body: String) : java.io.IOException("HTTP $code: ${body.take(200)}")

    private fun open(c: Context, method: String, path: String): HttpURLConnection =
        (URL(url(c) + path).openConnection() as HttpURLConnection).apply {
            requestMethod = method
            connectTimeout = 20_000
            readTimeout = 60_000
            setRequestProperty("X-Tera-Key", key(c))
        }

    /** A request with a JSON (or no) answer; HttpError on anything but 2xx. */
    fun call(c: Context, method: String, path: String, body: ByteArray? = null, type: String = "application/json"): JSONObject {
        val h = open(c, method, path)
        try {
            if (body != null) {
                h.doOutput = true
                h.setRequestProperty("Content-Type", type)
                h.setFixedLengthStreamingMode(body.size)
                h.outputStream.use { it.write(body) }
            }
            val code = h.responseCode
            val text = (if (code in 200..299) h.inputStream else h.errorStream)?.use { it.readBytes().toString(Charsets.UTF_8) } ?: ""
            if (code !in 200..299) throw HttpError(code, text)
            return if (text.isBlank()) JSONObject() else JSONObject(text)
        } finally { h.disconnect() }
    }

    /** The chapter's audio into [target] (via .part). */
    fun download(c: Context, id: String, target: File, opus: Boolean = false) {
        val h = open(c, "GET", "/v1/job/$id/" + if (opus) "opus4" else "audio")
        h.readTimeout = 120_000
        val part = File(target.path + ".part")
        try {
            if (h.responseCode != 200) throw HttpError(h.responseCode, "")
            h.inputStream.use { inp -> FileOutputStream(part).use { inp.copyTo(it, 1 shl 16) } }
            val want = h.getHeaderField("Content-Length")?.toLongOrNull()
            if (want != null && part.length() != want) throw java.io.IOException("скачано не целиком")
            if (!part.renameTo(target)) throw java.io.IOException("не удалось сохранить ${target.name}")
        } catch (e: Exception) { part.delete(); throw e } finally { h.disconnect() }
    }

    private val shaCache = HashMap<String, String>()

    fun sha256(f: File): String {
        val k = "${f.path}:${f.length()}:${f.lastModified()}"
        shaCache[k]?.let { return it }
        val md = MessageDigest.getInstance("SHA-256")
        f.inputStream().use { s -> val b = ByteArray(1 shl 16); while (true) { val n = s.read(b); if (n < 0) break; md.update(b, 0, n) } }
        return md.digest().joinToString("") { "%02x".format(it) }.also { shaCache[k] = it }
    }

    /** The voice recording is on the server (sent if it is not); its sha256. */
    fun ensureVoice(c: Context, f: File): String {
        val sha = sha256(f)
        try { call(c, "GET", "/v1/voice/$sha"); return sha } catch (e: HttpError) { if (e.code != 404) throw e }
        call(c, "PUT", "/v1/voice/$sha", f.readBytes(), "audio/wav")
        return sha
    }
}
