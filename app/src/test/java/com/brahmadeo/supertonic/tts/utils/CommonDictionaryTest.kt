package com.brahmadeo.supertonic.tts.utils

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** (1.78) Народный словарь: что из личного словаря можно отправить, как читается скачанный файл. */
class CommonDictionaryTest {
    private fun item(t: String, r: String, regex: Boolean = false) = LexiconItem(term = t, replacement = r, isRegex = regex)

    @Test fun onlyStressOfOneWord() {
        assertEquals("стены" to "стен+ы", CommonDictionary.shareable(item("стены", "стен+ы")))
        assertEquals("стены" to "ст+ены", CommonDictionary.shareable(item("Стены", "сте́ны")))
        assertEquals("все" to "вс+ё", CommonDictionary.shareable(item("все", "вс+ё")))
        assertNull(CommonDictionary.shareable(item("у стены", "у стен+ы")))       // фраза
        assertNull(CommonDictionary.shareable(item("ооо", "общество")))           // замена
        assertNull(CommonDictionary.shareable(item("стен\\w+", "стен+ы", regex = true)))
        assertNull(CommonDictionary.shareable(item("стены", "ст+ен+ы")))          // два ударения
        assertNull(CommonDictionary.shareable(item("стены", "с+тены")))           // не на гласной
        assertNull(CommonDictionary.shareable(item("windows", "w+indows")))
    }

    @Test fun parseFile() {
        val text = "# TeraTTS\n# submit: https://x.workers.dev/v1/submit\nтворог\tтвор+ог\nплохо\tхор+ошо\n"
        assertEquals(mapOf("творог" to "твор+ог"), CommonDictionary.parse(text))
        assertEquals("https://x.workers.dev/v1/submit", CommonDictionary.submitUrl(text))
        assertNull(CommonDictionary.submitUrl("# submit: http://x\n"))
    }
}
