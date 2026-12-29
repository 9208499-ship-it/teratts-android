package com.brahmadeo.supertonic.tts.utils

/**
 * 2.07: the stress of a whole sentence's homographs, decided once (SupertonicTTS.stressHomographs)
 * before the reader cuts the sentence into the pieces it voices one by one (by speaker, by sentence):
 * each piece gets the stress decided with the whole sentence around it, not with its own few words
 * (RUAccent lost right answers on the pieces).
 *
 * The pieces come in their order; each word of a piece is found among the sentence's words from
 * where the previous piece ended (normalising one piece and the whole sentence may differ a little:
 * a word not found is left to the engine, as before). A word with its stress already written (the
 * user's dictionary) keeps it.
 */
class StressContext private constructor(private val words: List<String>) {
    private var cursor = 0

    /** The piece [normalized] (already through the normaliser) with the sentence's stress put in. */
    fun apply(normalized: String): String {
        if (words.isEmpty()) return normalized
        val out = StringBuilder(normalized.length + 8)
        var pos = 0
        for (m in WORD.findAll(normalized)) {
            val w = m.value
            val key = key(w)
            var j = cursor
            val until = minOf(words.size, cursor + LOOK_AHEAD)
            while (j < until && key(words[j]) != key) j++
            if (j >= until) continue
            cursor = j + 1
            val decided = words[j]
            if ('+' in w || '\u0301' in w || '+' !in decided) continue
            out.append(normalized, pos, m.range.first)
            out.append(withStressOf(w, decided))
            pos = m.range.last + 1
        }
        if (pos == 0) return normalized
        out.append(normalized, pos, normalized.length)
        return out.toString()
    }

    companion object {
        // (3.25: with its accent mark — «Са́вина» is not «Са» and «вина»)
        private val WORD = Regex("[\\p{L}\\p{M}+]+")
        private const val LOOK_AHEAD = 40
        val NONE = StressContext(emptyList())

        private fun key(w: String) = w.replace("+", "").replace("\u0301", "").lowercase().replace('ё', 'е')

        /** [marked]: the sentence as the engine gave it back (null — nothing decided). */
        fun of(marked: String?): StressContext =
            if (marked == null || '+' !in marked) NONE else StressContext(WORD.findAll(marked).map { it.value }.toList())

        /** [w] with the stress (and «ё») of [decided], in [w]'s own case. */
        fun withStressOf(w: String, decided: String): String {
            val sb = StringBuilder(w.length + 2)
            var i = 0
            for (c in decided) {
                if (c == '+') { sb.append('+'); continue }
                val own = w.getOrNull(i++) ?: c
                sb.append(if (own.isUpperCase()) c.uppercaseChar() else c)
            }
            return sb.toString()
        }
    }
}
