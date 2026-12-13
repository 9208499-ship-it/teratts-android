package com.brahmadeo.supertonic.tts.utils

import androidx.compose.runtime.mutableStateOf
import kotlin.math.ceil
import kotlin.math.roundToLong

/** Sample positions of a prepared chapter, at its original speed. */
class PhraseTimes(private val starts: LongArray, val rate: Int) {
    data class Point(val phrase: Int, val sample: Long)
    data class Remaining(val text: String, val seconds: Int)

    val end: Long get() = starts.last()
    val duration: Double get() = end.toDouble() / rate

    fun startOf(phrase: Int): Long = starts[phrase]

    /** Positive seconds count from the start; negative seconds count from the end. */
    fun pointAt(seconds: Double): Point {
        val fromStart = if (seconds < 0) duration + seconds else seconds
        val sample = (fromStart * rate).roundToLong().coerceIn(0, (end - 1).coerceAtLeast(0))
        var lo = 0
        var hi = starts.lastIndex
        while (lo + 1 < hi) {
            val middle = (lo + hi) ushr 1
            if (starts[middle] <= sample) lo = middle else hi = middle
        }
        return Point(lo, sample)
    }

    fun heardSample(start: Long, playedFrames: Long, speed: Float): Long =
        (start + (playedFrames.coerceAtLeast(0) * speed.toDouble()).roundToLong()).coerceAtMost(end)

    fun left(sample: Long, speed: Float): Int =
        ceil((end - sample).coerceAtLeast(0) / (rate * speed.toDouble())).toInt()

    companion object {
        val remaining = mutableStateOf<Remaining?>(null)
    }
}
