package com.brahmadeo.supertonic.tts.utils

import android.content.Context
import java.io.File

/**
 * Obvious mistakes in a book's words put right before the text is shown and read (4PDA, 11.2026),
 * by the Silero stress dictionary (millions of word forms) as the list of right words:
 *
 *  1. a word broken by a hyphen: «хлес- тнут», «хлес-тнут» → «хлестнут» — only when the joined word
 *     is in the dictionary and a part of it is not («кто-то», «северо- и юго-» stay). 3.9: that dictionary
 *     has no words of one syllable («из», «то», «мы») and does have «изза», «попрежнему» — real hyphens were
 *     lost; assets/wordfix/short.txt (OpenCorpora: words of one syllable, rare compounds) knows them;
 *  2. digits for letters after scanning: «3десь» → «здесь», «0н» → «он», «6ыл» → «был» — only when
 *     the word comes out a dictionary word;
 *  3. a typo of one letter (a letter missed, one too many, two swapped, a wrong one): only a word in
 *     small letters (a capital — most likely a name), five letters or more, of two syllables or more
 *     (the dictionary has no words of one: «вновь», «сквозь» are not typos), not in the dictionary,
 *     with exactly one dictionary word one letter away; not a word of the personal dictionary
 *     (a rule for a word keeps it as it is). It can be turned off (settings: «Исправлять опечатки»);
 *  4. «не» run into a verb: «незнаю» → «не знаю», «небыло» → «не было» — the rest is one of the verb
 *     forms of assets/wordfix/ne_verbs.txt (OpenCorpora verbs met in books, «не» + the form being no
 *     word: «неделю», «нежить» stay); with the typos, it can be turned off;
 *  5. a lost hyphen of a particle: «наконецто» → «наконец-то», «ктонибудь» → «кто-нибудь»,
 *     «коекто» → «кое-кто» — by assets/wordfix/hyphen.tsv (OpenCorpora's words with -то, -либо,
 *     -нибудь, -таки, кое- whose run-together spelling is no word).
 *  The Silero dictionary has «незнаю» and «наконецто» among its words, so 4 and 5 go by lists.
 *
 * The same text always comes out the same (the prepared chapters and the places in a book are
 * found by it): the dictionary is opened here, at once, not waited for.
 */
object WordFixer {
    /** [from] put right to [to]; [around] — the words about it as they were (for the list of fixes). */
    data class Fix(val from: String, val to: String, val around: String = "")

    private const val ALPHABET = "абвгдежзийклмнопрстуфхцчшщъыьэюя"
    private val CYR = Regex("[А-Яа-яЁё]")
    private val HYPHEN_BREAK = Regex("""([А-Яа-яЁё]+)-([ \t]+|[ \t]*\n[ \t]*)?([а-яё]+)""")
    private val WITH_DIGITS = Regex("""(?<![\p{L}\d])[А-Яа-яЁё0-9]*[0-9][А-Яа-яЁё0-9]*(?![\p{L}\d])""")
    private val LOWER_WORD = Regex("""(?<![\p{L}\d\-])[а-яё]{5,}(?![\p{L}\d\-])""")
    private const val VOWELS = "аеёиоуыэюя"
    private val DIGIT_LETTER = mapOf('0' to 'о', '3' to 'з', '6' to 'б', '4' to 'ч')
    private val ANY_WORD = Regex("""(?<![\p{L}\d\-])[А-Яа-яЁё][а-яё]{3,}(?![\p{L}\d\-])""")
    private val NE_JOINED = Regex("""(?<![\p{L}\d\-])([Нн]е)([а-яё]{3,})(?![\p{L}\d\-])""")

    /** The words about [range] of [text], on one line. */
    private fun around(text: String, range: IntRange): String {
        var a = (range.first - 40).coerceAtLeast(0); var b = (range.last + 41).coerceAtMost(text.length)
        while (a > 0 && !text[a - 1].isWhitespace() && range.first - a < 60) a--
        while (b < text.length && !text[b].isWhitespace() && b - range.last < 60) b++
        return (if (a > 0) "…" else "") + text.substring(a, b).replace(Regex("\\s+"), " ").trim() + (if (b < text.length) "…" else "")
    }

    private val ORDINALS = "первых вторых третьих четвертых пятых шестых седьмых восьмых девятых десятых".split(' ').toSet()
    private val COUNTS = "один два две три четыре пять шесть семь восемь девять десять".split(' ').toSet()
    private val TO_AFTER = "мы вы ты я он нас вас нам вам мне так вот уж ну".split(' ').toSet()
    private val PO_JOINED = setOf("тому", "этому", "чему", "сему")
    private val PO_END = Regex("(ому|ему|ски|цки|ьи)$")

    /** Run together with no hyphen (also by the taking apart of a PDF's lines: «из-⏎за» → «изза»); none is a word. */
    private val GLUED = ("из-за из-под во-первых во-вторых в-третьих в-четвёртых в-пятых по-прежнему по-моему по-твоему " +
        "по-своему по-нашему по-вашему по-другому по-разному по-настоящему по-русски по-человечески чуть-чуть вот-вот ей-богу")
        .split(' ').associateBy { it.replace("-", "").replace('ё', 'е') }

    /** «из- за», «по-⏎прежнему»: a real hyphened word broken after its hyphen (both parts in small letters, no ё). */
    private fun hyphenedPair(a: String, b: String, known: (String) -> Boolean): Boolean = when {
        a == b -> true
        a == "из" -> b == "за" || b == "под"
        a == "в" || a == "во" -> b in ORDINALS
        a == "по" -> b !in PO_JOINED && PO_END.containsMatchIn(b) && known(b)
        a == "кое" || a == "кой" -> true
        a in COUNTS && b in COUNTS -> true
        b == "то" -> a in TO_AFTER
        b == "ка" -> a == "ну" || a == "дай"
        else -> false
    }

    /** Rule 1. [legacy]: as it was before 3.9 (see [OldHyphens]). */
    internal fun joinBreaks(text: String, isWord: (String) -> Boolean, keep: Set<String> = emptySet(),
                            fixes: MutableList<Fix>? = null, short: Set<String> = emptySet(), legacy: Boolean = false): String {
        fun known(w: String): Boolean { val l = w.lowercase(); return isWord(l) || isWord(l.replace('ё', 'е')) }
        fun plain(w: String) = w.lowercase().replace('ё', 'е')
        return HYPHEN_BREAK.replace(text) { m ->
            val a = m.groupValues[1]; val gap = m.groupValues[2]; val b = m.groupValues[3]
            val joined = a + b
            if (a.lowercase() in keep || b.lowercase() in keep) return@replace m.value
            val pa = plain(a); val pb = plain(b)
            val whole = "$a-$b"
            val to = when {
                legacy -> if (known(joined) && (!known(a) || !known(b)) && (gap.isNotEmpty() || !known(whole))) joined else m.value
                gap.isEmpty() -> if (pa != pb && "$pa-$pb" !in short && known(joined) && !known(whole) &&
                    (!(pa in short || known(a)) || !(pb in short || known(b)))) joined else m.value
                hyphenedPair(pa, pb, ::known) -> whole
                else -> if (known(joined) && (!known(a) || !known(b))) joined else m.value
            }
            if (to != m.value) fixes?.add(Fix(m.value, to, around(text, m.range)))
            to
        }
    }

    /** The text with the obvious mistakes put right; [isWord] answers for a word in small letters. */
    fun fix(text: String, isWord: (String) -> Boolean, typos: Boolean,
            keep: Set<String> = emptySet(), fixes: MutableList<Fix>? = null,
            neVerbs: Set<String> = emptySet(), hyphened: Map<String, String> = emptyMap(),
            short: Set<String> = emptySet(), legacy: Boolean = false): String {
        if (!CYR.containsMatchIn(text)) return text
        fun known(w: String): Boolean { val l = w.lowercase(); return isWord(l) || isWord(l.replace('ё', 'е')) }

        // 1. hyphen breaks
        var t = joinBreaks(text, isWord, keep, fixes, short, legacy)

        // 2. digits for letters
        val src = t
        t = WITH_DIGITS.replace(t) { m ->
            val w = m.value
            if (!CYR.containsMatchIn(w) || w.lowercase() in keep) return@replace w
            val caps = w.filter { it.isLetter() }.all { it.isUpperCase() } && w.count { it.isLetter() } > 1
            var c = buildString { for (ch in w) append(DIGIT_LETTER[ch]?.let { if (caps) it.uppercaseChar() else it } ?: ch) }
            // «3десь» opening a sentence: «Здесь»
            if (w[0].isDigit() && sentenceStart(src, m.range.first)) c = c.replaceFirstChar { it.uppercaseChar() }
            if (c.none { it.isDigit() } && known(c)) { fixes?.add(Fix(w, c, around(src, m.range))); c } else w
        }

        // 5. a particle's lost hyphen (before the typos: «наконецто» is no typo of one letter); the
        //    Silero dictionary has these words run together as well, so a list made from OpenCorpora
        run {
            val before = t
            t = ANY_WORD.replace(t) { m ->
                val w = m.value; val l = w.lowercase()
                val h = if (l in keep) null else hyphened[l] ?: hyphened[l.replace('ё', 'е')]
                if (h == null) w else {
                    val c = if (w[0].isUpperCase()) h.replaceFirstChar { it.uppercaseChar() } else h
                    c.also { fixes?.add(Fix(w, it, around(before, m.range))) }
                }
            }
        }

        // 4. «не» run into a verb: by a list of verb forms (the Silero dictionary has «незнаю» too)
        if (typos) {
            val before = t
            t = NE_JOINED.replace(t) { m ->
                val w = m.value; val ne = m.groupValues[1]; val rest = m.groupValues[2]
                if (w.lowercase() in keep || rest.replace('ё', 'е') !in neVerbs) return@replace w
                "$ne $rest".also { fixes?.add(Fix(w, it, around(before, m.range))) }
            }
        }

        // 3. one-letter typos
        if (typos) {
            val memo = HashMap<String, String>()
            val before = t
            t = LOWER_WORD.replace(t) { m ->
                val w = m.value
                if (w in keep) return@replace w
                memo.getOrPut(w) {
                    // one syllable: the dictionary has no such words at all, so «not in it» says nothing —
                    // «вновь» was «put right» to «внове» (tolyos)
                    if (known(w) || w.count { it in VOWELS } <= 1) w else {
                        val found = HashSet<String>()
                        for (c in edits1(w)) if (c != w && known(c)) { found.add(c.replace('ё', 'е')); if (found.size > 1) break }
                        // ё / е are one word: the dictionary's spelling of it, if it has one
                        if (found.size == 1) {
                            val one = found.first()
                            edits1(w).firstOrNull { it.replace('ё', 'е') == one && isWord(it) } ?: one
                        } else w
                    }
                }.also { if (it != w) fixes?.add(Fix(w, it, around(before, m.range))) }
            }
        }
        return t
    }

    /** Does a sentence begin at [at] in [text] (only spaces, quotes, dashes, brackets after . ! ? … or the start)? */
    private fun sentenceStart(text: String, at: Int): Boolean {
        var i = at - 1
        while (i >= 0) {
            val c = text[i]
            if (c == '\n' || c == '.' || c == '!' || c == '?' || c == '…') return true
            if (!(c.isWhitespace() || c in "«»\"„“”'(-—–")) return false
            i--
        }
        return true
    }

    /** Every word one letter away from [w] (missed, one too many, two swapped, a wrong one). */
    private fun edits1(w: String): Sequence<String> = sequence {
        for (i in w.indices) yield(w.removeRange(i, i + 1))
        for (i in 0 until w.length - 1) yield(w.substring(0, i) + w[i + 1] + w[i] + w.substring(i + 2))
        for (i in w.indices) for (a in ALPHABET) if (a != w[i]) yield(w.substring(0, i) + a + w.substring(i + 1))
        for (i in w.indices) if (w[i] == 'е') yield(w.substring(0, i) + 'ё' + w.substring(i + 1))
        for (i in 0..w.length) for (a in ALPHABET) yield(w.substring(0, i) + a + w.substring(i))
    }

    // ---------------------------------------------------------------- the app's side

    private const val PREFS = "SupertonicPrefs"
    private const val KEY_TYPOS = "fix_typos"
    private const val SACC = "accent_dictionary.sacc"   // AccentDictionaryManager's file

    fun typos(context: Context): Boolean =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY_TYPOS, true)

    fun setTypos(context: Context, on: Boolean) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean(KEY_TYPOS, on).apply()
    }

    private class Lists(val ne: Set<String>, val hyphened: Map<String, String>, val short: Set<String>)
    @Volatile private var lists: Lists? = null

    /** The lists of rules 1, 4 and 5 (assets/wordfix), read once. */
    private fun lists(context: Context): Lists = lists ?: synchronized(this) {
        lists ?: run {
            val am = context.assets
            val ne = try { am.open("wordfix/ne_verbs.txt").bufferedReader(Charsets.UTF_8).useLines { l ->
                l.map { it.trim() }.filter { it.isNotEmpty() }.toHashSet() } } catch (e: Exception) { emptySet() }
            val hy = try { am.open("wordfix/hyphen.tsv").bufferedReader(Charsets.UTF_8).useLines { l ->
                l.mapNotNull { val p = it.split('\t'); if (p.size == 2) p[0] to p[1] else null }.toMap(HashMap()) } }
                catch (e: Exception) { emptyMap() }
            val sh = try { am.open("wordfix/short.txt").bufferedReader(Charsets.UTF_8).useLines { l ->
                l.map { it.trim() }.filter { it.isNotEmpty() }.toHashSet() } } catch (e: Exception) { emptySet() }
            Lists(ne, hy, sh).also { lists = it }
        }
    }

    private var dict: BinaryAccentDictionary? = null
    private var dictStamp = 0L
    private val wordMemo = HashMap<String, Boolean>()
    private val logged = HashSet<Int>()

    @Synchronized
    private fun dictionary(context: Context): BinaryAccentDictionary? {
        val f = File(context.filesDir, SACC)
        if (!f.isFile || !AccentDictionaryManager.isSilero(context)) { dict?.close(); dict = null; return null }
        val stamp = f.lastModified() xor f.length()
        if (dict == null || stamp != dictStamp) {
            dict?.close()
            dict = BinaryAccentDictionary.open(f)
            dictStamp = stamp
            wordMemo.clear()
        }
        return dict
    }

    private fun isWord(d: BinaryAccentDictionary, w: String): Boolean = synchronized(wordMemo) {
        wordMemo[w] ?: (d.lookup(w.toByteArray(Charsets.UTF_8)) != null).also {
            if (wordMemo.size > 300_000) wordMemo.clear()
            wordMemo[w] = it
        }
    }

    /**
     * Омографы (homosolver/homodict.json, ≈2200 слов): в словаре Silero их нет — ударение у них выбирается по
     * предложению, — и исправление опечаток принимало их за ошибки: «самого» → «самогон» (tolyos, 1.83). Это слова.
     */
    @Volatile private var homographs: Set<String>? = null
    private fun homographs(context: Context): Set<String> = homographs ?: synchronized(this) {
        homographs ?: try {
            val json = context.assets.open("homosolver/homodict.json").bufferedReader(Charsets.UTF_8).use { it.readText() }
            val keys = HashSet<String>()
            for (k in org.json.JSONObject(json).keys()) { keys.add(k); keys.add(k.replace('ё', 'е')) }
            keys
        } catch (e: Exception) { emptySet<String>() }.also { homographs = it }
    }

    /** Can the words be put right: the Silero stress dictionary is there. */
    fun available(context: Context): Boolean = dictionary(context) != null

    /** A chapter's (or pages') text with the obvious mistakes put right; as it is with no Silero dictionary.
     *  [out] gets what was put right («Сохранить исправленную книгу»). */
    fun apply(context: Context, text: String, out: MutableList<Fix>? = null, book: String? = null): String = try {
        val d = dictionary(context)
        if (d == null) text else {
            val keep = LexiconManager.load(context).filter { !it.isRegex }.map { it.term.trim().lowercase() }.toHashSet()
            val fixes = ArrayList<Fix>()
            val l = lists(context)
            val homo = homographs(context)
            val word = { w: String -> isWord(d, w) || w in homo }
            // 3.9: a book with much made for its old text keeps it (a copy of the book is always put right)
            val legacy = out == null && book != null && OldHyphens.has(context, book)
            val fixed = fix(text, word, typos(context), keep, fixes, l.ne,
                l.hyphened + if (legacy) mapOf("чемто" to "чём-то") else GLUED, l.short, legacy)
            out?.addAll(fixes)
            // the book's journal: what was put right, once for each text (it is taken out again and again)
            if (fixes.isNotEmpty() && synchronized(logged) { logged.add(text.hashCode()) })
                BookSession.log(context, "words put right: ${fixes.size} — " +
                    fixes.map { it.from to it.to }.distinct().take(25).joinToString(", ") { "«${it.first}» → «${it.second}»" })
            fixed
        }
    } catch (e: Exception) { text }
}
