package com.brahmadeo.supertonic.tts.utils

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File

class BookFileNameTest {
    @Test fun aTakenNameIsLeftAlone() {
        assertEquals("Река.m4b", BookFile.freeName("Река") { false })
        assertEquals("Река (3).m4b", BookFile.freeName("Река") { it in setOf("Река.m4b", "Река (2).m4b") })
        assertTrue(BookFile.partName("Река.m4b").let { it != "Река.m4b" && it.startsWith("Река~") && it.endsWith(".m4b") })
    }

    @Test fun copyingStopsWhenTold() {
        val f = File.createTempFile("copy", ".bin").apply { writeBytes(ByteArray(300_000) { it.toByte() }) }
        val whole = ByteArrayOutputStream()
        assertEquals(300_000L, BookFile.copy(f, whole) { true })
        assertTrue(whole.toByteArray().contentEquals(f.readBytes()))
        var n = 0
        assertEquals(-1L, BookFile.copy(f, ByteArrayOutputStream()) { n++ < 2 })
        f.delete()
    }
}
