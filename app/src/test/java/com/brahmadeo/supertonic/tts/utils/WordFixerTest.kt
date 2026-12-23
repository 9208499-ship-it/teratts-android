package com.brahmadeo.supertonic.tts.utils

import org.junit.Assert.assertEquals
import org.junit.Test

/** Obvious mistakes in words put right by a dictionary (4PDA, 11.2026). Run: ./gradlew testDebugUnitTest */
class WordFixerTest {
    private val dict = ("хлестнут здесь он был то подполковник командирском ещё стоял стол кто-то кто " +
        "юго северо и западный танковые снаряды боевой тревоги сидел внове знаю было будет мог хороший неделя болото незнаю наконецто").split(' ').toSet()
    // the Silero dictionary has «незнаю» and «наконецто» too: rules 4 and 5 go by their lists
    private val neVerbs = setOf("знаю", "было", "будет", "мог")
    private val hyphened = mapOf("наконецто" to "наконец-то", "коекто" to "кое-кто", "ктонибудь" to "кто-нибудь",
        "всетаки" to "всё-таки")
    private fun fix(t: String, typos: Boolean = true, keep: Set<String> = emptySet()) =
        WordFixer.fix(t, { it in dict }, typos, keep, null, neVerbs, hyphened)

    @Test fun hyphenBreaks() {
        assertEquals("Так хлестнут и хлестнут.", fix("Так хлес- тнут и хлес-тнут."))
        assertEquals("хлестнут", fix("хлес-\nтнут"))
    }

    @Test fun realHyphensStay() {
        assertEquals("Кто-то, юго- и северо-западный.", fix("Кто-то, юго- и северо-западный."))
    }

    @Test fun digitsForLetters() {
        assertEquals("Здесь он был, то и 2х.", fix("3десь 0н 6ыл, т0 и 2х."))
    }

    @Test fun oneLetterTypos() {
        assertEquals("в командирском кресле; подполковник.", fix("в командриском кресле; подполковнкк."))
    }

    @Test fun capitalsShortWordsAndUnknownStay() {
        // a capital — most likely a name; under five letters; nothing one letter away
        assertEquals("Ермолоф сидел. Пордполковник. еще. кресле", fix("Ермолоф сидел. Пордполковник. еще. кресле"))
    }

    @Test fun typosCanBeOffAndPersonalWordsStay() {
        assertEquals("подполковнкк", fix("подполковнкк", typos = false))
        assertEquals("подполковнкк", fix("подполковнкк", keep = setOf("подполковнкк")))
        assertEquals("хлестнут", fix("хлес- тнут", typos = false))   // hyphen breaks always
    }

    // one-syllable words are not in the dictionary — not a typo: «вновь» was «put right» to «внове» (tolyos)
    @Test fun oneSyllableNotATypo() {
        assertEquals("Вновь и вновь, сквозь.", fix("Вновь и вновь, сквозь."))
    }

    @Test fun latinTextUntouched() {
        val t = "Hello 3D world, co-operation."
        assertEquals(t, fix(t))
    }

    // «не» run into a verb (owner, 11.2026)
    @Test fun neWithVerbSplit() {
        assertEquals("Не знаю, не было, не будет, не мог.", fix("Незнаю, небыло, небудет, немог."))
    }

    @Test fun neNotVerbOrKnownStays() {
        // not in the list (an adjective, «неделю»), typos off, a personal word
        assertEquals("нехороший неделя", fix("нехороший неделя"))
        assertEquals("незнаю", fix("незнаю", typos = false))
        assertEquals("незнаю", fix("незнаю", keep = setOf("незнаю")))
    }

    @Test fun fixesKeepTheWordsAround() {
        val out = ArrayList<WordFixer.Fix>()
        WordFixer.fix("Он сказал: незнаю.", { it in dict }, true, emptySet(), out, neVerbs)
        assertEquals(listOf(WordFixer.Fix("незнаю", "не знаю", "Он сказал: незнаю.")), out)
    }

    // a particle's lost hyphen (owner's screenshot, 11.2026)
    @Test fun particleHyphen() {
        assertEquals("Наконец-то, наконец-то, кое-кто, кто-нибудь, всё-таки, болото.",
            fix("Наконецто, наконецто, коекто, ктонибудь, всетаки, болото.", typos = false))
        assertEquals("гдето", fix("гдето"))   // not in the list
    }

    // «самого» нет в словаре Silero (омограф), а «самогон» есть: омограф считается словом и не «исправляется» (1.83)
    @Test fun homographIsAWordNotATypo() {
        val dict = setOf("самогон", "нашего", "знакомства")
        val homo = setOf("самого")
        assertEquals("с самого нашего знакомства", WordFixer.fix("с самого нашего знакомства", { it in dict || it in homo }, true))
    }

    // 3.9: the Silero dictionary has «изза», «мыто» and no words of one syllable: real hyphens were taken out
    private val silero = setOf("изза", "попрежнему", "прежнему", "мыто", "вовторых", "вторых", "чутьчуть", "чемто",
        "помоему", "моему", "потому", "тому", "хлестнут", "газожидкостный", "жидкостный", "часто", "командир")
    private val short = setOf("из", "за", "по", "мы", "то", "во", "чуть", "чем", "час", "газо-жидкостный")
    private fun fix39(t: String, legacy: Boolean = false) = WordFixer.fix(t, { it in silero }, false, emptySet(), null,
        emptySet(), mapOf("чемто" to if (legacy) "чём-то" else "чем-то"), short, legacy)

    @Test fun realHyphensOfShortWordsStay() {
        val t = "Из-за него, по-прежнему, мы-то, во-вторых, чуть-чуть, чем-то, по-моему, газо-жидкостный."
        assertEquals(t, fix39(t))
        assertEquals("хлестнут командир", fix39("хлес-тнут коман-дир"))
        assertEquals("чем-то", fix39("чемто"))
    }

    @Test fun realHyphensBrokenAtALineEnd() {
        assertEquals("из-за по-прежнему во-вторых мы-то", fix39("из-\nза по- прежнему во-\nвторых мы- то"))
        assertEquals("потому часто хлестнут", fix39("по-\nтому час-\nто хлес-\nтнут"))
    }

    @Test fun beforeThreeNineAsItWas() {
        assertEquals("Изза попрежнему чём-то", fix39("Из-за по-прежнему чем-то", legacy = true))
    }
}
