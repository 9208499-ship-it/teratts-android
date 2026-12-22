package com.brahmadeo.supertonic.tts.utils

import org.junit.Assert.*
import org.junit.Test

class SavedAudioTest {
    @Test fun aChapterReplacesBothKindsOfFile() {
        assertEquals(listOf("05 - Глава 5.m4a", "05 - Глава 5.wav"), AudioPublisher.variants("05 - Глава 5.m4a"))
        assertEquals(listOf("05 - Глава 5.m4a", "05 - Глава 5.wav"), AudioPublisher.variants("05 - Глава 5.wav"))
        assertEquals(listOf("x.webm"), AudioPublisher.variants("x.webm"))
    }

    @Test fun temporaryNameIsNeverAChapter() {
        val name = "05 - Т. 1. Начало.m4a"
        assertEquals("05 - Т. 1. Начало~new.m4a", AudioPublisher.tempName(name))
        assertFalse(AudioPublisher.tempName(name) in AudioPublisher.variants(name))
    }

    @Test fun marksAloneAreNothingToSay() {
        for (s in listOf("", "…", " — * * *", "«»?!\u2029", "+")) assertFalse(s, SpokenProgress.speakable(s))
        for (s in listOf("ё", "Ё!", "Я", "ok", "7")) assertTrue(s, SpokenProgress.speakable(s))
    }
}
