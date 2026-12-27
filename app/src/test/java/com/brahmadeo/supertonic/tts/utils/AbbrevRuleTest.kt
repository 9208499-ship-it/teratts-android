package com.brahmadeo.supertonic.tts.utils

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AbbrevRuleTest {
    private fun run(term: String, with: String, text: String) =
        AbbrevRule.pattern(term, with, true)!!.matcher(text).replaceAll(with)

    @Test fun wordsKeepTheirInsides() {
        for (t in listOf("Он хотел курить.", "Прокуратура молчала.", "Уронил гуртом", "Был хмур.", "кур.")) assertEquals(t, run("ур.", "уровень", t))
    }

    @Test fun theAbbreviationIsRead() {
        assertEquals("Маг, уровень 5", run("ур.", "уровень", "Маг, ур. 5"))
        assertEquals("т.е. 5 тонна", run("т.", "тонна", "т.е. 5 т."))
        assertEquals("5 уровень, 7уровень и уровень12", run("ур.", "уровень", "5 ур., 7ур. и Ур.12"))
        assertEquals("то есть он, а не этоем", run("т.е.", "то есть", "т.е. он, а не этоем"))
    }

    @Test fun realExpressionsStayAsTheyAre() {
        for (r in listOf("\\bур\\.", "ур", "ур.*", "(ур|рк).", "ку?р.")) assertNull(r, AbbrevRule.pattern(r, "уровень", true))
        assertNull(AbbrevRule.pattern("вс.", "вс+ё", true))
        assertTrue(AbbrevRule.insideWords("рк"))
        assertTrue(AbbrevRule.insideWords("р.к"))
        assertFalse(AbbrevRule.insideWords("ур."))
        assertFalse(AbbrevRule.insideWords("\\bрк\\b"))
    }
}
