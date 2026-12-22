package com.brahmadeo.supertonic.tts.utils

import org.junit.Assert.*
import org.junit.Test
import java.io.File

class SmallLogTest {
    private fun temp() = File.createTempFile("small", ".log").also { it.deleteOnExit() }

    @Test fun keepsAppendingWhileSmall() {
        val f = temp()
        repeat(3) { SmallLog.append(f, "line $it\n", max = 1000, keep = 100) }
        assertEquals("line 0\nline 1\nline 2\n", f.readText())
    }

    @Test fun cutsToWholeLastLines() {
        val f = temp()
        repeat(500) { SmallLog.append(f, "строка $it\n", max = 1000, keep = 200) }
        assertTrue(f.length() < 1100)
        val lines = f.readLines()
        assertEquals("строка 499", lines.last())
        val first = lines.first().removePrefix("строка ").toInt()
        assertEquals((first..499).map { "строка $it" }, lines)
        assertFalse(File(f.path + ".part").exists())
    }

    @Test fun oneEndlessLineIsDropped() {
        val f = temp()
        f.writeText("x".repeat(5000))
        SmallLog.append(f, "new\n", max = 1000, keep = 200)
        assertEquals("new\n", f.readText())
    }
}
