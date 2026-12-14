package com.brahmadeo.supertonic.tts.utils

/**
 * 2.40: the stress that moves from the word onto the preposition or onto «не» in set phrases
 * («на́ руку» — выгодно, «за́ руку», «бе́з вести», «и́з виду», «по́д гору», «не́ был», «не́ было»), as the
 * orthoepic dictionary of the Russian Academy (ИРЯ РАН) gives them. The voice stressed the word instead
 * (owner, 14.12.2026). A word dictionary cannot help here: it looks at one word at a time.
 *
 * The pair is given to the voice as one word with the stress on the preposition («н+аруку»): so it has
 * one stress only, and no second one on «руку» (checked by ear on the test stand: the owner chose it).
 *
 * Where the same words have an ordinary sense too («повязку на ру́ку», «напали на до́м», «борьба за
 * го́род»), the pair is changed only with the neighbours that mark the set phrase (inside the same clause).
 * Pairs whose both stresses are right by the dictionary («на́ ноги» / «на но́ги») are left alone.
 * Applied after the user's own rules (a word with «+» or an accent mark is left as it is), before the
 * dictionaries.
 */
object StressShift {

    /** [prev] — the words before the pair inside its clause (nearest last, lower case); [next] — the word after it. */
    private class Rule(val prep: String, val word: String, val ok: (prev: List<String>, next: String) -> Boolean)

    private val always: (List<String>, String) -> Boolean = { _, _ -> true }

    /** The words that may stand between the set phrase and what marks it: «было мне только на руку». */
    private val between = setOf(
        "мне", "тебе", "ему", "ей", "нам", "вам", "им", "себе", "всем", "никому", "кому", "обоим",
        "не", "ни", "бы", "б", "же", "ж", "ведь", "уж", "совсем", "вовсе", "тоже", "также", "и", "ещё", "еще",
        "как", "раз", "так", "лишь", "только", "даже", "явно", "очень", "вполне", "скорее", "всё", "все", "это", "всегда"
    )

    /** The nearest word before the pair that is not one of [between]; true if [mark] says so of it, or if it is a [between] word [mark] accepts. */
    private fun near(prev: List<String>, mark: (String) -> Boolean): Boolean {
        for (w in prev.asReversed()) {
            if (mark(w)) return true
            if (w !in between) return false
        }
        return false
    }

    /** Any of the last [n] words of the clause. */
    private fun within(prev: List<String>, n: Int, mark: (String) -> Boolean) = prev.takeLast(n).any(mark)

    private fun starts(w: String, vararg s: String) = s.any { w.startsWith(it) }

    /** «было на́ руку», «это на́ руку». 2.42: «только», «лишь», «даже» are not marks themselves — «нанесла крем только на ру́ку». */
    private val beForms = setOf("было", "была", "были", "был", "будет", "будут", "быть", "будь", "бывает", "бывало", "бывают", "есть", "это",
        "будто", "стало", "станет", "оказалось", "окажется")
    private val dative = setOf("мне", "тебе", "ему", "ей", "нам", "вам", "им", "себе", "всем", "никому", "обоим")

    /**
     * «на руку» meaning «выгодно»: a form of «быть» / «оказаться» / «играть» / «это» before it (across «мне», «только»…);
     * or the clause opens with «кому» and the phrase ends it: «Нам только на́ руку.» (not «Ему на ру́ку надели часы»).
     */
    private fun gain(prev: List<String>, next: String): Boolean {
        // A verb placing something onto the hand makes this a literal direction.
        if (starts(next, "надева", "надел", "наден", "надет", "одева", "одел", "оден", "одет",
                "повяз", "привяз", "намот", "нацеп", "закреп", "намаж", "намаз", "нанес", "нанёс",
                "нанос", "полож", "наклад", "налож")) return false
        var toWhom = false
        for (w in prev.asReversed()) {
            if (w in beForms || starts(w, "игра", "сыгра", "подыгр", "оказа", "окаж")) return true
            if (w in dative) toWhom = true
            if (w !in between) return false
        }
        return toWhom && next.isEmpty()
    }

    /** «половина»: «на пол часа», «на пол литра» — not the floor. */
    private val half = listOf("час", "литр", "пут", "дорог", "минут", "год", "метр", "кило", "ставк", "цен", "вагон", "бутыл", "стакан",
        "сантиметр", "шаг", "сотн", "тысяч", "мир", "стран", "город", "лиц", "неб", "ведр", "ложк", "кружк", "тонн", "оборот", "секунд",
        "дня", "ночи", "недел", "месяц", "век", "голов", "корпус", "размер", "слов", "сил", "кусок", "куска", "банк", "пачк", "чашк", "рубл", "доллар")

    private val rules = listOf(
        // выгодно: «мне только на́ руку», «это нам на́ руку», «играет на́ руку врагу»; not «повязку на ру́ку»
        Rule("на", "руку") { p, n -> gain(p, n) },
        Rule("за", "руку", always),
        Rule("за", "ногу", always),
        Rule("за", "нос", always),
        Rule("за", "уши", always),
        Rule("за", "голову", always),
        Rule("за", "волосы", always),
        Rule("за", "полночь", always),
        // ехать за́ город; not «бой за го́род»
        Rule("за", "город") { p, _ -> within(p, 3) { w -> listOf("еха", "еду", "едет", "едем", "едут", "едешь", "езд", "езж", "поед", "уед", "выед", "отправ",
            "выбра", "выбир", "вывез", "вывоз", "увез", "увоз", "собира", "собрал", "катил", "мотал", "рвану", "махну").any { w.contains(it) } } },
        Rule("за", "городом") { p, _ -> p.lastOrNull()?.let { !starts(it, "след", "наблюд", "присм", "ухаж", "охот", "гна", "гон") } ?: true },
        Rule("без", "вести", always),
        Rule("без", "толку", always),
        Rule("без", "году", always),
        Rule("из", "виду", always),
        Rule("под", "гору", always),
        Rule("под", "вечер", always),
        Rule("по", "уши", always),
        Rule("по", "лбу", always),
        Rule("по", "двое", always),
        Rule("по", "трое", always),
        // пришлось по́ сердцу; not «ударил по се́рдцу»
        Rule("по", "сердцу") { p, _ -> within(p, 3) { starts(it, "пришл", "пришё", "приход", "придёт", "придет", "был", "буд") } },
        Rule("об", "пол", always),
        Rule("на", "смех", always),
        Rule("на", "ночь", always),
        Rule("на", "люди", always),
        Rule("на", "берег", always),
        // упал на́ пол; not «на пол часа»
        Rule("на", "пол") { _, n -> half.none { n.startsWith(it) } },
        // работа на́ дом, задали на́ дом, вызвать на́ дом; not «напали на до́м»
        Rule("на", "дом") { p, _ -> within(p, 3) { starts(it, "задан", "задал", "задав", "задаю", "задаё", "задае", "работ", "вызв", "вызов", "вызыва",
            "доставк", "доставл", "достав", "приём", "прием", "брать", "бер", "взял", "взя") } },
        // поверить на́ слово; not «ответил на сло́во»
        Rule("на", "слово") { p, _ -> near(p) { starts(it, "вер", "повер", "поверь") } },
        // на́ душу населения, взять грех на́ душу
        Rule("на", "душу") { p, n -> n.startsWith("населени") || within(p, 3) { starts(it, "грех", "взя", "бер", "бра") } },
        // «не́ был», «не́ было», «не́ были» (but «не была́»), «не́ дал», «не́ жил», «не́ пил» (ИРЯ РАН)
        Rule("не", "был", always),
        Rule("не", "было", always),
        Rule("не", "были", always),
        Rule("не", "дал", always),
        Rule("не", "дали", always),
        Rule("не", "жил", always),
        Rule("не", "жили", always),
        Rule("не", "пил", always),
        Rule("не", "пили", always),
    )

    private val byWord = rules.groupBy { it.word }
    private val stressMarks = "+́̀"
    private val clauseEnd = Regex("[.,;:!?—–()«»\"„“”…\\n]")
    private val wordRe = Regex("[\\p{L}\\-]+")
    private val pair = Regex("(?<![\\p{L}\\d+\\u0301\\u0300])(" + rules.map { it.prep }.distinct().joinToString("|") +
        ")[ \\t\\u00A0]+(" + rules.map { it.word }.distinct().sortedByDescending { it.length }.joinToString("|") + ")(?![\\p{L}\\d+\\u0301\\u0300-])",
        RegexOption.IGNORE_CASE)

    /** [prep] with «+» before its vowel: «на» → «н+а», «из» → «+из». */
    private fun marked(prep: String): String {
        val i = prep.indexOfFirst { it.lowercaseChar() in "аеёиоуыэюя" }
        return if (i < 0) prep else prep.substring(0, i) + "+" + prep.substring(i)
    }

    fun apply(text: String): String {
        if (text.isEmpty()) return text
        return pair.replace(text) { m ->
            val prep = m.groupValues[1]; val word = m.groupValues[2]
            val rule = byWord[word.lowercase()]?.firstOrNull { it.prep == prep.lowercase() } ?: return@replace m.value
            val before = text.substring(0, m.range.first)
            val clause = before.substring((clauseEnd.findAll(before).lastOrNull()?.range?.last ?: -1) + 1)
            val prev = wordRe.findAll(clause).map { it.value.lowercase() }.toList()
            val after = text.substring(m.range.last + 1)
            val next = if (after.isNotEmpty() && (after[0].isWhitespace() || after[0] == ' '))
                wordRe.find(after.trimStart())?.takeIf { it.range.first == 0 }?.value?.lowercase() ?: "" else ""
            if (rule.ok(prev, next)) marked(prep) + word else m.value
        }
    }
}
