package com.brahmadeo.supertonic.tts.utils

import android.content.Context
import android.content.Intent
import android.os.StatFs
import android.util.Log
import androidx.compose.runtime.mutableStateOf
import com.brahmadeo.supertonic.tts.R
import com.brahmadeo.supertonic.tts.SupertonicTTS
import com.brahmadeo.supertonic.tts.service.BookFileService
import java.io.File

/**
 * 3.28: a book whose audio was made ahead (on the phone or on the server) put together into one audiobook
 * file, .m4b: chapters with their titles, the cover, the author. Nothing is voiced: the chapters' files are
 * read one after another and written as one AAC track, so it takes minutes, and the reading may go on meanwhile.
 * Made in the app's cache, handed over complete: into the user's folder (AudioFolder) or Music/Supertonic Audio.
 */
object BookFile {
    private const val TAG = "TeraBookFile"
    private const val PREFS = "TeraBookFile"
    private const val BIT_RATE = 64_000
    private const val GAP_MS = 800
    /** Left free on the phone beside the file. */
    private const val SPARE_SPACE = 50_000_000L

    /** The book (its path) the library asks about now; null — nothing is asked. */
    val asking = mutableStateOf<String?>(null)
    /** The book being put together, and how it goes («12 из 30»). */
    val nowBook = mutableStateOf<String?>(null)
    val now = mutableStateOf<String?>(null)
    /** How it ended, by book: a file saved is told until the app is closed, a failure — until the next try. */
    val ended = mutableStateOf<Map<String, String>>(emptyMap())

    private fun prefs(c: Context) = c.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    fun result(c: Context, book: String): String? = ended.value[book] ?: prefs(c).getString(File(book).name, null)
    private fun setResult(c: Context, book: String, text: String?, keep: Boolean) {
        prefs(c).edit().apply { if (keep && text != null) putString(File(book).name, text) else remove(File(book).name) }.commit()
        ended.value = if (text == null) ended.value - book else ended.value + (book to text)
    }

    /** What there is to save: the book's chapters, their audio, the pace they will be saved at. */
    class Plan(val chapters: List<BookSession.TitledChapter>, val ready: BookPrep.Ready, val speed: Float) {
        val seconds get() = ready.seconds / speed
        val bytes get() = (seconds * (BIT_RATE / 8) * 1.03).toLong()
    }

    suspend fun plan(c: Context, book: String): Plan {
        val chapters = BookSession.chaptersWithTitles(c, book)
        val ready = BookPrep.ready(c, book, chapters.map { it.text }, BookPrep.voicePathFor(c, book))
        val speed = BookVoice.get(c, File(book).name)?.speed
            ?: c.getSharedPreferences("SupertonicPrefs", Context.MODE_PRIVATE).getFloat("last_speed", 1f)
        return Plan(chapters, ready, speed.coerceIn(0.5f, 2.5f))
    }

    /** Where the file goes, to show. */
    fun where(c: Context) = AudioFolder.label(c) ?: "Music/Supertonic Audio"

    fun start(c: Context, book: String) {
        if (nowBook.value != null) return
        nowBook.value = book
        now.value = c.getString(R.string.prep_starting)
        // (stays so if the app is killed midway)
        setResult(c, book, c.getString(R.string.book_file_cut), keep = true)
        try {
            androidx.core.content.ContextCompat.startForegroundService(c,
                Intent(c, BookFileService::class.java).putExtra("book", book))
        } catch (e: Exception) {
            Log.w(TAG, "start: ${e.message}")
            done(c, book, c.getString(R.string.book_file_failed, e.message ?: e.javaClass.simpleName), failed = true)
        }
    }

    /** What a saving cut short (the app killed) left in the cache: hundreds of megabytes for a long book. */
    fun tidy(c: Context) {
        if (nowBook.value == null) File(c.cacheDir, "bookfile").listFiles()?.forEach { it.delete() }
    }

    fun stop(c: Context) {
        try { c.startService(Intent(c, BookFileService::class.java).setAction(BookFileService.ACTION_STOP)) }
        catch (e: Exception) { Log.w(TAG, "stop: ${e.message}") }
    }

    /** The end of it: [text] — what to say of it (null — stopped by the user). */
    fun done(c: Context, book: String, text: String?, failed: Boolean) {
        setResult(c, book, text, keep = failed)
        nowBook.value = null
        now.value = null
    }

    /** A reason to tell the user as it is. */
    class Trouble(message: String) : Exception(message)

    /**
     * Puts [book] together; returns where it was saved. [progress]: the chapter now, of how many, the share done.
     * [go]: false — stopped by the user (then null).
     */
    suspend fun make(c: Context, book: String, go: () -> Boolean, progress: (Int, Int, Float) -> Unit): String? {
        val plan = plan(c, book)
        val list = plan.chapters.indices.filter { plan.ready.chapters[it] != null }
        if (list.isEmpty()) throw Trouble(c.getString(R.string.book_file_nothing))
        val dir = File(c.cacheDir, "bookfile").apply { mkdirs(); listFiles()?.forEach { it.delete() } }
        // in the cache first, then a copy in its place (the card: only the first is in the phone's memory)
        val copies = if (AudioFolder.tree(c) == null || AudioFolder.label(c)?.contains(':') != true) 2 else 1
        val need = plan.bytes * copies + SPARE_SPACE
        if (StatFs(dir.path).availableBytes < need) throw Trouble(c.getString(R.string.book_file_no_space, need / 1_000_000))
        val made = File(dir, "book.m4b")
        try {
            val rate = plan.ready.chapters[list.first()]!!.pcmRate
            val color = SoundColor.stream(c, rate)
            val writer = AacWriter(made, rate, BIT_RATE)
            var samples = 0L
            val marks = ArrayList<M4bChapters.Chapter>()
            var whole = false
            // where the time goes (for the log): reading, pace, colour, writing
            val clock = LongArray(4)
            try {
                fun put(pcm: ByteArray) { clock[3] += nanos { writer.write(pcm) }; samples += pcm.size / 2 }
                val total = plan.ready.seconds
                var before = 0.0
                for ((n, k) in list.withIndex()) {
                    val index = plan.ready.chapters[k]!!
                    marks.add(M4bChapters.Chapter(titleOf(c, plan, k), samples * 1000 / rate))
                    val to = if (index.pcmRate != rate) PcmResampler(index.pcmRate, rate) else null
                    val phrases = index.starts.size - 1
                    var reader = BookPrep.Reader(index)
                    try {
                        for (i in 0 until phrases) {
                            if (!go()) return null
                            var pcm: ByteArray? = null
                            clock[0] += nanos { pcm = phrase(reader, index, i) }
                            if (pcm == null) {
                                // once more from a file opened anew: a busy phone may have given up too soon
                                reader.close()
                                reader = BookPrep.Reader(index)
                                pcm = phrase(reader, index, i) ?: throw Trouble(c.getString(R.string.book_file_bad_chapter, titleOf(c, plan, k)))
                            }
                            var out: ByteArray = pcm!!
                            clock[1] += nanos {
                                if (to != null) out = to.push(out, end = i == phrases - 1)
                                if (out.isNotEmpty() && kotlin.math.abs(plan.speed - 1f) >= 0.01f) out = SupertonicTTS.stretch(out, plan.speed)
                            }
                            if (out.isNotEmpty()) {
                                clock[2] += nanos { color?.let { out = it.process(out) } }
                                put(out)
                            }
                            if (i % 20 == 0) progress(n + 1, list.size,
                                ((before + index.starts[i].toDouble() / index.pcmRate) / total.coerceAtLeast(1.0)).toFloat())
                        }
                    } finally { reader.close() }
                    Log.i(TAG, "chapter ${n + 1}: ${samples / rate} s of sound; reading ${clock[0] / 1_000_000} ms, " +
                        "pace ${clock[1] / 1_000_000}, colour ${clock[2] / 1_000_000}, writing ${clock[3] / 1_000_000}")
                    before += index.starts.last().toDouble() / index.pcmRate
                    put(ByteArray(rate * GAP_MS / 1000 * 2))
                }
                whole = true
            } finally {
                if (!whole) writer.abort()
            }
            if (!writer.finish()) throw Trouble(c.getString(R.string.book_file_not_written))
            if (!go()) return null
            val info = BookInfo.load(c, book)
            val name = nameOf(c, book)
            M4bChapters.write(made, Mp4Tags.Tags(title = info.title?.takeIf { it.isNotBlank() } ?: name,
                album = info.title?.takeIf { it.isNotBlank() } ?: name, artist = info.author,
                coverJpeg = info.coverJpeg, audiobook = true), marks, samples * 1000 / rate)
            progress(list.size, list.size, 1f)
            val shown = if (AudioFolder.tree(c) != null) AudioFolder.publish(c, made, null, "$name.m4b", hidden = false)
                else AudioPublisher.publishBook(c, made, "$name.m4b")
            return shown ?: throw Trouble(c.getString(R.string.book_file_not_put, where(c)))
        } finally {
            made.delete()
        }
    }

    private inline fun nanos(what: () -> Unit): Long { val t = System.nanoTime(); what(); return System.nanoTime() - t }

    /** Phrase [i] whole, or null (the end of the file cut short, the phone too busy). */
    private fun phrase(r: BookPrep.Reader, index: BookPrep.Index, i: Int): ByteArray? {
        val want = index.starts[i + 1] - index.starts[i]
        if (want <= 0) return ByteArray(0)
        val parts = r.phrase(i) ?: return null
        if (parts.sumOf { it.second.size.toLong() } / 2 < want - maxOf(want / 20, 1024L)) return null
        val out = java.io.ByteArrayOutputStream()
        parts.forEach { out.write(it.second) }
        return out.toByteArray()
    }

    private fun titleOf(c: Context, plan: Plan, k: Int) =
        plan.chapters[k].title?.replace(Regex("\\s+"), " ")?.trim()?.takeIf { it.isNotEmpty() } ?: c.getString(R.string.outline_chapter_n, k + 1)

    /** The book's name fit for a file. */
    fun nameOf(c: Context, book: String): String = BookSession.folderName(c, book)
        ?: c.getString(R.string.export_book_default_name)
}
