package com.brahmadeo.supertonic.tts.utils

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

class ShakeMeterTest {
    private val g = 9.81f

    /** Two seconds lying still, then [ms] of what [f] gives (seconds → x, y, z), every 20 ms. */
    private fun shaken(level: Float, ms: Int, f: (Float) -> Triple<Float, Float, Float>): Boolean {
        val m = ShakeMeter(level)
        var t = 0L
        while (t < 2_000L) { assertFalse(m.feed(t, 0f, 0f, g)); t += 20 }
        val from = t
        while (t < from + ms) {
            val (x, y, z) = f((t - from) / 1000f)
            if (m.feed(t, x, y, z)) return true
            t += 20
        }
        return false
    }

    private fun wave(a: Float, hz: Float, s: Float) = a * sin(2 * PI.toFloat() * hz * s)

    @Test fun lightSidewaysMovementIsEnough() {
        assertTrue(shaken(ShakeMeter.LIGHT, 1000) { s -> Triple(wave(5f, 3f, s), 0f, g) })
        assertTrue(shaken(ShakeMeter.LIGHT, 1000) { s -> Triple(0f, 0f, g + wave(5f, 3f, s)) })
        assertFalse(shaken(ShakeMeter.MEDIUM, 1000) { s -> Triple(wave(5f, 3f, s), 0f, g) })
    }

    @Test fun mediumAndStrong() {
        assertTrue(shaken(ShakeMeter.MEDIUM, 1000) { s -> Triple(wave(12f, 3f, s), 0f, g) })
        assertFalse(shaken(ShakeMeter.STRONG, 1000) { s -> Triple(wave(12f, 3f, s), 0f, g) })
        assertTrue(shaken(ShakeMeter.STRONG, 1000) { s -> Triple(wave(20f, 3f, s), 0f, g) })
    }

    @Test fun lyingStillAndOneJoltDoNotCount() {
        assertFalse(shaken(ShakeMeter.LIGHT, 5000) { s -> Triple(wave(0.4f, 6f, s), 0f, g) })
        // the bed pushed once: 80 ms
        assertFalse(shaken(ShakeMeter.LIGHT, 3000) { s -> Triple(0f, 0f, if (s < 0.08f) g + 8f else g) })
    }

    @Test fun turnedOverIsNotAShake() {
        for (seconds in listOf(0.3f, 0.5f, 1f, 2f)) {
            val turn = { s: Float -> val a = PI.toFloat() * (s / seconds).coerceAtMost(1f); Triple(g * sin(a), 0f, g * cos(a)) }
            assertFalse(shaken(ShakeMeter.MEDIUM, 3000, turn))
            assertFalse(shaken(ShakeMeter.STRONG, 3000, turn))
        }
    }
}
