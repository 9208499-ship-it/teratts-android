package com.brahmadeo.supertonic.tts.utils

import android.content.Context
import java.io.File

/**
 * 3.9: WordFixer no longer takes real hyphens out («из-за» was made «изза»), and the text of almost every chapter
 * comes out a little different. The audio made beforehand, the lines given to a character, the stresses chosen by
 * the reader and the quotes are found by the chapter's text — so the books that already had any of these when 3.9
 * came keep the text as it was; all others are put right at once. A book kept only for its audio is put right
 * when that audio is gone (once and for good: audio made after that is for the new text).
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
            val queued = if (books.isEmpty()) emptySet() else RemotePrep.savedQueue(c).map { File(it.first).name }.toSet()
            val own = if (books.isEmpty()) emptyList() else readersOwn(c).let { mine -> books.filter(mine) }
            val audio = books.filter { it !in own && (it in queued || hasAudio(c, it)) }
            p.edit().putStringSet(OWN, own.toSet()).putStringSet(AUDIO, audio.toSet()).putBoolean(DONE, true).commit()
        } catch (e: Exception) { android.util.Log.w("OldHyphens", "mark: ${e.message}") }
    }

    /** Has the reader put something of their own into a book (found by its text)? */
    private fun readersOwn(c: Context): (String) -> Boolean {
        val quoted = Quotes.archive(c).map { it.book }.toSet()
        // (a stress «only here» does not say which book it is of: any book begun may be it)
        val stresses = StressHere.has(c)
        return { b -> b in quoted || SpeakerOverrides.all(c, b).isNotEmpty() || stresses && BookPositions.get(c, b) != null }
    }

    /** Does [book] (its file's name) keep its text as it was before 3.9? */
    @Synchronized fun has(c: Context, book: String): Boolean {
        val p = p(c)
        val own = p.getStringSet(OWN, null) ?: emptySet()
        if (book in own) return true
        val audio = p.getStringSet(AUDIO, null) ?: emptySet()
        if (book !in audio) return false
        if (hasAudio(c, book) || RemotePrep.savedQueue(c).any { File(it.first).name == book }) return true
        // (the memory with the audio is not there just now: nothing is decided)
        if (c.getExternalFilesDir(null) == null) return true
        // the audio is gone: put right from now on — unless the reader's own things came into it meanwhile
        val keep = readersOwn(c)(book)
        val e = p.edit().putStringSet(AUDIO, audio - book)
        if (keep) e.putStringSet(OWN, own + book)
        e.commit()
        return keep
    }
}
