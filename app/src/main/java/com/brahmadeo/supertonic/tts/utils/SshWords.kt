package com.brahmadeo.supertonic.tts.utils

/**
 * 1.91: words on «-сший/-зший» (высшая, низший, несшая, спасшая, потрясшая, заросшая, пасшая …) — the
 * voice put the stress wrong and said «с» apart (owner, 4.12.2026). These are past participles of
 * verbs on -сти/-зти and the comparatives высший/низший; their stress is regular: on the vowel right
 * before «сш/зш» (спа́сший, заро́сший, ни́зший), and «е» there is «ё» (нёсший, привёзший), but not
 * in «лез-» (зале́зший). With «вы-» in front the stress goes to «вы» (вы́росший, вы́несший).
 * Applied after the user's own rules (a word with «+» is left as it is), before the dictionaries.
 * How «сш» sounds ([ш:]) is done in the Rust front end for Pocket (tera::sh_cluster).
 */
object SshWords {
    private val word = Regex("[А-Яа-яЁё]+")
    private val shape = Regex("^(.*?)([аеёиоуыэюя])([сз]ш)(ий|ая|ее|ие|его|ей|ему|ем|им|ими|их|ую|ой|ом)$")

    /** [w] with its stress («+» before the vowel), or null if it is not such a word. */
    fun stress(w: String): String? {
        val lower = w.lowercase()
        val m = shape.matchEntire(lower) ?: return null
        var at = m.groups[2]!!.range.first
        // «вы-» in front: вы́росший, вы́несший (высший itself: the same «ы»)
        if (lower.startsWith("вы") && at > 1) at = 1
        val sb = StringBuilder(w)
        val v = lower[at]
        if (v == 'е' && !(at > 0 && lower[at - 1] == 'л') && at == m.groups[2]!!.range.first) {
            sb.setCharAt(at, if (w[at].isUpperCase()) 'Ё' else 'ё')
        }
        sb.insert(at, '+')
        return sb.toString()
    }

    fun apply(text: String): String {
        if (!text.contains("сш") && !text.contains("зш") && !text.contains("СШ") && !text.contains("ЗШ")) return text
        return word.replace(text) { m ->
            val w = m.value
            // the user's own stress (a «+» or an accent mark right after the word) stays
            val next = text.getOrNull(m.range.last + 1)
            val prev = text.getOrNull(m.range.first - 1)
            if (next == '+' || next == '́' || prev == '+' || prev == '\u0301') w
            else stress(w) ?: w
        }
    }
}
