package com.brahmadeo.supertonic.tts.utils

import android.content.Context
import java.io.File

/**
 * 3.25: «Незнакомые слова книги» — the names and rare words of a book that no dictionary has, with the stress the
 * network gives them ([NetStress]): heard and put right once, a name is then said right in the whole book.
 */
object BookWords {
    /** A word as the book has it (lowercase), how many times, and whether it is written with a capital. */
    class Form(val word: String, val count: Int, val capital: Boolean)

    /** One word in its forms («тиходонск», «тиходонска»), the most frequent first; [marked]: the first one's stress («тиход+онск»). */
    class Item(val forms: List<Form>, val marked: String, val sure: Float) {
        val count = forms.sumOf { it.count }
        val doubt get() = sure < NetStress.DOUBT
    }

    private class Tally { var all = 0; var capital = 0 }

    private val WORD = Regex("[\\p{L}\\p{M}+]+")
    private val INVISIBLE = Regex("[\u00AD\u200B-\u200F\u2060-\u2064\u034F\uFEFF]")

    /** The words of [text] into [into]; those in capitals (headings, abbreviations) and with a stress of the book's own are not taken. */
    private fun count(text: String, into: HashMap<String, Tally>) {
        for (m in WORD.findAll(INVISIBLE.replace(text, ""))) {
            val w = m.value
            val lower = w.lowercase()
            if (!NetStress.fits(lower)) continue
            if (w[1].isUpperCase()) continue
            val t = into.getOrPut(lower) { Tally() }
            t.all++
            if (w[0].isUpperCase()) t.capital++
        }
    }

    internal fun forms(texts: List<String>): List<Form> {
        val m = HashMap<String, Tally>()
        texts.forEach { count(it, m) }
        return m.map { (w, t) -> Form(w, t.all, t.capital * 2 > t.all) }
    }

    /** What a form may end with after the part all its forms share. */
    private val ENDINGS = (" а я у ю е ы и о ь й ой ей ою ею ом ем ым им ых их ый ий ая яя ое ее ые ие ую юю ого его ому ему ам ям ами ями ах ях ыми ими ов ев")
        .split(' ').toSet()

    private fun shared(a: String, b: String): Int {
        var i = 0
        while (i < a.length && i < b.length && a[i] == b[i]) i++
        return i
    }

    /**
     * Forms of one word together: the same start (four letters and more), usual endings after it, and the same
     * stress in it — two words alike or a form stressed otherwise stay apart.
     */
    internal fun group(forms: List<Form>, stress: Map<String, NetStress.Hit>): List<Item> {
        val out = ArrayList<Item>()
        var now = ArrayList<Form>()
        var start = 0
        fun flush() {
            if (now.isEmpty()) return
            val f = now.sortedWith(compareByDescending<Form> { it.count }.thenBy { it.word.length })
            // the stress of the group is as doubtful as that of its least sure form
            out += Item(f, stress.getValue(f[0].word).word, f.minOf { stress.getValue(it.word).sure })
            now = ArrayList()
        }
        for (f in forms.filter { it.word in stress }.sortedBy { it.word }) {
            val mark = stress.getValue(f.word).word
            if (now.isNotEmpty()) {
                val n = minOf(start, shared(now[0].word, f.word))
                val at = mark.indexOf('+')
                val same = stress.getValue(now[0].word).word
                if (n >= 4 && now.all { it.word.substring(n) in ENDINGS } && f.word.substring(n) in ENDINGS &&
                    now.all { it.capital == f.capital } && at in 0 until n && same.take(n + 1) == mark.take(n + 1)) {
                    now += f; start = n
                    continue
                }
                flush()
            }
            now = arrayListOf(f); start = f.word.length
        }
        flush()
        return out
    }

    /** Doubtful ones first, then by how often they are met. */
    internal fun order(items: List<Item>): List<Item> =
        items.sortedWith(compareByDescending<Item> { it.doubt }.thenByDescending { it.count }.thenBy { it.forms[0].word })

    /**
     * The reader's [stressed] («меж+уев») for the form [word]: the same for the [others] whose shared start holds the
     * stress («меж+уева», not «меж+а»); another pronunciation than a stress is for this form only. Form → how it is said.
     */
    fun spread(word: String, stressed: String, others: List<String>): Map<String, String> {
        val out = LinkedHashMap<String, String>()
        out[word] = stressed
        fun e(s: String) = s.replace('ё', 'е')
        val letters = stressed.replace("+", "")
        if (e(letters) != e(word) || stressed.count { it == '+' } > 1) return out
        val at = stressed.indexOf('+').takeIf { it >= 0 } ?: letters.indexOf('ё').takeIf { it >= 0 } ?: return out
        for (o in others) {
            val n = shared(e(word), e(o))
            if (o == word || at >= n) continue
            val start = letters.substring(0, n)
            out[o] = start.substring(0, at) + "+" + start.substring(at) + o.substring(n)
        }
        return out
    }

    /** Does something the text goes through before the network know [lower] (as the book writes it: [capital])? */
    private fun known(lower: String, capital: Boolean): Boolean {
        if (AccentDictionaryManager.knows(lower) || NetStress.isHomograph(lower)) return true
        val w = if (capital) lower.replaceFirstChar { it.uppercase() } else lower
        if (capital && ForeignNames.lookup("и $w", 2, w) != null) return true
        // the user's own rules, church Slavonic, «-сший»: they write another word or put a stress
        return LexiconManager.apply(w) != w || ChurchSlavonic.apply(w) != w || SshWords.apply(w) != w
    }

    /** The book's unknown words; null — the book does not open. [progress]: chapters read, of how many. */
    suspend fun of(context: Context, path: String, progress: (Int, Int) -> Unit): List<Item>? {
        LexiconManager.load(context)
        AccentDictionaryManager.load(context)
        for (i in 0 until 100) { if (!AccentDictionaryManager.isLoading()) break; kotlinx.coroutines.delay(100) }
        val parser = EbookParser(context)
        val publication = parser.openPublication(File(path)).getOrNull() ?: return null
        val tally = HashMap<String, Tally>()
        try {
            val order = publication.readingOrder
            for ((i, link) in order.withIndex()) {
                kotlinx.coroutines.yield()
                parser.extractText(publication, link).getOrNull()?.let { count(it, tally) }
                progress(i + 1, order.size)
            }
        } finally { try { publication.close() } catch (_: Exception) { } }
        val forms = tally.map { (w, t) -> Form(w, t.all, t.capital * 2 > t.all) }.filter { !known(it.word, it.capital) }
        return order(group(forms, NetStress.stress(forms.map { it.word })))
    }
}
