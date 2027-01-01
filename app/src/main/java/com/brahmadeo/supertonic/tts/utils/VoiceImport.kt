package com.brahmadeo.supertonic.tts.utils

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * Your own voice (timbre) added to the voice list:
 *  - a Supertonic-style .json ({"style_ttl": {...}, "style_dp": {...}}) — the voices made or
 *    mixed for Supertonic fit as they are, TeraTTS reads the same layout;
 *  - or the two TeraTTS files of a voice, style_ttl.npy and style_dp.npy, chosen together.
 * The sizes are checked (style_ttl 1×50×256, style_dp 1×8×16): a file that does not fit
 * would only make the engine fail later. Saved as "my_<name>.json" next to the other voices.
 *  - or a recording (wav / m4a / mp3 / ogg …) — a voice for Pocket TTS: it speaks in the voice of
 *    a few seconds of clean speech. Cleaned (VoicePrep: rumble, long pauses, level) and its
 *    cleanest 6–10 s taken, saved as "my_<name>.wav"; what cannot be mended is told ([notes]).
 */
object VoiceImport {
    private val TTL = intArrayOf(1, 50, 256)
    private val DP = intArrayOf(1, 8, 16)

    class Failure(message: String) : Exception(message)

    private fun nameOf(context: Context, uri: Uri): String {
        try {
            context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                if (c.moveToFirst()) c.getString(0)?.let { return it }
            }
        } catch (_: Exception) { }
        return uri.lastPathSegment?.substringAfterLast('/') ?: "voice"
    }

    private fun dir(context: Context) = File(context.filesDir, "${AssetManager.MODEL_VERSION}/voice_styles")

    /** A free file name "my_<name>.json" (letters, digits, "_"). */
    private fun target(context: Context, base: String, ext: String = ".json"): File {
        val clean = base.substringBeforeLast('.').replace(Regex("""[^\p{L}\p{N}]+"""), "_").trim('_').take(40)
            .ifEmpty { "voice" }
        val stem = "my_" + clean.removePrefix("my_")
        var f = File(dir(context), "$stem$ext")
        var k = 2
        while (f.exists()) { f = File(dir(context), "${stem}_$k$ext"); k++ }
        return f
    }

    private val AUDIO = listOf(".wav", ".m4a", ".mp3", ".ogg", ".opus", ".flac", ".aac", ".3gp", ".amr", ".webm", ".mp4")
    private const val RATE = 24000

    // ---- 1.84: по всей записи (до 30 минут) — лучшие куски на выбор, на слух ----

    /** Longest stretch looked through (decoding an hour of MP3 on a phone takes too long). */
    private const val SCAN_SEC = 30 * 60

    /**
     * Decodes [uri] buffer by buffer, mono, at its own rate: [onPcm](samples, rate) for each; stops when
     * it returns false. Nothing of the recording is kept here.
     */
    private fun stream(context: Context, uri: Uri, onDuration: (Double) -> Unit = {}, onPcm: (FloatArray, Int) -> Boolean) {
        val ex = android.media.MediaExtractor()
        context.contentResolver.openFileDescriptor(uri, "r")?.use { ex.setDataSource(it.fileDescriptor) }
            ?: throw Failure("файл не читается")
        try {
            val track = (0 until ex.trackCount).firstOrNull {
                ex.getTrackFormat(it).getString(android.media.MediaFormat.KEY_MIME)?.startsWith("audio/") == true
            } ?: throw Failure("в файле нет звука")
            ex.selectTrack(track)
            val format = ex.getTrackFormat(track)
            var rate = format.getInteger(android.media.MediaFormat.KEY_SAMPLE_RATE)
            var channels = format.getInteger(android.media.MediaFormat.KEY_CHANNEL_COUNT)
            if (format.containsKey(android.media.MediaFormat.KEY_DURATION))
                onDuration(format.getLong(android.media.MediaFormat.KEY_DURATION) / 1e6)
            val codec = android.media.MediaCodec.createDecoderByType(format.getString(android.media.MediaFormat.KEY_MIME)!!)
            codec.configure(format, null, null, 0)
            codec.start()
            val info = android.media.MediaCodec.BufferInfo()
            var inputDone = false
            var pcmFloat = false
            try {
                while (true) {
                    if (!inputDone) {
                        val i = codec.dequeueInputBuffer(10_000)
                        if (i >= 0) {
                            val buf = codec.getInputBuffer(i)!!
                            val n = ex.readSampleData(buf, 0)
                            if (n < 0) {
                                codec.queueInputBuffer(i, 0, 0, 0, android.media.MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                                inputDone = true
                            } else {
                                codec.queueInputBuffer(i, 0, n, ex.sampleTime, 0)
                                ex.advance()
                            }
                        }
                    }
                    val o = codec.dequeueOutputBuffer(info, 10_000)
                    if (o == android.media.MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                        val f = codec.outputFormat
                        rate = f.getInteger(android.media.MediaFormat.KEY_SAMPLE_RATE)
                        channels = f.getInteger(android.media.MediaFormat.KEY_CHANNEL_COUNT)
                        pcmFloat = f.containsKey(android.media.MediaFormat.KEY_PCM_ENCODING) &&
                            f.getInteger(android.media.MediaFormat.KEY_PCM_ENCODING) == android.media.AudioFormat.ENCODING_PCM_FLOAT
                    } else if (o >= 0) {
                        val buf = codec.getOutputBuffer(o)!!.order(java.nio.ByteOrder.LITTLE_ENDIAN)
                        buf.position(info.offset); buf.limit(info.offset + info.size)
                        val ch = channels.coerceAtLeast(1)
                        val frames = if (pcmFloat) info.size / 4 / ch else info.size / 2 / ch
                        val mono = FloatArray(frames) { _ ->
                            var a = 0f
                            for (c in 0 until ch) a += if (pcmFloat) buf.float else buf.short / 32768f
                            a / ch
                        }
                        codec.releaseOutputBuffer(o, false)
                        val more = mono.isEmpty() || onPcm(mono, rate)
                        if (!more || info.flags and android.media.MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) break
                    }
                }
            } finally {
                codec.stop(); codec.release()
            }
        } finally {
            ex.release()
        }
    }

    /** Pass 1: the 20 ms windows of the whole recording (loudness, loudest sample; 3.31: how the voice sounds), its rate. */
    private class Scan(val w: FloatArray, val pk: FloatArray, val rate: Int, val timbre: FloatArray?)

    private fun scan(context: Context, uri: Uri, progress: (Float) -> Unit): Scan {
        val w = ArrayList<Float>(); val pk = ArrayList<Float>()
        var rate = 0; var win = 0; var acc = 0.0; var m = 0f; var k = 0; var total = 0L
        var timbre: VoiceTimbre? = null; var buf = FloatArray(0)
        var len = SCAN_SEC.toDouble(); var shown = -1
        stream(context, uri, { d -> if (d > 1) len = minOf(d, SCAN_SEC.toDouble()) }) { x, r ->
            if (rate == 0) { rate = r; win = (r / 50).coerceAtLeast(1); timbre = VoiceTimbre(r); buf = FloatArray(win) }
            for (v in x) {
                acc += v * v.toDouble(); m = maxOf(m, kotlin.math.abs(v)); buf[k] = v; k++
                if (k == win) { w.add(kotlin.math.sqrt(acc / win).toFloat()); pk.add(m); timbre!!.add(buf); acc = 0.0; m = 0f; k = 0 }
            }
            total += x.size
            val pc = (100 * total / rate / len).toInt().coerceIn(0, 100)
            if (pc != shown) { shown = pc; progress(0.75f * pc / 100f) }
            total < SCAN_SEC.toLong() * rate
        }
        return Scan(w.toFloatArray(), pk.toFloatArray(), rate, timbre?.result())
    }

    /** Pass 2: the pieces [ps] (with 0.2 s around each) cut out of the recording, at its own rate. */
    private fun extract(context: Context, uri: Uri, ps: List<VoicePrep.Piece>, rate: Int, progress: (Float) -> Unit): List<FloatArray> {
        val win = (rate / 50).coerceAtLeast(1)
        val margin = rate / 5
        val ranges = ps.map { p -> maxOf(0L, p.s.toLong() * win - margin) until (p.e.toLong() * win + margin) }
        val bufs = ps.map { ArrayList<Float>() }
        val end = ranges.maxOf { it.last }
        var pos = 0L; var shown = -1
        stream(context, uri) { x, _ ->
            for ((j, r) in ranges.withIndex()) {
                if (pos + x.size <= r.first || pos > r.last) continue
                val from = maxOf(0L, r.first - pos).toInt(); val to = minOf(x.size.toLong(), r.last + 1 - pos).toInt()
                for (i in from until to) bufs[j].add(x[i])
            }
            pos += x.size
            val pc = (100 * pos / (end + 1)).toInt().coerceIn(0, 100)
            if (pc != shown) { shown = pc; progress(0.75f + 0.25f * pc / 100f) }
            pos <= end
        }
        return bufs.map { it.toFloatArray() }
    }

    /** A recording's best pieces made voices (24 kHz), best first; with what was found in the first one. */
    private class Pieces(val clips: List<FloatArray>, val at: List<Float>, val report: VoicePrep.Report)

    private fun pieces(context: Context, uri: Uri, progress: (Float) -> Unit): Pieces? {
        val sc = scan(context, uri, progress)
        if (sc.rate <= 0) return null
        val ps = VoicePrep.candidates(sc.w, sc.pk, sc.timbre)
        if (ps.isEmpty()) return null
        val raw = extract(context, uri, ps, sc.rate, progress)
        val clips = ArrayList<FloatArray>(); val at = ArrayList<Float>(); var report: VoicePrep.Report? = null
        for ((p, x) in ps.zip(raw)) {
            if (x.isEmpty()) continue
            val (fixed, runs) = VoicePrep.declip(x)
            val y = resample(fixed, sc.rate, RATE)
            val clip = try { VoicePrep.finish(y) } catch (e: VoicePrep.Failure) { continue }
            if (report == null) report = VoicePrep.check(y, sc.rate, runs)
            clips.add(clip); at.add(p.startSec)
        }
        return if (clips.isEmpty() || report == null) null else Pieces(clips, at, report)
    }

    /** A decoded recording: 24 kHz mono, its own rate, the overloaded peaks repaired in it. */
    private class Decoded(val x: FloatArray, val rate: Int, val clipRuns: Int)

    /** A recording → mono 24 kHz (Android's own decoders: anything the phone can play). */
    private fun decode(context: Context, uri: Uri): Decoded {
        val ex = android.media.MediaExtractor()
        context.contentResolver.openFileDescriptor(uri, "r")?.use { ex.setDataSource(it.fileDescriptor) }
            ?: throw Failure("файл не читается")
        try {
            val track = (0 until ex.trackCount).firstOrNull {
                ex.getTrackFormat(it).getString(android.media.MediaFormat.KEY_MIME)?.startsWith("audio/") == true
            } ?: throw Failure("в файле нет звука")
            ex.selectTrack(track)
            val format = ex.getTrackFormat(track)
            val mime = format.getString(android.media.MediaFormat.KEY_MIME)!!
            var rate = format.getInteger(android.media.MediaFormat.KEY_SAMPLE_RATE)
            var channels = format.getInteger(android.media.MediaFormat.KEY_CHANNEL_COUNT)
            val codec = android.media.MediaCodec.createDecoderByType(mime)
            codec.configure(format, null, null, 0)
            codec.start()
            val out = java.io.ByteArrayOutputStream()
            val info = android.media.MediaCodec.BufferInfo()
            var inputDone = false
            var pcmFloat = false
            try {
                while (true) {
                    if (!inputDone) {
                        val i = codec.dequeueInputBuffer(10_000)
                        if (i >= 0) {
                            val buf = codec.getInputBuffer(i)!!
                            val n = ex.readSampleData(buf, 0)
                            if (n < 0) {
                                codec.queueInputBuffer(i, 0, 0, 0, android.media.MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                                inputDone = true
                            } else {
                                codec.queueInputBuffer(i, 0, n, ex.sampleTime, 0)
                                ex.advance()
                            }
                        }
                    }
                    val o = codec.dequeueOutputBuffer(info, 10_000)
                    if (o == android.media.MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                        val f = codec.outputFormat
                        rate = f.getInteger(android.media.MediaFormat.KEY_SAMPLE_RATE)
                        channels = f.getInteger(android.media.MediaFormat.KEY_CHANNEL_COUNT)
                        pcmFloat = f.containsKey(android.media.MediaFormat.KEY_PCM_ENCODING) &&
                            f.getInteger(android.media.MediaFormat.KEY_PCM_ENCODING) == android.media.AudioFormat.ENCODING_PCM_FLOAT
                    } else if (o >= 0) {
                        val buf = codec.getOutputBuffer(o)!!
                        val bytes = ByteArray(info.size)
                        buf.position(info.offset); buf.get(bytes)
                        out.write(bytes)
                        codec.releaseOutputBuffer(o, false)
                        if (info.flags and android.media.MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) break
                        if (out.size() > rate * channels * 4 * 120) break // 2 min: start, middle and end to choose from
                    }
                }
            } finally {
                codec.stop(); codec.release()
            }
            val raw = java.nio.ByteBuffer.wrap(out.toByteArray()).order(java.nio.ByteOrder.LITTLE_ENDIAN)
            val samples = if (pcmFloat) FloatArray(raw.remaining() / 4) { raw.float }
                else FloatArray(raw.remaining() / 2) { raw.short / 32768f }
            val ch = channels.coerceAtLeast(1)
            val mono = FloatArray(samples.size / ch) { i -> var a = 0f; for (c in 0 until ch) a += samples[i * ch + c]; a / ch }
            // peaks cut flat by overload drawn round again — at the recording's own rate
            val (fixed, runs) = VoicePrep.declip(mono)
            // a proper resampler: the straight-line one used before dulled the highs and let what
            // lies above 12 kHz fold back as hiss — and Shtorm copies the sample's sound as it is
            return Decoded(resample(fixed, rate, RATE), rate, runs)
        } finally {
            ex.release()
        }
    }

    /** Band-limited (windowed-sinc) resampling, as the engine does it. */
    private fun resample(x: FloatArray, from: Int, to: Int): FloatArray {
        if (from == to || x.isEmpty()) return x
        val ratio = to.toDouble() / from
        val cutoff = minOf(ratio, 1.0) * 0.95
        val half = 16
        val span = Math.ceil(half / cutoff).toInt()
        val nOut = Math.round(x.size * ratio).toInt()
        return FloatArray(nOut) { n ->
            val t = n / ratio
            val c = Math.floor(t).toInt()
            var acc = 0.0
            var norm = 0.0
            for (k in (c - span + 1)..(c + span)) {
                val arg = (t - k) * cutoff
                if (Math.abs(arg) >= half) continue
                val sinc = if (Math.abs(arg) < 1e-9) 1.0 else Math.sin(Math.PI * arg) / (Math.PI * arg)
                val h = sinc * (0.5 + 0.5 * Math.cos(Math.PI * arg / half))
                norm += h
                if (k >= 0 && k < x.size) acc += x[k] * h
            }
            if (Math.abs(norm) > 1e-9) (acc / norm).toFloat() else 0f
        }
    }

    /** Which piece of the recording becomes the voice: the cleanest one, or from its start, middle or end. */
    const val PART_AUTO = VoicePrep.PART_AUTO
    const val PART_START = VoicePrep.PART_START
    const val PART_MIDDLE = VoicePrep.PART_MIDDLE
    const val PART_END = VoicePrep.PART_END

    private fun sample(x: FloatArray, part: Int = PART_AUTO): FloatArray =
        try { VoicePrep.pick(x, part) } catch (e: VoicePrep.Failure) { throw Failure(e.message ?: "?") }

    /** Each recording imported in this run: what was found in it, and how long its voice piece is. */
    private val found = HashMap<String, Pair<VoicePrep.Report, Float>>()

    /** What cannot be mended in the voice [name]'s recording (empty: all is well, or not known). */
    fun notes(context: Context, name: String): List<String> {
        val (r, secs) = synchronized(found) { found[name] } ?: savedReport(context, name) ?: return emptyList()
        val n = ArrayList<String>()
        if (r.clipped) n.add(context.getString(com.brahmadeo.supertonic.tts.R.string.voice_note_clipped))
        if (r.muffled) n.add(context.getString(com.brahmadeo.supertonic.tts.R.string.voice_note_muffled))
        if (r.noisy) n.add(context.getString(com.brahmadeo.supertonic.tts.R.string.voice_note_noisy, r.snrDb.toInt().coerceAtLeast(0)))
        if (secs < 5.5f) n.add(context.getString(com.brahmadeo.supertonic.tts.R.string.voice_note_short))
        return n
    }

    private fun writeWav(f: File, x: FloatArray) {
        val data = java.nio.ByteBuffer.allocate(44 + x.size * 2).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        data.put("RIFF".toByteArray()); data.putInt(36 + x.size * 2); data.put("WAVE".toByteArray())
        data.put("fmt ".toByteArray()); data.putInt(16); data.putShort(1); data.putShort(1)
        data.putInt(RATE); data.putInt(RATE * 2); data.putShort(2); data.putShort(16)
        data.put("data".toByteArray()); data.putInt(x.size * 2)
        for (v in x) data.putShort((v.coerceIn(-1f, 1f) * 32767f).toInt().toShort())
        f.parentFile?.mkdirs()
        val part = File(f.path + ".part")
        part.writeBytes(data.array())
        if (!part.renameTo(f)) throw Failure("не удалось сохранить")
    }

    private fun checkComponent(o: JSONObject?, want: IntArray, what: String) {
        if (o == null) throw Failure("нет «$what»")
        val dims = o.optJSONArray("dims") ?: throw Failure("у «$what» нет dims")
        val got = IntArray(dims.length()) { dims.getInt(it) }
        if (!got.contentEquals(want)) throw Failure("«$what» размером ${got.joinToString("×")}, нужен ${want.joinToString("×")}")
        // the data must hold as many numbers as the dims say
        var n = 0
        fun count(a: JSONArray) { for (i in 0 until a.length()) { val x = a.get(i); if (x is JSONArray) count(x) else n++ } }
        count(o.optJSONArray("data") ?: throw Failure("у «$what» нет data"))
        if (n != want.fold(1) { a, b -> a * b }) throw Failure("в «$what» $n чисел вместо ${want.fold(1) { a, b -> a * b }}")
    }

    /** The last imported recording (decoded) and its voice file: for taking another piece of it. */
    @Volatile private var last: Pair<FloatArray, File>? = null

    /** Is [name] the recording just imported (its other pieces can be taken)? */
    fun canRecut(name: String) = last?.second?.name == name

    /** The voice [name] made again from another [part] of the recording just imported. */
    fun recut(context: Context, name: String, part: Int) {
        val (x, f) = last?.takeIf { it.second.name == name } ?: throw Failure("запись уже закрыта, импортируйте её заново")
        val clip = sample(x, part)
        writeWav(f, clip)
        synchronized(found) { found[name]?.let { found[name] = it.first to VoicePrep.seconds(clip) } }
        VoiceLoudness.forget(context, f.name); VoiceTempo.forget(context, f.name)
    }

    /** 1.87: a variant made from another voice's sample, saved as an own voice; returns its file name. */
    fun saveVariant(context: Context, label: String, x: FloatArray, gender: String): String {
        val f = target(context, label, ".wav")
        writeWav(f, x)
        VoiceLoudness.forget(context, f.name); VoiceTempo.forget(context, f.name); VoiceGender.set(context, f.name, gender)
        VoiceLibrary.setName(context, f.name, label)
        return f.name
    }

    /** Removes an imported voice (it did not come out well). */
    fun delete(context: Context, name: String) {
        File(dir(context), name).delete()
        VoiceLoudness.forget(context, name); VoiceTempo.forget(context, name); VoiceGender.set(context, name, "")
        if (last?.second?.name == name) last = null
        variantDir(context, name).deleteRecursively()
        VoiceLibrary.setName(context, name, "")
    }

    /** Forgets the recording kept for [recut] (the variants stay: they are on disk). */
    fun done() { last = null }

    // ---- 1.86: варианты голоса хранятся на диске (files/voice_variants/<голос>/) ----
    // В 1.84 они были только в памяти: пропадали, когда окно закрыто или телефон выгрузил программу.
    // Около 0,5 МБ на вариант (10 с, 24 кГц, 16 бит), до 6 вариантов на голос.

    private fun variantDir(context: Context, name: String) = File(context.filesDir, "voice_variants/$name")

    private fun saveVariants(context: Context, name: String, clips: List<FloatArray>, at: List<Float>, report: VoicePrep.Report) {
        val d = variantDir(context, name)
        d.deleteRecursively(); d.mkdirs()
        for ((i, c) in clips.withIndex()) writeWav(File(d, "v$i.wav"), c)
        File(d, "report.txt").writeText("${report.clipped},${report.muffled},${report.snrDb}")
        File(d, "chosen.txt").writeText("0")
        File(d, "at.txt").writeText(at.joinToString(","))   // last: without it the variants are not shown
    }

    /** Variant folders of voices that are gone (deleted outside this screen). */
    private fun sweep(context: Context) {
        File(context.filesDir, "voice_variants").listFiles()?.forEach { d ->
            if (!File(dir(context), d.name).exists()) d.deleteRecursively()
        }
    }

    private fun savedReport(context: Context, name: String): Pair<VoicePrep.Report, Float>? = try {
        val p = File(variantDir(context, name), "report.txt").readText().split(',')
        val voice = File(dir(context), name)
        VoicePrep.Report(p[0].toBoolean(), p[1].toBoolean(), p[2].toFloat()) to ((voice.length() - 44) / 2f / RATE)
    } catch (_: Exception) { null }

    /** Where in the recording each variant of the voice [name] starts (seconds), best first; empty — none. */
    fun variantsOf(context: Context, name: String): List<Float> {
        val d = variantDir(context, name)
        val at = try { File(d, "at.txt").readText().split(',').mapNotNull { it.trim().toFloatOrNull() } }
            catch (_: Exception) { return emptyList() }
        val missing = at.indices.firstOrNull { !File(d, "v$it.wav").isFile } ?: at.size
        return at.take(missing)
    }

    fun chosenVariant(context: Context, name: String): Int =
        try { File(variantDir(context, name), "chosen.txt").readText().trim().toInt() } catch (_: Exception) { 0 }

    /** The voice [name] made from variant [i] of its recording. */
    fun chooseVariant(context: Context, name: String, i: Int) {
        val d = variantDir(context, name)
        val src = File(d, "v$i.wav")
        if (!src.isFile) throw Failure("вариант не найден, импортируйте запись заново")
        val f = File(dir(context), name)
        val part = File(f.path + ".part")
        src.copyTo(part, overwrite = true)
        if (!part.renameTo(f)) throw Failure("не удалось сохранить")
        File(d, "chosen.txt").writeText(i.toString())
        val secs = (src.length() - 44) / 2f / RATE
        synchronized(found) { found[name]?.let { found[name] = it.first to secs } }
        VoiceLoudness.forget(context, name); VoiceTempo.forget(context, name)
    }

    /** Adds the voice; returns its file name ("my_name.json"). Throws [Failure] with a reason. */
    fun import(context: Context, uris: List<Uri>, progress: (Float) -> Unit = {}): String {
        if (uris.isEmpty()) throw Failure("файлы не выбраны")
        try { sweep(context) } catch (_: Exception) { }
        val named = uris.map { nameOf(context, it) to it }
        // a recording: a voice for Shtorm
        val audio = named.firstOrNull { (n, _) -> AUDIO.any { n.endsWith(it, true) } }
        if (audio != null) {
            // 1.84: лучшие куски всей записи — выбирать на слух; не вышло — как раньше (первые 2 минуты)
            val pc = try { pieces(context, audio.second, progress) } catch (e: Failure) { throw e } catch (e: Exception) { null }
            if (pc != null) {
                val f = target(context, audio.first, ".wav")
                writeWav(f, pc.clips[0])
                synchronized(found) { found[f.name] = pc.report to VoicePrep.seconds(pc.clips[0]) }
                VoiceLoudness.forget(context, f.name); VoiceTempo.forget(context, f.name); VoiceGender.set(context, f.name, "")
                last = null
                // without room for them on the phone the voice is still added, only without a choice
                try { saveVariants(context, f.name, pc.clips, pc.at, pc.report) }
                catch (e: Exception) { variantDir(context, f.name).deleteRecursively() }
                return f.name
            }
            val d = try { decode(context, audio.second) } catch (e: Failure) { throw e }
                catch (e: Exception) { throw Failure("запись не читается: ${e.message}") }
            // what cannot be mended is told; overload, the rumble, long hesitations and the level are mended
            val report = VoicePrep.check(d.x, d.rate, d.clipRuns)
            val x = VoicePrep.clean(d.x)
            val clip = sample(x)
            val f = target(context, audio.first, ".wav")
            writeWav(f, clip)
            synchronized(found) { found[f.name] = report to VoicePrep.seconds(clip) }
            // a voice of the same name may have been deleted: what was measured for it does not apply
            VoiceLoudness.forget(context, f.name); VoiceTempo.forget(context, f.name); VoiceGender.set(context, f.name, "")
            last = x to f
            return f.name
        }
        val json = named.firstOrNull { it.first.endsWith(".json", true) }
        if (json != null) {
            val text = context.contentResolver.openInputStream(json.second)?.use { it.readBytes().toString(Charsets.UTF_8) }
                ?: throw Failure("файл не читается")
            val o = try { JSONObject(text) } catch (e: Exception) { throw Failure("это не JSON голоса") }
            checkComponent(o.optJSONObject("style_ttl"), TTL, "style_ttl")
            checkComponent(o.optJSONObject("style_dp"), DP, "style_dp")
            val f = target(context, json.first)
            f.parentFile?.mkdirs()
            f.writeText(text)
            return f.name
        }
        val ttl = named.firstOrNull { it.first.contains("ttl", true) && it.first.endsWith(".npy", true) }
        val dp = named.firstOrNull { it.first.contains("dp", true) && it.first.endsWith(".npy", true) }
        if (ttl == null || dp == null) throw Failure("выберите .json голоса или оба файла: style_ttl.npy и style_dp.npy")
        fun read(u: Uri) = context.contentResolver.openInputStream(u)?.use { it.readBytes() } ?: throw Failure("файл не читается")
        val a = try { AssetManager.readNpy(read(ttl.second)) } catch (e: Exception) { throw Failure("style_ttl.npy: ${e.message}") }
        val b = try { AssetManager.readNpy(read(dp.second)) } catch (e: Exception) { throw Failure("style_dp.npy: ${e.message}") }
        if (!a.shape.contentEquals(TTL)) throw Failure("style_ttl размером ${a.shape.joinToString("×")}, нужен 1×50×256")
        if (!b.shape.contentEquals(DP)) throw Failure("style_dp размером ${b.shape.joinToString("×")}, нужен 1×8×16")
        // the voice's folder name is a better name than "style_ttl"
        val base = uris.first().pathSegments.dropLast(1).lastOrNull()?.substringAfterLast('/')?.takeIf { it.isNotBlank() && ':' !in it } ?: "voice"
        val f = target(context, base)
        AssetManager.writeStyleJson(a, b, f)
        return f.name
    }
}
