package com.brahmadeo.supertonic.tts.utils

import kotlin.math.ceil

/** Index the chapter once. Playback updates should not copy the remaining phrases. */
internal class ListeningProgress(sentences: List<String>) {
    private val offsets = LongArray(sentences.size + 1).apply {
        for (i in sentences.indices) this[i + 1] = this[i] + sentences[i].length
    }

    data class Position(val fraction: Float, val seconds: Int, val approximate: Boolean)

    fun at(index: Int, spoken: Float, speed: Float, timedSeconds: Int = -1, otherChars: Int = -1): Position {
        val i = index.coerceIn(0, offsets.lastIndex)
        val part = if (spoken.isFinite()) spoken.coerceIn(0f, 1f).toDouble() else 0.0
        val heard = offsets[i] + part * (offsets[minOf(i + 1, offsets.lastIndex)] - offsets[i])
        val total = offsets.last()
        val fraction = if (total == 0L) 0f else (heard / total).toFloat()
        if (timedSeconds >= 0) return Position(fraction, timedSeconds, false)
        val left = if (otherChars >= 0) otherChars.toDouble() else total - heard
        val pace = if (speed.isFinite() && speed > 0f) speed else 1f
        return Position(fraction, ceil(left / (14.0 * pace)).toInt(), true)
    }
}
