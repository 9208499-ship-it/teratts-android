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
        class Group(val forms: ArrayList<Form>, var start: Int)
        val byStart = LinkedHashMap<String, ArrayList<Group>>()
        for (f in forms.filter { it.word in stress }.sortedBy { it.word }) {
            val mark = stress.getValue(f.word).word
            val at = mark.indexOf('+')
            val near = byStart.getOrPut(f.word.take(4)) { ArrayList() }
            var home: Group? = null
            for (g in near) {
                val first = g.forms[0]
                val n = minOf(g.start, shared(first.word, f.word))
                if (n >= 4 && first.capital == f.capital && at in 0 until n && f.word.substring(n) in ENDINGS &&
                    stress.getValue(first.word).word.take(n + 1) == mark.take(n + 1) && g.forms.all { it.word.substring(n) in ENDINGS }) {
                    g.start = n; home = g
                    break
                }
            }
            if (home != null) home.forms += f else near += Group(arrayListOf(f), f.word.length)
        }
        return byStart.values.flatten().map { g ->
            val f = g.forms.sortedWith(compareByDescending<Form> { it.count }.thenBy { it.word.length })
            // as doubtful as its least sure form
            Item(f, stress.getValue(f[0].word).word, f.minOf { stress.getValue(it.word).sure })
        }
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

    /** The book's unknown words; null — the book does not open; throws when the network does not answer. [progress]: chapters read, of how many. */
    suspend fun of(context: Context, path: String, progress: (Int, Int) -> Unit): List<Item>? {
        // put right already — also while the own dictionary is switched off
        val own = LexiconManager.load(context).filter { !it.isRegex }.map { it.term.trim().lowercase() }.toHashSet()
        AccentDictionaryManager.load(context)
        for (i in 0 until 100) { if (!AccentDictionaryManager.isLoading()) break; kotlinx.coroutines.delay(100) }
        val parser = EbookParser(context)
        val publication = parser.openPublication(File(path)).getOrNull() ?: return null
        val tally = HashMap<String, Tally>()
        try {
            val order = publication.readingOrder
            for ((i, link) in order.withIndex()) {
                kotlinx.coroutines.yield()
                parser.extractText(publication, link).getOrNull()?.let { text ->
                    count(text, tally)
                    BookSpeech.notes(context, File(path).name, text).forEach { count(it, tally) }
                }
                progress(i + 1, order.size)
            }
        } finally { try { publication.close() } catch (_: Exception) { } }
        val forms = ArrayList<Form>()
        for ((w, t) in tally) {
            kotlinx.coroutines.yield()
            val f = Form(w, t.all, t.capital * 2 > t.all)
            if (w !in own && !known(w, f.capital)) forms += f
        }
        val stress = HashMap<String, NetStress.Hit>()
        for (part in forms.map { it.word }.chunked(64)) {
            kotlinx.coroutines.yield()
            stress += NetStress.stress(part, must = true)
        }
        return order(group(forms, stress))
    }
}
