package com.brahmadeo.supertonic.tts.utils

import org.junit.Assert.assertEquals
import org.junit.Test

class StressShiftTest {
    @Test fun preservesLiteralStressWhenAnActionFollowsTheHand() {
        for (text in listOf(
            "Это на руку надевают перед измерением давления.",
            "Это ей на руку наложили повязку.",
            "Она нанесла крем только на руку."
        )) {
            assertEquals(text, StressShift.apply(text))
        }
    }

    @Test fun stillMovesTheStressForTheIdiom() {
        assertEquals("Это ему н+аруку.", StressShift.apply("Это ему на руку."))
        assertEquals("Это н+аруку врагу.", StressShift.apply("Это на руку врагу."))
        assertEquals(
            "Такая спешка была мне только н+аруку.",
            StressShift.apply("Такая спешка была мне только на руку.")
        )
    }
}
