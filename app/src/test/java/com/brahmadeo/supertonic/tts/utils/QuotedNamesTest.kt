package com.brahmadeo.supertonic.tts.utils

import org.junit.Assert.assertEquals
import org.junit.Test

/** 3.31: a name in quotes at the start of a paragraph is the narrator's; a line in quotes is somebody's. */
class QuotedNamesTest {
    private val before = "Вечером Марина встретила Глеба у вокзала. Глеб пришёл рано.\n— Ты опоздал, — сказала Марина.\n— Прости, — ответил Глеб.\n"

    private fun said(line: String): String {
        val text = before + line + "\n— Тише, — сказал Глеб."
        val to = before.length + line.length
        return DialogueAnalyzer2.analyze(text).spans
            .filter { it.start < to && it.end > before.length && it.role != DialogueAnalyzer2.Role.NARRATOR }
            .joinToString("|") { text.substring(maxOf(before.length, it.start), minOf(to, it.end)).trim() }
    }

    @Test fun names() {
        for (x in listOf(
            "«Лада» повернула на бульвар. В салоне было душно, и водитель снял куртку.",
            "«Москвич» остановился у ворот.",
            "«Заря», старый пароход, медленно отошла от пристани.",
            "«Заря» — старый пароход — стояла у пристани.",
            "«Лада», «Победа» и грузовик стояли во дворе.",
            "«Лада» (совсем новая) блестела на солнце.",
            "«Заря» прошла под мостом.",
            "«Лада» пересекла реку.",
            "«Вечерний звон» решительно не давался хору.",
            "Во дворе стояли две машины: «Лада» и «Победа».")) assertEquals(x, "", said(x))
    }

    @Test fun lines() {
        assertEquals("«Ты опоздал»", said("«Ты опоздал», – сказала она."))
        assertEquals("«Кто здесь?»", said("«Кто здесь?» – спросила Марина."))
        assertEquals("«Какая странная ночь!»", said("«Какая странная ночь!»"))
        assertEquals("«Иду»", said("«Иду», говорю я."))
        assertEquals("«Пора идти»", said("Марина сказала: «Пора идти»."))
        assertEquals("«Пора»", said("Глеб подумал: «Пора», и встал."))
        assertEquals("«Пора идти»", said("«Пора идти» сказал Глеб."))
        assertEquals("«Нет»", said("«Нет», возразила Марина."))
        assertEquals("«Я вернусь»", said("«Я вернусь» — пообещал Глеб."))
        assertEquals("«Да»", said("«Да»."))
        assertEquals("«Идём»", said("«Идём», – и Марина взяла его за руку."))
        assertEquals("«Пора! Уходим»", said("«Пора! Уходим» раздалось во дворе."))
    }
}
