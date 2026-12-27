package com.brahmadeo.supertonic.tts.utils

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SoftHyphensTest {
    private fun h(s: String) = SoftHyphens.mark(s).first.replace(SoftHyphens.SHY, '-')

    @Test fun words() {
        assertEquals("мо-ло-ко", h("молоко"))
        assertEquals("кар-ман", h("карман"))
        assertEquals("боль-шой", h("большой"))
        assertEquals("май-ка", h("майка"))
        assertEquals("подъ-езд", h("подъезд"))
        assertEquals("сес-тра", h("сестра"))
    }

    @Test fun neverBadBreaks() {
        val text = "Старинный город славился просторными площадями, вымощенными разноцветными камнями, и вместительными " +
            "зернохранилищами. Окружённые тенистыми садами, чувства, агентство, объявление, семья, её, яйцо, взгляд, монстр, Подъезжая"
        for (w in Regex("[А-Яа-яЁё]+").findAll(text)) {
            val parts = h(w.value).split('-')
            for (p in parts) if (parts.size > 1) {
                assertTrue("${w.value}: $parts", p.any { it.lowercaseChar() in "аеёиоуыэюя" })
                assertTrue("${w.value}: $parts", p[0].lowercaseChar() !in "йьъ")
            }
            if (parts.size > 1) { assertTrue(parts.first().length > 1); assertTrue(parts.last().length > 1) }
            if (w.value.length > 9) assertTrue("${w.value}: $parts", parts.size > 2)
        }
    }

    @Test fun leftAlone() {
        assertEquals("ГОСТ АЭРОПОРТ", h("ГОСТ АЭРОПОРТ"))
        assertEquals("window, дом, она", h("window, дом, она"))
        assertEquals("само\u00ADлёт", SoftHyphens.mark("само\u00ADлёт").first)
    }

    @Test fun placesKept() {
        val t = "Больша\u0301я «кружка» молока, window."
        val (m, at) = SoftHyphens.mark(t)
        for (i in t.indices) assertEquals(t[i], m[at[i]])
        assertEquals(m.length, at[t.length])
        assertEquals(t, m.filter { it != SoftHyphens.SHY })
    }
}
