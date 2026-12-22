package com.brahmadeo.supertonic.tts.utils

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.time.LocalDate

object ReadingTools {
    private fun prefs(c: Context) = c.getSharedPreferences("ReadingTools", 0)
    @Volatile var links = true
    @Volatile var brackets = false
    fun load(c: Context) {
        links = prefs(c).getBoolean("links", true)
        brackets = prefs(c).getBoolean("brackets", false)
    }
    fun footnotes(c: Context) = prefs(c).getBoolean("footnotes", false)
    fun headers(c: Context) = prefs(c).getBoolean("headers", false)
    fun set(c: Context, key: String, on: Boolean) {
        prefs(c).edit().putBoolean(key, on).apply()
        load(c)
    }

    fun history(c: Context, book: String): List<Quotes.Quote> {
        val a = JSONArray(prefs(c).getString("history:$book", "[]"))
        return (0 until a.length()).map {
            val o = a.getJSONObject(it)
            Quotes.Quote(book, "", o.getString("text"), o.getLong("time"), o.getInt("chapter"),
                o.getInt("index"), offset = o.getInt("offset"))
        }
    }

    @Synchronized fun rememberPlace(c: Context, book: String, chapter: Int, index: Int, phrase: String, offset: Int) {
        if (book.isBlank() || chapter < 0 || phrase.isBlank()) return
        val key = "history:$book"
        val old = JSONArray(prefs(c).getString(key, "[]"))
        val last = old.optJSONObject(0)
        if (last != null && last.getInt("chapter") == chapter && last.getInt("index") == index &&
            last.getString("text") == phrase) return
        val entries = JSONArray().put(JSONObject().put("text", phrase).put("chapter", chapter)
            .put("index", index).put("offset", offset).put("time", System.currentTimeMillis()))
        for (i in 0 until minOf(29, old.length())) entries.put(old.getJSONObject(i))
        prefs(c).edit().putString(key, entries.toString()).apply()
    }

    /**
     * 3.6: what of this store goes into the reading copy, by the kind each must be of (ReadingBackup's
     * letters): the listening time of a day, the books finished on it, «Что пропускать» and the footnotes.
     * Not the jumps between places: they are of this phone's moment.
     */
    private val DAY = Regex("""(ms|done):\d{4}-\d\d-\d\d""")
    fun copied(key: String): String? = when {
        DAY.matches(key) -> if (key.startsWith("ms:")) "l" else "set"
        key in setOf("links", "brackets", "headers", "footnotes") -> "b"
        else -> null
    }

    /**
     * Of a day both here and in the copy: the longer time (the same listening is not counted twice), the books
     * of both. null — what is here stays (a setting chosen on this phone).
     */
    fun merged(key: String, mine: Any, copy: Any): Any? = when {
        key.startsWith("ms:") && mine is Long && copy is Long -> copy.takeIf { it > mine }
        key.startsWith("done:") && mine is Set<*> && copy is Set<*> -> (mine + copy).takeIf { it.size > mine.size }
        else -> null
    }

    private var pending = 0L
    private var day = LocalDate.now().toString()
    @Synchronized fun listen(c: Context, ms: Long, flush: Boolean = false) {
        val now = LocalDate.now().toString()
        val p = prefs(c)
        if (day != now || flush || pending + ms >= 10000) {
            if (pending > 0) p.edit().putLong("ms:$day", p.getLong("ms:$day", 0) + pending).apply()
            pending = 0
            day = now
        }
        pending += ms
    }
    @Synchronized fun finish(c: Context, book: String) {
        val key = "done:" + LocalDate.now()
        val p = prefs(c)
        p.edit().putStringSet(key, p.getStringSet(key, emptySet()).orEmpty() + book).apply()
    }
    fun totals(c: Context): List<String> {
        listen(c, 0, true)
        val all = prefs(c).all
        val today = LocalDate.now().toString()
        return listOf("Сегодня" to 10, "В этом месяце" to 7, "В этом году" to 4).map { (label, n) ->
            val prefix = today.take(n)
            val seconds = all.filterKeys { it.startsWith("ms:$prefix") }.values.sumOf { it as Long } / 1000
            val books = all.filterKeys { it.startsWith("done:$prefix") }.values.flatMap { it as Set<*> }.distinct().size
            "$label\n${seconds / 3600} ч ${seconds / 60 % 60} мин ${seconds % 60} с · Завершено книг — $books"
        }
    }
}
