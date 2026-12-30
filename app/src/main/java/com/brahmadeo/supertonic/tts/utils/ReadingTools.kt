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
    @Synchronized fun finish(c: Context, book: String, day: LocalDate = LocalDate.now()) {
        val key = "done:$day"
        val p = prefs(c)
        p.edit().putStringSet(key, p.getStringSet(key, emptySet()).orEmpty() + book).apply()
    }

    /** 3.27: what was listened to and finished in a period. [books]: file names, each once. */
    class Period(val label: String, val seconds: Long, val books: Set<String>)
    class Done(val day: LocalDate, val book: String)

    fun periods(all: Map<String, *>, today: LocalDate): List<Period> {
        fun days(kind: String) = all.entries.filter { DAY.matches(it.key) && it.key.startsWith("$kind:") }
            .associate { LocalDate.parse(it.key.substringAfter(':')) to it.value }
        val ms = days("ms"); val done = days("done")
        fun period(label: String, fits: (LocalDate) -> Boolean) = Period(label,
            ms.filterKeys(fits).values.sumOf { it as? Long ?: 0L } / 1000,
            done.filterKeys(fits).values.flatMap { (it as? Set<*>).orEmpty() }.filterIsInstance<String>().toSet())
        return listOf(
            period("Сегодня") { it == today },
            period("За 7 дней") { it > today.minusDays(7) && it <= today },
            period("В этом месяце") { it.year == today.year && it.month == today.month },
            period("В этом году") { it.year == today.year },
            period("В прошлом году") { it.year == today.year - 1 })
    }

    /** The books finished, the latest first (each once, by its last time). */
    fun finished(all: Map<String, *>): List<Done> = all.entries.filter { it.key.startsWith("done:") && DAY.matches(it.key) }
        .flatMap { e -> (e.value as? Set<*>).orEmpty().filterIsInstance<String>().map { Done(LocalDate.parse(e.key.substringAfter(':')), it) } }
        .sortedByDescending { it.day }.distinctBy { it.book }

    /**
     * Books read to the end before the count began, or by eye (the voice did not come to the end itself):
     * counted by the day their place was last kept. [books]: paths of the library's books.
     */
    @Synchronized fun catchUp(c: Context, books: List<String>) {
        val known = finished(prefs(c).all).map { it.book }.toSet()
        for (path in books) {
            val name = java.io.File(path).name
            if (name in known || (BookProgress.savedShare(c, path) ?: 0f) < 0.98f) continue
            val time = BookPositions.get(c, name)?.time?.takeIf { it > 0 } ?: continue
            finish(c, name, java.time.Instant.ofEpochMilli(time).atZone(java.time.ZoneId.systemDefault()).toLocalDate())
        }
    }

    fun all(c: Context): Map<String, *> { listen(c, 0, true); return prefs(c).all }

    /** «1 книга», «3 книги», «12 книг». */
    fun books(n: Int): String = "$n " + when {
        n % 10 == 1 && n % 100 != 11 -> "книга"
        n % 10 in 2..4 && n % 100 !in 12..14 -> "книги"
        else -> "книг"
    }
}
