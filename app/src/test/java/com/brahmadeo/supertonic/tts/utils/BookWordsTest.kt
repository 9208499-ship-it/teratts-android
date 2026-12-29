package com.brahmadeo.supertonic.tts.utils

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BookWordsTest {
    @After fun back() { NetStress.leaveForTest(null) }

    private fun items(text: String, vararg marks: Pair<String, Float>): List<BookWords.Item> {
        val m = marks.associate { (w, s) -> w.replace("+", "") to NetStress.Hit(w, s) }
        return BookWords.order(BookWords.group(BookWords.forms(listOf(text)), m))
    }

    @Test fun formsOfANameGoTogether() {
        val l = items("Пришёл Тармулев. Тармулева ждали. Мы видели Тармулева у Тармулевых.",
            "тарм+улев" to .9f, "тарм+улева" to .95f, "тарм+улевых" to .99f)
        assertEquals(1, l.size)
        assertEquals(listOf("тармулева", "тармулев", "тармулевых"), l[0].forms.map { it.word })
        assertEquals(4, l[0].count)
        assertTrue(!l[0].doubt)
    }

    @Test fun anotherWordBetweenDoesNotPartTheForms() {
        val l = items("Тармулева Тармулевский Тармулевых", "тарм+улева" to .9f, "тарм+улевский" to .9f, "тарм+улевых" to .9f)
        assertEquals(listOf(listOf("тармулева", "тармулевых"), listOf("тармулевский")), l.map { i -> i.forms.map { it.word } }.sortedBy { -it.size })
    }

    @Test fun aPlaceIsKeptWhenANameGetsItsStress() {
        assertEquals(StressHere.unmarked("Тармулев запер замок."), StressHere.unmarked("Тармул+ев запер замок."))
        assertEquals(listOf("Са\u0301вина", "вина"), StressHere.WORD.findAll("Са\u0301вина, вина").map { it.value }.toList())
        assertEquals("Са\u0301вина в+ина", StressContext.of("Са\u0301вина в+ина").apply("Са\u0301вина вина"))
    }

    @Test fun anotherStressOrWordStaysApart() {
        assertEquals(2, items("Крумза Крумзой", "кр+умза" to .9f, "крумз+ой" to .9f).size)
        assertEquals(2, items("Барлинка Барлинский", "б+арлинка" to .9f, "б+арлинский" to .9f).size)
        // the name and the word written alike
        assertEquals(2, items("Гандола и гандолы", "ганд+ола" to .9f, "ганд+олы" to .9f).size)
    }

    @Test fun doubtfulFirstThenFrequent() {
        val l = items("Ромуза Ромуза Ромуза кулдыба вастрига вастрига",
            "ром+уза" to .99f, "кулд+ыба" to .5f, "вастр+ига" to .95f)
        assertEquals(listOf("кулдыба", "ромуза", "вастрига"), l.map { it.forms[0].word })
    }

    @Test fun headingsAndMarkedWordsAreNotTaken() =
        assertEquals(listOf("тармулев"), BookWords.forms(listOf("ГЛАВА ПЕРВАЯ. Тармулев, кулд+ыба, дом, вас\u0301трига")).map { it.word })

    @Test fun theChoiceGoesToTheOtherForms() {
        assertEquals(mapOf("тармулев" to "тармул+ев", "тармулева" to "тармул+ева"),
            BookWords.spread("тармулев", "тармул+ев", listOf("тармулева")))
        // the stress is on what the forms do not share
        assertEquals(mapOf("тармула" to "тармул+а"), BookWords.spread("тармула", "тармул+а", listOf("тармулы")))
        assertEquals(mapOf("бертова" to "б+ёртова", "бертову" to "б+ёртову"), BookWords.spread("бертова", "б+ёртова", listOf("бертову")))
        // said otherwise altogether: only this form
        assertEquals(mapOf("тармулев" to "тар мул+ев"), BookWords.spread("тармулев", "тар мул+ев", listOf("тармулева")))
    }

    @Test fun theNetworkLeavesHomographsAlone() {
        val was = NetStress.net
        try {
            NetStress.leaveForTest(setOf("замок"))
            NetStress.net = { w -> w.split('\n').joinToString("\n") { if (it == "бертов") "б+ёртов\t0.9" else if (it == "кривда") "чуж+ое\t0.9" else if (it == "замок") "зам+ок\t0.9" else "" } }
            assertEquals("бё\u0301ртов", NetStress.lookup("бертов"))
            assertNull(NetStress.lookup("замок"))
            assertNull(NetStress.lookup("дом"))
            assertNull(NetStress.lookup("abcd"))
            // not the same word: not taken
            assertNull(NetStress.lookup("кривда"))
            // no list of homographs: silent
            NetStress.leaveForTest(null)
            assertNull(NetStress.lookup("бертов"))
        } finally { NetStress.net = was }
    }
}
