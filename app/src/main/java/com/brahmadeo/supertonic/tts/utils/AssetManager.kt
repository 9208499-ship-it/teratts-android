package com.brahmadeo.supertonic.tts.utils

import android.content.Context
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.net.URL
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * TeraTTS v2 assets (TeraSpace/TeraTTSv2, pinned revision).
 *
 * Local layout (unchanged from the Supertonic fork so the rest of the app works as is):
 *   files/<MODEL_VERSION>/onnx/          four ONNX graphs + unicode_indexer.json
 *   files/<MODEL_VERSION>/voice_styles/  <voice>.json (converted from style_*.npy)
 */
object AssetManager {
    private const val TAG = "AssetManager"
    const val MODEL_VERSION = "tera2"
    private const val REVISION = "f05ea799094571a3553904a555df3834fb0b963b"
    private const val BASE_URL = "https://huggingface.co/TeraSpace/TeraTTSv2/resolve/$REVISION"
    private const val INT8_SAMPLER_URL =
        "https://github.com/9208499-ship-it/teratts-android/releases/download/models-v1/sampler_distilled_int8.onnx"
    /** The original fp32 sampler (256 MB) is no longer used once the int8 one is present. */
    private const val OLD_SAMPLER = "onnx/sampler_distilled_cfg3_8step.onnx"

    /** Voices shipped with TeraTTS v2; ru_f1 and ru_m5 are the recommended Russian ones. */
    val VOICES = listOf(
        "ru_f1", "ru_m5", "ru_f2", "ru_m1",
        "eng_f3", "eng_f5", "eng_m3", "eng_m4", "eng_f4_whisper", "eng_m2_whisper"
    )
    /**
     * Supertonic 3 voice styles (Supertone, OpenRAIL-M). TeraTTS keeps the
     * parent model's voice space, so these ten work as-is — verified by ear.
     */
    private const val SUPERTONIC_URL = "https://huggingface.co/Supertone/supertonic-3/resolve/main/voice_styles"
    val SUPERTONIC_VOICES = listOf("M1", "M2", "M3", "M4", "M5", "F1", "F2", "F3", "F4", "F5")
    private fun supertonicLocal(name: String) = "voice_styles/st3_$name.json"

    const val DEFAULT_VOICE_FILE = "ru_f1.json"
    const val DEFAULT_VOICE_2_FILE = "ru_m5.json"

    /** remote path → local path */
    private val MODEL_FILES = listOf(
        "models/text_encoder.onnx" to "onnx/text_encoder.onnx",
        "models/duration_predictor.onnx" to "onnx/duration_predictor.onnx",
        // int8 sampler built from TeraTTSv2 by tools/quantize_tera2.py, hosted with the app's releases
        "$INT8_SAMPLER_URL" to "onnx/sampler_distilled_int8.onnx",
        "models/vocoder.onnx" to "onnx/vocoder.onnx",
        "unicode_indexer.json" to "onnx/unicode_indexer.json"
    )

    // Pinned graphs plus the index. The small voice styles account for the rest.
    private val graphBytes = mapOf(
        "onnx/text_encoder.onnx" to 27_910_305L,
        "onnx/duration_predictor.onnx" to 1_572_411L,
        "onnx/sampler_distilled_int8.onnx" to 71_835_413L,
        "onnx/vocoder.onnx" to 101_416_199L,
        "onnx/unicode_indexer.json" to 262_171L
    )
    const val TERA_DOWNLOAD_MB = 206
    const val VANYA_DOWNLOAD_MB = 105

    private fun localTargets(): List<String> =
        MODEL_FILES.map { it.second } + VOICES.map { "voice_styles/$it.json" } +
            SUPERTONIC_VOICES.map { supertonicLocal(it) }

    /**
     * Can the app speak: TeraTTS's files are here, or another model is chosen and downloaded (1.93: with
     * Pocket or Vanya alone the app asked for TeraTTS again and again — the owner, 06.12.2026).
     */
    fun isReady(context: Context): Boolean = teraReady(context) || engine(context) != ENGINE_TERA

    /** TeraTTS's own files are all here. */
    fun teraReady(context: Context): Boolean {
        val baseDir = File(context.filesDir, MODEL_VERSION)
        if (!baseDir.exists()) return false
        val ready = localTargets().all { File(baseDir, it).exists() }
        if (ready) removeOldSampler(context)
        return ready
    }

    /** Free 256 MB: delete the fp32 sampler once the int8 one is in place. */
    private fun removeOldSampler(context: Context) {
        val baseDir = File(context.filesDir, MODEL_VERSION)
        val old = File(baseDir, OLD_SAMPLER)
        if (old.exists() && File(baseDir, "onnx/sampler_distilled_int8.onnx").exists()) {
            if (old.delete()) Log.i(TAG, "Removed the fp32 sampler (int8 in use)")
        }
    }

    suspend fun download(context: Context, onProgress: (String, Float) -> Unit) {
        PackDownloads.run(teraDir(context), vanyaDir(context)) {
            val baseDir = File(context.filesDir, MODEL_VERSION)
            baseDir.mkdirs()
            val total = graphBytes.values.sum().toFloat()
            var done = 0L
            for ((remote, local) in MODEL_FILES) {
                val target = File(baseDir, local)
                val size = graphBytes.getValue(local)
                fun report(bytes: Long) = onProgress("TeraTTS", 0.98f * (done + bytes.coerceAtMost(size)) / total)
                report(0L)
                if (!target.exists()) {
                    val url = if (remote.startsWith("https://")) remote else "$BASE_URL/$remote"
                    fetch(url, target, size, ::report)
                }
                done += size
            }
            val styles = (VOICES.size + SUPERTONIC_VOICES.size).toFloat()
            var step = 0
            removeOldSampler(context)

            // Voice styles: two small .npy files per voice → one Supertonic-style JSON.
            for (voice in VOICES) {
                val target = File(baseDir, "voice_styles/$voice.json")
                onProgress("Voice $voice...", 0.98f + 0.02f * step++ / styles)
                if (target.exists()) continue
                val tmpDir = File(context.cacheDir, "styles/$voice").apply { mkdirs() }
                val ttl = File(tmpDir, "style_ttl.npy")
                val dp = File(tmpDir, "style_dp.npy")
                fetch("$BASE_URL/styles/$voice/style_ttl.npy", ttl)
                fetch("$BASE_URL/styles/$voice/style_dp.npy", dp)
                writeStyleJson(readNpy(ttl.readBytes()), readNpy(dp.readBytes()), target)
                tmpDir.deleteRecursively()
            }
            // Supertonic 3 styles are already in the JSON layout the engine reads.
            for (name in SUPERTONIC_VOICES) {
                val target = File(baseDir, supertonicLocal(name))
                onProgress("Voice st3_$name...", 0.98f + 0.02f * step++ / styles)
                if (!target.exists()) fetch("$SUPERTONIC_URL/$name.json", target)
            }
            onProgress("Ready", 1.0f)
        }
    }

    /** Download to a .part file first, so an interrupted download never looks complete. */
    private suspend fun fetch(url: String, target: File, expected: Long? = null, report: (Long) -> Unit = {}) {
        currentCoroutineContext().ensureActive()
        target.parentFile?.mkdirs()
        val part = File(target.path + ".part" + android.os.Process.myTid())
        try {
            Log.d(TAG, "Downloading $url")
            val connection = URL(url).openConnection().apply {
                connectTimeout = 20_000
                readTimeout = 45_000
            }
            connection.getInputStream().use { input ->
                FileOutputStream(part).use { output ->
                    val received = PackDownloads.copy(input, output, report)
                    if (expected != null && received != expected) {
                        throw java.io.IOException("Incomplete download of " + target.name)
                    }
                }
            }
            currentCoroutineContext().ensureActive()
            if (!part.renameTo(target)) throw java.io.IOException("rename failed: $part")
        } catch (e: Exception) {
            if (e !is kotlinx.coroutines.CancellationException) Log.e(TAG, "Failed to download $url", e)
            part.delete()
            throw e
        }
    }

    internal class Npy(val shape: IntArray, val data: FloatArray)

    /** Minimal .npy reader: little-endian float32/float64, C order. */
    internal fun readNpy(bytes: ByteArray): Npy {
        require(bytes.size > 10 && bytes[0] == 0x93.toByte() && String(bytes, 1, 5, Charsets.US_ASCII) == "NUMPY") { "not a .npy file" }
        val bb = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        val major = bytes[6].toInt()
        val (headerLen, headerStart) = if (major == 1) (bb.getShort(8).toInt() and 0xFFFF) to 10 else bb.getInt(8) to 12
        val header = String(bytes, headerStart, headerLen, Charsets.US_ASCII)
        require(!header.contains("'fortran_order': True")) { "Fortran-ordered .npy" }
        val descr = Regex("'descr':\\s*'([^']+)'").find(header)?.groupValues?.get(1) ?: error("no descr")
        val shape = Regex("'shape':\\s*\\(([^)]*)\\)").find(header)?.groupValues?.get(1)
            ?.split(",")?.map { it.trim() }?.filter { it.isNotEmpty() }?.map { it.toInt() }?.toIntArray()
            ?: error("no shape")
        val n = shape.fold(1) { a, b -> a * b }
        bb.position(headerStart + headerLen)
        val data = FloatArray(n)
        when (descr) {
            "<f4" -> for (i in 0 until n) data[i] = bb.float
            "<f8" -> for (i in 0 until n) data[i] = bb.double.toFloat()
            else -> error("unsupported dtype $descr")
        }
        return Npy(shape, data)
    }

    /** Same JSON layout as Supertonic voice styles: {style_ttl:{data,dims,type}, style_dp:{...}}. */
    internal fun writeStyleJson(ttl: Npy, dp: Npy, target: File) {
        fun component(a: Npy): String {
            require(a.shape.size == 3) { "expected a 3-D style tensor" }
            val (d0, d1, d2) = Triple(a.shape[0], a.shape[1], a.shape[2])
            val sb = StringBuilder(a.data.size * 12)
            sb.append("{\"data\":[")
            for (i in 0 until d0) {
                if (i > 0) sb.append(',')
                sb.append('[')
                for (j in 0 until d1) {
                    if (j > 0) sb.append(',')
                    sb.append('[')
                    for (k in 0 until d2) {
                        if (k > 0) sb.append(',')
                        sb.append(a.data[(i * d1 + j) * d2 + k])
                    }
                    sb.append(']')
                }
                sb.append(']')
            }
            sb.append("],\"dims\":[$d0,$d1,$d2],\"type\":\"float32\"}")
            return sb.toString()
        }
        target.parentFile?.mkdirs()
        val part = File(target.path + ".part")
        part.writeText("{\"style_ttl\":${component(ttl)},\"style_dp\":${component(dp)}}")
        if (!part.renameTo(target)) throw java.io.IOException("rename failed: $part")
    }

    // ---- Homograph resolver (silero-stress, MIT), bundled in APK assets ----

    private const val HOMO_ASSET_DIR = "homosolver"
    private const val HOMO_VERSION = "silero-stress-1.5-a"
    private val HOMO_FILES = listOf(
        "homo_encoder.onnx", "homo_head.onnx", "vocab.json", "homodict.json", "phrases.json", "meta.json"
    )

    /**
     * Copy the bundled homograph resolver next to the TTS models (files/<v>/onnx/homo),
     * where the Rust engine picks it up on init. Idempotent and cheap after the first run.
     * Must run before SupertonicTTS.initialize().
     */
    @Synchronized
    fun ensureHomosolver(context: Context) {
        // called right before every engine start: the cores setting goes with it
        CpuCores.applyPref(context)
        val dir = File(context.filesDir, "$MODEL_VERSION/onnx/homo")
        val stamp = File(dir, ".version")
        if (stamp.exists() && stamp.readText() == HOMO_VERSION && HOMO_FILES.all { File(dir, it).exists() }) return
        try {
            val bundled = context.assets.list(HOMO_ASSET_DIR)?.toSet() ?: emptySet()
            if (!bundled.containsAll(HOMO_FILES)) {
                Log.w(TAG, "Homograph resolver not bundled in this build")
                return
            }
            dir.mkdirs()
            for (name in HOMO_FILES) {
                val part = File(dir, "$name.part")
                context.assets.open("$HOMO_ASSET_DIR/$name").use { input ->
                    FileOutputStream(part).use { output -> input.copyTo(output) }
                }
                if (!part.renameTo(File(dir, name))) throw java.io.IOException("rename failed: $part")
            }
            stamp.writeText(HOMO_VERSION)
            Log.i(TAG, "Homograph resolver installed")
        } catch (e: Exception) {
            Log.e(TAG, "Failed to install homograph resolver", e)
        }
    }

    fun delete(context: Context) {
        File(context.filesDir, MODEL_VERSION).takeIf { it.exists() }?.deleteRecursively()
    }

    // ---- Shtorm PocketTTS RU (ArtShtorm, CC BY 4.0; Kyutai Pocket TTS): the second model ----
    // Speaks in the voice of a short recording (.wav next to the voices); downloaded on request.

    private const val PREFS = "SupertonicPrefs"
    private const val KEY_ENGINE = "engine_model"
    const val ENGINE_TERA = "tera"
    const val ENGINE_SHTORM = "shtorm"
    /** The model files (the same export MyTTS uses), hosted with the app's releases. */
    private const val SHTORM_URL = "https://github.com/9208499-ship-it/teratts-android/releases/download/models-shtorm-v1"
    class Remote(val name: String, val size: Long, val sha: String)
    private val SHTORM_FILES = listOf(
        Remote("flow_lm_flow.onnx", 39081890L, "5b47a1593b8bc43941f539497b729bb995335b3077e863f315275287d2a2edba"),
        // the main graph in 8 bits (1.10): 76 MB instead of 302, faster; not told apart by ear
        Remote("flow_lm_main_int8.onnx", 76147677L, "1a5cbf7eae70613a032eb5423513c4906203470f0dadee40d74bc6531b87d52a"),
        Remote("mimi_decoder.onnx", 41410972L, "c5aa9130f66b6100d57044094cc08665fb129944e77f92fe4a1a601992194331"),
        Remote("mimi_encoder.onnx", 39282087L, "9a40beeac20e2d4d1ee9d1af2007c02960fb4b01bec6a46cd9b94cfb396e2c5a"),
        Remote("text_conditioner.onnx", 16388309L, "48f14f835e891798a29abd76838e512b2453b0cb2dc2892779e47e2b4a3e5cf6"),
        Remote("tokenizer.model", 316834L, "95d0b8e61951408c7744e09fb5b87ff8e318612b0c8168cc593ea0a812f34f81")
    )
    /** Recordings of TeraTTS's own voices for Shtorm to speak in (made by TeraTTS itself). */
    val SHTORM_VOICES = listOf("ru_m5", "ru_f1", "ru_m1", "ru_f2")
    const val SHTORM_DEFAULT_VOICE = "ru_m5.wav"

    /** Prefix for what is measured per voice (tempo, loudness): the same voice differs between the models. */
    @Volatile var engineKey: String = ""
        private set

    private fun shtormDir(context: Context) = File(context.filesDir, "$MODEL_VERSION/shtorm")
    private fun voiceDir(context: Context) = File(context.filesDir, "$MODEL_VERSION/voice_styles")

    /** The full main graph (32 bits) of 1.8–1.9.x: still works until the 8-bit one is downloaded. */
    private val SHTORM_MAIN_FP32 = Remote("flow_lm_main.onnx", 302364167L, "1c26f5046b68a30d6f4894e486ea5f4619c3b8fd961114da4d0faaf1a3fcbaac")

    private fun present(context: Context, f: Remote) = File(shtormDir(context), f.name).length() == f.size

    private val SHTORM_MAIN_INT8 get() = SHTORM_FILES.first { it.name == "flow_lm_main_int8.onnx" }
    private val SHTORM_BASE get() = SHTORM_FILES.filter { it.name != "flow_lm_main_int8.onnx" }
    private const val KEY_PRECISION = "shtorm_precision"

    /** Shtorm is there: its common files and the main graph in either precision. */
    fun shtormReady(context: Context) = SHTORM_BASE.all { present(context, it) } &&
        (present(context, SHTORM_MAIN_INT8) || present(context, SHTORM_MAIN_FP32))

    /**
     * The precision of Shtorm's main graph: "8" (76 MB, faster, the default — not told apart by ear)
     * or "32" (302 MB, the full one). As chosen in Settings; not chosen — as downloaded (1.8–1.9.x: 32).
     */
    fun shtormPrecision(context: Context): String {
        val p = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY_PRECISION, null)
        if (p == "8" || p == "32") return p
        return if (present(context, SHTORM_MAIN_FP32) && !present(context, SHTORM_MAIN_INT8)) "32" else "8"
    }

    private fun shtormMain(precision: String) = if (precision == "32") SHTORM_MAIN_FP32 else SHTORM_MAIN_INT8

    /**
     * Another precision: its main graph is downloaded, the other one deleted (it only takes space).
     * The download failed (no internet) — the choice goes back to the one still on the phone, so the
     * switch never shows a precision that is not there (2.01).
     */
    suspend fun setShtormPrecision(context: Context, precision: String, onProgress: (Float) -> Unit) {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val before = shtormPrecision(context)
        prefs.edit().putString(KEY_PRECISION, precision).apply()
        try {
            downloadShtorm(context, onProgress)
        } catch (e: Exception) {
            prefs.edit().putString(KEY_PRECISION, before).apply()
            throw e
        }
    }

    // ---- Pocket TTS: cleaning its speech with a speech-enhancement network (rust/src/denoise.rs) ----
    /** DPDFNet2 48 kHz (Ceva, Apache-2.0), as published by sherpa-onnx; 10 MB, next to Pocket's files. */
    private val DENOISER = Remote("dpdfnet2_48khz_hr.onnx", 10596848L, "0b399f8a58dc4d70d8cd97541f5c39869406145193b957d00a03b66070944928")
    private const val DENOISER_URL = "https://github.com/k2-fsa/sherpa-onnx/releases/download/speech-enhancement-models"

    fun denoiserReady(context: Context) = present(context, DENOISER)

    /** Downloads the cleaning network once (checked); [onProgress] 0..1. */
    suspend fun downloadDenoiser(context: Context, onProgress: (Float) -> Unit) = withContext(Dispatchers.IO) {
        if (denoiserReady(context)) { onProgress(1f); return@withContext }
        val target = File(shtormDir(context).apply { mkdirs() }, DENOISER.name)
        fetchCounting("$DENOISER_URL/${DENOISER.name}", target) { n -> onProgress((n.toFloat() / DENOISER.size).coerceIn(0f, 0.99f)) }
        if (target.length() != DENOISER.size || sha256(target) != DENOISER.sha) {
            target.delete()
            throw java.io.IOException("файл очистки звука повреждён, попробуйте ещё раз")
        }
        if (slowDir(context).isDirectory) denoiserInto(context, slowDir(context))
        onProgress(1f)
    }

    fun shtormSizeMb(context: Context): Long =
        ((shtormDir(context).listFiles()?.sumOf { it.length() } ?: 0L) +
            (slowDir(context).listFiles()?.sumOf { it.length() } ?: 0L)) / (1024 * 1024)

    // ---- Shtorm v2 «медленная» (ArtShtorm, the same Pocket TTS, trained otherwise): a second set of
    // the same files, in a folder of its own; exported like the fast one (PocketTTS.cpp export_onnx.py),
    // its main graph in 8 bits. Chosen by a switch; the fast one stays. ----
    const val VARIANT_FAST = "fast"
    const val VARIANT_SLOW = "slow"
    private const val KEY_VARIANT = "shtorm_variant"
    private const val SHTORM_SLOW_URL = "https://github.com/9208499-ship-it/teratts-android/releases/download/models-shtorm-v2slow"
    private val SHTORM_SLOW_FILES = listOf(
        Remote("flow_lm_flow.onnx", 39081891L, "ff895203a7b767502e5723b6098602ca585669102944c6ea9f9e5314b8603f76"),
        Remote("flow_lm_main_int8.onnx", 75865936L, "24bdb2a0670fe3f1173da430d70c5c4e8fca0235af946ece5a205dbcbf2dbbf3"),
        Remote("mimi_decoder.onnx", 41412445L, "630a404ea8bec42bc7f89524a7200acac139483f0745d0ff67840faa770dfb5c"),
        Remote("mimi_encoder.onnx", 39283560L, "03e06d074bcc6a2d478fbd2e4463bcda982a58815f86990657c5b140c0f7bf85"),
        Remote("text_conditioner.onnx", 16388310L, "de9504fb2923c374c68b473350960990d2637c89ffdf2842cb7dfdc99fa35b65"),
        Remote("tokenizer.model", 316834L, "95d0b8e61951408c7744e09fb5b87ff8e318612b0c8168cc593ea0a812f34f81")
    )
    private fun slowDir(context: Context) = File(context.filesDir, "$MODEL_VERSION/shtorm_slow")

    fun shtormSlowReady(context: Context) = SHTORM_SLOW_FILES.all { File(slowDir(context), it.name).length() == it.size }

    /** Which Pocket model speaks: the fast one, or the slow one when chosen and downloaded. */
    fun shtormVariant(context: Context): String {
        val v = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY_VARIANT, VARIANT_FAST)
        return if (v == VARIANT_SLOW && shtormSlowReady(context)) VARIANT_SLOW else VARIANT_FAST
    }

    /** Chooses the variant (the slow one downloaded first if it is not here, ≈212 MB, checked). */
    suspend fun setShtormVariant(context: Context, variant: String, onProgress: (Float) -> Unit) {
        if (variant == VARIANT_SLOW) downloadShtormSlow(context, onProgress)
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString(KEY_VARIANT, if (variant == VARIANT_SLOW) VARIANT_SLOW else VARIANT_FAST).apply()
    }

    /** The choice alone (both are here already): for the reading sheet. */
    fun chooseShtormVariant(context: Context, variant: String) {
        if (variant == VARIANT_SLOW && !shtormSlowReady(context)) return
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString(KEY_VARIANT, variant).apply()
    }

    suspend fun downloadShtormSlow(context: Context, onProgress: (Float) -> Unit) = withContext(Dispatchers.IO) {
        val dir = slowDir(context).apply { mkdirs() }
        val missing = SHTORM_SLOW_FILES.filter { File(dir, it.name).length() != it.size }
        val total = missing.sumOf { it.size }.coerceAtLeast(1L)
        var done = 0L
        for (f in missing) {
            val target = File(dir, f.name)
            fetchCounting("$SHTORM_SLOW_URL/${f.name}", target) { n -> onProgress(((done + n).toFloat() / total).coerceIn(0f, 0.99f)) }
            if (target.length() != f.size || sha256(target) != f.sha) {
                target.delete()
                throw java.io.IOException("файл ${f.name} повреждён, попробуйте ещё раз")
            }
            done += f.size
        }
        onProgress(1f)
    }

    // ---- 2.00: омографы по RUAccent (ruaccent/accentuator turbo3.1, MIT; сжата до 8 бит) — точнее silero-stress
    // (на 1741 фразе: 90% против 66% на одних и тех же омографах), но тяжелее: ≈30 мс на фразу на сервере против 2.
    // Скачивается по включению (≈97 МБ, с проверкой), в памяти — только когда включена. ----
    // 3.20: рядом версия 2.0 («small», сжата до 8 бит, ≈40 МБ): на той же 1741 фразе на пятую часть меньше ошибок,
    // пишет «ё», в 8 раз быстрее (rust/src/rua2.rs). Включена бывает только одна.
    // 3.22: вместо «small» — «medium» (12 слоёв, тоже 8 бит, ≈48 МБ): на той же фразе ошибок 107 против 131, время
    // вдвое больше, но всё ещё втрое меньше, чем у 1.6. Прежние (S2, V1) больше не предлагаются: работают у тех,
    // у кого скачаны, пока не скачают новую, — и удаляются.
    enum class Rua(val key: String, val folder: String, val url: String, val files: List<Remote>) {
        V2("homo_ruaccent2m", "rua2m", "https://github.com/9208499-ship-it/teratts-android/releases/download/models-ruaccent-v2m", listOf(
            Remote("model.onnx", 35149452L, "5b46e529f2f208c0fef40d09d6b4d8d1f2ab3684e27ab1275a08e5ff6d868804"),
            Remote("tokenizer.json", 2531615L, "72460665ab83ea8ec205484a7b8b423ca8cee92457c36fa9b6b50637a150e2a1"),
            Remote("var.bin", 7606308L, "564c3c61d0aedc431a54ef9c82374a9df546c23ab3f084a54d08f232bbb1306a"),
            Remote("words.json", 2524558L, "b70f033dcaf5fa9b9e97f40b8f446743205a887a318d713c68aa1f86073cc4fa")
        )),
        S2("homo_ruaccent2", "rua2", "https://github.com/9208499-ship-it/teratts-android/releases/download/models-ruaccent-v2", listOf(
            Remote("model.onnx", 27374455L, "9ca1026bcbc70bd0dbbad2d62006032e9b99324b88da6e9a6ebf1c741136547f"),
            Remote("tokenizer.json", 2531615L, "72460665ab83ea8ec205484a7b8b423ca8cee92457c36fa9b6b50637a150e2a1"),
            Remote("var.bin", 7606308L, "564c3c61d0aedc431a54ef9c82374a9df546c23ab3f084a54d08f232bbb1306a"),
            Remote("words.json", 2524557L, "6b569680a2f709ea1f22c6e26cb514e979568eb976656a6c7a3adf6a10431f01")
        )),
        V1("homo_ruaccent", "rua", "https://github.com/9208499-ship-it/teratts-android/releases/download/models-ruaccent-v1", listOf(
            Remote("model.onnx", 90207095L, "ddfb7f292cab650f43698cd101c89ddd27debf1dd3423a7e2f42fc4eee342e0a"),
            Remote("tokenizer.json", 5532343L, "eb84a77af38a91f6f327486c7827d8541f8d446250f8d408909999b6be817afa"),
            Remote("omographs.json", 1256612L, "d4989ae1a04e16454186cfd562da658b5c7be8e26e48760a1c50a8b8e51c8a44")
        ))
    }
    fun ruaDir(context: Context, m: Rua) = File(context.filesDir, "$MODEL_VERSION/${m.folder}")
    fun ruAccentReady(context: Context, m: Rua) = m.files.all { File(ruaDir(context, m), it.name).length() == it.size }
    fun ruAccentOn(context: Context, m: Rua) =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(m.key, false) && ruAccentReady(context, m)
    /** Какая версия включена (null — решает встроенная сеть). */
    fun ruAccent(context: Context): Rua? = Rua.values().firstOrNull { ruAccentOn(context, it) }
    fun ruAccentOn(context: Context) = ruAccent(context) != null
    fun ruAccentPath(context: Context) = ruAccent(context)?.let { ruaDir(context, it).absolutePath } ?: ""

    /** Включить (сначала скачать, с проверкой; другая версия выключается) или выключить; движок берёт со следующей фразы. */
    // 2.03: one download at a time (a double tap started two, and one took the other's file away:
    // «rename failed: …tokenizer.json.part»)
    private val ruaLock = kotlinx.coroutines.sync.Mutex()

    suspend fun setRuAccent(context: Context, m: Rua, on: Boolean, onProgress: (Float) -> Unit) = ruaLock.withLock {
        if (on) withContext(Dispatchers.IO) {
            val dir = ruaDir(context, m).apply { mkdirs() }
            val missing = m.files.filter { File(dir, it.name).length() != it.size }
            val total = missing.sumOf { it.size }.coerceAtLeast(1L)
            var done = 0L
            for (f in missing) {
                val target = File(dir, f.name)
                fetchCounting("${m.url}/${f.name}", target) { n -> onProgress(((done + n).toFloat() / total).coerceIn(0f, 0.99f)) }
                if (target.length() != f.size || sha256(target) != f.sha) {
                    target.delete()
                    throw java.io.IOException("файл ${f.name} повреждён, попробуйте ещё раз")
                }
                done += f.size
            }
            onProgress(1f)
        }
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().apply {
            if (on) Rua.values().forEach { putBoolean(it.key, it == m) } else putBoolean(m.key, false)
        }.apply()
        com.brahmadeo.supertonic.tts.SupertonicTTS.setRuAccent(ruAccentPath(context))
        retireOldRua(context)
    }

    /** 3.22: новая модель скачана — прежние уже не нужны: удалить; кто пользовался ими, переходит на неё. */
    fun retireOldRua(context: Context) {
        if (!ruAccentReady(context, Rua.V2)) return
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        for (m in listOf(Rua.S2, Rua.V1)) {
            if (prefs.getBoolean(m.key, false)) prefs.edit().putBoolean(m.key, false).putBoolean(Rua.V2.key, true).apply()
            ruaDir(context, m).let { if (it.exists()) it.deleteRecursively() }
        }
    }

    /** Освободить место RUAccent (омографы снова решает встроенная сеть). */
    fun deleteRuAccent(context: Context, m: Rua) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean(m.key, false).apply()
        com.brahmadeo.supertonic.tts.SupertonicTTS.setRuAccent(ruAccentPath(context))
        ruaDir(context, m).deleteRecursively()
    }

    fun ruAccentSizeMb(context: Context, m: Rua): Long = (ruaDir(context, m).listFiles()?.sumOf { it.length() } ?: 0L) / (1024 * 1024)

    /** Frees the slow model's space; the fast one speaks again. */
    fun deleteShtormSlow(context: Context) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString(KEY_VARIANT, VARIANT_FAST).apply()
        slowDir(context).deleteRecursively()
    }

    // ---- 1.92: «Малёк Ванёк» (Tiny Vanya, region23/tiny-vanya v0.4.12: code Apache-2.0, weights Dialogs OpenRAIL):
    // a small Russian voice, two voices (male, female), ≈105 MB. Its graphs in 8 bits (not told apart by ear),
    // its pronunciation table and eSpeak NG's Russian data, hosted with the app's releases (rust/src/vanya.rs). ----
    const val ENGINE_VANYA = "vanya"
    private const val VANYA_URL = "https://github.com/9208499-ship-it/teratts-android/releases/download/models-vanya-v1"
    private val VANYA_FILES = listOf(
        Remote("m1.onnx", 46631965L, "266c1c65bfeb3d35bd392420b0b508de344717c526f46938f17355a5b2ca1092"),
        Remote("f1.onnx", 46631965L, "0f6e9e66536c51d0f3abac4cec3fdcb169239c15a3f0e496d9583e8c70543f40"),
        Remote("vanya.json", 6311446L, "4eaccec019b1ce0b1d4bb794a0e58c17356857a1c363c3559de4f38ad83a353d"),
        Remote("vanya-espeak-ng-data.zip", 5222971L, "91b7dcfb720ce77c7bc5eee26fecd8e5a411094d85a2b7e058722d3db7572638")
    )
    /** The voices: files that only name them (the engine picks the graph by the name). */
    val VANYA_VOICES = listOf("vanya_m1", "vanya_f1")
    const val VANYA_EXT = ".vanya"
    const val VANYA_DEFAULT_VOICE = "vanya_m1.vanya"

    private fun vanyaDir(context: Context) = File(context.filesDir, "$MODEL_VERSION/vanya")

    /** Vanya is here: the graphs, the table and eSpeak's data (unpacked), and its voices in the list. */
    fun vanyaReady(context: Context): Boolean {
        val dir = vanyaDir(context)
        return VANYA_FILES.filter { !it.name.endsWith(".zip") }.all { File(dir, it.name).length() == it.size } &&
            File(dir, "espeak-ng-data/ru_dict").isFile && File(dir, "espeak-ng-data/phontab").isFile
    }

    fun vanyaSizeMb(context: Context): Long =
        (vanyaDir(context).walkTopDown().filter { it.isFile }.sumOf { it.length() }) / (1024 * 1024)

    /** Downloads Vanya (≈105 MB, checked): only what is missing; eSpeak's data is unpacked and its archive deleted. */
    suspend fun downloadVanya(context: Context, onProgress: (Float) -> Unit) = PackDownloads.run(teraDir(context), vanyaDir(context)) {
        val dir = vanyaDir(context).apply { mkdirs() }
        val needData = !File(dir, "espeak-ng-data/ru_dict").isFile || !File(dir, "espeak-ng-data/phontab").isFile
        val missing = VANYA_FILES.filter { if (it.name.endsWith(".zip")) needData else File(dir, it.name).length() != it.size }
        val total = missing.sumOf { it.size }.coerceAtLeast(1L)
        var done = 0L
        for (f in missing) {
            val target = File(dir, f.name)
            fetch("$VANYA_URL/${f.name}", target, f.size) { n -> onProgress(((done + n).toFloat() / total).coerceIn(0f, 0.97f)) }
            if (target.length() != f.size || sha256(target) != f.sha) {
                target.delete()
                throw java.io.IOException("файл ${f.name} повреждён, попробуйте ещё раз")
            }
            done += f.size
        }
        val zip = File(dir, "vanya-espeak-ng-data.zip")
        if (zip.isFile) {
            File(dir, "espeak-ng-data").deleteRecursively()
            unzipInto(zip, dir)
            zip.delete()
        }
        if (!vanyaReady(context)) throw java.io.IOException("Incomplete Vanya voice pack")
        val voices = voiceDir(context).apply { mkdirs() }
        for (v in VANYA_VOICES) File(voices, "$v$VANYA_EXT").takeIf { !it.exists() }?.writeText("Малёк Ванёк\n")
        onProgress(1f)
    }

    private fun unzipInto(zip: File, dir: File) {
        val root = dir.canonicalPath + File.separator
        java.util.zip.ZipInputStream(zip.inputStream().buffered()).use { z ->
            while (true) {
                val e = z.nextEntry ?: break
                val out = File(dir, e.name)
                if (!out.canonicalPath.startsWith(root)) throw java.io.IOException("архив eSpeak повреждён")
                if (e.isDirectory) { out.mkdirs(); continue }
                out.parentFile?.mkdirs()
                out.outputStream().use { z.copyTo(it) }
            }
        }
    }

    /** Frees the space Vanya takes (back to TeraTTS). */
    fun deleteVanya(context: Context) {
        if (engine(context) == ENGINE_VANYA) setEngine(context, ENGINE_TERA)
        vanyaDir(context).deleteRecursively()
        for (v in VANYA_VOICES) File(voiceDir(context), "$v$VANYA_EXT").delete()
    }

    // ---- 1.81–1.82: быстрый движок Pocket — та же модель (бодрая v2 fast или спокойная v2 slow) в q4k на движке ptts
    // (libpocketq.so), ≈179 МБ для каждой. Файлы — в подпапке q4k папки модели; выбран — грузится только он. ----
    private const val KEY_FAST = "shtorm_fast"
    /** (имя на GitHub, имя в папке, размер, sha256) — у двух моделей отличаются только веса */
    private fun fastFiles(slow: Boolean) = listOf(
        listOf("q4k_config.json", "config.json", "1159", "1d18f271f05d9f8093be7b9dcab3810573a56265775e84c57d480f905fb88644"),
        listOf("q4k_tokenizer.json", "tokenizer.json", "405108", "47c5f91ceae4a6a1c411c5ff1a1f03bd50ef9f763f74e9fcd8ab804bb6b1c2cd"),
        listOf("model.q4k.gguf", "model.q4k.gguf", "178503392",
            if (slow) "7ec5792f2f970ca7d8e385946d130fc938320dbbad5db7aebafd78ea3a59eed8" else "316e633b36f048adbb85ccb9947049517127a390c769b5df1c424b0188330c47"))
    private fun isSlow(context: Context) = shtormVariant(context) == VARIANT_SLOW
    private fun fastDir(context: Context, slow: Boolean = isSlow(context)) = File(if (slow) slowDir(context) else shtormDir(context), "q4k")
    private fun fastUrl(slow: Boolean) = if (slow) SHTORM_SLOW_URL else SHTORM_URL

    /** Скачан быстрый движок для выбранной модели Pocket. */
    fun shtormFastReady(context: Context): Boolean {
        val slow = isSlow(context)
        return fastFiles(slow).all { File(fastDir(context, slow), it[1]).length() == it[2].toLong() }
    }

    /** Быстрый движок выбран (и скачан для выбранной модели). */
    fun shtormFastOn(context: Context) = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY_FAST, false) &&
        shtormFastReady(context)

    /** Включить (сначала скачать для выбранной модели ≈179 МБ, с проверкой) или выключить быстрый движок. */
    suspend fun setShtormFast(context: Context, on: Boolean, onProgress: (Float) -> Unit) {
        if (on) withContext(Dispatchers.IO) {
            val slow = isSlow(context)
            val dir = fastDir(context, slow).apply { mkdirs() }
            val files = fastFiles(slow)
            val missing = files.filter { File(dir, it[1]).length() != it[2].toLong() }
            val total = missing.sumOf { it[2].toLong() }.coerceAtLeast(1L)
            var done = 0L
            for (f in missing) {
                val target = File(dir, f[1])
                fetchCounting("${fastUrl(slow)}/${f[0]}", target) { n -> onProgress(((done + n).toFloat() / total).coerceIn(0f, 0.99f)) }
                if (target.length() != f[2].toLong() || sha256(target) != f[3]) {
                    target.delete()
                    throw java.io.IOException("файл ${f[1]} повреждён, попробуйте ещё раз")
                }
                done += f[2].toLong()
            }
            onProgress(1f)
        }
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean(KEY_FAST, on).apply()
    }

    /** Освободить место быстрого движка выбранной модели (он выключается). */
    fun deleteShtormFast(context: Context) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean(KEY_FAST, false).apply()
        fastDir(context).deleteRecursively()
    }

    fun shtormFastSizeMb(context: Context): Long = (fastDir(context).listFiles()?.sumOf { it.length() } ?: 0L) / (1024 * 1024)

    fun shtormSlowSizeMb(context: Context): Long = (slowDir(context).listFiles()?.sumOf { it.length() } ?: 0L) / (1024 * 1024)

    /** The cleaning network sits next to the fast model; the slow one's engine looks for it in its own folder. */
    private fun denoiserInto(context: Context, dir: File) {
        val src = File(shtormDir(context), DENOISER.name)
        val dst = File(dir, DENOISER.name)
        if (src.length() == DENOISER.size && dst.length() != DENOISER.size) try { src.copyTo(dst, overwrite = true) } catch (e: Exception) { }
    }

    /** The model chosen in Settings (TeraTTS unless Shtorm is chosen and downloaded). */
    fun engine(context: Context): String {
        val p = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val e = p.getString(KEY_ENGINE, ENGINE_TERA) ?: ENGINE_TERA
        if (e == "st3") dropSupertonic3(context)
        if (e == ENGINE_VANYA && vanyaReady(context)) return ENGINE_VANYA
        return if (e == ENGINE_SHTORM && shtormReady(context)) ENGINE_SHTORM else ENGINE_TERA
    }

    fun setEngine(context: Context, engine: String) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString(KEY_ENGINE, engine).apply()
        // 1.95: the cores mode and the speed test's result are each engine's own — the rows read them again
        SpeedTest.version.intValue++
    }

    /** Supertonic 3 was the second model in 1.6.21–1.7.x: its files (≈400 MB) go, TeraTTS takes over. */
    private fun dropSupertonic3(context: Context) {
        File(context.filesDir, "$MODEL_VERSION/st3").takeIf { it.exists() }?.deleteRecursively()
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString(KEY_ENGINE, ENGINE_TERA).apply()
    }

    /** The folder of the model to start the engine with — every engine start goes through here. */
    fun modelDir(context: Context): File {
        VoiceRhythm.load(context)
        loadCommaQuotes(context)
        if (engine(context) == ENGINE_VANYA) {
            engineKey = "vanya:"
            com.brahmadeo.supertonic.tts.SupertonicTTS.pocketFast = false
            return vanyaDir(context)
        }
        val shtorm = engine(context) == ENGINE_SHTORM
        // the teacher has its own loudness and tempo: what was learned for the fast sampler must not
        // be applied to it (ka3ak78: «звук идёт волной» with the teacher on)
        // (the slow Pocket model: its own tempo and loudness of each voice, its own folder)
        val slow = shtorm && shtormVariant(context) == VARIANT_SLOW
        engineKey = if (slow) "shtorm2:" else if (shtorm) "shtorm:" else if (teacherOn(context)) "tt:" else ""
        com.brahmadeo.supertonic.tts.SupertonicTTS.pocketFast = shtorm && shtormFastOn(context)
        retireOldRua(context)
        com.brahmadeo.supertonic.tts.SupertonicTTS.ruAccentDir = ruAccentPath(context)
        if (slow) { denoiserInto(context, slowDir(context)); return slowDir(context) }
        return if (shtorm) shtormDir(context) else File(context.filesDir, "$MODEL_VERSION/onnx")
    }

    /** Is the engine (as last started) Shtorm? */
    val shtormActive: Boolean get() = engineKey.startsWith("shtorm")

    /** Is the engine (as last started) Vanya? */
    val vanyaActive: Boolean get() = engineKey.startsWith("vanya")

    /** Voice files the current model speaks with: recordings (.wav) for Shtorm, voice files (.json) for TeraTTS. */
    fun voiceExtension(context: Context) = when (engine(context)) {
        ENGINE_SHTORM -> ".wav"
        ENGINE_VANYA -> VANYA_EXT
        else -> ".json"
    }

    /** The default voice of the chosen model. */
    fun defaultVoiceFor(ext: String) = when (ext) {
        ".wav" -> SHTORM_DEFAULT_VOICE
        VANYA_EXT -> VANYA_DEFAULT_VOICE
        else -> DEFAULT_VOICE_FILE
    }

    /**
     * The voice for the model that runs: the same name in its form (ru_m5.json ↔ ru_m5.wav) if there
     * is one, else the default voice of that model. A mix ("a;b;0.5") is TeraTTS's only.
     */
    fun voiceForEngine(path: String): String {
        if (path.isEmpty()) return path
        val first = path.substringBefore(';')
        val f = File(first)
        val dir = f.parentFile ?: return path
        val stem = f.name.substringBeforeLast('.')
        if (vanyaActive) {
            if (first.endsWith(VANYA_EXT)) return first
            // the male or female voice by the voice asked for
            val female = CharacterVoices.isFemaleVoice(f.name)
            return File(dir, if (female) "vanya_f1$VANYA_EXT" else VANYA_DEFAULT_VOICE).path
        }
        return if (shtormActive) {
            listOf(f.takeIf { it.name.endsWith(".wav") }, File(dir, "$stem.wav"), File(dir, SHTORM_DEFAULT_VOICE))
                .firstOrNull { it != null && it.isFile }?.path ?: first
        } else {
            if (first.endsWith(".json")) return path
            listOf(File(dir, "$stem.json"), File(dir, DEFAULT_VOICE_2_FILE)).firstOrNull { it.isFile }?.path ?: path
        }
    }

    /**
     * Downloads Shtorm (≈215 MB with the 8-bit main graph, ≈440 MB with the full one; checked) and the
     * recordings of TeraTTS's voices for it. Only what is missing; the main graph of the other
     * precision is deleted afterwards.
     */
    suspend fun downloadShtorm(context: Context, onProgress: (Float) -> Unit) = withContext(Dispatchers.IO) {
        val dir = shtormDir(context).apply { mkdirs() }
        val main = shtormMain(shtormPrecision(context))
        val missing = (SHTORM_BASE + main).filter { File(dir, it.name).length() != it.size }
        val total = missing.sumOf { it.size }.coerceAtLeast(1L)
        var done = 0L
        for (f in missing) {
            val target = File(dir, f.name)
            fetchCounting("$SHTORM_URL/${f.name}", target) { n -> onProgress(((done + n).toFloat() / total).coerceIn(0f, 0.97f)) }
            if (target.length() != f.size || sha256(target) != f.sha) {
                target.delete()
                throw java.io.IOException("файл ${f.name} повреждён, попробуйте ещё раз")
            }
            done += f.size
        }
        // the chosen main graph is there: the other one only takes space
        File(dir, (if (main === SHTORM_MAIN_FP32) SHTORM_MAIN_INT8 else SHTORM_MAIN_FP32).name).takeIf { it.exists() }?.delete()
        val voices = voiceDir(context).apply { mkdirs() }
        for (v in SHTORM_VOICES) {
            val target = File(voices, "$v.wav")
            if (target.length() > 1000) continue
            fetchCounting("$SHTORM_URL/$v.wav", target) { }
        }
        onProgress(1f)
    }

    /** Frees the space Shtorm takes (back to TeraTTS); recorded voices stay. */
    fun deleteShtorm(context: Context) {
        setEngine(context, ENGINE_TERA)
        shtormDir(context).deleteRecursively()
        deleteShtormSlow(context)
    }

    private fun sha256(file: File): String {
        val md = java.security.MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buf = ByteArray(1 shl 16)
            while (true) { val r = input.read(buf); if (r < 0) break; md.update(buf, 0, r) }
        }
        return md.digest().joinToString("") { "%02x".format(it) }
    }

    private fun fetchCounting(url: String, target: File, onBytes: (Long) -> Unit) {
        target.parentFile?.mkdirs()
        // a name of its own: two downloads of one file at once no longer take each other's file away
        val part = File(target.path + ".part" + android.os.Process.myTid())
        try {
            URL(url).openConnection().apply {
                connectTimeout = 20_000
                readTimeout = 45_000
            }.getInputStream().use { input ->
                FileOutputStream(part).use { output ->
                    val buf = ByteArray(1 shl 16)
                    var n = 0L
                    var lastReport = 0L
                    while (true) {
                        val r = input.read(buf); if (r < 0) break
                        output.write(buf, 0, r); n += r
                        if (n - lastReport > (1 shl 20)) { lastReport = n; onBytes(n) }
                    }
                }
            }
            if (!part.renameTo(target)) throw java.io.IOException("rename failed: $part")
        } catch (e: Exception) {
            part.delete(); throw e
        }
    }

    // ---- TeraTTS: «учитель» (teacher sampler) and comma replacement ----
    private const val TEACHER_FILE = "sampler_teacher_8step.onnx"
    private const val TEACHER_MARK = "teacher.on"
    private const val TEACHER_SIZE = 256528347L
    private const val TEACHER_SHA = "b38b6334cdc5fa228f260710a41082d52a581b29c1a474f87e2a0f70887258fb"
    private const val TEACHER_URL =
        "https://github.com/9208499-ship-it/teratts-android/releases/download/models-v1/$TEACHER_FILE"
    private const val KEY_COMMA_QUOTES = "comma_quotes"

    private fun teraDir(context: Context) = File(context.filesDir, "$MODEL_VERSION/onnx")

    /** «Замена запятых» for TeraTTS (azimutspb's TeraTTS-GUI): on by default. */
    @Volatile var commaQuotes: Boolean = true
        private set

    fun loadCommaQuotes(context: Context) {
        commaQuotes = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY_COMMA_QUOTES, true)
    }

    fun setCommaQuotes(context: Context, on: Boolean) {
        commaQuotes = on
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean(KEY_COMMA_QUOTES, on).apply()
    }

    fun teacherDownloaded(context: Context) = File(teraDir(context), TEACHER_FILE).length() == TEACHER_SIZE
    fun teacherOn(context: Context) = teacherDownloaded(context) && File(teraDir(context), TEACHER_MARK).exists()

    /** Switches the teacher on (downloading it once, 256 MB, checked) or off; the engine restarts after. */
    suspend fun setTeacher(context: Context, on: Boolean, onProgress: (Float) -> Unit) = PackDownloads.run(teraDir(context)) {
        val dir = teraDir(context)
        val mark = File(dir, TEACHER_MARK)
        if (!on) { mark.delete(); return@run }
        val file = File(dir, TEACHER_FILE)
        if (file.length() != TEACHER_SIZE) {
            fetchCounting(TEACHER_URL, file) { n -> onProgress((n.toFloat() / TEACHER_SIZE).coerceIn(0f, 0.99f)) }
            val sha = sha256(file)
            if (file.length() != TEACHER_SIZE || sha != TEACHER_SHA) {
                file.delete(); throw java.io.IOException("файл «учителя» повреждён, попробуйте ещё раз")
            }
        }
        mark.writeText("1")
        onProgress(1f)
    }

    /** Frees the 256 MB of the teacher. */
    fun deleteTeacher(context: Context) {
        File(teraDir(context), TEACHER_MARK).delete()
        File(teraDir(context), TEACHER_FILE).delete()
    }

    /** Remove Supertonic model directories left by earlier installs. */
    fun cleanupOldVersions(context: Context) {
        engine(context) // drops Supertonic 3's files if it was the chosen model
        listOf("v1", "v2", "v3").forEach { old ->
            val dir = File(context.filesDir, old)
            if (dir.exists()) {
                Log.i(TAG, "Cleaning up legacy model dir: $old")
                dir.deleteRecursively()
            }
        }
    }
}
