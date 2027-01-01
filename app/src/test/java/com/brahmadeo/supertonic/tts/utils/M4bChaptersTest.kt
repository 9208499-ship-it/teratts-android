package com.brahmadeo.supertonic.tts.utils

import java.io.ByteArrayOutputStream
import java.io.File
import org.junit.Assert.*
import org.junit.Test

class M4bChaptersTest {
    private fun i32(v: Int) = byteArrayOf((v ushr 24).toByte(), (v ushr 16).toByte(), (v ushr 8).toByte(), v.toByte())
    private fun box(t: String, vararg p: ByteArray): ByteArray {
        val o = ByteArrayOutputStream()
        o.write(i32(8 + p.sumOf { it.size })); o.write(t.toByteArray()); p.forEach { o.write(it) }
        return o.toByteArray()
    }
    private val mvhd = box("mvhd", i32(0), i32(0), i32(0), i32(1000), i32(5000), ByteArray(76), i32(2))
    private val trak = box("trak", box("tkhd", i32(7), i32(0), i32(0), i32(1), ByteArray(68)))
    private val sound = ByteArray(300) { it.toByte() }

    private fun made(moovFirst: Boolean): File = File.createTempFile("book", ".m4b").apply {
        val moov = box("moov", mvhd, trak)
        val mdat = box("mdat", sound)
        writeBytes(box("ftyp", "isom".toByteArray()) + if (moovFirst) moov + mdat else mdat + moov)
    }

    private fun boxes(b: ByteArray, from: Int, to: Int): List<Triple<String, Int, Int>> {
        val out = ArrayList<Triple<String, Int, Int>>()
        var p = from
        while (p < to) {
            val n = ((b[p].toInt() and 255) shl 24) or ((b[p + 1].toInt() and 255) shl 16) or ((b[p + 2].toInt() and 255) shl 8) or (b[p + 3].toInt() and 255)
            out.add(Triple(String(b, p + 4, 4, Charsets.ISO_8859_1), p, n)); p += n
        }
        assertEquals(to, p)
        return out
    }

    @Test fun theSoundStaysWhereItWas() {
        for (first in listOf(false, true)) {
            val f = made(first)
            val before = f.readBytes()
            val at = String(before, Charsets.ISO_8859_1).indexOf("mdat") + 4
            M4bChapters.write(f, Mp4Tags.Tags(title = "Книга", audiobook = true),
                listOf(M4bChapters.Chapter("Глава 1", 0), M4bChapters.Chapter("Глава 2", 2000)), 5000)
            val b = f.readBytes()
            assertArrayEquals(sound, b.copyOfRange(at, at + sound.size))
            val top = boxes(b, 0, b.size)
            assertEquals(if (first) listOf("ftyp", "free", "mdat", "mdat", "moov") else listOf("ftyp", "mdat", "mdat", "moov"), top.map { it.first })
            val moov = top.last()
            assertEquals(listOf("mvhd", "trak", "trak", "udta"), boxes(b, moov.second + 8, moov.second + moov.third).map { it.first })
            f.delete()
        }
    }

    @Test fun aLongTitleIsCutBetweenLetters() {
        assertEquals("яя", String(M4bChapters.utf8("яяя", 5), Charsets.UTF_8))
        assertEquals("a", String(M4bChapters.utf8("a😀", 4), Charsets.UTF_8))
        assertEquals("abc", String(M4bChapters.utf8("abc", 255), Charsets.UTF_8))
    }
}
