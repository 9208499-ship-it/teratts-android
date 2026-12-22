package com.brahmadeo.supertonic.tts.utils

import android.content.Context
import android.net.Uri
import org.json.JSONArray
import org.json.JSONObject

/**
 * 2.41 (as calibre keeps the places in books): one file with what the reader made — to move it to another
 * phone or keep it. In it: the places reached in the books, the quotes (bookmarks) with their notes, each
 * book's voice and pace, its characters' voices, the stresses chosen in phrases, the user's own dictionary,
 * the listening statistics and what to skip in reading (3.6).
 * Not the books themselves: they are known by their content (book_<hash>), so the same file added on the
 * other phone gets its place back.
 *
 * Restoring adds, it does not wipe: what is on the phone stays; of two places in one book the later one
 * wins; a quote already there keeps its note (the copy's note is taken only where there is none).
 */
object ReadingBackup {
    private const val FORMAT = "teratts-reading"
    /** 3.6: the listening statistics and «Что пропускать» — some of the store's entries ([ReadingTools.copied]). */
    private const val TOOLS = "ReadingTools"
    /** Kept whole (added where the phone has no such entry). */
    private val FIXED = listOf("TeraBookPositions", "TeraReadingPositions", "BookVoice", "StressHere", TOOLS)
    /** The characters' voices, names, paces: one store per book («…@<hash of the book>») and a common one. */
    private val PER_BOOK = listOf("TeraCharacterVoices", "TeraCharacterAliases", "TeraCharacterSpeeds", "TeraCharacterManual")

    private fun stores(c: Context): List<String> {
        val dir = java.io.File(c.applicationInfo.dataDir, "shared_prefs")
        val names = (dir.list() ?: emptyArray()).filter { it.endsWith(".xml") }.map { it.removeSuffix(".xml") }
        return FIXED + names.filter { n -> PER_BOOK.any { n == it || n.startsWith("$it@") } }.sorted()
    }

    private fun known(name: String) = name in FIXED || PER_BOOK.any { name == it || name.startsWith("$it@") }
    /** The phone's own «now» — not carried over. */
    private val SKIP = setOf("last_pos_prefix", "last_pos_index", "last_pos_time")

    class Result(val places: Int, val quotes: Int, val other: Int, val words: Int)

    fun make(c: Context): String {
        ReadingTools.listen(c, 0, true)      // the last seconds heard are written down first
        val prefs = JSONObject()
        for (name in stores(c)) {
            val o = JSONObject()
            // (in one order always: the automatic copy tells by the content whether anything changed)
            for ((k, v) in c.getSharedPreferences(name, Context.MODE_PRIVATE).all.toSortedMap()) {
                if (k in SKIP || v == null) continue
                if (name == TOOLS && ReadingTools.copied(k) == null) continue
                o.put(k, when (v) {
                    is String -> JSONObject().put("t", "s").put("v", v)
                    is Int -> JSONObject().put("t", "i").put("v", v)
                    is Long -> JSONObject().put("t", "l").put("v", v)
                    is Float -> JSONObject().put("t", "f").put("v", v.toDouble())
                    is Boolean -> JSONObject().put("t", "b").put("v", v)
                    is Set<*> -> JSONObject().put("t", "set").put("v", JSONArray(v.map { it.toString() }.sorted()))
                    else -> continue
                })
            }
            prefs.put(name, o)
        }
        val lex = JSONArray()
        for (it in LexiconManager.load(c)) lex.put(JSONObject().put("term", it.term).put("rep", it.replacement)
            .put("ic", it.ignoreCase).put("re", it.isRegex))
        return JSONObject().put("format", FORMAT).put("version", 1).put("made", System.currentTimeMillis())
            .put("prefs", prefs).put("quotes", Quotes.toJson(c)).put("lexicon", lex).toString(1)
    }

    /** Nothing of the reader's in the copy: no places, quotes, voices or rules (a fresh app). */
    fun isEmpty(copy: JSONObject): Boolean {
        val prefs = copy.optJSONObject("prefs")
        return (prefs == null || prefs.keys().asSequence().all { (prefs.optJSONObject(it)?.length() ?: 0) == 0 }) &&
            (copy.optJSONArray("quotes")?.length() ?: 0) == 0 && (copy.optJSONArray("lexicon")?.length() ?: 0) == 0
    }

    fun save(c: Context, uri: Uri): Boolean = try {
        c.contentResolver.openOutputStream(uri, "wt")?.use { it.write(make(c).toByteArray(Charsets.UTF_8)) } != null
    } catch (e: Exception) { false }

    /** null — not a TeraTTS copy (or unreadable). */
    fun restore(c: Context, uri: Uri): Result? {
        val text = try { c.contentResolver.openInputStream(uri)?.use { it.readBytes().toString(Charsets.UTF_8) } } catch (e: Exception) { null } ?: return null
        val root = try { JSONObject(text) } catch (e: Exception) { return null }
        if (root.optString("format") != FORMAT) return null
        var places = 0; var other = 0
        ReadingTools.listen(c, 0, true)      // the seconds still in memory are not added on top of the copy's
        val prefs = root.optJSONObject("prefs") ?: JSONObject()
        for (name in prefs.keys()) {
            if (!known(name)) continue
            val o = prefs.optJSONObject(name) ?: continue
            val p = c.getSharedPreferences(name, Context.MODE_PRIVATE)
            val have = p.all
            val e = p.edit()
            for (k in o.keys()) {
                if (k in SKIP) continue
                val item = o.optJSONObject(k) ?: continue
                val mine = have[k]
                if (name == TOOLS) {
                    if (ReadingTools.copied(k) != item.optString("t")) continue
                    val copy: Any = when (item.optString("t")) {
                        "l" -> item.optLong("v").takeIf { it in 1..86_400_000L } ?: continue
                        "set" -> item.optJSONArray("v")?.let { a -> (0 until a.length()).map { a.optString(it) }.toSet() } ?: continue
                        else -> item.optBoolean("v")
                    }
                    when (val v = if (mine == null) copy else ReadingTools.merged(k, mine, copy)) {
                        is Long -> e.putLong(k, v)
                        is Set<*> -> e.putStringSet(k, v.map { it.toString() }.toSet())
                        is Boolean -> e.putBoolean(k, v)
                        else -> continue
                    }
                    other++
                    continue
                }
                if (mine != null) {
                    // a book's place: the later one wins
                    val newer = name == "TeraBookPositions" && (mine as? String)?.let { m ->
                        val a = try { JSONObject(m).optLong("time") } catch (_: Exception) { 0L }
                        val b = try { JSONObject(item.optString("v")).optLong("time") } catch (_: Exception) { 0L }
                        b > a
                    } == true
                    if (!newer) continue
                }
                when (item.optString("t")) {
                    "s" -> e.putString(k, item.optString("v"))
                    "i" -> e.putInt(k, item.optInt("v"))
                    "l" -> e.putLong(k, item.optLong("v"))
                    "f" -> e.putFloat(k, item.optDouble("v").toFloat())
                    "b" -> e.putBoolean(k, item.optBoolean("v"))
                    "set" -> e.putStringSet(k, item.optJSONArray("v")?.let { a -> (0 until a.length()).map { a.optString(it) }.toSet() } ?: emptySet())
                    else -> continue
                }
                if (name == "TeraBookPositions") places++ else other++
            }
            e.apply()
        }
        ReadingTools.load(c)      // «Что пропускать» from the copy works at once
        val quotes = Quotes.merge(c, root.optJSONArray("quotes") ?: JSONArray())
        var words = 0
        root.optJSONArray("lexicon")?.let { a ->
            val list = LexiconManager.load(c).toMutableList()
            val known = list.map { it.term.lowercase() to it.isRegex }.toMutableSet()
            for (i in 0 until a.length()) {
                val o = a.optJSONObject(i) ?: continue
                val term = o.optString("term"); if (term.isEmpty()) continue
                val key = term.lowercase() to o.optBoolean("re")
                if (key in known) continue
                known.add(key)
                list.add(LexiconItem(term = term, replacement = o.optString("rep"), ignoreCase = o.optBoolean("ic", true), isRegex = o.optBoolean("re")))
                words++
            }
            if (words > 0) LexiconManager.save(c, list)
        }
        return Result(places, quotes, other, words)
    }
}
