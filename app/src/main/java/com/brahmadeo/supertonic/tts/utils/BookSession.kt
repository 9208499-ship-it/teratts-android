package com.brahmadeo.supertonic.tts.utils

import android.content.Context
import java.io.File

/**
 * The book being read and the chapter it is on, so that the next chapter starts by
 * itself when one ends. A chapter here is one file of the book's reading order (EPUB;
 * FB2/TXT are converted to EPUB). Text that did not come from the book (pasted,
 * history) is recognised by its beginning and does not continue into the book.
 */
object BookSession {
    private const val PREFS = "TeraBookSession"
    private const val KEY_PATH = "path"
    private const val KEY_INDEX = "index"
    private const val KEY_PREFIX = "prefix"
    private const val PREFIX_LEN = 160
    /** Shorter than this is a cover, an image page or a title page: skipped. */
    internal const val MIN_CHAPTER_CHARS = 40

    private fun prefixOf(text: String) = text.trim().take(PREFIX_LEN)

    /** Diagnostics: every step of moving between chapters goes to files/book.log. */
    fun log(context: Context, msg: String) {
        try {
            val f = File(context.filesDir, "book.log")
            // kept small: the last part only (it now gets the place's moves too)
            if (f.length() > 512 * 1024) f.writeText(f.readLines().takeLast(2000).joinToString("\n", postfix = "\n"))
            f.appendText(String.format(java.util.Locale.US, "%1\$td.%1\$tm %1\$tT  %2\$s%n", java.util.Date(), msg))
        } catch (e: Exception) { }
    }

    fun memory(context: Context, event: String) {
        val rt = Runtime.getRuntime()
        val info = android.app.ActivityManager.MemoryInfo()
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as android.app.ActivityManager
        am.getMemoryInfo(info)
        val mb = 1024L * 1024
        log(context, "memory $event: heap=${(rt.totalMemory()-rt.freeMemory())/mb}MB native=${android.os.Debug.getNativeHeapAllocatedSize()/mb}MB available=${info.availMem/mb}MB low=${info.lowMemory}")
    }

    /** The user opened chapter [index] of [path] from the table of contents. */
    fun start(context: Context, path: String, index: Int, chapterText: String) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString(KEY_PATH, path).putInt(KEY_INDEX, index).putString(KEY_PREFIX, prefixOf(chapterText))
            .apply()
        peeked = null
        memory(context, "chapter opened")
        // a different book: forget the old one's chapters
        if (context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString("chapters_of", null) != path) {
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                .putString(KEY_CHAPTERS, "{}").putString("chapters_of", path).apply()
        }
        rememberChapter(context, prefixOf(chapterText), index)
        log(context, "start: chapter $index of $path, ${chapterText.length} chars, begins «${chapterText.trim().take(40)}»")
    }

    /**
     * 2.23: the chapter looked at ([index], reading order, of the same book) becomes the book's — «Читать отсюда»:
     * the voice then goes on to the chapter after IT, even if it was never opened from the contents (adopt knew
     * only chapters seen before, and such a chapter's end stopped the reading).
     */
    fun moveTo(context: Context, index: Int, chapterText: String) {
        val p = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        if (index < 0 || p.getString(KEY_PATH, null) == null) return
        p.edit().putInt(KEY_INDEX, index).putString(KEY_PREFIX, prefixOf(chapterText)).apply()
        rememberChapter(context, prefixOf(chapterText), index)
        log(context, "read from here: chapter $index")
    }

    /** 2.19: where the session stands (book, chapter, its beginning), to be put back after the contents moved it. */
    fun mark(context: Context): Triple<String?, Int, String?> {
        val p = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        return Triple(p.getString(KEY_PATH, null), p.getInt(KEY_INDEX, -1), p.getString(KEY_PREFIX, null))
    }

    fun restore(context: Context, m: Triple<String?, Int, String?>) {
        val path = m.first ?: return
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString(KEY_PATH, path).putInt(KEY_INDEX, m.second).putString(KEY_PREFIX, m.third).apply()
        log(context, "back to the voice's chapter ${m.second} (another one was only looked at)")
    }

    /** Beginnings of all chapters of the current book seen so far: prefix → reading-order index. */
    private const val KEY_CHAPTERS = "chapters"

    /** Chapter beginnings of every book read: beginning → the book's file name (see [scopeFor]). */
    private const val SCOPES = "TeraBookScopes"

    private fun rememberChapter(context: Context, prefix: String, index: Int) {
        val p = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        p.getString(KEY_PATH, null)?.let { path ->
            val s = context.getSharedPreferences(SCOPES, Context.MODE_PRIVATE)
            if (prefix.isNotEmpty() && s.getString(prefix, null) != File(path).name) {
                val e = s.edit()
                if (s.all.size > 20000) e.clear()
                e.putString(prefix, File(path).name).apply()
            }
        }
        val map = try { org.json.JSONObject(p.getString(KEY_CHAPTERS, "{}") ?: "{}") } catch (e: Exception) { org.json.JSONObject() }
        if (map.length() > 2000) return
        map.put(prefix, index)
        p.edit().putString(KEY_CHAPTERS, map.toString()).apply()
    }

    /**
     * If [text] is a chapter of the current book seen before (opened from the contents,
     * or reached by reading on), make it the current chapter — so its place is kept and
     * the chapter after IT follows — and return its index; null if it is not.
     */
    fun adopt(context: Context, text: String): Int? {
        val p = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        if (p.getString(KEY_PATH, null) == null) return null
        val t = text.trim()
        val cur = p.getString(KEY_PREFIX, null)
        if (!cur.isNullOrEmpty() && t.startsWith(cur)) return p.getInt(KEY_INDEX, -1)
        val map = try { org.json.JSONObject(p.getString(KEY_CHAPTERS, "{}") ?: "{}") } catch (e: Exception) { return null }
        for (prefix in map.keys()) {
            if (prefix.isNotEmpty() && t.startsWith(prefix)) {
                val idx = map.getInt(prefix)
                p.edit().putInt(KEY_INDEX, idx).putString(KEY_PREFIX, prefix).apply()
                log(context, "adopt: this text is chapter $idx of the book")
                return idx
            }
        }
        return null
    }

    /** 2.27: reading-order index of chapter [text] (the chapter on the screen), or null — the session does NOT move. */
    fun indexOf(context: Context, text: String): Int? {
        val p = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        if (p.getString(KEY_PATH, null) == null) return null
        val t = text.trim()
        val cur = p.getString(KEY_PREFIX, null)
        if (!cur.isNullOrEmpty() && t.startsWith(cur)) return p.getInt(KEY_INDEX, -1).takeIf { it >= 0 }
        val map = try { org.json.JSONObject(p.getString(KEY_CHAPTERS, "{}") ?: "{}") } catch (e: Exception) { return null }
        for (prefix in map.keys()) if (prefix.isNotEmpty() && t.startsWith(prefix)) return map.getInt(prefix)
        return null
    }

    /** Reading-order index of the chapter being read, or -1. */
    fun currentIndex(context: Context): Int =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getInt(KEY_INDEX, -1)

    /** Path of the book being read, or null. */
    fun currentPath(context: Context): String? =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY_PATH, null)

    /** The book [text] belongs to (its file name) — character settings are kept per book; "" = not a book. */
    fun scopeFor(context: Context, text: String): String {
        val p = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val prefix = p.getString(KEY_PREFIX, null)
        val path = p.getString(KEY_PATH, null)
        val t = text.trim()
        if (path != null && !prefix.isNullOrEmpty() && t.startsWith(prefix)) return File(path).name
        // not the session's current chapter (the screen of another book, a chapter left behind): its book
        // is known by its beginning — before, such a text fell into the common "no book" settings, shared
        // by all books (a reset of characters there touched every book read that way)
        return context.getSharedPreferences(SCOPES, Context.MODE_PRIVATE).getString(prefixOf(t), null) ?: ""
    }

    fun clear(context: Context) =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().clear().apply()

    /** Is [text] the session's current chapter (no logging: asked often)? */
    fun isCurrent(context: Context, text: String): Boolean {
        val p = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val prefix = p.getString(KEY_PREFIX, null)
        return !prefix.isNullOrEmpty() && p.getString(KEY_PATH, null) != null && text.trim().startsWith(prefix)
    }

    /** Is [text] (just finished) the session's current chapter? */
    fun matches(context: Context, text: String): Boolean {
        val p = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val prefix = p.getString(KEY_PREFIX, null)
        val ok = prefix != null && p.getString(KEY_PATH, null) != null && prefix.isNotEmpty() && text.trim().startsWith(prefix)
        log(context, "matches=$ok; session=${prefix != null}; text begins «${text.trim().take(40)}», session begins «${prefix?.take(40)}»")
        return ok
    }

    /**
     * The chapter before ([dir] = -1) or after (+1) the current one, with real text; the session
     * moves to it. null at either end — unlike [nextChapter], the session is kept.
     */
    suspend fun stepChapter(context: Context, dir: Int): String? {
        val p = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val path = p.getString(KEY_PATH, null) ?: return null
        val index = p.getInt(KEY_INDEX, -1)
        if (index < 0) return null
        val file = File(path)
        if (!file.exists()) return null
        val parser = EbookParser(context)
        val publication = parser.openPublication(file).getOrNull() ?: return null
        val order = publication.readingOrder
        var i = index + dir
        while (i in order.indices) {
            val text = parser.extractText(publication, order[i]).getOrNull()?.trim()
            if (text != null && text.length >= MIN_CHAPTER_CHARS) {
                p.edit().putInt(KEY_INDEX, i).putString(KEY_PREFIX, prefixOf(text)).apply()
                rememberChapter(context, prefixOf(text), i)
                log(context, "step $dir: chapter $i")
                return text
            }
            i += dir
        }
        return null
    }

    /**
     * 2.17: the chapter before ([dir] = -1) or after (+1) chapter [from], with real text, to look at by eye
     * while the voice reads its own: the session does NOT move (the voice goes on to its own next chapter);
     * the chapter is only remembered, so that «Читать отсюда» can make it the session's later.
     */
    suspend fun peekChapter(context: Context, from: Int, dir: Int): Pair<Int, String>? {
        val p = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val path = p.getString(KEY_PATH, null) ?: return null
        if (from < 0) return null
        val file = File(path)
        if (!file.exists()) return null
        val parser = EbookParser(context)
        val publication = parser.openPublication(file).getOrNull() ?: return null
        val order = publication.readingOrder
        var i = from + dir
        while (i in order.indices) {
            val text = parser.extractText(publication, order[i]).getOrNull()?.trim()
            if (text != null && text.length >= MIN_CHAPTER_CHARS) {
                rememberChapter(context, prefixOf(text), i)
                return i to text
            }
            i += dir
        }
        return null
    }

    /** 2.18: chapter [i] of the current book to look at (search, a bookmark) — the session does NOT move. */
    suspend fun peekAt(context: Context, i: Int): String? {
        val p = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val path = p.getString(KEY_PATH, null) ?: return null
        val file = File(path)
        if (!file.exists()) return null
        val parser = EbookParser(context)
        val publication = parser.openPublication(file).getOrNull() ?: return null
        val link = publication.readingOrder.getOrNull(i) ?: return null
        val text = parser.extractText(publication, link).getOrNull()?.trim() ?: return null
        if (text.length < MIN_CHAPTER_CHARS) return null
        rememberChapter(context, prefixOf(text), i)
        return text
    }

    /** Chapter [i] (reading order) of the current book; the session moves to it. null if it has no text. */
    suspend fun chapterAt(context: Context, i: Int): String? {
        val p = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val path = p.getString(KEY_PATH, null) ?: return null
        val file = File(path)
        if (!file.exists()) return null
        val parser = EbookParser(context)
        val publication = parser.openPublication(file).getOrNull() ?: return null
        val link = publication.readingOrder.getOrNull(i) ?: return null
        val text = parser.extractText(publication, link).getOrNull()?.trim() ?: return null
        if (text.length < MIN_CHAPTER_CHARS) return null
        p.edit().putInt(KEY_INDEX, i).putString(KEY_PREFIX, prefixOf(text)).apply()
        rememberChapter(context, prefixOf(text), i)
        log(context, "search: chapter $i")
        return text
    }

    /**
     * Every chapter of the current book with real text, in order, for the search:
     * [block] gets (index, count, text) and returns false to stop. The session is not moved.
     */
    suspend fun forEachChapter(context: Context, block: suspend (Int, Int, String) -> Boolean) {
        val path = currentPath(context) ?: return
        val file = File(path)
        if (!file.exists()) return
        val parser = EbookParser(context)
        val publication = parser.openPublication(file).getOrNull() ?: return
        val order = publication.readingOrder
        for (i in order.indices) {
            val text = parser.extractText(publication, order[i]).getOrNull()?.trim() ?: continue
            if (text.length < MIN_CHAPTER_CHARS) continue
            if (!block(i, order.size, text)) return
        }
    }

    /** A chapter with real text: its place in the reading order, its title in the book's contents (if any), its text. */
    class TitledChapter(val index: Int, val title: String?, val text: String)

    /**
     * Every chapter of the current book with real text and its title from the table of contents
     * (the first entry pointing to that file), for saving the book to audio files. The session is not moved.
     */
    /** The open book's name fit for a folder name (its saved audio); null if no book is being read. */
    fun folderName(context: Context, bookPath: String? = null): String? {
        val path = bookPath ?: currentPath(context) ?: return null
        val name = context.getString(com.brahmadeo.supertonic.tts.R.string.export_book_default_name)
        val title = EbookManager.getRecentBooks(context).firstOrNull { it.path == path }?.let { EbookManager.displayTitle(context, it) }
            ?: EbookManager.readableTitle(EbookManager.originalName(context, path)) ?: name
        return AudioPublisher.safeName(title).ifEmpty { name }
    }

    suspend fun chaptersWithTitles(context: Context, bookPath: String? = null): List<TitledChapter> {
        val path = bookPath ?: currentPath(context) ?: return emptyList()
        val file = File(path)
        if (!file.exists()) return emptyList()
        val parser = EbookParser(context)
        val publication = parser.openPublication(file).getOrNull() ?: return emptyList()
        try {
        val order = publication.readingOrder
        // the contents and the reading order may spell one file differently (as in the outline)
        fun same(a: String, b: String) = a == b || a.endsWith("/$b") || b.endsWith("/$a") ||
            a.substringAfterLast('/') == b.substringAfterLast('/')
        val titles = HashMap<Int, String>()
        fun walk(links: List<org.readium.r2.shared.publication.Link>) {
            for (l in links) {
                val t = l.title?.replace(Regex("\\s+"), " ")?.trim()
                if (!t.isNullOrEmpty()) {
                    val p = l.url().toString().substringBefore('#')
                    val i = order.indexOfFirst { same(it.url().toString().substringBefore('#'), p) }
                    if (i >= 0 && i !in titles) titles[i] = t
                }
                walk(l.children)
            }
        }
        try { walk(publication.tableOfContents) } catch (e: Exception) { }
        val out = ArrayList<TitledChapter>()
        for (i in order.indices) {
            val text = parser.extractText(publication, order[i]).getOrNull()?.trim() ?: continue
            if (text.length < MIN_CHAPTER_CHARS) continue
            out.add(TitledChapter(i, titles[i] ?: order[i].title?.trim()?.takeIf { it.isNotEmpty() }, text))
        }
        return out
        } finally { try { publication.close() } catch (_: Exception) { } }
    }

    /** Text of the next chapter with real text (the session moves on to it), or null at the end. */
    /** The next chapter found ahead of time (the book, the chapter it follows, its index and text). */
    private class Peeked(val path: String, val after: Int, val index: Int, val text: String, val notes: Boolean)
    @Volatile private var peeked: Peeked? = null

    /**
     * The chapter after the current one, without moving the session: found while the end of the
     * current one is still playing, so its beginning can be voiced in time. [nextChapter] takes it
     * from here (the book is not opened twice).
     */
    suspend fun peekNextChapter(context: Context): String? {
        val p = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val path = p.getString(KEY_PATH, null) ?: return null
        val index = p.getInt(KEY_INDEX, -1)
        val notes = ReadingTools.footnotes(context)
        peeked?.let { if (it.path == path && it.after == index && it.notes == ReadingTools.footnotes(context)) return it.text }
        val file = File(path)
        if (!file.exists()) return null
        val parser = EbookParser(context)
        val publication = parser.openPublication(file).getOrNull() ?: return null
        try {
            val order = publication.readingOrder
            for (i in index + 1 until order.size) {
                val text = parser.extractText(publication, order[i]).getOrNull()?.trim()
                if (text == null || text.length < MIN_CHAPTER_CHARS) continue
                if (currentPath(context) == path && currentIndex(context) == index) peeked = Peeked(path, index, i, text, notes)
                return text
            }
            return null
        } finally { publication.close() }
    }

    suspend fun nextChapter(context: Context, completed: Boolean = false): String? {
        val p = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val path = p.getString(KEY_PATH, null) ?: return null
        val index = p.getInt(KEY_INDEX, -1)
        // found ahead of time while the end of the chapter played
        peeked?.takeIf { it.path == path && it.after == index && it.notes == ReadingTools.footnotes(context) }?.let { k ->
            peeked = null
            p.edit().putInt(KEY_INDEX, k.index).putString(KEY_PREFIX, prefixOf(k.text)).apply()
            rememberChapter(context, prefixOf(k.text), k.index)
            log(context, "next: chapter ${k.index} (found ahead)")
            return k.text
        }
        val file = File(path)
        if (!file.exists()) { log(context, "next: book file is gone: $path"); return null }
        val parser = EbookParser(context)
        val opened = parser.openPublication(file)
        val publication = opened.getOrNull()
        if (publication == null) { log(context, "next: cannot open book: ${opened.exceptionOrNull()?.message}"); return null }
        val order = publication.readingOrder
        log(context, "next: current $index, reading order has ${order.size} files")
        var failed = false
        for (i in index + 1 until order.size) {
            val res = parser.extractText(publication, order[i])
            if (res.isFailure) failed = true
            val text = res.getOrNull()?.trim()
            log(context, "  file $i: ${text?.length ?: -1} chars ${res.exceptionOrNull()?.message ?: ""}")
            if (text == null || text.length < MIN_CHAPTER_CHARS) continue
            p.edit().putInt(KEY_INDEX, i).putString(KEY_PREFIX, prefixOf(text)).apply()
            rememberChapter(context, prefixOf(text), i)
            return text
        }
        if (completed && !failed && index in order.indices) ReadingTools.finish(context, file.name)
        clear(context)   // end of the book
        return null
    }
}
