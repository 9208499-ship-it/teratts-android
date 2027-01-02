package com.brahmadeo.supertonic.tts.utils

/**
 * A capital letter standing alone is read by its name: «изделие М» → «изделие эм», «план Б» → «план бэ»,
 * «Т-34» → «тэ 34», «П-образный» → «пэ-образный», «7Б» → «7 бэ», «господин Н. вошёл» → «господин эн вошёл».
 * Left as they are: initials («М. Иванов», «А. С. Пушкин»), stammering («П-привет», «М-м-м», «П… привет»),
 * the prepositions «В», «К», «С», a word of a line in CAPITALS and «Х» (a Roman ten).
 */
object RussianLetters {
    private val NAMES = mapOf(
        'Б' to "б+э", 'В' to "в+э", 'Г' to "г+э", 'Д' to "д+э", 'Ж' to "ж+э", 'З' to "з+э", 'К' to "к+а",
        'Л' to "+эл", 'М' to "+эм", 'Н' to "+эн", 'П' to "п+э", 'Р' to "+эр", 'С' to "+эс", 'Т' to "т+э",
        'Ф' to "+эф", 'Ц' to "ц+э", 'Ч' to "ч+э", 'Ш' to "ш+а", 'Щ' to "щ+а")
    private val ALONE = Regex("""(?<![\p{L}\p{M}+.'’°])[БВГДЖЗКЛМНПРСТФЦЧШЩ](?![\p{L}\p{M}+'’])""")

    /** What is named by a letter; the letter ends the name, so a dot after it ends the sentence. */
    private val THING = Regex(
        "(?:издели|план|вариант|групп|букв|литер|точк|точек|пункт|подпункт|корпус|блок|категори|класс|отдел|сектор|зон[аеуыо]|" +
            "витамин|объект|операци|проект|серии|серия|серию|модел|марк[аеуио]|палат|подъезд|квартал|секци|гепатит|вирус|штамм|" +
            "участ|площадк|терминал|режим|приложени|схем|ангар|бункер|склад|протокол|сценари|фактор|цех|рот[аеуы]$|взвод|" +
            "день$|дня$|дню$|днём$|час$|часа$|часу$|тип$|типа$|типу$|код$|кода$).*")
    /** Who or what is hidden behind a letter: a dot after it is only a mark of the cut name. */
    private val HIDDEN = Regex(
        "(?:господин|госпож|мистер|миссис|товарищ|граждан|город|сел[оеау]$|деревн|станиц|пос[её]л|станци|остров|улиц|" +
            "агент|доктор|майор|капитан|полковник|генерал|лейтенант|сержант|княз|княгин|граф|барон|профессор).*")
    private val BEFORE = Regex("""([\p{L}\p{M}+]+)[  ]+[«"„“(]?$""")
    private val CAPS_AFTER = Regex("""^[  ]+[А-ЯЁ]{2,}(?![а-яё])""")
    private val CAPS_BEFORE = Regex("""(?<![\p{L}])[А-ЯЁ]{2,}[  ]+$""")
    private val NEXT_SMALL = Regex("""^\.[  ]+[«"„“(]?[а-яё](?!\.)""")
    private val NEXT_INITIAL = Regex("""^\.[  ]*[А-ЯЁ]\.""")
    private val PREV_INITIAL = Regex("""(?<![\p{L}])[А-ЯЁ]\.[  ]*$""")
    private val CLASS_AFTER = Regex("""^»?[  ]+класс""")
    private val CLASS_BEFORE = Regex("""(?<![\d.,])(?:1[01]|[1-9])-?$""")

    fun apply(text: String): String {
        val sb = StringBuilder(text.length + 16)
        var pos = 0
        for (m in ALONE.findAll(text)) {
            val at = m.range.first
            val c = text[at]
            val before = text.substring(maxOf(0, at - 40), at)
            val after = text.substring(at + 1, minOf(text.length, at + 40))
            val name = NAMES.getValue(c)
            var drop = 0 // characters after the letter that go away
            var space = ""
            if (before.endsWith("-") || before.lastOrNull()?.isDigit() == true) {
                // «7Б», «7-Б»: a school class; «220В», «5К», «20С» are units
                // («батарейка 5В» — volts; «7В класс», «7-В» — a class)
                if (c in "КС" || after.startsWith("-") || !CLASS_BEFORE.containsMatchIn(before)) continue
                if (c == 'В' && !before.endsWith("-") && !CLASS_AFTER.containsMatchIn(after)) continue
                if (before.endsWith("-")) sb.append(text, pos, at - 1).also { pos = at }
                space = " "
            } else if (!named(c, before, after)) {
                continue
            } else if (NEXT_SMALL.containsMatchIn(after)) {
                drop = 1
            }
            sb.append(text, pos, at).append(space).append(name)
            // «Т-34», «М16»: the number is a word of its own
            if (after.firstOrNull()?.isDigit() == true) sb.append(' ')
            if (after.startsWith("-") && after.getOrNull(1)?.isDigit() == true) { sb.append(' '); drop = 1 }
            pos = at + 1 + drop
        }
        return if (pos == 0) text else sb.append(text, pos, text.length).toString()
    }

    private fun named(c: Char, before: String, after: String): Boolean {
        val next = after.firstOrNull()
        if (next == '-') return after.getOrNull(1)?.isDigit() == true || after.startsWith("-образн")
        if (next?.isDigit() == true) return true
        if (next == '…' || after.startsWith("..")) return false
        if (CAPS_AFTER.containsMatchIn(after) || CAPS_BEFORE.containsMatchIn(before)) return false
        val word = BEFORE.find(before)?.groupValues?.get(1)?.lowercase()?.filter { it.isLetter() }.orEmpty()
        val thing = THING.matches(word)
        val hidden = HIDDEN.matches(word)
        if (next == '.') {
            if (NEXT_INITIAL.containsMatchIn(after) || PREV_INITIAL.containsMatchIn(before)) return false
            // «Н. вошёл», «в городе Н. жил», «план Б.»; but «М. Иванов»
            return NEXT_SMALL.containsMatchIn(after) || thing || (hidden || c !in "ВКС" && word.isNotEmpty()) && after.trim() == "."
        }
        // «— М? — переспросил он»: a sound, not a letter
        val starts = before.trimEnd().let { it.isEmpty() || it.last() in "—–-.!?…:\n" }
        if (starts && c in "МШ" && next != null && next in "?!,") return false
        if (c !in "ВКС") return true
        // a preposition is always followed by a word
        return thing || hidden || after.isBlank() && !starts || next != null && next in ",;:!?)»\"“”" && !starts
    }
}
