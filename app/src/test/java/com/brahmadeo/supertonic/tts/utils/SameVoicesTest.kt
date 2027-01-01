package com.brahmadeo.supertonic.tts.utils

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
}
