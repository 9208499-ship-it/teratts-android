package com.brahmadeo.supertonic.tts.utils

import android.content.Context
import android.os.SystemClock

/**
 * Sleep timer: reading stops after N minutes of LISTENING (2.00: the time runs only while the voice is
 * heard — a pause does not eat it, and "play" after a long pause no longer stops at once) or at the end of
 * the chapter. The reading service ticks it ([tick]) and fades the voice out at the end ([volume]); the
 * player shows it ([left]).
 *
 * 2.00 also (after MyBooks 1.2, the owner's choice): more times, «always on when reading starts», fading
 * out, shaking the phone (the last minute — the timer starts again; a few minutes after it stopped the
 * reading — the reading goes on), the place where the timer started (marked in the text, «back there»),
 * «+15» in the notification.
 *
 * One process: the service and the player share this object; the preferences keep it over a restart.
 */
object SleepTimer {
    private const val PREFS = "TeraSleepTimer"
    private const val KEY_REMAIN = "remain"      // ms of listening left; 0 — ran out; absent — no time limit
    private const val KEY_CHAPTER = "chapter"    // stop at the end of the chapter
    private const val KEY_LAST = "last"          // the last time chosen (minutes or CHAPTER_END): for «always on» and shaking
    private const val KEY_AUTO = "auto"
    private const val KEY_FADE = "fade"          // seconds of fading out at the end (0 — none)
    private const val KEY_SHAKE = "shake"
    private const val KEY_SHAKE_AFTER = "shake_after"   // minutes after the stop when shaking goes on reading (0 — not)
    private const val KEY_SHAKE_SENS = "shake_sens"     // 0 light shake is enough, 1 medium, 2 strong
    private const val KEY_SHAKE_VIBRATE = "shake_vibrate"
    private const val KEY_MARK_ON = "mark_on"
    private const val KEY_STOPPED = "stopped_at"        // wall ms the timer stopped the reading
    private const val KEY_MARK_PATH = "mark_path"
    private const val KEY_MARK_CHAPTER = "mark_chapter"
    private const val KEY_MARK_INDEX = "mark_index"
    private const val KEY_MARK_OFFSET = "mark_offset"
    private const val KEY_MARK_PREFIX = "mark_prefix"

    const val CHAPTER_END = -1
    /** From the strip and the notification: 15 minutes more (or 15, when there was no time limit). */
    const val PLUS15 = -2
    val MINUTES = listOf(5, 10, 15, 20, 30, 45, 60, 90, 120)
    val FADES = listOf(0, 15, 30, 60)
    val SHAKE_AFTER = listOf(0, 1, 3, 5, 10)

    private fun p(c: Context) = c.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    // ---- the running state (memory first, the preferences now and then) ----
    @Volatile private var loaded = false
    @Volatile private var remain = -1L          // -1 — no time limit
    @Volatile private var lastTick = 0L
    @Volatile private var savedAt = 0L
    @Volatile private var lastHeard = 0L        // when the voice was last heard (elapsed ms)
    /** A timer was just set: the reading service marks the place being heard (see [takeMarkRequest]). */
    @Volatile private var markWanted = false
    /** 3.8: when the timer last stopped the reading (elapsed ms; 0 — not since the app was started). */
    @Volatile var stoppedMs = 0L
        private set
    /** Changes whenever the timer changes: the player and the notification refresh. */
    @Volatile var version = 0
        private set

    private fun ensure(c: Context) {
        if (loaded) return
        synchronized(this) {
            if (loaded) return
            val pr = p(c)
            // (before 2.00 the end was a wall-clock time "at": such a timer is dropped)
            if (pr.contains("at")) pr.edit().remove("at").apply()
            remain = if (pr.contains(KEY_REMAIN)) pr.getLong(KEY_REMAIN, 0L) else -1L
            loaded = true
        }
    }

    private fun persist(c: Context) {
        savedAt = SystemClock.elapsedRealtime()
        val e = p(c).edit()
        if (remain >= 0) e.putLong(KEY_REMAIN, remain) else e.remove(KEY_REMAIN)
        e.apply()
    }

    /** [minutes] > 0: so many minutes of listening; [CHAPTER_END]: to the end of the chapter; [PLUS15]: 15 more; 0: off. */
    fun set(context: Context, minutes: Int) {
        ensure(context)
        if (minutes == PLUS15) { extend(context, 15); return }
        val e = p(context).edit().remove(KEY_CHAPTER).remove(KEY_STOPPED)
        remain = -1L
        if (minutes > 0) { remain = minutes * 60_000L; e.putInt(KEY_LAST, minutes) }
        if (minutes == CHAPTER_END) { e.putBoolean(KEY_CHAPTER, true); e.putInt(KEY_LAST, CHAPTER_END) }
        e.apply()
        persist(context)
        markWanted = minutes != 0
        version++
    }

    fun off(context: Context) { set(context, 0) }

    /** «+15»: 15 minutes more of a running time limit; otherwise a 15-minute timer. */
    fun extend(context: Context, minutes: Int) {
        ensure(context)
        if (remain > 0) {
            remain += minutes * 60_000L
            p(context).edit().remove(KEY_CHAPTER).remove(KEY_STOPPED).apply()
            persist(context)
            version++
        } else set(context, minutes)
    }

    /** Shaking: the last time chosen starts again (the place marked when it was first set stays). */
    fun restart(context: Context) {
        ensure(context)
        val last = p(context).getInt(KEY_LAST, 15)
        val e = p(context).edit().remove(KEY_STOPPED).remove(KEY_CHAPTER)
        if (last == CHAPTER_END) { remain = -1L; e.putBoolean(KEY_CHAPTER, true) } else remain = last.coerceAtLeast(1) * 60_000L
        e.apply()
        persist(context)
        version++
    }

    /**
     * «Always on when reading starts»: no timer running — the last one chosen starts. Only when the reading
     * starts afresh (nothing heard for a minute): the next chapter or a jump in the text do not turn on
     * again a timer the listener switched off.
     */
    fun autoStart(context: Context) {
        ensure(context)
        if (!auto(context) || remain > 0 || atChapterEnd(context)) return
        if (lastHeard > 0L && SystemClock.elapsedRealtime() - lastHeard < 60_000L) return
        set(context, p(context).getInt(KEY_LAST, 30))
    }

    /** The voice was heard for the time since the last tick ([playing]: the track's head moved). */
    fun tick(context: Context, playing: Boolean) {
        ensure(context)
        val now = SystemClock.elapsedRealtime()
        val d = now - lastTick
        lastTick = now
        if (playing) lastHeard = now
        if (!playing || remain <= 0L || d <= 0L || d > 2_000L) return
        remain = (remain - d).coerceAtLeast(0L)
        if (remain == 0L || now - savedAt > 10_000L) persist(context)
    }

    /** The time is up (reading should stop at the end of the current phrase). */
    fun expired(context: Context): Boolean { ensure(context); return remain == 0L }

    fun atChapterEnd(context: Context): Boolean = p(context).getBoolean(KEY_CHAPTER, false)

    /** For the player: minutes left (rounded up), [CHAPTER_END], or null when off. */
    fun left(context: Context): Int? {
        ensure(context)
        if (atChapterEnd(context)) return CHAPTER_END
        if (remain < 0L) return null
        return ((remain + 59_999) / 60_000).toInt()
    }

    fun active(context: Context): Boolean { ensure(context); return remain > 0L || atChapterEnd(context) }

    fun inLastMinute(context: Context): Boolean { ensure(context); return remain in 1L..60_000L }

    /** The voice's loudness: fading out over the last [fade] seconds (never quite silent: the phrase is finished). */
    fun volume(context: Context): Float {
        ensure(context)
        val f = fade(context) * 1000L
        if (f <= 0L || remain < 0L || remain >= f) return 1f
        return (remain.toFloat() / f).coerceIn(0.06f, 1f)
    }

    /** The timer stopped the reading now: shaking may go on with it for a while. */
    fun stoppedReading(context: Context) {
        ensure(context)
        stoppedMs = SystemClock.elapsedRealtime()
        remain = -1L
        p(context).edit().remove(KEY_CHAPTER).putLong(KEY_STOPPED, System.currentTimeMillis()).apply()
        persist(context)
        version++
    }

    /** Ms left of the time after the stop when shaking goes on reading; 0 — over (or not on). */
    fun shakeWindowLeft(context: Context): Long {
        if (!shake(context)) return 0L
        val at = p(context).getLong(KEY_STOPPED, 0L)
        if (at <= 0L) return 0L
        return (at + shakeAfter(context) * 60_000L - System.currentTimeMillis()).coerceAtLeast(0L)
    }

    fun closeShakeWindow(context: Context) { p(context).edit().remove(KEY_STOPPED).apply() }

    // ---- the place where the timer started ----

    /** The service asks once after a timer was set: mark the place being heard now. */
    fun takeMarkRequest(): Boolean { val w = markWanted; markWanted = false; return w }

    /** [path]: the book (null — a text); [chapter] its chapter; [index] the phrase; [offset] in the chapter; [prefix] the text's start. */
    fun mark(context: Context, path: String?, chapter: Int, index: Int, offset: Int, prefix: String) {
        if (!markOn(context)) return
        p(context).edit().putString(KEY_MARK_PATH, path ?: "").putInt(KEY_MARK_CHAPTER, chapter).putInt(KEY_MARK_INDEX, index)
            .putInt(KEY_MARK_OFFSET, offset).putString(KEY_MARK_PREFIX, prefix).apply()
        version++
    }

    class Mark(val path: String, val chapter: Int, val index: Int, val offset: Int, val prefix: String)

    fun markPlace(context: Context): Mark? {
        val pr = p(context)
        if (!markOn(context) || !pr.contains(KEY_MARK_INDEX)) return null
        return Mark(pr.getString(KEY_MARK_PATH, "") ?: "", pr.getInt(KEY_MARK_CHAPTER, -1), pr.getInt(KEY_MARK_INDEX, 0),
            pr.getInt(KEY_MARK_OFFSET, -1), pr.getString(KEY_MARK_PREFIX, "") ?: "")
    }

    // ---- settings ----
    /** 3.17: the times to choose from: the last one chosen comes first, the rest in order. */
    fun choices(context: Context): List<Int> = ordered(p(context).getInt(KEY_LAST, 0))
    internal fun ordered(last: Int): List<Int> =
        if (last == CHAPTER_END || last > 0) listOf(last) + (MINUTES - last) else MINUTES

    fun last(context: Context) = p(context).getInt(KEY_LAST, 30)
    fun auto(context: Context) = p(context).getBoolean(KEY_AUTO, false)
    fun setAuto(context: Context, on: Boolean) { p(context).edit().putBoolean(KEY_AUTO, on).apply(); version++ }
    fun fade(context: Context) = p(context).getInt(KEY_FADE, 30)
    fun setFade(context: Context, s: Int) { p(context).edit().putInt(KEY_FADE, s).apply(); version++ }
    fun shake(context: Context) = p(context).getBoolean(KEY_SHAKE, true)
    fun setShake(context: Context, on: Boolean) { p(context).edit().putBoolean(KEY_SHAKE, on).apply(); version++ }
    fun shakeAfter(context: Context) = p(context).getInt(KEY_SHAKE_AFTER, 5)
    fun setShakeAfter(context: Context, m: Int) { p(context).edit().putInt(KEY_SHAKE_AFTER, m).apply(); version++ }
    fun shakeSens(context: Context) = p(context).getInt(KEY_SHAKE_SENS, 1)
    fun setShakeSens(context: Context, v: Int) { p(context).edit().putInt(KEY_SHAKE_SENS, v).apply(); version++ }
    fun shakeVibrate(context: Context) = p(context).getBoolean(KEY_SHAKE_VIBRATE, true)
    fun setShakeVibrate(context: Context, on: Boolean) { p(context).edit().putBoolean(KEY_SHAKE_VIBRATE, on).apply(); version++ }
    fun markOn(context: Context) = p(context).getBoolean(KEY_MARK_ON, true)
    fun setMarkOn(context: Context, on: Boolean) { p(context).edit().putBoolean(KEY_MARK_ON, on).apply(); version++ }
}
