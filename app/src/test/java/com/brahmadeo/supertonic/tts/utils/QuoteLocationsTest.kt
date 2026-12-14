package com.brahmadeo.supertonic.tts.utils

import org.junit.Assert.assertEquals
import org.junit.Test

class QuoteLocationsTest {
    private val repeated = "Герой вышел из дома, обернулся и вдруг заметил, что за ним давно кто-то идёт."
    private val chapter = "$repeated $repeated"
    private val second = repeated.length + 1

    @Test fun anchoredQuoteKeepsSecondOccurrenceWhenSpeechChunksAreMerged() {
        val longer = TextNormalizer().splitIntoSentences(chapter, "ru", PlaybackPrefs.ChunkMode.DEFAULT)
        assertEquals(1, longer.size)
        val shorter = TextNormalizer().splitIntoSentences(chapter, "ru", PlaybackPrefs.ChunkMode.SMALL)
        val offset = DialogueAnalyzer2.locateRanges(chapter, shorter)[1]?.first ?: -1
        val quote = Quotes.Quote("book", "chapter", shorter[1], 1L, 0, 1, offset = offset)
        val locations = Quotes.Locations(chapter, "ru")
        assertEquals(second, locations.offset(quote))
        assertEquals(0, locations.phrase(quote, longer))
        assertEquals(1, locations.phrase(quote, shorter))
    }

    @Test fun legacyQuoteCanRecoverItsPlaceFromAnotherChunkSize() {
        val quote = Quotes.Quote("book", "chapter", repeated, 1L, 0, 1)
        val locations = Quotes.Locations(chapter, "ru")
        assertEquals(second, locations.offset(quote))
    }
}
