package com.brahmadeo.supertonic.tts.utils

import android.content.Context
import java.io.File

/**
 * 3.9: WordFixer no longer takes real hyphens out («из-за» was made «изза»), and the text of almost every chapter
 * comes out a little different. The audio made beforehand, the lines given to a character, the stresses chosen by
 * the reader and the quotes are found by the chapter's text — so the books that already had any of these when 3.9
 * came keep the text as it was; all others are put right at once. A book kept only for its audio is put right
 * when that audio is gone.
 */
object OldHyphens {
    private const val PREFS = "OldHyphens"
    private const val AUDIO = "audio"
    private const val OWN = "own"
    private const val DONE = "done"

    private fun p(c: Context) = c.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    private fun hasAudio(c: Context, book: String) = try {
        BookPrep.bookDir(c, book).list()?.any { it.endsWith(".json") } == true
    } catch (_: Exception) { false }

    /** Once, at the first start of 3.9 (TeraApp), before any book is opened. */
    fun mark(c: Context) {
        val p = p(c)
        if (p.getBoolean(DONE, false)) return
        try {
            val books = File(c.filesDir, "ebooks").list()?.filter { it.startsWith("book_") } ?: emptyList()
            val quoted = if (books.isEmpty()) emptySet() else Quotes.archive(c).map { it.book }.toSet()
            val queued = if (books.isEmpty()) emptySet() else RemotePrep.savedQueue(c).map { File(it.first).name }.toSet()
            // (a stress «only here» does not say which book it is of: any book begun may be it)
            val stresses = books.isNotEmpty() && StressHere.has(c)
            val own = books.filter { b ->
                b in quoted || SpeakerOverrides.all(c, b).isNotEmpty() || stresses && BookPositions.get(c, b) != null
            }
            val audio = books.filter { it !in own && (it in queued || hasAudio(c, it)) }
            p.edit().putStringSet(OWN, own.toSet()).putStringSet(AUDIO, audio.toSet()).putBoolean(DONE, true).commit()
        } catch (e: Exception) { android.util.Log.w("OldHyphens", "mark: ${e.message}") }
    }

    /** Does [book] (its file's name) keep its text as it was before 3.9? */
    fun has(c: Context, book: String): Boolean {
        val p = p(c)
        if (p.getStringSet(OWN, null)?.contains(book) == true) return true
        if (p.getStringSet(AUDIO, null)?.contains(book) != true) return false
        return hasAudio(c, book) || RemotePrep.savedQueue(c).any { File(it.first).name == book }
    }
}
