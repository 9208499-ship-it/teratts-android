package com.brahmadeo.supertonic.tts.utils

import org.junit.Assert.assertEquals
import org.junit.Test

class ReadingFiltersTest {
    @Test fun nestedAndOpen() {
        assertEquals("До после", ReadingFilters.withoutBrackets("До(слова [и ещё])после"))
        assertEquals("Текст (остался", ReadingFilters.withoutBrackets("Текст (остался"))
        assertEquals("Текст) дальше", ReadingFilters.withoutBrackets("Текст) дальше"))
        assertEquals("А Б В", ReadingFilters.withoutBrackets("А{х}Б[у]В"))
    }

    @Test fun repeatedHeadersOnly() {
        val pages = listOf("Книга 1\nПервая", "Книга 2\nВторая", "Книга 3\nТретья", "Глава\nТекст")
        assertEquals("Первая\n\nВторая\n\nТретья\n\nГлава\nТекст", ReadingFilters.pages(pages))
        assertEquals(pages.take(2).joinToString("\n\n"), ReadingFilters.pages(pages.take(2)))
        assertEquals("Строка\n\nСтрока\n\nСтрока", ReadingFilters.pages(List(3) { "Строка" }))
    }
}
