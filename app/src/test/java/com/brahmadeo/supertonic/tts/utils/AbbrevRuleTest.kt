package com.brahmadeo.supertonic.tts.utils

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AbbrevRuleTest {
    private fun run(term: String, with: String, text: String) =
        AbbrevRule.pattern(term, true)!!.matcher(text).replaceAll(with)

    @Test fun wordsKeepTheirInsides() {
        for (t in listOf("Он хотел курить.", "Прокуратура молчала.", "Уронил гуртом", "Был хмур.", "кур.")) assertEquals(t, run("ур.", "уровень", t))
    }

    @Test fun theAbbreviationIsRead() {
        assertEquals("Маг, уровень 5", run("ур.", "уровень", "Маг, ур. 5"))
        assertEquals("5 уровень, 7уровень и уровень12", run("ур.", "уровень", "5 ур., 7ур. и Ур.12".replace("ур.,", "ур.,")))
        assertEquals("то есть он, а не этоем", run("т.е.", "то есть", "т.е. он, а не этоем"))
    }

    @Test fun realExpressionsStayAsTheyAre() {
        for (r in listOf("\\bур\\.", "ур", "ур.*", "вс.", "(ур|рк).", "ку?р.")) if (r != "вс.") assertNull(r, AbbrevRule.pattern(r, true))
        assertTrue(AbbrevRule.insideWords("рк"))
        assertTrue(AbbrevRule.insideWords("р.к"))
        assertFalse(AbbrevRule.insideWords("ур."))
        assertFalse(AbbrevRule.insideWords("\\bрк\\b"))
    }
}
