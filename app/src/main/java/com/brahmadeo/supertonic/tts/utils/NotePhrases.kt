package com.brahmadeo.supertonic.tts.utils

/** Speech indexes include the note. Its phrases all point to the last main phrase
 * of the sentence, so they never consume letters while matching the page. */
internal class NotePhrases private constructor(
    private val phrases: List<String>,
    private val anchors: Map<Int, Int>
) : AbstractList<String>() {
    override val size get() = phrases.size
    override fun get(index: Int) = phrases[index]
    fun main(index: Int) = anchors[index] ?: index

    companion object {
        fun split(text: String, notes: List<EpubNotes.Note>, chunk: (String) -> List<String>): List<String> {
            if (notes.isEmpty()) return chunk(text)
            val out = ArrayList<String>()
            val anchors = HashMap<Int, Int>()
            // First find the real sentence ends, before the normal splitter can join
            // short sentences or cut a long one at a comma.
            val starts = SpokenProgress.sentenceStarts(text)
            var next = 0
            var from = 0
            for (i in starts.indices) {
                val limit = starts.getOrNull(i + 1) ?: text.length
                if (next >= notes.size || notes[next].offset > limit) continue
                val start = SpokenProgress.cutBefore(text, starts, i)
                val end = SpokenProgress.cutBefore(text, starts, i + 1)
                // Keep the referring sentence separate from any earlier short ones.
                if (start > from) out.addAll(chunk(text.substring(from, start).trim()))
                out.addAll(chunk(text.substring(start, end).trim()))
                from = end
                val anchor = out.lastIndex
                fun insert(s: String) {
                    anchors[out.size] = anchor
                    out.add(s)
                }
                while (next < notes.size && notes[next].offset <= limit) {
                    val body = notes[next++].text.trim()
                    if (body.isEmpty() || anchor < 0) continue
                    insert("Примечание.")
                    val last = body.trimEnd('»', '”', '"', ')').lastOrNull()
                    val punctuated = if (last != null && last in ".!?…") body else "$body."
                    chunk(punctuated).forEach(::insert)
                    insert("Конец примечания.")
                }
            }
            if (from < text.length) out.addAll(chunk(text.substring(from).trim()))
            return NotePhrases(out, anchors)
        }
    }
}

internal fun List<String>.mainPhrase(index: Int) = (this as? NotePhrases)?.main(index) ?: index
