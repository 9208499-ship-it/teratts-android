package com.brahmadeo.supertonic.tts.utils

import kotlin.math.exp
import kotlin.math.sqrt

/**
 * 3.8: how hard the phone is moved. Gravity is followed slowly and taken away as a direction, so a movement
 * to any side counts in full. Before, only the LENGTH of the whole acceleration was compared with gravity's:
 * a sideways movement of 9 m/s² added 3.5 to it, and even «Слегка» asked for a really hard shake.
 *
 * A shake: three moments above [threshold] (m/s²) within a second. «Слегка» — any movement of the phone;
 * the harder ones also have to go back and forth: a phone quickly picked up or turned over is not a shake.
 */
class ShakeMeter(var threshold: Float) {
    private var gx = 0f; private var gy = 0f; private var gz = 0f
    private var last = -1L
    private val peaks = ArrayDeque<Long>()
    private var px = 0f; private var py = 0f; private var pz = 0f    // the way the last of them went

    /** A sample at [t] ms; true — this is a shake. */
    fun feed(t: Long, x: Float, y: Float, z: Float): Boolean {
        if (last < 0L || t - last > 1_000L || t < last) {
            gx = x; gy = y; gz = z; last = t; peaks.clear()
            return false
        }
        val k = 1f - exp(-(t - last) / GRAVITY_MS)
        last = t
        gx += (x - gx) * k; gy += (y - gy) * k; gz += (z - gz) * k
        val dx = x - gx; val dy = y - gy; val dz = z - gz
        if (sqrt(dx * dx + dy * dy + dz * dz) < threshold) return false
        while (peaks.isNotEmpty() && peaks.first() < t - 1_000L) peaks.removeFirst()
        val next = peaks.isEmpty() || if (threshold < MEDIUM) t - peaks.last() > 120L
            else t - peaks.last() > 40L && dx * px + dy * py + dz * pz < 0f
        if (next) { peaks.addLast(t); px = dx; py = dy; pz = dz }
        if (peaks.size < 3) return false
        peaks.clear()
        return true
    }

    companion object {
        private const val GRAVITY_MS = 250f
        const val LIGHT = 2.5f
        const val MEDIUM = 7f
        const val STRONG = 13f
        fun level(sens: Int) = when (sens) { 0 -> LIGHT; 2 -> STRONG; else -> MEDIUM }
    }
}
