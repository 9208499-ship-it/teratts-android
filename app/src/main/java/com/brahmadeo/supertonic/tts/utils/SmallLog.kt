package com.brahmadeo.supertonic.tts.utils

import java.io.File
import java.io.RandomAccessFile

/**
 * 3.5: a log that keeps its size. rtf.log got a line for every phrase and was never cut: over months of
 * reading it only grew. Past [MAX] the last [KEEP] bytes stay (whole lines); only that tail is read, so
 * a log grown large in the earlier versions is cut without being loaded into memory.
 */
object SmallLog {
    const val MAX = 512 * 1024L
    const val KEEP = 128 * 1024

    @Synchronized
    fun append(file: File, line: String, max: Long = MAX, keep: Int = KEEP) {
        if (file.length() > max) trim(file, keep)
        file.appendText(line)
    }

    private fun trim(file: File, keep: Int) {
        val tail = RandomAccessFile(file, "r").use { f ->
            val n = minOf(keep.toLong(), f.length()).toInt()
            f.seek(f.length() - n)
            ByteArray(n).also { f.readFully(it) }
        }
        // from the start of a line; one endless line — nothing worth keeping
        val nl = tail.indexOf('\n'.code.toByte())
        val part = File(file.path + ".part")
        part.outputStream().use { if (nl >= 0) it.write(tail, nl + 1, tail.size - nl - 1) }
        if (!part.renameTo(file)) part.delete()
    }
}
