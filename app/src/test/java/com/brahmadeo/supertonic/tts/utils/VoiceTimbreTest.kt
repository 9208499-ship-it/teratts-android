package com.brahmadeo.supertonic.tts.utils

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Random
import kotlin.math.PI
import kotlin.math.exp
import kotlin.math.sin

/** 3.31: the voice most of a recording is in is chosen, not the cleanest stranger in it. */
class VoiceTimbreTest {
    private val rate = 16000
    private val rnd = Random(7)

    /** [sec] of "speech": syllables and pauses, harmonics of [f0] under two formants, over [noise]. */
    private fun voice(sec: Int, f0: Double, f1: Double, f2: Double, noise: Double): FloatArray {
        val x = FloatArray(sec * rate)
        for (i in x.indices) x[i] = (rnd.nextGaussian() * noise).toFloat()
        var t = 0.0
        while (t < sec - 0.6) {
            val len = 0.15 + rnd.nextDouble() * 0.2; val p = f0 * (0.9 + rnd.nextDouble() * 0.2); val s = 0.85 + rnd.nextDouble() * 0.3
            for (i in (t * rate).toInt() until ((t + len) * rate).toInt()) {
                var v = 0.0; var h = 1
                while (h * p < 6000) {
                    val f = h * p
                    val a = exp(-((f - f1 * s) / 180) * ((f - f1 * s) / 180)) + 0.5 * exp(-((f - f2 * s) / 260) * ((f - f2 * s) / 260)) + 0.01
                    v += a * sin(2 * PI * f * i / rate); h++
                }
                x[i] += (v * 0.08).toFloat()
            }
            t += len + if (rnd.nextInt(8) == 0) 0.4 else 0.06
        }
        return x
    }

    private fun scan(x: FloatArray): Triple<FloatArray, FloatArray, FloatArray> {
        val t = VoiceTimbre(rate); val n = x.size / t.win
        val w = FloatArray(n); val pk = FloatArray(n)
        for (i in 0 until n) {
            val c = x.copyOfRange(i * t.win, (i + 1) * t.win); t.add(c)
            w[i] = kotlin.math.sqrt(c.sumOf { (it * it).toDouble() } / c.size).toFloat(); pk[i] = c.maxOf { kotlin.math.abs(it) }
        }
        return Triple(w, pk, t.result())
    }

    @Test fun theReaderNotTheAnnouncer() {
        val (w, pk, f) = scan(voice(25, 210.0, 750.0, 2300.0, 0.0002) + voice(110, 110.0, 480.0, 1300.0, 0.004))
        assertTrue("the cleanest is the announcer", VoicePrep.candidates(w, pk).first().startSec < 25f)
        val best = VoicePrep.candidates(w, pk, f).take(3)
        assertTrue(best.joinToString { it.startSec.toString() }, best.all { it.startSec >= 25f })
    }

    @Test fun aShortRecordingAsBefore() {
        val (w, pk, f) = scan(voice(30, 110.0, 480.0, 1300.0, 0.002))
        assertEquals(VoicePrep.candidates(w, pk).map { it.s }, VoicePrep.candidates(w, pk, f).map { it.s })
    }
}
