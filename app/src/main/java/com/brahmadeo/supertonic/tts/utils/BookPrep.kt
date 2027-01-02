package com.brahmadeo.supertonic.tts.utils

import android.content.Context
import android.content.Intent
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.RandomAccessFile

/**
 * Audio of the open book made beforehand (dullish, 4PDA): while the phone charges (or has enough
 * battery), chapter after chapter is voiced into files — the same voices, roles and pace as the
 * reading itself. When such a chapter is read, the player plays the file instead of the neural
 * network: as cheap as any audio player, and it never stalls on a phone that cuts the CPU.
 *
 * A chapter is kept as <text hash>.m4a (2.08: .webm, Opus 32 kbit/s, when voiced on the server) (AAC; .wav on a phone without an encoder) with an index
 * (.json): where every phrase starts and, inside it, every sentence (for the highlight), and the
 * "fingerprint" of the settings it was made with. Other settings (another voice, model, roles…) —
 * the file is not used; the chapter is read live and made again. A changed dictionary does not (1.89).
 */
object BookPrep {
    private const val PREFS = "BookPrep"
    private const val KEY_ON = "on"
    private const val KEY_MODE = "mode"
    private const val KEY_MIN_LEVEL = "min_level"
    const val MODE_CHARGING = "charging"
    const val MODE_HALF = "charging_or_half"
    const val ACTION_PREPARE = "PREPARE_BOOK"
    const val ACTION_STOP = "STOP_PREPARE"
    /** 2.07: the chapter in the player made anew (its prepared audio let go; read live from the phrase heard). */
    const val ACTION_REDO_CHAPTER = "PREP_REDO_CHAPTER"
    /** 3.18: the open book saved into files now (the settings' button). */
    const val ACTION_SAVE = "PREP_SAVE_BOOK"
    private const val TAG = "TeraPrep"
    private const val KEY_HOLD = "hold_until"
    private const val HOLD_MS = 3 * 60 * 60_000L

    /** What the preparing does right now, for the settings ("глава 3 из 40 · 37 %"); null — nothing. */
    val now = androidx.compose.runtime.mutableStateOf<String?>(null)

    /** A chapter is being made right now (the engine is working for BookPrep, not for the reading). */
    @Volatile var making = false

    /** Asked for while the book was being read: starts as soon as the reading is paused or stopped. */
    @Volatile var wanted = false

    /** The voice the book is read in (as the player has it): the chapters are made in it. */
    fun voicePath(context: Context): String {
        val prefs = context.getSharedPreferences("SupertonicPrefs", Context.MODE_PRIVATE)
        val voiceDir = File(context.filesDir, "${AssetManager.MODEL_VERSION}/voice_styles")
        return prefs.getString("last_voice_path", "")?.takeIf { it.isNotEmpty() }
            ?: File(voiceDir, prefs.getString("selected_voice", "ru_f1.json") ?: "ru_f1.json").absolutePath
    }

    /**
     * 2.42: the voice book [bookPath] is read in: the open book — the player's; another one (a book waiting in the
     * server queue, the contents of a book not open) — its own (BookVoice), so it is not voiced in another book's voice.
     */
    fun voicePathFor(context: Context, bookPath: String): String {
        if (BookSession.currentPath(context) == bookPath) return voicePath(context)
        val own = BookVoice.get(context, File(bookPath).name)?.voice ?: return voicePath(context)
        val f = File(File(context.filesDir, "${AssetManager.MODEL_VERSION}/voice_styles"), own)
        return if (f.exists()) f.absolutePath else voicePath(context)
    }

    // ---- 3.18: the prepared book saved into files by itself (4PDA: 35 chapters made overnight, and no book in the folder) ----
    private const val KEY_SAVE = "save_ready"
    private const val SAVE_TRIES = 3
    fun saveWhenReady(context: Context) = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY_SAVE, false)
    fun setSaveWhenReady(context: Context, on: Boolean) =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean(KEY_SAVE, on).apply()

    /** What was saved (or tried) of each book: its chapters, the voice and the folder in one mark. */
    private fun saves(c: Context) = c.getSharedPreferences("TeraPrepSaved", Context.MODE_PRIVATE)
    fun saveMark(context: Context, texts: List<String>, voicePath: String): String =
        Integer.toHexString((texts.map { textKey(it) } + File(voicePath).name + "${AudioFolder.tree(context)}").hashCode())
    /** Is there still something to save by itself: not saved so yet, and not failed several times. */
    fun toSave(context: Context, bookPath: String, mark: String): Boolean {
        val was = saves(context).getString(bookDir(context, bookPath).name, null) ?: return true
        return was.substringBefore('|') != mark || (was.substringAfter('|').toIntOrNull() ?: return false) < SAVE_TRIES
    }
    fun saved(context: Context, bookPath: String, mark: String, ok: Boolean) {
        val key = bookDir(context, bookPath).name
        val was = saves(context).getString(key, null)?.takeIf { it.substringBefore('|') == mark }
        val tries = (was?.substringAfter('|')?.toIntOrNull() ?: 0) + 1
        saves(context).edit().putString(key, mark + "|" + if (ok) "saved" else tries).apply()
    }

    /** The voice each file of a saved book was made in (none written down — before 3.18, taken as it is). */
    private fun fileVoices(c: Context) = c.getSharedPreferences("TeraSavedVoices", Context.MODE_PRIVATE)
    fun otherVoice(c: Context, dir: String, name: String, voice: String) =
        fileVoices(c).getString("$dir/$name", null)?.let { it != voice } ?: false
    fun setFileVoice(c: Context, dir: String, name: String, voice: String) =
        fileVoices(c).edit().putString("$dir/$name", voice).apply()

    // ---- 3.18: chapters with a phrase the voice cannot say (made over and over at every start, 4PDA) ----
    private fun fails(c: Context) = c.getSharedPreferences("TeraPrepFails", Context.MODE_PRIVATE)
    /** By the chapter's text and today's settings: another voice or a word put in the dictionary — tried afresh. */
    private fun failKey(c: Context, bookPath: String, text: String, voicePath: String) =
        bookDir(c, bookPath).name + "|" + textKey(text) + "|" + fingerprint(c, voicePath)
    /** How many times the chapter could not be made, and which phrase it was; 0 — made, with these phrases left silent. */
    fun trouble(context: Context, bookPath: String, text: String, voicePath: String): Pair<Int, String>? =
        fails(context).getString(failKey(context, bookPath, text, voicePath), null)
            ?.let { (it.substringBefore('|').toIntOrNull() ?: 0) to it.substringAfter('|') }
    /** The chapter not made ([made] false: once more), or made ([why] — its silent phrases, null — whole). */
    fun setTrouble(context: Context, bookPath: String, text: String, voicePath: String, made: Boolean, why: String?) {
        val key = failKey(context, bookPath, text, voicePath)
        val n = if (made) 0 else (trouble(context, bookPath, text, voicePath)?.first ?: 0) + 1
        if (why == null) { if (fails(context).contains(key)) fails(context).edit().remove(key).apply() }
        else fails(context).edit().putString(key, "$n|$why").apply()
    }
    private fun forgetTrouble(context: Context, dirName: String?) {
        val e = fails(context).edit()
        for (k in fails(context).all.keys) if (dirName == null || k.startsWith("$dirName|")) e.remove(k)
        e.apply()
    }

    /** Stopped from the notification: the system's job does not start it again for a few hours. */
    fun holdOff(context: Context) {
        wanted = false
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putLong(KEY_HOLD, System.currentTimeMillis() + HOLD_MS).apply()
    }

    fun enabled(context: Context) = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY_ON, false)

    // ---- 3.27: books asked for in the library's menu, one after another, with the switch off too ----
    private const val KEY_ASKED = "asked"
    /** Changed with the list below: the library looks at it again. */
    val askedTick = androidx.compose.runtime.mutableIntStateOf(0)
    /** The book (its path) being made now; null — none. */
    val nowBook = androidx.compose.runtime.mutableStateOf<String?>(null)

    @Synchronized fun asked(context: Context): List<String> = try {
        val a = JSONArray(context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY_ASKED, "[]"))
        (0 until a.length()).map { a.getString(it) }.filter { File(it).exists() }
    } catch (e: Exception) { emptyList() }

    @Synchronized fun ask(context: Context, book: String, on: Boolean) {
        val list = (asked(context) - book) + if (on) listOf(book) else emptyList()
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString(KEY_ASKED, JSONArray(list).toString()).apply()
        askedTick.intValue++
        schedule(context)
    }

    /** Is there anything to make: the open book (the switch) or the ones asked for. */
    fun active(context: Context) = enabled(context) || asked(context).isNotEmpty()

    /** The chapter to begin with: the one being read; -1 — the whole book (not begun, or read already). */
    fun startAt(chapter: Int?, share: Float?): Int = if (chapter == null || (share ?: 0f) >= READ_SHARE) -1 else chapter
    fun startAt(context: Context, book: String): Int {
        val here = BookSession.currentIndex(context).takeIf { it >= 0 && BookSession.currentPath(context) == book }
        return startAt(here ?: BookPositions.get(context, File(book).name)?.chapter, BookProgress.savedShare(context, book))
    }

    // ---- the audio of books read: deleted by itself (dullish, 4PDA) ----
    private const val KEY_CLEAN = "clean_read"
    /** A book read this far, and not opened for [CLEAN_DAYS] days, is done with: its audio goes. */
    private const val READ_SHARE = 0.9f
    private const val CLEAN_DAYS = 14

    fun autoClean(context: Context) = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY_CLEAN, false)
    fun setAutoClean(context: Context, on: Boolean) =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean(KEY_CLEAN, on).apply()

    /**
     * The prepared audio no longer needed: of books gone from the library (always), and — if turned
     * on — of books read to 90 % and more and not opened for two weeks. Never the book being read.
     * Returns the bytes freed.
     */
    fun cleanUp(context: Context): Long {
        val base = File(context.getExternalFilesDir(null) ?: context.filesDir, "prepared")
        val dirs = base.listFiles { f -> f.isDirectory } ?: return 0L
        val books = EbookManager.getRecentBooks(context).associateBy { bookDir(context, it.path).name }
        // the library not read (or empty): nothing is taken for gone
        if (books.isEmpty()) return 0L
        val current = BookSession.currentPath(context)
        val on = autoClean(context)
        val wanted = asked(context)
        val now = System.currentTimeMillis()
        var freed = 0L
        for (d in dirs) {
            val book = books[d.name]
            val gone = when {
                book == null -> true
                !on || book.path == current || book.path in wanted -> false
                else -> {
                    val pos = BookPositions.get(context, File(book.path).name)
                    val share = BookProgress.savedShare(context, book.path)
                    pos != null && share != null && share >= READ_SHARE && now - pos.time > CLEAN_DAYS * 24L * 3600_000L &&
                        // (3.27: a book read long ago, its audio asked for lately)
                        now - (d.listFiles()?.maxOfOrNull { it.lastModified() } ?: 0L) > CLEAN_DAYS * 24L * 3600_000L
                }
            }
            if (gone) {
                val size = d.walkTopDown().filter { it.isFile }.sumOf { it.length() }
                if (d.deleteRecursively()) { freed += size; Log.i(TAG, "cleaned ${d.name}: ${size / 1_000_000} MB") }
            }
        }
        return freed
    }
    fun mode(context: Context) = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY_MODE, MODE_CHARGING) ?: MODE_CHARGING

    /**
     * On the charger preparing goes at full speed (the phone's normal priority): the battery is not
     * spent, a long book is voiced in one night. On the battery — slowly, below everything else, so the
     * phone is neither slowed down nor heated (tolyos, 4PDA).
     */
    fun fastNow(context: Context): Boolean = plugged(context)

    /** Off the charger (if chosen): preparing while the battery is at least this full, in per cent. */
    fun minLevel(context: Context) = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getInt(KEY_MIN_LEVEL, 50).coerceIn(20, 95)

    fun setMinLevel(context: Context, v: Int) =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putInt(KEY_MIN_LEVEL, v.coerceIn(20, 95)).apply()

    fun setEnabled(context: Context, on: Boolean) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean(KEY_ON, on).apply()
        schedule(context)
        if (on) kick(context, byHand = true) else stop(context, next = true)
    }

    /** Stops what is being made now (and a start waiting for the reading to stop). [next]: then goes on to the books asked for. */
    fun stop(context: Context, next: Boolean = false) {
        wanted = false
        if (now.value == null) return
        try {
            context.startService(Intent(context, com.brahmadeo.supertonic.tts.service.PlaybackService::class.java).setAction(ACTION_STOP).putExtra("next", next))
        } catch (e: Exception) { Log.w(TAG, "stop: ${e.message}"); now.value = null }
    }

    /** Stopped from the notification a while ago: not started again on its own until the hold is over. */
    fun held(context: Context) = System.currentTimeMillis() < context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getLong(KEY_HOLD, 0L)

    fun setMode(context: Context, mode: String) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString(KEY_MODE, mode).apply()
        schedule(context)
        kick(context, byHand = true)
    }

    /**
     * On the charger: plugged in (mains, USB, wireless). Not "charging": a full battery, or one held
     * at 80 % by the phone's battery care, is not charging, yet the phone is on the charger
     * (SECTORAS, 4PDA: on the charger preparing did not start).
     */
    fun plugged(context: Context): Boolean = try {
        val i = context.registerReceiver(null, android.content.IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        (i?.getIntExtra(android.os.BatteryManager.EXTRA_PLUGGED, 0) ?: 0) != 0
    } catch (e: Exception) {
        context.getSystemService(android.os.BatteryManager::class.java)?.isCharging == true
    }

    /** A phone call (or a messenger's) is on: the phone's audio mode says so, no permission needed. */
    fun inCall(context: Context): Boolean = try {
        val m = (context.getSystemService(Context.AUDIO_SERVICE) as android.media.AudioManager).mode
        m == android.media.AudioManager.MODE_IN_CALL || m == android.media.AudioManager.MODE_IN_COMMUNICATION ||
            m == android.media.AudioManager.MODE_RINGTONE ||
            (android.os.Build.VERSION.SDK_INT >= 30 && m == android.media.AudioManager.MODE_CALL_SCREENING)
    } catch (_: Exception) { false }

    /** Why the phone may not make audio now (for the settings), or null if it may. */
    fun why(context: Context): String? {
        if (!active(context)) return context.getString(com.brahmadeo.supertonic.tts.R.string.prep_why_off)
        if (inCall(context)) return context.getString(com.brahmadeo.supertonic.tts.R.string.prep_why_call)
        if (plugged(context)) return null
        if (mode(context) != MODE_HALF) return context.getString(com.brahmadeo.supertonic.tts.R.string.prep_why_unplugged)
        val bm = context.getSystemService(android.os.BatteryManager::class.java)
        val level = bm?.getIntProperty(android.os.BatteryManager.BATTERY_PROPERTY_CAPACITY) ?: 0
        if (level < minLevel(context)) return context.getString(com.brahmadeo.supertonic.tts.R.string.prep_why_low, minLevel(context))
        val saver = (context.getSystemService(Context.POWER_SERVICE) as? android.os.PowerManager)?.isPowerSaveMode == true
        if (saver) return context.getString(com.brahmadeo.supertonic.tts.R.string.prep_why_saver)
        return null
    }

    /** May the phone make audio now: on the charger, or (if chosen) at least half the battery and no power saving. */
    fun conditionsOk(context: Context): Boolean = why(context) == null

    /**
     * May the app start working when it is closed (Android 12+: only an app let off battery
     * optimisation may start its foreground work from the background — the system's job on the
     * charger, or after the reading has stopped).
     */
    fun mayRunInBackground(context: Context): Boolean =
        android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.S ||
            (context.getSystemService(Context.POWER_SERVICE) as? android.os.PowerManager)
                ?.isIgnoringBatteryOptimizations(context.packageName) == true

    /** Asks Android to let the app work in the background (the system's dialog). */
    fun askBackground(context: Context) {
        try {
            context.startActivity(Intent(android.provider.Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                android.net.Uri.parse("package:" + context.packageName)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        } catch (e: Exception) {
            try { context.startActivity(Intent(android.provider.Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) } catch (_: Exception) { }
        }
    }

    /** How the last preparing ended ("18:40 — Остановлено: телефон отключён от зарядки."), kept for the settings. */
    fun setNote(context: Context, text: String) {
        val time = java.text.SimpleDateFormat("HH:mm", java.util.Locale.getDefault()).format(java.util.Date())
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString("note", "$time — $text").apply()
    }

    fun note(context: Context): String? = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString("note", null)

    // ---- the system's job: looks every 15 minutes (only on charge, if so chosen) ----
    private const val JOB_ID = 7341

    fun schedule(context: Context) {
        val js = context.getSystemService(android.app.job.JobScheduler::class.java) ?: return
        js.cancel(JOB_ID)
        if (!active(context)) return
        val b = android.app.job.JobInfo.Builder(JOB_ID,
            android.content.ComponentName(context, com.brahmadeo.supertonic.tts.service.PrepJobService::class.java))
            .setPeriodic(15 * 60_000L)
            .setPersisted(true)
        if (mode(context) == MODE_CHARGING) b.setRequiresCharging(true)
        try { js.schedule(b.build()) } catch (e: Exception) { Log.w(TAG, "schedule: ${e.message}") }
    }

    /**
     * Starts making audio now, if allowed (the service decides what there is to do). [byHand]: from
     * the settings — then also after a stop from the notification, and the settings show it at once.
     */
    fun kick(context: Context, byHand: Boolean = false) {
        if (!conditionsOk(context)) return
        val p = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        if (byHand) p.edit().remove(KEY_HOLD).apply()
        else if (System.currentTimeMillis() < p.getLong(KEY_HOLD, 0L)) return
        if (byHand && now.value == null) now.value = context.getString(com.brahmadeo.supertonic.tts.R.string.prep_starting)
        try {
            val i = Intent(context, com.brahmadeo.supertonic.tts.service.PlaybackService::class.java).setAction(ACTION_PREPARE)
                .putExtra("by_hand", byHand)
            androidx.core.content.ContextCompat.startForegroundService(context, i)
        } catch (e: Exception) {
            // Android 12+: not from the background unless the app may ignore battery optimisation
            Log.w(TAG, "start: ${e.message}")
            if (byHand) now.value = null
        }
    }

    /** 3.18: the open book into files now; chapters not made yet are voiced first (as «Сохранить» in the player does). */
    fun saveNow(context: Context) {
        now.value = context.getString(com.brahmadeo.supertonic.tts.R.string.notif_exporting)
        try {
            androidx.core.content.ContextCompat.startForegroundService(context,
                Intent(context, com.brahmadeo.supertonic.tts.service.PlaybackService::class.java).setAction(ACTION_SAVE))
        } catch (e: Exception) { Log.w(TAG, "save: ${e.message}"); now.value = null }
    }

    // ---- where and what ----
    fun bookDir(context: Context, bookPath: String): File {
        val base = context.getExternalFilesDir(null) ?: context.filesDir
        return File(base, "prepared/" + Integer.toHexString(File(bookPath).name.hashCode()))
    }

    fun textKey(text: String) = Integer.toHexString(text.hashCode()) + "_" + text.length

    /**
     * 2.16: each voice keeps its own files of a chapter (owner: a book voiced on the server in Pocket, then
     * listened to with Ванёк for a while — the phone made Ванёк's chapters over the server's). A chapter's
     * files are "<text key>.<voice tag>.json/.m4a/.mp4"; the tag is the engine, the voice and the Pocket
     * model it was made with. Files from before 2.16 ("<text key>.json") are still found and kept until the
     * same voice makes the chapter anew.
     */
    private val VOICE_KEYS = listOf("модель", "голос", "модель Pocket")
    fun voiceTag(made: List<Pair<String, String>>): String =
        (if (made.any { it.first == "сноски" }) "n" else "") + Integer.toHexString(VOICE_KEYS.joinToString("|") { k -> k + "=" + (made.firstOrNull { it.first == k }?.second ?: "") }.hashCode())
    private fun voiceTag(made: JSONObject?): String =
        voiceTag((VOICE_KEYS + "сноски").mapNotNull { k -> made?.optString(k, "")?.takeIf { it.isNotEmpty() }?.let { k to it } })
    /** Where the chapter [text]'s audio made with [made] is kept. */
    fun chapterAudio(context: Context, bookPath: String, text: String, made: List<Pair<String, String>>, ext: String): File =
        File(bookDir(context, bookPath), textKey(text) + "." + voiceTag(made) + "." + ext)
    /** The chapter's indexes that may be for [voicePath]: its own first, then one from before 2.16. */
    private fun indexFiles(context: Context, bookPath: String, text: String, voicePath: String): Sequence<File> = sequence {
        val dir = bookDir(context, bookPath)
        val key = textKey(text)
        val notes = BookSpeech.hasNotes(context, File(bookPath).name, text)
        val now = settings(context, voicePath, notes)
        val tag = voiceTag(now)
        val own = listOfNotNull(File(dir, "$key.$tag.json"), if (notes) null else File(dir, "$key.json")).filter { it.isFile }
        val named = own.filter { it.name != "$key.json" }
        yieldAll(named)
        // 3.32: up to 3.31 the name was by the main voice, whoever read the narration: found by what is written inside
        // (looked for only when its own does not fit: the caller goes on to the next)
        if (now.toMap()["роли"] == "true") yieldAll(dir.listFiles { f -> f.name.startsWith("$key.") && f.name.endsWith(".json") && f.name != "$key.json" }.orEmpty()
            .filter { it !in named && heardTag(it) == tag }.sortedByDescending { it.lastModified() })
        yieldAll(own - named.toSet())
    }

    /** The voice's tag of the index [f] by the voices heard in it (3.32); null — not told. */
    private fun heardTag(f: File): String? = try {
        val o = JSONObject(f.readText()).optJSONObject("settings")
        if (o == null) null else voiceTag(heard(o.keys().asSequence().map { it to o.optString(it) }.toList()))
    } catch (_: Exception) { null }

    /** 3.32: whether any audio of the chapter [text] is there at all (a quick look, before [find]). */
    fun anyMade(context: Context, bookPath: String, text: String): Boolean {
        val key = textKey(text)
        return bookDir(context, bookPath).listFiles { f -> f.name.startsWith("$key.") && f.name.endsWith(".json") }.orEmpty().isNotEmpty()
    }

    /**
     * 2.37 (contents, as Libby shows what is downloaded): how long the made audio of chapter [raw] (its text as
     * the book gives it) lasts for today's voice and settings, in seconds; null — not made for them.
     */
    fun readySeconds(context: Context, bookPath: String, raw: String, voicePath: String, lang: String = "ru"): Double? {
        val t = raw.trim()
        val text = if (lang.lowercase().startsWith("ko") || t.endsWith(" .")) t else "$t ."
        val dir = bookDir(context, bookPath)
        val fps = fingerprints(context, voicePath)
        val now = settings(context, voicePath, BookSpeech.hasNotes(context, File(bookPath).name, text))
        for (json in indexFiles(context, bookPath, text, voicePath)) try {
            val o = JSONObject(json.readText())
            if (!fits(o, fps, now)) continue
            val audio = File(dir, o.getString("file"))
            if (!audio.isFile || audio.extension == "webm") continue
            val st = o.getJSONArray("starts")
            if (st.length() < 2) continue
            return st.getLong(st.length() - 1).toDouble() / o.getInt("rate")
        } catch (_: Exception) { }
        return null
    }

    /**
     * 2.38: 2.37 set a chapter's old audio aside («….old») while the new one took its name; stopped midway, the old
     * one stayed aside. It comes back to its name (the index was still the old one's).
     */
    fun recoverAside(context: Context, bookPath: String, text: String, made: List<Pair<String, String>>) {
        for (x in listOf("mp4", "m4a")) {
            val target = chapterAudio(context, bookPath, text, made, x)
            val aside = File(target.path + ".old")
            if (!aside.isFile) continue
            // the index written after the new audio came: it is the new one's (stopped just before the old went)
            val json = File(bookDir(context, bookPath), "${textKey(text)}.${voiceTag(made)}.json")
            if (target.isFile && json.isFile && json.lastModified() >= target.lastModified()) aside.delete()
            else { target.delete(); aside.renameTo(target) }
        }
    }

    /** 2.36: when the chapter's index for [voicePath] was written (0 — none): for the server's «заново». */
    fun madeAt(context: Context, bookPath: String, text: String, voicePath: String): Long =
        indexFiles(context, bookPath, text, voicePath).firstOrNull()?.lastModified() ?: 0L

    /** All the settings that change how a chapter sounds (and the voice it is read in). */
    fun fingerprint(context: Context, voicePath: String): String =
        Integer.toHexString(settings(context, voicePath).joinToString("|") { it.second }.hashCode())

    /**
     * Fingerprints a chapter made with today's settings may carry: today's, and that of 1.24–1.26
     * (quality and cleaning always in it) — chapters made then are good too.
     */
    fun fingerprints(context: Context, voicePath: String): Set<String> {
        val p = PunctuationPrefs
        val all = settings(context, voicePath)
        // the slow Pocket model came after 1.26: nothing made before was made with it
        if (all.any { it.first == "модель Pocket" }) return setOf(fingerprint(context, voicePath))
        val base = all.filter { it.first != "качество звука" && it.first != "очистка звука" }
        val i = base.indexOfFirst { it.first == "яркость" } + 1
        val old = base.map { it.second }.toMutableList().apply {
            addAll(i, listOf(p.shtormSteps.toString(), (p.shtormDenoise != p.DENOISE_OFF).toString()))
        }
        return setOf(fingerprint(context, voicePath), Integer.toHexString(old.joinToString("|").hashCode()))
    }

    /**
     * 1.89: settings that do not take a made chapter away. A word put in the dictionary must not throw
     * away a whole book made beforehand (4PDA: «из-за одного слова удаляется запись всей книги»):
     * chapters already made stay as they are, the rest are made with the new dictionary; to have
     * the whole book made anew — «Озвучить эту книгу заново».
     */
    private val KEEPS_MADE = setOf("словарь", "свой словарь", "слитное чтение")

    /** 3.30: who reads whom: chapters that differ in it are not put into one file by «Озвучить и сохранить». */
    private val WHO = setOf("голоса персонажей", "мужской голос", "женский голос", "голос рассказчика", "голос прочих", "число главных персонажей",
        "голос главного героя", "голос главной героини", "повествование от первого лица", "только два голоса")
    internal fun sameVoices(was: Map<String, String>, now: Map<String, String>): Boolean {
        if (was["роли"] != now["роли"]) return false
        return now["роли"] != "true" || WHO.all { whoReads(it, was) == whoReads(it, now) }
    }

    /**
     * 3.31: the setting [k] of [s] as it is heard: the narrator's voice chosen by name and the same voice as «как на
     * главном экране» (empty) are one. A chapter made with the one was not taken with the other: the narrator changed
     * for another voice and back (by its name), and the book was voiced live though it lay ready.
     */
    internal fun whoReads(k: String, s: Map<String, String>): String? {
        val v = s[k]
        if (k != "голос рассказчика") return v
        // (3.32: the voice itself, not «as the main one»: the main voice changed is another narrator)
        val two = s["только два голоса"]?.substringBefore('/')       // «Только два голоса»: the first of them
        return (if (s["роли"] == "false") s["голос"] else if (two != null) two.ifEmpty { s["голос"] } else if (v.isNullOrEmpty()) s["голос"] else v)?.substringBeforeLast('.') ?: ""
    }

    /** 3.31: who reads now: the player's screen, come back from the settings, goes on in the voices chosen there. */
    fun readers(context: Context, voicePath: String): String =
        settings(context, voicePath).toMap().let { s -> (WHO + "роли").joinToString("|") { k -> whoReads(k, s) ?: "" } }

    /** A chapter's index [o] fits today's settings [now] (dictionary changes aside). */
    private fun fits(o: JSONObject, fps: Set<String>, now: List<Pair<String, String>>): Boolean {
        if (now.none { it.first == "сноски" } && o.optString("fp") in fps) return true
        val was = o.optJSONObject("settings") ?: return false
        return fits(was.keys().asSequence().associateWith { was.optString(it, "\u0000") }, now.toMap())
    }

    internal fun fits(was: Map<String, String>, now: Map<String, String>): Boolean {
        val before = heard(was.toList()).filter { it.first !in KEEPS_MADE }.toMap()
        val today = heard(now.toList()).filter { it.first !in KEEPS_MADE }.toMap()
        return before.keys == today.keys && today.keys.all { whoReads(it, before) == whoReads(it, today) }
    }

    /**
     * 2.07: one chapter's prepared audio let go: it is read live and made again (its stress put right).
     * [made] given (2.16): only that voice's files (a file cut short, a server chapter that did not save);
     * null: every voice's (the stress put right concerns them all).
     */
    fun deleteChapter(context: Context, bookPath: String, text: String, made: List<Pair<String, String>>? = null): Boolean {
        val dir = bookDir(context, bookPath)
        val key = textKey(text)
        val legacy = File(dir, "$key.json")
        val legacyMine = legacy.isFile && (made == null ||
            try { voiceTag(JSONObject(legacy.readText()).optJSONObject("settings")) == voiceTag(made) } catch (e: Exception) { true })
        var had = false
        if (legacyMine) {
            val audio = try { JSONObject(legacy.readText()).optString("file") } catch (e: Exception) { "" }
            had = true
            legacy.delete()
            for (x in listOf("m4a", "webm", "mp4")) File(dir, "$key.$x").delete()
            if (audio.isNotEmpty()) File(dir, audio).delete()
        }
        // (3.32: and one named by the main voice of its day, read by these same voices)
        val own = made != null && File(dir, "$key.${voiceTag(made)}.json").isFile
        if (made != null && !own && !legacyMine) dir.listFiles { f -> f.name.startsWith("$key.") && f.name.endsWith(".json") && f.name != "$key.json" }
            ?.filter { heardTag(it) == voiceTag(heard(made)) }?.forEach { f ->
                had = true
                val stem = f.name.removeSuffix("json")
                try { JSONObject(f.readText()).optString("file").takeIf { it.startsWith(key) }?.let { File(dir, it).delete() } } catch (_: Exception) { }
                dir.listFiles { x -> x.name.startsWith(stem) }?.forEach { it.delete() }
            }
        val prefix = if (made == null) "$key." else "$key.${voiceTag(made)}."
        dir.listFiles { f -> f.name.startsWith(prefix) && f.name.count { it == '.' } >= 2 }?.forEach { f ->
            if (f.name.endsWith(".json")) had = true
            f.delete()
        }
        return had
    }

    /** The prepared audio of one book only (the open one): it is made again with today's settings. */
    fun deleteBook(context: Context, bookPath: String) {
        bookDir(context, bookPath).deleteRecursively()
        forgetTrouble(context, bookDir(context, bookPath).name)
    }

    /**
     * The settings a chapter is made with, each with what it is called in the settings (for "made
     * with another voice"). What was added later (quality, cleaning) counts only when it is not
     * as it was before: chapters prepared before it came in stay good (1.24–1.25 made every
     * prepared chapter useless — read live again, the phone heating up).
     */
    fun settings(context: Context, voicePath: String, notes: Boolean = false): List<Pair<String, String>> {
        val raw = settingsAsSet(context, voicePath, notes)
        val n = RolePrefs.narratorVoice(context)
        // (a narrator's voice no longer there: the main one reads, see PlaybackService.voicePlan)
        return if (n.isEmpty() || RolePrefs.pathOf(context, n) == null) raw else heard(raw)
    }

    /**
     * 3.32: with roles on and the narrator's voice chosen apart, the main voice is heard nowhere — but it was in a
     * chapter's settings and in its file's name: another main voice chosen, and the book lay ready and was voiced
     * live. In the settings the main voice is now the one that reads the narration.
     */
    internal fun heard(s: List<Pair<String, String>>): List<Pair<String, String>> {
        val m = s.toMap()
        val n = m["голос рассказчика"]
        if (m["роли"] != "true" || n.isNullOrEmpty() || "только два голоса" in m) return s
        val ext = m["голос"]?.substringAfterLast('.', "").orEmpty()
        val file = if (ext.isEmpty()) n else n.substringBeforeLast('.') + "." + ext
        return s.map { (k, v) -> k to when (k) { "голос" -> file; "голос рассказчика" -> ""; else -> v } }
    }

    /** The settings as they stand on the screens (up to 3.31 chapters were named and kept by them). */
    private fun settingsAsSet(context: Context, voicePath: String, notes: Boolean = false): List<Pair<String, String>> {
        val p = PunctuationPrefs
        val r = RolePrefs
        val lex = File(context.filesDir, "user_lexicon.json").let { "${it.length()}:${it.lastModified()}" }
        val voice = File(AssetManager.voiceForEngine(voicePath.substringBefore(';'))).name
        val list = arrayListOf<Pair<String, Any?>>(
            "модель" to AssetManager.engine(context), "точность" to AssetManager.shtormPrecision(context),
            "учитель" to AssetManager.teacherOn(context),
            "голос" to voice, "роли" to r.enabled(context), "голоса персонажей" to r.charactersEnabled(context),
            "мужской голос" to r.maleVoice(context), "женский голос" to r.femaleVoice(context),
            "голос рассказчика" to r.narratorVoice(context), "голос прочих" to r.unknownVoice(context),
            "число главных персонажей" to r.mainCount(context),
            "выразительность" to p.noiseScale, "паузы" to p.pauseScale, "пауза абзаца" to p.paragraphPause,
            "живость" to p.shtormLiveliness, "яркость" to p.shtormBrightness,
            "паузы ?!" to p.tightQuestionExclamation, "паузы ,." to p.tightCommasAndPeriods,
            "замена запятых" to AssetManager.commaQuotes,
            "словарь" to LexiconManager.isEnabled(), "свой словарь" to lex,
            "английские слова" to EnglishTranscriber.let { it.load(context); it.enabled }
        )
        if (notes) list.add("сноски" to true)
        if (p.shtormSteps != 1) list.add("качество звука" to p.shtormSteps)
        if (AssetManager.engine(context) == AssetManager.ENGINE_VANYA) list.add("выразительность Ванька" to p.vanyaPitchRange)
        if (AssetManager.engine(context) == AssetManager.ENGINE_SHTORM && AssetManager.shtormVariant(context) != AssetManager.VARIANT_FAST)
            list.add("модель Pocket" to AssetManager.shtormVariant(context))
        // 3.24: (a chapter made before it was switched on or off stays, see KEEPS_MADE)
        if (AssetManager.engine(context) == AssetManager.ENGINE_SHTORM && AssetManager.shtormFastOn(context) && p.shtormLinked)
            list.add("слитное чтение" to "слитно")
        // 1.34: the main hero's / heroine's voices (only when set: chapters made before stay good)
        r.heroVoice(context, false).takeIf { it.isNotEmpty() }?.let { list.add("голос главного героя" to it) }
        r.heroVoice(context, true).takeIf { it.isNotEmpty() }?.let { list.add("голос главной героини" to it) }
        // 1.52: a first-person book's narration in the teller's voice (only when off: chapters made before stay good)
        if (!r.tellerVoice(context)) list.add("повествование от первого лица" to "голосом рассказчика")
        // 1.86: «Только два голоса» (only when on: chapters made before stay good)
        if (r.enabled(context) && r.twoVoices(context))
            list.add("только два голоса" to "${r.twoVoice(context, false)}/${r.twoVoice(context, true)}")
        if (p.shtormDenoise != p.DENOISE_OFF) list.add("очистка звука" to true)
        return list.map { (k, v) -> k to v.toString() }
    }

    /** How the chapter being read is voiced, for the player and the notification; null — no preparing in play. */
    val source = androidx.compose.runtime.mutableStateOf<String?>(null)

    /**
     * Why the chapter [text] cannot be played from a file now: not made yet; made with other
     * settings (which, for chapters made from 1.26 on); or its text is not the same.
     */
    fun whyNot(context: Context, bookPath: String, text: String, phrases: Int, voicePath: String): String {
        val json = indexFiles(context, bookPath, text, voicePath).firstOrNull()
            ?: return context.getString(if (anyMade(context, bookPath, text)) com.brahmadeo.supertonic.tts.R.string.src_other_voice
                else com.brahmadeo.supertonic.tts.R.string.src_not_made)
        return try {
            val o = JSONObject(json.readText())
            val now = settings(context, voicePath, BookSpeech.hasNotes(context, File(bookPath).name, text))
            if (!fits(o, fingerprints(context, voicePath), now)) {
                val was = o.optJSONObject("settings")?.let { w -> heard(w.keys().asSequence().map { it to w.optString(it) }.toList()).toMap() }
                val changed = if (was == null) emptyList() else now
                    .filter { (k, v) -> k !in KEEPS_MADE && was[k].orEmpty() != v }.map { it.first } +
                    was.keys.filter { k -> k !in KEEPS_MADE && now.none { it.first == k } }
                if (changed.isEmpty()) context.getString(com.brahmadeo.supertonic.tts.R.string.src_other_settings)
                else context.getString(com.brahmadeo.supertonic.tts.R.string.src_other_settings_list, changed.distinct().take(3).joinToString(", "))
            } else if (o.getInt("phrases") != phrases) context.getString(com.brahmadeo.supertonic.tts.R.string.src_other_text)
            else context.getString(com.brahmadeo.supertonic.tts.R.string.src_not_made)
        } catch (e: Exception) { context.getString(com.brahmadeo.supertonic.tts.R.string.src_not_made) }
    }

    /** One prepared chapter: phrase i lies at samples [start[i], start[i+1]); [subs]: its sentences. */
    class Index(val file: File, val rate: Int, val starts: LongArray, val subs: List<List<Pair<Int, Long>>>) {
        /**
         * 2.07: the rate the samples really are at. Chapters voiced on the server before 12.12.2026 were
         * labelled 24 kHz (Pocket's own rate) while holding the engine's 44.1 kHz: right in the player
         * (it plays at the engine's rate), 1.84x slow outside it — such a chapter is saved at its real rate.
         * [rate] stays what the file says: the reader seeks in the file's own time.
         */
        val pcmRate: Int get() = if (rate == 24_000) 44_100 else rate
    }

    /** The chapter [text] of [bookPath], made with these settings, if it is there whole. */
    fun find(context: Context, bookPath: String, text: String, phrases: Int, voicePath: String): Index? {
        val dir = bookDir(context, bookPath)
        val fps = fingerprints(context, voicePath)
        val now = settings(context, voicePath, BookSpeech.hasNotes(context, File(bookPath).name, text))
        // 2.16: this voice's own index, or one from before 2.16 (whichever fits)
        for (json in indexFiles(context, bookPath, text, voicePath)) {
            findIn(dir, json, fps, now, phrases)?.let { return it }
        }
        return null
    }

    private fun findIn(dir: File, json: File, fps: Set<String>, now: List<Pair<String, String>>, phrases: Int): Index? {
        return try {
            val o = JSONObject(json.readText())
            if (!fits(o, fps, now) || o.getInt("phrases") != phrases) return null
            open(dir, o)
        } catch (e: Exception) { Log.w(TAG, "index: ${e.message}"); null }
    }

    /** The chapter an index [o] in [dir] describes; null — its audio is not there whole. [anyFile]: read from end to end only. */
    private fun open(dir: File, o: JSONObject, anyFile: Boolean = false): Index? {
        return try {
            val phrases = o.getInt("phrases")
            val audio = File(dir, o.getString("file"))
            if (!audio.isFile) return null
            // 2.12: Opus in WebM (2.08–2.11) seeks badly on some phones (silence): read live; the server's
            // Opus now comes in MP4, which seeks as AAC does
            if (audio.extension == "webm" && !anyFile) return null
            val st = o.getJSONArray("starts")
            val starts = LongArray(st.length()) { st.getLong(it) }
            val sb = o.getJSONArray("subs")
            val subs = (0 until sb.length()).map { i ->
                val a = sb.getJSONArray(i)
                (0 until a.length()).map { k -> val e = a.getJSONArray(k); e.getInt(0) to e.getLong(1) }
            }
            if (starts.size != phrases + 1) null else Index(audio, o.getInt("rate"), starts, subs)
        } catch (e: Exception) { Log.w(TAG, "index: ${e.message}"); null }
    }

    /** The chapters of a book that have their audio on the phone ([chapters]: null — has none); [otherVoice]: not in today's voice. */
    class Ready(val chapters: List<Index?>, val otherVoice: Boolean) {
        val count get() = chapters.count { it != null }
        val seconds get() = chapters.sumOf { x -> if (x == null) 0.0 else x.starts.last().toDouble() / x.pcmRate }
    }

    /**
     * 3.28: the audio there is of the chapters [raws] (their texts as the book gives them), all in one voice: the one that
     * has the most of them, today's if it has as many. Settings changed since (pauses, the dictionary…) do not matter:
     * the book is saved as it was made, nothing is voiced again. [onlyToday]: what there is in today's voices, no other.
     */
    fun ready(context: Context, bookPath: String, raws: List<String>, voicePath: String, onlyToday: Boolean = false): Ready {
        val dir = bookDir(context, bookPath)
        val nowSet = settings(context, voicePath)
        val today = voiceTag(nowSet)
        // (3.32: the voice by what is written inside, see heard(): up to 3.31 the file's name was by the main voice)
        // chapter → voice → its index (a chapter's notes read aloud: «n» before the voice's tag, the same voice)
        val files = HashMap<String, HashMap<String, File>>()
        val every = HashMap<Pair<String, String>, ArrayList<File>>()     // (with notes and without)
        dir.listFiles { f -> f.isFile && f.name.endsWith(".json") }?.sortedBy { it.name }?.forEach { f ->
            val parts = f.name.split('.')
            val tag = if (parts.size >= 3) heardTag(f) ?: parts[1]
                else try { voiceTag(JSONObject(f.readText()).optJSONObject("settings")) } catch (e: Exception) { return@forEach }
            val of = files.getOrPut(parts[0]) { HashMap() }
            val voice = tag.removePrefix("n")
            every.getOrPut(parts[0] to voice) { ArrayList() }.add(f)
            // (one from before 2.16 only if there is no newer one)
            if (parts.size >= 3 || voice !in of) of[voice] = f
        }
        val keys = raws.map { raw -> raw.trim().let { t -> textKey(if (t.endsWith(" .")) t else "$t .") } }
        fun index(f: File, mine: Boolean): Index? = try {
            val o = JSONObject(f.readText())
            val was = if (mine) o.optJSONObject("settings") else null
            if (was != null && !sameVoices(was.keys().asSequence().associateWith { was.optString(it) }, nowSet.toMap())) null
            else open(dir, o, anyFile = true)
        } catch (e: Exception) { null }
        if (onlyToday) return Ready(keys.map { k -> every[k to today]?.asReversed()?.firstNotNullOfOrNull { index(it, true) } }, false)
        fun of(voice: String) = keys.map { k -> files[k]?.get(voice)?.let { index(it, false) } }
        val voices = keys.flatMap { files[it]?.keys.orEmpty() }.toSet()
        val best = voices.map { v -> v to of(v) }
            .maxWithOrNull(compareBy({ (_, l) -> l.count { it != null } }, { (v, _) -> if (v == today) 1 else 0 }))
        return if (best == null) Ready(keys.map { null }, false) else Ready(best.second, best.first != today)
    }

    /** Writes the index of a chapter just made into [audio]. */
    /**
     * [madeWith]: the settings when the chapter was begun ([settings]) — a setting changed while it
     * was being made (roles turned off) must not give it today's fingerprint.
     */
    fun saveIndex(context: Context, bookPath: String, text: String, audio: File, rate: Int, starts: List<Long>,
                  subs: List<List<Pair<Int, Long>>>, voicePath: String, madeWith: List<Pair<String, String>>? = null): Boolean {
        val list = madeWith ?: settings(context, voicePath)
        val made = JSONObject().apply { list.forEach { (k, v) -> put(k, v) } }
        val o = JSONObject()
            .put("fp", Integer.toHexString(list.joinToString("|") { it.second }.hashCode())).put("settings", made).put("phrases", starts.size - 1).put("rate", rate)
            .put("file", audio.name)
            .put("starts", JSONArray(starts))
            .put("subs", JSONArray(subs.map { s -> JSONArray(s.map { (c, at) -> JSONArray(listOf(c, at)) }) }))
        val dir = bookDir(context, bookPath)
        val key = textKey(text)
        val tag = voiceTag(list)
        val f = File(dir, "$key.$tag.json")
        val part = File(f.path + ".part")
        // 2.38: the audio the index pointed to until now (it may have a name of its own: a server chapter)
        val before = try { if (f.isFile) JSONObject(f.readText()).optString("file") else "" } catch (_: Exception) { "" }
        // 2.08: false if it could not be written (full memory): the chapter is not ready then
        val ok = try {
            part.writeText(o.toString())
            part.renameTo(f) || run { part.delete(); false }
        } catch (e: Exception) { Log.w(TAG, "index not saved: ${e.message}"); part.delete(); false }
        if (ok) {
            // the same voice's older files of this chapter go (another extension; one from before 2.16);
            // other voices' stay
            for (x in listOf("m4a", "mp4", "webm")) File(dir, "$key.$tag.$x").takeIf { it.name != audio.name }?.delete()
            // 2.38: the old audio of its own name, and what a stop midway left of this chapter in this voice
            if (before.isNotEmpty() && before != audio.name) File(dir, before).delete()
            dir.listFiles { x -> x.name.startsWith("$key.$tag.") && x.name != audio.name && x.name != f.name &&
                (Regex("\\.s[0-9a-z]+\\.(mp4|m4a)$").containsMatchIn(x.name) || x.name.endsWith(".old") || x.name.contains(".new.")) }
                ?.forEach { it.delete() }
            val legacy = File(dir, "$key.json")
            if (legacy.isFile) try {
                val lo = JSONObject(legacy.readText())
                if (voiceTag(lo.optJSONObject("settings")) == tag) {
                    lo.optString("file").takeIf { it.isNotEmpty() && it != audio.name }?.let { File(dir, it).delete() }
                    legacy.delete()
                }
            } catch (_: Exception) { }
        }
        return ok
    }

    /**
     * 2.08: a chapter just saved can really be read: the file gives its first and its last phrase whole
     * (to the very end: a file cut short gave a fiftieth of the last phrase and passed). Only then is
     * the server's copy let go. (A few ms may be missing: the codec's own delay.)
     */
    fun readable(index: Index): Boolean {
        if (!index.file.isFile || index.file.length() == 0L || index.starts.size < 2) return false
        val r = Reader(index)
        val t0 = android.os.SystemClock.elapsedRealtime()
        return try {
            val last = index.starts.size - 2
            listOf(0, last).distinct().all { i ->
                val want = index.starts[i + 1] - index.starts[i]
                val got = (r.phrase(i) ?: return@all false).sumOf { it.second.size.toLong() } / 2
                got >= want - maxOf(want / 20, 1024L)
            }.let { whole ->
                // 2.12: and quickly: a file this phone reaches the end of only slowly (cannot seek in it)
                // would be silence for seconds at every jump in the chapter
                val ms = android.os.SystemClock.elapsedRealtime() - t0
                if (!whole) Log.w(TAG, "not readable whole: ${index.file.name}")
                if (ms > 5_000) Log.w(TAG, "read too slowly: ${index.file.name}, $ms ms")
                whole && ms <= 5_000
            }
        } catch (e: Exception) { false } finally { r.close() }
    }

    /** Chapters of [bookPath] ready with today's settings, and the space all prepared audio takes. */
    fun status(context: Context, bookPath: String, voicePath: String): Pair<Int, Long> {
        val fp = fingerprints(context, voicePath)
        val now = settings(context, voicePath)
        val keys = BookProgress.chapterKeys(context, bookPath)
        val ready = bookDir(context, bookPath).listFiles { f -> f.name.endsWith(".json") }?.count { f ->
            val key = f.name.substringBefore('.')
            if (keys != null && key !in keys) return@count false
            val notes = BookSpeech.hasKey(context, File(bookPath).name, key)
            try { fits(JSONObject(f.readText()), fp, if (notes) now + ("сноски" to "true") else now) }
            catch (e: Exception) { false }
        } ?: 0
        val bytes = File(context.getExternalFilesDir(null) ?: context.filesDir, "prepared")
            .walkTopDown().filter { it.isFile }.sumOf { it.length() }
        return ready to bytes
    }

    /** Frees the space: every prepared chapter of every book. */
    fun deleteAll(context: Context) {
        File(context.getExternalFilesDir(null) ?: context.filesDir, "prepared").deleteRecursively()
        forgetTrouble(context, null)
    }

    /**
     * Reads a prepared chapter phrase by phrase, decoding the file once from where reading starts.
     * [phrase] returns the phrase's sentences as PCM 16-bit, each with where it starts in the phrase
     * text (for the highlight); null if the file cannot be read (then the phrase is voiced live).
     */
    class Reader(private val index: Index, private val log: ((String) -> Unit)? = null) {
        private var ex: MediaExtractor? = null
        private var codec: MediaCodec? = null
        private var wav: RandomAccessFile? = null
        private var pos = -1L                       // the next sample the stream gives
        private val pending = java.io.ByteArrayOutputStream()
        private var eos = false
        // 2.08: a file at another rate than the index (Opus: always 48 kHz) is brought to the index's rate
        private var resampler: PcmResampler? = null
        private var inEos = false   // the file's end handed to the codec (once: more after it threw)

        private fun openAt(sample: Long) {
            close()
            pending.reset(); eos = false; inEos = false
            if (index.file.name.endsWith(".wav")) {
                wav = RandomAccessFile(index.file, "r").also { it.seek(44 + sample * 2) }
                pos = sample
                return
            }
            val t0 = android.os.SystemClock.elapsedRealtime()
            // (kept at once: an error below leaves nothing open)
            val e = MediaExtractor().also { ex = it; it.setDataSource(index.file.path) }
            e.selectTrack(0)
            val wantUs = sample * 1_000_000L / index.rate
            e.seekTo(wantUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
            val landedUs = e.sampleTime
            val fmt = e.getTrackFormat(0)
            val fileRate = if (fmt.containsKey(MediaFormat.KEY_SAMPLE_RATE)) fmt.getInteger(MediaFormat.KEY_SAMPLE_RATE) else index.rate
            setOutRate(fileRate)
            val c = MediaCodec.createDecoderByType(fmt.getString(MediaFormat.KEY_MIME)!!).also { codec = it }
            c.configure(fmt, null, null, 0); c.start()
            pos = -1L
            firstPts = -1L
            // decode up to [sample]: what lies before it is dropped
            skipTo(sample)
            // 2.12: the journal sees how a compressed chapter is opened: where the seek landed, the codec,
            // what it gives, how long it took (Opus on a Huawei gave silence and nothing told why)
            val ms = android.os.SystemClock.elapsedRealtime() - t0
            if (log != null && (opens++ < 2 || ms > 700)) {
                val of = try { c.outputFormat } catch (_: Exception) { null }
                fun k(f: MediaFormat?, key: String) = try { if (f != null && f.containsKey(key)) f.getInteger(key).toString() else "-" } catch (_: Exception) { "?" }
                log.invoke("file ${index.file.name}: ${fmt.getString(MediaFormat.KEY_MIME)} ${fileRate} Hz ch ${k(fmt, MediaFormat.KEY_CHANNEL_COUNT)}, " +
                    "codec ${try { c.name } catch (_: Exception) { "?" }}, out ${k(of, MediaFormat.KEY_SAMPLE_RATE)} Hz ch ${k(of, MediaFormat.KEY_CHANNEL_COUNT)} pcm ${k(of, "pcm-encoding")}; " +
                    "seek ${wantUs / 1000} ms → ${landedUs / 1000} ms, first out ${firstPts / 1000} ms, at ${pos} of ${sample}, $ms ms")
            }
        }
        private var opens = 0
        private var firstPts = -1L

        private fun setOutRate(r: Int) {
            resampler = if (r > 0 && r != index.rate) PcmResampler(r, index.rate) else null
        }

        private fun decodeMore(): Boolean {
            val e = ex ?: return false
            val c = codec ?: return false
            if (eos) return false
            val info = MediaCodec.BufferInfo()
            // 2.10: every free input buffer is filled at once, without waiting, and only the output is
            // waited for — one packet in, then 5 ms waits each way, made a phrase of Opus (20 ms packets)
            // take seconds to read: pauses between phrases played from the file
            // (given up only after 15 s with no sound: a busy phone — the server's chapters being got ready,
            // a hot CPU — once let it give up after half a second, and the phrase came out cut short)
            val until = android.os.SystemClock.elapsedRealtime() + 15_000L
            while (android.os.SystemClock.elapsedRealtime() < until) {
                while (!inEos) {
                    val inIdx = c.dequeueInputBuffer(0)
                    if (inIdx < 0) break
                    val buf = c.getInputBuffer(inIdx)!!
                    val n = e.readSampleData(buf, 0)
                    if (n < 0) { c.queueInputBuffer(inIdx, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM); inEos = true }
                    else { c.queueInputBuffer(inIdx, 0, n, e.sampleTime, 0); e.advance() }
                }
                val o = c.dequeueOutputBuffer(info, 10_000)
                if (o == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    val f = c.outputFormat
                    if (f.containsKey(MediaFormat.KEY_SAMPLE_RATE)) setOutRate(f.getInteger(MediaFormat.KEY_SAMPLE_RATE))
                }
                if (o >= 0) {
                    val out = c.getOutputBuffer(o)!!
                    if (pos < 0) { pos = info.presentationTimeUs * index.rate / 1_000_000L; firstPts = info.presentationTimeUs }
                    val bytes = ByteArray(info.size)
                    out.position(info.offset); out.get(bytes)
                    c.releaseOutputBuffer(o, false)
                    val last = info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
                    pending.write(resampler?.push(bytes, end = last) ?: bytes)
                    if (last) eos = true
                    return true
                }
            }
            return false
        }

        private fun skipTo(sample: Long) {
            while (true) {
                if (pos >= 0 && pos + pending.size() / 2 > sample) break
                // 2.12: what lies wholly before [sample] is dropped as it comes (a seek that landed far
                // before — or at the start — kept minutes of sound in memory: tens of MB, long silence)
                if (pos >= 0 && pending.size() > (1 shl 20)) { pos += pending.size() / 2; pending.reset() }
                if (!decodeMore()) break
            }
            if (pos >= 0 && pos < sample) {
                val drop = ((sample - pos) * 2).toInt().coerceAtMost(pending.size())
                val rest = pending.toByteArray().copyOfRange(drop, pending.size())
                pending.reset(); pending.write(rest)
                pos += drop / 2
            }
        }

        private fun take(samples: Long): ByteArray {
            wav?.let { f ->
                val b = ByteArray((samples * 2).toInt())
                val n = f.read(b).coerceAtLeast(0)
                pos += n / 2
                return if (n == b.size) b else b.copyOf(n)
            }
            val need = (samples * 2).toInt()
            while (pending.size() < need && decodeMore()) { }
            val all = pending.toByteArray()
            val n = minOf(need, all.size)
            pending.reset(); pending.write(all, n, all.size - n)
            pos += n / 2
            return all.copyOf(n)
        }

        fun phrase(i: Int): List<Pair<Int, ByteArray>>? = try {
            val from = index.starts[i]
            if (pos != from) openAt(from)
            val subs = index.subs.getOrNull(i).orEmpty().ifEmpty { listOf(0 to from) }
            subs.mapIndexed { k, (charAt, at) ->
                val end = if (k + 1 < subs.size) subs[k + 1].second else index.starts[i + 1]
                if (pos != at) openAt(at)
                charAt to take(end - at)
            }
        } catch (e: Exception) { Log.w(TAG, "read: ${e.message}"); lastError = "${e.javaClass.simpleName}: ${e.message}"; close(); null }

        /** 2.10: why the last [phrase] gave null (for the book's journal). */
        var lastError: String? = null

        fun close() {
            try { codec?.stop() } catch (_: Exception) { }
            try { codec?.release() } catch (_: Exception) { }
            try { ex?.release() } catch (_: Exception) { }
            try { wav?.close() } catch (_: Exception) { }
            codec = null; ex = null; wav = null; pos = -1L; resampler = null
        }
    }
}
