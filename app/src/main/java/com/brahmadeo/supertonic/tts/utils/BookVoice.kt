package com.brahmadeo.supertonic.tts.utils

import android.content.Context
import org.json.JSONObject
import java.io.File

/**
 * 2.41 (as Voice Dream): each book keeps its own voice and pace. A book opened the first time takes the ones
 * set now and keeps them; a voice or pace changed while reading it is kept for it; opening it again brings
 * them back (a novel slow in one voice, a textbook fast in another — nothing to set again on switching).
 * A mix of two voices is not kept (only the pace then).
 */
object BookVoice {
    private const val PREFS = "BookVoice"

    class Choice(val voice: String?, val speed: Float)

    private fun p(c: Context) = c.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun get(c: Context, book: String): Choice? {
        if (book.isEmpty()) return null
        val s = p(c).getString(book, null) ?: return null
        return try {
            val o = JSONObject(s)
            Choice(o.optString("v").takeIf { it.isNotEmpty() }, o.optDouble("s", 1.0).toFloat())
        } catch (e: Exception) { null }
    }

    /** [voicePath] — the player's style path («a;b;mix» — a mix: its voice is not kept). */
    fun save(c: Context, book: String, voicePath: String, speed: Float) {
        if (book.isEmpty()) return
        val voice = if (voicePath.isEmpty() || voicePath.contains(';')) get(c, book)?.voice else File(voicePath).name
        val o = JSONObject().put("s", speed.toDouble())
        if (!voice.isNullOrEmpty()) o.put("v", voice)
        p(c).edit().putString(book, o.toString()).apply()
    }
}
