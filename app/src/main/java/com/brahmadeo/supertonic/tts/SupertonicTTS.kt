package com.brahmadeo.supertonic.tts

import android.util.Log
import java.util.concurrent.atomic.AtomicReference

object SupertonicTTS {
    @Volatile private var nativePtr: Long = 0
    @Volatile private var currentModelPath: String? = null
    /** Read once at start-up: asking the engine later would wait for its lock (synthesis). */
    @Volatile private var cachedSampleRate: Int = 44100

    init {
        try {
            System.loadLibrary("onnxruntime")
            System.loadLibrary("supertonic_tts")
        } catch (e: UnsatisfiedLinkError) {
            Log.e("SupertonicTTS", "Failed to load native library: ${e.message}")
        }
    }

    private external fun init(modelPath: String, libPath: String, ortThreads: Int, xnnThreads: Int): Long
    private external fun synthesize(ptr: Long, text: String, lang: String, stylePath: String, speed: Float, bufferSeconds: Float, steps: Int, gain: Float): ByteArray
    private external fun getSocClass(ptr: Long): Int
    private external fun getSampleRate(ptr: Long): Int
    private external fun close(ptr: Long)
    private external fun nativeSetLeanMemory(on: Boolean)
    private external fun reset(ptr: Long)
    private external fun nativeStress(ptr: Long, text: String, lang: String): String?
    private external fun nativeVariants(ptr: Long, word: String): String?
    private external fun nativeNetStress(words: String): String?
    private external fun setPauseScale(scale: Float)
    private external fun setNoiseScale(scale: Float)
    private external fun setPocketTemperature(value: Float)
    private external fun setVanyaPitchRange(value: Float)
    private external fun setPocketBrightness(value: Float)
    private external fun setPocketSteps(value: Int)
    private external fun setPocketDenoise(on: Boolean)
    // 1.81: Pocket's fast engine (q4k on ptts, libpocketq.so)
    private external fun nativeSetPocketFast(on: Boolean)
    private external fun nativeSetPocketLinked(on: Boolean)
    private external fun nativeSetRuAccent(on: Boolean, dir: String)
    private external fun nativePocketFastSupported(): Boolean

    /** 1.81: the fast engine is chosen for the next engine start (AssetManager.modelDir sets it). */
    @Volatile var pocketFast = false
    /** 2.00: the folder of RUAccent (homographs) when it is switched on and downloaded; "" — silero decides. */
    @Volatile var ruAccentDir = ""
    /** Switched in Settings: the engine takes it from its next phrase (it loads RUAccent then), no restart. */
    fun setRuAccent(dir: String) {
        ruAccentDir = dir
        try { nativeSetRuAccent(dir.isNotEmpty(), dir) } catch (e: Throwable) { }
        variantsCache.clear()
    }

    /** Can the fast engine run on this phone (processor with dotprod/fp16, library loads)? */
    fun pocketFastSupported(): Boolean = try { nativePocketFastSupported() } catch (e: Throwable) { false }
    private external fun timeStretchPcm(pcm: ByteArray, rate: Float, sampleRate: Int): ByteArray?

    /** PCM 16-bit mono [rate] times faster (pitch kept): audio made beforehand, played at the reading's pace. */
    fun stretch(pcm: ByteArray, rate: Float): ByteArray =
        try { timeStretchPcm(pcm, rate, cachedSampleRate) ?: pcm } catch (e: Throwable) { pcm }
    private external fun setVoiceRhythm(table: String)
    private external fun setCommaQuotes(on: Boolean)
    @Volatile private var rhythmAvailable = true
    private external fun setParagraphPause(seconds: Float)
    private external fun setFastCores(cores: IntArray)
    private external fun isXnnpackEnabled(): Boolean

    /**
     * A paused reading keeps the engine (it waits inside a phrase to go on from the very word). Any
     * other user of the engine — a reader app through the system TTS, the speed test — calls
     * [requestEngine] first: the paused reading then lets the engine go (its place is kept).
     */
    @Volatile var onEngineWanted: (() -> Unit)? = null

    fun requestEngine() {
        try { onEngineWanted?.invoke() } catch (e: Exception) { Log.w("SupertonicTTS", "requestEngine", e) }
    }

    /** "Fast cores only" (CpuCores): threads = the fast cores, pinned to them. */
    @Volatile var fastCoresOnly = false

    /** 3.15: "2 threads" (CpuCores): on the fast cores where they are told apart, on any otherwise. */
    @Volatile var twoThreads = false

    /** "Экономить память" (CpuCores): the models are loaded without ONNX Runtime's memory pools. */
    @Volatile var leanMemory = true

    /** The voice engine is loaded (for the memory log). */
    fun loaded(): Boolean = nativePtr != 0L

    /**
     * No lock: called from the main thread, and the engine lock can be held for
     * seconds by model loading or a running synthesis ("приложение не отвечает").
     */
    fun isInitialized(modelPath: String): Boolean =
        nativePtr != 0L && currentModelPath == modelPath

    /**
     * XNNPACK accelerator. With it the heavy ops run in XNNPACK's own pool (4 threads) and
     * plain ORT gets 1 thread so the pools don't fight over cores (ONNX Runtime's
     * recommendation). Off by default (plain ORT on all cores was faster on the phones
     * measured); Settings → "Тест скорости" turns it on where it wins (CpuCores.applyPref).
     */
    @Volatile var useXnnpack = false

    /** Is XNNPACK built into the engine (the cargo feature)? */
    fun xnnpackAvailable(): Boolean = try { isXnnpackEnabled() } catch (e: Throwable) { false }

    /** Unload and load again with the current settings (the speed test); false if it failed. */
    @Synchronized
    fun reload(modelPath: String, libPath: String): Boolean {
        release()
        return initialize(modelPath, libPath)
    }

    @Synchronized
    fun initialize(
        modelPath: String,
        libPath: String,
        // all cores: with the screen fully off the phone caps the big cores hardest,
        // and the little ones add real throughput (measured: RTF 2.07 on / 0.6 off on 4 threads)
        ortThreads: Int = if (useXnnpack) 1 else Runtime.getRuntime().availableProcessors().coerceIn(4, 8),
        xnnThreads: Int = if (useXnnpack) 4 else 0
    ): Boolean {
        initModelPath = modelPath
        initLibPath = libPath
        if (nativePtr != 0L) {
            // Health check: Can we still talk to the engine?
            if (getSocClass(nativePtr) != -1) {
                if (currentModelPath == modelPath) {
                    Log.i("SupertonicTTS", "Engine already initialized and healthy for this path: $modelPath")
                    return true
                } else {
                    Log.i("SupertonicTTS", "Model path changed ($currentModelPath -> $modelPath). Re-initializing...")
                    release()
                }
            } else {
                Log.w("SupertonicTTS", "Engine pointer exists but is unhealthy. Re-initializing...")
                release()
            }
        }
        
        // ONNX Runtime creates its worker threads here; on Linux they inherit the
        // creating thread's priority, so raise it for the duration of init.
        val tid = android.os.Process.myTid()
        val previousPriority = android.os.Process.getThreadPriority(tid)
        try {
            android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_AUDIO)
        } catch (e: Exception) { }
        val fast = if ((fastCoresOnly || twoThreads) && !useXnnpack) com.brahmadeo.supertonic.tts.utils.CpuCores.fast() else emptyList()
        try { setFastCores(fast.toIntArray()) } catch (e: Throwable) { }
        val threads = if (twoThreads && !useXnnpack) 2 else if (fast.isNotEmpty()) fast.size else ortThreads
        Log.i("SupertonicTTS", "threads: $threads" + if (fast.isNotEmpty()) " on fast cores $fast" else " (all cores)")
        // what the engine is told, and whether it took it (the native side logs what it loads with)
        val leanSet = try { nativeSetLeanMemory(leanMemory); "lean memory: $leanMemory" } catch (e: Throwable) {
            Log.e("TeraMem", "lean memory not passed to the engine: $e"); "lean memory NOT applied (pools)"
        }
        Log.i("TeraMem", "engine loading, $leanSet")
        val before = taskIds()
        // one Pocket engine in memory — the chosen one (1.81)
        try { nativeSetPocketFast(pocketFast) } catch (e: Throwable) { }
        try { nativeSetRuAccent(ruAccentDir.isNotEmpty(), ruAccentDir) } catch (e: Throwable) { }
        nativePtr = init(modelPath, libPath, threads, xnnThreads)
        try {
            android.os.Process.setThreadPriority(previousPriority)
        } catch (e: Exception) { }
        // the threads made while loading (ONNX Runtime's workers) and this one: the system is told
        // how fast they must be (ADPF), so it may raise the clock of the cores they run on
        if (nativePtr != 0L) openHint((taskIds() - before + tid).toIntArray())
        // ONNX Runtime's workers (made just now, at the audio priority): lowered while a book is prepared
        workerTids = (taskIds() - before).toIntArray()
        level = null
        val success = nativePtr != 0L
        if (success) {
            cachedSampleRate = getSampleRate(nativePtr)
            currentModelPath = modelPath
            Log.i("SupertonicTTS", "Engine initialized successfully (ORT: $ortThreads, XNN: $xnnThreads) with model: $modelPath")
        } else {
            currentModelPath = null
            Log.e("SupertonicTTS", "Engine initialization FAILED")
        }
        return success
    }

    private var listeners = java.util.concurrent.CopyOnWriteArrayList<ProgressListener>()
    
    // VULN-003 fix: Use an atomic SessionContext to ensure sid and listener are updated together
    private class SessionContext(val sid: Long, val listener: ProgressListener?)
    private val currentSession = AtomicReference<SessionContext?>(null)

    interface ProgressListener {
        fun onProgress(sessionId: Long, current: Int, total: Int)
        fun onAudioChunk(sessionId: Long, data: ByteArray)
    }

    fun addProgressListener(listener: ProgressListener) {
        if (!listeners.contains(listener)) listeners.add(listener)
    }

    fun removeProgressListener(listener: ProgressListener) {
        listeners.remove(listener)
    }

    // Called from JNI
    fun notifyProgress(current: Int, total: Int) {
        val ctx = currentSession.get()
        val sid = ctx?.sid ?: 0L
        val listener = ctx?.listener
        
        // Priority to task-specific listener
        if (listener != null) {
            listener.onProgress(sid, current, total)
        } else {
            // Only notify global listeners if no specific task listener is set
            for (l in listeners) l.onProgress(sid, current, total)
        }
    }

    // Called from JNI
    fun notifyAudioChunk(data: ByteArray) {
        val ctx = currentSession.get()
        val sid = ctx?.sid ?: 0L
        val listener = ctx?.listener
        
        // STRICT ISOLATION: Audio chunks ONLY go to the requester
        if (listener != null) {
            listener.onAudioChunk(sid, data)
        } else {
            // Only if no specific task listener is active (e.g. legacy app call)
            // we send to global listeners
            for (l in listeners) l.onAudioChunk(sid, data)
        }
    }

    @Volatile
    private var isCancelled = false

    fun setCancelled(cancelled: Boolean) {
        isCancelled = cancelled
    }

    // Called from JNI
    fun isCancelled(): Boolean {
        return isCancelled
    }

    @Volatile
    private var sessionIdCounter: Long = 0

    /**
     * 2.07: the homographs of a whole sentence decided at once ('+' before the stressed vowel), before
     * the reader cuts it into pieces; null — not now (the engine not loaded, an older library).
     */
    @Synchronized
    fun stressHomographs(text: String, lang: String): String? {
        if (!lang.startsWith("ru")) return null
        // 3.23: unloaded while idle: loaded again, as for a phrase to voice — the same text must come out
        // with the same stress every time, not without it because nothing was read for three minutes
        // (it would not load: not tried again on every phrase of the chapter)
        if (nativePtr == 0L && System.currentTimeMillis() - stressLoadFailed < 60_000L) return null
        loadAgain()
        if (nativePtr == 0L) { stressLoadFailed = System.currentTimeMillis(); return null }
        lastUse = System.currentTimeMillis()
        return try { nativeStress(nativePtr, text, lang) } catch (e: Throwable) { Log.w("SupertonicTTS", "stress: ${e.message}"); null }
    }

    @Volatile private var stressLoadFailed = 0L

    /** Unloaded while idle (EngineIdle): load again (the first phrase waits a couple of seconds). */
    @Synchronized
    private fun loadAgain() {
        if (nativePtr != 0L) return
        val m = initModelPath ?: return
        val l = initLibPath ?: return
        Log.i("SupertonicTTS", "Engine was unloaded while idle: loading it again")
        initialize(m, l)
    }

    /**
     * 3.25: the stress of words the dictionaries do not have (see NetStress): lowercase, one per line. Needs no voice
     * engine and does not wait for it (no lock: a phrase being voiced holds it for seconds).
     */
    fun netStress(words: String): String? =
        try { nativeNetStress(words) } catch (e: Throwable) { Log.w("SupertonicTTS", "net stress: ${e.message}"); null }

    private val variantsCache = java.util.concurrent.ConcurrentHashMap<String, List<String>>()

    /** 2.07: a word's stress variants as a homograph ('+' marked); empty — not one (or the engine not loaded). */
    @Synchronized
    fun homographVariants(word: String): List<String> {
        val w = word.replace("+", "").lowercase()
        variantsCache[w]?.let { return it }
        if (nativePtr == 0L) return emptyList()
        val v = try { nativeVariants(nativePtr, w)?.split('\n')?.filter { it.isNotBlank() } ?: emptyList() }
            catch (e: Throwable) { emptyList() }
        return v.also { variantsCache[w] = it }
    }

    @Synchronized
    fun generateAudio(text: String, lang: String, stylePath: String, speed: Float = 1.0f, bufferDuration: Float = 0.0f, steps: Int = 5, gain: Float = 1.0f, listener: ProgressListener? = null, chain: Any? = null): ByteArray? {
        lastUse = System.currentTimeMillis()
        loadAgain()
        if (nativePtr == 0L) {
            Log.e("SupertonicTTS", "Engine not initialized")
            return null
        }
        
        val sid = ++sessionIdCounter
        currentSession.set(SessionContext(sid, listener))
        
        try {
            setPauseScale(com.brahmadeo.supertonic.tts.utils.PunctuationPrefs.pauseScale)
            setNoiseScale(com.brahmadeo.supertonic.tts.utils.PunctuationPrefs.noiseScale)
            if (rhythmAvailable) {
                try {
                    setVoiceRhythm(com.brahmadeo.supertonic.tts.utils.VoiceRhythm.table)
                    setCommaQuotes(com.brahmadeo.supertonic.tts.utils.AssetManager.commaQuotes)
                    setPocketTemperature(com.brahmadeo.supertonic.tts.utils.PunctuationPrefs.shtormLiveliness)
                    setPocketBrightness(com.brahmadeo.supertonic.tts.utils.PunctuationPrefs.shtormBrightness)
                }
                catch (e: UnsatisfiedLinkError) { rhythmAvailable = false }
            }
            try { setPocketSteps(com.brahmadeo.supertonic.tts.utils.PunctuationPrefs.shtormSteps) } catch (e: UnsatisfiedLinkError) { }
            try { nativeSetPocketLinked(com.brahmadeo.supertonic.tts.utils.PunctuationPrefs.shtormLinked) } catch (e: UnsatisfiedLinkError) { }
            if (chain == null || chain !== lastChain) reset(nativePtr)
            lastChain = chain
            try { setVanyaPitchRange(com.brahmadeo.supertonic.tts.utils.PunctuationPrefs.vanyaPitchRange) } catch (e: UnsatisfiedLinkError) { }
            // the cleaning network: always, or only where time does not matter (a book made beforehand,
            // an audiobook being saved)
            try {
                val pp = com.brahmadeo.supertonic.tts.utils.PunctuationPrefs
                val offline = com.brahmadeo.supertonic.tts.utils.BookPrep.making || com.brahmadeo.supertonic.tts.utils.ExportJob.runningHere
                setPocketDenoise(pp.shtormDenoise == pp.DENOISE_ALWAYS || (pp.shtormDenoise == pp.DENOISE_PREP && offline))
            } catch (e: UnsatisfiedLinkError) { }
            setParagraphPause(com.brahmadeo.supertonic.tts.utils.PunctuationPrefs.paragraphPause)
            // the voice in the form the running model needs (Shtorm: a recording, TeraTTS: a voice file)
            val voice = com.brahmadeo.supertonic.tts.utils.AssetManager.voiceForEngine(stylePath)
            // Shtorm makes speech frame by frame, much of it on this very thread: at the audio priority
            // it is not pushed aside on the few cores Huawei leaves to the app with the screen off
            val me = android.os.Process.myTid()
            val oldPriority = try { android.os.Process.getThreadPriority(me) } catch (e: Exception) { null }
            // a book prepared or an audiobook saved ahead of time: no one is listening, no hurry — the
            // engine works below everything else on the phone (it took the audio priority there too, the
            // phone slowed down and heated: dullish, 4PDA); while reading — the audio priority again
            val calmNow = com.brahmadeo.supertonic.tts.utils.BookPrep.making || com.brahmadeo.supertonic.tts.utils.ExportJob.runningHere
            // on the charger: at the phone's normal priority, at full speed — the book is ready by the
            // morning; on the battery: below everything else
            val level = when {
                !calmNow -> android.os.Process.THREAD_PRIORITY_AUDIO
                appContext?.let { com.brahmadeo.supertonic.tts.utils.BookPrep.fastNow(it) } == true -> android.os.Process.THREAD_PRIORITY_DEFAULT
                else -> CALM_PRIORITY
            }
            setLevel(level)
            try { android.os.Process.setThreadPriority(level) } catch (e: Exception) { }
            if (!calmNow) hintAddThread(me)
            // 1.96: fast Pocket starts its working threads anew for every phrase (and its pool on the
            // first one) — they were never in the speed hint, only the threads made at loading were.
            // With the screen on the phone runs everything fast anyway; with it off it is the hint
            // that keeps the clock up. A watcher adds such threads while the phrase is made.
            val watcher = if (!calmNow) watchNewThreads(taskIds(), level) else null
            val t0 = System.nanoTime()
            val data = try {
                synthesize(nativePtr, text, lang, voice, speed, bufferDuration, steps, gain)
            } finally {
                watcher?.interrupt()
                oldPriority?.let { p -> try { android.os.Process.setThreadPriority(p) } catch (e: Exception) { } }
            }
            // (no hurry asked of the system while preparing: it would raise the cores' clock — the heat)
            if (!calmNow) {
                val audioS = data.size / 2f / cachedSampleRate.coerceAtLeast(1)
                reportHint(audioS, System.nanoTime() - t0)
                logPhoneState(audioS, (System.nanoTime() - t0) / 1e9f)
            }
            if (data.isEmpty() || isCancelled) lastChain = null     // (cut off: nothing to go on from)
            return if (data.isNotEmpty()) data else null
        } catch (e: Exception) {
            Log.e("SupertonicTTS", "Native synthesis exception: ${e.message}")
            return null
        } finally {
            currentSession.set(null)
            // the end of use too: a phrase held through a long pause must not count as idle time
            lastUse = System.currentTimeMillis()
        }
    }

    @Synchronized
    fun getSoC(): Int {
        if (nativePtr == 0L) return -1
        return getSocClass(nativePtr)
    }

    /** No lock, for the same reason as isInitialized(). */
    fun getAudioSampleRate(): Int = if (nativePtr == 0L) 44100 else cachedSampleRate

    // True once the engine has run one full synthesize() pass since process
    // start. That first pass is where XNNPACK JITs its kernels for the current
    // SoC's instruction set and where ORT lays out activation buffers. Both
    // costs are paid only once per process; subsequent calls inherit the
    // warmed state. We track this so the two services don't double-prewarm.
    @Volatile
    private var prewarmed: Boolean = false

    /**
     * Run a throwaway synthesis to warm ORT graph / XNNPACK kernels.
     *
     * Best-effort and idempotent — silently no-ops if the engine isn't
     * initialised, the voice file is missing, or a prewarm has already
     * happened. Designed to be called once per service onCreate.
     *
     * Heavy: blocks the calling thread for ~500ms-1.5s on weak SoCs. Call
     * from a background thread, not from onCreate's main-thread context.
     */
    fun prewarm(stylePath: String) {
        if (prewarmed) return
        if (nativePtr == 0L) {
            Log.w("SupertonicTTS", "prewarm skipped: engine not initialized")
            return
        }
        if (!java.io.File(stylePath).exists()) {
            Log.w("SupertonicTTS", "prewarm skipped: missing voice style $stylePath")
            return
        }
        // Use lang="en" + steps=3 for fastest possible warmup pass — the goal
        // is to compile kernels, not to produce useful audio. Result is
        // discarded by passing through generateAudio's regular path which
        // returns the PCM as a ByteArray we drop on the floor.
        try {
            val t0 = System.currentTimeMillis()
            generateAudio(
                text = ".",
                lang = "en",
                stylePath = stylePath,
                speed = 1.0f,
                bufferDuration = 0.0f,
                steps = 3,
                gain = 1.0f,
                listener = null
            )
            val dt = System.currentTimeMillis() - t0
            prewarmed = true
            Log.i("SupertonicTTS", "Prewarm complete in ${dt}ms")
        } catch (e: Throwable) {
            Log.w("SupertonicTTS", "Prewarm failed (ignored)", e)
        }
    }

    // ---- unloading when idle (EngineIdle) and loading again on demand ----
    @Volatile private var lastUse = 0L
    @Volatile private var initModelPath: String? = null
    @Volatile private var initLibPath: String? = null

    /** How long no phrase has been made (by anyone: the reading, BookPrep, a reader app). */
    fun idleMs(): Long = System.currentTimeMillis() - lastUse

    /** Unload the models if nothing has been synthesized for [minIdleMs]. */
    @Synchronized
    fun releaseIfIdle(minIdleMs: Long): Boolean {
        if (nativePtr == 0L || System.currentTimeMillis() - lastUse < minIdleMs) return false
        release()
        return true
    }

    // ---- telling the system how fast synthesis must be (Android 12+, ADPF) ----
    /** Set by the services before the engine loads: the performance hint needs a context. */
    @Volatile var appContext: android.content.Context? = null
    private var hint: Any? = null              // PerformanceHintManager.Session
    private val hintTids = java.util.TreeSet<Int>()

    /** ONNX Runtime's worker threads (made at the engine's start). */
    @Volatile private var workerTids = IntArray(0)
    /** Their priority now (null: as made, at the audio priority). */
    @Volatile private var level: Int? = null
    /**
     * Below the phone's own work (0) and above the background group (10, which would put them on the
     * slow cores only): with nothing else to do the phone gives them all it has, yet anything else —
     * the screen, the console, another app — goes first.
     */
    private const val CALM_PRIORITY = 5

    /**
     * The workers' priority: lowered (preparing on the battery), the phone's normal one (preparing on
     * the charger) or the audio one (reading).
     */
    private fun setLevel(p: Int) {
        if (level == p) return
        level = p
        for (t in workerTids) try { android.os.Process.setThreadPriority(t, p) } catch (_: Exception) { }
        Log.i("SupertonicTTS", "engine threads (${workerTids.size}): " + when (p) {
            CALM_PRIORITY -> "calm ($p) — preparing"
            android.os.Process.THREAD_PRIORITY_DEFAULT -> "normal ($p) — preparing on the charger"
            else -> "audio priority — reading"
        })
    }

    private fun taskIds(): Set<Int> =
        java.io.File("/proc/self/task").list()?.mapNotNull { it.toIntOrNull() }?.toSet() ?: emptySet()

    private fun openHint(tids: IntArray, quiet: Boolean = false) {
        closeHint()
        if (android.os.Build.VERSION.SDK_INT < 31 || tids.isEmpty()) return
        val ctx = appContext ?: return
        try {
            val pm = ctx.getSystemService(android.os.PerformanceHintManager::class.java) ?: return
            hint = pm.createHintSession(tids, 500_000_000L)
            hintTids.clear(); hintTids.addAll(tids.toList())
            if (!quiet) Log.i("SupertonicTTS", "performance hint: " + (if (hint != null) "on, ${tids.size} threads" else "not supported here"))
        } catch (e: Throwable) {
            hint = null
            Log.w("SupertonicTTS", "performance hint: ${e.message}")
        }
    }

    /** The thread that calls synthesis (it changes): added to the hint where Android allows it (14+). */
    private fun hintAddThread(tid: Int) { synchronized(hintLock) {
        if (android.os.Build.VERSION.SDK_INT < 34 || tid in hintTids) return
        val s = hint as? android.os.PerformanceHintManager.Session ?: return
        try {
            // only threads that still live
            val live = taskIds()
            hintTids.retainAll(live); hintTids.add(tid)
            s.setThreads(hintTids.toIntArray())
        } catch (e: Throwable) { }
    } }

    /**
     * Threads that appear while a phrase is made (fast Pocket's per-phrase workers and its pool):
     * given the reading priority and added to the speed hint — where Android allows changing the
     * hint's threads (14+); on 12–13 a new hint is made with them.
     */
    private fun watchNewThreads(before: Set<Int>, prio: Int): Thread {
        val w = Thread {
            val mine = android.os.Process.myTid()
            val seen = HashSet<Int>()
            try {
                while (!Thread.currentThread().isInterrupted) {
                    Thread.sleep(120)
                    val known = synchronized(hintLock) { hintTids.toSet() }
                    val fresh = taskIds() - before - seen - mine - known
                    if (fresh.isEmpty()) continue
                    seen += fresh
                    for (t in fresh) try { android.os.Process.setThreadPriority(t, prio) } catch (_: Exception) { }
                    addHintThreads(fresh)
                }
            } catch (_: InterruptedException) { }
        }
        w.name = "TeraHintWatch"
        w.isDaemon = true
        w.start()
        return w
    }

    // not the engine's lock: the watcher works while synthesize() holds that one
    private val hintLock = Any()

    private fun addHintThreads(tids: Set<Int>) { synchronized(hintLock) {
        if (android.os.Build.VERSION.SDK_INT < 31) return
        val live = taskIds()
        val all = (hintTids.filter { it in live } + tids.filter { it in live }).toSortedSet()
        if (all.isEmpty()) return
        try {
            val s = hint as? android.os.PerformanceHintManager.Session
            if (s != null && android.os.Build.VERSION.SDK_INT >= 34) {
                s.setThreads(all.toIntArray())
                hintTids.clear(); hintTids.addAll(all)
            } else if (s != null) {
                openHint(all.toIntArray(), quiet = true)   // 12–13: the threads of a hint cannot be changed
            }
            if (!hintLogged) { hintLogged = true; Log.i("SupertonicTTS", "performance hint: +${tids.size} phrase threads (${hintTids.size} in all)") }
        } catch (e: Throwable) { }
    } }
    @Volatile private var hintLogged = false

    /**
     * 1.96: the phone's state in the log next to the speed — slow phrases in the evening with the screen
     * off and no word of why. Battery, charger, power saving, heat, the deep sleep (Doze), the screen:
     * on every change, and on every slow phrase (at most once in 30 s).
     */
    private fun logPhoneState(audioS: Float, tookS: Float) {
        if (audioS <= 0f) return
        val rate = audioS / tookS.coerceAtLeast(0.001f)
        val state = phoneState() ?: return
        val now = System.currentTimeMillis()
        val key = state.replace(Regex("bat \\d+"), "").replace(Regex("headroom [0-9.]+"), "")
        if (key != lastStateKey || (rate < 1f && now - lastStateLog > 30_000)) {
            lastStateKey = key; lastStateLog = now
            Log.i("TeraPhone", "%.2f с речи за %.2f с (×%.2f); %s".format(audioS, tookS, rate, state))
        }
    }

    /**
     * 1.97: the phone's state, short, for rtf.log next to every phrase's speed (Huawei keeps only the
     * last seconds of the system log, so 1.96's lines there were gone by the time the log was sent):
     * battery and charger, power saving, heat (status and the room left before throttling, 1 = at the
     * limit), Doze, the group the system put the app in (cpuset), the speed hint.
     */
    fun phoneState(): String? {
        val ctx = appContext ?: return null
        return try {
            val pm = ctx.getSystemService(android.content.Context.POWER_SERVICE) as android.os.PowerManager
            val bm = ctx.getSystemService(android.content.Context.BATTERY_SERVICE) as android.os.BatteryManager
            val pct = bm.getIntProperty(android.os.BatteryManager.BATTERY_PROPERTY_CAPACITY)
            val charging = bm.isCharging
            val heat = if (android.os.Build.VERSION.SDK_INT >= 29) "heat ${pm.currentThermalStatus}" else "heat ?"
            val room = if (android.os.Build.VERSION.SDK_INT >= 30)
                pm.getThermalHeadroom(10).let { if (it.isNaN()) "" else " headroom %.2f".format(java.util.Locale.US, it) } else ""
            val cpuset = try { java.io.File("/proc/self/cpuset").readText().trim() } catch (_: Exception) { "?" }
            "bat $pct" + (if (charging) " charging" else "") +
                (if (pm.isPowerSaveMode) " powersave" else "") +
                "  $heat$room" +
                (if (pm.isDeviceIdleMode) "  DOZE" else "") +
                "  cpuset $cpuset  hint ${hintState()}"
        } catch (e: Throwable) { null }
    }

    private fun hintState(): String = synchronized(hintLock) {
        if (hint == null) "off" else "${hintTids.size}"
    }
    @Volatile private var lastStateKey = ""
    @Volatile private var lastStateLog = 0L

    /** One phrase: it should be ready in half its own length (twice as fast as it is heard). */
    private fun reportHint(audioSeconds: Float, elapsedNs: Long) {
        if (android.os.Build.VERSION.SDK_INT < 31 || audioSeconds <= 0f) return
        val s = hint as? android.os.PerformanceHintManager.Session ?: return
        try {
            s.updateTargetWorkDuration((audioSeconds * 0.5f * 1e9f).toLong().coerceAtLeast(10_000_000L))
            s.reportActualWorkDuration(elapsedNs.coerceAtLeast(1L))
        } catch (e: Throwable) { }
    }

    private fun closeHint() {
        if (android.os.Build.VERSION.SDK_INT >= 31) {
            try { (hint as? android.os.PerformanceHintManager.Session)?.close() } catch (e: Throwable) { }
        }
        hint = null
        hintTids.clear()
    }

    @Synchronized
    fun release() {
        closeHint()
        if (nativePtr != 0L) {
            Log.i("SupertonicTTS", "Releasing engine: $nativePtr")
            close(nativePtr)
            nativePtr = 0
        }
    }

    /**
     * 3.24 «Слитное чтение»: whose phrase was said last — one reading of one text (a chapter played, a chapter
     * prepared). Only a phrase of the same chain may go on from it; null (a sample, the speed test) — by itself.
     */
    private var lastChain: Any? = null

    @Synchronized
    fun reset() {
        if (nativePtr != 0L) {
            reset(nativePtr)
        }
    }
}
