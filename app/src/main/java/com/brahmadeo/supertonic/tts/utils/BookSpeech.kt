package com.brahmadeo.supertonic.tts.utils

import android.content.Context
import org.json.JSONArray

/** The plain chapter also travels alone through intents and survives a process restart.
 * Keep only its note offsets and bodies separately, scoped to the imported book. */
internal object BookSpeech {
    private fun prefs(c: Context, book: String) = c.getSharedPreferences("TeraNotes@$book", 0)
    private fun key(text: String) = BookPrep.textKey(text.trim().removeSuffix(" ."))

    fun remember(c: Context, book: String, chapter: EpubNotes.Chapter) {
        if (chapter.notes.isEmpty()) return
        val data = JSONArray()
        for (note in chapter.notes) data.put(JSONArray().put(note.offset).put(note.text))
        val store = prefs(c, book)
        val key = key(chapter.text)
        val value = data.toString()
        if (store.getString(key, null) != value) {
            val prepared = BookPrep.textKey(chapter.text.removeSuffix(" .") + " .")
            store.edit().putString(key, value).putBoolean("prepared:$prepared", true).apply()
        }
    }

    fun clear(c: Context, book: String) = prefs(c, book).edit().clear().apply()

    fun hasKey(c: Context, book: String, key: String) =
        ReadingTools.footnotes(c) && prefs(c, book).let { it.contains(key) || it.contains("prepared:$key") }

    fun hasNotes(c: Context, book: String, text: String) =
        ReadingTools.footnotes(c) && prefs(c, book).contains(key(text))

    /** 3.25: the footnotes read with the chapter [text] of [book]. */
    fun notes(c: Context, book: String, text: String): List<String> {
        if (!ReadingTools.footnotes(c)) return emptyList()
        val data = JSONArray(prefs(c, book).getString(key(text), null) ?: return emptyList())
        return List(data.length()) { data.getJSONArray(it).getString(1) }
    }

    fun split(c: Context, normalizer: TextNormalizer, text: String, lang: String,
              book: String? = null): List<String> {
        fun chunk(s: String) = normalizer.splitIntoSentences(s, lang)
        if (!ReadingTools.footnotes(c)) return chunk(text)
        val scope = book ?: BookSession.scopeFor(c, text)
        if (scope.isBlank()) return chunk(text)
        val raw = prefs(c, scope).getString(key(text), null) ?: return chunk(text)
        val data = JSONArray(raw)
        val notes = List(data.length()) {
            val row = data.getJSONArray(it)
            EpubNotes.Note(row.getInt(0), row.getString(1))
        }
        return NotePhrases.split(text, notes, ::chunk)
    }
}
