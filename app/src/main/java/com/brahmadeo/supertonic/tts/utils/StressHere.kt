package com.brahmadeo.supertonic.tts.utils

import android.content.Context
import org.json.JSONObject

/**
 * 2.07: «Исправить только здесь» — the stress of one homograph in one phrase, chosen by the reader
 * (the program chose «за́мок» where «замо́к» was meant): only that place, not the word everywhere
 * (the dictionary does that). Kept by the phrase as it goes to the engine (normalised), the word and
 * which of its occurrences in the phrase it is.
 */
object StressHere {
    private const val PREFS = "StressHere"

    /**
     * 2.08: the place is the book, the chapter (its whole text, not its beginning) and the phrase's number
     * in it: the same phrase again in the chapter, in another chapter or another book keeps the program's
     * own choice. [chapterText]: the chapter as it is read.
     */
    fun place(c: Context, chapterText: String): String =
        BookSession.scopeFor(c, chapterText) + "|" + BookPrep.textKey(chapterText)

    /**
     * The key of the phrase [phrase] of [chapterText]; a choice kept the 2.07 / 2.08 way (by the phrase
     * alone / by the book and the chapter's beginning) moves to it — the first time that phrase is met,
     * so a repeat of the same phrase later does not take it.
     */
    fun keyFor(c: Context, chapterText: String, phrase: Int, normalizedPhrase: String): String {
        // 3.25: without the stress marks: a name put into the dictionary does not lose the choices of its phrases
        val k = key(place(c, chapterText), phrase, unmarked(normalizedPhrase))
        val sp = c.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        if (sp.contains(k) || sp.all.isEmpty()) return k
        val start = chapterText.trim().take(160)
        val s08 = BookSession.scopeFor(c, chapterText) + "|" + Integer.toHexString(start.hashCode()) + "\n" + normalizedPhrase
        val k08 = Integer.toHexString(s08.hashCode()) + "_" + s08.length
        val k24 = key(place(c, chapterText), phrase, normalizedPhrase)
        val k07 = Integer.toHexString(normalizedPhrase.hashCode()) + "_" + normalizedPhrase.length
        synchronized(this) {
            if (sp.contains(k)) return k
            for (old in listOf(k24, k08, k07)) {
                val v = sp.getString(old, null) ?: continue
                sp.edit().putString(k, v).remove(old).apply()
                break
            }
        }
        return k
    }

    fun key(place: String, phrase: Int, normalizedPhrase: String): String {
        val s = place + "#" + phrase + "\n" + normalizedPhrase
        return Integer.toHexString(s.hashCode()) + "_" + s.length
    }

    internal fun unmarked(s: String) = s.replace("+", "").replace("\u0301", "").replace('ё', 'е').replace('Ё', 'Е')

    private fun base(w: String) = w.replace("+", "").replace("́", "").lowercase().replace('ё', 'е')

    /** word|n → the variant chosen ('+' marked), for the phrase [key]. */
    fun get(c: Context, key: String): Map<String, String> = try {
        val o = JSONObject(c.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(key, null) ?: "{}")
        o.keys().asSequence().associateWith { o.getString(it) }
    } catch (e: Exception) { emptyMap() }

    /** [variant] null — back to the program's own choice. */
    fun set(c: Context, key: String, word: String, nth: Int, variant: String?) {
        val m = get(c, key).toMutableMap()
        val k = "${base(word)}|$nth"
        if (variant == null) m.remove(k) else m[k] = variant
        val p = c.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
        if (m.isEmpty()) p.remove(key) else p.putString(key, JSONObject(m as Map<*, *>).toString())
        p.apply()
    }

    /** Changes when any choice does. */
    fun stamp(c: Context): Int = java.util.TreeMap(c.getSharedPreferences(PREFS, Context.MODE_PRIVATE).all).toString().hashCode()

    fun has(c: Context) = c.getSharedPreferences(PREFS, Context.MODE_PRIVATE).all.isNotEmpty()

    /** [marked] (the phrase [key] with the program's stress) with the reader's choices put in. */
    fun applyTo(c: Context, key: String, marked: String): String {
        val chosen = get(c, key)
        if (chosen.isEmpty()) return marked
        val seen = HashMap<String, Int>()
        return WORD.replace(marked) { m ->
            val b = base(m.value)
            val n = seen.getOrDefault(b, 0)
            seen[b] = n + 1
            chosen["$b|$n"]?.let { StressContext.withStressOf(m.value.replace("+", "").replace("\u0301", ""), it) } ?: m.value
        }
    }

    val WORD = Regex("[\\p{L}\\p{M}+]+")
}
