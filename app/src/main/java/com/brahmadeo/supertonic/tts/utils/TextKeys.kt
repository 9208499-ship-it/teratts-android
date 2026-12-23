package com.brahmadeo.supertonic.tts.utils

import android.content.Context
import java.io.File
import java.util.concurrent.ConcurrentHashMap

/**
 * A chapter's key by its text: the audio made beforehand, the roles, the footnotes and the stresses chosen by
 * the reader are kept under it. 3.9: WordFixer no longer takes real hyphens out («из-за» was made «изза»), so
 * almost every chapter's text came out different and all of that would have been lost. A text that differs from
 * the old one only by this keeps the old one's key (files/text_keys.tsv: new key → old key).
 */
object TextKeys {
    private const val FILE = "text_keys.tsv"
    private val old = ConcurrentHashMap<String, String>()

    private fun plain(text: String) = Integer.toHexString(text.hashCode()) + "_" + text.length

    /** At the app's start (TeraApp): before anything asks for a key. */
    fun load(context: Context) {
        try {
            val f = File(context.filesDir, FILE)
            if (f.isFile) f.forEachLine { l ->
                val p = l.split('\t')
                if (p.size == 2 && p[0].isNotEmpty() && p[1].isNotEmpty()) old[p[0]] = p[1]
            }
        } catch (_: Exception) { }
    }

    fun of(text: String): String { val k = plain(text); return old[k] ?: k }

    /** The chapter as it is kept: with no footnote marks (EpubNotes), alone and with the player's ending « .». */
    private fun forms(text: String): List<String> {
        val t = text.replace("\u0001", "").trim()
        return if (t.endsWith(" .")) listOf(t, t.removeSuffix(" .")) else listOf(t, "$t .")
    }

    fun has(text: String) = old.containsKey(plain(forms(text)[0]))

    /** [new] is the chapter that was [before] until 3.9. */
    @Synchronized fun same(context: Context, new: String, before: String) {
        val lines = StringBuilder()
        for ((n, o) in forms(new).map(::plain).zip(forms(before).map(::plain))) {
            if (n == o || old.containsKey(n)) continue
            old[n] = o
            lines.append(n).append('\t').append(o).append('\n')
        }
        if (lines.isNotEmpty()) try { File(context.filesDir, FILE).appendText(lines.toString()) } catch (_: Exception) { }
    }
}
