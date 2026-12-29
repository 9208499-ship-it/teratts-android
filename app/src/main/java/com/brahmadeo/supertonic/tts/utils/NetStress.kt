package com.brahmadeo.supertonic.tts.utils

import android.content.Context
import android.util.Log
import com.brahmadeo.supertonic.tts.SupertonicTTS

/**
 * 3.25: the stress of words no dictionary has — names, places, slang: before it the voice guessed them itself.
 * A small network (RUAccent 2.0, MIT, rust/src/stressnet.rs) tells it by the word's letters. The dictionaries go
 * first (the user's own, the common one, the built-in): on some common words the network is surely wrong
 * («дер+ёвня»). Without the built-in dictionary it stresses every word but the homographs.
 */
object NetStress {
    /** [word] with «+» before the stressed vowel (and «ё» put in); [sure] 0…1. */
    class Hit(val word: String, val sure: Float)

    private const val PREFS = "NetStress"
    private const val VOWELS = "аеёиоуыэюя"
    /** Below this a stress is worth checking by ear («Незнакомые слова книги»). */
    const val DOUBT = 0.85f

    @Volatile private var app: Context? = null
    @Volatile var on = true
        private set

    /** The network itself (tests put their own): lowercase words, one per line → «сл+ово<tab>0.97» for each. */
    @Volatile var net: (String) -> String? = { SupertonicTTS.netStress(it) }

    /**
     * Words of two readings (this app's homographs and RUAccent's, spelled with «е»): decided by the sentence,
     * never here. Read at the first need and waited for: without the list a homograph would get one stress for good.
     */
    @Volatile private var leave: Set<String>? = null

    fun load(context: Context) {
        if (app != null) return
        val c = context.applicationContext
        on = c.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean("on", true)
        app = c
    }

    fun set(context: Context, value: Boolean) {
        on = value
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean("on", value).apply()
    }

    private fun leave(): Set<String>? = leave ?: synchronized(this) {
        leave ?: try {
            app?.assets?.open("stress/leave.txt")?.bufferedReader(Charsets.UTF_8)
                ?.useLines { l -> l.filter { it.isNotEmpty() }.toHashSet() }?.also { leave = it }
        } catch (e: Exception) { Log.w("NetStress", "leave.txt: ${e.message}"); null }
    }

    internal fun leaveForTest(words: Set<String>?) { leave = words; cache.clear() }

    /** Two readings: the sentence decides. */
    fun isHomograph(lower: String): Boolean = leave()?.contains(lower.replace('ё', 'е')) ?: true

    /** A Russian word (lowercase) where the stress is a question: two vowels and more. */
    fun fits(lower: String): Boolean =
        lower.length in 3..38 && lower.all { it in 'а'..'я' || it == 'ё' } && lower.count { it in VOWELS } > 1

    private val cache = object : LinkedHashMap<String, Hit>(256, 0.75f, true) {
        override fun removeEldestEntry(e: MutableMap.MutableEntry<String, Hit>?) = size > 6000
    }

    /** The stress of each of [words] (lowercase) the network has an answer for; [must]: its failure is an error, not silence. */
    fun stress(words: Collection<String>, must: Boolean = false): Map<String, Hit> {
        val out = HashMap<String, Hit>()
        val ask = ArrayList<String>()
        synchronized(cache) { for (w in words) { val h = cache[w]; if (h != null) out[w] = h else if (fits(w) && !isHomograph(w)) ask += w } }
        for (part in ask.distinct().chunked(64)) {
            val lines = try { net(part.joinToString("\n"))?.split('\n') } catch (e: Throwable) { null }
            if (lines == null || lines.size != part.size) { if (must) error("the stress network does not answer"); break }
            for ((w, l) in part.zip(lines)) {
                val t = l.indexOf('\t'); if (t < 2) continue
                val h = Hit(l.substring(0, t), l.substring(t + 1).toFloatOrNull() ?: 0f)
                // the same letters and nothing else
                if (h.word.replace("+", "").replace('ё', 'е') != w.replace('ё', 'е')) continue
                out[w] = h
                synchronized(cache) { cache[w] = h }
            }
        }
        return out
    }

    /** For reading: the word with its stress as the dictionary writes it (an accent mark), or null. */
    fun lookup(lower: String): String? {
        if (!on || !fits(lower)) return null
        val h = stress(listOf(lower))[lower] ?: return null
        return acute(h.word)
    }

    /** «сл+ово» → «сло́во». */
    fun acute(marked: String): String {
        val i = marked.indexOf('+')
        return if (i < 0 || i + 1 >= marked.length) marked else marked.substring(0, i) + marked[i + 1] + "\u0301" + marked.substring(i + 2)
    }
}
