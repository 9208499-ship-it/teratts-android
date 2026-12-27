package com.brahmadeo.supertonic.tts.utils

/**
 * 3.21: places where a Russian word may be broken, marked with soft hyphens (they are not seen until a line
 * ends there). Android has its own rules for Russian only since version 13: on older phones no word was
 * ever broken, and text justified to the width had wide gaps between the words.
 */
object SoftHyphens {
    const val SHY = '\u00AD'
    private const val STRESS = '\u0301'
    private const val VOWELS = "аеёиоуыэюя"
    private const val MARKS = "йьъ"

    private fun cyr(c: Char) = c in 'а'..'я' || c in 'А'..'Я' || c == 'ё' || c == 'Ё'

    /** The letters of [w] a break may stand before (the rules of P. Khristov: a vowel on both sides, two letters at least). */
    internal fun breaks(w: String): List<Int> {
        val s = w.lowercase()
        val n = s.length
        if (n < 4) return emptyList()
        fun v(i: Int) = i in 0 until n && s[i] in VOWELS
        fun m(i: Int) = i in 0 until n && s[i] in MARKS
        fun k(i: Int) = i in 0 until n && s[i] !in VOWELS && s[i] !in MARKS
        val out = ArrayList<Int>()
        for (i in 2..n - 2) {
            if (m(i)) continue                                                   // й, ь, ъ stay with the letter before
            if ((0 until i).none { v(it) } || (i until n).none { v(it) }) continue
            val ok = m(i - 1) ||                                                 // боль-шой, май-ка
                v(i - 1) && v(i) ||                                              // ге-ометрия, вли-яние
                v(i - 1) && k(i) && v(i + 1) ||                                  // мо-локо
                k(i - 1) && k(i) && v(i - 2) && (v(i + 1) || k(i + 1)) && !(k(i + 1) && k(i + 2) && v(i + 3)) ||   // кар-ман, сес-тра
                k(i - 1) && k(i) && k(i - 2) && v(i - 3) && k(i + 1) && v(i + 2)                                    // чув-ств, мон-стр: two and two
            if (ok) out.add(i)
        }
        return out
    }

    /** [text] with soft hyphens in its Russian words, and where each letter of [text] stands in it. */
    fun mark(text: String): Pair<String, IntArray> {
        val sb = StringBuilder(text.length + text.length / 3)
        val at = IntArray(text.length + 1)
        var i = 0
        while (i < text.length) {
            if (!cyr(text[i])) { at[i] = sb.length; sb.append(text[i]); i++; continue }
            var e = i
            var ready = false                                                    // the book brought its own soft hyphens
            while (e < text.length && (cyr(text[e]) || text[e] == STRESS || text[e] == SHY)) { if (text[e] == SHY) ready = true; e++ }
            val word = text.substring(i, e)
            val letters = word.filter { cyr(it) }
            // АЭС, ГОСТ are not broken
            val br = if (ready || letters.length > 1 && letters.all { it.isUpperCase() }) emptyList() else breaks(letters)
            var l = 0
            for (j in i until e) {
                if (cyr(text[j])) { if (l in br) sb.append(SHY); l++ }
                at[j] = sb.length
                sb.append(text[j])
            }
            i = e
        }
        at[text.length] = sb.length
        return sb.toString() to at
    }
}
