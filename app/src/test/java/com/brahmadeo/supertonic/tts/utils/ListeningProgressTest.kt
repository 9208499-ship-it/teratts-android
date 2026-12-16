package com.brahmadeo.supertonic.tts.utils

import org.junit.Assert.*
import org.junit.Test

class ListeningProgressTest {
    private val chapter = ListeningProgress(listOf("A".repeat(140), "B".repeat(420)))

    @Test fun tracksCharactersAndPartialPhrase() {
        assertEquals(40, chapter.at(0, -1f, 1f).seconds)
        assertEquals(0.25f, chapter.at(1, 0f, 1f).fraction, 0.0001f)
        assertEquals(0.625f, chapter.at(1, 0.5f, 1f).fraction, 0.0001f)
        assertEquals(15, chapter.at(1, 0.5f, 1f).seconds)
        assertEquals(8, chapter.at(1, 0.5f, 2f).seconds)
        assertTrue(chapter.at(1, 0.5f, 2f).approximate)
    }

    @Test fun realRecordingTakesPrecedence() {
        val pos = chapter.at(0, 0.5f, 2f, timedSeconds = 17, otherChars = 300)
        assertFalse(pos.approximate)
        assertEquals(17, pos.seconds)
        assertEquals(0, chapter.at(0, 0f, 1f, timedSeconds = 0).seconds)
    }

    @Test fun lookingAtAnotherChapterKeepsAudioTime() {
        assertEquals(5, chapter.at(0, 0f, 2f, otherChars = 140).seconds)
        assertEquals(0, chapter.at(1, 0f, 1f, otherChars = 0).seconds)
    }

    @Test fun boundariesAndEmptyTexts() {
        assertEquals(40, chapter.at(-1, Float.NaN, 0f).seconds)
        assertEquals(0, chapter.at(1, 2f, 1f).seconds)
        assertEquals(1f, chapter.at(99, 0f, 1f).fraction, 0f)
        assertEquals(0, ListeningProgress(emptyList()).at(0, -1f, 1f).seconds)
        assertEquals(0f, ListeningProgress(listOf("")).at(0, -1f, 1f).fraction, 0f)
    }

    @Test fun progressDoesNotGoBackwards() {
        val many = ListeningProgress(List(1000) { "x".repeat(it % 125 + 1) })
        var previous = many.at(0, 0f, 1.25f)
        for (i in 0 until 1000) for (p in 0..10) {
            val current = many.at(i, p / 10f, 1.25f)
            assertTrue(current.seconds in 0..previous.seconds)
            assertTrue(current.fraction in previous.fraction..1f)
            previous = current
        }
        assertEquals(0, previous.seconds)
        assertEquals(1f, previous.fraction, 0f)
    }
}
