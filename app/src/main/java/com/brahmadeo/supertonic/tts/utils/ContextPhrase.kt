package com.brahmadeo.supertonic.tts.utils

/**
 * 1.91: a dictionary phrase as a context rule (owner, 4.12.2026: «все/всё» set off by commas never
 * matched; he wants the word two places away, or anywhere further in the sentence).
 *
 * A phrase rule whose replacement has as many words as the phrase is applied word by word:
 *  - between the words of the phrase may stand punctuation, not only spaces («все, кто» is found by
 *    «все кто»), but never the end of a sentence (. ! ? …);
 *  - «…» (or «...») in the phrase is any number of words, within the same sentence: «все … знают»
 *    finds «Все, кто был там, знают»;
 *  - only the words change, each to its own word of the replacement; the punctuation stays where it
 *    was, and the words that «…» stood for are left as they are.
 * Pure Kotlin (no Android) — tested on the desktop JVM.
 */
object ContextPhrase {
    const val GAP = "…"

    /** The phrase's words with «...» written as «…»; null if it is not a phrase. */
    fun tokens(phrase: String): List<String>? {
        val t = phrase.trim().replace("...", " $GAP ").replace(GAP, " $GAP ")
            .split(Regex("\\s+")).filter { it.isNotEmpty() }
        // a gap at the very start or end means nothing
        val trimmed = t.dropWhile { it == GAP }.dropLastWhile { it == GAP }
        // two gaps in a row are one
        val out = ArrayList<String>()
        for (w in trimmed) if (!(w == GAP && out.lastOrNull() == GAP)) out += w
        return out.takeIf { it.size > 1 }
    }

    /**
     * The rule as a context rule: (phrase words, replacement words), or null when it is not one
     * (a single word; the replacement has other words than the phrase — then the phrase is replaced
     * whole, as before 1.91; a gap in one but not at the same place in the other).
     */
    fun compile(term: String, replacement: String): Pair<List<String>, List<String>>? {
        val a = tokens(term) ?: return null
        val b = tokens(replacement) ?: return null
        if (a.size != b.size) return null
        for (i in a.indices) if ((a[i] == GAP) != (b[i] == GAP)) return null
        return a to b
    }

    private fun wordChar(c: Char) = c.isLetterOrDigit() || c == '_' || c == '́' || c == '+'

    private fun sentenceEnd(c: Char) = c == '.' || c == '!' || c == '?' || c == '…' || c == '\n' || c == ' '

    /** Words of [text]: (start, end); a hyphen between letters stays inside a word («кто-то»). */
    private fun words(text: String): List<IntRange> {
        val out = ArrayList<IntRange>()
        var i = 0
        while (i < text.length) {
            if (!wordChar(text[i])) { i++; continue }
            val st = i
            while (i < text.length && (wordChar(text[i]) ||
                    (text[i] == '-' && i + 1 < text.length && wordChar(text[i + 1]) && i > st))) i++
            out += st until i
        }
        return out
    }

    /**
     * [text] with every find of the context rule ([find] words, [with] words) replaced word by word;
     * [keepCase] — how a found word passes its case on to its replacement (null: as written).
     */
    fun apply(text: String, find: List<String>, with: List<String>, ignoreCase: Boolean,
              keepCase: ((String, String) -> String)?): String {
        if (find.isEmpty() || find[0] == GAP) return text
        val ws = words(text)
        if (ws.size < 2) return text
        // a sentence ends between word k and k+1
        val endAfter = BooleanArray(ws.size) { k ->
            k + 1 < ws.size && (ws[k].last + 1 until ws[k + 1].first).any { sentenceEnd(text[it]) }
        }
        fun word(k: Int) = text.substring(ws[k].first, ws[k].last + 1)
        fun same(k: Int, t: String) = word(k).equals(t, ignoreCase)
        val put = HashMap<Int, String>()   // word index → its replacement
        for (s in ws.indices) {
            if (s in put || !same(s, find[0])) continue
            val hit = ArrayList<Pair<Int, Int>>()   // (word index, token index)
            hit += s to 0
            var pos = s
            var gap = false
            var ok = true
            for (t in 1 until find.size) {
                if (find[t] == GAP) { gap = true; continue }
                var q = pos + 1
                var found = -1
                while (q < ws.size && !endAfter[q - 1]) {
                    if (same(q, find[t]) && q !in put) { found = q; break }
                    if (!gap) break
                    q++
                }
                if (found < 0) { ok = false; break }
                hit += found to t
                pos = found
                gap = false
            }
            if (!ok) continue
            for ((k, t) in hit) put[k] = with[t]
        }
        if (put.isEmpty()) return text
        val sb = StringBuilder(text.length + 16)
        var last = 0
        for (k in put.keys.sorted()) {
            val r = ws[k]
            val found = word(k)
            val rep = put.getValue(k)
            sb.append(text, last, r.first).append(if (keepCase != null) keepCase(found, rep) else rep)
            last = r.last + 1
        }
        return sb.append(text, last, text.length).toString()
    }
}
