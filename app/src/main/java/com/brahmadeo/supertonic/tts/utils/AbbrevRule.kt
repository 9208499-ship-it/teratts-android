package com.brahmadeo.supertonic.tts.utils

import java.util.regex.Pattern

/**
 * 3.17: «ур.» → «уровень» with the regex mode on. The dot of a regular expression is any letter, so the rule
 * also changed the insides of words: «курить» was read «куровеньть», «прокуратура» — «прокуровеньтуровень».
 * A rule made of letters and dots only («ур.», «т.е.») is an abbreviation: it is found as written, with its
 * dots, not inside a word. A digit beside it is fine («5ур.», «ур.5»).
 */
object AbbrevRule {
    private val ABBREV = Regex("(?:\\p{L}{1,5}\\.)+")
    private val LETTERS = Regex("[\\p{L}.]{1,5}")

    /** «вс.» → «вс+ё» is a real expression (three letters found, three written): only a longer reading is taken for an abbreviation. */
    fun pattern(term: String, replacement: String, ignoreCase: Boolean): Pattern? {
        val t = term.trim()
        if (!ABBREV.matches(t) || replacement.count { it.isLetter() } <= t.length) return null
        val flags = if (ignoreCase) Pattern.CASE_INSENSITIVE or Pattern.UNICODE_CASE else 0
        return Pattern.compile("(?<![\\p{L}\\u0301+])" + Pattern.quote(t) + "(?!\\p{L}{1,3}\\.)", flags)   // «т.» is not the start of «т.е.»
    }

    /** A regex this short and plain changes the insides of other words: the editor says so. */
    fun insideWords(term: String): Boolean = term.trim().let { LETTERS.matches(it) && !ABBREV.matches(it) }
}
