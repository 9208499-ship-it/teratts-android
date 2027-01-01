package com.brahmadeo.supertonic.tts.utils

import android.content.Context
import android.content.Intent
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import android.os.StatFs
import android.util.Log
import androidx.compose.runtime.mutableStateOf
import com.brahmadeo.supertonic.tts.R
import com.brahmadeo.supertonic.tts.SupertonicTTS
import com.brahmadeo.supertonic.tts.service.BookFileService
import java.io.File
import java.nio.ByteBuffer
import java.util.concurrent.Callable
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * 3.28: a book whose audio was made ahead (on the phone or on the server) put together into one audiobook
 * file, .m4b: chapters with their titles, the cover, the author. Nothing is voiced: the chapters' files are
 * written as one AAC track, and the reading may go on meanwhile.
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
     * Puts [book] together; returns where it was saved. [progress]: chapters done, of how many, the share of the book done.
     * [go]: false — stopped by the user (then null).
     * The chapters are made into AAC pieces a few at a time (one decoder and one encoder after another use a fraction
     * of the phone: a long book took an hour that way), then their packets are copied one after another into one file.
     */
    fun make(c: Context, book: String, plan: Plan, info: BookInfo.Info, go: () -> Boolean, progress: (Int, Int, Float) -> Unit): String? {
        val list = plan.chapters.indices.filter { plan.ready.chapters[it] != null }
        if (list.isEmpty()) throw Trouble(c.getString(R.string.book_file_nothing))
        val dir = File(c.cacheDir, "bookfile").apply { mkdirs(); listFiles()?.forEach { it.delete() } }
        // in the cache first, then a copy in its place (the card: only the first is in the phone's memory)
        val copies = if (AudioFolder.tree(c) == null || AudioFolder.label(c)?.contains(':') != true) 2 else 1
        val need = plan.bytes * copies + SPARE_SPACE
        if (StatFs(dir.path).availableBytes < need) throw Trouble(c.getString(R.string.book_file_no_space, need / 1_000_000))
        val made = File(dir, "book.m4b")
        val alive = AtomicBoolean(true)
        val workers = (Runtime.getRuntime().availableProcessors() / 2).coerceIn(1, 4)
        val pool = Executors.newFixedThreadPool(workers)
        var joiner: Joiner? = null
        try {
            val rate = plan.ready.chapters[list.first()]!!.pcmRate
            val total = plan.ready.seconds.coerceAtLeast(1.0)
            val doneMs = AtomicLong()
            val t0 = System.nanoTime()
            val pieces = list.map { k ->
                pool.submit(Callable<File?> {
                    piece(c, plan, k, rate, File(dir, "$k.m4a"), { alive.get() && go() }) { doneMs.addAndGet((it * 1000).toLong()) }
                })
            }
            val silence = File(dir, "silence.m4a")
            AacWriter(silence, rate, BIT_RATE).let { it.write(ByteArray(rate * GAP_MS / 1000 * 2)); it.finish() }
            val join = Joiner(made, rate).also { joiner = it }
            val marks = ArrayList<M4bChapters.Chapter>()
            for ((n, k) in list.withIndex()) {
                var f: File?
                while (true) {
                    if (!go()) return null
                    progress(n, list.size, (doneMs.get() / 1000.0 / total).toFloat())
                    f = try { pieces[n].get(500, TimeUnit.MILLISECONDS) } catch (_: TimeoutException) { continue }
                        catch (e: ExecutionException) { throw e.cause ?: e }
                    break
                }
                if (f == null) return null
                marks.add(M4bChapters.Chapter(titleOf(c, plan, k), join.ms))
                join.add(f)
                if (f.parentFile == dir) f.delete()
                join.add(silence)
            }
            val lengthMs = join.ms
            joiner = null
            if (!join.finish()) throw Trouble(c.getString(R.string.book_file_not_written))
            Log.i(TAG, "${list.size} chapters, ${lengthMs / 1000} s of sound in ${(System.nanoTime() - t0) / 1_000_000_000} s, $workers at a time")
            if (!go()) return null
            val name = nameOf(c, book)
            M4bChapters.write(made, Mp4Tags.Tags(title = info.title?.takeIf { it.isNotBlank() } ?: name,
                album = info.title?.takeIf { it.isNotBlank() } ?: name, artist = info.author,
                coverJpeg = info.coverJpeg, audiobook = true), marks, lengthMs)
            progress(list.size, list.size, 1f)
            val shown = if (AudioFolder.tree(c) != null) AudioFolder.publish(c, made, null, "$name.m4b", hidden = false)
                else AudioPublisher.publishBook(c, made, "$name.m4b")
            return shown ?: throw Trouble(c.getString(R.string.book_file_not_put, where(c)))
        } finally {
            alive.set(false)
            joiner?.abort()
            pool.shutdown()
            try { pool.awaitTermination(60, TimeUnit.SECONDS) } catch (_: InterruptedException) { }
            dir.listFiles()?.forEach { it.delete() }
        }
    }

    /**
     * Chapter [k] as AAC at [rate]: its own file, if it is that already and nothing is to be changed in it, else made
     * into [target]; null — stopped. [did]: seconds of the chapter done since the last call.
     */
    private fun piece(c: Context, plan: Plan, k: Int, rate: Int, target: File, go: () -> Boolean, did: (Double) -> Unit): File? {
        if (!go()) return null
        val index = plan.ready.chapters[k]!!
        val paced = kotlin.math.abs(plan.speed - 1f) >= 0.01f
        val color = SoundColor.stream(c, rate)
        val seconds = index.starts.last().toDouble() / index.pcmRate
        if (!paced && color == null && index.pcmRate == rate && index.rate == rate && plainAac(index.file, rate) && BookPrep.readable(index)) {
            did(seconds); return index.file
        }
        val t0 = System.nanoTime()
        val writer = AacWriter(target, rate, BIT_RATE)
        var whole = false
        try {
            val to = if (index.pcmRate != rate) PcmResampler(index.pcmRate, rate) else null
            val phrases = index.starts.size - 1
            var reader = BookPrep.Reader(index)
            try {
                for (i in 0 until phrases) {
                    if (!go()) return null
                    var pcm = phrase(reader, index, i)
                    if (pcm == null) {
                        // once more from a file opened anew: a busy phone may have given up too soon
                        reader.close()
                        reader = BookPrep.Reader(index)
                        pcm = phrase(reader, index, i) ?: throw Trouble(c.getString(R.string.book_file_bad_chapter, titleOf(c, plan, k)))
                    }
                    if (to != null) pcm = to.push(pcm, end = i == phrases - 1)
                    if (pcm.isNotEmpty() && paced) pcm = SupertonicTTS.stretch(pcm, plan.speed)
                    if (pcm.isNotEmpty()) writer.write(color?.process(pcm) ?: pcm)
                    did((index.starts[i + 1] - index.starts[i]).toDouble() / index.pcmRate)
                }
            } finally { reader.close() }
            whole = true
        } finally {
            if (!whole) writer.abort()
        }
        if (!writer.finish()) throw Trouble(c.getString(R.string.book_file_not_written))
        Log.i(TAG, "chapter ${k + 1}: ${seconds.toInt()} s of sound in ${(System.nanoTime() - t0) / 1_000_000} ms")
        return target
    }

    /** Is [f] AAC-LC, mono, at [rate] — as [AacWriter] makes it: its packets may be copied beside the others. */
    private fun plainAac(f: File, rate: Int): Boolean {
        if (f.extension != "m4a") return false
        val e = MediaExtractor()
        return try {
            e.setDataSource(f.path)
            val m = e.getTrackFormat(0)
            val csd = m.getByteBuffer("csd-0") ?: return false
            val at = RATES.indexOf(rate)
            // (the codec's own description: object type 2, the rate's number, one channel)
            val want = (2 shl 11) or (at shl 7) or (1 shl 3)
            at >= 0 && m.getString(MediaFormat.KEY_MIME) == MediaFormat.MIMETYPE_AUDIO_AAC && csd.remaining() >= 2 &&
                (((csd.get(csd.position()).toInt() and 0xff) shl 8) or (csd.get(csd.position() + 1).toInt() and 0xff)) == want
        } catch (_: Exception) { false } finally { e.release() }
    }
    private val RATES = listOf(96000, 88200, 64000, 48000, 44100, 32000, 24000, 22050, 16000, 12000, 11025, 8000)

    /** AAC pieces one after another into one file, packet by packet (1024 samples each), nothing decoded. */
    private class Joiner(file: File, private val rate: Int) {
        private val muxer = MediaMuxer(file.path, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        private var track = -1
        private var packets = 0L
        private val buf = ByteBuffer.allocateDirect(1 shl 16)
        private val info = MediaCodec.BufferInfo()
        val ms get() = packets * 1024 * 1000 / rate

        fun add(f: File) {
            val e = MediaExtractor()
            try {
                e.setDataSource(f.path)
                if (track < 0) { track = muxer.addTrack(e.getTrackFormat(0)); muxer.start() }
                e.selectTrack(0)
                while (true) {
                    buf.clear()
                    val n = e.readSampleData(buf, 0)
                    if (n < 0) break
                    info.set(0, n, packets * 1024 * 1_000_000 / rate, MediaCodec.BUFFER_FLAG_KEY_FRAME)
                    muxer.writeSampleData(track, buf, info)
                    packets++
                    e.advance()
                }
            } finally { e.release() }
        }

        fun finish(): Boolean = try { muxer.stop(); packets > 0 }
            catch (e: Exception) { Log.w(TAG, "not finished: ${e.message}"); false } finally { muxer.release() }
        fun abort() { try { muxer.release() } catch (_: Exception) { } }
    }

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
