package com.brahmadeo.supertonic.tts.utils

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * Quotes: phrases the listener kept (★ while the voice reads, or a long press on the text) — per
 * book, with the chapter they are from. One small JSON file in the app.
 */
object Quotes {
    /** [ch]: the chapter's place in the book's reading order (2.17, a bookmark opens it from any chapter); -1 — not known. */
    /** [i] (2.18): the phrase's number in its chapter — the same words may stand in it more than once. */
    /** [note] (2.39, as Voice Dream's notes): the listener's own words to the quote; "" — none. */
    class Quote(val book: String, val chapter: String, val text: String, val at: Long, val ch: Int = -1, val i: Int = -1, val note: String = "")

    private fun file(c: Context) = File(c.filesDir, "quotes.json")

    @Synchronized
    private fun all(c: Context): MutableList<Quote> = try {
        val a = JSONArray(file(c).takeIf { it.isFile }?.readText() ?: "[]")
        (0 until a.length()).mapTo(ArrayList()) { i ->
            val o = a.getJSONObject(i)
            Quote(o.optString("b"), o.optString("c"), o.optString("t"), o.optLong("at"), o.optInt("ch", -1), o.optInt("i", -1), o.optString("n", ""))
        }
    } catch (_: Exception) { ArrayList() }

    @Synchronized
    private fun save(c: Context, list: List<Quote>) {
        val a = JSONArray()
        for (q in list) a.put(JSONObject().put("b", q.book).put("c", q.chapter).put("t", q.text).put("at", q.at).put("ch", q.ch).put("i", q.i)
            .apply { if (q.note.isNotEmpty()) put("n", q.note) })
        val part = File(file(c).path + ".part")
        part.writeText(a.toString())
        if (!part.renameTo(file(c))) { part.copyTo(file(c), overwrite = true); part.delete() }
    }

    /** Keeps [text] (once: the same phrase of the same book is not kept twice). False if it was there. */
    fun add(c: Context, book: String, chapter: String, text: String, ch: Int = -1, i: Int = -1): Boolean {
        val t = text.trim()
        if (t.isEmpty()) return false
        val list = all(c)
        // 2.19: the same words in another place of the book are another quote
        // (2.20: a quote kept before 2.17 has no place: it does not stop the same words being kept elsewhere)
        if (list.any { it.book == book && it.text == t && (if (it.ch < 0 || ch < 0) it.ch == ch && it.i == i else it.ch == ch && (it.i < 0 || i < 0 || it.i == i)) }) return false
        list.add(Quote(book, chapter.trim().take(80), t, System.currentTimeMillis(), ch, i))
        save(c, list)
        return true
    }

    /** The quotes of [book], the latest first. */
    fun of(c: Context, book: String): List<Quote> = all(c).filter { it.book == book }.sortedByDescending { it.at }

    /** 2.41: all quotes, for the backup (ReadingBackup). */
    fun toJson(c: Context): JSONArray = try { JSONArray(file(c).takeIf { it.isFile }?.readText() ?: "[]") } catch (_: Exception) { JSONArray() }

    /** 2.41: the quotes of a backup added (one already here keeps its own note, takes the copy's if it has none). How many were new. */
    @Synchronized
    fun merge(c: Context, a: JSONArray): Int {
        val list = all(c)
        var added = 0
        for (k in 0 until a.length()) {
            val o = a.optJSONObject(k) ?: continue
            val q = Quote(o.optString("b"), o.optString("c"), o.optString("t"), o.optLong("at"), o.optInt("ch", -1), o.optInt("i", -1), o.optString("n", ""))
            if (q.book.isEmpty() || q.text.isEmpty()) continue
            val at = list.indexOfFirst { it.book == q.book && it.text == q.text && it.at == q.at }
            if (at < 0) { list.add(q); added++ }
            else if (list[at].note.isEmpty() && q.note.isNotEmpty()) list[at] = list[at].let { Quote(it.book, it.chapter, it.text, it.at, it.ch, it.i, q.note) }
        }
        save(c, list)
        return added
    }

    /** 2.39: the quote's note ("" — none). */
    fun setNote(c: Context, q: Quote, note: String) = save(c, all(c).map {
        if (it.book == q.book && it.text == q.text && it.at == q.at) Quote(it.book, it.chapter, it.text, it.at, it.ch, it.i, note.trim()) else it
    })

    /** 2.39: the book's quotes and notes as text, in the book's order (to keep or send: «Выгрузить»). */
    fun export(c: Context, book: String, title: String): String {
        val list = all(c).filter { it.book == book }.sortedWith(compareBy({ if (it.ch < 0) Int.MAX_VALUE else it.ch }, { it.i }, { it.at }))
        val sb = StringBuilder()
        sb.append(title).append("\nЦитаты и заметки: ").append(list.size).append("\n")
        var chapter: String? = null
        for (q in list) {
            if (q.chapter != chapter) { chapter = q.chapter; sb.append("\n").append(if (q.chapter.isNotEmpty()) "## " + q.chapter else "## Без главы").append("\n") }
            sb.append("\n«").append(q.text).append("»\n")
            if (q.note.isNotEmpty()) sb.append("Заметка: ").append(q.note).append("\n")
        }
        return sb.toString()
    }

    fun remove(c: Context, q: Quote) = save(c, all(c).filterNot { it.book == q.book && it.text == q.text && it.at == q.at })
}
