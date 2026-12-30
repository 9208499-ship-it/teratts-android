package com.brahmadeo.supertonic.tts.utils

import org.junit.Assert.*
import org.junit.Test
import java.time.LocalDate

class ReadingStatsTest {
    private val today = LocalDate.of(2027, 1, 3)
    private val all = mapOf<String, Any>(
        "ms:2027-01-03" to 60_000L, "ms:2026-12-29" to 120_000L, "ms:2026-12-27" to 1_000_000L, "ms:2025-05-05" to 5_000L,
        "done:2027-01-02" to setOf("a"), "done:2026-12-28" to setOf("a", "b"), "done:2026-03-01" to setOf("c"),
        "done:2025-12-31" to setOf("d"), "links" to true, "history:x" to "[]")

    @Test fun periodsAcrossTheNewYear() {
        val p = ReadingTools.periods(all, today)
        assertEquals(listOf(0, 2, 1, 1, 3), p.map { it.books.size })
        assertEquals(listOf(60L, 180L, 60L, 60L, 1120L), p.map { it.seconds })
    }

    @Test fun finishedLatestFirstEachOnce() {
        assertEquals(listOf("a", "b", "c", "d"), ReadingTools.finished(all).map { it.book })
        assertEquals(LocalDate.of(2027, 1, 2), ReadingTools.finished(all).first().day)
    }

    @Test fun words() = assertEquals(listOf("1 книга", "3 книги", "11 книг", "21 книга", "5 книг"),
        listOf(1, 3, 11, 21, 5).map { ReadingTools.books(it) })

    @Test fun whereTheVoicingBegins() {
        assertEquals(-1, BookPrep.startAt(null, null))
        assertEquals(4, BookPrep.startAt(4, 0.3f))
        assertEquals(4, BookPrep.startAt(4, null))
        assertEquals(-1, BookPrep.startAt(30, 0.95f))
    }
}
