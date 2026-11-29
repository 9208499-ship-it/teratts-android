package com.brahmadeo.supertonic.tts.utils

import android.content.Context
import android.net.Uri
import android.util.Log
import com.brahmadeo.supertonic.tts.R
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.math.tanh

/**
 * 1.85: «Звучание» — окраска готового голоса импульсом (свёртка, как конвольвер в ViperFX или `ffmpeg afir`):
 * наушники или динамик звучат «как плеер X». Применяется только к готовому звуку — в плеере (и к заранее
 * подготовленным главам при воспроизведении), в сохраняемых файлах и в системном синтезе для других программ;
 * образец голоса для клонирования не трогается.
 *
 * Варианты: свой WAV пользователя, импульс iRiver (assets/sound/iriver.wav) и рассчитанные по кривым АЧХ
 * (линейно-фазовый КИХ-фильтр по выборке частот). Импульс приводится к одной громкости в полосе речи
 * (250–4000 Гц), «сухой» звук задерживается на пик импульса, чтобы смесь «Сила» не давала гребёнку;
 * мягкий ограничитель не даёт хрипеть.
 */
object SoundColor {
    private const val TAG = "SoundColor"
    private const val PREFS = "TeraSound"

    const val NONE = "none"
    const val IRIVER = "iriver"
    const val WARM = "warm"
    const val SOFT = "soft"
    const val CLEAR = "clear"
    const val SPEAKER = "speaker"
    const val RADIO = "radio"
    const val OWN = "own"

    /** Варианты по порядку в списке (свой — последним, если загружен). */
    val presets = listOf(NONE, IRIVER, WARM, SOFT, CLEAR, SPEAKER, RADIO)

    /** Кривые: частота, Гц → дБ (между точками — по логарифму частоты). */
    private val curves = mapOf(
        WARM to listOf(40.0 to 1.0, 80.0 to 2.5, 160.0 to 3.0, 400.0 to 1.0, 1000.0 to 0.0, 3000.0 to -1.0,
            6000.0 to -2.5, 10000.0 to -4.0, 16000.0 to -5.0),
        SOFT to listOf(40.0 to 0.0, 100.0 to 1.0, 500.0 to 0.0, 1500.0 to 0.0, 2500.0 to -1.5, 3500.0 to -3.5,
            5000.0 to -3.5, 7000.0 to -4.0, 10000.0 to -5.0, 16000.0 to -6.0),
        CLEAR to listOf(40.0 to -12.0, 80.0 to -8.0, 150.0 to -4.0, 300.0 to -1.0, 1000.0 to 0.0, 2000.0 to 3.0,
            3000.0 to 4.5, 4500.0 to 4.0, 7000.0 to 1.5, 10000.0 to 0.0, 16000.0 to -2.0),
        SPEAKER to listOf(40.0 to -18.0, 100.0 to -12.0, 200.0 to -6.0, 400.0 to -1.0, 1000.0 to 0.0, 2000.0 to 2.5,
            4000.0 to 3.0, 8000.0 to 1.0, 16000.0 to -1.0),
        RADIO to listOf(40.0 to -30.0, 150.0 to -20.0, 300.0 to -6.0, 500.0 to 0.0, 1500.0 to 1.5, 2500.0 to 2.0,
            3400.0 to -2.0, 4500.0 to -15.0, 6000.0 to -30.0, 16000.0 to -40.0),
    )

    /** Меняется при любой смене настройки: плеер пересобирает обработку. */
    @Volatile var version = 0
        private set

    private fun p(c: Context) = c.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    fun preset(c: Context): String = p(c).getString("preset", NONE) ?: NONE
    fun setPreset(c: Context, id: String) { p(c).edit().putString("preset", id).apply(); version++ }
    /** Сила, 0…100 %: смесь исходного и обработанного звука. */
    fun strength(c: Context): Int = p(c).getInt("strength", 100)
    fun setStrength(c: Context, v: Int) { p(c).edit().putInt("strength", v.coerceIn(0, 100)).apply(); version++ }
    fun ownFile(c: Context) = File(c.filesDir, "sound/own_ir.wav")
    fun ownName(c: Context): String? = p(c).getString("own_name", null)?.takeIf { ownFile(c).exists() }
    fun choices(c: Context): List<String> = if (ownName(c) != null) presets + OWN else presets

    fun label(c: Context, id: String): String = when (id) {
        IRIVER -> c.getString(R.string.sound_iriver)
        WARM -> c.getString(R.string.sound_warm)
        SOFT -> c.getString(R.string.sound_soft)
        CLEAR -> c.getString(R.string.sound_clear)
        SPEAKER -> c.getString(R.string.sound_speaker)
        RADIO -> c.getString(R.string.sound_radio)
        OWN -> c.getString(R.string.sound_own, ownName(c) ?: "")
        else -> c.getString(R.string.sound_none)
    }

    fun hint(c: Context, id: String): String = when (id) {
        IRIVER -> c.getString(R.string.sound_iriver_hint)
        WARM -> c.getString(R.string.sound_warm_hint)
        SOFT -> c.getString(R.string.sound_soft_hint)
        CLEAR -> c.getString(R.string.sound_clear_hint)
        SPEAKER -> c.getString(R.string.sound_speaker_hint)
        RADIO -> c.getString(R.string.sound_radio_hint)
        OWN -> c.getString(R.string.sound_own_hint)
        else -> ""
    }

    /** Свой импульс: WAV копируется в программу (проверяется, что читается) и сразу выбирается. Имя — для списка. */
    fun importOwn(c: Context, uri: Uri): String {
        val bytes = c.contentResolver.openInputStream(uri)?.use { it.readBytes() } ?: error("файл не открылся")
        if (bytes.size > 8 * 1024 * 1024) error("файл больше 8 МБ — импульс должен быть коротким (до секунды)")
        val (ir, _) = readWav(bytes)
        if (ir.isEmpty() || ir.all { it == 0f }) error("в файле нет звука")
        val f = ownFile(c); f.parentFile?.mkdirs(); f.writeBytes(bytes)
        val name = (c.contentResolver.query(uri, arrayOf(android.provider.OpenableColumns.DISPLAY_NAME), null, null, null)
            ?.use { if (it.moveToFirst()) it.getString(0) else null } ?: "WAV").substringBeforeLast('.')
        p(c).edit().putString("own_name", name).putString("preset", OWN).apply()
        synchronized(cache) { cache.clear() }
        version++
        return name
    }

    // ---------------------------------------------------------------- обработка

    private class Ir(val h: FloatArray, val delay: Int)
    private val cache = HashMap<String, Ir>()

    /** Обработка для потока с частотой [rate] по текущей настройке, или null — без обработки. */
    fun stream(c: Context, rate: Int): Stream? {
        val id = preset(c)
        val mix = strength(c) / 100f
        if (id == NONE || mix <= 0f) return null
        val key = "$id@$rate@${if (id == OWN) ownFile(c).lastModified() else 0}"
        val ir = synchronized(cache) { cache[key] } ?: try {
            build(c, id, rate)?.also { synchronized(cache) { cache[key] = it } }
        } catch (e: Exception) {
            Log.w(TAG, "импульс '$id' не собран: ${e.message}"); null
        } ?: return null
        return Stream(ir.h, ir.delay, mix)
    }

    private fun build(c: Context, id: String, rate: Int): Ir? {
        val h = when (id) {
            IRIVER -> c.assets.open("sound/iriver.wav").use { it.readBytes() }.let { b -> readWav(b).let { (x, r) -> resample(x, r, rate) } }
            OWN -> ownFile(c).takeIf { it.exists() }?.readBytes()?.let { b -> readWav(b).let { (x, r) -> resample(x, r, rate) } } ?: return null
            else -> fir(curves[id] ?: return null, rate)
        }
        if (h.isEmpty()) return null
        normalize(h, rate)
        var peak = 0
        for (i in h.indices) if (abs(h[i]) > abs(h[peak])) peak = i
        Log.i(TAG, "импульс '$id': ${h.size} отсчётов при $rate Гц, задержка $peak")
        return Ir(h, peak)
    }

    /** dB по кривой на частоте f (логарифмическая интерполяция; за краями — крайние значения). */
    private fun db(curve: List<Pair<Double, Double>>, f: Double): Double {
        if (f <= curve.first().first) return curve.first().second
        if (f >= curve.last().first) return curve.last().second
        for (i in 1 until curve.size) {
            val (f1, d1) = curve[i - 1]; val (f2, d2) = curve[i]
            if (f <= f2) return d1 + (d2 - d1) * (ln(f / f1) / ln(f2 / f1))
        }
        return 0.0
    }

    /** Линейно-фазовый КИХ по кривой: выборка частот, обратное ДПФ, окно Ханна. ~21 мс. */
    private fun fir(curve: List<Pair<Double, Double>>, rate: Int): FloatArray {
        var n = (rate * 0.021).toInt() or 1
        n = n.coerceIn(129, 2047)
        val half = n / 2
        val mag = DoubleArray(half + 1) { k -> 10.0.pow(db(curve, k.toDouble() * rate / n) / 20.0) }
        val h = FloatArray(n)
        for (i in 0 until n) {
            val t = (i - half).toDouble()
            var s = mag[0]
            for (k in 1..half) s += 2.0 * mag[k] * cos(2.0 * PI * k * t / n)
            val w = 0.5 - 0.5 * cos(2.0 * PI * i / (n - 1))
            h[i] = (s / n * w).toFloat()
        }
        return h
    }

    /** A-взвешивание (мощность), 1 на 1 кГц: как громкость слышит ухо. */
    private fun aWeight(f: Double): Double {
        val f2 = f * f
        val r = (12194.0 * 12194.0 * f2 * f2) /
            ((f2 + 20.6 * 20.6) * sqrt((f2 + 107.7 * 107.7) * (f2 + 737.9 * 737.9)) * (f2 + 12194.0 * 12194.0))
        return (r / 0.7943).pow(2)
    }

    /**
     * Громкость на слух — как без обработки: средняя мощность АЧХ, взвешенная спектром речи (спад выше
     * 500 Гц) и кривой слуха (A), = 1. На голосах Pocket разница с исходной громкостью — в пределах ±1 дБ
     * (у «Старого радио» до −2 дБ): варианты сравниваются честно, а не «какой громче».
     */
    private fun normalize(h: FloatArray, rate: Int) {
        var sum = 0.0; var wsum = 0.0
        var f = 80.0
        while (f <= min(8000.0, rate * 0.45)) {
            var re = 0.0; var im = 0.0
            val w = 2.0 * PI * f / rate
            for (k in h.indices) { re += h[k] * cos(w * k); im -= h[k] * sin(w * k) }
            val wt = aWeight(f) / (1.0 + (f / 500.0).pow(2))
            sum += wt * (re * re + im * im); wsum += wt
            f *= 1.08
        }
        val g = if (sum > 0) (1.0 / sqrt(sum / wsum)).toFloat() else 1f
        for (i in h.indices) h[i] *= g
    }

    /** Импульс с частотой [from] → [to] (окно-синк; при понижении — с фильтром от наложения). */
    private fun resample(x: FloatArray, from: Int, to: Int): FloatArray {
        if (from == to || x.isEmpty()) return x
        val ratio = to.toDouble() / from
        val cut = min(1.0, ratio)
        val n = max(1, (x.size * ratio).toInt())
        val taps = 16
        val out = FloatArray(n)
        for (i in 0 until n) {
            val pos = i / ratio
            val c0 = pos.toInt()
            var s = 0.0
            for (j in c0 - taps + 1..c0 + taps) {
                if (j < 0 || j >= x.size) continue
                val d = pos - j
                val a = PI * d * cut
                val sinc = if (abs(a) < 1e-9) 1.0 else sin(a) / a
                val w = 0.5 + 0.5 * cos(PI * d / (taps + 1))
                s += x[j] * cut * sinc * w
            }
            out[i] = s.toFloat()
        }
        return out
    }

    /** WAV (PCM 8/16/24/32 бит или float 32, любое число каналов) → моно, частота. Не длиннее секунды. */
    fun readWav(b: ByteArray): Pair<FloatArray, Int> {
        val bb = ByteBuffer.wrap(b).order(ByteOrder.LITTLE_ENDIAN)
        if (b.size < 44 || String(b, 0, 4) != "RIFF" || String(b, 8, 4) != "WAVE") error("это не WAV-файл")
        var pos = 12
        var fmt = 0; var ch = 0; var rate = 0; var bits = 0
        var dataAt = -1; var dataLen = 0
        while (pos + 8 <= b.size) {
            val id = String(b, pos, 4); val len = bb.getInt(pos + 4)
            if (id == "fmt ") {
                fmt = bb.getShort(pos + 8).toInt() and 0xffff
                ch = bb.getShort(pos + 10).toInt(); rate = bb.getInt(pos + 12); bits = bb.getShort(pos + 22).toInt()
                if (fmt == 0xFFFE && len >= 40) fmt = bb.getShort(pos + 32).toInt() and 0xffff   // EXTENSIBLE: подформат
            } else if (id == "data") { dataAt = pos + 8; dataLen = min(len, b.size - dataAt); break }
            pos += 8 + len + (len and 1)
        }
        if (dataAt < 0 || ch <= 0 || rate <= 0) error("в WAV нет звука")
        if (!(fmt == 1 && bits in listOf(8, 16, 24, 32)) && !(fmt == 3 && bits == 32)) error("такой WAV не поддерживается (нужен PCM или float)")
        val bps = bits / 8
        var frames = dataLen / (bps * ch)
        frames = min(frames, rate)                                    // не длиннее 1 секунды
        val out = FloatArray(frames)
        for (i in 0 until frames) {
            var s = 0f
            for (k in 0 until ch) {
                val at = dataAt + (i * ch + k) * bps
                s += when {
                    fmt == 3 -> bb.getFloat(at)
                    bits == 8 -> ((b[at].toInt() and 0xff) - 128) / 128f
                    bits == 16 -> bb.getShort(at) / 32768f
                    bits == 24 -> ((b[at].toInt() and 0xff) or ((b[at + 1].toInt() and 0xff) shl 8) or (b[at + 2].toInt() shl 16)) / 8388608f
                    else -> bb.getInt(at) / 2147483648f
                }
            }
            out[i] = s / ch
        }
        return out to rate
    }

    /**
     * Обработка одного потока звука (16 бит, моно) кусками по порядку: помнит хвост прошлого куска, поэтому
     * на стыках нет щелчков. Короткий импульс — прямая свёртка, длинный — через БПФ.
     */
    class Stream internal constructor(private val h: FloatArray, private val delay: Int, private val mix: Float) {
        private val l = h.size
        private var tail = FloatArray(l - 1)
        private var hf: Pair<Int, Pair<DoubleArray, DoubleArray>>? = null

        fun process(pcm: ByteArray): ByteArray {
            val n = pcm.size / 2
            if (n == 0) return pcm
            val ext = FloatArray(l - 1 + n)
            System.arraycopy(tail, 0, ext, 0, l - 1)
            val inb = ByteBuffer.wrap(pcm).order(ByteOrder.LITTLE_ENDIAN)
            for (i in 0 until n) ext[l - 1 + i] = inb.getShort(i * 2) / 32768f
            val wet = if (l <= 400) direct(ext, n) else viaFft(ext, n)
            val out = ByteArray(n * 2)
            val ob = ByteBuffer.wrap(out).order(ByteOrder.LITTLE_ENDIAN)
            for (i in 0 until n) {
                val dry = ext[l - 1 + i - delay]
                var y = dry * (1f - mix) + wet[i] * mix
                val a = abs(y)
                if (a > 0.9f) y = (if (y > 0) 1f else -1f) * (0.9f + 0.1f * tanh((a - 0.9f) / 0.1f))
                ob.putShort(i * 2, (y * 32767f).toInt().coerceIn(-32768, 32767).toShort())
            }
            System.arraycopy(ext, n, tail, 0, l - 1)
            return out
        }

        private fun direct(ext: FloatArray, n: Int): FloatArray {
            val y = FloatArray(n)
            for (i in 0 until n) {
                var s = 0f
                val base = i + l - 1
                for (k in 0 until l) s += h[k] * ext[base - k]
                y[i] = s
            }
            return y
        }

        private fun viaFft(ext: FloatArray, n: Int): FloatArray {
            var size = 1
            while (size < ext.size + l) size = size shl 1
            val (hr, hi) = hf?.takeIf { it.first == size }?.second ?: run {
                val r = DoubleArray(size); val i = DoubleArray(size)
                for (k in 0 until l) r[k] = h[k].toDouble()
                fft(r, i, false); hf = size to (r to i); r to i
            }
            val xr = DoubleArray(size); val xi = DoubleArray(size)
            for (k in ext.indices) xr[k] = ext[k].toDouble()
            fft(xr, xi, false)
            for (k in 0 until size) {
                val r = xr[k] * hr[k] - xi[k] * hi[k]
                val im = xr[k] * hi[k] + xi[k] * hr[k]
                xr[k] = r; xi[k] = im
            }
            fft(xr, xi, true)
            return FloatArray(n) { (xr[it + l - 1]).toFloat() }
        }
    }

    /** БПФ по основанию 2 на месте; [inverse] — обратное, с делением на размер. */
    private fun fft(re: DoubleArray, im: DoubleArray, inverse: Boolean) {
        val n = re.size
        var j = 0
        for (i in 1 until n) {
            var bit = n shr 1
            while (j and bit != 0) { j = j xor bit; bit = bit shr 1 }
            j = j or bit
            if (i < j) { var t = re[i]; re[i] = re[j]; re[j] = t; t = im[i]; im[i] = im[j]; im[j] = t }
        }
        var len = 2
        while (len <= n) {
            val ang = 2 * PI / len * (if (inverse) 1 else -1)
            val wr = cos(ang); val wi = sin(ang)
            var i = 0
            while (i < n) {
                var cr = 1.0; var ci = 0.0
                for (k in 0 until len / 2) {
                    val ar = re[i + k + len / 2] * cr - im[i + k + len / 2] * ci
                    val ai = re[i + k + len / 2] * ci + im[i + k + len / 2] * cr
                    re[i + k + len / 2] = re[i + k] - ar; im[i + k + len / 2] = im[i + k] - ai
                    re[i + k] += ar; im[i + k] += ai
                    val nr = cr * wr - ci * wi; ci = cr * wi + ci * wr; cr = nr
                }
                i += len
            }
            len = len shl 1
        }
        if (inverse) for (i in 0 until n) { re[i] /= n; im[i] /= n }
    }
}
