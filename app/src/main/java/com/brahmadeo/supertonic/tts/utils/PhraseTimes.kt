package com.brahmadeo.supertonic.tts.utils

/**
 * 2.26: how long each phrase of the chapter being played sounds — known exactly for a chapter made
 * beforehand (its file holds where each phrase begins), at speed 1. The time steps (⏪ ⏩, the headphones'
 * buttons) and the time left in the chapter use it instead of the estimate from the phrases' letters
 * (a phrase with a long number: 6.6 s heard, 2 s estimated). Kept until another chapter is played.
 */
object PhraseTimes {
    class Entry(val text: String, val sec: FloatArray)

    val now = androidx.compose.runtime.mutableStateOf<Entry?>(null)

    /** The chapter [text] starts playing — from its file ([index]), or voiced live (null: not known). */
    fun set(text: String, index: BookPrep.Index?) {
        if (index == null) { if (now.value != null) now.value = null; return }
        val rate = index.pcmRate.toFloat().coerceAtLeast(1f)
        val st = index.starts
        now.value = Entry(text, FloatArray((st.size - 1).coerceAtLeast(0)) { i -> ((st[i + 1] - st[i]).coerceAtLeast(0L)) / rate })
    }

    /** The phrases' lengths in seconds (speed 1) if [text] is the chapter they were taken for. */
    fun of(text: String): FloatArray? = now.value?.takeIf { it.text == text }?.sec

    /** Seconds (speed 1) from phrase [from] to the chapter's end, or null if not known. */
    fun left(text: String, from: Int): Float? {
        val s = of(text) ?: return null
        var t = 0f
        for (i in from.coerceAtLeast(0) until s.size) t += s[i]
        return t
    }
}
