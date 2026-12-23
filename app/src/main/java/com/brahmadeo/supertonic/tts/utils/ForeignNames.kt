package com.brahmadeo.supertonic.tts.utils

/**
 * 3.7: foreign names keep their stress in every case: «См+ит» — «См+ита», «со См+итом». The built-in
 * dictionary (made by a network) had «Смито́м», «Уайта́», «Стиво́м», «Клинто́м»: it took the short name for a
 * word like «кит — кито́м». Here are the names whose forms were wrong in it, with their stress; the case
 * endings are added to them.
 *
 * A name that is also an ordinary word («Том» — «тому», «Кит», «Пол», «Боб») is taken only with a capital
 * letter inside a sentence: «Тому, кто пришёл» and «Кита видно» at its beginning are left to the
 * dictionary. The user's own stress and the common dictionary come before this list.
 */
object ForeignNames {

    /** The stress in the name («+» before the vowel), a consonant at the end. */
    private const val NAMES = """
        См+ит У+айт Шм+идт Ст+оун Кл+инт К+ейн С+эм Ст+ив Гр+ег Бр+эд Дж+еймс Дж+ейк Кл+яйн Кл+ейн
        К+оул Т+одд У+илл У+олт Х+ейл М+айк Т+ед Гр+ин
        Р+ассел Ф+ишер Ль+юис +Эдвардс К+оллинз М+оррис Р+оджерс Р+ейнольдс К+евин У+ильям Дж+озеф Д+ональд
        Дж+ордан Дж+ейкоб Дж+астин Д+ункан +Эллиот Б+ёртон Ф+ергюсон Н+иксон У+окер У+отсон
        +Оливер
    """

    /** Also ordinary words in some of their forms: «тому», «кита», «полу», «боба», «филе», «мура», «по стерне», «аллен». */
    private const val ALSO_WORDS = "Т+ом К+ит П+ол Б+об Ф+ил М+ур Б+ен Ст+ерн +Аллен"

    private val ENDINGS = listOf("", "а", "у", "ом", "е", "ы", "ов", "ам", "ами", "ах")
    /** One man's cases: «Полы», «Киты», «Бобов» are not many Pauls. */
    private val ONE = listOf("", "а", "у", "ом", "е")

    private const val VOWELS = "аеёиоуыэюя"
    /** «см+ит» → «сми́т», as the dictionary writes it. */
    private val STRESS = Regex("\\+(.)")

    private fun forms(names: String, endings: List<String>): Map<String, String> {
        val m = HashMap<String, String>()
        for (n in names.trim().split(Regex("\\s+"))) {
            val name = n.lowercase()
            val plain = name.replace("+", "")
            for (e in endings) {
                // «Смит», «Том»: one vowel needs no mark
                if (e.isEmpty() && plain.count { it in VOWELS } < 2) continue
                val marked = STRESS.replace(name, "$1\u0301") + e
                m[plain + e] = marked
                // books print «е» for «ё»: «Бертон»
                m[plain.replace('ё', 'е') + e] = marked
            }
        }
        return m
    }

    private val names by lazy { forms(NAMES, ENDINGS) }
    private val alsoWords by lazy { forms(ALSO_WORDS, ONE) }

    /** The word with its stress (an accent mark, lower case): the word at [start] of [text] ([word] — as it stands there), or null: not a name. */
    fun lookup(text: String, start: Int, word: String): String? {
        val lower = word.lowercase()
        names[lower]?.let { return it }
        val name = alsoWords[lower] ?: return null
        val capital = word[0].isUpperCase() && word.substring(1) == lower.substring(1)
        return if (capital && !startsSentence(text, start)) name else null
    }

    /** Is the word at [start] the first of a sentence (or of a quoted phrase, a line of dialogue)? */
    private fun startsSentence(text: String, start: Int): Boolean {
        var i = start - 1
        var dash = false
        while (i >= 0) {
            val c = text[i]
            if (c == '«' || c == '"' || c == '“' || c == '„' || c == '\n') return true
            if (c.isLetterOrDigit() || c == ',' || c == ')' || c == '»') return false
            if (c in ".!?…") return true
            // «сказал: – Кита видно» is a line, «позвонил двоим: Тому и Киту» is not
            if (c == ':' || c == ';') return dash
            if (c == '–' || c == '—' || c == '-') dash = true
            i--
        }
        return true
    }
}
