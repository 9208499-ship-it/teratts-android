package com.brahmadeo.supertonic.tts.utils

import android.content.Context
import android.content.Intent
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import android.net.Uri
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
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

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
    /** Silence after a chapter's sound, for the encoder (samples). */
    private const val TAIL = 3 * 1024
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
    class Plan(val chapters: List<BookSession.TitledChapter>, val ready: BookPrep.Ready, val speed: Float,
               /** Chapters with no audio in the voice the book is read in now. */ val missing: Int) {
        val seconds get() = ready.seconds / speed
        val bytes get() = bytesOf(ready.seconds)
        private fun bytesOf(sec: Double) = (sec / speed * (BIT_RATE / 8) * 1.03).toLong()
        /** The [n] longest chapters as AAC: what lies ready beside the book while it is put together. */
        fun longest(n: Int) = bytesOf(ready.chapters.filterNotNull()
            // (the phone's own chapters at the pace 1 are copied from where they lie)
            .filter { kotlin.math.abs(speed - 1f) >= 0.01f || it.file.extension != "m4a" }.map { it.starts.last().toDouble() / it.pcmRate }.sortedDescending().take(n).sum())
        // the chapters' files as they are now: one voiced anew meanwhile is not mixed with what is known of the old one
        private val stamps = ready.chapters.map { x -> x?.file?.let { it.length() to it.lastModified() } }
        fun same(k: Int) = ready.chapters[k]?.file?.let { it.length() to it.lastModified() } == stamps[k]
    }

    /** This book's file saved before and the one being written now (told apart from everybody else's files of that name). */
    class Kept(private val c: Context, private val book: String) {
        private val key = "file:" + File(book).name
        fun saved(): Pair<Uri, Long>? = prefs(c).getString(key, null)?.let { v ->
            val size = v.substringBefore(' ').toLongOrNull() ?: return null
            Uri.parse(v.substringAfter(' ')) to size
        }
        fun writing(u: Uri?) { prefs(c).edit().apply { if (u == null) remove(WRITING) else putString(WRITING, u.toString()) }.commit() }
        fun done(u: Uri, size: Long) { prefs(c).edit().putString(key, "$size $u").remove(WRITING).commit() }
    }
    private const val WRITING = "writing"

    /** «[stem].m4b», or «[stem] (2).m4b»… — the first that is not [taken]. */
    internal fun freeName(stem: String, taken: (String) -> Boolean): String =
        (listOf("$stem.m4b") + (2..999).map { "$stem ($it).m4b" }).firstOrNull { !taken(it) } ?: "$stem ${System.currentTimeMillis()}.m4b"

    /** The name while it is being written: nobody else's. */
    internal fun partName(name: String) = name.removeSuffix(".m4b") + "~" + java.lang.Long.toString(System.currentTimeMillis(), 36) + ".m4b"

    /** [from] into [out]: how many bytes, or -1 — stopped. */
    internal fun copy(from: File, out: java.io.OutputStream, go: () -> Boolean): Long {
        var n = 0L
        val b = ByteArray(1 shl 16)
        from.inputStream().use { i ->
            while (true) {
                if (!go()) return -1
                val r = i.read(b)
                if (r < 0) break
                out.write(b, 0, r); n += r
            }
        }
        out.flush()
        return n
    }

    /** [today]: only what is in the voice the book is read in now (else the voice that has the most chapters). */
    suspend fun plan(c: Context, book: String, today: Boolean = false): Plan {
        // (one of signs alone, «* * *», has nothing to voice)
        val chapters = BookSession.chaptersWithTitles(c, book).filter { ch -> ch.text.any { it.isLetterOrDigit() } }
        val raws = chapters.map { it.text }
        val voice = BookPrep.voicePathFor(c, book)
        val mine = BookPrep.ready(c, book, raws, voice, onlyToday = true)
        val ready = if (today) mine else BookPrep.ready(c, book, raws, voice)
        val speed = BookVoice.get(c, File(book).name)?.speed
            ?: c.getSharedPreferences("SupertonicPrefs", Context.MODE_PRIVATE).getFloat("last_speed", 1f)
        return Plan(chapters, ready, speed.coerceIn(0.5f, 2.5f), chapters.size - mine.count)
    }

    /** Where the file goes, to show. */
    fun where(c: Context) = AudioFolder.label(c) ?: "Music/Supertonic Audio"

    /** Not stopped by the user: the saving going on now looks at it. */
    private val go = AtomicBoolean(true)

    // ---- 3.30: books to be voiced first and saved when all their chapters are there ----
    private const val WAIT = "wait"
    /** Changed with the list below: the library looks at it again. */
    val waitTick = androidx.compose.runtime.mutableIntStateOf(0)
    /** book → how many times its voicing has ended with chapters missing. */
    private fun waiting(c: Context) = try { org.json.JSONObject(prefs(c).getString(WAIT, "{}") ?: "{}") } catch (e: Exception) { org.json.JSONObject() }
    fun waits(c: Context, book: String) = waiting(c).has(book)
    @Synchronized private fun setWaiting(c: Context, book: String, tries: Int?) {
        val o = waiting(c)
        if (tries == null) o.remove(book) else o.put(book, tries)
        prefs(c).edit().putString(WAIT, o.toString()).commit()
        waitTick.intValue++
    }
    /** To be saved when voiced; the voicing itself is begun by the caller. */
    fun await(c: Context, book: String) { setResult(c, book, null, keep = false); setWaiting(c, book, 0) }
    /** Not to be saved after all ([book]: null — none of them). */
    fun forget(c: Context, book: String? = null) =
        (if (book != null) listOf(book) else waiting(c).keys().asSequence().toList()).forEach { if (waits(c, it)) setWaiting(c, it, null) }

    /**
     * The voicing of [book] has ended: waited for, it is saved here, in the service that voiced it (that one is in the
     * foreground already; another could not be started from the background). [active]: that service's work is not cut
     * short. True: chapters are still missing (the voicing was begun before the whole book was asked for) — once more.
     */
    suspend fun saveVoiced(c: Context, book: String, active: () -> Boolean, show: (String, Int) -> Unit): Boolean {
        if (!waits(c, book)) return false
        val p = plan(c, book, today = true)
        if (p.missing > 0 || p.chapters.isEmpty()) {
            if (waiting(c).optInt(book) == 0) { setWaiting(c, book, 1); return true }
            notVoiced(c, book, c.getString(R.string.book_file_some_left, p.ready.count, p.chapters.size))
            return false
        }
        while (nowBook.value != null) { if (!active() || !waits(c, book)) return false; kotlinx.coroutines.delay(1000) }
        if (!active() || !waits(c, book)) return false
        begin(c, book)
        val (text, failed) = work(c, book, today = true, active, show)
        // (cut short by the reading or by the system: stays waited for, and is saved when the voicing is looked at again)
        if (active() || text != null) setWaiting(c, book, null)
        done(c, book, text, failed)
        return false
    }

    /** The voicing failed: the book is not waited for any more, and the library says why. */
    fun notVoiced(c: Context, book: String, why: String) {
        if (!waits(c, book)) return
        setWaiting(c, book, null)
        setResult(c, book, why, keep = true)
        ExportJob.notifyText(c, why)
    }

    /** The saving itself, in the caller's thread: what to say of it (null — stopped), and whether it failed. */
    suspend fun work(c: Context, book: String, today: Boolean, active: () -> Boolean, show: (String, Int) -> Unit): Pair<String?, Boolean> {
        val lock = (c.getSystemService(Context.POWER_SERVICE) as android.os.PowerManager)
            .newWakeLock(android.os.PowerManager.PARTIAL_WAKE_LOCK, "TeraTTS:bookfile").apply { setReferenceCounted(false) }
        var failed = false
        val text: String? = try {
            lock.acquire(6 * 60 * 60_000L)
            val t0 = System.currentTimeMillis()
            var shownAt = 0L
            val plan = plan(c, book, today)
            // (the voice changed or a chapter deleted a moment ago: a part of the book does not take the whole one's place)
            if (today && plan.missing > 0) throw Trouble(c.getString(R.string.book_file_some_left, plan.ready.count, plan.chapters.size))
            val where = make(c, book, plan, BookInfo.load(c, book), { go.get() && active() }) { n, of, share ->
                val percent = (share * 100).toInt().coerceIn(0, 100)
                val line = c.getString(R.string.book_file_progress, n, of, percent)
                now.value = line
                val t = System.currentTimeMillis()
                if (t - shownAt > 1500) { shownAt = t; show(line, percent) }
            }
            if (where != null) {
                Log.i(TAG, "saved: $where, ${(System.currentTimeMillis() - t0) / 1000} s")
                ExportJob.notifyDone(c, where)
                c.getString(R.string.export_job_done, where)
            } else null
        } catch (e: kotlinx.coroutines.CancellationException) { null
        } catch (e: Trouble) { failed = true; e.message
        } catch (e: Throwable) {
            Log.e(TAG, "failed", e)
            failed = true; c.getString(R.string.book_file_failed, e.message ?: e.javaClass.simpleName)
        } finally {
            try { if (lock.isHeld) lock.release() } catch (_: Exception) { }
        }
        if (failed) text?.let { ExportJob.notifyText(c, it) }
        return text to failed
    }

    private fun begin(c: Context, book: String) {
        go.set(true)
        nowBook.value = book
        now.value = c.getString(R.string.prep_starting)
        // (stays so if the app is killed midway)
        setResult(c, book, c.getString(R.string.book_file_cut), keep = true)
    }

    fun start(c: Context, book: String) {
        if (nowBook.value != null) return
        begin(c, book)
        try {
            androidx.core.content.ContextCompat.startForegroundService(c,
                Intent(c, BookFileService::class.java).putExtra("book", book))
        } catch (e: Exception) {
            Log.w(TAG, "start: ${e.message}")
            done(c, book, c.getString(R.string.book_file_failed, e.message ?: e.javaClass.simpleName), failed = true)
        }
    }

    /** What a saving cut short (the app killed) left in the cache: hundreds of megabytes for a long book. */
    fun tidy(c: Context, mine: Boolean = false) = synchronized(WRITING) {
        if (!mine && nowBook.value != null) return@synchronized
        File(c.cacheDir, "bookfile").listFiles()?.forEach { it.deleteRecursively() }
        // (and the copy in the user's folder it was writing then)
        prefs(c).getString(WRITING, null)?.let { v ->
            val u = Uri.parse(v)
            if (u.scheme == "file" || u.authority == "media") AudioPublisher.drop(c, u) else AudioFolder.drop(c, u)
            Kept(c, "").writing(null)
        }
    }

    fun stop() = go.set(false)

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
        tidy(c, mine = true)
        // (a folder of its own: a thread that did not stop in time writes into nobody's new files)
        val dir = File(File(c.cacheDir, "bookfile"), java.lang.Long.toString(System.nanoTime(), 36)).apply { mkdirs() }
        val workers = (Runtime.getRuntime().availableProcessors() / 2).coerceIn(1, 4)
        val ahead = workers * 2
        // in the cache first, with a few chapters beside it, then a copy in its place (the card: only the first is in the phone's memory)
        val copies = if (AudioFolder.tree(c) == null || AudioFolder.label(c)?.contains(':') != true) 2 else 1
        // (the chapters are gone by the time of the copy: the greater of the two moments)
        val need = maxOf(plan.bytes * copies, plan.bytes + plan.longest(ahead + 1)) + SPARE_SPACE
        if (StatFs(dir.path).availableBytes < need) throw Trouble(c.getString(R.string.book_file_no_space, need / 1_000_000))
        val made = File(dir, "book.m4b")
        val alive = AtomicBoolean(true)
        val failed = AtomicReference<Throwable?>(null)
        val pool = Executors.newFixedThreadPool(workers)
        var joiner: Joiner? = null
        try {
            val rate = plan.ready.chapters[list.first()]!!.pcmRate
            val total = plan.ready.seconds.coerceAtLeast(1.0)
            val doneMs = AtomicLong()
            val t0 = System.nanoTime()
            val running = { alive.get() && go() }
            val silence = File(dir, "silence.m4a")
            val gap = AacWriter(silence, rate, BIT_RATE).let { w ->
                var ok = false
                try { w.write(ByteArray(rate * GAP_MS / 1000 * 2)); ok = true } finally { if (!ok) w.abort() }
                if (!w.finish()) throw Trouble(c.getString(R.string.book_file_not_written))
                w.written
            }
            // (how this phone's encoder describes its sound: chapters of the same kind are not made over)
            val kind = aacKind(silence)
            val pieces = ArrayList<Future<Piece?>>()
            fun submit(upTo: Int) {
                while (pieces.size < minOf(upTo, list.size)) {
                    val k = list[pieces.size]
                    pieces.add(pool.submit(Callable<Piece?> {
                        try { piece(c, plan, k, rate, kind, File(dir, "$k.m4a"), running) { doneMs.addAndGet((it * 1000).toLong()) } }
                        catch (e: Throwable) { failed.compareAndSet(null, e); alive.set(false); throw e }
                    }))
                }
            }
            val join = Joiner(made, rate).also { joiner = it }
            val marks = ArrayList<M4bChapters.Chapter>()
            for ((n, k) in list.withIndex()) {
                submit(n + ahead)
                var p: Piece?
                while (true) {
                    failed.get()?.let { throw it }
                    if (!go()) return null
                    progress(n, list.size, (doneMs.get() / 1000.0 / total).toFloat())
                    p = try { pieces[n].get(500, TimeUnit.MILLISECONDS) } catch (_: TimeoutException) { continue }
                        catch (e: ExecutionException) { throw failed.get() ?: e.cause ?: e }
                    break
                }
                if (p == null) { failed.get()?.let { throw it }; return null }
                marks.add(M4bChapters.Chapter(titleOf(c, plan, k), join.ms))
                // every packet of it, or no book at all: a chapter cut short would not be noticed until it is listened to
                val got = join.add(p.file, go) ?: return null
                if (got * 1024 < p.samples - p.slack) {
                    Log.w(TAG, "chapter ${k + 1}: ${got * 1024} samples of ${p.samples}")
                    throw Trouble(c.getString(if (plan.same(k)) R.string.book_file_bad_chapter else R.string.book_file_changed, titleOf(c, plan, k)))
                }
                if (!plan.same(k)) throw Trouble(c.getString(R.string.book_file_changed, titleOf(c, plan, k)))
                if (p.file.parentFile == dir) p.file.delete()
                val rest = join.add(silence, go) ?: return null
                if (rest * 1024 < gap - TAIL) throw Trouble(c.getString(R.string.book_file_not_written))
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
            val keep = Kept(c, book)
            val shown = if (AudioFolder.tree(c) != null) AudioFolder.publishBook(c, made, name, keep, go)
                else AudioPublisher.publishBook(c, made, name, keep, go)
            return shown ?: if (!go()) null else throw Trouble(c.getString(R.string.book_file_not_put, where(c)))
        } finally {
            alive.set(false)
            joiner?.abort()
            pool.shutdown()
            try { pool.awaitTermination(60, TimeUnit.SECONDS) } catch (_: InterruptedException) { }
            dir.deleteRecursively()
        }
    }

    /** A chapter ready to be joined: its file, how much sound is in it, how much of it may be missing. */
    private class Piece(val file: File, val samples: Long, val slack: Long)

    /**
     * Chapter [k] as AAC at [rate]: its own file, if it is that already and nothing is to be changed in it, else made
     * into [target]; null — stopped. [did]: seconds of the chapter done since the last call.
     */
    private fun piece(c: Context, plan: Plan, k: Int, rate: Int, kind: List<Byte>?, target: File, go: () -> Boolean,
                      did: (Double) -> Unit): Piece? {
        if (!go()) return null
        val index = plan.ready.chapters[k]!!
        if (!plan.same(k)) throw Trouble(c.getString(R.string.book_file_changed, titleOf(c, plan, k)))
        val paced = kotlin.math.abs(plan.speed - 1f) >= 0.01f
        val color = SoundColor.stream(c, rate)
        val seconds = index.starts.last().toDouble() / index.pcmRate
        if (!paced && color == null && index.pcmRate == rate && index.rate == rate &&
            kind != null && index.file.extension == "m4a" && aacKind(index.file) == kind && BookPrep.readable(index)) {
            did(seconds); return Piece(index.file, index.starts.last(), 4096)
        }
        val t0 = System.nanoTime()
        val writer = AacWriter(target, rate, BIT_RATE)
        var whole = false
        var sound = 0L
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
                        pcm = phrase(reader, index, i) ?: throw Trouble(c.getString(
                            if (plan.same(k)) R.string.book_file_bad_chapter else R.string.book_file_changed, titleOf(c, plan, k)))
                    }
                    if (to != null) pcm = to.push(pcm, end = i == phrases - 1)
                    if (pcm.isNotEmpty() && paced) pcm = SupertonicTTS.stretch(pcm, plan.speed)
                    if (pcm.isNotEmpty()) writer.write(color?.process(pcm) ?: pcm)
                    did((index.starts[i + 1] - index.starts[i]).toDouble() / index.pcmRate)
                }
            } finally { reader.close() }
            sound = writer.written
            // (an encoder gives the sound out late and may drop the last packet if it is not full:
            // what it drops is this silence, not the end of the last word)
            writer.write(ByteArray((TAIL + (1024 - (sound % 1024).toInt()) % 1024) * 2))
            whole = true
        } finally {
            if (!whole) writer.abort()
        }
        if (!writer.finish()) throw Trouble(c.getString(R.string.book_file_not_written))
        Log.i(TAG, "chapter ${k + 1}: ${seconds.toInt()} s of sound in ${(System.nanoTime() - t0) / 1_000_000} ms")
        return Piece(target, sound, 0)
    }

    /** What [f] says of its AAC (the rate, the channels, the codec's own description), or null: files of one kind may be joined. */
    private fun aacKind(f: File): List<Byte>? {
        val e = MediaExtractor()
        return try {
            e.setDataSource(f.path)
            val m = e.getTrackFormat(0)
            val csd = m.getByteBuffer("csd-0")?.duplicate() ?: return null
            if (m.getString(MediaFormat.KEY_MIME) != MediaFormat.MIMETYPE_AUDIO_AAC) return null
            csd.rewind()
            ByteArray(csd.remaining()).also { csd.get(it) }.toList() + m.getInteger(MediaFormat.KEY_CHANNEL_COUNT).toByte() +
                (m.getInteger(MediaFormat.KEY_SAMPLE_RATE) / 50).let { listOf((it shr 8).toByte(), it.toByte()) }
        } catch (_: Exception) { null } finally { e.release() }
    }

    /** AAC pieces one after another into one file, packet by packet (1024 samples each), nothing decoded. */
    private class Joiner(file: File, private val rate: Int) {
        private val muxer = MediaMuxer(file.path, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        private var track = -1
        private var packets = 0L
        private val buf = ByteBuffer.allocateDirect(1 shl 16)
        private val info = MediaCodec.BufferInfo()
        val ms get() = packets * 1024 * 1000 / rate

        /** How many packets [f] gave, or null — stopped. */
        fun add(f: File, go: () -> Boolean): Long? {
            val from = packets
            val e = MediaExtractor()
            try {
                e.setDataSource(f.path)
                if (track < 0) { track = muxer.addTrack(e.getTrackFormat(0)); muxer.start() }
                e.selectTrack(0)
                while (true) {
                    if (!go()) return null
                    buf.clear()
                    val n = e.readSampleData(buf, 0)
                    if (n < 0) break
                    info.set(0, n, packets * 1024 * 1_000_000 / rate, MediaCodec.BUFFER_FLAG_KEY_FRAME)
                    muxer.writeSampleData(track, buf, info)
                    packets++
                    e.advance()
                }
            } finally { e.release() }
            return packets - from
        }

        fun finish(): Boolean = try { muxer.stop(); packets > 0 }
            catch (e: Exception) { Log.w(TAG, "not finished: ${e.message}"); false } finally { muxer.release() }
        fun abort() { try { muxer.release() } catch (_: Exception) { } }
    }

    /**
     * Phrase [i] whole, or null (the end of the file cut short, the phone too busy). Only the codec's own delay may be
     * missing (a few ms; at the chapter's very end up to a quarter of a second, and a twentieth of the phrase):
     * silence takes its place, so that what follows stays where it was.
     */
    private fun phrase(r: BookPrep.Reader, index: BookPrep.Index, i: Int): ByteArray? {
        val want = index.starts[i + 1] - index.starts[i]
        if (want <= 0) return ByteArray(0)
        val parts = r.phrase(i) ?: return null
        val got = parts.sumOf { it.second.size.toLong() } / 2
        val may = if (i == index.starts.size - 2) minOf(maxOf(want / 20, 1024L), index.rate / 4L) else 1024L
        if (got < want) Log.i(TAG, "${index.file.name}, phrase ${i + 1} of ${index.starts.size - 1}: $got of $want samples")
        if (got < want - may) return null
        val out = java.io.ByteArrayOutputStream((want * 2).toInt())
        parts.forEach { out.write(it.second) }
        if (got < want) out.write(ByteArray(((want - got) * 2).toInt()))
        return out.toByteArray()
    }

    private fun titleOf(c: Context, plan: Plan, k: Int) =
        plan.chapters[k].title?.replace(Regex("\\s+"), " ")?.trim()?.takeIf { it.isNotEmpty() } ?: c.getString(R.string.outline_chapter_n, k + 1)

    /** The book's name fit for a file. */
    fun nameOf(c: Context, book: String): String = BookSession.folderName(c, book)
        ?: c.getString(R.string.export_book_default_name)
}
