package com.brahmadeo.supertonic.tts.utils

import org.junit.Assert.assertEquals
import org.junit.Test

class RussianNumberNormalizerTest {
    private val reader = RussianNumberNormalizer()
    private fun check(input: String, expected: String) =
        assertEquals(input, expected, reader.normalize(input))

    @Test fun largeNumbers() {
        check("1 250 рублей", "тысяча двести пятьдесят рублей")
        check("около 1 250 рублей", "около тысячи двухсот пятидесяти рублей")
        check("1 000 000 рублей", "один миллион рублей")
        check("1 500 м", "тысяча пятьсот метров")
        check("12 345,67 руб.", "двенадцать тысяч триста сорок пять целых шестьдесят семь сотых рубля.")
        check("1 250,50 ₽", "тысяча двести пятьдесят целых пятьдесят сотых рубля")
        check("2\u00a0000\u202f000", "два миллиона")
        check("1 000 000 000", "один миллиард")
    }

    @Test fun spaceVariants() {
        val separators = " \u00a0\u202f\u2009\u2007"
        for (prefix in listOf(1, 2, 3, 5, 10, 11, 21, 100, 312, 999)) {
            for (tail in listOf("000", "001", "002", "011", "012", "021", "022", "100", "250", "999")) {
                for (unit in listOf("руб.", "мин")) {
                    val expected = reader.normalize("$prefix$tail $unit")
                    for (space in separators) check("$prefix$space$tail $unit", expected)
                }
            }
        }
    }

    @Test fun feminineNouns() {
        check("2 минуты", "две минуты")
        check("1 секунда", "одна секунда")
        check("через 1 минуту", "через одну минуту")
        check("через 21 минуту", "через двадцать одну минуту")
        check("22 страницы", "двадцать две страницы")
        check("2 недели", "две недели")
        check("1 книгу", "одну книгу")
        check("1 021 страницу", "тысяча двадцать одну страницу")
        check("2 главы", "две главы")
        check("2 части", "две части")
    }

    @Test fun retainOtherForms() {
        check("2 часа", "два часа")
        check("11 минут", "одиннадцать минут")
        check("112 книг", "сто двенадцать книг")
        check("из 2 книг", "из двух книг")
        check("к 2 минутам", "к двум минутам")
        check("с 1 книгой", "с одной книгой")
        check("через 2 мин", "через две минуты")
        check("1 мая", "первое мая")
    }

    @Test fun separateNumbers() {
        check("8 900 123 45 67", "восемь девять ноль ноль один два три четыре пять шесть семь")
        check("+7 900 123", "плюс семь девятьсот сто двадцать три")
        check("+7 (900) 123-00-07", "плюс семь девять ноль ноль один два три ноль ноль ноль семь")
        check("№ 123 456", "№ сто двадцать три четыреста пятьдесят шесть")
        check("8 000-9 000 рублей", "от восьми тысяч до девяти тысяч рублей")
        check("15 000–20 000 рублей", "от пятнадцати тысяч до двадцати тысяч рублей")
        check("код 123 456", "код сто двадцать три четыреста пятьдесят шесть")
        check("01 250", "один двести пятьдесят")
        check("1\n250", "один двести пятьдесят")
        check("1 23 456", "один двадцать три четыреста пятьдесят шесть")
    }
}
