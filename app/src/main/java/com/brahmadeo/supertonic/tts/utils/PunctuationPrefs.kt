package com.brahmadeo.supertonic.tts.utils

import android.content.Context

/**
 * User-tunable punctuation behavior. All four toggles are OFF by default —
 * default behavior matches the legacy "stabilize audio glitches" pipeline so
 * existing setups don't change unless the user explicitly opts in.
 *
 * Plumbed through [TextNormalizer] so both the system TTS path
 * (Moon+ Reader, MacroDroid, etc.) and the in-app playback path see the
 * same rules. The singleton pattern mirrors LexiconManager so we don't have
 * to thread these flags through every normalize() call site.
 *
 * - [tightQuestionExclamation] — don't insert a space before `?`/`!` at the
 *   end of a chunk. Keeps the punctuation glued to the preceding word so the
 *   model gets a cleaner intonation hint, at the cost of occasional clicks
 *   on some voices.
 * - [strengthenIntonation] — duplicate `?`/`!` at end of chunk (`Куда?` →
 *   `Куда??`). Some TTS models react to repeated marks with a stronger
 *   prosodic contour; others ignore them. Worth A/B-testing.
 * - [tightEllipsis] — normalize `…` to `...`, collapse `. . .` and strip a
 *   space before `...`, so the model treats it as one expressive pause
 *   instead of three independent periods.
 * - [tightCommasAndPeriods] — don't insert spaces before `,` or `;` at end
 *   of chunk, and don't separate `."` / `!"`-style closing-quote sequences.
 *   Cleaner phrasing but more risk of model stumbling on rare punctuation.
 */
object PunctuationPrefs {
    private const val PREFS_NAME = "PunctuationPrefs"
    private const val KEY_TIGHT_QUESTION = "tight_question_exclamation"
    private const val KEY_DOUBLE_MARKS = "double_marks"
    private const val KEY_TIGHT_ELLIPSIS = "tight_ellipsis"
    private const val KEY_TIGHT_COMMAS_PERIODS = "tight_commas_periods"
    private const val KEY_FORCE_SPACE_BEFORE_PUNCT = "force_space_before_punct"
    private const val KEY_PAUSE_SCALE = "pause_scale"
    private const val KEY_PARAGRAPH_PAUSE = "paragraph_pause"

    /** Pause after a paragraph, seconds (0 … 2, default 0.9). */
    @Volatile var paragraphPause: Float = 0.9f
        private set

    /** Multiplier for pauses at . : ; — … and around brackets (0 … 2, default 1). */
    @Volatile var pauseScale: Float = 1.0f
        private set

    /** Stability ↔ expressiveness: the sampler's noise (0.4 steady … 1.0 lively, default 0.667). */
    @Volatile var noiseScale: Float = 0.667f
        private set

    /** Shtorm's liveliness: the noise of each frame (0.1 steady … 0.7 lively, default 0.3 as MyTTS). */
    @Volatile var shtormLiveliness: Float = 0.3f
    /** 1.93: Малёк Ванёк's expressiveness — the model's pitch range (1 as trained, flat at 0, up to 3) */
    const val VANYA_PITCH_RANGE_DEFAULT = 2.0f
    @Volatile var vanyaPitchRange: Float = VANYA_PITCH_RANGE_DEFAULT
        private set

    /**
     * Pocket TTS's speech cleaned by a speech-enhancement network: [DENOISE_OFF], [DENOISE_PREP] (only
     * where time does not matter: the book made beforehand, an audiobook saved) or [DENOISE_ALWAYS]
     * (also while reading: twice the work for the processor).
     */
    @Volatile var shtormDenoise: Int = 0
        private set
    const val DENOISE_OFF = 0
    const val DENOISE_PREP = 1
    const val DENOISE_ALWAYS = 2

    /** Pocket TTS's quality: flow steps per frame (1 as before; 2 and 4 cleaner and slower). */
    @Volatile var shtormSteps: Int = 1
        private set

    /** 3.24 «Слитное чтение» (Pocket's fast engine): each phrase goes on from the one before, not by itself. */
    @Volatile var shtormLinked: Boolean = false
        private set

    /** Shtorm's brightness: dB added above 3 kHz (0 … 12, default 8 — its codec softens the highs). */
    @Volatile var shtormBrightness: Float = 8f
        private set

    @Volatile var tightQuestionExclamation: Boolean = false
        private set
    @Volatile var strengthenIntonation: Boolean = false
        private set
    @Volatile var tightEllipsis: Boolean = false
        private set
    @Volatile var tightCommasAndPeriods: Boolean = false
        private set
    // When ON, [TextNormalizer] inserts a space between a letter and an
    // immediately-following `.,;:!?`. Belt-and-braces hint for the engine's
    // text tokenizer: dictionary lookup already strips punctuation thanks to
    // [\\p{L}\\p{M}]+ matching, but the model's phonemizer may treat
    // "удивлён," and "удивлён ," as different tokens. Excludes repeated
    // punctuation (`...`, `?!`) so the existing tight-ellipsis / strengthen
    // pipeline isn't subverted.
    @Volatile var forceSpaceBeforePunctuation: Boolean = false
        private set

    /** Pull flags from disk into memory. Cheap; safe to call repeatedly. */
    fun load(context: Context) {
        val p = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        tightQuestionExclamation = p.getBoolean(KEY_TIGHT_QUESTION, false)
        tightCommasAndPeriods = p.getBoolean(KEY_TIGHT_COMMAS_PERIODS, false)
        pauseScale = p.getFloat(KEY_PAUSE_SCALE, 1.0f)
        noiseScale = p.getFloat("noise_scale", 0.667f)
        shtormLiveliness = p.getFloat("shtorm_liveliness", 0.3f)
        vanyaPitchRange = p.getFloat("vanya_pitch_range", VANYA_PITCH_RANGE_DEFAULT)
        shtormBrightness = p.getFloat("shtorm_brightness", 8f)
        shtormSteps = p.getInt("shtorm_steps", 1).coerceIn(1, 8)
        shtormLinked = p.getBoolean("shtorm_linked", false)
        shtormDenoise = p.getInt("shtorm_denoise", DENOISE_OFF).coerceIn(DENOISE_OFF, DENOISE_ALWAYS)
        paragraphPause = p.getFloat(KEY_PARAGRAPH_PAUSE, 0.9f)
        // TeraTTS: these three tweaks were tuned for Supertonic and hurt here
        // ("..." → ". . .", "Куда??" → "Куда? ?", "слово ," is unusual input), so they stay off.
        strengthenIntonation = false
        tightEllipsis = false
        forceSpaceBeforePunctuation = false
    }

    fun setTightQuestionExclamation(context: Context, value: Boolean) {
        tightQuestionExclamation = value
        save(context, KEY_TIGHT_QUESTION, value)
    }

    fun setStrengthenIntonation(context: Context, value: Boolean) {
        strengthenIntonation = value
        save(context, KEY_DOUBLE_MARKS, value)
    }

    fun setTightEllipsis(context: Context, value: Boolean) {
        tightEllipsis = value
        save(context, KEY_TIGHT_ELLIPSIS, value)
    }

    fun setTightCommasAndPeriods(context: Context, value: Boolean) {
        tightCommasAndPeriods = value
        save(context, KEY_TIGHT_COMMAS_PERIODS, value)
    }

    fun setForceSpaceBeforePunctuation(context: Context, value: Boolean) {
        forceSpaceBeforePunctuation = value
        save(context, KEY_FORCE_SPACE_BEFORE_PUNCT, value)
    }

    fun setPauseScale(context: Context, value: Float) {
        pauseScale = value.coerceIn(0f, 2f)
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit()
            .putFloat(KEY_PAUSE_SCALE, pauseScale)
            .apply()
    }

    fun setNoiseScale(context: Context, value: Float) {
        noiseScale = value.coerceIn(0.4f, 1.0f)
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit()
            .putFloat("noise_scale", noiseScale)
            .apply()
    }

    fun setVanyaPitchRange(context: Context, value: Float) {
        vanyaPitchRange = value.coerceIn(0f, 3f)
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit()
            .putFloat("vanya_pitch_range", vanyaPitchRange)
            .apply()
    }

    fun setShtormLiveliness(context: Context, value: Float) {
        shtormLiveliness = value.coerceIn(0.1f, 0.7f)
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit()
            .putFloat("shtorm_liveliness", shtormLiveliness)
            .apply()
    }

    fun setShtormDenoise(context: Context, mode: Int) {
        shtormDenoise = mode.coerceIn(DENOISE_OFF, DENOISE_ALWAYS)
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit()
            .putInt("shtorm_denoise", shtormDenoise)
            .apply()
    }

    fun setShtormLinked(context: Context, value: Boolean) {
        shtormLinked = value
        save(context, "shtorm_linked", value)
    }

    fun setShtormSteps(context: Context, value: Int) {
        shtormSteps = value.coerceIn(1, 8)
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit()
            .putInt("shtorm_steps", shtormSteps)
            .apply()
    }

    fun setShtormBrightness(context: Context, value: Float) {
        shtormBrightness = value.coerceIn(0f, 12f)
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit()
            .putFloat("shtorm_brightness", shtormBrightness)
            .apply()
    }

    fun setParagraphPause(context: Context, value: Float) {
        paragraphPause = value.coerceIn(0f, 2f)
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit()
            .putFloat(KEY_PARAGRAPH_PAUSE, paragraphPause)
            .apply()
    }

    private fun save(context: Context, key: String, value: Boolean) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit()
            .putBoolean(key, value)
            .apply()
    }
}
