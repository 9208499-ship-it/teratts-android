package com.brahmadeo.supertonic.tts.utils

import com.brahmadeo.supertonic.tts.utils.DialogueAnalyzer2.Role
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Lines and remarks in one paragraph (тест, 11.2026). Run: ./gradlew testDebugUnitTest */
class DialogueAnalyzer2Test {

    @Test fun compoundNameWithAction() {
        for (dash in listOf("-", "‐", "‑")) {
            val t = "– Уже светает? – Лира${dash}Э медленно подняла голову.\n– Да, – ответил я."
            val (r, probes) = DialogueAnalyzer2.analyzeLines(t)
            val line = r.spans.first { it.role != Role.NARRATOR }
            assertEquals("Лира-Э", line.speaker)
            assertEquals(Role.FEMALE, line.role)
            val p = probes.first()
            val w = RoleWindows.Line(p.ps, p.pe, p.kind, p.quoted, p.speech, p.authors, "Лира-Э")
            assertEquals(true, w.confirmsAction(t, Role.FEMALE))
            assertEquals(false, w.confirmsAction(t, Role.MALE))
            assertEquals(Role.NARRATOR, roleAt(t, "подняла"))
            assertEquals(Role.MALE, roleAt(t, "Да,"))
        }
    }

    @Test fun bookNameAtStartOfRemark() {
        val t = "— Где карта? — Мирена тихо улыбнулась."
        val prior = DialogueAnalyzer2.Prior(genders = mapOf("Мирена" to Role.FEMALE))
        val line = DialogueAnalyzer2.analyze(t, prior).spans.first { it.role != Role.NARRATOR }
        assertEquals("Мирена", line.speaker)
        assertEquals(Role.FEMALE, line.role)
    }

    /** The role of the span the first [word] in [text] falls into. */
    private fun roleAt(text: String, word: String): Role {
        val at = text.indexOf(word)
        require(at >= 0) { "no «$word» in «$text»" }
        val spans = DialogueAnalyzer2.analyze(text).spans
        return spans.first { at >= it.start && at < it.end }.role
    }

    @Test fun answerAfterQuestionTakesItsOwnRemark() {
        val t = "— Ты готова? — спросил он. — Да, — сказала она."
        assertEquals(Role.MALE, roleAt(t, "Ты готова"))
        assertEquals(Role.NARRATOR, roleAt(t, "спросил"))
        assertEquals(Role.FEMALE, roleAt(t, "Да,"))
        assertEquals(Role.NARRATOR, roleAt(t, "сказала"))
    }

    @Test fun answerAfterQuestionTheOtherWayRound() {
        val t = "— Ты готов? — спросила она. — Да, — ответил он."
        assertEquals(Role.FEMALE, roleAt(t, "Ты готов"))
        assertEquals(Role.MALE, roleAt(t, "Да,"))
    }

    @Test fun lineCutByARemarkStaysOneVoice() {
        val t = "— Я вернусь, — сказала она, — завтра."
        assertEquals(Role.FEMALE, roleAt(t, "Я вернусь"))
        assertEquals(Role.NARRATOR, roleAt(t, "сказала"))
        assertEquals(Role.FEMALE, roleAt(t, "завтра"))
    }

    @Test fun remarkWithoutSpaceBeforeTheDash() {
        val t = "— Я вернусь,— сказала она."
        assertEquals(Role.FEMALE, roleAt(t, "Я вернусь"))
        assertEquals(Role.NARRATOR, roleAt(t, "сказала"))
    }

    @Test fun remarkWithoutSpaceAfterTheDash() {
        val t = "— Я вернусь, —сказала она."
        assertEquals(Role.FEMALE, roleAt(t, "Я вернусь"))
        assertEquals(Role.NARRATOR, roleAt(t, "сказала"))
    }

    @Test fun hyphenInsideAWordIsNotADash() {
        val t = "— Кто-то пришёл, — сказал он."
        assertEquals(Role.MALE, roleAt(t, "Кто-то"))
        assertEquals(Role.NARRATOR, roleAt(t, "сказал"))
    }

    // «один из бойцов Первого Полка указал»: not «Полка» (a woman's name by its «-а») — a man of the group (tolyos, 11.2026)
    @Test fun oneOfAGroupIsNotTheGroupsName() {
        val t = "– Его убил не ты, а застрелил мастер Тарасов! – один из бойцов Первого Полка указал на своего командира."
        assertEquals(Role.MALE, roleAt(t, "Его убил"))
        assertEquals(null, DialogueAnalyzer2.analyze(t).spans.first { it.role == Role.MALE }.speaker)
        val u = "– Куда теперь? – спросила одна из девушек Северной Стражи."
        assertEquals(Role.FEMALE, roleAt(u, "Куда теперь"))
    }

    // «— А от кого её охранять? — удивился заместитель мастер Веры»: говорит заместитель, а не Вера (tolyos, 11.2026)
    @Test fun nameInGenitiveAfterANounIsWhoseNotWho() {
        val t = "– А от кого её охранять? – совершенно искренне удивился заместитель мастер Веры."
        assertEquals(Role.MALE, roleAt(t, "А от кого"))
        assertEquals("заместитель", DialogueAnalyzer2.analyze(t).spans.first { it.role == Role.MALE }.speaker)
        val u = "– Ну и что? – сказал сын Петра."
        assertEquals(null, DialogueAnalyzer2.analyze(u).spans.first { it.role == Role.MALE }.speaker)
    }

    // «— Жаль… — кажется, Веру мой отказ расстроил»: hers, not a man's by «расстроил» (tolyos, 11.2026)
    @Test fun nameInAnotherCaseBeforeAThingsVerb() {
        val t = "– Жаль… – кажется, Веру мой отказ расстроил. – Хотя, наверное, ты прав."
        assertEquals(Role.FEMALE, roleAt(t, "Жаль"))
        assertEquals(Role.FEMALE, roleAt(t, "Хотя"))
        // the object of someone's verb stays not the speaker
        assertEquals(Role.MALE, roleAt("– Пойдём, – я обнял Веру.", "Пойдём"))
    }

    // «Я вздохнул и проговорил грустно:» and a line with no remark: the hero's, a man's — the chapter had no
    // «сказал я», his line was left «unknown» and the role model gave it to the girl (tolyos, 11.2026)
    @Test fun heroIntroWithoutAnyRemarkIsTheHeros() {
        val t = "Иришка смотрела на меня и молчала. Я вздохнул и проговорил грустно:\n" +
            "– Получается, я уже тут тридцать часов прохлаждаюсь… Постойте, друзья, неужели вы всё это время были со мной?!\n" +
            "Девушка почему-то смутилась и ответила не сразу."
        assertEquals(Role.MALE, roleAt(t, "Получается"))
        assertEquals("Я", DialogueAnalyzer2.analyze(t).spans.first { it.role == Role.MALE }.speaker)
    }

    /** 1.87: the narrator's reasoning before his line names someone — the line is still his. */
    @Test fun narratorReasoningBeforeLineIsNotIntroduction() {
        val t = "Я наконец решился. Раз Маша едет со мной, то уговорить её брата будет несложно:\n\n" +
            "– Передай Пете, что он ошибается. Я лично знаком с директором и даже оказал ему услугу."
        assertEquals(Role.MALE, roleAt(t, "Передай"))
    }

    /**
     * 1.88: a message "from" someone named is that person's line, not the system's (it went to the female
     * system voice); «от мастера Орвина Ла-Дорна» — a genitive -а on a name that is not a woman's is a man.
     */
    @Test fun messageFromSomeoneNamedIsTheirs() {
        val t = "Голова раскалывалась. Впрочем, мысленное сообщение от мастера Орвина Ла-Дорна я всё же услышал:\n\n" +
            "«Ты меня удивил. Но завтра поговорим иначе!»"
        assertEquals(Role.MALE, roleAt(t, "Ты меня"))
    }

    @Test fun messageFromSomeoneWithOddNameIsTheirs() {
        val t = "Голова раскалывалась. Впрочем, сообщение от лорда Тари-Унга Ла-Мерза я всё же услышал:\n\n" +
            "«Ты меня удивил. Но завтра поговорим иначе!»"
        assertEquals(Role.MALE, roleAt(t, "Ты меня"))
    }

    private fun speakerAt(text: String, word: String) =
        DialogueAnalyzer2.analyze(text).spans.first { text.indexOf(word) in it.start until it.end }.speaker

    @Test fun aThoughtAfterALineIsNotTheLines() {
        val lead = "– Пора чинить крышу, – сказал Егор.\n– Какую крышу? – насторожилась Полина.\n– Над сараем. Завтра и начнём!\n"
        val t = lead + "– Сам чини свою крышу! «Вот ведь упрямая, – подумал мичман. – Опять всё лето просидит на веранде! " +
            "Позвать, что ли, соседа…» Но к вечеру Егор принёс доски."
        assertEquals(Role.FEMALE, roleAt(t, "Сам чини"))
        assertEquals(Role.MALE, roleAt(t, "Вот ведь"))
        assertEquals("Егор", speakerAt(t, "Вот ведь"))
        assertEquals(Role.NARRATOR, roleAt(t, "подумал"))
        assertEquals(Role.MALE, roleAt(t, "Опять"))
        assertEquals(Role.MALE, roleAt(t, "Позвать"))
        assertEquals(Role.NARRATOR, roleAt(t, "Но к вечеру"))
        // the author's words after the quote
        val u = lead + "– Сам чини свою крышу! «Вот ведь упрямая», – подумал мичман. Он отошёл."
        assertEquals(Role.FEMALE, roleAt(u, "Сам чини"))
        assertEquals(Role.MALE, roleAt(u, "Вот ведь"))
        assertEquals(Role.NARRATOR, roleAt(u, "Он отошёл"))
    }

    @Test fun aThirdOnesThoughtIsNotTheOthers() {
        val t = "– Пора чинить крышу, – сказал Егор.\n– Какую крышу? – насторожилась Полина.\n– Над сараем. Завтра и начнём!\n" +
            "– Сам чини! «Пора вмешаться», – подумал старик."
        assertEquals(Role.MALE, roleAt(t, "Пора вмешаться"))
        assertTrue(speakerAt(t, "Пора вмешаться") != "Егор")
        assertEquals(Role.MALE, roleAt(t.dropLast(1) + ", глядя на меня.", "Пора вмешаться"))
    }

    @Test fun aStoryWithAQuoteStaysTheSpeakers() {
        for (w in listOf("подумала я", "подумала про себя", "подумала про себя с тревогой", "невольно подумала", "подумалось мне")) {
            val t = "– Иду я вчера домой, – сказала Полина. – Темно. «Всё, – $w. – Конец». И тут я услышала шаги."
            assertEquals(Role.FEMALE, roleAt(t, "Темно"))
            assertEquals(Role.FEMALE, roleAt(t, "И тут"))
        }
    }
}
