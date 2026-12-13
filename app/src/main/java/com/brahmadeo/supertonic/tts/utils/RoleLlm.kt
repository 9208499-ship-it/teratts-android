package com.brahmadeo.supertonic.tts.utils

import android.content.Context
import android.util.Log
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

/**
 * Who says each line, asked of a large language model (an OpenAI-style chat API) — a hidden option of the
 * phone's owner (the key and the model are set in the hidden dialog). A chapter is asked once: the answer is
 * kept beside the role model's (per book and chapter) and laid over the rules and the role model when the
 * chapter's roles are made. No key, no network, an error — the roles are as without it.
 * Lines the model gives no one keep what they had; the user's own corrections always win.
 */
object RoleLlm {
    private const val TAG = "RoleLlm"
    private const val PREFS = "TeraRoleLlm"
    /** Bumped with the question asked: answers to an older one are asked anew. */
    private const val VERSION = "q1"
    const val DEFAULT_URL = "https://api.z.ai/api/paas/v4/chat/completions"
    const val DEFAULT_MODEL = "glm-5.3-flash"

    private fun p(c: Context) = c.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    fun key(c: Context) = p(c).getString("key", "") ?: ""
    fun model(c: Context) = p(c).getString("model", DEFAULT_MODEL)?.ifBlank { DEFAULT_MODEL } ?: DEFAULT_MODEL
    fun url(c: Context) = p(c).getString("url", DEFAULT_URL)?.ifBlank { DEFAULT_URL } ?: DEFAULT_URL
    fun set(c: Context, key: String, model: String) =
        p(c).edit().putString("key", key.trim()).putString("model", model.trim()).apply()
    fun enabled(c: Context) = key(c).isNotEmpty() && RolePrefs.enabled(c)

    private fun cacheFile(c: Context, scope: String, text: String) =
        File(c.filesDir, "role_llm_cache/" + Integer.toHexString(scope.hashCode()) + "/" + VERSION + "_" + BookPrep.textKey(text) + ".json")

    fun ready(c: Context, scope: String, text: String) = scope.isNotEmpty() && cacheFile(c, scope, text).isFile

    /** The kept answer: the start of a line's first speech → (speaker, 'м'/'ж'/""); "" — no one (the author). */
    fun answers(c: Context, scope: String, text: String): Map<Int, Pair<String, String>>? = try {
        val f = cacheFile(c, scope, text)
        if (!f.isFile) null else {
            val o = JSONObject(f.readText()).getJSONObject("a")
            o.keys().asSequence().associate { k ->
                val a = o.getJSONArray(k)
                k.toInt() to (a.optString(0, "") to a.optString(1, ""))
            }
        }
    } catch (_: Exception) { null }

    private val busy = java.util.Collections.synchronizedSet(HashSet<String>())

    /**
     * Asks the model about the chapter's lines (once; kept). [lines]: the rules' lines; [names]: the book's
     * characters, offered to the model so that it names them as the book does. Blocks for up to [timeoutMs].
     * True if an answer is there now.
     */
    fun fetch(c: Context, scope: String, text: String, lines: List<RoleWindows.Line>, names: Collection<String>,
              timeoutMs: Int = 120_000): Boolean {
        if (scope.isEmpty() || !enabled(c)) return false
        if (ready(c, scope, text)) return true
        val starts = lines.mapNotNull { l -> l.speech.firstOrNull()?.get(0) }.distinct().sorted()
        if (starts.isEmpty()) return false
        val id = scope + "|" + BookPrep.textKey(text)
        if (!busy.add(id)) return false
        val t0 = System.currentTimeMillis()
        try {
            val sb = StringBuilder(text.length + starts.size * 8)
            var at = 0
            starts.forEachIndexed { i, s -> sb.append(text, at, s).append('⟦').append(i).append('⟧'); at = s }
            sb.append(text, at, text.length)
            val prompt = "Ниже глава книги. Перед каждой репликой персонажа стоит метка ⟦номер⟧.\n" +
                "Определи, кто произносит каждую помеченную реплику. Учитывай авторские слова («сказал он»), обращения, " +
                "очерёдность в диалоге, кто вошёл и с кем говорит.\n" +
                "Если говорит не персонаж, а это авторский текст или цитата без говорящего, пиши \"—\".\n" +
                "Имена пиши так, как персонажа зовут в книге (лучше всего — из этого списка, если персонаж в нём есть): " +
                names.take(80).joinToString(", ") + ".\n" +
                "Для каждого говорящего укажи пол: м или ж.\n" +
                "Ответ — только JSON-объект без пояснений: {\"номер\": [\"Имя\", \"м\"], ...} для ВСЕХ меток.\n\n" + sb
            val body = JSONObject()
                .put("model", model(c))
                .put("messages", org.json.JSONArray().put(JSONObject().put("role", "user").put("content", prompt)))
                .put("reasoning_effort", "high")
                .put("temperature", 0.1)
            val con = (URL(url(c)).openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                doOutput = true
                connectTimeout = 15_000
                readTimeout = timeoutMs
                setRequestProperty("Authorization", "Bearer " + key(c))
                setRequestProperty("Content-Type", "application/json; charset=utf-8")
            }
            con.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }
            val code = con.responseCode
            val resp = (if (code in 200..299) con.inputStream else con.errorStream)?.bufferedReader()?.use { it.readText() } ?: ""
            if (code !in 200..299) {
                Log.w(TAG, "HTTP $code: ${resp.take(200)}")
                BookSession.log(c, "роли (языковая модель): ошибка $code — ${resp.take(120)}")
                return false
            }
            val content = JSONObject(resp).getJSONArray("choices").getJSONObject(0).getJSONObject("message").optString("content")
            val a = content.indexOf('{'); val b = content.lastIndexOf('}')
            if (a < 0 || b <= a) { BookSession.log(c, "роли (языковая модель): ответ не разобран"); return false }
            val ans = JSONObject(content.substring(a, b + 1))
            val out = JSONObject()
            for (k in ans.keys()) {
                val i = k.trim().toIntOrNull() ?: continue
                val s = starts.getOrNull(i) ?: continue
                val v = ans.get(k)
                val (name, sex) = when (v) {
                    is org.json.JSONArray -> v.optString(0, "") to v.optString(1, "")
                    else -> v.toString() to ""
                }
                val n = name.trim().let { if (it == "—" || it == "-" || it == "–") "" else it }
                out.put(s.toString(), org.json.JSONArray().put(n).put(sex.trim().lowercase()))
            }
            val f = cacheFile(c, scope, text)
            f.parentFile?.mkdirs()
            val part = File(f.path + ".part")
            part.writeText(JSONObject().put("model", model(c)).put("a", out).toString())
            if (!part.renameTo(f)) { part.delete(); return false }
            BookSession.log(c, "роли (языковая модель): глава разобрана — реплик ${out.length()} из ${starts.size} за " +
                "${(System.currentTimeMillis() - t0) / 1000} с")
            return true
        } catch (t: Throwable) {
            Log.w(TAG, "failed: ${t.message}")
            BookSession.log(c, "роли (языковая модель): не получилось — ${t.message ?: t.javaClass.simpleName}")
            return false
        } finally {
            busy.remove(id)
        }
    }

    /**
     * The kept answer laid over [r]: each line the model named someone for gets that speaker (a character
     * of the book under its book name if the model's name is one of its forms) and his sex. Lines the user
     * corrected and lines the model gave no one keep what they had.
     */
    fun apply(r: DialogueAnalyzer2.Result, text: String, lines: List<RoleWindows.Line>, ans: Map<Int, Pair<String, String>>,
              aliases: Map<String, String>, overrides: Map<String, String>,
              genderOf: (String) -> DialogueAnalyzer2.Role?): DialogueAnalyzer2.Result {
        if (ans.isEmpty()) return r
        fun resolve(n: String): String { var c = n; repeat(8) { c = aliases[c] ?: return c }; return c }
        val spans = r.spans.toMutableList()
        val chars = r.characters.associateBy { it.name }.toMutableMap()
        val known = (chars.keys + aliases.keys + aliases.values).toSet()
        // the model's name → the book's: itself, an alias, or a known name standing in it as a word
        // («Николай Артемьевич» → «Николай», «фон Корен» → «Корен»), the longest such
        val nameMemo = HashMap<String, String>()
        fun bookName(n0: String): String = nameMemo.getOrPut(n0) {
            val n = n0.trim()
            known.firstOrNull { it.equals(n, ignoreCase = true) }?.let { k ->
                // the rules may have taken a patronymic for a form of the name («Петр» → «Петрович»): not followed
                val to = resolve(k)
                val patro = to.length > k.length && to.startsWith(k.dropLast(1), ignoreCase = true) &&
                    listOf("ович", "евич", "ич", "овна", "евна", "ична", "инична").any { to.endsWith(it, ignoreCase = true) }
                return@getOrPut if (patro) k else to
            }
            val words = n.lowercase().split(' ', '-', '.').filter { it.isNotEmpty() }.toSet()
            known.filter { it.length >= 3 && it.lowercase() in words }.maxByOrNull { it.length }?.let { return@getOrPut resolve(it) }
            n
        }
        var changed = 0
        for (l in lines) {
            val s0 = l.speech.firstOrNull()?.get(0) ?: continue
            val (name0, sex) = ans[s0] ?: continue
            // (lines in quotes too: a thought or a word said within the author's text — the model names its speaker
            // well, and gives no one where it is not someone's)
            if (name0.isEmpty()) continue
            if (overrides.isNotEmpty() && l.speech.any { overrides[DialogueAnalyzer2.speechKey(text.substring(it[0], it[1]))] != null }) continue
            val name = bookName(name0)
            val role = genderOf(name) ?: chars[name]?.role?.takeIf { it == DialogueAnalyzer2.Role.MALE || it == DialogueAnalyzer2.Role.FEMALE }
                ?: when (sex.firstOrNull()) { 'м', 'm' -> DialogueAnalyzer2.Role.MALE; 'ж', 'f', 'w' -> DialogueAnalyzer2.Role.FEMALE; else -> DialogueAnalyzer2.Role.SPEECH }
            val mine = spans.indices.filter { i ->
                spans[i].role != DialogueAnalyzer2.Role.NARRATOR && l.speech.any { spans[i].start >= it[0] && spans[i].start < it[1] }
            }
            if (mine.isEmpty()) continue
            if (mine.all { spans[it].speaker == name && spans[it].role == role }) continue
            for (i in mine) spans[i] = spans[i].copy(speaker = name, role = role)
            if (name !in chars) chars[name] = DialogueAnalyzer2.Character(name, role, 0, 1f, emptyList())
            changed++
        }
        if (changed == 0) return r
        Log.i(TAG, "lines given by the language model: $changed of ${ans.size}")
        return DialogueAnalyzer2.Result(spans, chars.values.toList(), r.aliases)
    }
}
