package com.brahmadeo.supertonic.tts.utils

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * 1.87: «Сделать вариант» голоса Pocket — новый голос из образца-записи другого.
 *
 * Pocket копирует тембр с образца, поэтому достаточно один раз изменить сам образец, и чтение
 * новым голосом ничего не стоит. Две ручки, независимо:
 *  - высота голоса (основной тон), в полутонах;
 *  - «размер» голосового тракта (форманты), множитель: > 1 — моложе / женственнее, < 1 — старше / басовитее.
 *
 * Как: запись пересэмплируется на множитель формант (форманты, тон и длина меняются вместе), потом
 * TD-PSOLA возвращает длину и ставит нужный тон: зёрна по два периода основного тона (окно Ханна)
 * переносятся с другим шагом. Тон ищется по YIN. Без нейросетей, доли секунды на 10 с записи.
 */
object VoiceVariant {
    class Preset(val id: String, val semitones: Float, val formant: Float)

    // Pocket follows the sample's timbre (formants) much more than its pitch: pitch alone (+10) left
    // its voice where it was, timbre +18% raised it a little, both (+12, ×1.2) — 101 → 154 Hz (test stand)
    val PRESETS = listOf(
        Preset("female", 10f, 1.20f),    // женский из мужского
        Preset("male", -9f, 0.85f),      // мужской из женского
        Preset("teen", 5f, 1.12f),       // подросток
        Preset("old", -3f, 0.93f),       // пожилой
        Preset("deep", -5f, 0.92f),      // ниже, басовитее
    )

    /** A voice sample as the app writes it (16-bit PCM WAV): samples and rate. */
    fun readWav(bytes: ByteArray): Pair<FloatArray, Int> {
        val b = java.nio.ByteBuffer.wrap(bytes).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        var pos = 12
        var rate = 24000
        var channels = 1
        var bits = 16
        var data = FloatArray(0)
        while (pos + 8 <= b.limit()) {
            val id = String(ByteArray(4) { b.get(pos + it) }, Charsets.US_ASCII)
            val len = b.getInt(pos + 4)
            if (id == "fmt ") { channels = b.getShort(pos + 10).toInt(); rate = b.getInt(pos + 12); bits = b.getShort(pos + 22).toInt() }
            if (id == "data") {
                require(bits == 16) { "только 16-битные WAV" }
                val avail = minOf(len, b.limit() - pos - 8)
                val frames = avail / 2 / channels.coerceAtLeast(1)
                data = FloatArray(frames) { i ->
                    var a = 0f
                    for (c in 0 until channels) a += b.getShort(pos + 8 + (i * channels + c) * 2) / 32768f
                    a / channels
                }
                break
            }
            pos += 8 + len + (len and 1)
        }
        return data to rate
    }

    /** [x] at [rate] → the same speech with its pitch moved by [semitones] and its formants by [formant]. */
    fun make(x: FloatArray, rate: Int, semitones: Float, formant: Float): FloatArray {
        if (x.size < rate / 10) return x.copyOf()
        val f = formant.coerceIn(0.7f, 1.4f)
        val p = 2.0.pow(semitones.coerceIn(-12f, 12f) / 12.0).toFloat()
        if (abs(f - 1f) < 1e-3f && abs(p - 1f) < 1e-3f) return x.copyOf()
        // 1) formants (and with them pitch and length) by f
        val y = if (abs(f - 1f) < 1e-3f) x else resample(x, f)
        // 2) PSOLA: pitch by p / f (it went up by f already), length back by f
        val out = psola(y, rate, p / f, f)
        // the same loudness as the source (rms of its voiced part)
        val g = rms(x) / max(rms(out), 1e-6f)
        var peak = 0f
        for (i in out.indices) { out[i] *= g; peak = max(peak, abs(out[i])) }
        if (peak > 0.98f) for (i in out.indices) out[i] *= 0.98f / peak
        return out
    }

    private fun rms(x: FloatArray): Float {
        var s = 0.0
        for (v in x) s += v * v.toDouble()
        return sqrt(s / max(1, x.size)).toFloat()
    }

    /** Read [x] faster by [r] (r > 1: shorter, higher), band-limited (windowed sinc). */
    internal fun resample(x: FloatArray, r: Float): FloatArray {
        val n = (x.size / r).toInt()
        val cutoff = min(1.0, 1.0 / r) * 0.95
        val half = 16
        val span = Math.ceil(half / cutoff).toInt()
        return FloatArray(n) { i ->
            val t = i * r.toDouble()
            val c = floor(t).toInt()
            var acc = 0.0
            var norm = 0.0
            for (k in (c - span + 1)..(c + span)) {
                val a = (t - k) * cutoff
                if (abs(a) >= half) continue
                val s = if (abs(a) < 1e-9) 1.0 else sin(PI * a) / (PI * a)
                val h = s * (0.5 + 0.5 * cos(PI * a / half))
                norm += h
                if (k >= 0 && k < x.size) acc += x[k] * h
            }
            if (norm > 1e-9) (acc / norm).toFloat() else 0f
        }
    }

    /** Pitch (Hz) every [hop] samples by YIN; 0 — unvoiced. */
    internal fun pitch(x: FloatArray, rate: Int, hop: Int): FloatArray {
        val minLag = rate / 500
        val maxLag = rate / 60
        val w = maxLag + rate / 50
        val frames = max(1, (x.size - w) / hop + 1)
        val out = FloatArray(frames)
        val d = FloatArray(maxLag + 1)
        for (fi in 0 until frames) {
            val s = fi * hop
            if (s + w + maxLag > x.size) break
            var energy = 0.0
            for (i in 0 until w) energy += x[s + i] * x[s + i].toDouble()
            if (energy / w < 1e-6) continue
            for (lag in 1..maxLag) {
                var acc = 0f
                for (i in 0 until w) { val v = x[s + i] - x[s + i + lag]; acc += v * v }
                d[lag] = acc
            }
            // cumulative mean normalised difference
            var run = 0f
            var best = -1
            for (lag in 1..maxLag) {
                run += d[lag]
                val c = if (run > 0) d[lag] * lag / run else 1f
                d[lag] = c
            }
            for (lag in minLag..maxLag) {
                if (d[lag] < 0.15f) {
                    var l = lag
                    while (l + 1 <= maxLag && d[l + 1] < d[l]) l++
                    best = l; break
                }
            }
            if (best > 0) out[fi] = rate.toFloat() / best
        }
        // lone voiced/unvoiced frames out (octave errors and clicks)
        for (i in 1 until out.size - 1) {
            if (out[i] > 0 && out[i - 1] == 0f && out[i + 1] == 0f) out[i] = 0f
            if (out[i] > 0 && out[i - 1] > 0 && out[i + 1] > 0) {
                val m = (out[i - 1] + out[i + 1]) / 2
                if (out[i] > m * 1.7f || out[i] < m / 1.7f) out[i] = m
            }
        }
        return out
    }

    /** TD-PSOLA: pitch by [pf], length by [tf] (> 1 — longer). */
    internal fun psola(y: FloatArray, rate: Int, pf: Float, tf: Float): FloatArray {
        val hop = rate / 200
        val f0 = pitch(y, rate, hop)
        fun f0At(t: Int): Float = f0[min(f0.size - 1, max(0, t / hop))]
        val unvoicedStep = rate / 100
        // analysis marks: one per period, on the period's biggest swing
        val marks = ArrayList<Int>()
        var t = 0
        while (t < y.size) {
            val f = f0At(t)
            val period = if (f > 0) (rate / f).roundToInt() else unvoicedStep
            var m = t
            if (f > 0) {
                var best = 0f
                for (i in t until min(y.size, t + period)) if (abs(y[i]) > best) { best = abs(y[i]); m = i }
            }
            marks.add(m)
            t = max(m + 1, if (f > 0) m + period else t + period)
        }
        if (marks.size < 2) return y.copyOf()
        val outLen = (y.size * tf).toInt()
        val out = FloatArray(outLen)
        val wsum = FloatArray(outLen)
        var ts = 0f
        var k = 0
        while (ts < outLen) {
            val ta = (ts / tf).toInt()
            while (k + 1 < marks.size && abs(marks[k + 1] - ta) <= abs(marks[k] - ta)) k++
            val m = marks[k]
            val f = f0At(m)
            val voiced = f > 0
            val period = if (voiced) rate / f else unvoicedStep.toFloat()
            val half = period.roundToInt().coerceAtLeast(2)
            val c = ts.roundToInt()
            for (i in -half until half) {
                val src = m + i
                val dst = c + i
                if (src < 0 || src >= y.size || dst < 0 || dst >= outLen) continue
                val w = (0.5 + 0.5 * cos(PI * i / half)).toFloat()
                out[dst] += y[src] * w
                wsum[dst] += w
            }
            ts += if (voiced) period / pf else period
        }
        for (i in out.indices) if (wsum[i] > 1e-3f) out[i] /= max(wsum[i], 0.5f)
        return out
    }
}
