package com.brahmadeo.supertonic.tts.utils

import android.content.Context
import com.brahmadeo.supertonic.tts.SupertonicTTS
import java.io.File

/**
 * "Fast cores only": which CPU cores are fast (the clusters above the slowest one,
 * by their maximum frequency) and whether synthesis is pinned to them.
 */
object CpuCores {
    const val PREF = "cpu_fast_cores_only"
    /** XNNPACK on (chosen by the speed test when it is the fastest on this phone). */
    const val PREF_XNN = "engine_xnnpack"
    /** 3.15: two threads — what Pocket was made for: about the same speed on some phones, less load and heat. */
    const val PREF_TWO = "cpu_two_threads"

    private fun maxFreqs(): IntArray {
        val n = Runtime.getRuntime().availableProcessors()
        return IntArray(n) { i ->
            try {
                File("/sys/devices/system/cpu/cpu$i/cpufreq/cpuinfo_max_freq").readText().trim().toInt()
            } catch (e: Exception) { 0 }
        }
    }

    /** Fast cores (0-based ids), or empty if the cores are all alike or unknown. */
    fun fast(): List<Int> {
        val f = maxFreqs()
        if (f.isEmpty() || f.any { it <= 0 }) return emptyList()
        val min = f.minOrNull() ?: return emptyList()
        val fast = f.indices.filter { f[it] > min }
        return if (fast.size >= 2) fast else emptyList()
    }

    fun total(): Int = Runtime.getRuntime().availableProcessors()

    /**
     * 1.95: each engine has its own mode — what is fastest for TeraTTS says nothing about Pocket (and XNNPACK is
     * TeraTTS's only: Pocket never uses it). "" TeraTTS (the old keys), "_pocket" Pocket on ONNX, "_pq" fast Pocket,
     * "_vanya" Tiny Vanya (3.15: it shared TeraTTS's mode, and a choice for one changed the other).
     */
    fun profile(context: Context): String = when {
        AssetManager.engine(context) == AssetManager.ENGINE_VANYA -> "_vanya"
        AssetManager.engine(context) != AssetManager.ENGINE_SHTORM -> ""
        AssetManager.shtormFastOn(context) -> "_pq"
        else -> "_pocket"
    }

    /** XNNPACK can be used: only TeraTTS's ONNX models take it. */
    fun xnnFits(context: Context): Boolean = profile(context).isEmpty() && SupertonicTTS.xnnpackAvailable()

    fun enabled(context: Context): Boolean {
        val p = context.getSharedPreferences("SupertonicPrefs", Context.MODE_PRIVATE)
        // a Pocket mode not chosen yet: the one that was common to all engines before 1.95
        return p.getBoolean(PREF + profile(context), p.getBoolean(PREF, false))
    }

    fun two(context: Context): Boolean =
        context.getSharedPreferences("SupertonicPrefs", Context.MODE_PRIVATE).getBoolean(PREF_TWO + profile(context), false)

    fun xnnpack(context: Context): Boolean =
        context.getSharedPreferences("SupertonicPrefs", Context.MODE_PRIVATE).getBoolean(PREF_XNN, false) && xnnFits(context)

    private const val PREF_LEAN = "lean_memory"

    /** "Экономить память": on unless turned off (see helper.rs, LEAN_MEMORY). */
    fun lean(context: Context): Boolean =
        context.getSharedPreferences("SupertonicPrefs", Context.MODE_PRIVATE).getBoolean(PREF_LEAN, true)

    /** Change it: the engine is let go and loaded again on the next phrase, the roles' model at its next load. */
    fun setLean(context: Context, on: Boolean) {
        context.getSharedPreferences("SupertonicPrefs", Context.MODE_PRIVATE).edit().putBoolean(PREF_LEAN, on).apply()
        SupertonicTTS.leanMemory = on
        Thread { SupertonicTTS.release() }.start()
    }

    /** Read the setting into the engine (before it loads). */
    fun applyPref(context: Context) {
        SupertonicTTS.leanMemory = lean(context)
        SupertonicTTS.fastCoresOnly = enabled(context)
        SupertonicTTS.twoThreads = two(context)
        SupertonicTTS.useXnnpack = xnnpack(context)
    }

    /** Saves a mode chosen by the speed test (the engine is reloaded by the caller). */
    fun setMode(context: Context, fast: Boolean, xnn: Boolean, two: Boolean = false) {
        val pr = profile(context)
        val x = xnn && pr.isEmpty()
        context.getSharedPreferences("SupertonicPrefs", Context.MODE_PRIVATE).edit()
            .putBoolean(PREF + pr, fast).putBoolean(PREF_TWO + pr, two).apply { if (pr.isEmpty()) putBoolean(PREF_XNN, x) }.apply()
        SupertonicTTS.fastCoresOnly = fast
        SupertonicTTS.twoThreads = two
        SupertonicTTS.useXnnpack = x
    }

    /** Change the setting by hand: the engine is reloaded on the next phrase with the new threads (XNNPACK goes off). */
    fun set(context: Context, fast: Boolean, two: Boolean) {
        setMode(context, fast, xnn = false, two = two)
        SpeedTest.version.intValue++
        Thread { SupertonicTTS.release() }.start()
    }
}
