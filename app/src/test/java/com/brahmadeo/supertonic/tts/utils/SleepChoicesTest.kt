package com.brahmadeo.supertonic.tts.utils

import org.junit.Assert.assertEquals
import org.junit.Test

class SleepChoicesTest {
    @Test fun theLastChoiceComesFirst() {
        assertEquals(listOf(30, 5, 10, 15, 20, 45, 60, 90, 120), SleepTimer.ordered(30))
        assertEquals(SleepTimer.CHAPTER_END, SleepTimer.ordered(SleepTimer.CHAPTER_END).first())
        assertEquals(SleepTimer.MINUTES.size + 1, SleepTimer.ordered(SleepTimer.CHAPTER_END).size)
        assertEquals(SleepTimer.MINUTES, SleepTimer.ordered(0))
    }
}
