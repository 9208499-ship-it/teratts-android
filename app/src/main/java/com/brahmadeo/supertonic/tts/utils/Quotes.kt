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
    /** [offset]: character position in the chapter, independent of the current size of speech chunks. */
    data class Quote(
        val book: String, val chapter: String, val text: String, val at: Long,
        val ch: Int = -1, val i: Int = -1, val note: String = "", val offset: Int = -1
    )

    /** Finds quote positions in one chapter. Earlier quotes stored only a chunk number. */
    class Locations(private val text: String, private val lang: String) {
        private val chunks = HashMap<PlaybackPrefs.ChunkMode, List<String>>()
        private val ranges = HashMap<PlaybackPrefs.ChunkMode, List<IntRange?>>()

        fun offset(quote: Quote): Int {
            if (quote.offset >= 0) {
                // Hiding EPUB markers or endnotes can change character offsets. Keep the
                // closest occurrence when the words no longer start at the saved position.
                val prefix = quote.text.trimStart { !it.isLetterOrDigit() }.take(48)
                if (prefix.isNotEmpty() && !text.startsWith(prefix, quote.offset)) {
                    val a = text.lastIndexOf(prefix, quote.offset.coerceAtMost(text.length))
                    val b = text.indexOf(prefix, quote.offset)
                    if (a >= 0 && (b < 0 || quote.offset - a <= b - quote.offset)) return a
                    if (b >= 0) return b
                }
                if (quote.offset in text.indices) return quote.offset
            }
            if (quote.i >= 0) {
                val mode = PlaybackPrefs.chunkMode
                inMode(quote, mode)?.let { return it }
                // A change of chunk size can make the old number invalid. Recover it
                // if the other sizes all point to the same matching occurrence.
                PlaybackPrefs.ChunkMode.values().asSequence()
                    .filter { it != mode }
                    .mapNotNull { inMode(quote, it) }
                    .distinct().take(2).toList().singleOrNull()?.let { return it }
            }
            return text.indexOf(quote.text)
        }

        fun phrase(quote: Quote, sentences: List<String>): Int {
            val offset = offset(quote)
            if (offset >= 0) {
                val found = DialogueAnalyzer2.locateRanges(text, sentences).indexOfFirst { it?.contains(offset) == true }
                if (found >= 0) return found
            }
            return sentences.indices.firstOrNull { sentences.mainPhrase(it) == it && sentences[it].trim() == quote.text } ?: -1
        }

        private fun inMode(quote: Quote, mode: PlaybackPrefs.ChunkMode): Int? {
            val sentences = chunks.getOrPut(mode) { TextNormalizer().splitIntoSentences(text, lang, mode) }
            if (sentences.getOrNull(quote.i)?.trim() != quote.text) return null
            return ranges.getOrPut(mode) { DialogueAnalyzer2.locateRanges(text, sentences) }
                .getOrNull(quote.i)?.first
        }
    }

    private fun decode(o: JSONObject) = Quote(
        o.optString("b"), o.optString("c"), o.optString("t"), o.optLong("at"),
        o.optInt("ch", -1), o.optInt("i", -1), o.optString("n"), o.optInt("offset", -1)
    )

    private fun file(c: Context) = File(c.filesDir, "quotes.json")

    @Synchronized
    private fun all(c: Context): MutableList<Quote> = try {
        val a = JSONArray(file(c).takeIf { it.isFile }?.readText() ?: "[]")
        (0 until a.length()).mapTo(ArrayList()) { decode(a.getJSONObject(it)) }
    } catch (_: Exception) { ArrayList() }

    @Synchronized
    private fun save(c: Context, list: List<Quote>) {
        val a = JSONArray()
        for (q in list) a.put(JSONObject().put("b", q.book).put("c", q.chapter).put("t", q.text).put("at", q.at).put("ch", q.ch).put("i", q.i)
            .apply {
                if (q.note.isNotEmpty()) put("n", q.note)
                if (q.offset >= 0) put("offset", q.offset)
            })
        val part = File(file(c).path + ".part")
        part.writeText(a.toString())
        if (!part.renameTo(file(c))) { part.copyTo(file(c), overwrite = true); part.delete() }
    }

    /** Keeps [text] at its place in the book. False if it was there. */
    @Synchronized
    fun add(
        c: Context, book: String, chapter: String, text: String, ch: Int = -1, i: Int = -1, offset: Int = -1
    ): Boolean {
        val t = text.trim()
        if (t.isEmpty()) return false
        val list = all(c)
        // 2.19: the same words in another place of the book are another quote
        // (2.20: a quote kept before 2.17 has no place: it does not stop the same words being kept elsewhere)
        if (list.any { q ->
                q.book == book && q.text == t && q.ch == ch && when {
                    q.offset >= 0 && offset >= 0 -> q.offset == offset
                    q.ch < 0 -> q.i == i
                    else -> q.i < 0 || i < 0 || q.i == i
                }
            }) return false
        list.add(Quote(book, chapter.trim().take(80), t, System.currentTimeMillis(), ch, i, offset = offset))
        save(c, list)
        return true
    }

    /** The quotes of [book], the latest first. */
    fun archive(c: Context): List<Quote> = all(c).sortedByDescending { it.at }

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
            val q = decode(o)
            if (q.book.isEmpty() || q.text.isEmpty()) continue
            val at = list.indexOfFirst { it.book == q.book && it.text == q.text && it.at == q.at }
            if (at < 0) {
                list.add(q)
                added++
            } else {
                val existing = list[at]
                list[at] = existing.copy(
                    note = existing.note.ifEmpty { q.note },
                    offset = existing.offset.takeIf { it >= 0 } ?: q.offset
                )
            }
        }
        save(c, list)
        return added
    }

    /** 2.39: the quote's note ("" — none). */
    @Synchronized
    fun setNote(c: Context, q: Quote, note: String) = save(c, all(c).map {
        if (it.book == q.book && it.text == q.text && it.at == q.at) it.copy(note = note.trim()) else it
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

    @Synchronized
    fun remove(c: Context, q: Quote) = save(c, all(c).filterNot { it.book == q.book && it.text == q.text && it.at == q.at })
}
