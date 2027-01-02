package com.brahmadeo.supertonic.tts.utils

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 3.30: chapters put into one file are read by the same voices; the other settings do not matter. */
class SameVoicesTest {
    private val now = mapOf("роли" to "true", "голос рассказчика" to "a", "женский голос" to "b", "паузы" to "1.0")

    @Test fun pausesDoNotMatter() = assertTrue(BookPrep.sameVoices(now + ("паузы" to "0.8"), now))
    @Test fun anotherNarratorDoes() = assertFalse(BookPrep.sameVoices(now + ("голос рассказчика" to "c"), now))
    @Test fun aHeroAddedDoes() = assertFalse(BookPrep.sameVoices(now, now + ("голос главного героя" to "c")))
    @Test fun narratorByNameIsTheMainVoice() {
        val main = now + mapOf("голос" to "a.wav", "голос рассказчика" to "")
        assertTrue(BookPrep.sameVoices(main, main + ("голос рассказчика" to "a.wav")))
        assertTrue(BookPrep.sameVoices(main + ("голос рассказчика" to "a.json"), main))
        assertFalse(BookPrep.sameVoices(main, main + ("голос рассказчика" to "c.wav")))
    }
    @Test fun rolesSwitchedOffDo() = assertFalse(BookPrep.sameVoices(now, now + ("роли" to "false")))
    @Test fun withoutRolesTheirVoicesDoNot() =
        assertTrue(BookPrep.sameVoices(now + ("роли" to "false"), now + mapOf("роли" to "false", "голос рассказчика" to "c")))

    // 3.32: the narrator chosen apart — the main voice is heard nowhere
    private val apart = mapOf("роли" to "true", "голос" to "x.wav", "голос рассказчика" to "n.json", "паузы" to "1.0")
    private fun heard(m: Map<String, String>) = BookPrep.heard(m.toList())
    @Test fun anotherMainVoiceKeepsTheBook() {
        assertTrue(BookPrep.fits(apart, apart + ("голос" to "y.wav")))
        assertTrue(BookPrep.fits(heard(apart).toMap(), apart + ("голос" to "y.wav")))
        assertEquals(BookPrep.voiceTag(heard(apart)), BookPrep.voiceTag(heard(apart + ("голос" to "y.wav"))))
        assertEquals("n.wav", heard(apart).toMap()["голос"])
        assertTrue(BookPrep.sameVoices(apart, heard(apart + ("голос" to "y.wav")).toMap()))
    }
    @Test fun aHeardMainVoiceDoesNot() {
        val main = apart + ("голос рассказчика" to "")
        assertFalse(BookPrep.fits(main, main + ("голос" to "y.wav")))
        assertFalse(BookPrep.fits(apart, apart + ("голос рассказчика" to "m.json")))
        val off = apart + ("роли" to "false")
        assertFalse(BookPrep.fits(off, off + ("голос" to "y.wav")))
        val two = apart + ("только два голоса" to "/f.wav")
        assertFalse(BookPrep.fits(two, two + ("голос" to "y.wav")))
        assertFalse(BookPrep.fits(apart, apart + ("паузы" to "1.2")))
        assertFalse(BookPrep.fits(apart, apart + ("очистка звука" to "true")))
    }
    @Test fun dictionaryKeepsTheBook() = assertTrue(BookPrep.fits(apart + ("словарь" to "true"), apart + ("словарь" to "false")))
}
