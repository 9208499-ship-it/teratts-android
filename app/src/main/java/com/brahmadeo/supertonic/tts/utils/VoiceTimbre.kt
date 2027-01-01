package com.brahmadeo.supertonic.tts.utils

import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.ln
import kotlin.math.log10
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * 3.31: how a voice sounds, in a few numbers for every 20 ms (MFCC): to tell which pieces of a recording are in the
 * voice most of it is in. The cleanest piece alone was a poor choice: an announcer before the book, an interviewer or
 * a jingle is often cleaner than the reader — and the voice made of it was somebody else's; and even in one reader's
 * recording the cleanest piece gave one of the least alike clones (twelve readers, 20 pieces of each, 01.2027).
 * Plain arithmetic, no neural network, no Android: tested on the computer.
 */
class VoiceTimbre(rate: Int) {
    /** One window: 20 ms at the recording's own rate. */
    val win = (rate / 50).coerceAtLeast(1)
    private val frame = win * 2
    private val size = Integer.highestOneBit(maxOf(frame - 1, 1)).shl(1).coerceAtLeast(64)
    private val hamming = FloatArray(frame) { (0.54 - 0.46 * cos(2 * Math.PI * it / (frame - 1).coerceAtLeast(1))).toFloat() }
    private val cosT = FloatArray(size / 2) { cos(2 * Math.PI * it / size).toFloat() }
    private val sinT = FloatArray(size / 2) { sin(2 * Math.PI * it / size).toFloat() }
    private val bank: List<Pair<Int, FloatArray>>
    private val dct = Array(COUNT) { k -> FloatArray(BANDS) { n -> (sqrt(2.0 / BANDS) * cos(Math.PI * (k + 1) * (2 * n + 1) / (2.0 * BANDS))).toFloat() } }
    private val re = FloatArray(size); private val im = FloatArray(size)
    private val last = FloatArray(win); private var had = false; private var before = 0f
    private var out = FloatArray(COUNT * 4096); private var n = 0

    init {
        fun mel(f: Double) = 2595 * log10(1 + f / 700)
        fun hz(m: Double) = 700 * (10.0.pow(m / 2595) - 1)
        val lo = mel(100.0); val hi = mel(minOf(7600.0, rate * 0.475))
        val p = DoubleArray(BANDS + 2) { hz(lo + (hi - lo) * it / (BANDS + 1)) }
        bank = (0 until BANDS).map { b ->
            val w = FloatArray(size / 2 + 1) { i ->
                val f = i.toDouble() * rate / size
                maxOf(0.0, minOf((f - p[b]) / (p[b + 1] - p[b]), (p[b + 2] - f) / (p[b + 2] - p[b + 1]))).toFloat()
            }
            val a = w.indexOfFirst { it > 0f }
            if (a < 0) 0 to FloatArray(0) else a to w.copyOfRange(a, w.indexOfLast { it > 0f } + 1)
        }
    }

    /** The next 20 ms ([x], its first [win] samples): the sound of them and of the 20 ms before. */
    fun add(x: FloatArray) {
        for (i in 0 until size) { re[i] = 0f; im[i] = 0f }
        var prev = before
        for (i in 0 until frame) {
            val v = if (i < win) (if (had) last[i] else 0f) else x[i - win]
            re[i] = (v - 0.97f * prev) * hamming[i]
            if (i == win - 1) before = v
            prev = v
        }
        fft()
        if (out.size < (n + 1) * COUNT) out = out.copyOf(out.size * 2)
        val e = FloatArray(BANDS) { b ->
            val (a, w) = bank[b]
            var s = 0.0
            for (k in w.indices) s += w[k] * (re[a + k] * re[a + k] + im[a + k] * im[a + k]).toDouble()
            ln(s + 1e-8).toFloat()
        }
        for (k in 0 until COUNT) { var s = 0f; for (b in 0 until BANDS) s += dct[k][b] * e[b]; out[n * COUNT + k] = s }
        n++
        System.arraycopy(x, 0, last, 0, win); had = true
    }

    /** [COUNT] numbers for every window, one after another. */
    fun result(): FloatArray = out.copyOf(n * COUNT)

    private fun fft() {
        var j = 0
        for (i in 1 until size) {
            var bit = size shr 1
            while (j and bit != 0) { j = j xor bit; bit = bit shr 1 }
            j = j xor bit
            if (i < j) { val t = re[i]; re[i] = re[j]; re[j] = t }
        }
        var len = 2
        while (len <= size) {
            val half = len / 2; val step = size / len
            var i = 0
            while (i < size) {
                for (k in 0 until half) {
                    val c = cosT[k * step]; val s = -sinT[k * step]
                    val a = i + k; val b = a + half
                    val xr = re[b] * c - im[b] * s; val xi = re[b] * s + im[b] * c
                    re[b] = re[a] - xr; im[b] = im[a] - xi
                    re[a] += xr; im[a] += xi
                }
                i += len
            }
            len *= 2
        }
    }

    /**
     * How far a piece is from the recording's own voice: the recording is cut into 9-second stretches; their middle
     * (the median) is its voice, however many strangers speak in less than half of it.
     */
    class Centre private constructor(private val f: FloatArray, private val speech: BooleanArray,
                                     private val mid: FloatArray, private val spread: FloatArray, private val far: FloatArray) {
        private var strange = Float.MAX_VALUE

        /** 1 — the most typical of the recording, 0 — the least; −1 — another voice, music: far off from all the rest. */
        fun typical(s: Int, e: Int): Float {
            val d = distance(vector(f, speech, s, e) ?: return -1f)
            if (d > strange) return -1f
            return far.count { it > d }.toFloat() / far.size
        }
        private fun distance(v: FloatArray): Float {
            var a = 0.0
            for (k in v.indices) { val x = ((v[k] - mid[k]) / spread[k]).toDouble(); a += x * x }
            return sqrt(a / v.size).toFloat()
        }

        companion object {
            /** Null: too short a recording to tell what is typical of it (about a minute). */
            fun of(f: FloatArray, speech: BooleanArray): Centre? {
                val n = minOf(f.size / COUNT, speech.size)
                val grid = (0 until n - LONG step STEP).mapNotNull { s ->
                    if ((s until s + LONG).count { speech[it] } <= ENOUGH) null else vector(f, speech, s, s + LONG) }
                if (grid.size < MIN_GRID) return null
                fun median(x: FloatArray): Float { val v = x.sortedArray(); return if (v.size % 2 == 1) v[v.size / 2] else (v[v.size / 2 - 1] + v[v.size / 2]) / 2 }
                val mid = FloatArray(COUNT * 2) { k -> median(FloatArray(grid.size) { grid[it][k] }) }
                val spread = FloatArray(COUNT * 2) { k -> median(FloatArray(grid.size) { abs(grid[it][k] - mid[k]) }) * 1.48f + 1e-3f }
                val c = Centre(f, speech, mid, spread, FloatArray(grid.size))
                for (i in grid.indices) c.far[i] = c.distance(grid[i])
                val usual = median(c.far)
                c.strange = usual + 3 * 1.48f * median(FloatArray(grid.size) { abs(c.far[it] - usual) })
                return c
            }

            /** The mean and the spread of each number over the speech of [s, e). */
            private fun vector(f: FloatArray, speech: BooleanArray, s: Int, e: Int): FloatArray? {
                val sum = DoubleArray(COUNT); val sq = DoubleArray(COUNT); var n = 0
                for (i in s until minOf(e, f.size / COUNT, speech.size)) {
                    if (!speech[i]) continue
                    n++
                    for (k in 0 until COUNT) { val v = f[i * COUNT + k].toDouble(); sum[k] += v; sq[k] += v * v }
                }
                if (n < 50) return null
                return FloatArray(COUNT * 2) { k ->
                    if (k < COUNT) (sum[k] / n).toFloat()
                    else { val m = sum[k - COUNT] / n; sqrt(maxOf(0.0, sq[k - COUNT] / n - m * m)).toFloat() }
                }
            }
        }
    }

    companion object {
        const val COUNT = 19
        private const val BANDS = 26
        private const val LONG = 450      // 9 s
        private const val STEP = 150      // every 3 s
        private const val ENOUGH = 150    // at least 3 s of speech in them
        private const val MIN_GRID = 18   // about a minute of speech
    }
}
