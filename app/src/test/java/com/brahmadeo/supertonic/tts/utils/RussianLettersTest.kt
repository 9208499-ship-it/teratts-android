package com.brahmadeo.supertonic.tts.utils

import org.junit.Assert.assertEquals
import org.junit.Test

class RussianLettersTest {
    private fun says(from: String, to: String) = assertEquals(to, RussianLetters.apply(from))
    private fun same(text: String) = assertEquals(text, RussianLetters.apply(text))

    @Test fun aLetterIsNamed() {
        says("Испытывали «изделие М» — новый прибор.", "Испытывали «изделие +эм» — новый прибор.")
        says("У нас есть план Б.", "У нас есть план б+э.")
        says("План Б. Он простой.", "План б+э. Он простой.")
        says("вариант В не годится", "вариант в+э не годится")
        says("пункты А, Б и В", "пункты А, б+э и в+э")
        says("буква «К»", "буква «к+а»")
        says("час Ч настал", "час ч+э настал")
    }

    @Test fun numbersAndShapes() {
        says("Т-34 и М16", "т+э 34 и +эм 16")
        says("С-300", "+эс 300")
        says("П-образный стол", "п+э-образный стол")
        says("7Б класс, 7-В класс", "7 б+э класс, 7 в+э класс")
        says("класс 7-В, 5В класс", "класс 7 в+э, 5 в+э класс")
        same("напряжение 220В, батарейка 5В")
        same("мороз 20С")
    }

    @Test fun aHiddenName() {
        says("господин Н. вошёл", "господин +эн вошёл")
        says("в городе К. жил купец", "в городе к+а жил купец")
        says("Р. и Л. пришли", "+эр и +эл пришли")
        same("господин М. Иванов")
    }

    @Test fun leftAlone() {
        same("М. Иванов и А. С. Пушкин")
        same("Чехов А. П. был врачом")
        same("П-привет, М-м-м, П… привет, П... привет")
        same("В лесу. К вечеру. С утра")
        same("ГЛАВА Б ПЕРВАЯ, Я Б ХОТЕЛ")
        same("— М? — переспросил он.")
        same("Людовик Х")
        same("Т. е. он знал. Т. к. было поздно")
        same("20 °С")
        same("Ч+ем дальше, тем лучше")
        same("Полковник В ОТСТАВКЕ")
    }
}
