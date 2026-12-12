package com.brahmadeo.supertonic.tts.utils

/**
 * 2.08: PCM 16-bit mono from one rate to another, piece by piece (a stream decoded buffer by buffer).
 * Windowed sinc, polyphase: the filter for every phase is worked out once. Output sample n lies at
 * input time n·from/to; before the first input sample there is silence, so output 0 = input 0.
 * Used for server chapters in Opus (always 48 kHz) played at the engine's 44.1 kHz.
 */
class PcmResampler(from: Int, to: Int) {
    private val up: Int
    private val down: Int
    private val span: Int
    private val table: Array<FloatArray>

    init {
        var a = from; var b = to
        while (b != 0) { val t = a % b; a = b; b = t }
        up = to / a; down = from / a
        val cutoff = minOf(1.0, to.toDouble() / from) * 0.95
        val half = 16
        span = Math.ceil(half / cutoff).toInt()
        table = Array(up) { p ->
            val h = DoubleArray(2 * span) { j ->
                val arg = ((span - 1 - j) + p.toDouble() / up) * cutoff
                if (Math.abs(arg) >= half) 0.0 else {
                    val sinc = if (Math.abs(arg) < 1e-9) 1.0 else Math.sin(Math.PI * arg) / (Math.PI * arg)
                    sinc * (0.5 + 0.5 * Math.cos(Math.PI * arg / half))
                }
            }
            val norm = h.sum().takeIf { Math.abs(it) > 1e-9 } ?: 1.0
            FloatArray(h.size) { (h[it] / norm).toFloat() }
        }
    }

    private var buf = FloatArray(1 shl 14)
    private var base = 0L        // the input index of buf[0]
    private var len = 0          // input samples held
    private var n = 0L           // the next output sample

    /** Gives the output that [pcm] makes possible; [end]: nothing comes after it (the rest is let out). */
    fun push(pcm: ByteArray, size: Int = pcm.size, end: Boolean = false): ByteArray {
        val add = size / 2
        if (len + add > buf.size) buf = buf.copyOf(maxOf(buf.size * 2, len + add))
        for (i in 0 until add) buf[len + i] = ((pcm[2 * i].toInt() and 0xff) or (pcm[2 * i + 1].toInt() shl 8)).toShort().toFloat()
        len += add
        val have = base + len                      // input samples seen so far
        val out = java.io.ByteArrayOutputStream()
        while (true) {
            val pos = n * down
            val c = pos / up
            if (end) { if (c >= have) break } else if (c + span > have - 1) break
            val h = table[(pos % up).toInt()]
            var acc = 0f
            val k0 = c - span + 1
            for (j in h.indices) {
                val k = k0 + j - base
                if (k >= 0 && k < len) acc += buf[k.toInt()] * h[j]
            }
            val v = Math.round(acc).coerceIn(-32768, 32767)
            out.write(v and 0xff); out.write((v shr 8) and 0xff)
            n++
        }
        // what no later output needs any more
        val keepFrom = (n * down / up) - span + 1
        val drop = (keepFrom - base).coerceIn(0L, len.toLong()).toInt()
        if (drop > 0) {
            System.arraycopy(buf, drop, buf, 0, len - drop)
            len -= drop; base += drop
        }
        return out.toByteArray()
    }
}
