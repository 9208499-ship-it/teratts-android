package com.brahmadeo.supertonic.tts.utils

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ForeignNamesTest {
    /** The stress given to the [n]-th word of [text] («+» before the vowel, to be readable here). */
    private fun at(text: String, word: String): String? {
        val i = text.indexOf(word)
        val hit = ForeignNames.lookup(text, i, word) ?: return null
        val k = hit.indexOf('\u0301')
        return hit.substring(0, k - 1) + "+" + hit[k - 1] + hit.substring(k + 1)
    }

    @Test fun namesKeepTheirStressInEveryCase() {
        assertEquals("см+итом", at("Он ехал в одном купе со Смитом.", "Смитом"))
        assertEquals("см+ита", at("Смита нигде не было.", "Смита"))
        assertEquals("см+иту", at("Передай Смиту привет.", "Смиту"))
        assertEquals("уа́йта".replace("а́", "+а"), at("Дом Уайта стоял на холме.", "Уайта"))
        assertEquals("ст+ивом", at("Мы со Стивом друзья.", "Стивом"))
        assertEquals("к+евин", at("Кевин молчал.", "Кевин"))
        assertEquals("+оливера", at("У Оливера есть собака.", "Оливера"))
        assertEquals("б+ёртона", at("Фильмы Бертона.", "Бертона"))
        // a text in small letters
        assertEquals("см+итом", at("со смитом", "смитом"))
    }

    @Test fun oneVowelNeedsNoMark() = assertNull(at("Пришёл Смит.", "Смит"))

    @Test fun aNameThatIsAlsoAWord() {
        assertEquals("т+ому", at("Отдай это Тому, он ждёт.", "Тому"))
        assertEquals("к+ита", at("Она позвала Кита и ушла.", "Кита"))
        assertEquals("б+обом", at("Мы с Бобом уехали.", "Бобом"))
        assertEquals("т+ому", at("Я позвонил двоим: Тому и Киту.", "Тому"))
        assertEquals("+аллена", at("Мы видели Аллена вчера.", "Аллена"))
        // the word itself: small letters or the beginning of a sentence, of a quoted phrase, of a line
        assertNull(at("Мы подошли к тому дому.", "тому"))
        assertNull(at("Тому, кто пришёл, дали чаю.", "Тому"))
        assertNull(at("Он ушёл. Тому была причина.", "Тому"))
        assertNull(at("– Кита видно?", "Кита"))
        assertNull(at("Он сказал: «Кита видно».", "Кита"))
        // many of them are not one man
        assertNull(at("Там были Киты и люди.", "Киты"))
        assertNull(at("ТОМУ", "ТОМУ"))
        assertNull(at("Он сказал: – Кита видно!", "Кита"))
        assertNull(at("Они шли по стерне.", "стерне"))
    }

    @Test fun otherWordsAreLeftAlone() {
        for (w in listOf("дом", "смитсоновский", "стивидор", "кузнец")) assertNull(at("слово $w", w))
    }

    @Test fun armenianSurnames() {
        assertEquals("симон+ян", at("– Супруги Симонян получили письмо.", "Симонян"))
        assertEquals("симон+ян", at("Симонян молчал.", "Симонян"))
        assertEquals("погос+яна", at("Он ждал Погосяна у входа.", "Погосяна"))
        assertEquals("петрос+яном", at("Разговор с Петросяном был короткий.", "Петросяном"))
        assertEquals("бабадж+анян".replace("+а", "а").replace("нян", "н+ян"), at("Пришёл Бабаджанян.", "Бабаджанян"))
        assertEquals("захар+ян", at("Доктор Захарян вышел.", "Захарян"))
        assertEquals("мнацакан+янц", at("Доктор Мнацаканянц вышел.", "Мнацаканянц"))
        assertEquals("микаэл+яну", at("Передайте Микаэляну.", "Микаэляну"))
    }

    @Test fun ordinaryWordsAreLeftToTheDictionary() {
        for ((t, w) in listOf("Рассеян он был с детства." to "Рассеян", "Потерян ключ." to "Потерян", "Обменян товар." to "Обменян",
                "Потяну за верёвку." to "Потяну", "Афинян разбили." to "Афинян", "Римлян было мало." to "Римлян",
                "Бал в Ледяном доме." to "Ледяном", "Живёт в Серебряном Бору." to "Серебряном", "Это Браян." to "Браян",
                "Читал «Рамаяну» и Рамаяну." to "Рамаяну", "он был рассеян" to "рассеян", "много крестьян" to "крестьян", "Дом Ян." to "Ян"))
            assertNull(w, at(t, w))
    }
}
