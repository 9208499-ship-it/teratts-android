package com.brahmadeo.supertonic.tts.utils

import org.junit.Assert.assertEquals
import org.junit.Test

class RussianCapsTest {
    private fun says(from: String, to: String) = assertEquals(to, RussianCaps.fix(from))

    @Test fun abbreviationsByLetters() {
        says("Он жил в СССР.", "Он жил в эсэсэс+эр.")
        says("Служил в МВД и ВДВ.", "Служил в эмвэд+э и вэдэв+э.")
        says("Это ЦРУ.", "Это цэ-эр-+у.")
        says("Приехал БТР.", "Приехал бэтэ-+эр.")
        says("Сел за БТРом.", "Сел за бэтэ-+эром.")
        says("Он из ФСБ.", "Он из эфэсб+э.")
    }

    @Test fun abbreviationsAsWords() {
        says("Он из МИД и НИИ.", "Он из мид и ни+и.")
        says("Боец ОМОН", "Боец ОМОН")
    }

    @Test fun capitalsAreWords() {
        says("СТОЙТЕ! Куда?", "Стойте! Куда?")
    }
}
