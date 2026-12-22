package com.brahmadeo.supertonic.tts.utils

import org.junit.Assert.*
import org.junit.Test

class ReadingToolsCopyTest {
    @Test fun onlyStatisticsAndFiltersAreCopied() {
        assertEquals("l", ReadingTools.copied("ms:2026-12-22"))
        assertEquals("set", ReadingTools.copied("done:2026-12-22"))
        for (k in listOf("links", "brackets", "headers", "footnotes")) assertEquals("b", ReadingTools.copied(k))
        for (k in listOf("history:book_1.epub", "ms:", "ms:2026-12-22x", "other")) assertNull(k, ReadingTools.copied(k))
    }

    @Test fun aDayIsNotCountedTwice() {
        assertNull(ReadingTools.merged("ms:2026-12-22", 5000L, 5000L))
        assertNull(ReadingTools.merged("ms:2026-12-22", 5000L, 3000L))
        assertEquals(9000L, ReadingTools.merged("ms:2026-12-22", 5000L, 9000L))
    }

    @Test fun finishedBooksOfBothAreKept() {
        assertEquals(setOf("a", "b"), ReadingTools.merged("done:2026-12-22", setOf("a"), setOf("b")))
        assertNull(ReadingTools.merged("done:2026-12-22", setOf("a", "b"), setOf("a")))
    }

    @Test fun aSettingChosenHereStays() {
        assertNull(ReadingTools.merged("links", true, false))
    }
}
