package com.brahmadeo.supertonic.tts.utils

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.RandomAccessFile

/**
 * 3.28: an .m4a made by MediaMuxer (one sound track) turned into an audiobook: the book's title, author and
 * cover ([Mp4Tags]) and its chapters. The chapters are written both ways players know: a text track the sound
 * track points to (Apple Books and the like; any number of chapters) and a «chpl» list (many Android players;
 * 255 at most). The sound is not touched: the new header goes to the end of the file, the old one is cut off
 * or, if it came first, marked as free space.
 */
object M4bChapters {
    /** A chapter: its title and where it begins, in milliseconds. */
    class Chapter(val title: String, val startMs: Long)

    private class Box(val type: String, val start: Long, val size: Long, val header: Int) { val end get() = start + size }

    private const val MAX_LIST = 255
    private const val MAX_HEADER = 96L * 1024 * 1024

    private fun u32(b: ByteArray, p: Int) = ((b[p].toLong() and 0xff) shl 24) or ((b[p + 1].toLong() and 0xff) shl 16) or
        ((b[p + 2].toLong() and 0xff) shl 8) or (b[p + 3].toLong() and 0xff)
    private fun u64(b: ByteArray, p: Int) = (u32(b, p) shl 32) or u32(b, p + 4)
    private fun i16(v: Int) = byteArrayOf((v ushr 8).toByte(), v.toByte())
    private fun i32(v: Long) = byteArrayOf((v ushr 24).toByte(), (v ushr 16).toByte(), (v ushr 8).toByte(), v.toByte())
    private fun i32(v: Int) = i32(v.toLong())
    private fun i64(v: Long) = i32(v ushr 32) + i32(v)
    private fun tag(s: String) = s.toByteArray(Charsets.ISO_8859_1)

    private fun box(type: String, vararg parts: ByteArray): ByteArray {
        val o = ByteArrayOutputStream()
        o.write(i32(8 + parts.sumOf { it.size })); o.write(tag(type)); parts.forEach { o.write(it) }
        return o.toByteArray()
    }

    private fun top(f: RandomAccessFile): List<Box> {
        val out = ArrayList<Box>()
        var pos = 0L
        val len = f.length()
        while (pos + 8 <= len) {
            f.seek(pos)
            var size = f.readInt().toLong() and 0xffffffffL
            val type = ByteArray(4).also { f.readFully(it) }.toString(Charsets.ISO_8859_1)
            var header = 8
            if (size == 1L) { size = f.readLong(); header = 16 } else if (size == 0L) size = len - pos
            require(size >= header && pos + size <= len) { "box $type at $pos" }
            out.add(Box(type, pos, size, header))
            pos += size
        }
        return out
    }

    /** The boxes inside [b] from [from] to [to]: type, where it begins, its size (all with 32-bit sizes here). */
    private fun inside(b: ByteArray, from: Int, to: Int): List<Triple<String, Int, Int>> {
        val out = ArrayList<Triple<String, Int, Int>>()
        var p = from
        while (p + 8 <= to) {
            val size = u32(b, p).toInt()
            require(size >= 8 && p + size <= to) { "box inside at $p" }
            out.add(Triple(String(b, p + 4, 4, Charsets.ISO_8859_1), p, size))
            p += size
        }
        return out
    }

    /** [s] in UTF-8, no longer than [max] bytes, no letter cut in two. */
    internal fun utf8(s: String, max: Int): ByteArray {
        var b = s.toByteArray(Charsets.UTF_8)
        var n = s.length
        while (b.size > max) {
            n--
            if (n > 0 && Character.isHighSurrogate(s[n - 1])) n--
            b = s.substring(0, n).toByteArray(Charsets.UTF_8)
        }
        return b
    }

    private fun chpl(chapters: List<Chapter>): ByteArray {
        val o = ByteArrayOutputStream()
        val list = chapters.take(MAX_LIST)
        o.write(i32(0x01000000)); o.write(i32(0)); o.write(list.size)
        for (c in list) { val t = utf8(c.title, 255); o.write(i64(c.startMs * 10_000L)); o.write(t.size); o.write(t) }
        return box("chpl", o.toByteArray())
    }

    /** The text track: one sample a chapter, all in one chunk at [at] in the file. */
    private fun textTrack(id: Long, movieDuration: Long, chapters: List<Chapter>, totalMs: Long, sizes: List<Int>, at: Long): ByteArray {
        val matrix = i32(0x10000) + i32(0) + i32(0) + i32(0) + i32(0x10000) + i32(0) + i32(0) + i32(0) + i32(0x40000000)
        val tkhd = box("tkhd", i32(0x2), i32(0), i32(0), i32(id), i32(0), i32(minOf(movieDuration, 0xffffffffL)),
            ByteArray(8), i16(0), i16(0), i16(0), i16(0), matrix, i32(0), i32(0))
        val mdhd = box("mdhd", i32(0), i32(0), i32(0), i32(1000), i32(totalMs), i16(0x55C4), i16(0))
        val hdlr = box("hdlr", i32(0), i32(0), tag("text"), ByteArray(12), tag("Chapters") + 0)
        val gmhd = box("gmhd",
            box("gmin", i32(0), i16(0x40), i16(0x8000), i16(0x8000), i16(0x8000), i16(0), i16(0)),
            box("text", i16(1), ByteArray(12), i32(1), ByteArray(12), i32(0x4000), i16(0)))
        val dinf = box("dinf", box("dref", i32(0), i32(1), box("url ", i32(1))))
        val entry = box("text", ByteArray(6), i16(1),
            i32(1), i16(0), i32(0), i32(0), i32(0), i32(0), i16(1), i16(0), i32(0),
            box("ftab", i16(1), i16(1), byteArrayOf(0)))
        val stts = ByteArrayOutputStream().apply {
            write(i32(0)); write(i32(chapters.size))
            for ((i, c) in chapters.withIndex()) {
                val end = chapters.getOrNull(i + 1)?.startMs ?: totalMs
                write(i32(1)); write(i32(maxOf(end - c.startMs, 1L)))
            }
        }.toByteArray()
        val stsz = ByteArrayOutputStream().apply { write(i32(0)); write(i32(0)); write(i32(sizes.size)); sizes.forEach { write(i32(it)) } }.toByteArray()
        val stbl = box("stbl", box("stsd", i32(0), i32(1), entry), box("stts", stts),
            box("stsc", i32(0), i32(1), i32(1), i32(sizes.size), i32(1)), box("stsz", stsz),
            if (at <= 0xffffffffL) box("stco", i32(0), i32(1), i32(at)) else box("co64", i32(0), i32(1), i64(at)))
        return box("trak", tkhd, box("mdia", mdhd, hdlr, box("minf", gmhd, dinf, stbl)))
    }

    /** Tags and [chapters] (in order, the first usually at 0) put into [file], which lasts [totalMs]. Throws if it cannot. */
    fun write(file: File, tags: Mp4Tags.Tags, chapters: List<Chapter>, totalMs: Long) {
        require(chapters.isNotEmpty()) { "no chapters" }
        RandomAccessFile(file, "rw").use { f ->
            val boxes = top(f)
            val moov = boxes.firstOrNull { it.type == "moov" } ?: error("no moov")
            require(moov.size < MAX_HEADER && moov.header == 8) { "moov of ${moov.size} bytes" }
            val b = ByteArray(moov.size.toInt())
            f.seek(moov.start); f.readFully(b)
            val kids = inside(b, 8, b.size)
            val mvhd = kids.first { it.first == "mvhd" }.let { b.copyOfRange(it.second, it.second + it.third) }
            val long = mvhd[8].toInt() == 1
            val movieDuration = if (long) u64(mvhd, 8 + 4 + 16 + 4) else u32(mvhd, 8 + 4 + 8 + 4)
            val sound = kids.single { it.first == "trak" }
            val tkhd = inside(b, sound.second + 8, sound.second + sound.third).first { it.first == "tkhd" }
            val soundId = u32(b, tkhd.second + 12 + if (b[tkhd.second + 8].toInt() == 1) 16 else 8)
            val textId = soundId + 1
            i32(textId + 1).copyInto(mvhd, mvhd.size - 4)

            // the old header goes: cut off at the end, or left as free space at the beginning
            if (moov.end == f.length()) f.setLength(moov.start)
            else { f.seek(moov.start + 4); f.write(tag("free")) }

            // the titles themselves
            val samples = chapters.map { c ->
                val t = utf8(c.title, 1000)
                i16(t.size) + t + box("encd", i32(0x100))
            }
            val at = f.length() + 8
            f.seek(f.length())
            f.write(i32(8 + samples.sumOf { it.size })); f.write(tag("mdat")); samples.forEach { f.write(it) }

            val tref = box("tref", box("chap", i32(textId)))
            val text = textTrack(textId, movieDuration, chapters, totalMs, samples.map { it.size }, at)
            val udta = Mp4Tags.udta(tags, chpl(chapters))
            val rest = kids.filter { it.first != "mvhd" && it.first != "trak" && it.first != "udta" }
            f.write(i32(8L + mvhd.size + sound.third + tref.size + text.size + rest.sumOf { it.third } + udta.size))
            f.write(tag("moov"))
            f.write(mvhd)
            f.write(i32(sound.third + tref.size)); f.write(b, sound.second + 4, sound.third - 4); f.write(tref)
            f.write(text)
            for (r in rest) f.write(b, r.second, r.third)
            f.write(udta)
        }
    }
}
