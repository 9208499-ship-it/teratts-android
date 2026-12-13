package com.brahmadeo.supertonic.tts.utils

import android.content.Context

/**
 * 2.09: stepping through the reading by time (⏪ ⏩, the headphones' and the lock screen's buttons) —
 * as audiobook players do, 30 seconds by default (10/15/30/60). The voice starts at a phrase, so the step
 * goes to the phrase that begins about that long before / after; phrase lengths are told by their
 * characters at the reading's pace. null: the step leaves the chapter (the next / the one before).
 */
object SkipStep {
    private const val PREFS = "SupertonicPrefs"
    private const val KEY = "skip_seconds"
    val CHOICES = listOf(10, 15, 30, 60)
    private const val CHARS_PER_SECOND = 14f

    fun seconds(c: Context) = c.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getInt(KEY, 30)
    fun setSeconds(c: Context, s: Int) { c.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putInt(KEY, s).apply() }

    private fun dur(s: String, speed: Float) = s.length / (CHARS_PER_SECOND * speed.coerceAtLeast(0.3f))

    /** [times]: the phrases' real lengths at speed 1 (PhraseTimes — a chapter played from its file), if known. */
    fun byTime(sentences: List<String>, index: Int, d: Int, sec: Int, speed: Float, times: FloatArray? = null): Int? {
        val n = sentences.size
        if (n == 0) return null
        val at = index.coerceIn(0, n - 1)
        val t = times?.takeIf { it.size == n }
        fun len(i: Int) = if (t != null) t[i] / speed.coerceAtLeast(0.3f) else dur(sentences[i], speed)
        var acc = 0f
        var i = at
        if (d < 0) {
            if (at == 0) return null
            while (i > 0 && acc < sec) { i--; acc += len(i) }
            return i
        }
        while (i < n && acc < sec) { acc += len(i); i++ }
        return if (i >= n) null else i
    }

    /** A chapter entered from its end by a step back in time: about [sec] seconds before its end. */
    fun fromEnd(sentences: List<String>, sec: Int, speed: Float): Int {
        var i = sentences.size
        var acc = 0f
        while (i > 0 && acc < sec) { i--; acc += dur(sentences[i], speed) }
        return i.coerceAtLeast(0)
    }

    /** A chapter entered from its end by a paragraph back: where its last paragraph begins. */
    fun lastParagraph(text: String, sentences: List<String>): Int {
        if (sentences.isEmpty()) return 0
        val last = text.trimEnd().removeSuffix(".").trimEnd().split('\n').lastOrNull { it.isNotBlank() }?.trim()?.length ?: 0
        var i = sentences.size
        var acc = 0
        while (i > 0 && acc < last * 0.9) { i--; acc += sentences[i].length + 1 }
        return i.coerceIn(0, sentences.size - 1)
    }
}
