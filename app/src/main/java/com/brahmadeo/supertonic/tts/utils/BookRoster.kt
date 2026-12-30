package com.brahmadeo.supertonic.tts.utils

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import kotlinx.coroutines.launch

/**
 * Characters of the WHOLE book, worked out once in the background and cached:
 * their genders (a name with no "сказал/сказала" in this chapter may have one
 * elsewhere) and their ranking by number of lines (only the main ones get their
 * own voices). Built from the book of the current reading session.
 */
object BookRoster {
    /** [aliases]: one person under two names, found in the whole book ("Борис" → "Олег", the hero's own name → "Я"). */
    class Roster(val genders: Map<String, DialogueAnalyzer2.Role>, val ranking: List<String>,
                 val aliases: Map<String, String> = emptyMap(),
                 /** lines of each character in the whole book (rosters built before 1.34 have none) */
                 val lines: Map<String, Int> = emptyMap(),
                 /** who tells the book (1.52): the narration of a first-person book is the teller's (RoleCast.teller) */
                 val teller: DialogueAnalyzer2.Teller = DialogueAnalyzer2.Teller.THIRD)

    private fun file(context: Context, scope: String) =
        File(context.filesDir, "rosters/" + Integer.toHexString(scope.hashCode()) + ".json")

    private val building = java.util.Collections.synchronizedSet(HashSet<String>())

    /** Bumped when the analysis changes: an older roster is built again (1.6.7: one name per person). */
    // 3 (1.6.15): the hero's own name and first name + surname are one person
    private const val VERSION = 9   // 1.27: a name told by its owner («Зовут меня Котофей»), "Кота" = Кот;
                                    // 1.37: the book's own speaker nouns («ответил корнол») and their names (корнол = Котофей)
                                    // 1.49: «мистер Беннет» is Беннет (not «мистер»), a family's surname joins nobody, no «я» in a third-person book
                                    // 1.52 (8): who tells the book — a first-person book's narration is said in the teller's voice

    /**
     * The roster of the book, built now if there is none (or waited for if it is being built):
     * the first chapter is read with the whole book's characters too. Null after [timeoutMs].
     */
    suspend fun await(context: Context, scope: String, timeoutMs: Long): Roster? {
        cached(context, scope)?.let { return it }
        val started = System.currentTimeMillis()
        val job = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.IO).launch { build(context, scope) }
        while (System.currentTimeMillis() - started < timeoutMs) {
            cached(context, scope)?.let { return it }
            if (job.isCompleted && scope !in building) return cached(context, scope)
            kotlinx.coroutines.delay(200)
        }
        BookSession.log(context, "roster: not ready after ${timeoutMs} ms, reading the chapter on its own")
        return null
    }

    /** Forget the book's roster: it is built again the next time the book is read. */
    fun clear(context: Context, scope: String) {
        if (scope.isNotEmpty()) file(context, scope).delete()
    }

    /** The cached roster of the book [scope], or null if it has not been built yet. */
    fun cached(context: Context, scope: String): Roster? {
        if (scope.isEmpty()) return null
        val f = file(context, scope)
        if (!f.exists()) return null
        return try {
            val o = JSONObject(f.readText())
            if (o.optInt("v", 1) < VERSION) return null
            val g = o.getJSONObject("genders")
            val genders = HashMap<String, DialogueAnalyzer2.Role>()
            for (k in g.keys()) genders[k] = if (g.getString(k) == "F") DialogueAnalyzer2.Role.FEMALE else DialogueAnalyzer2.Role.MALE
            val r = o.getJSONArray("ranking")
            val al = o.optJSONObject("aliases")
            val aliases = HashMap<String, String>()
            if (al != null) for (k in al.keys()) aliases[k] = al.getString(k)
            val ln = o.optJSONObject("lines")
            val lines = HashMap<String, Int>()
            if (ln != null) for (k in ln.keys()) lines[k] = ln.optInt(k, 0)
            val teller = DialogueAnalyzer2.Teller.values().firstOrNull { it.name == o.optString("teller") } ?: DialogueAnalyzer2.Teller.THIRD
            Roster(genders, (0 until r.length()).map { r.getString(it) }, aliases, lines, teller)
        } catch (e: Exception) {
            null
        }
    }

    /** Read every chapter of the session's book and analyse it as one text (once per book). */
    suspend fun build(context: Context, scope: String) {
        if (scope.isEmpty() || !building.add(scope)) return
        try {
            // (3.27: a book voiced from the library is not the open one)
            val path = BookSession.currentPath(context)?.takeIf { File(it).name == scope }
                ?: EbookManager.getRecentBooks(context).firstOrNull { File(it.path).name == scope }?.path ?: return
            val parser = EbookParser(context)
            val publication = parser.openPublication(File(path)).getOrNull() ?: return
            val texts = publication.readingOrder.mapNotNull { parser.extractText(publication, it).getOrNull() }
            BookSession.log(context, "roster: analysing ${texts.size} chapters, ${texts.sumOf { it.length }} chars")
            val whole = texts.joinToString("\n")
            val result = DialogueAnalyzer2.analyze(whole)
            val teller = DialogueAnalyzer2.teller(whole)
            val genders = JSONObject()
            for (c in result.characters) when (c.role) {
                DialogueAnalyzer2.Role.MALE -> genders.put(c.name, "M")
                DialogueAnalyzer2.Role.FEMALE -> genders.put(c.name, "F")
                else -> {}
            }
            val ranking = JSONArray()
            result.characters.forEach { ranking.put(it.name) }
            val lines = JSONObject()
            result.characters.forEach { lines.put(it.name, it.lines) }
            val aliases = JSONObject()
            result.aliases.forEach { (k, v) -> aliases.put(k, v) }
            val f = file(context, scope)
            f.parentFile?.mkdirs()
            f.writeText(JSONObject().put("v", VERSION).put("genders", genders).put("ranking", ranking).put("aliases", aliases).put("lines", lines).put("teller", teller.name).toString())
            BookSession.log(context, "roster: ${result.characters.size} characters: " +
                result.characters.take(8).joinToString { "${it.name}(${it.lines})" } + "; одно лицо: " + result.aliases + "; рассказчик: " + teller)
        } catch (e: Exception) {
            BookSession.log(context, "roster failed: ${e.message}")
        } finally {
            building.remove(scope)
        }
    }
}
