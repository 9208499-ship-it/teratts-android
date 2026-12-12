package com.brahmadeo.supertonic.tts.utils

import android.content.Context
import android.media.audiofx.LoudnessEnhancer
import android.util.Log

/**
 * 2.06: «Усиление громкости». Speech made by the models is quieter than music (about -21 LUFS against
 * -14…-9): heard in headphones it needs the phone's volume near the top, and music played after it
 * hits the ears. The reading's own track (live and from prepared files alike) is made louder by
 * Android's LoudnessEnhancer, which keeps the loud places from rasping (its own limiter);
 * nothing prepared has to be made again.
 */
object VoiceBoost {
    private const val TAG = "VoiceBoost"
    private const val PREFS = "TeraSound"
    private const val KEY = "boost_db"
    const val MAX_DB = 12

    @Volatile private var enhancer: LoudnessEnhancer? = null
    @Volatile private var session = 0

    fun db(c: Context) = c.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getInt(KEY, 0).coerceIn(0, MAX_DB)

    /** Set at once: the reading going on gets louder or quieter as it is heard. */
    fun setDb(c: Context, v: Int) {
        c.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putInt(KEY, v.coerceIn(0, MAX_DB)).apply()
        apply(c)
    }

    /** The reading's track [sessionId] (made anew when the rate changes): the boost goes on it. */
    @Synchronized
    fun attach(c: Context, sessionId: Int) {
        if (sessionId == session && enhancer != null) { apply(c); return }
        release()
        session = sessionId
        try {
            enhancer = LoudnessEnhancer(sessionId)
            apply(c)
        } catch (e: Throwable) {
            Log.w(TAG, "no LoudnessEnhancer: ${e.message}")
            enhancer = null
        }
    }

    @Synchronized
    fun apply(c: Context) {
        val e = enhancer ?: return
        val v = db(c)
        try {
            e.setTargetGain(v * 100)
            e.enabled = v > 0
        } catch (t: Throwable) { Log.w(TAG, "apply: ${t.message}") }
    }

    @Synchronized
    fun release() {
        try { enhancer?.release() } catch (_: Throwable) { }
        enhancer = null
        session = 0
    }
}
