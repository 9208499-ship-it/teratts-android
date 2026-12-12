package com.brahmadeo.supertonic.tts.utils

import android.content.Context
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

/**
 * Общий словарь ударений (1.78, по просьбе владельца): ударения, которые пользователи поставили в личных словарях.
 *
 *  • Делиться (с согласия, вопрос один раз): одиночные слова личного словаря, где отличие от слова — только ударение
 *    («стены» → «стен+ы»), анонимно уходят сборщику. Ни фраз, ни замен, ни шаблонов; ни имени, ни телефона —
 *    только случайный номер установки, чтобы один человек считался за один голос.
 *  • Сборщик берёт слово в общий словарь, только если одинаковое ударение независимо поставили хотя бы 3 человека,
 *    без омографов (их ударение решается по предложению). Раз в сутки словарь выкладывается на GitHub.
 *  • Пользоваться (отдельный переключатель, по умолчанию включён): словарь скачивается раз в сутки и стоит
 *    между личным словарём (он главнее) и встроенным (Silero).
 */
object CommonDictionary {
    private const val TAG = "CommonDict"
    private const val PREFS = "CommonDict"
    private const val K_ASKED = "asked"
    private const val K_SHARE = "share"
    private const val K_USE = "use"
    private const val K_INSTALL = "install_id"
    private const val K_DOWNLOADED = "downloaded_at"
    private const val K_UPLOADED = "uploaded_at"
    private const val K_ETAG = "etag"
    private const val FILE = "common_stress.txt"
    private const val SENT = "common_sent.txt"

    const val DOWNLOAD_URL = "https://raw.githubusercontent.com/9208499-ship-it/teratts-dictionary/main/common_stress.txt"
    // Адрес сборщика — в шапке самого словаря («# submit: https://…»): его можно сменить без новой версии программы.
    private const val K_SUBMIT = "submit_url"
    private const val DAY = 24 * 60 * 60 * 1000L
    private const val UPLOAD_EVERY = 6 * 60 * 60 * 1000L
    private const val MAX_PER_REQUEST = 500

    @Volatile private var words: Map<String, String> = emptyMap()
    @Volatile private var use = true
    @Volatile private var loaded = false

    private fun p(c: Context) = c.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun asked(c: Context) = p(c).getBoolean(K_ASKED, false)

    // для диалога-вопроса (CommonDictAskHost): ответ сразу закрывает его на всех экранах
    private val asking = androidx.compose.runtime.mutableStateOf<Boolean?>(null)

    /** Показать ли сейчас вопрос: ещё не отвечали и программа уже готова (модели скачаны). */
    fun askNow(c: Context): Boolean {
        val v = asking.value ?: (!asked(c)).also { asking.value = it }
        return v && AssetManager.isReady(c)
    }
    fun sharing(c: Context) = p(c).getBoolean(K_SHARE, false)
    fun using(c: Context) = p(c).getBoolean(K_USE, true)
    fun size(): Int = words.size
    fun downloadedAt(c: Context): Long = p(c).getLong(K_DOWNLOADED, 0L)

    /** Ответ на вопрос (или переключатель в настройках). */
    fun setSharing(c: Context, on: Boolean) {
        p(c).edit().putBoolean(K_ASKED, true).putBoolean(K_SHARE, on).apply()
        asking.value = false
    }

    fun setUsing(c: Context, on: Boolean) {
        p(c).edit().putBoolean(K_USE, on).apply()
        use = on
    }

    /** Прочитать скачанный словарь в память (быстро: файл небольшой). */
    fun load(c: Context) {
        if (loaded) return
        loaded = true
        use = using(c)
        val f = File(c.applicationContext.filesDir, FILE)
        if (!f.exists()) return
        try {
            words = parse(f.readText(Charsets.UTF_8)) - disputed(c)
            Log.i(TAG, "loaded ${words.size} words")
        } catch (e: Exception) {
            Log.w(TAG, "load: ${e.message}")
        }
    }

    /** Ударение из общего словаря для слова (строчными) или null. */
    fun lookup(lower: String): String? = if (use) words[lower] else null

    fun parse(text: String): Map<String, String> {
        val m = HashMap<String, String>()
        for (line in text.lineSequence()) {
            if (line.isEmpty() || line[0] == '#') continue
            val tab = line.indexOf('\t')
            if (tab <= 0) continue
            val w = line.substring(0, tab).trim()
            val s = line.substring(tab + 1).trim()
            if (w.isNotEmpty() && plain(s) == plainYo(w)) m[w] = s
        }
        return m
    }

    private const val K_UPDATED = "updated"

    /** «# [name]: value» from the dictionary's head. */
    private fun header(text: String, name: String): String? = text.lineSequence().take(20)
        .firstOrNull { it.startsWith("# $name:") }?.substringAfter(':')?.trim()?.takeIf { it.isNotEmpty() }

    /** «# submit: https://…» из шапки словаря — только https. */
    fun submitUrl(text: String): String? = text.lineSequence().take(20)
        .firstOrNull { it.startsWith("# submit:") }
        ?.substringAfter(':')?.trim()?.takeIf { it.startsWith("https://") && it.length < 300 }

    private val VOWELS = "аеёиоуыэюя"
    private val WORD = Regex("^[а-яё]{2,40}(-[а-яё]{1,40})?$")

    private fun plainYo(s: String) = s.replace('ё', 'е')
    private fun plain(s: String) = s.replace("+", "").replace("́", "").replace('ё', 'е')

    /**
     * Правило личного словаря, которым можно поделиться: одно слово, отличие только в ударении. → (слово, «сл+ово»)
     * или null. Ударение знаком «´» после гласной переводится в «+» перед ней; ровно одно ударение, на гласной.
     */
    fun shareable(item: LexiconItem): Pair<String, String>? {
        if (item.isRegex) return null
        val term = item.term.trim().lowercase()
        if (!WORD.matches(term)) return null
        var r = item.replacement.trim().lowercase()
        // «сте́ны» → «сте+ны»: знак после гласной → «+» перед ней
        val sb = StringBuilder()
        for (ch in r) {
            if (ch == '́' && sb.isNotEmpty()) sb.insert(sb.length - 1, '+') else sb.append(ch)
        }
        r = sb.toString()
        if (r.count { it == '+' } != 1) return null
        val at = r.indexOf('+')
        if (at + 1 >= r.length || r[at + 1] !in VOWELS) return null
        if (plain(r) != plainYo(term)) return null
        if (!WORD.matches(r.replace("+", ""))) return null
        return term to r
    }

    private fun installId(c: Context): String {
        val sp = p(c)
        sp.getString(K_INSTALL, null)?.let { return it }
        val id = java.util.UUID.randomUUID().toString()
        sp.edit().putString(K_INSTALL, id).apply()
        return id
    }

    /** Раз в сутки — скачать общий словарь; раз в 6 часов — отправить новые ударения (если делиться). В фоне. */
    fun sync(c: Context) {
        val app = c.applicationContext
        try { if (using(app)) download(app) } catch (e: Exception) { Log.w(TAG, "download: ${e.message}") }
        try { if (sharing(app)) upload(app) } catch (e: Exception) { Log.w(TAG, "upload: ${e.message}") }
        try { sendDisputes(app) } catch (e: Exception) { Log.w(TAG, "disputes: ${e.message}") }
    }

    private fun download(c: Context, force: Boolean = false) {
        val sp = p(c)
        val now = System.currentTimeMillis()
        if (!force && now - sp.getLong(K_DOWNLOADED, 0L) < DAY) return
        val con = URL(DOWNLOAD_URL).openConnection() as HttpURLConnection
        con.setRequestProperty("User-Agent", "TeraTTS")
        sp.getString(K_ETAG, null)?.let { con.setRequestProperty("If-None-Match", it) }
        con.connectTimeout = 15000; con.readTimeout = 30000
        try {
            when (con.responseCode) {
                304 -> {
                    val local = File(c.filesDir, FILE).takeIf { it.exists() }?.readText(Charsets.UTF_8)
                    // 2.07: "not changed" — but the file here is gone: the whole dictionary is taken again
                    if (local == null) { sp.edit().remove(K_ETAG).apply(); if (!force) download(c, force = true); return }
                    sp.edit().putLong(K_DOWNLOADED, now).apply()
                    local?.let { submitUrl(it) }?.let { sp.edit().putString(K_SUBMIT, it).apply() }
                    return
                }
                200 -> {}
                404 -> { sp.edit().putLong(K_DOWNLOADED, now).apply(); return }   // ещё не собран
                else -> throw IllegalStateException("HTTP ${con.responseCode}")
            }
            val bytes = con.inputStream.use { it.readBytes() }
            // 2.07: only a whole, sound dictionary takes the place of the one checked before: one cut
            // short or broken is not kept (and the next day the whole one is taken again)
            val want = con.getHeaderField("Content-Length")?.toLongOrNull()
            if (want != null && bytes.size.toLong() != want) throw IllegalStateException("cut short: ${bytes.size} of $want")
            val text = bytes.toString(Charsets.UTF_8)
            val m = parse(text)
            if (m.isEmpty() && words.isNotEmpty()) throw IllegalStateException("no words in the new dictionary")
            // 2.08: the head says how many words and of what day: a dictionary cut short (no length from the
            // network) or an older copy (a stale cache) would bring back words taken out — the one here stays
            header(text, "words")?.toIntOrNull()?.let { if (m.size != it) throw IllegalStateException("${m.size} words of $it") }
            val day = header(text, "updated")
            val had = sp.getString(K_UPDATED, null)
            if (day != null && had != null && day < had) throw IllegalStateException("older than the one here: $day < $had")
            submitUrl(text)?.let { sp.edit().putString(K_SUBMIT, it).apply() }
            val f = File(c.filesDir, FILE)
            val tmp = File(c.filesDir, "$FILE.part")
            tmp.writeText(text, Charsets.UTF_8)
            // the file not replaced while the words in memory were: the old file came back at the next
            // start, and "not changed" (ETag) kept it — words taken out of the dictionary returned
            if (!tmp.renameTo(f)) { f.delete(); if (!tmp.renameTo(f)) { tmp.delete(); throw IllegalStateException("not saved") } }
            synchronized(this) { words = m - disputed(c) }
            sp.edit().putLong(K_DOWNLOADED, now).putString(K_ETAG, con.getHeaderField("ETag"))
                .apply { if (day != null) putString(K_UPDATED, day) }.apply()
            Log.i(TAG, "downloaded ${m.size} words")
        } finally {
            con.disconnect()
        }
    }

    private fun upload(c: Context) {
        val sp = p(c)
        val now = System.currentTimeMillis()
        if (now - sp.getLong(K_UPLOADED, 0L) < UPLOAD_EVERY) return
        if (sp.getString(K_SUBMIT, null) == null) download(c, force = true)   // адрес сборщика ещё не известен
        val submit = sp.getString(K_SUBMIT, null) ?: return
        val sentFile = File(c.filesDir, SENT)
        val sent = if (sentFile.exists()) sentFile.readLines(Charsets.UTF_8).toHashSet() else HashSet()
        val pending = LexiconManager.load(c).mapNotNull { shareable(it) }
            .distinctBy { it.first }
            .filter { "${it.first}\t${it.second}" !in sent }
        if (pending.isEmpty()) { sp.edit().putLong(K_UPLOADED, now).apply(); return }
        for (part in pending.chunked(MAX_PER_REQUEST)) {
            val body = JSONObject().put("v", 1).put("install", installId(c))
                .put("words", JSONArray().apply { part.forEach { put(JSONArray().put(it.first).put(it.second)) } })
            val con = URL(submit).openConnection() as HttpURLConnection
            con.requestMethod = "POST"
            con.doOutput = true
            con.setRequestProperty("Content-Type", "application/json; charset=utf-8")
            con.setRequestProperty("User-Agent", "TeraTTS")
            con.connectTimeout = 15000; con.readTimeout = 30000
            try {
                con.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }
                if (con.responseCode != 200) throw IllegalStateException("HTTP ${con.responseCode}")
                con.inputStream.use { it.readBytes() }
            } finally {
                con.disconnect()
            }
            sentFile.appendText(part.joinToString("") { "${it.first}\t${it.second}\n" }, Charsets.UTF_8)
        }
        sp.edit().putLong(K_UPLOADED, now).apply()
        Log.i(TAG, "shared ${pending.size} words")
    }

    // ---- 1.87: просмотр народного словаря и «не согласен» ----
    private const val K_DISPUTED = "disputed"

    /** Все слова словаря: слово → ударение, по алфавиту. */
    fun all(): List<Pair<String, String>> = words.entries.sortedBy { it.key }.map { it.key to it.value }

    /** Слова, с которыми этот человек уже не согласился (не показываются в чтении до перепроверки). */
    fun disputed(c: Context): Set<String> = p(c).getStringSet(K_DISPUTED, null)?.toSet() ?: emptySet()

    /**
     * «Не согласен» со словом: отправить на перепроверку (адрес — рядом с адресом приёма слов) и у себя сразу
     * не применять. Возвращает true, если сборщик принял. Вызывать не из главного потока.
     */
    fun dispute(c: Context, word: String): Boolean {
        val sp = p(c)
        // (together with a dictionary being taken in: it must not put the word back)
        synchronized(this) {
            sp.edit().putStringSet(K_DISPUTED, disputed(c) + word).apply()
            words = words - word
        }
        // 2.07: kept until the collector has it — sent again at the next start (it was lost with no connection)
        sp.edit().putStringSet(K_DISPUTE_UNSENT, unsent(c) + word).apply()
        return sendDisputes(c)
    }

    private const val K_DISPUTE_UNSENT = "dispute_unsent"
    private fun unsent(c: Context): Set<String> = p(c).getStringSet(K_DISPUTE_UNSENT, null)?.toSet() ?: emptySet()

    /** The disputes not yet with the collector, sent together (50 at a time); true — these went. */
    @Synchronized
    private fun sendDisputes(c: Context): Boolean {
        val sp = p(c)
        val left = unsent(c).take(50).toSet()   // the collector takes up to 50 at once
        if (left.isEmpty()) return true
        val submit = sp.getString(K_SUBMIT, null) ?: return false
        val url = submit.substringBeforeLast("/v1/") + "/v1/dispute"
        val body = JSONObject().put("v", 1).put("install", installId(c)).put("words", JSONArray().apply { left.forEach { put(it) } })
        val con = URL(url).openConnection() as HttpURLConnection
        return try {
            con.requestMethod = "POST"
            con.doOutput = true
            con.setRequestProperty("Content-Type", "application/json; charset=utf-8")
            con.setRequestProperty("User-Agent", "TeraTTS")
            con.connectTimeout = 15000; con.readTimeout = 30000
            con.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }
            (con.responseCode == 200).also { ok -> if (ok) sp.edit().putStringSet(K_DISPUTE_UNSENT, unsent(c) - left).apply() }
        } catch (e: Exception) {
            Log.w(TAG, "dispute: ${e.message}"); false
        } finally {
            con.disconnect()
        }
    }
}
