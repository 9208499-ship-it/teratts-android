package com.brahmadeo.supertonic.tts.utils

import java.io.InputStream
import java.util.zip.GZIPInputStream

/** 3.16: what a word of the text is looked up by in a dictionary: «шёл» → «идти», «went» → «went», «wanted» → «want». */
object WordForms {

    /** As the headings are compared: small letters, «ё» as «е», no stress marks, one space, no signs at the ends. */
    fun key(s: String): String {
        val sb = StringBuilder(s.length)
        for (c0 in s) {
            val c = c0.lowercaseChar()
            when {
                c == 'ё' -> sb.append('е')
                c == '\u0301' || c == '\u0300' || c == '\u00AD' || c == '\u200B' -> {}
                c == '’' || c == '‘' || c == '`' -> sb.append('\'')
                c == '‑' || c == '‐' -> sb.append('-')
                c.isWhitespace() || c == '\u00A0' -> if (sb.isNotEmpty() && !sb.endsWith(" ")) sb.append(' ')
                else -> sb.append(c)
            }
        }
        return sb.trim { !it.isLetterOrDigit() }.toString().ifEmpty { s.trim().lowercase() }
    }

    /** The dictionary words of a Russian form ([table] — assets/dict/lemmas.gz, made by tools/gen_lemmas.py); [k] is a [key]. */
    fun russian(table: InputStream, k: String): List<String> {
        if (k.none { it in 'а'..'я' }) return emptyList()
        GZIPInputStream(table, 1 shl 15).bufferedReader(Charsets.UTF_8).use { r ->
            var word = ""
            while (true) {
                val l = r.readLine() ?: return emptyList()
                val t = l.indexOf('\t'); if (t < 1) continue
                word = word.substring(0, (l[0].code - 48).coerceIn(0, word.length)) + l.substring(1, t)
                if (word == k) return l.substring(t + 1).split('\t').map { p -> k.dropLast(p[0].code - 48) + p.substring(1) }
                if (word > k) return emptyList()   // the table is in order
            }
        }
    }

    private val IRREGULAR = mapOf("went" to "go", "gone" to "go", "was" to "be", "were" to "be", "been" to "be", "is" to "be", "are" to "be", "am" to "be",
        "had" to "have", "has" to "have", "did" to "do", "done" to "do", "said" to "say", "made" to "make", "took" to "take", "taken" to "take",
        "came" to "come", "saw" to "see", "seen" to "see", "knew" to "know", "known" to "know", "got" to "get", "gave" to "give", "given" to "give",
        "found" to "find", "thought" to "think", "told" to "tell", "became" to "become", "left" to "leave", "felt" to "feel", "brought" to "bring",
        "began" to "begin", "begun" to "begin", "kept" to "keep", "held" to "hold", "wrote" to "write", "written" to "write", "stood" to "stand",
        "heard" to "hear", "meant" to "mean", "met" to "meet", "ran" to "run", "paid" to "pay", "sat" to "sit", "spoke" to "speak", "spoken" to "speak",
        "lay" to "lie", "led" to "lead", "grew" to "grow", "grown" to "grow", "lost" to "lose", "fell" to "fall", "fallen" to "fall", "sent" to "send",
        "built" to "build", "understood" to "understand", "drew" to "draw", "drawn" to "draw", "broke" to "break", "broken" to "break", "spent" to "spend",
        "drove" to "drive", "driven" to "drive", "bought" to "buy", "wore" to "wear", "worn" to "wear", "chose" to "choose", "chosen" to "choose",
        "ate" to "eat", "eaten" to "eat", "slept" to "sleep", "caught" to "catch", "taught" to "teach", "threw" to "throw", "thrown" to "throw",
        "flew" to "fly", "flown" to "fly", "sang" to "sing", "sung" to "sing", "won" to "win", "forgot" to "forget", "forgotten" to "forget",
        "men" to "man", "women" to "woman", "children" to "child", "feet" to "foot", "teeth" to "tooth", "mice" to "mouse", "people" to "person",
        "lives" to "life", "wives" to "wife", "better" to "good", "best" to "good", "worse" to "bad", "worst" to "bad")

    /** English endings taken off: every word it may be (the dictionary tells which there is). */
    fun english(k: String): List<String> {
        if (k.length < 2 || k.any { it !in 'a'..'z' && it != '\'' && it != '-' }) return emptyList()
        val out = LinkedHashSet<String>()
        IRREGULAR[k]?.let { out += it }
        fun cut(end: String, vararg add: String) { if (k.endsWith(end) && k.length - end.length >= 2) for (a in add) out += k.dropLast(end.length) + a }
        fun twice(end: String) { val b = k.removeSuffix(end); if (b != k && b.length >= 3 && b[b.length - 1] == b[b.length - 2]) out += b.dropLast(1) }
        cut("'s", ""); cut("s'", "s", ""); cut("ies", "y", "ie"); cut("ves", "f", "fe"); cut("es", "", "e"); if (!k.endsWith("ss")) cut("s", "")
        cut("ied", "y", "ie"); twice("ed"); cut("ed", "", "e"); twice("ing"); cut("ying", "ie"); cut("ing", "", "e")
        cut("iest", "y"); cut("ier", "y"); twice("est"); cut("est", "", "e"); twice("er"); cut("er", "", "e"); cut("ily", "y"); cut("ly", "")
        out -= k
        return out.toList()
    }
}
