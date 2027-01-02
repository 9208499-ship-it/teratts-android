@file:Suppress("DEPRECATION")
package com.brahmadeo.supertonic.tts.service

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.os.Build
import android.os.IBinder
import android.os.RemoteCallbackList
import android.os.RemoteException
import android.support.v4.media.session.MediaSessionCompat
import android.support.v4.media.session.PlaybackStateCompat
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.graphics.drawable.toBitmap
import android.support.v4.media.MediaMetadataCompat
import com.brahmadeo.supertonic.tts.R
import com.brahmadeo.supertonic.tts.SupertonicTTS
import com.brahmadeo.supertonic.tts.utils.PlaybackPrefs
import com.brahmadeo.supertonic.tts.utils.QueueItem
import com.brahmadeo.supertonic.tts.utils.QueueManager
import com.brahmadeo.supertonic.tts.utils.TextNormalizer
import com.brahmadeo.supertonic.tts.utils.WavUtils
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ClosedSendChannelException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.async
import com.brahmadeo.supertonic.tts.utils.PhraseTimes
import com.brahmadeo.supertonic.tts.utils.BookSpeech
import com.brahmadeo.supertonic.tts.utils.NotePhrases
import com.brahmadeo.supertonic.tts.utils.mainPhrase
import java.io.ByteArrayOutputStream
import java.io.File

class PlaybackService : Service(), SupertonicTTS.ProgressListener, AudioManager.OnAudioFocusChangeListener {

    private val binder = object : IPlaybackService.Stub() {
        override fun synthesizeAndPlay(text: String, lang: String, stylePath: String, speed: Float, steps: Int, startIndex: Int) {
            this@PlaybackService.synthesizeAndPlay(text, lang, stylePath, speed, steps, startIndex)
        }

        override fun addToQueue(text: String, lang: String, stylePath: String, speed: Float, steps: Int, startIndex: Int) {
            this@PlaybackService.addToQueue(text, lang, stylePath, speed, steps, startIndex)
        }

        override fun play() {
            // paused: go on from the very word; nothing left to go on with: start the last text again
            if (this@PlaybackService.isSynthesizing) this@PlaybackService.play() else this@PlaybackService.playOrResume()
        }

        override fun pause() {
            this@PlaybackService.pause()
        }

        override fun stop() {
            this@PlaybackService.stopServicePlayback()
        }

        override fun isServiceActive(): Boolean {
            return this@PlaybackService.isServiceActive()
        }

        override fun setListener(listener: IPlaybackListener?) {
            this@PlaybackService.setListener(listener)
        }

        override fun removeListener(listener: IPlaybackListener?) {
            this@PlaybackService.removeListener(listener)
        }

        override fun exportAudio(text: String, lang: String, stylePath: String, speed: Float, steps: Int, outputPath: String) {
            this@PlaybackService.exportAudio(text, lang, stylePath, speed, steps, File(outputPath))
        }

        override fun exportBook(lang: String, stylePath: String, speed: Float, steps: Int, outputDir: String, onlyChapter: Int) {
            this@PlaybackService.exportBook(lang, stylePath, speed, steps, File(outputDir), onlyChapter)
        }

        override fun setSpeed(speed: Float) {
            this@PlaybackService.liveSpeed = speed.coerceIn(0.5f, 2.5f)
        }

        override fun skipTime(direction: Int) {
            this@PlaybackService.skipTime(direction)
        }

        override fun getPositionSeconds(): Double = this@PlaybackService.positionSeconds()

        override fun synthesizeAndPlayAt(text: String, lang: String, stylePath: String, speed: Float, steps: Int, startIndex: Int, seconds: Double) {
            this@PlaybackService.synthesizeAndPlay(text, lang, stylePath, speed, steps, startIndex, seconds.takeIf { it >= 0.0 })
        }

        override fun getCurrentIndex(): Int {
            // -1 when nothing is being read: a fresh service (the app was closed) knows no place,
            // and its 0 used to throw the player back to the start of the chapter
            return if (isPlaying || isSynthesizing) currentSentenceIndex else -1
        }
    }

    private val listeners = RemoteCallbackList<IPlaybackListener>()

    fun setListener(listener: IPlaybackListener?) {
        if (listener != null) {
            listeners.register(listener)
            try {
                listener.onStateChanged(isPlaying, audioTrack != null || isSynthesizing, isSynthesizing)
                // only while reading: an idle service's index is not the place of the text on screen
                if ((isPlaying || isSynthesizing) && currentSentenceIndex >= 0) listener.onProgress(currentSentenceIndex, -1)
            } catch (_: RemoteException) {}
        }
    }

    fun removeListener(listener: IPlaybackListener?) {
        if (listener != null) {
            listeners.unregister(listener)
        }
    }

    private lateinit var mediaSession: MediaSessionCompat
    private val headsetKeys = com.brahmadeo.supertonic.tts.utils.HeadsetKeys()
    @Volatile private var sessionState = PlaybackStateCompat.STATE_NONE

    /** 3.26: what came to the media session (headphones, the lock screen, a car) — into the book's journal. */
    private fun headsetLog(what: String) = com.brahmadeo.supertonic.tts.utils.BookSession.log(this, "session: $what")
    private var audioTrack: AudioTrack? = null
    private var lastTrackRate: Int = -1
    @Volatile private var isPlaying = false
    @Volatile private var isSynthesizing = false
    /**
     * Every start and every stop takes a new number. A start that was still getting ready
     * (waiting for the previous phrase to finish, or for the next chapter to load) when
     * "pause" came, sees a newer number and does not start — it used to start anyway, so
     * the reading came back a second or two after the pause.
     */
    private val playGen = java.util.concurrent.atomic.AtomicInteger(0)
    @Volatile private var starting = false
    /** 3.32: the next chapter is being opened: the reading of this one is not begun again meanwhile. */
    @Volatile private var turning = false
    /** 3.6: the reading has ended, but its card stays, paused: preparing the book neither covers nor removes it. */
    @Volatile private var cardKept = false
    private val textNormalizer = TextNormalizer()
    private var resumeOnFocusGain = false
    
    // a failure in one background task (an export, a chapter's preparation) is logged, not fatal to the app
    private val serviceScope = CoroutineScope(Dispatchers.Main + kotlinx.coroutines.SupervisorJob() +
        kotlinx.coroutines.CoroutineExceptionHandler { _, e -> Log.e(TAG, "background task failed", e) })
    
    /** Engine start-up (models load in the background); reading waits for it. */
    
    private var engineReady: kotlinx.coroutines.Job? = null
    private var wakeLock: android.os.PowerManager.WakeLock? = null
    
    private lateinit var audioManager: AudioManager
    private var focusRequest: AudioFocusRequest? = null

    private val attributionContext: Context by lazy {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            createAttributionContext("supertonic_playback")
        } else {
            this
        }
    }

    private var currentSentenceIndex: Int = -1

    /**
     * Buffer between the Rust inference thread (producer) and the AudioTrack
     * write loop (consumer). Capacity ~50 chunks gives the inference thread
     * up to ~5 seconds of look-ahead, which is enough to (a) hide the
     * per-sentence inference startup cost across paragraph boundaries and
     * (b) absorb temporary RTF dips (thermal throttle, garbage collection,
     * a particularly long sentence) without an underrun click.
     */
    @Volatile private var currentAudioChannel: Channel<ByteArray>? = null

    /**
     * Streaming listener installed on SupertonicTTS for the duration of a
     * synthesis job. Called from the Rust inference thread for each finished
     * audio chunk; we push the bytes into [currentAudioChannel] using
     * runBlocking so the Rust thread itself is blocked when the channel is
     * full — that's our backpressure signal. A separate coroutine drains the
     * channel into AudioTrack.
     */
    private val streamingListener = object : SupertonicTTS.ProgressListener {
        override fun onProgress(sessionId: Long, current: Int, total: Int) {
            // chunk-level progress inside a single sentence — uninteresting at the UI level
        }

        override fun onAudioChunk(sessionId: Long, data: ByteArray) {
            val ch = currentAudioChannel ?: return
            if (SupertonicTTS.isCancelled()) return
            // Block the Rust JNI thread on send instead of busy-waiting with
            // Thread.sleep(20) in a trySend loop. runBlocking parks this
            // thread until the channel has space (consumer drained a chunk
            // into AudioTrack) or the channel was closed (producer side
            // ended synthesis). Either way it costs zero CPU while waiting,
            // versus the old design that woke up 50 times per second to
            // poll. ClosedSendChannelException is the normal cancellation
            // path — caller invokes channel.close() in its finally block.
            //
            // But never wait forever: with the reading paused the queue fills up and this
            // thread waits here; if the reading is then stopped (another phrase, "listen",
            // a new chapter) nobody empties the queue any more, and a plain send() waited
            // for ever — holding the engine, so nothing was read again until the app was
            // killed. So: wait in short steps and give up as soon as the reading is cancelled.
            try {
                runBlocking {
                    while (!SupertonicTTS.isCancelled() && !ch.isClosedForSend) {
                        if (kotlinx.coroutines.withTimeoutOrNull(200) { ch.send(data) } != null) break
                    }
                }
            } catch (_: ClosedSendChannelException) {
                // Producer closed the channel — synthesis cancelled, fine.
            } catch (_: InterruptedException) {
                // Rust side interrupted; let it return cleanly.
            } catch (_: Exception) {
                // never let an exception fly back into the engine's thread
            }
        }
    }

    companion object {
        /** 3.18: something is being saved into files (its progress is not the reading's). */
        @Volatile var exporting = false
            private set
        /** startIndex meaning "continue where this text was left off". */
        const val RESUME_INDEX = -1
        /** AudioDeviceInfo types of what is worn on the ears (BLE headset: 26, its constant is from Android 12). */
        private val HEADPHONES = setOf(android.media.AudioDeviceInfo.TYPE_WIRED_HEADSET, android.media.AudioDeviceInfo.TYPE_WIRED_HEADPHONES,
            android.media.AudioDeviceInfo.TYPE_BLUETOOTH_A2DP, 22 /* USB headset */, 23 /* hearing aid */, 26)
        /** Say a phrase in a voice (the Characters window): extras "text", "voice" (style path), "speed". */
        const val ACTION_PREVIEW = "PREVIEW_VOICE"
        // 3.30: the home screen widget's buttons
        const val WIDGET_BACK = "WIDGET_BACK"
        const val WIDGET_PLAY = "WIDGET_PLAY"
        const val WIDGET_ON = "WIDGET_ON"
        private const val WIDGET_STEP = 60
        /** Is a book being read aloud now (for the widget)? */
        fun reading(): Boolean = self?.get()?.let { it.isPlaying || it.starting } == true
        /** Going back this much when reading is resumed later (a minute, as audiobook players do). */
        const val RESUME_REWIND_SECONDS = 60f

        /**
         * How far to step back when coming back to a place, by how long ago it was left
         * (as audiobook apps do): under half an hour — not at all, the phrase being heard is
         * replayed from its start anyway; an evening — a little; days — up to a minute.
         * A fixed minute made the place creep backwards on every short stop.
         */
        /**
         * The very first sentence of a start, if long, is cut after its first comma (40+ letters
         * in): the voice begins as soon as that short part is ready instead of after the whole
         * sentence — a few seconds sooner on a cold start. Only at a comma: it sounds natural.
         */
        fun quickStartSplit(subs: List<String>): List<String> {
            val first = subs.firstOrNull() ?: return subs
            if (first.length < 90) return subs
            val cut = Regex("[,;:]\\s").findAll(first).map { it.range.first + 1 }
                .firstOrNull { it in 40..(first.length - 30) } ?: return subs
            return listOf(first.substring(0, cut).trim(), first.substring(cut).trim()) + subs.drop(1)
        }

        fun rewindSecondsFor(savedAt: Long): Float {
            if (savedAt <= 0L) return 15f
            val minutes = (System.currentTimeMillis() - savedAt) / 60000f
            // under half an hour — not at all (only the phrase being heard, from its start)
            return when {
                minutes < 30f -> 0f
                minutes < 60f -> 10f
                minutes < 24f * 60f -> 20f
                else -> RESUME_REWIND_SECONDS
            }
        }

        /**
         * Which of [sentences] end a paragraph of [text] (a line break, or the text's end, after them):
         * those get the paragraph's pause (U+2029 to the engine, "Пауза между абзацами"). Only the
         * system TTS service marked them; the player's own reading ran the paragraphs — the lines of
         * a talk — on with no pause but the full stop's (4PDA, 11.2026).
         */
        fun paragraphEnds(text: String, sentences: List<String>): BooleanArray {
            val ranges = com.brahmadeo.supertonic.tts.utils.DialogueAnalyzer2.locateRanges(text, sentences)
            return BooleanArray(sentences.size) { i ->
                // Only the last phrase, including any notes, ends this paragraph.
                if (i < sentences.lastIndex && sentences.mainPhrase(i + 1) == sentences.mainPhrase(i)) return@BooleanArray false
                val r = ranges.getOrNull(i) ?: return@BooleanArray false
                var j = r.last + 1
                var ends = true
                while (j < text.length) {
                    val c = text[j]
                    if (c == '\n') break
                    if (c.isLetterOrDigit()) { ends = false; break }
                    j++
                }
                ends
            }
        }

        /** The phrase about [seconds] of reading before [index] (≈14 characters a second at 1×). */
        fun rewindIndex(sentences: List<String>, index: Int, seconds: Float, speed: Float): Int {
            if (sentences.isEmpty()) return 0
            var i = index.coerceIn(0, sentences.size - 1)
            val need = seconds * 14f * speed.coerceAtLeast(0.3f)
            var chars = 0f
            while (i > 0 && chars < need) { i--; chars += sentences[i].length }
            return i
        }

        /**
         * Where to resume [text], a minute back: the book's Locator-like place (chapter +
         * quote + progression) if [text] is a chapter of the book being read, else the place
         * saved for this text. null = start from the beginning.
         */
        fun resumeIndex(context: android.content.Context, text: String, sentences: List<String>, speed: Float, rewind: Boolean = true): Int? {
            var idx: Int? = null
            var savedAt = 0L
            val scope = com.brahmadeo.supertonic.tts.utils.BookSession.scopeFor(context, text)
            if (scope.isNotEmpty()) {
                com.brahmadeo.supertonic.tts.utils.BookPositions.get(context, scope)
                    ?.takeIf { it.chapter == com.brahmadeo.supertonic.tts.utils.BookSession.currentIndex(context) }
                    ?.let { p ->
                        val off = com.brahmadeo.supertonic.tts.utils.BookPositions.offsetIn(text, p)
                        val ranges = com.brahmadeo.supertonic.tts.utils.DialogueAnalyzer2.locateRanges(text, sentences)
                        idx = ranges.indexOfFirst { it != null && it.last >= off }.takeIf { it >= 0 }
                        savedAt = p.time
                    }
            }
            if (idx == null) {
                idx = savedPosition(context, text)
                savedAt = savedTime(context, text)
            }
            val back = if (rewind) rewindSecondsFor(savedAt) else 0f
            val result = idx?.let { rewindIndex(sentences, it, back, speed) }
            val ago = if (savedAt > 0L) "${(System.currentTimeMillis() - savedAt) / 60000} min ago" else "time unknown"
            com.brahmadeo.supertonic.tts.utils.BookSession.log(context, "resume: book=${scope.isNotEmpty()} " +
                "saved place=${idx?.let { it + 1 } ?: "none"} of ${sentences.size} ($ago), back ${back.toInt()} s → phrase ${result?.let { it + 1 } ?: "start"}")
            return result
        }

        /** When the place in [text] was saved (ms), 0 if unknown. */
        fun savedTime(context: android.content.Context, text: String): Long {
            val p = context.getSharedPreferences("TeraReadingPositions", android.content.Context.MODE_PRIVATE)
            p.getLong(positionKey(text) + "_t", 0L).takeIf { it > 0L }?.let { return it }
            val prefix = p.getString("last_pos_prefix", null)
            return if (!prefix.isNullOrEmpty() && text.trim().startsWith(prefix)) p.getLong("last_pos_time", 0L) else 0L
        }

        /** The saved place in [text]: by its exact key, or by its beginning if the text changed slightly. */
        fun savedPosition(context: android.content.Context, text: String): Int? {
            val p = context.getSharedPreferences("TeraReadingPositions", android.content.Context.MODE_PRIVATE)
            p.getInt(positionKey(text), -1).takeIf { it >= 0 }?.let { return it }
            val prefix = p.getString("last_pos_prefix", null)
            return if (!prefix.isNullOrEmpty() && text.trim().startsWith(prefix)) p.getInt("last_pos_index", 0) else null
        }
        private const val POSITIONS_PREFS = "TeraReadingPositions"
        fun positionKey(text: String) = "pos_" + Integer.toHexString(text.hashCode()) + "_" + text.length

        @Volatile private var self: java.lang.ref.WeakReference<PlaybackService>? = null

        /** Reading or saving is going on (the speed test and a revived saving wait for it). */
        fun busy(): Boolean = self?.get()?.isServiceActive() == true

        // a new channel: the importance of an existing one cannot be changed from the app
        const val CHANNEL_ID = "tera_now_playing"
        const val NOTIFICATION_ID = 1
        const val TAG = "PlaybackService"
        // TeraTTS outputs full-scale speech; the 2.5× boost tuned for Supertonic clipped it
        const val VOLUME_BOOST_FACTOR = 1.0f
        const val AUDIO_WRITE_CHUNK_SIZE = 8192
        /**
         * How long a pause keeps the reading (and the engine) ready to go on from the very word: half
         * an hour. Another user of the engine (a reader app, the speed test) takes it at once instead
         * (SupertonicTTS.requestEngine). It used to be 5 s — any longer pause replayed the phrase.
         */
        const val PAUSE_HOLD_MS = 30 * 60_000L
        /** A reading paused this long lets the engine go to preparing the book (if preparing may run). */
        const val PAUSE_PREP_MS = 10 * 60_000L
    }

    override fun onBind(intent: Intent): IBinder {
        return binder
    }

    // background music follows the reading: plays while the book is read, stops with pause and stop
    private val musicHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private val musicFollower = object : Runnable {
        override fun run() {
            com.brahmadeo.supertonic.tts.utils.BackgroundMusic.follow(this@PlaybackService, isPlaying && isSynthesizing)
            musicHandler.postDelayed(this, 400)
        }
    }

    override fun onCreate() {
        super.onCreate()
        self = java.lang.ref.WeakReference(this)
        musicHandler.post(musicFollower)
        com.brahmadeo.supertonic.tts.utils.CrashReport.install(this)
        com.brahmadeo.supertonic.tts.utils.VoiceLibrary.install(this)
        createNotificationChannel()
        startMemLog()
        com.brahmadeo.supertonic.tts.utils.LexiconManager.load(this)
        com.brahmadeo.supertonic.tts.utils.AccentDictionaryManager.load(this)
        com.brahmadeo.supertonic.tts.utils.PunctuationPrefs.load(this)
        com.brahmadeo.supertonic.tts.utils.EnglishTranscriber.load(this)
        com.brahmadeo.supertonic.tts.utils.PlaybackPrefs.load(this)
        QueueManager.initialize(this)

        audioManager = attributionContext.getSystemService(AUDIO_SERVICE) as AudioManager
        androidx.core.content.ContextCompat.registerReceiver(this, noisyReceiver,
            android.content.IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY), androidx.core.content.ContextCompat.RECEIVER_NOT_EXPORTED)
        audioManager.registerAudioDeviceCallback(headphonesWatch, android.os.Handler(android.os.Looper.getMainLooper()))
        val powerManager = attributionContext.getSystemService(POWER_SERVICE) as android.os.PowerManager
        wakeLock = powerManager.newWakeLock(android.os.PowerManager.PARTIAL_WAKE_LOCK, SupertonicTextToSpeechService.WAKELOCK_TAG).apply {
            // Idempotent acquire/release. Without this, a rapid sequence of
            // synthesizeAndPlay() calls (e.g. queue with auto-advance, or
            // MacroDroid hammering the TTS service) acquires the lock once
            // per call but the stop path releases it only once — the lock
            // stays held until its 10-minute auto-timeout, falsely keeping
            // the CPU awake.
            setReferenceCounted(false)
        }
        
        mediaSession = MediaSessionCompat(attributionContext, "SupertonicMediaSession").apply {
            setCallback(object : MediaSessionCompat.Callback() {
                // 3.26: what the headphones really send, for the journal; their «play» while the book is read — a pause
                override fun onMediaButtonEvent(mediaButtonEvent: Intent?): Boolean {
                    val key = mediaButtonEvent?.let {
                        androidx.core.content.IntentCompat.getParcelableExtra(it, Intent.EXTRA_KEY_EVENT, android.view.KeyEvent::class.java) }
                    if (key?.action == android.view.KeyEvent.ACTION_DOWN) {
                        val reading = isPlaying || starting
                        val state = sessionState
                        val act = when (key.keyCode) {
                            android.view.KeyEvent.KEYCODE_MEDIA_PLAY -> headsetKeys.play(reading, key.repeatCount, android.os.SystemClock.elapsedRealtime())
                            // the first phrase is heard while the session still says "buffering": the system takes
                            // the one key for both as "play" then
                            android.view.KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE ->
                                if (reading && state != PlaybackStateCompat.STATE_PLAYING && key.repeatCount == 0)
                                    com.brahmadeo.supertonic.tts.utils.HeadsetKeys.Act.PAUSE else null
                            else -> null
                        }
                        headsetLog("${android.view.KeyEvent.keyCodeToString(key.keyCode)} x${key.repeatCount}, reading=$reading, session=$state" +
                            if (act == null) "" else " → $act")
                        if (act == com.brahmadeo.supertonic.tts.utils.HeadsetKeys.Act.PAUSE) { this@PlaybackService.pause(); return true }
                        if (act == com.brahmadeo.supertonic.tts.utils.HeadsetKeys.Act.IGNORE) return true
                    }
                    return super.onMediaButtonEvent(mediaButtonEvent)
                }
                // the lock screen / always-on display / headset: play also after a stop
                override fun onPlay() { headsetLog("play"); this@PlaybackService.playOrResume() }
                override fun onPause() { headsetLog("pause, reading=${isPlaying || starting}"); this@PlaybackService.pause() }
                override fun onStop() { headsetLog("stop"); this@PlaybackService.stopServicePlayback() }
                // 2.09: the headphones' and the lock screen's ⏮ ⏭ — a step in time, as in audiobook players
                override fun onSkipToNext() { headsetLog("next"); this@PlaybackService.skipTime(1) }
                override fun onSkipToPrevious() { headsetLog("previous"); this@PlaybackService.skipTime(-1) }
            })
            isActive = true
        }

        val modelPath = com.brahmadeo.supertonic.tts.utils.AssetManager.modelDir(applicationContext).absolutePath
        val libPath = applicationInfo.nativeLibraryDir + "/libonnxruntime.so"
        // start the engine in the background: on the main thread it froze the app
        engineReady = serviceScope.launch(Dispatchers.IO) {
            com.brahmadeo.supertonic.tts.utils.AssetManager.ensureHomosolver(applicationContext)
            SupertonicTTS.appContext = applicationContext
            SupertonicTTS.initialize(modelPath, libPath)
        }
        // Prewarm: synthesize a throwaway "." in the background so XNNPACK
        // JITs its kernels and ORT lays out activation buffers before the
        // user's first real request. Saves ~300-700 ms off the first audible
        // word on weak SoCs. Best-effort; idempotent (SupertonicTTS guards
        // against double-prewarming).
        serviceScope.launch(Dispatchers.IO) {
            engineReady?.join()
            val prefs = getSharedPreferences("SupertonicPrefs", MODE_PRIVATE)
            val voiceFile = prefs.getString("selected_voice", "ru_f1.json") ?: "ru_f1.json"
            val stylePath = File(filesDir,
                "${com.brahmadeo.supertonic.tts.utils.AssetManager.MODEL_VERSION}/voice_styles/$voiceFile"
            ).absolutePath
            SupertonicTTS.prewarm(stylePath)
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val job = com.brahmadeo.supertonic.tts.utils.ExportJob
        if (intent?.action == job.ACTION_RESUME || (intent == null && job.pending(this) != null)) {
            // the app was killed while saving a book: go on (started again by the system,
            // the alarm, the notification or the app being opened)
            resumeExport()
            return START_STICKY
        } else if (intent?.action == job.ACTION_STICKY) {
            // saving a book: if the system kills the app for memory, it starts this service again
            return START_STICKY
        } else if (intent == null) {
            stopSelf(startId)
            return START_NOT_STICKY
        }
        if (intent?.action == "STOP_PLAYBACK") {
            // 3.18: the book was being saved by itself: not again in a quarter of an hour
            if (autoSaving) com.brahmadeo.supertonic.tts.utils.BookPrep.holdOff(this)
            stopServicePlayback()
        } else if (intent?.action == "TERA_PLAY") {
            playOrResume()
        } else if (intent?.action == "TERA_PAUSE") {
            pause()
        } else if (intent?.action == "TERA_NEXT") {
            skipPhrase(1)
        } else if (intent?.action == "TERA_PREV") {
            skipPhrase(-1)
        } else if (intent?.action == WIDGET_PLAY || intent?.action == WIDGET_BACK || intent?.action == WIDGET_ON) {
            fromWidget(intent.action!!)
        } else if (intent?.action == "TERA_SLEEP15") {
            com.brahmadeo.supertonic.tts.utils.SleepTimer.extend(this, 15)
            try { updateNotification(getString(if (isPlaying) R.string.notif_playing else R.string.notif_paused)) } catch (_: Exception) { }
        } else if (intent?.action == com.brahmadeo.supertonic.tts.utils.BookPrep.ACTION_PREPARE) {
            startPrepare(intent.getBooleanExtra("by_hand", false))
        } else if (intent?.action == com.brahmadeo.supertonic.tts.utils.BookPrep.ACTION_SAVE) {
            saveBook(null)
        } else if (intent?.action == com.brahmadeo.supertonic.tts.utils.RemotePrep.ACTION) {
            startRemotePrepare(intent.getBooleanExtra("resume", false), intent.getStringExtra("book"))
        } else if (intent?.action == com.brahmadeo.supertonic.tts.utils.BookPrep.ACTION_REDO_CHAPTER) {
            redoChapter()
        } else if (intent?.action == com.brahmadeo.supertonic.tts.utils.RemotePrep.ACTION_DEQUEUE) {
            intent.getStringExtra("book")?.let { com.brahmadeo.supertonic.tts.utils.BookFile.forget(this, it) }
            intent.getStringExtra("book")?.let { b -> remoteQueueEdit { it.removeAll { q -> q.first == b } } }
        } else if (intent?.action == com.brahmadeo.supertonic.tts.utils.RemotePrep.ACTION_STOP) {
            remoteUserStop = true
            remoteForgetFiles()
            // (at once: the phone may be switched off before the voicing has let go)
            remoteQueueEdit { it.clear() }
            com.brahmadeo.supertonic.tts.utils.RemotePrep.saveQueue(this, emptyList())
            remoteJob?.cancel()
        } else if (intent?.action == com.brahmadeo.supertonic.tts.utils.BookPrep.ACTION_STOP) {
            // 2.05: the phone's own preparing stopped (its switch, its button) no longer stops the server
            // voicing; the shared notification's "stop" stops the server only when nothing else is prepared
            val wasPreparing = preparing
            // 3.18: the settings' "stop" while the book is being saved
            if (com.brahmadeo.supertonic.tts.utils.ExportJob.runningHere) {
                if (autoSaving) com.brahmadeo.supertonic.tts.utils.BookPrep.holdOff(this)
                stopServicePlayback()
            }
            if (intent.getBooleanExtra("hold", false)) com.brahmadeo.supertonic.tts.utils.BookPrep.holdOff(this)
            stopPrepare(intent.getBooleanExtra("next", false))
            if (!wasPreparing && intent.getBooleanExtra("hold", false) && remoteJob?.isActive == true) {
                remoteUserStop = true; remoteForgetFiles(); remoteJob?.cancel()
            }
        } else if (intent?.action == ACTION_PREVIEW) {
            previewVoice(intent.getStringExtra("text") ?: "", intent.getStringExtra("voice") ?: "",
                intent.getFloatExtra("speed", 1f))
        } else if (intent?.action == "RESET_ENGINE" && com.brahmadeo.supertonic.tts.utils.ExportJob.runningHere) {
            // an audiobook is being saved: the new model is taken after it (cutting it would lose the save)
            Log.i(TAG, "model change postponed: an export is running")
            serviceScope.launch {
                while (com.brahmadeo.supertonic.tts.utils.ExportJob.runningHere) delay(2000)
                try { startService(Intent(this@PlaybackService, PlaybackService::class.java).setAction("RESET_ENGINE")) } catch (_: Exception) { }
            }
        } else if (intent?.action == "RESET_ENGINE") {
            // reload in the background: loading the models takes seconds, and on the
            // main thread it froze the app ("не отвечает"); reading waits for engineReady
            val modelPath = com.brahmadeo.supertonic.tts.utils.AssetManager.modelDir(applicationContext).absolutePath
            val libPath = applicationInfo.nativeLibraryDir + "/libonnxruntime.so"
            val previous = engineReady
            // reading now: it goes on with the new model from the phrase being heard; paused — it is
            // stopped (the place is kept); a phrase being made with the old model ends before it is let go
            val again = lastPlay
            val replayAt = if (isPlaying && isSynthesizing && again != null) currentSentenceIndex.coerceAtLeast(0) else -1
            val stopping = if (isSynthesizing && replayAt < 0) stopServicePlayback(keepCard = true) else null
            val old = synthesisJob
            val oldPrep = prepJob
            engineReady = serviceScope.launch(Dispatchers.IO) {
                previous?.join()
                stopping?.join()
                for (j in listOf(old, oldPrep)) if (j != null && j.isActive) {
                    SupertonicTTS.setCancelled(true)
                    j.cancelAndJoin()
                    SupertonicTTS.setCancelled(false)
                }
                SupertonicTTS.release()
                com.brahmadeo.supertonic.tts.utils.AssetManager.ensureHomosolver(applicationContext)
                SupertonicTTS.appContext = applicationContext
                SupertonicTTS.initialize(modelPath, libPath)
            }
            if (replayAt >= 0 && again != null) synthesizeAndPlay(again.text, again.lang, again.style, liveSpeed, again.steps, replayAt)
        }
        return START_NOT_STICKY
    }

    fun isServiceActive(): Boolean {
        return isPlaying || isSynthesizing
    }

    fun addToQueue(text: String, lang: String, stylePath: String, speed: Float, steps: Int, startIndex: Int) {
        QueueManager.add(QueueItem(
            text = text,
            lang = lang,
            stylePath = stylePath,
            speed = speed,
            steps = steps,
            startIndex = startIndex
        ))
    }

    private var synthesisJob: Job? = null
    private var previewJob: Job? = null
    @Volatile private var sleepPhrase = -1          // sleep timer: the phrase let to finish
    @Volatile private var sleepVolume = 1f           // the voice's loudness while the timer fades it out
    private var sleepShown = Int.MIN_VALUE           // the timer state the notification shows
    @Volatile private var sleepNextChapter = false   // the timer stopped at a chapter's end: shaking goes on with the next one
    @Volatile private var stopShakeUntil = 0L        // after the timer's stop: shaking goes on reading until then (elapsed ms)
    private var shakeWake: android.os.PowerManager.WakeLock? = null
    private val shaker by lazy { com.brahmadeo.supertonic.tts.utils.ShakeDetector(this) { onShake() } }

    /**
     * The sleep timer stopped the reading. If shaking may go on with it (Settings: within N minutes), the
     * card stays (paused) and the phone listens for shaking that long. Returns: keep the card.
     */
    private fun sleepStopped(atChapterEnd: Boolean): Boolean {
        val st = com.brahmadeo.supertonic.tts.utils.SleepTimer
        st.stoppedReading(this)
        sleepNextChapter = atChapterEnd
        val win = st.shakeWindowLeft(this)
        if (win <= 0L) return false
        stopShakeUntil = android.os.SystemClock.elapsedRealtime() + win
        shaker.enable(true)
        // the screen is off: without this the phone sleeps and hears no shaking
        try {
            shakeWake = (getSystemService(POWER_SERVICE) as android.os.PowerManager)
                .newWakeLock(android.os.PowerManager.PARTIAL_WAKE_LOCK, "TeraTTS:sleepShake")
                .apply { setReferenceCounted(false); acquire(win + 5_000L) }
        } catch (_: Exception) { }
        val until = stopShakeUntil
        serviceScope.launch {
            delay(win)
            if (stopShakeUntil == until) endShakeWindow()
        }
        return true
    }

    private fun endShakeWindow() {
        if (stopShakeUntil == 0L) return
        stopShakeUntil = 0L
        com.brahmadeo.supertonic.tts.utils.SleepTimer.closeShakeWindow(this)
        shaker.enable(false)
        try { if (shakeWake?.isHeld == true) shakeWake?.release() } catch (_: Exception) { }
        shakeWake = null
    }

    /** Shaken: the last minute — the timer starts again; soon after it stopped the reading — the reading goes on. */
    private fun onShake() {
        val st = com.brahmadeo.supertonic.tts.utils.SleepTimer
        if (stopShakeUntil > 0L && !isPlaying) {
            val next = sleepNextChapter
            endShakeWindow()
            shaker.buzz()
            st.restart(this)
            Log.i(TAG, "sleep timer: shaken after the stop — reading on" + if (next) " (next chapter)" else "")
            val a = lastPlay
            if (next && a != null) continueWithNextChapter(a.lang, a.style, a.steps) else playOrResume()
        } else if (isPlaying && st.active(this)) {
            shaker.buzz()
            st.restart(this)
            Log.i(TAG, "sleep timer: shaken — started again")
        }
    }
    private var previewTrack: AudioTrack? = null

    /**
     * A phrase in [voice] for the Characters window — on its own short track, apart
     * from the reading (which is stopped first, so the two do not talk at once).
     */
    private fun previewVoice(text: String, voice: String, speed: Float) {
        if (text.isBlank() || voice.isEmpty()) return
        previewJob?.cancel()
        try { previewTrack?.stop(); previewTrack?.release() } catch (_: Exception) {}
        previewTrack = null
        previewJob = serviceScope.launch(Dispatchers.IO) {
            if (isPlaying || isSynthesizing) {
                withContext(Dispatchers.Main) { stopServicePlayback() }
                delay(300)
                synthesisJob?.join()
            }
            engineReady?.join()
            SupertonicTTS.setCancelled(false)
            val prefs = getSharedPreferences("SupertonicPrefs", MODE_PRIVATE)
            val lang = prefs.getString("selected_lang", "ru") ?: "ru"
            val steps = prefs.getInt("diffusion_steps", 5)
            val prepared = textNormalizer.normalize(text, lang, false)
            // as loud as it will be in the book: next to the narrator (or the main voice)
            val main = prefs.getString("last_voice_path", "") ?: ""
            val ref = com.brahmadeo.supertonic.tts.utils.RolePrefs.narratorVoice(this@PlaybackService).takeIf { it.isNotEmpty() }
                ?.let { com.brahmadeo.supertonic.tts.utils.RolePrefs.pathOf(this@PlaybackService, it) } ?: main
            val gain = VOLUME_BOOST_FACTOR * com.brahmadeo.supertonic.tts.utils.VoiceLoudness.factor(this@PlaybackService, voice, ref)
            // as fast as it will be in the book (a slow voice made from a recording is sped up)
            val previewSpeed = (speed * com.brahmadeo.supertonic.tts.utils.VoiceTempo.factor(this@PlaybackService, voice, ref)).coerceIn(0.5f, 2.5f)
            val pcm = SupertonicTTS.generateAudio(prepared, lang, voice, previewSpeed, 0f, steps,
                gain, null) ?: return@launch
            com.brahmadeo.supertonic.tts.utils.VoiceLoudness.observe(this@PlaybackService, voice, pcm, gain, SupertonicTTS.getAudioSampleRate())
            com.brahmadeo.supertonic.tts.utils.VoiceTempo.observe(this@PlaybackService, voice, prepared, pcm, previewSpeed, SupertonicTTS.getAudioSampleRate())
            if (!isActive || pcm.isEmpty()) return@launch
            val rate = SupertonicTTS.getAudioSampleRate()
            val heard = com.brahmadeo.supertonic.tts.utils.SoundColor.stream(this@PlaybackService, rate)?.process(pcm) ?: pcm
            val track = try {
                AudioTrack.Builder()
                    .setAudioAttributes(AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
                    .setAudioFormat(AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(rate)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build())
                    .setTransferMode(AudioTrack.MODE_STATIC)
                    .setBufferSizeInBytes(pcm.size)
                    .build()
            } catch (e: Exception) { Log.e(TAG, "preview track", e); return@launch }
            previewTrack = track
            try {
                track.write(heard, 0, heard.size)
                track.play()
                delay(pcm.size / 2 * 1000L / rate + 300)
            } catch (_: Exception) {
            } finally {
                try { track.stop(); track.release() } catch (_: Exception) {}
                if (previewTrack === track) previewTrack = null
            }
        }
    }

    // ---- what is being heard: phrase start frames in the written audio vs the playback head ----
    private val timeline = java.util.concurrent.CopyOnWriteArrayList<LongArray>()   // [phrase index, start frame]
    @Volatile private var framesWritten = 0L
    @Volatile private var headBase = 0L

    private class PreparedPlayback(
        val generation: Int, val times: PhraseTimes, val startSample: Long, val speed: Float
    ) {
        fun sampleAt(head: Long): Long = times.heardSample(startSample, head, speed)
    }

    @Volatile private var preparedPlayback: PreparedPlayback? = null

    private fun playbackHead(): Long =
        audioTrack?.let { (it.playbackHeadPosition.toLong() and 0xffffffffL) - headBase } ?: 0L

    private fun notifyListenerSpoken(index: Int, fraction: Float) {
        val n = listeners.beginBroadcast()
        for (i in 0 until n) {
            try { listeners.getBroadcastItem(i).onSpokenPosition(index, fraction) } catch (_: RemoteException) {}
        }
        listeners.finishBroadcast()
    }

    /** Reading speed; the slider on the playback screen changes it while reading (next sentence on). */
    @Volatile var liveSpeed: Float = 1.0f

    // ---- "now playing": the book and the phrase, for the notification, lock screen and AOD ----
    private data class PlayArgs(val text: String, val lang: String, val style: String, val steps: Int)
    @Volatile private var lastPlay: PlayArgs? = null
    @Volatile private var nowBook = ""
    @Volatile private var nowChapter = ""
    @Volatile private var nowPhrase = ""
    private var appIconBitmap: android.graphics.Bitmap? = null

    private fun appIcon(): android.graphics.Bitmap? = appIconBitmap ?: try {
        androidx.core.content.ContextCompat.getDrawable(this, R.mipmap.ic_launcher)?.toBitmap(192, 192)
    } catch (e: Exception) { null }.also { appIconBitmap = it }

    /** The book's title (as in the library) for a chapter of it; the app's name otherwise. */
    private fun bookTitleFor(text: String): String {
        val path = com.brahmadeo.supertonic.tts.utils.BookSession.currentPath(this)
        if (path != null && com.brahmadeo.supertonic.tts.utils.BookSession.scopeFor(this, text).isNotEmpty()) {
            com.brahmadeo.supertonic.tts.utils.EbookManager.getRecentBooks(this).firstOrNull { it.path == path }
                ?.title?.takeIf { it.isNotBlank() && !it.startsWith("book_") }?.let { return it }
            com.brahmadeo.supertonic.tts.utils.EbookManager.originalName(this, path)?.let { return it }
        }
        return getString(R.string.app_name)
    }

    /** The phrase being heard: the title on the lock screen / AOD card and in the notification. */
    private fun setNowPlaying(phrase: String) {
        nowPhrase = phrase.trim().replace(Regex("\\s+"), " ").take(160)
        try {
            mediaSession.setMetadata(MediaMetadataCompat.Builder()
                .putString(MediaMetadataCompat.METADATA_KEY_TITLE, nowPhrase.ifEmpty { nowBook })
                .putString(MediaMetadataCompat.METADATA_KEY_DISPLAY_TITLE, nowPhrase.ifEmpty { nowBook })
                .putString(MediaMetadataCompat.METADATA_KEY_ARTIST, nowBook)
                .putString(MediaMetadataCompat.METADATA_KEY_DISPLAY_SUBTITLE, nowBook)
                .putString(MediaMetadataCompat.METADATA_KEY_ALBUM, nowChapter)
                .putBitmap(MediaMetadataCompat.METADATA_KEY_ALBUM_ART, appIcon())
                .build())
            if (isPlaying) updateNotification(getString(R.string.notif_playing))
        } catch (e: Exception) { Log.w(TAG, "now playing", e) }
    }

    /** Play from the lock screen / notification: continue a paused reading, or start the last one again. */
    fun playOrResume() {
        if (isSynthesizing) { play(); return }
        val a = lastPlay ?: storedPlay() ?: return
        synthesizeAndPlay(a.text, a.lang, a.style, liveSpeed, a.steps,
            if (lastPlay != null && currentSentenceIndex >= 0) currentSentenceIndex else RESUME_INDEX)
    }

    /** What was read last, when this service has read nothing yet (the app was closed); its pace too (it was 1× till 3.30). */
    private fun storedPlay(): PlayArgs? {
        val p = getSharedPreferences("SupertonicPrefs", MODE_PRIVATE)
        val t = p.getString("last_text", "") ?: ""
        if (t.isEmpty()) return null
        liveSpeed = p.getFloat("last_speed", 1f).coerceIn(0.5f, 2.5f)
        return PlayArgs(t, p.getString("last_lang", "ru") ?: "ru", p.getString("last_voice_path", "") ?: "", p.getInt("last_steps", 5))
    }

    // ---- 3.30: the home screen widget ----
    private var widgetSteps = 0
    private var widgetJob: Job? = null
    /** A reading was begun and has not found its place in the chapter yet (the engine may still be loading). */
    @Volatile private var placing = false
    private fun dropWidgetSteps() { widgetSteps = 0; widgetJob?.cancel() }

    /** A button of the widget. It starts this service as a foreground one: the card is shown at once, whatever follows. */
    private fun fromWidget(action: String) {
        if (exporting) {
            // (a book being saved is not cut short)
            try { startForegroundService(getString(R.string.notif_exporting), false) } catch (e: Exception) { Log.w(TAG, "widget: ${e.message}") }
            return
        }
        // another book opened meanwhile, not begun yet: the widget shows that one, and reads it
        val shown = getSharedPreferences("SupertonicPrefs", MODE_PRIVATE).getString("last_text", "") ?: ""
        if (!isPlaying && !starting && shown.isNotEmpty() && lastPlay?.let { it.text.trim() != shown.trim() } == true) {
            lastPlay = null; preparedPlayback = null; currentSentenceIndex = -1; nowBook = ""
        }
        if (nowBook.isEmpty()) storedPlay()?.let { nowBook = bookTitleFor(it.text) }
        try { startForegroundService(getString(if (isPlaying) R.string.notif_playing else R.string.notif_synthesizing), true) }
        catch (e: Exception) { Log.w(TAG, "widget: ${e.message}") }
        if (action == WIDGET_PLAY) {
            dropWidgetSteps()
            if (isPlaying || starting) pause()
            else if (lastPlay == null) storedPlay()?.let { synthesizeAndPlay(it.text, it.lang, it.style, liveSpeed, it.steps, RESUME_INDEX) }
            else playOrResume()
            leaveIfIdle()
            return
        }
        // taps one after another are one step: two taps — two minutes
        widgetSteps += if (action == WIDGET_ON) 1 else -1
        widgetJob?.cancel()
        widgetJob = serviceScope.launch {
            delay(450)
            // (a reading just begun does not know its place yet)
            var n = 0
            while ((starting || placing) && n++ < 600) delay(100)
            if (exporting || starting || placing) { widgetSteps = 0; return@launch }
            val steps = widgetSteps
            widgetSteps = 0
            if (steps != 0) skipTime(if (steps > 0) 1 else -1, WIDGET_STEP * kotlin.math.abs(steps))
            leaveIfIdle()
        }
    }

    /** Nothing is read after a button of the widget (no book yet): the card does not stay. */
    private fun leaveIfIdle() {
        if (isServiceActive() || starting || cardKept || preparing || exporting || remoteJob?.isActive == true || com.brahmadeo.supertonic.tts.utils.ExportJob.runningHere) return
        stopForeground(STOP_FOREGROUND_REMOVE)
    }

    /** A phrase back / forward from the notification or the lock screen. */
    fun skipPhrase(d: Int) {
        val a = lastPlay ?: return
        val i = (currentSentenceIndex.coerceAtLeast(0) + d).coerceAtLeast(0)
        synthesizeAndPlay(a.text, a.lang, a.style, liveSpeed, a.steps, i)
    }

    /** 2.37: the second heard in the prepared file of the chapter being read (paused too); -1 — live or none. */
    fun positionSeconds(): Double {
        val r = preparedPlayback?.takeIf { it.generation == playGen.get() } ?: return -1.0
        val head = try { playbackHead() } catch (_: Exception) { return -1.0 }
        return r.sampleAt(head).toDouble() / r.times.rate
    }

    /** 2.09: [d] steps of the chosen time (SkipStep); on past the chapter's end — the next chapter of the book. */
    fun skipTime(d: Int, step: Int? = null) {
        // (3.30: nothing read by this service yet — from the place where the last book was left)
        val cold = lastPlay == null
        val a = lastPlay ?: storedPlay() ?: return
        val sentences = BookSpeech.split(this@PlaybackService, textNormalizer, a.text, autoDetectRussian(a.text, a.lang))
        val ss = com.brahmadeo.supertonic.tts.utils.SkipStep
        val seconds = step ?: ss.seconds(this)
        val recorded = preparedPlayback?.takeIf { it.generation == playGen.get() }
        val target = recorded?.let {
            val head = try { playbackHead() } catch (_: Exception) { return@let null }
            it.sampleAt(head).toDouble() / it.times.rate + d * seconds * it.speed.toDouble()
        }
        if (target != null && recorded != null && target >= 0.0 && target < recorded.times.duration) {
            val phrase = recorded.times.pointAt(target).phrase
            synthesizeAndPlay(a.text, a.lang, a.style, liveSpeed, a.steps, phrase, target)
            return
        }
        val to = if (target == null) ss.byTime(sentences,
            if (cold) resumeIndex(this, a.text, sentences, liveSpeed, rewind = false) ?: 0 else currentSentenceIndex.coerceAtLeast(0), d, seconds, liveSpeed) else null
        when {
            to != null -> synthesizeAndPlay(a.text, a.lang, a.style, liveSpeed, a.steps, to)
            // (the chapter goes on until the next one is opened: starting it stops this one)
            d > 0 && com.brahmadeo.supertonic.tts.utils.BookSession.matches(this, a.text) ->
                continueWithNextChapter(a.lang, a.style, a.steps,
                    target?.let { (it - recorded!!.times.duration).coerceAtLeast(0.0) })
            // back from the chapter's start: the last seconds of the chapter before (as the screen's button)
            d < 0 && com.brahmadeo.supertonic.tts.utils.BookSession.matches(this, a.text) -> serviceScope.launch {
                val gen = playGen.get()
                val prev = try {
                    withContext(Dispatchers.IO) { com.brahmadeo.supertonic.tts.utils.BookSession.stepChapter(this@PlaybackService, -1) }
                } catch (e: Exception) { null }
                if (gen != playGen.get()) return@launch
                if (prev == null) { synthesizeAndPlay(a.text, a.lang, a.style, liveSpeed, a.steps, 0); return@launch }
                val t = prev.trim()
                val text = if (a.lang.lowercase().startsWith("ko") || t.endsWith(" .")) t else "$t ."
                getSharedPreferences("SupertonicPrefs", MODE_PRIVATE).edit().putString("last_text", text)
                    .putLong("last_text_time", System.currentTimeMillis()).apply()
                notifyListenerTextChanged()
                val s = BookSpeech.split(this@PlaybackService, textNormalizer, text, autoDetectRussian(text, a.lang))
                val back = target?.let { kotlin.math.ceil(-it / recorded!!.speed).toInt() } ?: seconds
                synthesizeAndPlay(text, a.lang, a.style, liveSpeed, a.steps, ss.fromEnd(s, back, liveSpeed), target)
            }
            else -> synthesizeAndPlay(a.text, a.lang, a.style, liveSpeed, a.steps, if (d < 0) 0 else (sentences.size - 1).coerceAtLeast(0))
        }
    }

    fun synthesizeAndPlay(
        text: String, lang: String, stylePath: String, speed: Float, steps: Int,
        startIndex: Int = 0, startAtSeconds: Double? = null
    ) {
        val gen = playGen.incrementAndGet()
        preparedPlayback = null
        PhraseTimes.remaining.value = null
        starting = true
        placing = true
        cardKept = false
        liveSpeed = speed
        lastPlay = PlayArgs(text, lang, stylePath, steps)
        nowBook = bookTitleFor(text)
        nowChapter = text.lineSequence().map { it.trim() }.firstOrNull { it.isNotEmpty() }?.take(80) ?: ""
        serviceScope.launch {
            // Cancel any in-flight synthesis, but keep the AudioTrack alive so the
            // next sentence can stream straight in without a re-init delay.
            // (3.32: a job already told to stop but still finishing its phrase is waited for as well: a second start in
            // that time did not wait, and the old job's end then stopped the new reading)
            if (synthesisJob?.isCompleted == false) {
                // (a chapter that played from its file did not use the engine: the book being prepared
                // alongside keeps its phrase)
                if (!(fromFile && preparing)) SupertonicTTS.setCancelled(true)
                synthesisJob?.cancelAndJoin()
            }
            fromFile = false     // (until this chapter is found made beforehand)
            // paused / stopped (or started again) while the previous phrase was finishing
            if (gen != playGen.get()) return@launch

            val rate = SupertonicTTS.getAudioSampleRate()
            ensureAudioTrack(rate)
            // pause first: flush() is ignored on a playing track, and the frame count must start afresh
            try { audioTrack?.pause(); audioTrack?.flush() } catch (_: Exception) {}
            timeline.clear()
            framesWritten = 0L
            headBase = try { (audioTrack?.playbackHeadPosition ?: 0).toLong() and 0xffffffffL } catch (_: Exception) { 0L }

            isSynthesizing = true
            isPlaying = true
            SupertonicTTS.setCancelled(false)
            watchCalls()

            updatePlaybackState(PlaybackStateCompat.STATE_BUFFERING)
            startForegroundService(getString(R.string.notif_synthesizing), false)
            // the player shows "pause" at once: a tap while the first phrase is being made
            // pauses it (it used to show "play", and a tap restarted the phrase)
            notifyListenerState(true)

            wakeLock?.acquire(10 * 60 * 1000L)

            if (!requestAudioFocus()) {
                Log.w(TAG, "Audio Focus denied")
                headsetLog("audio focus denied")
            }

            // When pre-roll is OFF (default) we kick AudioTrack into PLAYING
            // immediately so the first synthesized chunk plays as soon as it
            // arrives — same as before this feature existed. When pre-roll is
            // ON we keep AudioTrack stopped here; the consumer below starts
            // playback only after enough audio is buffered in the channel.
            // Writing PCM to AudioTrack in PAUSED state is a no-op on Android
            // (it returns immediately without queuing), so we have to hold
            // the chunks in the in-memory channel until play() is called.
            val preRollEnabled = PlaybackPrefs.preRollEnabled
            if (!preRollEnabled) {
                try {
                    if (audioTrack?.state == AudioTrack.STATE_INITIALIZED &&
                        audioTrack?.playState != AudioTrack.PLAYSTATE_PLAYING) {
                        audioTrack?.play()
                    }
                } catch (e: IllegalStateException) {
                    Log.e(TAG, "AudioTrack.play() failed", e)
                }
            }

            // Auto-detect Russian when the in-app language picker disagrees
            // with the actual text content. Mirrors the same heuristic used
            // in SupertonicTextToSpeechService for system-TTS calls, so
            // pasting Russian into an "English"-selected session still routes
            // through the Russian normalisation path (numbers, accent
            // dictionary).
            val effectiveLang = autoDetectRussian(text, lang)

            val tStart = android.os.SystemClock.elapsedRealtime()
            var firstSoundLogged = false
            starting = false
            synthesisJob = launch(Dispatchers.IO) {
                engineReady?.join()
                Log.i("TeraStart", "engine ready after ${android.os.SystemClock.elapsedRealtime() - tStart} ms")
                // with the screen off the phone cuts CPU, so give it audio priority
                try {
                    android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_AUDIO)
                } catch (_: Throwable) { }
                val sentences = BookSpeech.split(this@PlaybackService, textNormalizer, text, effectiveLang)
                val totalSentences = sentences.size
                val paraEnds = paragraphEnds(text, sentences)
                // Where reading stopped in this very text is remembered, so going to the
                // settings (another voice, roles…) and pressing play again continues
                // from the same sentence instead of the beginning.
                val positions = getSharedPreferences(POSITIONS_PREFS, MODE_PRIVATE)
                val posKey = positionKey(text)
                // resumed: the saved place, a minute back
                // a chapter of the book being read (any, not only the last one): make it current
                com.brahmadeo.supertonic.tts.utils.BookSession.adopt(this@PlaybackService, text)
                // the book's place (Locator-like: chapter, progression, quote) when reading a book
                val bookScope = com.brahmadeo.supertonic.tts.utils.BookSession.scopeFor(this@PlaybackService, text)
                val prepBook = com.brahmadeo.supertonic.tts.utils.BookSession.currentPath(this@PlaybackService)
                    ?.takeIf { bookScope.isNotEmpty() }
                val prepared = prepBook?.let { com.brahmadeo.supertonic.tts.utils.BookPrep.find(this@PlaybackService, it, text, totalSentences, stylePath) }
                val times = prepared?.let { PhraseTimes(it.starts, it.pcmRate) }
                val point = startAtSeconds?.let { times?.pointAt(it) }
                val requestedIndex = point?.phrase ?: if (startIndex == RESUME_INDEX) {
                    resumeIndex(this@PlaybackService, text, sentences, speed) ?: 0
                } else startIndex
                // the session's chapter number only if this text IS the session's chapter: a text of
                // another book (known by its beginning) would take that book's number — and its
                // place jumped to another chapter or the start (Huawei, two books, 1.26)
                val bookChapter = if (com.brahmadeo.supertonic.tts.utils.BookSession.isCurrent(this@PlaybackService, text))
                    com.brahmadeo.supertonic.tts.utils.BookSession.currentIndex(this@PlaybackService) else -1
                val chunkRanges = if (bookScope.isNotEmpty()) com.brahmadeo.supertonic.tts.utils.DialogueAnalyzer2.locateRanges(text, sentences) else emptyList()
                fun savePosition(idx: Int) {
                    val now = System.currentTimeMillis()
                    // the place's journal: the voice's place every 2 minutes (and at the stop, see stopPlayback)
                    if (now - placeLoggedAt > 120_000L) {
                        placeLoggedAt = now
                        com.brahmadeo.supertonic.tts.utils.BookSession.log(this@PlaybackService,
                            "place: voice → chapter $bookChapter, phrase ${idx + 1}/${sentences.size} «${sentences.getOrNull(idx)?.take(40) ?: ""}»")
                    }
                    positions.edit().putInt(posKey, sentences.mainPhrase(idx)).putLong(posKey + "_t", now)
                        .putString("last_pos_prefix", text.trim().take(160)).putInt("last_pos_index", sentences.mainPhrase(idx))
                        .putLong("last_pos_time", now).apply()
                    chunkRanges.getOrNull(idx)?.let { r ->
                        com.brahmadeo.supertonic.tts.utils.BookPositions.save(this@PlaybackService, bookScope, bookChapter,
                            r.first.toFloat() / text.length.coerceAtLeast(1),
                            text.substring(r.first, minOf(text.length, r.first + 80)))
                    }
                }
                val validStartIndex = if (requestedIndex in 0 until totalSentences) requestedIndex
                    else if (requestedIndex >= totalSentences) (totalSentences - 1).coerceAtLeast(0) else 0
                currentSentenceIndex = validStartIndex
                if (gen == playGen.get()) placing = false
                val preparedSpeed = if (kotlin.math.abs(speed - 1f) > 0.01f) speed else 1f
                val recording = times?.let {
                    PreparedPlayback(gen, it, point?.sample ?: it.startOf(validStartIndex), preparedSpeed)
                }
                preparedPlayback = recording
                val firstOffset = point?.let { it.sample - times!!.startOf(validStartIndex) } ?: 0L
                // a timer that ran out while nothing was read does not stop the reading just started
                if (com.brahmadeo.supertonic.tts.utils.SleepTimer.expired(this@PlaybackService)) {
                    com.brahmadeo.supertonic.tts.utils.SleepTimer.off(this@PlaybackService)
                }
                sleepPhrase = -1
                // 2.00: reading again — no shaking to go on with; «always on when reading starts»; full loudness
                endShakeWindow()
                com.brahmadeo.supertonic.tts.utils.SleepTimer.autoStart(this@PlaybackService)
                sleepVolume = 1f
                try { audioTrack?.setVolume(1f) } catch (_: Exception) { }

                val prefs = getSharedPreferences("SupertonicPrefs", MODE_PRIVATE)
                val isAdvancedEnabled = prefs.getBoolean("is_advanced_normalization", false)

                // the beginning of this chapter made ahead, while the end of the last one played: used;
                // made for another text (the reader jumped elsewhere): dropped
                // …and with the same settings: what was made ahead stayed and was taken again by any
                // new start of this chapter — roles turned off (or voices changed) and "play", and the
                // chapter went on in the old voices (tolyos, 1.26)
                val early = ahead?.takeIf { it.text == text && it.style == stylePath &&
                    it.notes == (sentences is NotePhrases) && it.fp == com.brahmadeo.supertonic.tts.utils.BookPrep.fingerprint(this@PlaybackService, stylePath) }
                if (early == null) { ahead?.stop = true; ahead = null; aheadEpoch++ }
                // 3.24: this reading's phrases may go on one from another (and from those made ahead)
                val chain: Any = early ?: Any()
                // who says each phrase, in which voice, at which pace and loudness (shared with BookPrep)
                // the role model (if it is on) reads the beginning of this chapter before it is read, the rest of
                // it and the next chapter — while it is read (1.54; see roleModelFirst, roleModelAhead). A chapter
                // made beforehand into a file has its roles in the file.
                roleAheadMark = null
                val roleFrom = chunkRanges.getOrNull(validStartIndex)?.first ?: 0
                val roleLive = prepared == null
                // the next chapter reached by reading (begun from what was made ahead): no wait — the model read it
                // while the last one was read (1.56)
                if (early == null && roleLive) roleModelFirst(text, bookScope, roleFrom) { gen != playGen.get() || !isActive }
                // 2.21: the language model's roles (the owner's option): a chapter not asked yet is asked now, once,
                // waited for half a minute at most (then it is read by the rules and the role model)
                if (roleLive && bookScope.isNotEmpty() && com.brahmadeo.supertonic.tts.utils.RoleLlm.enabled(this@PlaybackService) &&
                    !com.brahmadeo.supertonic.tts.utils.RoleLlm.ready(this@PlaybackService, bookScope, text) &&
                    llmFirstTried.add(bookScope + "|" + com.brahmadeo.supertonic.tts.utils.BookPrep.textKey(text))) {
                    // (asked in the background: its answer is kept even if it comes after the half minute)
                    val ask = serviceScope.async(Dispatchers.IO) { roleLlmAsk(text, bookScope, 180_000) }
                    kotlinx.coroutines.withTimeoutOrNull(30_000) { ask.await() }
                }
                // the plan made ahead only if the model has read no more of the chapter since (1.56: every start of
                // such a chapter took that plan — made by the rules alone — though the model had worked it out)
                val earlyPlan = early?.plan?.takeIf { (early.modelReady || !com.brahmadeo.supertonic.tts.utils.RoleModel.ready(this@PlaybackService, bookScope, text)) &&
                    early.llmStamp == com.brahmadeo.supertonic.tts.utils.RoleLlm.stamp(this@PlaybackService, bookScope, text) }
                val rolePlanReady = com.brahmadeo.supertonic.tts.utils.RoleModel.ready(this@PlaybackService, bookScope, text)
                val llmPlanStamp = if (earlyPlan != null) early.llmStamp else com.brahmadeo.supertonic.tts.utils.RoleLlm.stamp(this@PlaybackService, bookScope, text)
                var plan = earlyPlan ?: voicePlan(text, sentences, stylePath,
                    com.brahmadeo.supertonic.tts.utils.BookSession.scopeFor(this@PlaybackService, text))
                roleFresh = null
                roleModelAhead(text, sentences, lang, stylePath, roleFrom, roleLive,
                    if (earlyPlan != null) early.modelReady else rolePlanReady)
                if (roleLive) roleLlmAhead(text, sentences, lang, stylePath, llmPlanStamp)
                // a chapter made beforehand (BookPrep): played from its file — no neural network, no stalls
                val prepReader = prepared?.let { com.brahmadeo.supertonic.tts.utils.BookPrep.Reader(it) { m -> com.brahmadeo.supertonic.tts.utils.BookSession.log(this@PlaybackService, m) } }
                if (prepared != null) Log.i(TAG, "Prepared audio: the chapter plays from its file")
                val playingFile = java.util.concurrent.atomic.AtomicBoolean(prepared != null)
                fun playbackStopped() = gen != playGen.get() ||
                    (!playingFile.get() && SupertonicTTS.isCancelled())
                fromFile = prepared != null
                if (prepared != null) com.brahmadeo.supertonic.tts.utils.BookSession.log(this@PlaybackService, "file: playing from ${prepared.file.name} (${prepared.rate} Hz), phrase ${requestedIndex + 1}")
                // made beforehand: the engine is free — the book is prepared further meanwhile (if it may);
                // voiced now: preparing alongside the last chapter gives the engine back
                if (prepared != null) withContext(Dispatchers.Main) { prepAlongside() } else yieldPrep()
                // shown in the player and the notification: from the file, or voiced now — and why
                // (a phone heating up "though the chapters were prepared" — 1.24 had made them useless)
                com.brahmadeo.supertonic.tts.utils.BookPrep.source.value = when {
                    prepBook == null -> null
                    prepared != null -> getString(R.string.src_file)
                    !com.brahmadeo.supertonic.tts.utils.BookPrep.enabled(this@PlaybackService) &&
                        !com.brahmadeo.supertonic.tts.utils.BookPrep.bookDir(this@PlaybackService, prepBook).exists() -> null
                    else -> getString(R.string.src_live,
                        com.brahmadeo.supertonic.tts.utils.BookPrep.whyNot(this@PlaybackService, prepBook, text, totalSentences, stylePath))
                }.also { if (it != null) Log.i(TAG, "Source: $it") }

                // Channel sizing:
                //  pre-roll OFF: 50 chunks ~ 5 s look-ahead — enough to hide
                //                per-sentence inference startup, small enough
                //                that cancel still feels responsive (worst
                //                case: 5 s of buffered audio before silence).
                //  pre-roll ON:  ~50 s capacity. We deliberately let the
                //                producer race ahead and accumulate several
                //                sentences worth of PCM in RAM before
                //                AudioTrack starts. RAM cost: ~1-3 MB for
                //                typical voice settings, never spills to disk.
                val preRollSentences = PlaybackPrefs.preRollSentences
                val channelCapacity = if (preRollEnabled) 500 else 50
                val channel = Channel<ByteArray>(capacity = channelCapacity)
                currentAudioChannel = channel
                // Synthesis runs ahead of playback. So that the highlighted sentence
                // follows the voice, the producer puts an empty marker into the audio
                // queue before each sentence; the player reports the sentence when it
                // reaches the marker, i.e. when that sentence actually starts playing.
                val sentenceMarkers = java.util.concurrent.ConcurrentHashMap<ByteArray, Int>()
                // the same for each sentence inside a phrase: [phrase index, where the sentence starts in it]
                val subMarkers = java.util.concurrent.ConcurrentHashMap<ByteArray, LongArray>()

                // When pre-roll is enabled, the consumer waits on this signal
                // before starting AudioTrack. The producer below completes it
                // once preRollSentences sentences have finished synthesis (or
                // when the input is shorter than that target — see the
                // edge-case complete() after the producer loop).
                val preRollSignal: CompletableDeferred<Unit>? =
                    if (preRollEnabled) CompletableDeferred() else null

                var statePromotedToPlaying = false
                var sawAnyAudio = false

                // Consumer: drains the channel into AudioTrack. Runs in
                // parallel with the producer below; pause/cancel polling is
                // handled inside writeToTrackBlocking. When pre-roll is on,
                // it parks on preRollSignal until the producer has enough
                // audio queued, then calls audioTrack.play() and begins
                // streaming. This is the gate that lets the buffer fill up
                // without playback racing ahead and underrunning.
                // The phrase and the word being HEARD: the track's playback head against the frame
                // at which each phrase was written — not the moment the phrase was handed to the
                // track, which runs ahead by the whole audio buffer.
                val spokenTicker = launch(Dispatchers.Main) {
                    val rate = SupertonicTTS.getAudioSampleRate().coerceAtLeast(1)
                    var lastIndex = -1
                    var lastHead = -1L
                    var lastTickMs = android.os.SystemClock.elapsedRealtime()
                    val sleep = com.brahmadeo.supertonic.tts.utils.SleepTimer
                    val markPath = if (bookChapter >= 0) com.brahmadeo.supertonic.tts.utils.BookSession.currentPath(this@PlaybackService) else null
                    while (isActive) {
                        kotlinx.coroutines.delay(120)
                        if (audioTrack == null) continue
                        val head = try { playbackHead() } catch (_: Exception) { continue }
                        if (recording != null && preparedPlayback === recording && gen == playGen.get()) {
                            val seconds = recording.times.left(recording.sampleAt(head), recording.speed)
                            if (PhraseTimes.remaining.value?.seconds != seconds || PhraseTimes.remaining.value?.text != text) {
                                PhraseTimes.remaining.value = PhraseTimes.Remaining(text, seconds)
                            }
                        }
                        val entries = timeline.toList()
                        val k = entries.indexOfLast { it[1] <= head }
                        if (k < 0) continue
                        val idx = entries[k][0].toInt()
                        val start = entries[k][1]
                        val subPos = entries[k].getOrNull(2)
                        val estimate = start + ((sentences.getOrNull(idx)?.length ?: 0) / (14f * liveSpeed) * rate).toLong()
                        val end = entries.getOrNull(k + 1)?.get(1)
                            ?: if (isSynthesizing) maxOf(framesWritten, estimate) else framesWritten
                        // the sentence being heard is known exactly (its marker); otherwise an estimate
                        val part = if (end > start) ((head - start).toFloat() / (end - start)).coerceIn(0f, 1f) else 0f
                        // 2.30: inside a sentence known by its marker the share goes on from its start to the
                        // next sentence's (it stood at the sentence's first word: the word lit on the screen stuck)
                        val fraction = if (subPos != null) {
                            val sentence = sentences.getOrNull(idx) ?: ""
                            val from = com.brahmadeo.supertonic.tts.utils.SpokenProgress.fractionAt(sentence, subPos.toInt())
                            val next = entries.getOrNull(k + 1)?.takeIf { it[0].toInt() == idx }?.getOrNull(2)
                            val to = if (next != null) com.brahmadeo.supertonic.tts.utils.SpokenProgress.startFractionAt(sentence, next.toInt()) - 0.002f else 1f
                            (from + (to - from).coerceAtLeast(0f) * part).coerceIn(0f, 1f)
                        } else part
                        if (idx != lastIndex) {
                            lastIndex = idx
                            currentSentenceIndex = idx
                            notifyListenerProgress(idx, totalSentences)
                            savePosition(idx)
                            setNowPlaying(sentences.getOrNull(idx) ?: "")
                        }
                        notifyListenerSpoken(idx, fraction)
                        // 2.00 sleep timer: its time runs only while the voice is heard (the track's head moves)
                        val audible = isPlaying && lastHead >= 0 && head > lastHead
                        sleep.tick(this@PlaybackService, audible)
                        val nowMs = android.os.SystemClock.elapsedRealtime()
                        if (audible && gen == playGen.get() && bookScope.isNotEmpty())
                            com.brahmadeo.supertonic.tts.utils.ReadingTools.listen(this@PlaybackService, (nowMs - lastTickMs).coerceIn(0L, 1000L))
                        lastTickMs = nowMs
                        lastHead = head
                        // a timer just set: the place being heard is marked («back to where the timer started»)
                        if (sleep.takeMarkRequest()) sleep.mark(this@PlaybackService, markPath, bookChapter, sentences.mainPhrase(idx),
                            chunkRanges.getOrNull(idx)?.first ?: -1, text.trim().take(160))
                        // fading out at the end
                        val vol = sleep.volume(this@PlaybackService)
                        if (kotlin.math.abs(vol - sleepVolume) > 0.01f) {
                            sleepVolume = vol
                            try { audioTrack?.setVolume(vol) } catch (_: Exception) { }
                        }
                        // the last minute: shaking starts the timer again
                        if (stopShakeUntil == 0L) shaker.enable(isPlaying && sleep.shake(this@PlaybackService) && sleep.inLastMinute(this@PlaybackService))
                        // the notification shows the minutes left and «+15»
                        val shown = sleep.version * 10_000 + (sleep.left(this@PlaybackService) ?: -5)
                        if (shown != sleepShown) { sleepShown = shown; if (isPlaying) try { updateNotification(getString(R.string.notif_playing)) } catch (_: Exception) { } }
                        // sleep timer: the time is up — let the phrase being heard finish, then stop
                        if (sleep.expired(this@PlaybackService)) {
                            if (sleepPhrase < 0) sleepPhrase = idx
                            else if (idx != sleepPhrase) {
                                sleepPhrase = -1
                                val keep = sleepStopped(false)
                                stopServicePlayback(keepCard = keep)
                                break
                            }
                        }
                    }
                }

                // 3.32: the chapter is voiced now, and its file appears (the server's came while the reading was paused, the
                // voices put back…): the reading goes over to it at the beginning of the next phrase
                val fileWatch = if (prepared != null || prepBook == null) null else launch(Dispatchers.IO) {
                    // the phrase heard in 60 ms: the change falls into the silence between phrases
                    fun heard(): Int {
                        if (audioTrack == null) return -1
                        val head = try { playbackHead() } catch (_: Exception) { return -1 }
                        return timeline.toList().lastOrNull { it[1] <= head + SupertonicTTS.getAudioSampleRate() * 60L / 1000 }?.get(0)?.toInt() ?: -1
                    }
                    while (isActive) {
                        delay(1_000)
                        if (!isPlaying) continue
                        // (the sleep timer is letting the last phrase finish)
                        if (com.brahmadeo.supertonic.tts.utils.SleepTimer.expired(this@PlaybackService)) continue
                        val there = try {
                            com.brahmadeo.supertonic.tts.utils.BookPrep.anyMade(this@PlaybackService, prepBook, text) &&
                                com.brahmadeo.supertonic.tts.utils.BookPrep.find(this@PlaybackService, prepBook, text, totalSentences, stylePath) != null
                        } catch (_: Exception) { false }
                        if (!there) continue
                        val now = heard()
                        if (now < 0) continue
                        var at = now
                        // the voice has fallen behind: this phrase is still being made and nothing of it is heard — no need to
                        // wait for it, the file has it
                        fun silent(): Boolean {
                            val last = timeline.toList().lastOrNull() ?: return false
                            return last.size == 2 && last[0].toInt() == now && last[1] >= framesWritten
                        }
                        while (isActive && (at == now || at < 0) && !silent()) { delay(15); at = heard() }
                        if (at < 0) continue
                        withContext(Dispatchers.Main) {
                            if (!turning && gen == playGen.get() && isPlaying && isSynthesizing && !starting && lastPlay?.text == text) {
                                com.brahmadeo.supertonic.tts.utils.BookSession.log(this@PlaybackService,
                                    "file: the chapter being read is ready — on from it at phrase ${at + 1}")
                                synthesizeAndPlay(text, lang, stylePath, liveSpeed, steps, at)
                            }
                        }
                    }
                }

                val playerJob = launch(Dispatchers.IO) {
                    // Bump this thread's scheduling priority to AUDIO (-16
                    // nice). Android's audio framework gives such threads
                    // first-class treatment — they preempt regular user
                    // threads and even background GC where possible. Without
                    // this, the consumer competes with whatever else is on
                    // Dispatchers.IO and an unlucky scheduling slot can
                    // cause AudioTrack underrun (= clicking/skipping). Set
                    // once per playerJob; reverts when the coroutine exits.
                    try {
                        android.os.Process.setThreadPriority(
                            android.os.Process.THREAD_PRIORITY_AUDIO
                        )
                    } catch (_: Throwable) {
                        // Some OEMs deny the priority change; harmless.
                    }
                    if (preRollSignal != null) {
                        preRollSignal.await()
                        if (playbackStopped() || !isActive) return@launch
                        try {
                            if (audioTrack?.state == AudioTrack.STATE_INITIALIZED &&
                                audioTrack?.playState != AudioTrack.PLAYSTATE_PLAYING) {
                                audioTrack?.play()
                            }
                        } catch (e: IllegalStateException) {
                            Log.e(TAG, "AudioTrack.play() failed (post pre-roll)", e)
                        }
                    }
                    for (data in channel) {
                        if (!isActive || playbackStopped()) break
                        if (data.isEmpty()) {
                            val sub = subMarkers.remove(data)
                            if (sub != null) { timeline.add(longArrayOf(sub[0], framesWritten, sub[1])); continue }
                            val playingIndex = sentenceMarkers.remove(data) ?: continue
                            // where this phrase starts in the written audio; spokenTicker turns it into "heard now"
                            timeline.add(longArrayOf(playingIndex.toLong(), framesWritten))
                            // the place is saved by the playback-head ticker only: this marker is written
                            // ahead of what is heard (by the whole audio buffer), and saving it here made
                            // the book resume after the place where listening actually stopped
                            continue
                        }
                        // Self-heal: we are supposed to be playing but the track was left
                        // stopped (start race, a system pause) — that left reading silent
                        // until the user pressed pause → play.
                        if (isPlaying) {
                            try {
                                if (audioTrack?.state == AudioTrack.STATE_INITIALIZED &&
                                    audioTrack?.playState != AudioTrack.PLAYSTATE_PLAYING) {
                                    audioTrack?.play()
                                }
                            } catch (e: IllegalStateException) {
                                Log.w(TAG, "AudioTrack.play() self-heal failed", e)
                            }
                        }
                        if (!firstSoundLogged) {
                            firstSoundLogged = true
                            Log.i("TeraStart", "first sound after ${android.os.SystemClock.elapsedRealtime() - tStart} ms")
                        }
                        writeToTrackBlocking(data) { !isActive || playbackStopped() }
                    }
                }

                var producedSentences = 0
                var quickStart = true      // the first phrase of this start: speak as soon as possible
                try {
                    for (index in validStartIndex until totalSentences) {
                        if (playbackStopped() || !isActive) break

                        // Honour pause without consuming CPU. Producer can pause
                        // even though consumer is still draining the buffer —
                        // the buffer fills up, sends block, all clean.
                        while (!isPlaying && isSynthesizing && isActive) {
                            delay(100)
                        }
                        if (playbackStopped() || !isActive || !isSynthesizing) break
                        // the CPU stays awake while reading — renewed every phrase (a long chapter outlasted
                        // the single 10 minutes taken at the start, and the phone could doze off mid-chapter)
                        try { wakeLock?.acquire(10 * 60 * 1000L) } catch (_: Exception) { }

                        // marker: "sentence <index> starts here" (see sentenceMarkers)
                        val marker = ByteArray(0)
                        sentenceMarkers[marker] = index
                        try { channel.send(marker) } catch (_: Exception) { break }

                        // A sentence may hold a line and the author words ("— Привет, — сказала она"):
                        // with roles on it is voiced piece by piece, each with its own voice.
                        // (the role model has read more of this chapter meanwhile: the lines not voiced yet go by its word)
                        // …from a phrase that begins a paragraph: a line is not begun in one voice and ended in another (1.56)
                        roleFresh?.let { f ->
                            val st = chunkRanges.getOrNull(index)?.first
                            val atLine = st == null || st == 0 || text.lastIndexOf('\n', st - 1).let { nl -> text.substring(nl + 1, st).isBlank() }
                            if (f.text == text && atLine) { plan = f.plan; roleFresh = null; Log.i(TAG, "roles: the role model's lines taken from phrase $index") }
                        }
                        val pieces = plan.pieces(index)
                        var result: ByteArray? = null
                        val sentenceStarted = System.nanoTime()
                        // sentences of this phrase: where each starts, counted in letters (pieces are
                        // cut from the book text, the phrase from the splitter — letters match in both)
                        val chunkText = sentences[index]
                        val stress by lazy { stressOf(text, index, chunkText, effectiveLang, isAdvancedEnabled) }
                        val sentStarts = com.brahmadeo.supertonic.tts.utils.SpokenProgress.sentenceStarts(chunkText)
                        val startLetters = sentStarts.map { p -> chunkText.substring(0, p).count { it.isLetterOrDigit() } }
                        var lettersDone = 0
                        var sentenceBytes = 0L
                        // made beforehand: the phrase's sentences from the file, at the reading's pace
                        val got = if (playingFile.get()) prepReader?.phrase(index) else null
                        // 2.09: a phrase the file gives cut short (a chapter saved broken before 2.09): read
                        // live from here, and the chapter's file let go — it is made again
                        val ready = got?.takeIf { r ->
                            val st = prepared?.starts ?: return@takeIf true
                            if (index + 1 >= st.size) return@takeIf true
                            val want = st[index + 1] - st[index]
                            r.sumOf { it.second.size.toLong() } / 2 >= want - maxOf(want / 20, 1024L)
                        }
                        if (playingFile.get() && got == null)
                            com.brahmadeo.supertonic.tts.utils.BookSession.log(this@PlaybackService, "file: phrase ${index + 1} not read (${prepReader?.lastError}): live from here")
                        if (got != null && ready == null) {
                            Log.w(TAG, "the chapter's file is cut short at phrase ${index + 1}: read live, the file let go")
                            com.brahmadeo.supertonic.tts.utils.BookSession.log(this@PlaybackService, "file: phrase ${index + 1} cut short: live from here, the file let go")
                            prepBook?.let { b -> try { com.brahmadeo.supertonic.tts.utils.BookPrep.deleteChapter(this@PlaybackService, b, text,
                                com.brahmadeo.supertonic.tts.utils.BookPrep.settings(this@PlaybackService, stylePath, sentences is NotePhrases)) } catch (_: Exception) { } }
                        }
                        if (ready == null && playingFile.get()) {
                            // A damaged file falls back to live synthesis for the rest of the chapter.
                            yieldPrep()
                            currentCoroutineContext().ensureActive()
                            if (gen != playGen.get()) break
                            fromFile = false
                            playingFile.set(false)
                            if (preparedPlayback === recording) {
                                preparedPlayback = null
                                PhraseTimes.remaining.value = null
                            }
                        }
                        if (ready != null) {
                            var skip = if (index == validStartIndex) firstOffset else 0L
                            for ((charAt, pcm0) in ready) {
                                if (playbackStopped() || !isActive) break
                                val omitted = minOf(skip, pcm0.size.toLong() / 2)
                                skip -= omitted
                                if (omitted * 2 >= pcm0.size) continue
                                // 2.36: begun inside a phrase (a skip by seconds): the sound rises over 40 ms
                                // instead of starting mid-wave (a click, a syllable cut off sharply)
                                val audible = if (omitted == 0L) pcm0 else {
                                    pcm0.copyOfRange((omitted * 2).toInt(), pcm0.size).also { a -> fadeIn(a, (prepared?.pcmRate ?: 24000) / 25) }
                                }
                                if (sentStarts.size > 1) {
                                    val m = ByteArray(0)
                                    subMarkers[m] = longArrayOf(index.toLong(), charAt.toLong())
                                    try { channel.send(m) } catch (_: Exception) { break }
                                }
                                val pcm = if (preparedSpeed != 1f) SupertonicTTS.stretch(audible, preparedSpeed) else audible
                                if (pcm.isEmpty()) continue
                                try { channel.send(pcm) } catch (_: Exception) { break }
                                result = pcm; sentenceBytes += pcm.size
                            }
                        } else for ((pcAt, pc) in pieces.withIndex()) {
                            if (playbackStopped() || !isActive) break
                            val pieceStyle = plan.style(pc)
                            val pieceSpeed = plan.speed(pc, pieceStyle, liveSpeed)
                            val pieceGain = plan.gain(pc, pieceStyle)
                            // sentence by sentence, each with its marker: the highlight follows the
                            // voice exactly, as readers do with system TTS (the engine cuts at
                            // sentence ends anyway, so this costs nothing)
                            var subs = com.brahmadeo.supertonic.tts.utils.SpokenProgress.splitSentences(pc.text)
                            if (quickStart) { subs = quickStartSplit(subs); quickStart = false }
                            for ((subAt, sub) in subs.withIndex()) {
                                if (playbackStopped() || !isActive) break
                                // the last bit of a paragraph's last phrase: the paragraph's pause after it
                                val paraEnd = paraEnds.getOrElse(index) { false } && pcAt == pieces.lastIndex && subAt == subs.lastIndex
                                if (sentStarts.size > 1) {
                                    val k = startLetters.indexOfLast { it <= lettersDone + 1 }.coerceAtLeast(0)
                                    val m = ByteArray(0)
                                    subMarkers[m] = longArrayOf(index.toLong(), sentStarts[k].toLong())
                                    try { channel.send(m) } catch (_: Exception) { break }
                                }
                                lettersDone += sub.count { it.isLetterOrDigit() }
                                val normalizedText = stress.apply(textNormalizer.normalize(sub, effectiveLang, isAdvancedEnabled))
                                // Streaming: each finished chunk inside generateAudio is
                                // pushed via streamingListener.onAudioChunk into the
                                // channel, where the consumer above picks it up.
                                // made ahead (the next chapter's first phrases): no waiting for the engine
                                val made = early?.let { e ->
                                    val d = e.pcm.remove(aheadKey(normalizedText, effectiveLang, pieceStyle, pieceSpeed, pieceGain, steps))
                                    if (d == null) { e.stop = true; null } else d.await()
                                }
                                val r = if (made != null && made.isNotEmpty()) {
                                    try { channel.send(made) } catch (_: Exception) { break }
                                    made
                                } else SupertonicTTS.generateAudio(
                                    if (paraEnd) normalizedText + "\u2029" else normalizedText, effectiveLang, pieceStyle, pieceSpeed, 0.0f, steps,
                                    pieceGain, streamingListener, chain
                                )
                                if (r != null && r.isNotEmpty()) {
                                    result = r; sentenceBytes += r.size
                                    com.brahmadeo.supertonic.tts.utils.VoiceLoudness.observe(this@PlaybackService, pieceStyle, r, pieceGain,
                                        SupertonicTTS.getAudioSampleRate())
                                    com.brahmadeo.supertonic.tts.utils.VoiceTempo.observe(this@PlaybackService, pieceStyle, normalizedText, r, pieceSpeed,
                                        SupertonicTTS.getAudioSampleRate())
                                }
                            }
                        }
                        recordReaderRtf(sentenceBytes, System.nanoTime() - sentenceStarted)

                        if (result != null && result.isNotEmpty()) {
                            sawAnyAudio = true
                            producedSentences++
                            // Pre-roll: release the consumer once enough
                            // sentences are queued. Also release if input
                            // turned out to be shorter than the target — we
                            // don't want to wait forever for a 5th sentence
                            // that doesn't exist.
                            if (preRollSignal != null &&
                                !preRollSignal.isCompleted &&
                                producedSentences >= preRollSentences
                            ) {
                                preRollSignal.complete(Unit)
                            }
                            if (!statePromotedToPlaying && isPlaying) {
                                statePromotedToPlaying = true
                                withContext(Dispatchers.Main) {
                                    updatePlaybackState(PlaybackStateCompat.STATE_PLAYING)
                                    notifyListenerState(true)
                                    // from "preparing" to the player: book, phrase, ⏮ ⏯ ⏭
                                    try { updateNotification(getString(R.string.notif_playing)) } catch (_: Exception) {}
                                }
                            }
                            // Inter-sentence breath. Suspending send — never
                            // blocks the inference thread itself, just makes
                            // the producer wait if the buffer is full.
                            if (index < totalSentences - 1) {
                                try { channel.send(silenceBytes(80)) } catch (_: Exception) { break }
                            }
                        } else if (playbackStopped()) {
                            break
                        }
                    }
                } finally {
                    // Edge cases for the pre-roll gate:
                    //   - text was shorter than preRollSentences → consumer
                    //     would await forever for chunks that never come
                    //   - cancelled mid-pre-roll → consumer should unblock
                    //     and exit cleanly via the channel.close() below
                    if (preRollSignal != null && !preRollSignal.isCompleted) {
                        preRollSignal.complete(Unit)
                    }
                    prepReader?.close()
                    channel.close()
                    currentAudioChannel = null
                }

                // the whole chapter is made and the end of it is still playing: the next chapter's
                // beginning is made now, so it follows without a pause (Pocket TTS needs a few seconds
                // for a phrase — at a chapter start nothing was made ahead, and the reading stood still)
                if (isActive && isSynthesizing && !playbackStopped() && prepReader == null) {
                    val spd = liveSpeed
                    val epoch = aheadEpoch
                    serviceScope.launch(Dispatchers.IO) {
                        try { makeNextChapterBeginning(text, lang, stylePath, steps, spd, isAdvancedEnabled, epoch) }
                        catch (e: Exception) { Log.w(TAG, "next chapter ahead: ${e.message}") }
                    }
                }
                // Consumer drains anything left in the buffer; then AudioTrack itself drains.
                playerJob.join()
                if (sawAnyAudio) drainAudioTrack(::playbackStopped)
                spokenTicker.cancel()
                fileWatch?.cancel()

                withContext(Dispatchers.Main) {
                    if (isSynthesizing && isActive) {
                        val wasCancelled = playbackStopped()
                        isSynthesizing = false
                        // not one phrase made (the engine failed to load, the voice is missing): stop here —
                        // going on would run through the whole book in seconds and lose the place in it
                        if (!wasCancelled && !sawAnyAudio && totalSentences - validStartIndex >= 3) {
                            Log.e(TAG, "no audio was made: stopping instead of going on to the next chapter")
                            notifyListenerState(false)
                            stopPlayback()
                            return@withContext
                        }
                        if (!wasCancelled) {
                            notifyListenerProgress(totalSentences, totalSentences)
                            // read to the end: next time start from the beginning (the "last place" too, or
                            // play on a finished text gave its last phrase only)
                            val pp = getSharedPreferences(POSITIONS_PREFS, MODE_PRIVATE)
                            val e = pp.edit().remove(positionKey(text)).remove(positionKey(text) + "_t")
                            if (text.trim().startsWith(pp.getString("last_pos_prefix", null) ?: "\u0000"))
                                e.remove("last_pos_prefix").remove("last_pos_index").remove("last_pos_time")
                            e.apply()
                            currentSentenceIndex = -1
                        }
                        notifyListenerState(true)
                        // the sleep timer ran out during the last phrase: no next chapter either
                        if (!wasCancelled && (com.brahmadeo.supertonic.tts.utils.SleepTimer.expired(this@PlaybackService) ||
                                    com.brahmadeo.supertonic.tts.utils.SleepTimer.atChapterEnd(this@PlaybackService))) {
                            // sleep timer ran out during the last phrase, or "to the end of the chapter": no next
                            // chapter, no queue (shaking soon after goes on with the next chapter)
                            val keep = sleepStopped(com.brahmadeo.supertonic.tts.utils.BookSession.matches(this@PlaybackService, text))
                            stopPlayback(removeNotification = !keep)
                            cardKept = keep
                            if (keep) try {
                                updatePlaybackState(PlaybackStateCompat.STATE_PAUSED)
                                updateNotification(getString(R.string.notif_paused))
                            } catch (_: Exception) { }
                        } else if (!wasCancelled) {
                            val nextItem = QueueManager.next()
                            if (nextItem != null) {
                                SupertonicTTS.reset()
                                synthesizeAndPlay(nextItem.text, nextItem.lang, nextItem.stylePath, nextItem.speed, nextItem.steps, nextItem.startIndex)
                            } else if (run {
                                    com.brahmadeo.supertonic.tts.utils.BookSession.log(this@PlaybackService, "chapter finished; queue empty")
                                    com.brahmadeo.supertonic.tts.utils.BookSession.matches(this@PlaybackService, text)
                                }) {
                                // end of a chapter of an open book: the next chapter follows
                                continueWithNextChapter(lang, stylePath, steps, completed = sawAnyAudio)
                            } else {
                                stopPlayback()
                            }
                        }
                    }
                }
            }
        }
    }


    // ---- the next chapter's beginning, made while the end of the current one plays ----
    /** For [text] in voice [style]: its plan and the first phrases (by what is said and how), as they come. */
    private class Ahead(val text: String, val style: String, val fp: String, val notes: Boolean) {
        @Volatile var plan: VoicePlan? = null
        /** The role model had this chapter worked out when [plan] was made. */
        @Volatile var modelReady = false
        /** 2.21: how many of this chapter's lines had the language model's answer when [plan] was made. */
        @Volatile var llmStamp = 0
        val pcm = java.util.concurrent.ConcurrentHashMap<String, kotlinx.coroutines.CompletableDeferred<ByteArray?>>()
        @Volatile var stop = false
    }
    @Volatile private var ahead: Ahead? = null
    /** Changes whenever a reading starts that does not use what was made ahead: that work stops. */
    @Volatile private var aheadEpoch = 0

    private fun aheadKey(t: String, lang: String, style: String, speed: Float, gain: Float, steps: Int) =
        "$t|$lang|$style|$speed|$gain|$steps"

    /**
     * The next chapter of the book being read: its text found, its voices worked out and its first
     * ~20 seconds voiced, in the order the reading will need them — the reading then picks them up
     * at once. Stops as soon as the reading goes elsewhere (or catches up with it).
     */
    private suspend fun makeNextChapterBeginning(cur: String, lang: String, stylePath: String, steps: Int,
                                                 speed: Float, isAdvancedEnabled: Boolean, epoch: Int) {
        val bs = com.brahmadeo.supertonic.tts.utils.BookSession
        val timer = com.brahmadeo.supertonic.tts.utils.SleepTimer
        if (timer.atChapterEnd(this) || timer.expired(this) || !bs.matches(this, cur)) return
        val path = bs.currentPath(this) ?: return
        val next = bs.peekNextChapter(this) ?: return
        // the same text the next chapter will be read as (continueWithNextChapter)
        val text = if (lang.lowercase().startsWith("ko") || next.endsWith(" .")) next else "$next ."
        val effLang = autoDetectRussian(text, lang)
        val sentences = BookSpeech.split(this, textNormalizer, text, effLang, File(path).name)
        if (sentences.isEmpty()) return
        // made beforehand into a file: it plays from there, nothing to make
        if (com.brahmadeo.supertonic.tts.utils.BookPrep.find(this, path, text, sentences.size, stylePath) != null) return
        if (aheadEpoch != epoch) return
        val a = Ahead(text, stylePath, com.brahmadeo.supertonic.tts.utils.BookPrep.fingerprint(this, stylePath), sentences is NotePhrases)
        // (made known as `ahead` only with its plan, below)
        // (the role model has read this chapter while the last one was read — roleModelAhead; begun here,
        // five seconds before the chapter starts, it was never in time and only held this work up, 1.50–1.53)
        a.modelReady = com.brahmadeo.supertonic.tts.utils.RoleModel.ready(this, File(path).name, text)
        a.llmStamp = com.brahmadeo.supertonic.tts.utils.RoleLlm.stamp(this, File(path).name, text)
        a.plan = voicePlan(text, sentences, stylePath, File(path).name)
        if (aheadEpoch != epoch) return
        // made known only with its plan: a chapter begun while it was being worked out found it without one,
        // waited for the role model and worked the plan out a second time (1.56)
        ahead = a
        val plan = a.plan ?: return
        val paraEnds = paragraphEnds(text, sentences)
        var seconds = 0f
        var first = true
        for (index in 0 until minOf(sentences.size, 8)) {
            val stress = stressOf(text, index, sentences[index], effLang, isAdvancedEnabled)
            val pieces = plan.pieces(index)
            for ((pcAt, pc) in pieces.withIndex()) {
                val style = plan.style(pc)
                val sp = plan.speed(pc, style, speed)
                val gain = plan.gain(pc, style)
                var subs = com.brahmadeo.supertonic.tts.utils.SpokenProgress.splitSentences(pc.text)
                if (first) { subs = quickStartSplit(subs); first = false }
                for ((subAt, sub) in subs.withIndex()) {
                    // the paragraph's pause, as when it is read live (3.24: it was missing here)
                    val paraEnd = paraEnds.getOrElse(index) { false } && pcAt == pieces.lastIndex && subAt == subs.lastIndex
                    if (a.stop || ahead !== a || aheadEpoch != epoch || SupertonicTTS.isCancelled()) return
                    val norm = stress.apply(textNormalizer.normalize(sub, effLang, isAdvancedEnabled))
                    val d = kotlinx.coroutines.CompletableDeferred<ByteArray?>()
                    a.pcm[aheadKey(norm, effLang, style, sp, gain, steps)] = d
                    var r: ByteArray? = null
                    try { r = SupertonicTTS.generateAudio(if (paraEnd) norm + "\u2029" else norm, effLang, style, sp, 0.0f, steps, gain, null, a) }
                    finally { d.complete(r) }
                    r?.let { seconds += it.size / 2f / SupertonicTTS.getAudioSampleRate().coerceAtLeast(1) }
                    if (seconds >= 20f) return
                }
            }
        }
    }

    // ---- the role model while a book is read (1.54) ----
    // It needs 6–13 seconds for a window of text (some four pages) and a minute or two for a chapter. Until
    // 1.54 it began the next chapter when this one's last phrase was voiced — five seconds before its end:
    // never in time, the next chapter always began by the rules alone, and the model went on under the reading.
    // Now: the first start of a chapter is not read until the model has read its beginning (one window, ~10 s;
    // never again for that chapter — a pause and "play", a phrase tapped, a phrase back go on at once, 1.55); the rest of it is read by the model in the background ahead of the
    // listener, who gets its lines from the next phrase on; then the next chapter, so it starts ready.

    /** The role model's work that goes with the chapter being read: another start — it stops (what it has read is kept). */
    @Volatile private var roleAheadMark: Any? = null
    /** A plan made anew after the role model read more of the chapter being read: taken at the next phrase. */
    private class RoleFresh(val text: String, val plan: VoicePlan)
    @Volatile private var roleFresh: RoleFresh? = null

    /** The role model reads [text] (a chapter) — from the same lines of the rules as voicePlan makes of it. */
    private suspend fun roleModelRead(text: String, charScope: String, threads: Int, from: Int, limit: Int, patience: Long,
                                      stop: () -> Boolean, onStart: () -> Unit = {}, onWindow: (Int, Int) -> Unit = { _, _ -> },
                                      low: Boolean = true) {
        val roster = com.brahmadeo.supertonic.tts.utils.BookRoster.await(this@PlaybackService, charScope, 30_000L)
        val prior = com.brahmadeo.supertonic.tts.utils.DialogueAnalyzer2.Prior(
            roster?.genders ?: emptyMap(),
            com.brahmadeo.supertonic.tts.utils.SpeakerOverrides.all(this@PlaybackService, charScope),
            roster?.aliases ?: emptyMap())
        val aliases = (roster?.aliases ?: emptyMap()) + com.brahmadeo.supertonic.tts.utils.CharacterVoices.aliases(this@PlaybackService, charScope)
        val (r0, probes) = com.brahmadeo.supertonic.tts.utils.DialogueAnalyzer2.analyzeLines(text, prior)
        val r1 = com.brahmadeo.supertonic.tts.utils.DialogueAnalyzer2.applyAliases(r0, aliases)
        com.brahmadeo.supertonic.tts.utils.RoleModelGlue.read(this@PlaybackService, charScope, text, r1, probes, roster, aliases,
            threads, from, limit, patience, stop, onStart, onWindow, low)
    }

    /** 2.21: chapters whose first start has asked the language model (not asked at each start again). */
    private val llmFirstTried = java.util.Collections.synchronizedSet(HashSet<String>())

    /** 2.21: the language model is asked about [text]'s lines — from the same lines of the rules as voicePlan makes of it. */
    private suspend fun roleLlmAsk(text: String, charScope: String, timeoutMs: Int) {
        try {
            val roster = com.brahmadeo.supertonic.tts.utils.BookRoster.await(this@PlaybackService, charScope, 30_000L)
            val prior = com.brahmadeo.supertonic.tts.utils.DialogueAnalyzer2.Prior(
                roster?.genders ?: emptyMap(),
                com.brahmadeo.supertonic.tts.utils.SpeakerOverrides.all(this@PlaybackService, charScope),
                roster?.aliases ?: emptyMap())
            val aliases = (roster?.aliases ?: emptyMap()) + com.brahmadeo.supertonic.tts.utils.CharacterVoices.aliases(this@PlaybackService, charScope)
            val (r0, probes) = com.brahmadeo.supertonic.tts.utils.DialogueAnalyzer2.analyzeLines(text, prior)
            val r1 = com.brahmadeo.supertonic.tts.utils.DialogueAnalyzer2.applyAliases(r0, aliases)
            com.brahmadeo.supertonic.tts.utils.RoleModelGlue.askLlm(this@PlaybackService, charScope, text, r1, probes, roster, aliases, timeoutMs)
        } catch (t: Throwable) { Log.w(TAG, "language model roles: ${t.message}") }
    }

    /** The chapters (their keys) whose first start has had its wait for the role model: no other start of them waits. */
    private val roleFirstTried = java.util.Collections.synchronizedSet(HashSet<String>())

    /**
     * The first start of a chapter: the role model reads its beginning — the window at the place the reading
     * starts at (some four pages, minutes of listening) — unless it has it. Two cores (on tolyos's phone as fast
     * as eight, and loaded in 0.7 s, not 2.7). At most 20 s.
     *
     * 1.54 waited at EVERY start: a pause and "play" that started the reading again, a phrase tapped, a phrase
     * back — for the window the model was reading in the background (it holds the model), then for a window of
     * its own on all eight cores (9–15 s, more with the voice engine beside it); a start in the middle of that
     * waited for the last one's window to end (a window cannot be stopped midway). About a minute (tolyos).
     * Now: only the first start of a chapter waits; the model busy — no wait; the wait is cut off by a new
     * start at once (the window goes on by itself and is kept).
     */
    private suspend fun roleModelFirst(text: String, scope: String, from: Int, stop: () -> Boolean) {
        val rm = com.brahmadeo.supertonic.tts.utils.RoleModel
        if (scope.isEmpty() || !rm.enabled(this) || !com.brahmadeo.supertonic.tts.utils.RolePrefs.enabled(this) ||
            rm.ready(this, scope, text)) return
        val key = com.brahmadeo.supertonic.tts.utils.BookPrep.textKey(text)
        if (!roleFirstTried.add(key)) return
        // a book just opened: its characters are being found (voicePlan waits for them) — the model does not add to that
        if (com.brahmadeo.supertonic.tts.utils.BookRoster.cached(this, scope) == null) return
        val t0 = android.os.SystemClock.elapsedRealtime()
        var began = false
        val work = serviceScope.async(Dispatchers.IO) {
            roleModelRead(text, scope, 2, from, 1, 0L, stop, low = false, onStart = {
                began = true
                val note = getString(R.string.role_model_wait)
                com.brahmadeo.supertonic.tts.utils.BookPrep.source.value = note
                try { updateNotification(note) } catch (_: Exception) { }
            })
        }
        try {
            val done = withTimeoutOrNull(20_000L) { work.await() }
            if (began) Log.i(TAG, "role model: the chapter's beginning ${if (done == null) "not read in time" else "read"} in " +
                "${android.os.SystemClock.elapsedRealtime() - t0} ms")
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "role model first: ${e.message}")
        }
    }

    /**
     * While a chapter is read (two cores; the reading keeps the rest): the role model reads the rest of
     * this chapter ([own]; from the place it is read at — the reading takes its lines after its first window,
     * then every three; [planReady]: the plan the reading has was made with the chapter worked out),
     * then the next chapter, so that it starts ready.
     */
    @Volatile private var llmAheadMark: Any? = null

    /**
     * 2.21: the language model (the owner's option) is asked about this chapter, if its first start could not
     * wait for the answer (the plan is then made anew with it), and about the next chapter — while this one is read.
     */
    private fun roleLlmAhead(cur: String, sentences: List<String>, lang: String, stylePath: String, planStamp: Int) {
        if (!com.brahmadeo.supertonic.tts.utils.RoleLlm.enabled(this)) return
        val mark = Any()
        llmAheadMark = mark
        serviceScope.launch(Dispatchers.IO) {
            try {
                val llm = com.brahmadeo.supertonic.tts.utils.RoleLlm
                val bs = com.brahmadeo.supertonic.tts.utils.BookSession
                val gone = { llmAheadMark !== mark || !isActive }
                delay(5_000)
                if (gone() || !bs.isCurrent(this@PlaybackService, cur)) return@launch
                val path = bs.currentPath(this@PlaybackService) ?: return@launch
                val scope = File(path).name
                // the first start's question still on its way: waited for (three minutes at most)
                var w = 0
                while (llm.busy(scope, cur) && w++ < 60 && !gone()) delay(3_000)
                if (!llm.ready(this@PlaybackService, scope, cur) && !gone()) roleLlmAsk(cur, scope, 180_000)
                if (gone()) return@launch
                // answers came since the plan was made: it is made anew, taken at the next phrase
                if (llm.stamp(this@PlaybackService, scope, cur) != planStamp)
                    if (bs.isCurrent(this@PlaybackService, cur)) roleFresh = RoleFresh(cur, voicePlan(cur, sentences, stylePath, scope))
                val next = bs.peekNextChapter(this@PlaybackService) ?: return@launch
                val text = if (lang.lowercase().startsWith("ko") || next.endsWith(" .")) next else "$next ."
                if (gone() || llm.ready(this@PlaybackService, scope, text)) return@launch
                roleLlmAsk(text, scope, 180_000)
            } catch (e: Exception) {
                Log.w(TAG, "language model roles ahead: ${e.message}")
            }
        }
    }

    private fun roleModelAhead(cur: String, sentences: List<String>, lang: String, stylePath: String, from: Int, own: Boolean,
                               planReady: Boolean = false) {
        val rm = com.brahmadeo.supertonic.tts.utils.RoleModel
        if (!rm.enabled(this) || !com.brahmadeo.supertonic.tts.utils.RolePrefs.enabled(this)) return
        val mark = Any()
        roleAheadMark = mark
        serviceScope.launch(Dispatchers.IO) {
            try {
                val bs = com.brahmadeo.supertonic.tts.utils.BookSession
                val pm = getSystemService(POWER_SERVICE) as android.os.PowerManager
                val gone = { roleAheadMark !== mark || !isActive }
                // 1.98: with the screen off the phone leaves the app a few slow cores, and the model beside
                // the voice took them: the reading fell to a third of real time, with pauses (tolyos, evening:
                // both slowdowns were the model's minutes to the second). Now it gives way: the window it is
                // in stops (what it read is kept), and it goes on once the screen is on or the reading paused.
                val yieldNow = { !pm.isInteractive && isPlaying }
                val stop = { gone() || yieldNow() }
                suspend fun work() {
                    if (stop() || !bs.isCurrent(this@PlaybackService, cur)) return
                    val path = bs.currentPath(this@PlaybackService) ?: return
                    val scope = File(path).name
                    suspend fun renew() {
                        val p = voicePlan(cur, sentences, stylePath, scope)
                        if (!stop()) roleFresh = RoleFresh(cur, p)
                    }
                    // worked out since the plan was made (the first start's window finished after its wait, a short
                    // chapter; a chapter made ahead): the plan was the rules' — made again once (1.56)
                    if (own && !planReady && rm.ready(this@PlaybackService, scope, cur)) renew()
                    if (own && !rm.ready(this@PlaybackService, scope, cur)) {
                        // the reading gets the model's lines after its first window, then every three (a pass of the
                        // rules over a long chapter costs a second or more on a phone — not after every window)
                        var first = true
                        roleModelRead(cur, scope, 2, from, Int.MAX_VALUE, Long.MAX_VALUE, stop,
                            onWindow = { done, total ->
                                if (done < total && !stop() && (first || done % 3 == 0)) runBlocking { renew() }
                                first = false
                            })
                        if (stop()) return
                        if (rm.ready(this@PlaybackService, scope, cur)) renew()
                    }
                    val next = bs.peekNextChapter(this@PlaybackService) ?: return
                    // the same text the next chapter will be read as (continueWithNextChapter)
                    val text = if (lang.lowercase().startsWith("ko") || next.endsWith(" .")) next else "$next ."
                    if (stop() || rm.ready(this@PlaybackService, scope, text)) return
                    val nextSentences = BookSpeech.split(this@PlaybackService, textNormalizer, text, autoDetectRussian(text, lang), scope)
                    // made beforehand into a file: its roles were worked out then
                    if (nextSentences.isEmpty() ||
                        com.brahmadeo.supertonic.tts.utils.BookPrep.find(this@PlaybackService, path, text, nextSentences.size, stylePath) != null) return
                    roleModelRead(text, scope, 2, 0, Int.MAX_VALUE, Long.MAX_VALUE, stop)
                }
                delay(15_000)                              // this chapter's own beginning is voiced first
                var told = false
                while (!gone()) {
                    while (yieldNow() && !gone()) delay(3_000)
                    if (gone()) return@launch
                    work()
                    if (!yieldNow()) break
                    if (!told) { told = true; bs.log(this@PlaybackService, "модель ролей: экран погашен — уступает ядра озвучке, продолжит позже") }
                }
            } catch (e: Exception) {
                Log.w(TAG, "role model ahead: ${e.message}")
            }
        }
    }

    /** Who says each phrase and in which voice, at which pace and loudness: for reading and for BookPrep. */
    private class VoicePlan(
        val pieces: (Int) -> List<com.brahmadeo.supertonic.tts.utils.DialogueAnalyzer2.Piece>,
        val style: (com.brahmadeo.supertonic.tts.utils.DialogueAnalyzer2.Piece) -> String,
        val speed: (com.brahmadeo.supertonic.tts.utils.DialogueAnalyzer2.Piece, String, Float) -> Float,
        val gain: (com.brahmadeo.supertonic.tts.utils.DialogueAnalyzer2.Piece, String) -> Float
    )

    /** [charScope]: the book whose character settings apply ("" — none). */
    /** [modelThreads] > 0: the role model works the chapter out now if it has not (see RoleModel); [modelStop] stops it. */
    private suspend fun voicePlan(text: String, sentences: List<String>, stylePath: String, charScope: String,
                                  modelThreads: Int = 0, modelStop: () -> Boolean = { false }): VoicePlan {
        // Reading by roles: who says what, worked out once for the whole text
        val rolesOn = com.brahmadeo.supertonic.tts.utils.RolePrefs.enabled(this@PlaybackService)
        // the whole book's characters (built once in the background) and the user's corrections
        // The first chapter used to be read before the book's roster was ready: its characters,
        // genders and voices came from that chapter alone, and changed from the next one on.
        // Now the roster is waited for (once per book, a few seconds; at most half a minute).
        val roster = if (rolesOn && charScope.isNotEmpty())
            com.brahmadeo.supertonic.tts.utils.BookRoster.await(this@PlaybackService, charScope, 30_000L) else null
        val rolePrior = com.brahmadeo.supertonic.tts.utils.DialogueAnalyzer2.Prior(
            roster?.genders ?: emptyMap(),
            if (rolesOn) com.brahmadeo.supertonic.tts.utils.SpeakerOverrides.all(this@PlaybackService, charScope) else emptyMap(),
            roster?.aliases ?: emptyMap())
        val roleResult = if (rolesOn) {
            try {
                val roleAliases = (roster?.aliases ?: emptyMap()) + com.brahmadeo.supertonic.tts.utils.CharacterVoices.aliases(this@PlaybackService, charScope)
                val (r0, probes) = com.brahmadeo.supertonic.tts.utils.DialogueAnalyzer2.analyzeLines(text, rolePrior)
                val r1 = com.brahmadeo.supertonic.tts.utils.DialogueAnalyzer2.applyAliases(r0, roleAliases)
                // the role model's sure guesses (if it is on and has this chapter worked out)
                com.brahmadeo.supertonic.tts.utils.RoleModelGlue.improve(this@PlaybackService, charScope, text, r1, probes, roster,
                    roleAliases, modelThreads, modelStop)
            } catch (e: Throwable) {
                Log.e(TAG, "Role analysis failed, reading without roles", e); null
            }
        } else null
        val roleSpans = roleResult?.spans ?: emptyList()
        // where each spoken chunk lies in the text (robust to the splitter's spacing and gluing)
        val roleRanges = if (roleResult != null) com.brahmadeo.supertonic.tts.utils.DialogueAnalyzer2.locateRanges(text, sentences) else emptyList()
        // a common voice set for the other model (or the default) that is not for characters here
        // (Shtorm's ru_m5.wav, made by TeraTTS) gives way to another of its sex
        val maleStyle0 = com.brahmadeo.supertonic.tts.utils.RolePrefs.pathOf(this@PlaybackService,
            com.brahmadeo.supertonic.tts.utils.RolePrefs.forRole(this@PlaybackService, com.brahmadeo.supertonic.tts.utils.RolePrefs.maleVoice(this@PlaybackService))) ?: stylePath
        val femaleStyle0 = com.brahmadeo.supertonic.tts.utils.RolePrefs.pathOf(this@PlaybackService,
            com.brahmadeo.supertonic.tts.utils.RolePrefs.forRole(this@PlaybackService, com.brahmadeo.supertonic.tts.utils.RolePrefs.femaleVoice(this@PlaybackService))) ?: stylePath
        // narrator: its own voice if chosen, otherwise the main voice
        val narratorStyle0 = if (rolesOn) {
            com.brahmadeo.supertonic.tts.utils.RolePrefs.narratorVoice(this@PlaybackService)
                .takeIf { it.isNotEmpty() }
                ?.let { com.brahmadeo.supertonic.tts.utils.RolePrefs.pathOf(this@PlaybackService, it) } ?: stylePath
        } else stylePath
        // a book told in the first person: the narration is the teller's own — in his or her voice and sex
        // («я умудрилась» was said in the man's narrator voice), see RoleCast.teller
        val narratorStyle = (if (rolesOn) com.brahmadeo.supertonic.tts.utils.RoleCast.teller(this@PlaybackService, charScope, roster,
            java.io.File(narratorStyle0).name) else null)
            ?.let { com.brahmadeo.supertonic.tts.utils.RolePrefs.pathOf(this@PlaybackService, it) } ?: narratorStyle0
        // a line whose speaker is unknown is still a line: never the narrator's voice
        // The narrator's voice (by default the main voice — often the same as the male
        // lines' one, ru_m5) belongs to the narrator and the hero. Other characters
        // used to get it too: a man without his own voice ("Нестор", the 7th by lines in
        // одной из книг) spoke exactly like the hero. Now they get another voice of their gender.
        val narratorFile = java.io.File(narratorStyle).name
        fun notNarrator(style: String, female: Boolean): String =
            if (!rolesOn || java.io.File(style).name != narratorFile) style
            else com.brahmadeo.supertonic.tts.utils.CharacterVoices.alternative(this@PlaybackService, narratorFile, female)
                ?.let { com.brahmadeo.supertonic.tts.utils.RolePrefs.pathOf(this@PlaybackService, it) } ?: style
        val maleStyle = notNarrator(maleStyle0, false)
        val femaleStyle = notNarrator(femaleStyle0, true)
        val unknownStyle = com.brahmadeo.supertonic.tts.utils.RolePrefs.unknownVoice(this@PlaybackService)
            .takeIf { it.isNotEmpty() }
            ?.let { com.brahmadeo.supertonic.tts.utils.RolePrefs.pathOf(this@PlaybackService, com.brahmadeo.supertonic.tts.utils.RolePrefs.forRole(this@PlaybackService, it)) }
            ?.let { notNarrator(it, com.brahmadeo.supertonic.tts.utils.CharacterVoices.isFemaleVoice(java.io.File(it).name)) } ?: maleStyle

        // Every character: their own voice (remembered for the whole book, see RoleCast) and speed
        val charVoice = HashMap<String, String>()
        val charManual = HashSet<String>()     // voices the user chose by hand: never overruled
        val charSpeed = HashMap<String, Float>()
        var heroManual = false
        if (roleResult != null) {
            for (c in roleResult.characters)
                charSpeed[c.name] = com.brahmadeo.supertonic.tts.utils.CharacterVoices.speedOverride(this@PlaybackService, c.name, charScope) ?: c.speed
            val (order, genders) = com.brahmadeo.supertonic.tts.utils.RoleCast.book(roster, roleResult,
                com.brahmadeo.supertonic.tts.utils.CharacterVoices.aliases(this@PlaybackService, charScope))
            val common = com.brahmadeo.supertonic.tts.utils.RoleCast.Common(narratorFile, java.io.File(maleStyle).name,
                java.io.File(femaleStyle).name, java.io.File(unknownStyle).name)
            val cast = com.brahmadeo.supertonic.tts.utils.RoleCast.cast(this@PlaybackService, charScope, order, genders, common)
            for ((name, e) in cast.entries) e.voice?.let { com.brahmadeo.supertonic.tts.utils.RolePrefs.pathOf(this@PlaybackService, it) }?.let { charVoice[name] = it }
            for ((name, e) in cast.entries) if (e.kind == com.brahmadeo.supertonic.tts.utils.RoleCast.Kind.MANUAL) charManual.add(name)
            heroManual = cast.kind(com.brahmadeo.supertonic.tts.utils.DialogueAnalyzer2.HERO) == com.brahmadeo.supertonic.tts.utils.RoleCast.Kind.MANUAL
            Log.i(TAG, "roles: main hero ${cast.mainHero}, heroine ${cast.mainHeroine}; own voices ${cast.entries.count { it.value.voice != null }}, " +
                "common ${cast.entries.count { it.value.kind == com.brahmadeo.supertonic.tts.utils.RoleCast.Kind.COMMON }}")
        }

        // a line nobody could be matched to: the voice chosen for unknown lines, or else the common
        // voice of the main character's sex (most lines) — in "Alice" a woman's, not a man's
        val speechStyle = if (com.brahmadeo.supertonic.tts.utils.RolePrefs.unknownVoice(this@PlaybackService).isNotEmpty()) unknownStyle else {
            val main = roleResult?.let { r ->
                (com.brahmadeo.supertonic.tts.utils.BookRoster.cached(this@PlaybackService, charScope)?.ranking ?: r.characters.map { it.name })
                    .firstOrNull { it != com.brahmadeo.supertonic.tts.utils.DialogueAnalyzer2.HERO && it != com.brahmadeo.supertonic.tts.utils.DialogueAnalyzer2.SYSTEM }
            }
            // the common voice of that character's sex — not the character's own voice: the
            // main character must not seem to say every line nobody was found for
            val mainRole = main?.let { m -> roster?.genders?.get(m) ?: roleResult?.characters?.firstOrNull { it.name == m }?.role }
            if (mainRole == com.brahmadeo.supertonic.tts.utils.DialogueAnalyzer2.Role.FEMALE) femaleStyle else unknownStyle
        }
        // a book told by several people (letters, chapters by different tellers): a chapter plainly told
        // by a woman (a man) is narrated in a voice of her (his) sex, if the narrator's is the other one
        val chapterStyle = if (rolesOn && roster?.teller == com.brahmadeo.supertonic.tts.utils.DialogueAnalyzer2.Teller.MIXED &&
            com.brahmadeo.supertonic.tts.utils.RolePrefs.tellerVoice(this@PlaybackService)) {
            when (com.brahmadeo.supertonic.tts.utils.DialogueAnalyzer2.teller(text)) {
                com.brahmadeo.supertonic.tts.utils.DialogueAnalyzer2.Teller.FEMALE ->
                    femaleStyle.takeIf { com.brahmadeo.supertonic.tts.utils.CharacterVoices.isMaleVoice(narratorFile) }
                com.brahmadeo.supertonic.tts.utils.DialogueAnalyzer2.Teller.MALE ->
                    maleStyle.takeIf { com.brahmadeo.supertonic.tts.utils.CharacterVoices.isFemaleVoice(narratorFile) }
                else -> null
            } ?: narratorStyle
        } else narratorStyle
        // 1.86: «Только два голоса» — рассказчик и мужчины первым, женщины вторым; всё остальное выше
        // (свои голоса персонажей, рассказчик по полу, «не голос рассказчика») тогда не действует
        val two = if (rolesOn && com.brahmadeo.supertonic.tts.utils.RolePrefs.twoVoices(this@PlaybackService)) {
            val a = com.brahmadeo.supertonic.tts.utils.RolePrefs.twoVoice(this@PlaybackService, false).takeIf { it.isNotEmpty() }
                ?.let { com.brahmadeo.supertonic.tts.utils.RolePrefs.pathOf(this@PlaybackService, it) } ?: stylePath
            val b = com.brahmadeo.supertonic.tts.utils.RolePrefs.pathOf(this@PlaybackService, com.brahmadeo.supertonic.tts.utils.RolePrefs.twoVoice(this@PlaybackService, true)) ?: a
            Log.i(TAG, "roles: two voices — ${java.io.File(a).name} / ${java.io.File(b).name}")
            a to b
        } else null
        fun twoStyle(pc: com.brahmadeo.supertonic.tts.utils.DialogueAnalyzer2.Piece, voices: Pair<String, String>): String {
            val female = when (pc.role) {
                com.brahmadeo.supertonic.tts.utils.DialogueAnalyzer2.Role.FEMALE -> true
                com.brahmadeo.supertonic.tts.utils.DialogueAnalyzer2.Role.MALE, com.brahmadeo.supertonic.tts.utils.DialogueAnalyzer2.Role.NARRATOR -> false
                // a line whose sex the text does not tell: the speaker's, as the book has it
                else -> pc.speaker?.let { sp ->
                    (roster?.genders?.get(sp) ?: roleResult?.characters?.firstOrNull { it.name == sp }?.role) ==
                        com.brahmadeo.supertonic.tts.utils.DialogueAnalyzer2.Role.FEMALE
                } ?: false
            }
            return if (female) voices.second else voices.first
        }
        // the voice the others are matched to in pace and loudness
        val refStyle = two?.first ?: narratorStyle
        if (narratorStyle != narratorStyle0 || chapterStyle != narratorStyle)
            Log.i(TAG, "roles: told in the first person — narration in ${java.io.File(chapterStyle).name} (narrator ${java.io.File(narratorStyle0).name})")
        // The hero speaks in the narrator's voice — unless the line is plainly the other sex's: a
        // book told by several people ("одной из книг": a chapter told by a grandmother) read
        // her lines in the man's narrator voice
        val chapterFile = java.io.File(chapterStyle).name
        val narratorMale = com.brahmadeo.supertonic.tts.utils.CharacterVoices.isMaleVoice(chapterFile)
        val narratorFemale = com.brahmadeo.supertonic.tts.utils.CharacterVoices.isFemaleVoice(chapterFile)
        fun heroStyle(role: com.brahmadeo.supertonic.tts.utils.DialogueAnalyzer2.Role): String = when {
            role == com.brahmadeo.supertonic.tts.utils.DialogueAnalyzer2.Role.FEMALE && narratorMale -> femaleStyle
            role == com.brahmadeo.supertonic.tts.utils.DialogueAnalyzer2.Role.MALE && narratorFemale -> maleStyle
            else -> chapterStyle
        }
        return VoicePlan(
            pieces = { index ->
                if (roleResult != null && sentences.mainPhrase(index) == index) {
                    com.brahmadeo.supertonic.tts.utils.DialogueAnalyzer2.piecesIn(text, roleRanges.getOrNull(index), roleSpans, sentences[index])
                } else {
                    listOf(com.brahmadeo.supertonic.tts.utils.DialogueAnalyzer2.Piece(sentences[index], com.brahmadeo.supertonic.tts.utils.DialogueAnalyzer2.Role.NARRATOR, null, com.brahmadeo.supertonic.tts.utils.DialogueAnalyzer2.Manner.NORMAL))
                }
            },
            style = { pc -> two?.let { twoStyle(pc, it) } ?: run {
                // first-person books: the hero ("уточнил я") speaks in the narrator's voice
                // (the main hero's voice from the settings, but not for a line plainly of the other sex)
                if (pc.speaker == com.brahmadeo.supertonic.tts.utils.DialogueAnalyzer2.HERO) {
                    val own = charVoice[pc.speaker]
                    val otherSex = own != null && !heroManual && java.io.File(own).name.let { f ->
                        (pc.role == com.brahmadeo.supertonic.tts.utils.DialogueAnalyzer2.Role.FEMALE && com.brahmadeo.supertonic.tts.utils.CharacterVoices.isMaleVoice(f)) ||
                            (pc.role == com.brahmadeo.supertonic.tts.utils.DialogueAnalyzer2.Role.MALE && com.brahmadeo.supertonic.tts.utils.CharacterVoices.isFemaleVoice(f))
                    }
                    if (own != null && !otherSex) own else heroStyle(pc.role)
                }
                // a character's own voice — unless it was given by the app and is of the other sex than
                // this line plainly is (as for the hero above): the voice given once by a guess outvoted
                // a woman's line found right (тест, 11.2026); one chosen by hand always stays
                else pc.speaker?.let { sp ->
                    charVoice[sp]?.takeIf { v ->
                        sp in charManual || java.io.File(v).name.let { f ->
                            !((pc.role == com.brahmadeo.supertonic.tts.utils.DialogueAnalyzer2.Role.FEMALE && com.brahmadeo.supertonic.tts.utils.CharacterVoices.isMaleVoice(f)) ||
                              (pc.role == com.brahmadeo.supertonic.tts.utils.DialogueAnalyzer2.Role.MALE && com.brahmadeo.supertonic.tts.utils.CharacterVoices.isFemaleVoice(f)))
                        }
                    }
                } ?: when (pc.role) {
                    com.brahmadeo.supertonic.tts.utils.DialogueAnalyzer2.Role.MALE -> maleStyle
                    com.brahmadeo.supertonic.tts.utils.DialogueAnalyzer2.Role.FEMALE -> femaleStyle
                    com.brahmadeo.supertonic.tts.utils.DialogueAnalyzer2.Role.SPEECH -> speechStyle
                    else -> chapterStyle
                }
            } },
            // character's own pace × how this line is said (выпалил / протянул)
            // × the voice's own tempo: a slow voice (made from a recording) is sped up to the others
            speed = { pc, pieceStyle, live ->
                (live * (pc.speaker?.let { charSpeed[it] } ?: 1f) *
                    com.brahmadeo.supertonic.tts.utils.DialogueAnalyzer2.mannerSpeed(pc.manner) *
                    com.brahmadeo.supertonic.tts.utils.VoiceTempo.factor(this@PlaybackService, pieceStyle, refStyle)).coerceIn(0.5f, 2.5f)
            },
            // every voice as loud as the main one (voices differ by a lot), then how the line is said
            gain = { pc, pieceStyle ->
                VOLUME_BOOST_FACTOR * com.brahmadeo.supertonic.tts.utils.DialogueAnalyzer2.mannerGain(pc.manner) *
                    com.brahmadeo.supertonic.tts.utils.VoiceLoudness.factor(this@PlaybackService, pieceStyle, refStyle)
            }
        )
    }

    // ---- audio of the open book made beforehand (BookPrep) ----
    @Volatile private var preparing = false
    /** The job preparing the book (apart from the reading's: it may go on while a chapter plays from its file). */
    @Volatile private var prepJob: Job? = null
    /**
     * The chapter being read plays from its file (BookPrep): the reading does not use the engine, so the
     * book may be prepared further meanwhile — on the charger, or on enough battery if so chosen (tolyos).
     */
    @Volatile private var fromFile = false

    /** A chapter plays from its file: preparing goes on alongside it, if it may (the same rules as ever). */
    private fun prepAlongside() {
        val prep = com.brahmadeo.supertonic.tts.utils.BookPrep
        if (preparing || !fromFile || starting || com.brahmadeo.supertonic.tts.utils.ExportJob.runningHere) return
        if (!prep.active(this) || prep.held(this) || !prep.conditionsOk(this)) return
        Log.i(TAG, "Prepare: the chapter plays from its file — preparing goes on alongside")
        startPrepare(false)
    }

    /** The reading needs the engine (a chapter not made beforehand): preparing alongside it stops. */
    private suspend fun yieldPrep() {
        if (!preparing) return
        Log.i(TAG, "Prepare: the reading needs the engine — preparing stops")
        prepByHandStop = false
        SupertonicTTS.setCancelled(true)
        prepJob?.cancelAndJoin()
        SupertonicTTS.setCancelled(false)
    }

    private var prepWaiter: Job? = null

    /**
     * Started by BookPrep (the system's job, or [byHand] from the settings): voices the open book's
     * next chapters. The engine is one: asked by hand while the book is being read, preparing waits
     * and starts as soon as the reading is paused or stopped; a paused reading lets the engine go at
     * once ("play" goes on from the phrase being heard). The system's job just tries again later.
     * Every step is shown in the settings (BookPrep.now) and in the notification.
     */
    private fun startPrepare(byHand: Boolean) {
        val prep = com.brahmadeo.supertonic.tts.utils.BookPrep
        // (nothing alongside a saving: both would make the same chapter's file)
        if (preparing || exporting) return
        val busy = isPlaying || isSynthesizing || starting
        // a chapter playing from its file leaves the engine free: preparing goes on alongside it
        val alongside = busy && fromFile && !starting
        if (busy && !byHand && !alongside) { Log.i(TAG, "Prepare: the book is being read — later"); return }
        // started with startForegroundService: in the foreground within 5 seconds, whatever follows
        // (a reading service is in the foreground already: its card stays as it is)
        if (!busy) {
            try { ServiceCompat.startForeground(this, NOTIFICATION_ID,
                    if (cardKept) buildNotification(getString(R.string.notif_paused), true) else prepNotification(getString(R.string.prep_starting), -1),
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK else 0)
            } catch (e: Exception) {
                Log.w(TAG, "prepare fg: ${e.message}"); prep.now.value = null; return
            }
        }
        if (!prep.conditionsOk(this)) {
            prep.wanted = false; prep.now.value = null
            if (!busy && !cardKept) stopForeground(STOP_FOREGROUND_REMOVE)
            return
        }
        if ((isPlaying || starting) && !alongside) { prepareAfterReading(); return }
        if (isSynthesizing && !alongside) {
            // paused, the engine held by the phrase it was making: let it go, then prepare
            Log.i(TAG, "Prepare: the paused reading lets the engine go")
            prep.wanted = false
            serviceScope.launch {
                stopServicePlayback(keepCard = true).join()
                if (!isServiceActive()) startPrepare(true) else prep.now.value = null
            }
            return
        }
        prep.wanted = false
        prepWaiter?.cancel()
        prep.now.value = getString(R.string.prep_starting)
        preparing = true
        watchCalls()
        prep.making = true
        SupertonicTTS.setCancelled(false)
        prepByHandStop = false
        // a reader app wants the engine (system TTS): preparing stops its phrase and waits until the
        // engine has been free for a while, then goes on (it used to end there for good)
        SupertonicTTS.onEngineWanted = {
            if (preparing && !prepParked && android.os.Looper.myLooper() != android.os.Looper.getMainLooper()) {
                SupertonicTTS.setCancelled(true)
                val t0 = android.os.SystemClock.elapsedRealtime()
                while (preparing && !prepParked && android.os.SystemClock.elapsedRealtime() - t0 < 5_000L) {
                    try { Thread.sleep(20) } catch (_: InterruptedException) { break }
                }
                SupertonicTTS.setCancelled(false)
            }
        }
        prepJob = serviceScope.launch(Dispatchers.IO) {
            var toSave: Pair<String, String>? = null      // 3.18: the whole book is ready, to be saved into files
            try {
                // (this pool thread may have been given the audio priority by an earlier reading)
                try { android.os.Process.setThreadPriority(if (com.brahmadeo.supertonic.tts.utils.BookPrep.fastNow(this@PlaybackService)) 0 else 5) } catch (_: Throwable) { }
                // the engine sees the charger itself (started by the system's job, no screen was opened)
                SupertonicTTS.appContext = applicationContext
                engineReady?.join()
                // 3.27: the books asked for in the library first, then the open one (if the switch is on)
                while (true) {
                    val asked = prep.asked(this@PlaybackService).firstOrNull()
                    if (asked == null && !prep.enabled(this@PlaybackService)) break
                    prepareBook(byHand, asked)?.let { toSave = it }
                    if (!prepWhole) break
                    if (asked != null) {
                        // 3.30: «Озвучить и сохранить»: the whole book is there — into one file, here
                        val job = currentCoroutineContext()
                        val again = com.brahmadeo.supertonic.tts.utils.BookFile.saveVoiced(this@PlaybackService, asked, { job.isActive }) { line, pc -> showPrepProgress(line, pc) }
                        job.ensureActive()
                        if (!again) prep.ask(this@PlaybackService, asked, false)
                    }
                    else if (prep.asked(this@PlaybackService).isEmpty()) break
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                Log.i(TAG, "Prepare: stopped (by hand, or the reading started)")
                prep.setNote(this@PlaybackService, getString(if (prepByHandStop) R.string.prep_note_hand else R.string.prep_note_reading))
            } catch (e: Throwable) {
                Log.e(TAG, "Prepare failed", e)
                prep.setNote(this@PlaybackService, getString(R.string.prep_note_failed, e.message ?: e.javaClass.simpleName))
            } finally {
                prepParked = false
                preparing = false
                com.brahmadeo.supertonic.tts.utils.BookPrep.making = false
                com.brahmadeo.supertonic.tts.utils.BookPrep.now.value = null
                prep.nowBook.value = null
                SupertonicTTS.onEngineWanted = null
                com.brahmadeo.supertonic.tts.utils.EngineIdle.schedule(this@PlaybackService)
                try { if (wakeLock?.isHeld == true && !isServiceActive()) wakeLock?.release() } catch (_: Exception) { }
                withContext(Dispatchers.Main + kotlinx.coroutines.NonCancellable) {
                    // (still in the foreground: from the background Android would not let it back in; a chapter
                    // playing from its file is not cut short — the saving waits for the next look, 15 minutes)
                    // (another book opened, or the switch turned off meanwhile: not saved)
                    val save = toSave
                    if (save != null && !isServiceActive() && !starting && prep.saveWhenReady(this@PlaybackService) &&
                        com.brahmadeo.supertonic.tts.utils.BookSession.currentPath(this@PlaybackService) == save.first) saveBook(save.second)
                    else if (!isServiceActive() && !cardKept) stopForeground(STOP_FOREGROUND_REMOVE)
                }
            }
        }
    }

    /** 3.18: the book is being saved because it is ready (not asked for by hand). */
    @Volatile private var autoSaving = false

    /** The open book into files, in the voice and at the pace it is read. [mark]: by itself, being ready (BookPrep.saveMark); null — by hand. */
    private fun saveBook(mark: String?) {
        val prep = com.brahmadeo.supertonic.tts.utils.BookPrep
        if (exporting) return
        try { startForegroundService(getString(R.string.notif_exporting), false) } catch (e: Exception) { Log.w(TAG, "save fg: ${e.message}") }
        val book = com.brahmadeo.supertonic.tts.utils.BookSession.currentPath(this)
        val name = com.brahmadeo.supertonic.tts.utils.BookSession.folderName(this)
        if (book == null || name == null) { prep.setNote(this, getString(R.string.prep_no_book)); stopForeground(STOP_FOREGROUND_REMOVE); return }
        val prefs = getSharedPreferences("SupertonicPrefs", MODE_PRIVATE)
        prep.now.value = getString(R.string.notif_exporting)
        val dir = File(File(android.os.Environment.getExternalStoragePublicDirectory(android.os.Environment.DIRECTORY_MUSIC), "Supertonic Audio"), name)
        exportBook(prefs.getString("last_lang", "ru") ?: "ru", prep.voicePathFor(this, book), prefs.getFloat("last_speed", 1f),
            prefs.getInt("last_steps", 5), dir, -1, mark = mark)
    }

    /** Asked for while the book is being read: waits until it is paused or stopped, then prepares. */
    private fun prepareAfterReading() {
        val prep = com.brahmadeo.supertonic.tts.utils.BookPrep
        prep.wanted = true
        prep.now.value = getString(R.string.prep_after_reading)
        Log.i(TAG, "Prepare: waits for the reading to stop")
        if (prepWaiter?.isActive == true) return
        prepWaiter = serviceScope.launch {
            var quiet = 0
            while (prep.wanted) {
                delay(2000)
                // two looks in a row: not the moment a phrase or a chapter is being started
                if (((isPlaying || starting) && !fromFile) || preparing) { quiet = 0; continue }
                if (++quiet < 2) continue
                startPrepare(true)
                if (!prep.wanted || preparing) break
            }
        }
    }

    /** 3.27: the last [prepareBook] came to the book's end (not stopped on the way). */
    @Volatile private var prepWhole = false
    /** A stop by hand (not the reading): told as such in the settings. */
    @Volatile private var prepByHandStop = false
    /** Preparing has stopped its phrase for another user of the engine and waits for it to finish. */
    @Volatile private var prepParked = false

    /**
     * The reading has ended: in a while (if nothing else starts) the book is prepared further — if
     * preparing is on and the phone may now (on the charger, or half the battery if so chosen).
     */
    private fun prepareLater() {
        val prep = com.brahmadeo.supertonic.tts.utils.BookPrep
        if (!prep.active(this)) return
        serviceScope.launch {
            delay(15_000L)
            if (!isServiceActive() && !preparing && !starting && !prep.held(this@PlaybackService) && !com.brahmadeo.supertonic.tts.utils.ExportJob.runningHere &&
                prep.conditionsOk(this@PlaybackService)) {
                Log.i(TAG, "Prepare: the reading is over — preparing goes on")
                startPrepare(false)
            }
        }
    }

    private fun stopPrepare(next: Boolean = false) {
        val prep = com.brahmadeo.supertonic.tts.utils.BookPrep
        prep.wanted = false
        prepWaiter?.cancel()
        if (!preparing) { prep.now.value = null; return }
        prepByHandStop = true
        val job = prepJob
        Log.i(TAG, "Prepare: stopped by hand")
        serviceScope.launch {
            SupertonicTTS.setCancelled(true)
            job?.cancelAndJoin()
            // (a chapter playing from its file goes on: the stop must not stay on for it)
            if ((!isServiceActive() || fromFile) && !preparing) SupertonicTTS.setCancelled(false)
            if (next && prep.asked(this@PlaybackService).isNotEmpty()) prep.kick(this@PlaybackService)
        }
    }

    /** The notification while the book is being prepared: what is done, with a "stop" button. */
    private fun prepNotification(text: String, percent: Int): android.app.Notification {
        val open = PendingIntent.getActivity(this, 3,
            Intent(this, com.brahmadeo.supertonic.tts.PlaybackActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP).putExtra("is_resume", true),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val stop = PendingIntent.getService(this, 16,
            Intent(this, PlaybackService::class.java).setAction(com.brahmadeo.supertonic.tts.utils.BookPrep.ACTION_STOP).putExtra("hold", true),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle(getString(R.string.notif_preparing))
            .setContentText(text)
            .setSmallIcon(R.drawable.ic_stat_tera)
            .setContentIntent(open)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setOngoing(true)
            .setProgress(100, percent.coerceIn(0, 100), percent < 0)
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, getString(R.string.cancel), stop)
            .build()
    }

    /** What is being prepared: in the settings and in the notification. */
    private fun showPrepProgress(text: String, percent: Int) {
        com.brahmadeo.supertonic.tts.utils.BookPrep.now.value = text
        // alongside a reading: its card (book, phrase, ⏮ ⏯ ⏭) stays; the progress is in the settings
        if (isServiceActive() || cardKept) return
        try {
            (attributionContext.getSystemService(NOTIFICATION_SERVICE) as NotificationManager)
                .notify(NOTIFICATION_ID, prepNotification(text, percent))
        } catch (_: Exception) { }
    }

    /** Returns the book and the mark to save it with, if it is whole and is to be saved by itself (3.18). */
    private suspend fun prepareBook(byHand: Boolean, asked: String? = null): Pair<String, String>? {
        val prep = com.brahmadeo.supertonic.tts.utils.BookPrep
        prepWhole = false
        val open = com.brahmadeo.supertonic.tts.utils.BookSession.currentPath(this)
        val book = asked ?: open ?: run {
            Log.i(TAG, "Prepare: no book open"); prep.setNote(this, getString(R.string.prep_no_book)); return null
        }
        val prefs = getSharedPreferences("SupertonicPrefs", MODE_PRIVATE)
        val lang = prefs.getString("last_lang", "ru") ?: "ru"
        val steps = prefs.getInt("last_steps", 5)
        // the voice the book is read in (as the player has it): the reading finds the chapter by it
        val stylePath = prep.voicePathFor(this, book)
        val scope = File(book).name
        prep.nowBook.value = book
        val all = com.brahmadeo.supertonic.tts.utils.BookSession.chaptersWithTitles(this, book)
        val saved = com.brahmadeo.supertonic.tts.utils.BookPositions.get(this, scope)
        val current = if (asked != null) prep.startAt(this, book)
            else com.brahmadeo.supertonic.tts.utils.BookSession.currentIndex(this).takeIf { it >= 0 } ?: saved?.chapter ?: -1
        // what is ahead of the place the book is read at: the chapters after it; the chapter being
        // read first only if hardly begun — read further, it goes last (its read part would be voiced
        // for nothing, its rest is read live anyway). Chapters before it are not prepared at all —
        // unless the book is to be saved into files (3.18): then they come last.
        val here = all.firstOrNull { it.index == current }
        val ahead = all.filter { it.index > current }
        val begun = (saved?.takeIf { it.chapter == current }?.progression ?: 0f) >= 0.3f
        val save = book == open && prep.saveWhenReady(this)      // (only the open book is saved into files)
        // 3.30: voiced to be saved into one file: every chapter without audio
        val forFile = asked != null && com.brahmadeo.supertonic.tts.utils.BookFile.waits(this, book)
        var chapters = (when {
            here == null -> ahead
            begun -> ahead + listOfNotNull(here)
            else -> listOfNotNull(here) + ahead
        } + if (save || forFile) all.filter { it.index < current } else emptyList()).toMutableList()
        // (a chapter that has its audio is not made over for settings changed since)
        if (forFile) {
            val has = prep.ready(this, book, chapters.map { it.text }, stylePath, onlyToday = true).chapters
            chapters = chapters.filterIndexed { i, _ -> has[i] == null }.toMutableList()
        }
        Log.i(TAG, "Prepare: from chapter ${current + 1} (${if (begun) "read further than a third: it goes last" else "from its start"}), ${chapters.size} of ${all.size}")
        var k = 0
        val failed = ArrayList<String>()     // chapters not kept (a phrase gave no sound): «глава N — …»
        val silent = ArrayList<String>()     // 3.18: chapters made with a phrase left silent
        val again = HashSet<Int>()           // failed once now: tried again after the others
        while (k < chapters.size) {
            val c = chapters[k]
            currentCoroutineContext().ensureActive()
            prep.why(this)?.let { stopWhy(it); return null }
            // a book asked for in the library meanwhile goes before the open one
            if (asked == null && prep.asked(this).isNotEmpty()) { prepWhole = true; return null }
            val (text, effectiveLang, sentences) = chapterForSpeech(c.text, lang, scope)
            // the chapter's number in the book (not in the list of the ones left: «1 of 10» read as the
            // book's first chapter — tolyos, 4PDA)
            val n = all.indexOf(c) + 1
            val trouble = prep.trouble(this, book, text, stylePath)
            if (sentences.none { s -> s.any { it.isLetterOrDigit() } } || prep.find(this, book, text, sentences.size, stylePath) != null) {
                if (trouble != null && trouble.first == 0) silent.add(getString(R.string.prep_failed_chapter, n, trouble.second))
                k++; continue
            }
            // 3.18: failed again and again with the same voice and dictionary: not begun at every start any more
            if (trouble != null && trouble.first >= PREP_TRIES && !byHand) {
                failed.add(getString(R.string.prep_failed_chapter, n, trouble.second)); k++; continue
            }
            showPrepProgress(getString(R.string.prep_progress, n, all.size, 0), 0)
            Log.i(TAG, "Prepare: chapter $n of ${all.size} (${sentences.size} phrases), ${k + 1} of ${chapters.size} to do")
            // (a chapter that failed before: the phrase the voice cannot say becomes a short pause)
            val end = prepareChapter(book, scope, text, sentences, effectiveLang, stylePath, steps,
                    mayBeSilent = if ((trouble?.first ?: 0) > 0) SILENT_MAX else 0) { done ->
                val pc = done * 100 / sentences.size
                showPrepProgress(getString(R.string.prep_progress, n, all.size, pc), pc)
            }
            currentCoroutineContext().ensureActive()
            when (end) {
                PrepEnd.DONE -> {
                    if (prepSilent.isNotEmpty()) silent.add(getString(R.string.prep_failed_chapter, n, prepSilent.joinToString("; ")))
                    k++
                }
                PrepEnd.CONDITIONS -> { stopWhy(prep.why(this) ?: getString(R.string.prep_why_off)); return null }
                PrepEnd.FAILED_PHRASE -> {
                    // the engine itself is gone (it could not be loaded again): no use going on
                    if (!SupertonicTTS.loaded()) { stopWhy(getString(R.string.prep_why_engine)); return null }
                    // one phrase the engine cannot voice: the rest go on, then this chapter once more, with
                    // that phrase left silent (3.18: it used to be begun anew at every start, for ever)
                    prep.setTrouble(this, book, text, stylePath, made = false, why = prepFailure)
                    if (again.add(c.index)) chapters.add(c)
                    else failed.add(getString(R.string.prep_failed_chapter, n, prepFailure))
                    k++
                }
                // no room, most likely: every next chapter would be made for nothing
                PrepEnd.FAILED_WRITE -> { stopWhy(getString(R.string.prep_why_write, n)); return null }
                PrepEnd.INTERRUPTED -> {
                    // the engine was wanted elsewhere (a reader app, the system's speech) or stopped from
                    // there: wait until it has been free for a while, then this chapter again (it used
                    // to end here, and the rest of the book was skipped as if done)
                    Log.i(TAG, "Prepare: the engine is wanted elsewhere — waiting")
                    prepParked = true
                    showPrepProgress(getString(R.string.prep_paused_engine), -1)
                    while (currentCoroutineContext().isActive && (SupertonicTTS.idleMs() < 20_000L || (isServiceActive() && !fromFile))) delay(3000)
                    prepParked = false
                    currentCoroutineContext().ensureActive()
                    SupertonicTTS.setCancelled(false)
                }
            }
        }
        prepWhole = true
        if (all.isEmpty()) { prep.setNote(this, getString(R.string.book_open_failed)); return null }
        val quiet = if (silent.isEmpty()) "" else " " + getString(R.string.prep_silent, silent.joinToString("; "))
        if (failed.isEmpty()) {
            Log.i(TAG, "Prepare: the book is ready from the current chapter on")
            val mark = if (save && all.isNotEmpty()) prep.saveMark(this, all.map { it.text }, stylePath) else null
            // (saved already: the note of the saving stays)
            if (mark != null && !prep.toSave(this, book, mark)) return null
            prep.setNote(this, getString(R.string.prep_note_done) + quiet)
            return mark?.let { book to it }
        } else {
            Log.w(TAG, "Prepare: ready but for ${failed.size} chapter(s): ${failed.joinToString("; ")}")
            prep.setNote(this, getString(R.string.prep_note_done_except, failed.joinToString("; ")) + quiet)
            return null
        }
    }

    /** A chapter's text as the player gets it (MainActivity.prepareTextForTts), its language and phrases. */
    private fun chapterForSpeech(raw: String, lang: String, scope: String): Triple<String, String, List<String>> {
        val t = raw.trim()
        val text = if (lang.lowercase().startsWith("ko") || t.endsWith(" .")) t else "$t ."
        val effectiveLang = autoDetectRussian(text, lang)
        return Triple(text, effectiveLang, BookSpeech.split(this, textNormalizer, text, effectiveLang, scope))
    }

    private fun stopWhy(why: String) {
        Log.i(TAG, "Prepare: stopped — $why")
        com.brahmadeo.supertonic.tts.utils.BookPrep.setNote(this, getString(R.string.prep_note_stopped, why))
    }

    /**
     * How a chapter's preparing ended. FAILED_PHRASE: a phrase with words in it gave no sound, twice —
     * the chapter is not kept (it used to be kept without the phrase, and read so ever after).
     * FAILED_WRITE: the file could not be finished (no room?) — the chapter is not kept either.
     */
    private enum class PrepEnd { DONE, CONDITIONS, INTERRUPTED, FAILED_PHRASE, FAILED_WRITE }

    /** When the voice's place was last written to the book's journal (every 2 minutes, not every phrase). */
    @Volatile private var placeLoggedAt = 0L

    /** What failed in the last chapter (for the note shown in the settings). */
    @Volatile private var prepFailure = ""

    /** 3.18: the phrases of the last chapter made that the voice could not say (a short pause instead). */
    @Volatile private var prepSilent: List<String> = emptyList()
    /** A chapter that failed so many times is begun again only by hand (or with another voice, dictionary). */
    private val PREP_TRIES = 2
    /** More phrases without sound than this in one chapter: something else is wrong, the chapter is not kept. */
    private val SILENT_MAX = 3

    /** One chapter into its file, phrase by phrase, with the index BookPrep plays it by. */
    private suspend fun prepareChapter(book: String, scope: String, text: String, sentences: List<String>,
                                       lang: String, stylePath: String, steps: Int, forExport: Boolean = false,
                                       mayBeSilent: Int = 0,
                                       progress: suspend (Int) -> Unit): PrepEnd {
        val prep = com.brahmadeo.supertonic.tts.utils.BookPrep
        val isAdvancedEnabled = getSharedPreferences("SupertonicPrefs", MODE_PRIVATE).getBoolean("is_advanced_normalization", false)
        // the settings the chapter is made with, taken before it is begun (saved with it at the end)
        val madeWith = prep.settings(this, stylePath, sentences is NotePhrases)
        // two cores: on tolyos's phone a window takes 9.85 s on two, 15 s on four (1.55); stopped with the
        // preparing (1.56: it could not be — a reading started waited for the model to finish the chapter)
        val prepCtx = currentCoroutineContext()
        val plan = voicePlan(text, sentences, stylePath, scope, 2) { SupertonicTTS.isCancelled() || !prepCtx.isActive }
        val paraEnds = paragraphEnds(text, sentences)
        val rate = SupertonicTTS.getAudioSampleRate()
        val dir = prep.bookDir(this, book).apply { mkdirs() }
        val key = prep.textKey(text)
        val (writer, made) = com.brahmadeo.supertonic.tts.utils.AudioFileWriter.open(prep.chapterAudio(this, book, text, madeWith, "m4a"), rate)
        val chain = Any()     // 3.24: this chapter's phrases may go on one from another
        val starts = ArrayList<Long>()
        val subsAll = ArrayList<List<Pair<Int, Long>>>()
        val silent = ArrayList<String>()
        var samples = 0L
        var ok = false
        try {
            for ((index, chunkText) in sentences.withIndex()) {
                if (!currentCoroutineContext().isActive) return PrepEnd.INTERRUPTED
                if (SupertonicTTS.isCancelled()) return PrepEnd.INTERRUPTED
                // (saving a book into files asked for by hand: not bound to the charger)
                if (!forExport && !prep.conditionsOk(this)) return PrepEnd.CONDITIONS
                // the CPU kept awake phrase by phrase (a stop elsewhere may have let the lock go)
                try { wakeLock?.acquire(10 * 60 * 1000L) } catch (_: Exception) { }
                starts.add(samples)
                // the same sentence boundaries the player marks (SpokenProgress), counted in letters
                val sentStarts = com.brahmadeo.supertonic.tts.utils.SpokenProgress.sentenceStarts(chunkText)
                val startLetters = sentStarts.map { p -> chunkText.substring(0, p).count { it.isLetterOrDigit() } }
                var lettersDone = 0
                val subsHere = ArrayList<Pair<Int, Long>>()
                val stress = stressOf(text, index, chunkText, lang, isAdvancedEnabled)
                val piecesHere = plan.pieces(index)
                for ((pcAt, pc) in piecesHere.withIndex()) {
                    val pieceStyle = plan.style(pc)
                    // made at 1×: the reading's pace is applied when it is played
                    val pieceSpeed = plan.speed(pc, pieceStyle, 1f)
                    val pieceGain = plan.gain(pc, pieceStyle)
                    val subsOfPiece = com.brahmadeo.supertonic.tts.utils.SpokenProgress.splitSentences(pc.text)
                    for ((subAt, sub) in subsOfPiece.withIndex()) {
                        // the paragraph's pause after its last bit, as when it is read live
                        val paraEnd = paraEnds.getOrElse(index) { false } && pcAt == piecesHere.lastIndex && subAt == subsOfPiece.lastIndex
                        if (sentStarts.size > 1) {
                            val k = startLetters.indexOfLast { it <= lettersDone + 1 }.coerceAtLeast(0)
                            subsHere.add(sentStarts[k] to samples)
                        } else if (subsHere.isEmpty()) subsHere.add(0 to samples)
                        lettersDone += sub.count { it.isLetterOrDigit() }
                        val normalized = stress.apply(textNormalizer.normalize(sub, lang, isAdvancedEnabled))
                        // a piece with no letters or digits («…», «—») may give no sound by right
                        val hasWords = normalized.any { it.isLetterOrDigit() }
                        val toEngine = if (paraEnd) normalized + "\u2029" else normalized
                        var r = SupertonicTTS.generateAudio(toEngine, lang, pieceStyle, pieceSpeed, 0.0f, steps, pieceGain, null, chain)
                        if ((r == null || r.isEmpty()) && hasWords && !SupertonicTTS.isCancelled() && currentCoroutineContext().isActive) {
                            Log.w(TAG, "Prepare: phrase ${index + 1} of ${sentences.size} gave no sound — once more")
                            delay(500)
                            r = SupertonicTTS.generateAudio(toEngine, lang, pieceStyle, pieceSpeed, 0.0f, steps, pieceGain, null, chain)
                        }
                        if (r != null && r.isNotEmpty()) { writer.write(r); samples += r.size / 2 }
                        else if (SupertonicTTS.isCancelled() || !currentCoroutineContext().isActive) return PrepEnd.INTERRUPTED
                        else if (hasWords) {
                            prepFailure = getString(R.string.prep_failed_phrase, index + 1, sentences.size, sub.trim().take(40))
                            if (silent.size < mayBeSilent && SupertonicTTS.loaded()) {
                                Log.w(TAG, "Prepare: phrase ${index + 1} of ${sentences.size} left silent: ${sub.trim().take(80)}")
                                silent.add(prepFailure)
                                val pause = ByteArray(rate * 2 / 5 * 2)      // 0.4 s
                                writer.write(pause); samples += pause.size / 2
                                continue
                            }
                            Log.e(TAG, "Prepare: phrase ${index + 1} of ${sentences.size} gave no sound twice — the chapter is not kept: ${sub.trim().take(80)}")
                            return PrepEnd.FAILED_PHRASE
                        }
                    }
                }
                if (subsHere.isEmpty()) subsHere.add(0 to starts.last())
                subsAll.add(subsHere)
                progress(index + 1)
            }
            starts.add(samples)
            ok = currentCoroutineContext().isActive && !SupertonicTTS.isCancelled() && starts.size == sentences.size + 1
        } finally {
            if (!ok) { writer.abort(); made.delete() }
        }
        // stopped half-way: nothing to finish (finishing an aborted WAV made an empty file again)
        if (!ok) return PrepEnd.INTERRUPTED
        if (!writer.finish()) {
            // not finished: no file, no index — not ready (it used to count as done, silently)
            made.delete()
            Log.e(TAG, "Prepare: the chapter's file could not be finished: ${made.name}")
            return PrepEnd.FAILED_WRITE
        }
        if (!prep.saveIndex(this, book, text, made, rate, starts, subsAll, stylePath, madeWith)) {
            made.delete()
            Log.e(TAG, "Prepare: the chapter's index could not be saved: ${made.name}")
            return PrepEnd.FAILED_WRITE
        }
        prepSilent = silent
        prep.setTrouble(this, book, text, stylePath, made = true, why = silent.takeIf { it.isNotEmpty() }?.joinToString("; "))
        // (2.16: the same voice's server file of this chapter goes in saveIndex; other voices' stay)
        Log.i(TAG, "Prepare: chapter ready (${samples / rate} s): ${made.name}")
        return PrepEnd.DONE
    }

    /** 2.36: 16-bit mono PCM [pcm] rising from silence over its first [samples] samples (in place). */
    private fun fadeIn(pcm: ByteArray, samples: Int) {
        val n = minOf(samples, pcm.size / 2)
        for (i in 0 until n) {
            val v = ((pcm[2 * i + 1].toInt() shl 8) or (pcm[2 * i].toInt() and 0xFF)).toShort()
            val g = (i + 1).toFloat() / (n + 1)
            val w = (v * g * g).toInt()
            pcm[2 * i] = (w and 0xFF).toByte(); pcm[2 * i + 1] = ((w shr 8) and 0xFF).toByte()
        }
    }

    // ---- 2.03: a book voiced on the author's own server (RemotePrep; hidden, his setting only) ----
    @Volatile private var remoteJob: Job? = null

    /** 2.05: books waiting for the server (path, the chapter to begin with), the next one first. */
    private val remoteQueue = ArrayDeque<Pair<String, Int>>()
    @Volatile private var remoteNow: Pair<String, Int>? = null
    /** Stopped by the reader (the queue is let go), not by the app being closed (it goes on at the next start). */
    @Volatile private var remoteUserStop = false
    /** 3.27: the queue was found empty, the work is ending: a book put in now is for the next one (not cleared). */
    @Volatile private var remoteEnding = false

    /** 3.30: the books of the server's queue are not to be saved into files after all. */
    private fun remoteForgetFiles() = synchronized(remoteQueue) { listOfNotNull(remoteNow) + remoteQueue }.forEach {
        com.brahmadeo.supertonic.tts.utils.BookFile.forget(this, it.first) }

    private fun remoteQueueEdit(change: (ArrayDeque<Pair<String, Int>>) -> Unit) {
        synchronized(remoteQueue) {
            change(remoteQueue)
            com.brahmadeo.supertonic.tts.utils.RemotePrep.queued.value = remoteQueue.map { it.first }
            // 2.07: kept, so that the app closed (by Android, by an update) goes on at its next start
            com.brahmadeo.supertonic.tts.utils.RemotePrep.saveQueue(this, listOfNotNull(remoteNow) + remoteQueue)
        }
    }

    /**
     * The open book to the server: voiced now, or (2.05) put in the queue if another book is being
     * voiced — the books go one after another, each into its own folder.
     */
    private fun startRemotePrepare(resume: Boolean = false, asked: String? = null) {
        val rp = com.brahmadeo.supertonic.tts.utils.RemotePrep
        // the book voiced now (one just stopped, its work still ending, does not count: it may be asked for again)
        val nowOn = if (remoteJob?.isActive == true) rp.nowBook.value else null
        if (resume) {
            // 2.07: the books left when the app was closed, in their order
            val saved = rp.savedQueue(this)
            remoteQueueEdit { q -> for (b in saved) if (nowOn != b.first && q.none { it.first == b.first }) q.addLast(b) }
        } else {
            // (3.27: or the one asked for in the library)
            val book = asked ?: com.brahmadeo.supertonic.tts.utils.BookSession.currentPath(this) ?: return
            // from the chapter being read on (as it is now: the book may be left before its turn comes)
            val from = if (asked != null) com.brahmadeo.supertonic.tts.utils.BookPrep.startAt(this, asked) else com.brahmadeo.supertonic.tts.utils.BookSession.currentIndex(this).takeIf { it >= 0 }
                ?: com.brahmadeo.supertonic.tts.utils.BookPositions.get(this, File(book).name)?.chapter ?: -1
            var added = false
            // 3.23: books kept from a time without a connection go after this one
            val kept = if (remoteJob?.isActive != true) rp.savedQueue(this) else emptyList()
            remoteQueueEdit { q -> if (nowOn != book && q.none { it.first == book }) { q.addLast(book to from); added = true }
                for (b in kept) if (nowOn != b.first && q.none { it.first == b.first }) q.addLast(b) }
            if (added) rp.setNote(this, book, null)
        }
        // started with startForegroundService: in the foreground within 5 seconds, also when only queued
        // (a reading service is in the foreground already: its card stays as it is)
        if (!isServiceActive()) {
            try { ServiceCompat.startForeground(this, NOTIFICATION_ID,
                    if (cardKept) buildNotification(getString(R.string.notif_paused), true) else prepNotification(rp.now.value ?: "Озвучка на сервере…", -1),
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK else 0)
            } catch (e: Exception) {
                Log.w(TAG, "remote fg: ${e.message}")
                if (remoteJob?.isActive != true) {
                    // 3.23: Android did not let it start now: the books stay for the next start
                    val left = synchronized(remoteQueue) { remoteQueue.toList() }
                    remoteQueueEdit { it.clear() }
                    rp.saveQueue(this, left)
                    return
                }
            }
        }
        if (remoteJob?.isActive == true && !remoteEnding) return
        rp.now.value = "Озвучка на сервере: начинаю…"
        val lock = (getSystemService(POWER_SERVICE) as android.os.PowerManager)
            .newWakeLock(android.os.PowerManager.PARTIAL_WAKE_LOCK, "TeraTTS:remote").apply { setReferenceCounted(false) }
        // 3.23: the one stopped a moment ago ends first (the queue is no longer its own)
        val before = remoteJob?.takeIf { !it.isCompleted }
        if (before == null) remoteUserStop = false
        var keep: List<Pair<String, Int>>? = null
        var ended = false       // this work's own (the field may be the next one's already)
        remoteEnding = false
        remoteJob = serviceScope.launch(Dispatchers.IO) {
            val me = currentCoroutineContext()[Job]
            if (before != null) {
                before.join()
                remoteUserStop = false
            }
            try {
                while (true) {
                    currentCoroutineContext().ensureActive()
                    var next: Pair<String, Int>? = null
                    remoteQueueEdit { q -> next = q.removeFirstOrNull(); remoteNow = next; if (next == null) { ended = true; remoteEnding = true } }
                    val (b, f) = next ?: break
                    rp.nowBook.value = b
                    rp.now.value = "Озвучка на сервере: начинаю…"
                    lock.acquire(4 * 60 * 60_000L)
                    try {
                        val more = remotePrepareBook(b, f)
                        val job = currentCoroutineContext()
                        if (!more) {
                            // (the books after it are let go with it)
                            var left = listOf(b)
                            remoteQueueEdit { q -> left = left + q.map { it.first }; q.clear(); remoteNow = null; ended = true; remoteEnding = true }
                            left.forEach {
                                com.brahmadeo.supertonic.tts.utils.BookFile.notVoiced(this@PlaybackService, it, getString(R.string.book_file_voicing_failed)) }
                            break
                        }
                        val again = com.brahmadeo.supertonic.tts.utils.BookFile.saveVoiced(this@PlaybackService, b, { job.isActive }) { line, pc -> remoteShow(line, pc) }
                        job.ensureActive()
                        if (again) remoteQueueEdit { q -> q.addFirst(b to -1) }
                    } catch (e: kotlinx.coroutines.CancellationException) { throw e
                    } catch (e: java.io.IOException) {
                        // 3.23: no connection for an hour (or the server is down): the books stay in the queue
                        // for the app's next start (they were dropped, and the finished chapter never came)
                        Log.w(TAG, "Remote: no connection", e)
                        val http = e as? com.brahmadeo.supertonic.tts.utils.RemotePrep.HttpError
                        if (http != null && http.code < 500) {
                            rp.setNote(this@PlaybackService, b, "Озвучка на сервере прервалась: ${e.message}")
                            com.brahmadeo.supertonic.tts.utils.BookFile.notVoiced(this@PlaybackService, b, getString(R.string.book_file_voicing_failed))
                            continue
                        }
                        synchronized(remoteQueue) { keep = listOfNotNull(remoteNow) + remoteQueue }
                        keep?.forEach { rp.setNote(this@PlaybackService, it.first,
                            "Нет связи с сервером. Озвучка продолжится, когда приложение откроют снова.") }
                        break
                    } catch (e: Throwable) {
                        Log.e(TAG, "Remote: failed", e)
                        rp.setNote(this@PlaybackService, b, "Озвучка на сервере прервалась: ${e.message ?: e.javaClass.simpleName}")
                        com.brahmadeo.supertonic.tts.utils.BookFile.notVoiced(this@PlaybackService, b, getString(R.string.book_file_voicing_failed))
                    }
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                if (!remoteUserStop) synchronized(remoteQueue) { keep = listOfNotNull(remoteNow) + remoteQueue }
                val stopped = if (!remoteUserStop) "Озвучка на сервере прервалась: приложение закрылось. Она продолжится, когда приложение откроется снова."
                    else "Озвучка на сервере остановлена. Нажмите кнопку ещё раз — сервер продолжит с того же места."
                rp.nowBook.value?.let { rp.setNote(this@PlaybackService, it, stopped) }
                synchronized(remoteQueue) { remoteQueue.forEach { rp.setNote(this@PlaybackService, it.first, stopped) } }
            } finally {
                remoteNow = null
                val mine = remoteJob == null || remoteJob === me
                remoteQueueEdit { if (mine && !ended) it.clear() }
                if (mine && !remoteUserStop) keep?.let { rp.saveQueue(this@PlaybackService, it) }
                try { lock.release() } catch (_: Exception) { }
                if (mine) { rp.nowBook.value = null; rp.now.value = null }
                withContext(Dispatchers.Main + kotlinx.coroutines.NonCancellable) {
                    if (!isServiceActive() && !preparing && !cardKept && mine) stopForeground(STOP_FOREGROUND_REMOVE)
                }
            }
        }
    }

    /**
     * 2.07: «Озвучить главу заново» (its stress put right): the chapter in the player loses its prepared
     * audio; being played from it — it goes on live from the phrase heard, with the new stress. The
     * phone's preparing (or the server) makes it again later.
     */
    private fun redoChapter() {
        val a = lastPlay ?: return
        val book = com.brahmadeo.supertonic.tts.utils.BookSession.currentPath(this) ?: return
        val had = com.brahmadeo.supertonic.tts.utils.BookPrep.deleteChapter(this, book, a.text)
        Log.i(TAG, "Redo chapter: prepared audio ${if (had) "let go" else "was not there"}")
        if (isPlaying && fromFile) synthesizeAndPlay(a.text, a.lang, a.style, liveSpeed, a.steps, currentSentenceIndex.coerceAtLeast(0))
    }

    /** 2.07: the phrase's homographs decided on the whole phrase, for its pieces (see StressContext). */
    private fun stressOf(chapterText: String, at: Int, chunkText: String, lang: String, advanced: Boolean): com.brahmadeo.supertonic.tts.utils.StressContext {
        if (!lang.startsWith("ru")) return com.brahmadeo.supertonic.tts.utils.StressContext.NONE
        val n = textNormalizer.normalize(chunkText, lang, advanced)
        val marked = SupertonicTTS.stressHomographs(n, lang) ?: n
        // «Исправить только здесь»: the reader's choice for this phrase over the program's
        val sh = com.brahmadeo.supertonic.tts.utils.StressHere
        // (its places are kept by the phrase without the network's stress: choices made before 3.25 stay)
        val mine = if (!sh.has(this)) marked
            else sh.applyTo(this, sh.keyFor(this, chapterText, at, textNormalizer.normalize(chunkText, lang, advanced, net = false)), marked)
        return com.brahmadeo.supertonic.tts.utils.StressContext.of(mine)
    }

    /** A chapter sent to the server: what is needed to keep it as BookPrep keeps its own. */
    private class RemoteChapter(val n: Int, val text: String, val phrases: Int, val madeWith: List<Pair<String, String>>,
                                val pieceOf: IntArray, val marks: IntArray, var id: String = "", var lastState: String = "",
                                val src: Int,
                                var saveFails: Int = 0)

    private fun remoteShow(text: String, percent: Int) {
        com.brahmadeo.supertonic.tts.utils.RemotePrep.now.value = text
        if (isServiceActive() || cardKept) return
        try {
            (attributionContext.getSystemService(NOTIFICATION_SERVICE) as NotificationManager)
                .notify(NOTIFICATION_ID, prepNotification(text, percent))
        } catch (_: Exception) { }
    }

    /** One book voiced on the server, from chapter [current] on; false — the rest of the queue is not worth trying (the key). */
    private suspend fun remotePrepareBook(book: String, current: Int): Boolean {
        val rp = com.brahmadeo.supertonic.tts.utils.RemotePrep
        val prep = com.brahmadeo.supertonic.tts.utils.BookPrep
        val am = com.brahmadeo.supertonic.tts.utils.AssetManager
        val pp = com.brahmadeo.supertonic.tts.utils.PunctuationPrefs
        if (am.engine(this) != am.ENGINE_SHTORM) { rp.setNote(this, book, "На сервере озвучивается только Pocket (Шторм). Выберите его в настройках."); return false }
        val prefs = getSharedPreferences("SupertonicPrefs", MODE_PRIVATE)
        val lang = prefs.getString("last_lang", "ru") ?: "ru"
        val steps = prefs.getInt("last_steps", 5)
        // 2.42: a book waiting in the queue keeps its own voice (another book opened meanwhile does not change it)
        var stylePath = prep.voicePathFor(this, book)
        val scope = File(book).name
        val isAdvancedEnabled = prefs.getBoolean("is_advanced_normalization", false)
        val session = com.brahmadeo.supertonic.tts.utils.BookSession
        val parser = com.brahmadeo.supertonic.tts.utils.EbookParser(this)
        session.memory(this, "remote open")
        val publication = parser.openPublication(File(book)).getOrNull()
        if (publication == null) { rp.setNote(this, book, getString(R.string.prep_no_book)); return true }   // the next book goes on
        try {
        val order = publication.readingOrder
        val redoSince = rp.redoSince(this, book)
        // 3.30: voiced to be saved into one file: every chapter without audio
        val forFile = com.brahmadeo.supertonic.tts.utils.BookFile.waits(this, book)
        val chapters = order.indices.filter { it >= current } +
            (if (redoSince > 0 || forFile) order.indices.filter { it < current } else emptyList())
        val settings = org.json.JSONObject()
            .put("pause", pp.pauseScale.toDouble()).put("noise", pp.noiseScale.toDouble()).put("para", pp.paragraphPause.toDouble())
            .put("comma", am.commaQuotes).put("temp", pp.shtormLiveliness.toDouble()).put("bright", pp.shtormBrightness.toDouble())
            .put("steps", pp.shtormSteps).put("denoise", pp.shtormDenoise != pp.DENOISE_OFF)
        val variant = am.shtormVariant(this)
        val rua = am.ruAccentOn(this)
        val todo = ArrayDeque(chapters)
        val pending = ArrayList<RemoteChapter>()
        var ready = 0; var netErrors = 0
        val notReady = sortedSetOf<Int>()   // 2.07: chapters the server gave no sound for: named at the end
        var total = chapters.size
        Log.i(TAG, "Remote: from chapter ${current + 1}, ${chapters.size} of ${order.size}")
        rp.setNote(this, book, null)
        var voices = prep.readers(this, stylePath)
        var voicesSeen = voices
        var changedAt = 0L
        while (todo.isNotEmpty() || pending.isNotEmpty() || changedAt != 0L) {
            currentCoroutineContext().ensureActive()
            try {
                // 3.32: another voice chosen since: the server went on in the old one to the book's end, and every
                // chapter it made was of no use to the reading. A minute after the last change (voices are tried one
                // after another) the book goes on in the new one, from the chapter being read.
                val pathNow = prep.voicePathFor(this, book)
                val voicesNow = prep.readers(this, pathNow)
                if (voicesNow == voices) changedAt = 0L
                else {
                    val t = android.os.SystemClock.elapsedRealtime()
                    if (voicesNow != voicesSeen) { voicesSeen = voicesNow; changedAt = t }
                    if (changedAt == 0L) changedAt = t
                    if (t - changedAt >= 60_000L) {
                        val at = if (session.currentPath(this) == book) session.currentIndex(this).takeIf { it in order.indices } ?: current else current
                        session.log(this, "server: other voices chosen — the book goes on in them from chapter ${at + 1}")
                        stylePath = pathNow; voices = voicesNow; changedAt = 0L
                        pending.clear(); rp.saveSent(this, null)
                        todo.clear()
                        todo.addAll(if (redoSince > 0 || forFile) order.indices.filter { it >= at } + order.indices.filter { it < at } else order.indices.filter { it >= at })
                        total = todo.size; ready = 0; notReady.clear()
                    } else if (pending.isEmpty()) { delay(2_000); continue }      // nothing new is sent in the old voice
                }
                // Keep only one chapter in flight, including retries.
                if (todo.isNotEmpty() && pending.isEmpty()) {
                    // 2.07: taken off the list only once the server has it (a lost connection while sending
                    // dropped the chapter: the book was "ready" without it)
                    val c = todo.first()
                    val raw = parser.extractText(publication, order[c]).getOrNull()?.trim()
                    if (raw == null || raw.length < session.MIN_CHAPTER_CHARS) {
                        todo.removeFirst()
                        total--
                        continue
                    }
                    if (forFile && redoSince == 0L && prep.ready(this, book, listOf(raw), stylePath, onlyToday = true).count == 1) {
                        todo.removeFirst(); ready++; continue
                    }
                    val (text, effLang, sentences) = chapterForSpeech(raw, lang, scope)
                    val n = c + 1
                    session.memory(this, "remote chapter $n")
                    if (sentences.none { s -> s.any { it.isLetterOrDigit() } } || (prep.find(this, book, text, sentences.size, stylePath) != null &&
                            (redoSince == 0L || prep.madeAt(this, book, text, stylePath) >= redoSince))) { todo.removeFirst(); ready++; continue }
                    // 2.10: what is already back is shown while sending too (it looked as if nothing was voiced yet)
                    remoteShow("Сервер: готово $ready из $total · отправляю главу $n из ${order.size}", -1)
                    val madeWith = prep.settings(this, stylePath, sentences is NotePhrases)
                    val plan = voicePlan(text, sentences, stylePath, scope, 2) { false }
                    // the voices were changed in that moment: planned anew (the chapter would be kept under the other ones)
                    if (prep.settings(this, stylePath, sentences is NotePhrases) != madeWith) continue
                    // 3.23: sent before the app was closed: asked for by its number
                    val what = listOf(rp.url(this), book, prep.textKey(text), sentences.size, stylePath, steps, redoSince, variant, rua, settings,
                        com.brahmadeo.supertonic.tts.utils.StressHere.stamp(this),
                        // the characters' voices and pace as they are now (the pace drifts a hair as the book is read)
                        sentences.indices.joinToString { k -> plan.pieces(k).joinToString("/") {
                            val v = plan.style(it); v + Math.round(plan.speed(it, v, 1f) * 10) } }.hashCode(),
                        madeWith.joinToString(";") { "${it.first}=${it.second}" }).joinToString("|")
                    val was = rp.sent(this, what)
                    if (was != null) {
                        pending.add(RemoteChapter(n, text, sentences.size, madeWith, was.pieceOf, was.marks, was.id, src = c))
                        todo.removeFirst()
                        Log.i(TAG, "Remote: chapter $n was sent before, asked for by its number")
                        com.brahmadeo.supertonic.tts.utils.BookSession.log(this, "server: chapter $n was sent before the restart, taken up again")
                        continue
                    }
                    val paraEnds = paragraphEnds(text, sentences)
                    val pieces = org.json.JSONArray()
                    val pieceOf = ArrayList<Int>(); val marks = ArrayList<Int>()
                    // 3.23: the stress of the phrases needs the engine: just started, it may still be loading
                    engineReady?.join()
                    val voices = HashMap<String, String>()
                    // 2.10: getting a chapter ready to send (stress of every phrase) at a background priority:
                    // at full speed beside the reading it made the voice wait — pauses between phrases
                    val tid = android.os.Process.myTid()
                    val wasPriority = try { android.os.Process.getThreadPriority(tid) } catch (_: Exception) { 0 }
                    try { android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND) } catch (_: Exception) { }
                    try {
                    for ((index, chunkText) in sentences.withIndex()) {
                        currentCoroutineContext().ensureActive()
                        val stress = stressOf(text, index, chunkText, effLang, isAdvancedEnabled)
                        val sentStarts = com.brahmadeo.supertonic.tts.utils.SpokenProgress.sentenceStarts(chunkText)
                        val startLetters = sentStarts.map { p -> chunkText.substring(0, p).count { it.isLetterOrDigit() } }
                        var lettersDone = 0
                        var first = true
                        val piecesHere = plan.pieces(index)
                        for ((pcAt, pc) in piecesHere.withIndex()) {
                            val pieceStyle = plan.style(pc)
                            val pieceSpeed = plan.speed(pc, pieceStyle, 1f)
                            val pieceGain = plan.gain(pc, pieceStyle)
                            var wav = File(am.voiceForEngine(pieceStyle).substringBefore(';'))
                            if (!wav.isFile || !wav.name.endsWith(".wav")) wav = File(wav.parentFile, "ru_m5.wav")
                            val sha = voices.getOrPut(wav.path) { rp.ensureVoice(this, wav) }
                            val subsOfPiece = com.brahmadeo.supertonic.tts.utils.SpokenProgress.splitSentences(pc.text)
                            for ((subAt, sub) in subsOfPiece.withIndex()) {
                                val paraEnd = paraEnds.getOrElse(index) { false } && pcAt == piecesHere.lastIndex && subAt == subsOfPiece.lastIndex
                                val mark = if (sentStarts.size > 1) {
                                    val k = startLetters.indexOfLast { it <= lettersDone + 1 }.coerceAtLeast(0); sentStarts[k]
                                } else if (first) 0 else -1
                                first = false
                                lettersDone += sub.count { it.isLetterOrDigit() }
                                val normalized = stress.apply(textNormalizer.normalize(sub, effLang, isAdvancedEnabled))
                                pieces.put(org.json.JSONObject().put("t", if (paraEnd) normalized + " " else normalized)
                                    .put("v", sha).put("s", pieceSpeed.toDouble()).put("g", pieceGain.toDouble()).put("st", steps)
                                    .put("w", normalized.any { it.isLetterOrDigit() }))
                                pieceOf.add(index); marks.add(mark)
                            }
                        }
                    }
                    } finally {
                        try { android.os.Process.setThreadPriority(tid, wasPriority) } catch (_: Exception) { }
                        com.brahmadeo.supertonic.tts.utils.EngineIdle.schedule(this)
                    }
                    val body = org.json.JSONObject().put("variant", variant).put("rua", rua).put("lang", effLang)
                        .put("settings", settings).put("pieces", pieces).toString().toByteArray()
                    val r = rp.call(this, "POST", "/v1/job", body)
                    pending.add(RemoteChapter(n, text, sentences.size, madeWith, pieceOf.toIntArray(), marks.toIntArray(), r.getString("id"), src = c))
                    rp.saveSent(this, com.brahmadeo.supertonic.tts.utils.RemotePrep.Sent(what, r.getString("id"), pieceOf.toIntArray(), marks.toIntArray()))
                    todo.removeFirst()
                    Log.i(TAG, "Remote: chapter $n sent (${pieces.length()} pieces): ${r.optString("state")}")
                }
                // what the server has done
                val iter = pending.iterator()
                var working = ""
                while (iter.hasNext()) {
                    val rc = iter.next()
                    val st = try { rp.call(this, "GET", "/v1/job/${rc.id}") } catch (e: com.brahmadeo.supertonic.tts.utils.RemotePrep.HttpError) {
                        if (e.code != 404) throw e
                        // 2.07: the server has lost it (cleaned, restarted from nothing): sent again
                        iter.remove(); todo.addFirst(rc.src)
                        Log.w(TAG, "Remote: chapter ${rc.n} not on the server, sent again"); continue
                    }
                    when (st.optString("state")) {
                        "done" -> {
                            if (!st.isNull("failed")) {
                                notReady.add(rc.n); iter.remove()
                                Log.w(TAG, "Remote: chapter ${rc.n}: a piece gave no sound")
                                try { rp.call(this, "DELETE", "/v1/job/${rc.id}") } catch (_: Exception) { }
                                continue
                            }
                            val lens = st.getJSONArray("lens")
                            val rate = st.getInt("rate")
                            // checked by ear on the server: what it found and voiced again
                            st.optJSONObject("heard")?.let { h ->
                                val error = h.optString("error")
                                val report = if (error.isNotEmpty()) "проверка на слух не завершилась"
                                    else "проверка на слух — подозрительных кусков ${h.optInt("flagged")}, " +
                                        "переозвучено ${h.optInt("fixed")}, осталось ${h.optJSONArray("left")?.length() ?: 0}"
                                com.brahmadeo.supertonic.tts.utils.BookSession.log(this, "глава ${rc.n}: $report")
                            }
                            val dir = prep.bookDir(this, book).apply { mkdirs() }
                            // 2.08: Opus 32 kbit/s (half the size of AAC 64 — mobile data); a server
                            // without it, or a chapter made before it, gives the .m4a
                            val key = prep.textKey(rc.text)
                            // 2.12: Opus in MP4 (Android 10+ reads it, and seeks in it as in AAC; Opus in WebM
                            // seeked badly — silence); older phones and older servers: AAC
                            // 2.38: the new audio gets a name of its own and is never moved: the chapter's index
                            // (written at once, by renaming) switches from the old file to the new one. Until then
                            // the old audio and its index stay as they were — also when Android closes the app
                            // midway (2.37 set the old file aside and a second try could delete it). Files left
                            // by such a stop are cleared when the chapter is next saved (BookPrep.saveIndex).
                            prep.recoverAside(this, book, rc.text, rc.madeWith)
                            val stamp = System.currentTimeMillis().toString(36)
                            fun fresh(ext: String) = prep.chapterAudio(this, book, rc.text, rc.madeWith, ext)
                                .let { File(it.parentFile, it.name.removeSuffix(".$ext") + ".s$stamp.$ext") }
                            val audio = try {
                                if (android.os.Build.VERSION.SDK_INT < 29) throw com.brahmadeo.supertonic.tts.utils.RemotePrep.HttpError(404, "")
                                fresh("mp4").also { rp.download(this, rc.id, it, opus = true) }
                            } catch (e: com.brahmadeo.supertonic.tts.utils.RemotePrep.HttpError) {
                                if (e.code != 404) throw e
                                fresh("m4a").also { rp.download(this, rc.id, it) }
                            }
                            val starts = ArrayList<Long>(); val subsAll = ArrayList<List<Pair<Int, Long>>>()
                            var samples = 0L; var p = 0
                            for (phrase in 0 until rc.phrases) {
                                starts.add(samples)
                                val subs = ArrayList<Pair<Int, Long>>()
                                while (p < rc.pieceOf.size && rc.pieceOf[p] == phrase) {
                                    if (rc.marks[p] >= 0) subs.add(rc.marks[p] to samples)
                                    samples += lens.getLong(p); p++
                                }
                                if (subs.isEmpty()) subs.add(0 to starts.last())
                                subsAll.add(subs)
                            }
                            starts.add(samples)
                            // 2.08: the server's copy is let go only when the chapter reads on the phone;
                            // otherwise it is downloaded again (memory full: it waits on the server)
                            fun check(f: File) = prep.readable(com.brahmadeo.supertonic.tts.utils.BookPrep.Index(f, rate, starts.toLongArray(), subsAll))
                            var file = audio
                            var ok = check(file)
                            if (!ok && file.extension == "mp4") {
                                // this phone does not read the Opus file well: the same chapter in AAC
                                file.delete()
                                file = fresh("m4a")
                                ok = try { rp.download(this, rc.id, file); check(file) } catch (e: Exception) { Log.w(TAG, "Remote: AAC too: ${e.message}"); false }
                                Log.w(TAG, "Remote: chapter ${rc.n}: Opus did not read, AAC " + if (ok) "did" else "did not either")
                            }
                            // checked: its index now points to it (the old audio goes only after that, in saveIndex)
                            val saved = ok && prep.saveIndex(this, book, rc.text, file, rate, starts, subsAll, stylePath, rc.madeWith)
                            if (!saved) {
                                // the new download goes; the old chapter (audio and index) was not touched
                                file.delete()
                                rc.saveFails++
                                Log.w(TAG, "Remote: chapter ${rc.n} did not save on the phone (try ${rc.saveFails})")
                                com.brahmadeo.supertonic.tts.utils.BookSession.log(this, "server: chapter ${rc.n} did not read back whole (try ${rc.saveFails})")
                                if (rc.saveFails >= 3) { notReady.add(rc.n); iter.remove() }
                                continue
                            }
                            try { rp.call(this, "DELETE", "/v1/job/${rc.id}") } catch (_: Exception) { }
                            ready++; iter.remove()
                            Log.i(TAG, "Remote: chapter ${rc.n} ready (${samples / rate} s)")
                            com.brahmadeo.supertonic.tts.utils.BookSession.log(this, "server: chapter ${rc.n} saved as ${file.name}")
                            // (the chapter being read: the reading itself goes over to the file, see fileWatch)
                        }
                        "failed" -> { notReady.add(rc.n); iter.remove(); Log.w(TAG, "Remote: chapter ${rc.n} failed: ${st.optString("error")}") }
                        // 3.22: it stood at «готово 0» with nothing said while the server finished another chapter
                        "queued" -> if (working.isEmpty()) working = "глава ${rc.n} ждёт очереди на сервере"
                        "working" -> if (working.isEmpty()) working = "сейчас глава ${rc.n}, ${st.optInt("done") * 100 / st.optInt("total", 1).coerceAtLeast(1)} %"
                    }
                }
                netErrors = 0
                if (pending.isEmpty()) rp.saveSent(this, null)
                val sent = total - todo.size
                remoteShow("Сервер: готово $ready из $total глав" + (if (working.isNotEmpty()) " · $working" else "") +
                    (if (todo.isNotEmpty()) " · отправлено $sent" else ""), ready * 100 / total.coerceAtLeast(1))
                if (pending.isNotEmpty()) delay(5_000)
            } catch (e: kotlinx.coroutines.CancellationException) { throw e
            } catch (e: com.brahmadeo.supertonic.tts.utils.RemotePrep.HttpError) {
                if (e.code == 401) { rp.setNote(this, book, "Сервер не принял ключ. Проверьте ключ (7 нажатий на версию)."); return false }
                // the server restarting (502 from its front): wait as for no internet
                if (e.code < 500 || ++netErrors > 120) throw e
                remoteShow("Сервер: занят или перезапускается, жду… (готово $ready из $total)", -1)
                delay(30_000)
            } catch (e: java.io.IOException) {
                // no internet for a while: wait and go on (up to about an hour)
                if (++netErrors > 120) throw e
                remoteShow("Сервер: нет связи, жду… (готово $ready из $total)", -1)
                delay(30_000)
            }
        }
        if (total == 0) { rp.setNote(this, book, getString(R.string.prep_no_book)); return true }
        if (notReady.isEmpty()) rp.setRedo(this, book, 0L)
        rp.setNote(this, book, if (notReady.isEmpty()) "Сервер озвучил книгу${if (redoSince > 0) " заново" else ""}: готово $ready глав."
            else "Сервер озвучил книгу, кроме глав: ${notReady.joinToString(", ")} (они читаются как обычно). Нажмите кнопку ещё раз — сервер попробует их снова.")
        return true
        } finally {
            publication.close()
            session.memory(this, "remote closed")
        }
    }

    /**
     * Create the shared AudioTrack on first use, or recreate it only when the
     * sample-rate changes or the OS has invalidated it (UNINITIALIZED state).
     *
     * Crucially we do NOT release/recreate per sentence — the OEM stack on
     * Oppo/OnePlus needs ~500 ms per init, which is exactly the gap users hear
     * between paragraphs in the old design.
     */
    private fun ensureAudioTrack(rate: Int) {
        colorKey = ""   // 1.85: новое чтение — обработка без хвоста прошлого
        synchronized(this) {
            val existing = audioTrack
            val isHealthy = existing != null &&
                existing.state == AudioTrack.STATE_INITIALIZED &&
                lastTrackRate == rate
            if (isHealthy) return

            try { existing?.release() } catch (_: Exception) {}

            val minBuf = AudioTrack.getMinBufferSize(
                rate, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT
            )
            // Bigger buffer (~1 s at 44.1 kHz mono 16-bit ≈ 88 KB) — gives the
            // synthesiser plenty of slack to absorb RTF dips without underrun.
            val bufferBytes = (minBuf * 8).coerceAtLeast(minBuf)

            val builder = AudioTrack.Builder()
                .setAudioAttributes(AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build())
                .setAudioFormat(AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(rate)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .build())
                .setBufferSizeInBytes(bufferBytes)
                .setTransferMode(AudioTrack.MODE_STREAM)

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                builder.setContext(attributionContext)
            }

            try {
                audioTrack = builder.build()
                lastTrackRate = rate
                // 2.06: «Усиление громкости» on the reading's track
                audioTrack?.let { com.brahmadeo.supertonic.tts.utils.VoiceBoost.attach(this, it.audioSessionId) }
            } catch (e: Exception) {
                Log.e(TAG, "Failed to create AudioTrack", e)
                audioTrack = null
            }
        }
    }

    /**
     * Push PCM into the shared AudioTrack from any thread.
     *
     * Called from the Rust JNI thread inside [streamingListener]; that thread
     * is blocked here until the AudioTrack has buffer space, which gives us
     * backpressure for free: inference can never run faster than the speaker.
     *
     * Cancel + pause are polled at the chunk granularity. Pause uses
     * Thread.sleep because this is invoked off the coroutine context.
     */
    /** 1.85: «Звучание» в плеере — пересобирается при смене настройки или частоты (и с новым чтением). */
    @Volatile private var colorKey = ""
    private var colorStream: com.brahmadeo.supertonic.tts.utils.SoundColor.Stream? = null

    private fun colored(data: ByteArray): ByteArray {
        val key = "${com.brahmadeo.supertonic.tts.utils.SoundColor.version}@$lastTrackRate"
        if (key != colorKey) { colorStream = com.brahmadeo.supertonic.tts.utils.SoundColor.stream(this, lastTrackRate); colorKey = key }
        return colorStream?.process(data) ?: data
    }

    private fun writeToTrackBlocking(raw: ByteArray, stopped: () -> Boolean): Boolean {
        val t = audioTrack ?: return false
        if (t.state != AudioTrack.STATE_INITIALIZED) return false
        if (stopped()) return false
        val data = colored(raw)

        var offset = 0
        while (offset < data.size) {
            if (stopped()) return false
            // Pause: hold inference thread (and therefore the JNI callback) until resumed.
            while (!isPlaying && !stopped()) {
                try { Thread.sleep(50) } catch (_: InterruptedException) { return false }
            }
            if (stopped()) return false

            val toWrite = (data.size - offset).coerceAtMost(AUDIO_WRITE_CHUNK_SIZE)
            val written = try {
                t.write(data, offset, toWrite, AudioTrack.WRITE_BLOCKING)
            } catch (e: Exception) {
                Log.e(TAG, "AudioTrack write exception", e)
                return false
            }
            if (written == 0 && !isPlaying) continue   // paused mid-write: wait above, then write the rest
            if (written <= 0) {
                Log.w(TAG, "AudioTrack write returned $written, aborting chunk")
                return false
            }
            offset += written
            framesWritten += written / 2   // 16-bit mono: 2 bytes per frame
        }
        return true
    }

    /**
     * Cyrillic-content override for the language code: if the text is
     * predominantly Russian letters, force the "ru" path so we get the
     * accent dictionary and number-to-words spellout even when the UI
     * picker is on something else.
     */
    private fun autoDetectRussian(text: String, declared: String): String {
        var cyrillic = 0
        var latin = 0
        for (ch in text) {
            when {
                ch in 'Ѐ'..'ӿ' -> cyrillic++
                ch in 'a'..'z' || ch in 'A'..'Z' -> latin++
            }
        }
        return if (cyrillic > latin && cyrillic >= 4) "ru" else declared
    }

    // Cache the (rate, durationMs) -> zeroed-buffer mapping. silenceBytes is
    // called between every pair of consecutive sentences with the same
    // (80 ms, sample rate) parameters, so without caching a fresh 7-15 KB
    // ByteArray was allocated per inter-sentence gap — multiple MB of GC
    // pressure on a long book.
    @Volatile private var cachedSilenceRate: Int = -1
    @Volatile private var cachedSilenceDurationMs: Int = -1
    @Volatile private var cachedSilenceBuffer: ByteArray? = null

    /**
     * Returns a zeroed PCM-16 mono buffer of the requested duration (in ms).
     *
     * The returned buffer is shared — callers must treat it as read-only.
     * AudioTrack.write() only reads from the input array, so handing the same
     * array to the channel repeatedly is safe.
     */
    private fun silenceBytes(durationMs: Int): ByteArray {
        val rate = lastTrackRate.takeIf { it > 0 } ?: SupertonicTTS.getAudioSampleRate()
        val existing = cachedSilenceBuffer
        if (existing != null && cachedSilenceRate == rate && cachedSilenceDurationMs == durationMs) {
            return existing
        }
        val samples = (rate.toLong() * durationMs / 1000L).toInt().coerceAtLeast(0)
        val fresh = ByteArray(samples * 2)
        cachedSilenceRate = rate
        cachedSilenceDurationMs = durationMs
        cachedSilenceBuffer = fresh
        return fresh
    }

    /**
     * Wait until the AudioTrack head has consumed the data we wrote — so we
     * don't transition to "stopped" while the speaker is still playing the
     * last syllable.
     */
    private suspend fun drainAudioTrack(stopped: () -> Boolean) {
        val t = audioTrack ?: return
        if (t.state != AudioTrack.STATE_INITIALIZED) return
        var lastHead = -1
        var stableTicks = 0
        // Stable means "head hasn't moved for ~150ms" — playback caught up.
        while (currentCoroutineContext().isActive && isSynthesizing) {
            if (stopped()) return
            // paused near the end of a chapter: a still head is the pause, not the end —
            // wait, or the next chapter started by itself in the middle of the pause
            if (!isPlaying) { stableTicks = 0; delay(100); continue }
            val head = try { t.playbackHeadPosition } catch (_: Exception) { return }
            if (head == lastHead) {
                stableTicks++
                if (stableTicks >= 3) return
            } else {
                stableTicks = 0
                lastHead = head
            }
            delay(50)
        }
    }

    override fun onProgress(sessionId: Long, current: Int, total: Int) {}
    override fun onAudioChunk(sessionId: Long, data: ByteArray) {}

    fun play() {
        resumeOnFocusGain = false
        pauseSeq++
        // (the book being prepared alongside keeps its own: it gives the engine to a reader app)
        if (!preparing) SupertonicTTS.onEngineWanted = null
        if (!isPlaying) {
            if (requestAudioFocus()) {
                isPlaying = true
                watchCalls()
                try { wakeLock?.acquire(10 * 60 * 1000L) } catch (_: Exception) { }
                try {
                    if (audioTrack?.state == AudioTrack.STATE_INITIALIZED) {
                        audioTrack?.play()
                    }
                } catch (e: Exception) {
                    Log.e(TAG, "Error playing audio track", e)
                }
                notifyListenerState(true)
                updatePlaybackState(PlaybackStateCompat.STATE_PLAYING)
                startForegroundService(getString(R.string.notif_playing), true)
            }
        }
    }

    private fun saveReading() {
        com.brahmadeo.supertonic.tts.utils.ReadingTools.listen(this, 0, true)
        com.brahmadeo.supertonic.tts.utils.PlaceSync.publish(this)
        com.brahmadeo.supertonic.tts.utils.AutoBackup.maybe(this)
    }

    fun pause() {
        dropWidgetSteps()
        if (isPlaying) saveReading()
        resumeOnFocusGain = false
        // a start still getting ready, or between chapters: nothing to hold — stop it,
        // the place is kept and "play" continues from it
        if (starting || (!isSynthesizing && isPlaying)) { stopServicePlayback(); return }
        if (isPlaying) {
            isPlaying = false
            try {
                if (audioTrack?.state == AudioTrack.STATE_INITIALIZED) {
                    audioTrack?.pause()
                }
            } catch (e: Exception) {
                Log.e(TAG, "Error pausing audio track", e)
            }
            notifyListenerState(false)
            updatePlaybackState(PlaybackStateCompat.STATE_PAUSED)
            updateNotification(getString(R.string.notif_paused))
            // paused: nothing to keep the CPU awake for (play takes the lock again)
            try { if (wakeLock?.isHeld == true && !preparing) wakeLock?.release() } catch (_: Exception) { }
            // While paused, the engine is held by the phrase it was making (it waits for room in
            // the audio queue). A short pause keeps that — "play" goes on from the very word. A
            // longer one lets the engine go, so a reader app (Moon+) asking for speech is not left
            // in silence; "play" then starts again from the phrase being heard.
            val tok = ++pauseSeq
            fun letGo(why: String): Job? {
                if (tok != pauseSeq || isPlaying || !isSynthesizing) return null
                Log.i(TAG, "paused: letting the engine go ($why)")
                SupertonicTTS.onEngineWanted = null
                return stopServicePlayback(keepCard = true)
            }
            // another user of the engine: let it go and wait until it is free (on its thread), then
            // clear the cancel flag the stop set — the newcomer is speaking now. A chapter playing from
            // its file holds no engine: nothing to let go (and the book prepared alongside keeps its own)
            if (!fromFile) SupertonicTTS.onEngineWanted = {
                val job = letGo("wanted elsewhere")
                if (job != null && android.os.Looper.myLooper() != android.os.Looper.getMainLooper()) {
                    kotlinx.coroutines.runBlocking { kotlinx.coroutines.withTimeoutOrNull(5_000L) { job.join() } }
                    SupertonicTTS.setCancelled(false)
                }
            }
            serviceScope.launch {
                delay(PAUSE_HOLD_MS)
                letGo("${PAUSE_HOLD_MS / 60000} min")
            }
            // a book left on pause (not stopped) is prepared too: after a while the paused reading lets
            // the engine go and preparing starts ("play" goes on from the phrase being heard). The CPU
            // is kept awake for that while only if preparing may run now (tolyos, 4PDA)
            val prep = com.brahmadeo.supertonic.tts.utils.BookPrep
            if (prep.active(this) && prep.conditionsOk(this)) {
                val keep = try {
                    (getSystemService(POWER_SERVICE) as android.os.PowerManager)
                        .newWakeLock(android.os.PowerManager.PARTIAL_WAKE_LOCK, "TeraTTS:pausePrep")
                        .apply { setReferenceCounted(false); acquire(PAUSE_PREP_MS + 60_000L) }
                } catch (_: Exception) { null }
                serviceScope.launch {
                    try {
                        delay(PAUSE_PREP_MS)
                        if (tok != pauseSeq || isPlaying || preparing || starting) return@launch
                        if (!prep.active(this@PlaybackService) || !prep.conditionsOk(this@PlaybackService)) return@launch
                        Log.i(TAG, "Prepare: paused for ${PAUSE_PREP_MS / 60000} min — preparing the book")
                        letGo("preparing")?.join()
                        delay(2000)
                        if (!isPlaying && !preparing && !starting) prep.kick(this@PlaybackService)
                    } finally {
                        try { if (keep?.isHeld == true) keep.release() } catch (_: Exception) { }
                    }
                }
            }
        }
    }
    @Volatile private var pauseSeq = 0

    fun stopPlayback(removeNotification: Boolean = true) {
        if (isPlaying || isSynthesizing) saveReading()
        preparedPlayback = null
        PhraseTimes.remaining.value = null
        if (currentSentenceIndex >= 0) com.brahmadeo.supertonic.tts.utils.BookSession.log(this,
            "place: stop at phrase ${currentSentenceIndex + 1}")
        placeLoggedAt = 0L
        synchronized(this) {
            isPlaying = false
            try {
                if (audioTrack?.state == AudioTrack.STATE_INITIALIZED) {
                    audioTrack?.pause()
                    audioTrack?.flush()
                }
            } catch (_: Exception) { }
            // Deliberately keep the AudioTrack instance alive across stops so
            // the next synthesizeAndPlay reuses it without the ~500 ms re-init
            // delay observed on Oppo/OnePlus OEM ROMs. The track is released
            // only in onDestroy().
        }
        resumeOnFocusGain = false
        cardKept = false
        notifyListenerState(false)
        abandonAudioFocus()
        // (the book being prepared keeps the CPU awake: its chapter would stand still with the screen off)
        if (wakeLock?.isHeld == true && !preparing) wakeLock?.release()
        if (removeNotification) {
            notifyListenerPlaybackStopped()
            updatePlaybackState(PlaybackStateCompat.STATE_STOPPED)
            if (!preparing) stopForeground(STOP_FOREGROUND_REMOVE)
            // the reading is over: the book is prepared further (if on, and the phone may)
            prepareLater()
        }
    }

    /** [keepCard]: a long pause — the reading ends, but the player card stays, paused. */
    fun stopServicePlayback(keepCard: Boolean = false): Job {
        // (3.5: here, before the flags are cleared — stopPlayback below no longer saw that something was read)
        if (isPlaying || isSynthesizing) saveReading()
        playGen.incrementAndGet()
        dropWidgetSteps()
        placing = false
        roleAheadMark = null      // the role model's background work stops with the reading (1.56)
        starting = false
        isPlaying = false
        try {
            if (audioTrack?.state == AudioTrack.STATE_INITIALIZED) {
                audioTrack?.pause()
            }
        } catch (_: Exception) {}

        val alongside = fromFile && preparing
        return serviceScope.launch {
            // (a chapter played from its file: the book being prepared alongside keeps its phrase)
            if (!alongside) SupertonicTTS.setCancelled(true)
            isSynthesizing = false
            synthesisJob?.cancelAndJoin()
            stopPlayback(removeNotification = !keepCard)
            if (keepCard) {
                // the models are let go a few minutes later, as after a stop ("play" loads them again)
                com.brahmadeo.supertonic.tts.utils.EngineIdle.schedule(this@PlaybackService)
                cardKept = true
                try {
                    updatePlaybackState(PlaybackStateCompat.STATE_PAUSED)
                    updateNotification(getString(R.string.notif_paused))
                } catch (_: Exception) {}
            }
        }
    }

    private fun notifyListenerState(playing: Boolean) {
        val n = listeners.beginBroadcast()
        for (i in 0 until n) {
            try {
                listeners.getBroadcastItem(i).onStateChanged(playing, audioTrack != null || isSynthesizing, isSynthesizing)
            } catch (_: RemoteException) {}
        }
        listeners.finishBroadcast()
    }

    private fun notifyListenerProgress(current: Int, total: Int) {
        val n = listeners.beginBroadcast()
        for (i in 0 until n) {
            try {
                listeners.getBroadcastItem(i).onProgress(current, total)
            } catch (_: RemoteException) {}
        }
        listeners.finishBroadcast()
    }

    private fun continueWithNextChapter(lang: String, stylePath: String, steps: Int, startAtSeconds: Double? = null, completed: Boolean = false) {
        val gen = playGen.get()
        val was = lastPlay
        serviceScope.launch {
            val next = try {
                turning = true
                withContext(Dispatchers.IO) { com.brahmadeo.supertonic.tts.utils.BookSession.nextChapter(this@PlaybackService, completed) }
            } catch (e: Exception) {
                Log.e(TAG, "Next chapter failed", e); null
            } finally { turning = false }
            // paused while the chapter was loading (3.6: also by another app's sound) and nothing else started
            val held = gen != playGen.get()
            if (held && (next == null || lastPlay !== was || starting || isServiceActive())) return@launch
            if (next == null) { stopPlayback(); return@launch }
            // same preparation as for a chapter opened by hand (MainActivity.prepareTextForTts)
            val prepared = if (lang.lowercase().startsWith("ko") || next.endsWith(" .")) next else "$next ."
            // the service owns "the current text": stamp it, so a player screen that was in the
            // background notices the change when it comes back (and does not write the old one back)
            getSharedPreferences("SupertonicPrefs", MODE_PRIVATE).edit().putString("last_text", prepared)
                .putLong("last_text_time", System.currentTimeMillis()).apply()
            notifyListenerTextChanged()
            // the next chapter, reached by reading to the end of this one: from its start. It used to
            // go on where it had once been left — chapter 5 begun by chance, back to chapter 4, and
            // at the end of chapter 4 the reading jumped to the middle of chapter 5 (tolyos, 4PDA)
            getSharedPreferences(POSITIONS_PREFS, MODE_PRIVATE).edit()
                .remove(positionKey(prepared)).remove(positionKey(prepared) + "_t").apply()
            if (held) {
                // the book has moved on to this chapter: "play" begins it, not the finished one again
                lastPlay = PlayArgs(prepared, lang, stylePath, steps)
                currentSentenceIndex = 0
                return@launch
            }
            synthesizeAndPlay(prepared, lang, stylePath, liveSpeed, steps, 0, startAtSeconds)
        }
    }

    private fun notifyListenerTextChanged() {
        val n = listeners.beginBroadcast()
        for (i in 0 until n) {
            try {
                listeners.getBroadcastItem(i).onTextChanged()
            } catch (_: RemoteException) {}
        }
        listeners.finishBroadcast()
    }

    private fun notifyListenerPlaybackStopped() {
        com.brahmadeo.supertonic.tts.utils.EngineIdle.schedule(this)
        val n = listeners.beginBroadcast()
        for (i in 0 until n) {
            try {
                listeners.getBroadcastItem(i).onPlaybackStopped()
            } catch (_: RemoteException) {}
        }
        listeners.finishBroadcast()
    }

    private fun notifyListenerExportComplete(success: Boolean, path: String) {
        val n = listeners.beginBroadcast()
        for (i in 0 until n) {
            try {
                listeners.getBroadcastItem(i).onExportComplete(success, path)
            } catch (_: RemoteException) {}
        }
        listeners.finishBroadcast()
    }

    private fun requestAudioFocus(): Boolean {
        val attributes = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
            .build()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            focusRequest = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
                .setAudioAttributes(attributes)
                .setAcceptsDelayedFocusGain(true)
                .setOnAudioFocusChangeListener(this)
                .build()
            return audioManager.requestAudioFocus(focusRequest!!) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
        } else {
            @Suppress("DEPRECATION")
            return audioManager.requestAudioFocus(this, AudioManager.STREAM_MUSIC, AudioManager.AUDIOFOCUS_GAIN) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
        }
    }
    
    private fun abandonAudioFocus() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            focusRequest?.let { audioManager.abandonAudioFocusRequest(it) }
        } else {
            @Suppress("DEPRECATION")
            audioManager.abandonAudioFocus(this)
        }
    }

    // ---- phone calls ----
    // A call answered in a Bluetooth headset while the book was read: the callers hardly heard the
    // user until the book was stopped (tolyos). Whatever the audio focus says, during a call (the
    // phone's or a messenger's) nothing is read and nothing is made: the reading waits and goes on
    // after the call, preparing the book stops and starts again later.
    @Volatile private var pausedByCall = false
    @Volatile private var prepStoppedByCall = false
    private var callWatch: Job? = null

    private fun pauseForCall() {
        if (!isPlaying) return
        Log.i(TAG, "call: the reading waits")
        pausedByCall = true
        resumeOnFocusGain = true
        isPlaying = false
        try {
            if (audioTrack?.state == AudioTrack.STATE_INITIALIZED) audioTrack?.pause()
        } catch (e: Exception) {
            Log.e(TAG, "Error pausing for a call", e)
        }
        notifyListenerState(false)
        updatePlaybackState(PlaybackStateCompat.STATE_PAUSED)
        updateNotification(getString(R.string.notif_paused))
    }

    /** Looks at the phone's audio mode while something is read or made (a call needs no permission to be seen there). */
    private fun watchCalls() {
        if (callWatch?.isActive == true) return
        callWatch = serviceScope.launch {
            var calm = 0
            while (isActive) {
                delay(700)
                if (com.brahmadeo.supertonic.tts.utils.BookPrep.inCall(this@PlaybackService)) {
                    calm = 0
                    if (isPlaying) pauseForCall()
                    if (preparing) { Log.i(TAG, "call: preparing stops"); prepStoppedByCall = true; stopPrepare() }
                    continue
                }
                if (pausedByCall || prepStoppedByCall) {
                    // the call is over for two seconds: go on (unless the user paused or stopped meanwhile)
                    if (++calm < 3) continue
                    if (pausedByCall) {
                        pausedByCall = false
                        if (resumeOnFocusGain && !isPlaying && isSynthesizing) { Log.i(TAG, "call over: reading on"); play() }
                    }
                    if (prepStoppedByCall) { prepStoppedByCall = false; prepareLater() }
                }
                if (!isPlaying && !isSynthesizing && !preparing && !starting) break
            }
        }
    }

    // ---- headphones ----
    // 3.5: the headphones pulled out (or the Bluetooth ones gone) — the reading pauses instead of going on
    // aloud from the phone's speaker, and does not go on by itself after a call either.
    private val noisyReceiver = object : android.content.BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action != AudioManager.ACTION_AUDIO_BECOMING_NOISY) return
            Log.i(TAG, "headphones gone: pause")
            previewJob?.cancel()
            if (isPlaying || starting) pause() else noReadingOn()
            com.brahmadeo.supertonic.tts.utils.BackgroundMusic.follow(this@PlaybackService, false)
        }
    }

    /** Waiting for a call or another app's sound to end: not any more — paused as by hand, the engine let go. */
    private fun noReadingOn() {
        if (isPlaying || !resumeOnFocusGain) return
        Log.i(TAG, "headphones gone while waiting: no reading on by itself")
        resumeOnFocusGain = false
        if (isSynthesizing) stopServicePlayback(keepCard = true)
    }

    /** During a call the system does not say "noisy": the headphones gone then must not end in reading aloud after it. */
    private val headphonesWatch = object : android.media.AudioDeviceCallback() {
        private var told = false
        override fun onAudioDevicesAdded(added: Array<out android.media.AudioDeviceInfo>?) {
            // (the first call lists what was connected long ago)
            if (!told) { told = true; return }
            if (added?.any { it.isSink && it.type in HEADPHONES } == true)
                headsetKeys.connected(android.os.SystemClock.elapsedRealtime())
        }
        override fun onAudioDevicesRemoved(removed: Array<out android.media.AudioDeviceInfo>?) {
            if (removed?.any { it.isSink && it.type in HEADPHONES } != true) return
            // (others still on the ears: the reading is heard there)
            if (audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS).none { it.type in HEADPHONES }) noReadingOn()
        }
    }

    override fun onAudioFocusChange(focusChange: Int) {
        when (focusChange) {
            // 3.6: music or a video in another app: the reading ends, but its card stays, paused — "play" on it
            // goes on from the phrase that was heard (the card used to vanish, and the book had to be opened again)
            AudioManager.AUDIOFOCUS_LOSS -> {
                val reading = isPlaying || isSynthesizing || starting
                stopServicePlayback(keepCard = reading)
                // (the book is prepared further meanwhile, as after any end of the reading)
                if (reading) prepareLater()
            }
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> {
                if (isPlaying) {
                    resumeOnFocusGain = true
                    isPlaying = false
                    try {
                        if (audioTrack?.state == AudioTrack.STATE_INITIALIZED) {
                            audioTrack?.pause()
                        }
                    } catch (e: Exception) {
                        Log.e(TAG, "Error pausing on focus loss", e)
                    }
                    notifyListenerState(false)
                    updatePlaybackState(PlaybackStateCompat.STATE_PAUSED)
                }
                watchCalls()
            }
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> {
                // a phone call that only asks to be quieter (some phones, a Bluetooth headset): reading
                // on under it — the engine taking every core — left the caller hardly hearing the user
                if (com.brahmadeo.supertonic.tts.utils.BookPrep.inCall(this)) pauseForCall()
                else try {
                    audioTrack?.setVolume(0.2f)
                } catch (_: Exception) {}
                watchCalls()
            }
            AudioManager.AUDIOFOCUS_GAIN -> {
                try {
                    audioTrack?.setVolume(1.0f)
                } catch (_: Exception) {}
                if (resumeOnFocusGain) play()
            }
        }
    }

    /**
     * One text into one audio file, phrase by phrase, straight to disk (the whole chapter in
     * memory ran out of it near the end — "export failed" at 86–88 %). The file is made in the
     * app's cache and handed to Music/[relDir] only when complete (AudioPublisher: MediaStore
     * from Android 10 on), so a file with the right name there is always whole. Returns the
     * saved file's path to show ("Music/…/name.m4a"), or null if nothing was saved.
     */
    private suspend fun exportText(text: String, lang: String, stylePath: String, speed: Float, steps: Int,
                                   relDir: String, baseName: String,
                                   tags: com.brahmadeo.supertonic.tts.utils.Mp4Tags.Tags? = null,
                                   hidden: Boolean = false,
                                   progress: suspend (Int, Int) -> Unit): String? {
        val sentences = BookSpeech.split(this@PlaybackService, textNormalizer, text, lang)
        if (sentences.isEmpty()) { Log.w(TAG, "Export: No sentences found"); return null }
        val tmpDir = File(cacheDir, "export").apply { mkdirs(); listFiles()?.forEach { it.delete() } }
        val (writer, made) = com.brahmadeo.supertonic.tts.utils.AudioFileWriter.open(File(tmpDir, "chapter.m4a"), SupertonicTTS.getAudioSampleRate())
        val prefs = getSharedPreferences("SupertonicPrefs", MODE_PRIVATE)
        val isAdvancedEnabled = prefs.getBoolean("is_advanced_normalization", false)
        // a quiet voice as loud as in the player
        val gain = VOLUME_BOOST_FACTOR * com.brahmadeo.supertonic.tts.utils.VoiceLoudness.factor(this, stylePath, stylePath)
        // and as fast as in the player
        val voiceSpeed = (speed * com.brahmadeo.supertonic.tts.utils.VoiceTempo.factor(this, stylePath, stylePath)).coerceIn(0.5f, 2.5f)
        // background music under the voice, if asked for on saving (each chapter starts it afresh, fading in)
        val music = if (com.brahmadeo.supertonic.tts.utils.BackgroundMusic.ready(this) && com.brahmadeo.supertonic.tts.utils.BackgroundMusic.exportChoice(this))
            com.brahmadeo.supertonic.tts.utils.MusicStream.open(this, SupertonicTTS.getAudioSampleRate()) else null
        // 1.85: «Звучание» — и в файле
        val color = com.brahmadeo.supertonic.tts.utils.SoundColor.stream(this, SupertonicTTS.getAudioSampleRate())
        var complete = false
        val chain = Any()
        try {
            for ((index, sentence) in sentences.withIndex()) {
                if (!currentCoroutineContext().isActive || SupertonicTTS.isCancelled()) break
                progress(index + 1, sentences.size)
                val normalizedText = textNormalizer.normalize(sentence, lang, isAdvancedEnabled)
                val audioData = SupertonicTTS.generateAudio(normalizedText, lang, stylePath, voiceSpeed, 0.0f, steps, gain, null, chain)
                if (audioData != null && audioData.isNotEmpty()) {
                    val out = color?.process(audioData) ?: audioData
                    music?.mixInto(out); writer.write(out)
                }
                else if (SupertonicTTS.isCancelled()) break
            }
            complete = currentCoroutineContext().isActive && !SupertonicTTS.isCancelled()
        } finally {
            music?.close()
            if (!complete) { writer.abort(); made.delete() }
        }
        // stopped half-way: no file (finishing an aborted WAV made an empty one that later counted as done)
        if (!complete) return null
        try {
            if (!writer.finish()) return null
            // chapter title, book, author, track number and the cover — players show them
            if (tags != null && made.extension == "m4a") com.brahmadeo.supertonic.tts.utils.Mp4Tags.write(made, tags)
            return saveOut(made, relDir, baseName + "." + made.extension, hidden)
        } finally {
            made.delete()
        }
    }

    /**
     * A chapter of the book into a file — one system with the audio made beforehand (tolyos, 4PDA):
     * a chapter prepared already is taken as it is (the voices and roles of the reading; seconds, not
     * hours); one not prepared yet is prepared first (and stays prepared — the reading plays it from
     * its file too), then saved. The reading's pace is put in when saved (prepared audio is at 1×).
     */
    /** 3.27: the book being saved (another one may be opened meanwhile). */
    @Volatile private var exportingBook: String? = null
    private suspend fun exportChapter(raw: String, lang: String, stylePath: String, speed: Float, steps: Int,
                                      relDir: String, baseName: String,
                                      tags: com.brahmadeo.supertonic.tts.utils.Mp4Tags.Tags? = null,
                                      hidden: Boolean = false,
                                      progress: suspend (Int, Int) -> Unit): String? {
        val prep = com.brahmadeo.supertonic.tts.utils.BookPrep
        val book = exportingBook
            ?: return exportText(raw, lang, stylePath, speed, steps, relDir, baseName, tags, hidden, progress)
        val scope = File(book).name
        val (text, effectiveLang, sentences) = chapterForSpeech(raw, lang, scope)
        if (sentences.isEmpty()) return null
        var index = prep.find(this, book, text, sentences.size, stylePath)
        if (index == null) {
            Log.i(TAG, "Export: voicing the chapter as the reading does (${sentences.size} phrases), it stays prepared")
            val end = prepareChapter(book, scope, text, sentences, effectiveLang, stylePath, steps, forExport = true,
                    // (one phrase the voice cannot say must not keep the whole book from being saved — 3.18)
                    mayBeSilent = SILENT_MAX) { done ->
                progress(done, sentences.size)
            }
            if (end != PrepEnd.DONE) {
                if (end == PrepEnd.FAILED_PHRASE || end == PrepEnd.FAILED_WRITE)
                    Log.e(TAG, "Export: the chapter could not be voiced whole ($end): $prepFailure")
                return null
            }
            index = prep.find(this, book, text, sentences.size, stylePath) ?: return null
        } else Log.i(TAG, "Export: the chapter is prepared already — saved from its file")
        return savePrepared(index, sentences.size, speed, relDir, baseName, tags, hidden, progress)
    }

    /** A prepared chapter into Music (or the user's folder): copied as it is, or at the reading's pace / with music. */
    private suspend fun savePrepared(index: com.brahmadeo.supertonic.tts.utils.BookPrep.Index, phrases: Int, speed: Float,
                                     relDir: String, baseName: String,
                                     tags: com.brahmadeo.supertonic.tts.utils.Mp4Tags.Tags?, hidden: Boolean,
                                     progress: suspend (Int, Int) -> Unit): String? {
        val tmpDir = File(cacheDir, "export").apply { mkdirs(); listFiles()?.forEach { it.delete() } }
        val music = if (com.brahmadeo.supertonic.tts.utils.BackgroundMusic.ready(this) && com.brahmadeo.supertonic.tts.utils.BackgroundMusic.exportChoice(this))
            com.brahmadeo.supertonic.tts.utils.MusicStream.open(this, index.pcmRate) else null
        // (a file labelled with a wrong rate is not copied as it is: made again at its real rate)
        val asIs = kotlin.math.abs(speed - 1f) < 0.01f && index.pcmRate == index.rate &&
            index.file.extension !in setOf("webm", "mp4")   // 2.08: Opus from the server goes into Music as .m4a, like the rest
        // 1.85: «Звучание» — и в файле (2.45: a chapter at 1× is no longer copied raw while a colour is on)
        val color = com.brahmadeo.supertonic.tts.utils.SoundColor.stream(this, index.pcmRate)
        if (asIs && music == null && color == null) {
            // nothing to change: the file itself (with the chapter's title, the book and the cover)
            val made = File(tmpDir, "chapter." + index.file.extension)
            index.file.copyTo(made, overwrite = true)
            progress(phrases, phrases)
            try {
                if (tags != null && made.extension == "m4a") com.brahmadeo.supertonic.tts.utils.Mp4Tags.write(made, tags)
                return saveOut(made, relDir, baseName + "." + made.extension, hidden)
            } finally { made.delete() }
        }
        val (writer, made) = com.brahmadeo.supertonic.tts.utils.AudioFileWriter.open(File(tmpDir, "chapter.m4a"), index.pcmRate)
        val reader = com.brahmadeo.supertonic.tts.utils.BookPrep.Reader(index)
        var complete = false
        try {
            var i = 0
            while (i < phrases) {
                if (!currentCoroutineContext().isActive || SupertonicTTS.isCancelled()) break
                val parts = reader.phrase(i) ?: break
                for ((_, pcm) in parts) {
                    val plain = if (asIs) pcm else SupertonicTTS.stretch(pcm, speed)
                    val audio = color?.process(plain) ?: plain
                    music?.mixInto(audio)
                    writer.write(audio)
                }
                i++
                if (i % 20 == 0 || i == phrases) progress(i, phrases)
            }
            complete = i == phrases && currentCoroutineContext().isActive && !SupertonicTTS.isCancelled()
        } finally {
            reader.close()
            music?.close()
            if (!complete) { writer.abort(); made.delete() }
        }
        if (!complete) return null
        try {
            if (!writer.finish()) return null
            if (tags != null && made.extension == "m4a") com.brahmadeo.supertonic.tts.utils.Mp4Tags.write(made, tags)
            return saveOut(made, relDir, baseName + "." + made.extension, hidden)
        } finally {
            made.delete()
        }
    }

    // ---- where saved audio goes: the user's own folder (AudioFolder), else Music/Supertonic Audio ----
    private fun ownFolder() = com.brahmadeo.supertonic.tts.utils.AudioFolder.tree(this) != null

    /** [made] saved as [name]: into the user's folder (the book's hidden one while [hidden]) or into Music/[relDir]. */
    private fun saveOut(made: File, relDir: String, name: String, hidden: Boolean): String? =
        if (ownFolder()) com.brahmadeo.supertonic.tts.utils.AudioFolder.publish(this, made, relDir.substringAfterLast('/'), name, hidden)
        else com.brahmadeo.supertonic.tts.utils.AudioPublisher.publish(this, made, relDir, name)

    private fun savedAlready(relDir: String, name: String): Boolean =
        if (ownFolder()) com.brahmadeo.supertonic.tts.utils.AudioFolder.exists(this, relDir.substringAfterLast('/'), name)
        else com.brahmadeo.supertonic.tts.utils.AudioPublisher.exists(this, relDir, name)

    /** Stops whatever is going on and takes the engine for saving; [body] runs in the background. */
    private fun runExport(body: suspend kotlinx.coroutines.CoroutineScope.() -> Pair<Boolean, String>) {
        exporting = true
        // (a chapter being opened for the reading does not begin under the saving)
        playGen.incrementAndGet()
        dropWidgetSteps()
        // a reading left on pause: its timers must not «let the engine go» in the middle of the saving
        pauseSeq++
        SupertonicTTS.onEngineWanted = null
        serviceScope.launch {
            for (j in listOf(synthesisJob, prepJob)) if (j?.isCompleted == false) {
                SupertonicTTS.setCancelled(true)
                j.cancelAndJoin()
            }
            stopPlayback(removeNotification = false)
            SupertonicTTS.setCancelled(false)
            fromFile = false
            isSynthesizing = true
            notifyListenerState(false)
            startForegroundService(getString(R.string.notif_exporting), false)
            synthesisJob = launch(Dispatchers.IO) {
                var result = false to ""
                // Huawei / Honor freeze an app that plays nothing once the screen is off
                com.brahmadeo.supertonic.tts.utils.SilentKeepAlive.start()
                try {
                    result = body()
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Throwable) {
                    Log.e(TAG, "Export failed", e)
                    if (com.brahmadeo.supertonic.tts.utils.ExportJob.runningHere)
                        com.brahmadeo.supertonic.tts.utils.BookPrep.setNote(this@PlaybackService,
                            getString(R.string.prep_save_failed, e.message ?: e.javaClass.simpleName))
                } finally {
                    // any ordinary end (done, stopped, replaced, failed): nothing to continue later;
                    // a killed process never gets here — that is what ExportJob continues
                    com.brahmadeo.supertonic.tts.utils.ExportJob.runningHere = false
                    com.brahmadeo.supertonic.tts.utils.ExportJob.finish(this@PlaybackService)
                    autoSaving = false
                    exporting = false
                    if (!preparing) com.brahmadeo.supertonic.tts.utils.BookPrep.now.value = null
                    com.brahmadeo.supertonic.tts.utils.SilentKeepAlive.stop()
                    try { if (wakeLock?.isHeld == true) wakeLock?.release() } catch (_: Exception) { }
                    withContext(Dispatchers.Main + kotlinx.coroutines.NonCancellable) {
                        isSynthesizing = false
                        stopForeground(STOP_FOREGROUND_REMOVE)
                        notifyListenerExportComplete(result.first, result.second)
                        notifyListenerState(false)
                    }
                }
            }
        }
    }

    fun exportAudio(text: String, lang: String, stylePath: String, speed: Float, steps: Int, outputFile: File) {
        runExport {
            wakeLock?.acquire(3 * 60 * 60 * 1000L)
            val relDir = com.brahmadeo.supertonic.tts.utils.AudioPublisher.relDirOf(outputFile.parentFile ?: outputFile)
            val shown = exportText(text, lang, stylePath, speed, steps, relDir, outputFile.nameWithoutExtension) { i, n ->
                withContext(Dispatchers.Main) { notifyListenerProgress(i, n) }
            }
            (shown != null) to (shown ?: outputFile.absolutePath)
        }
    }

    /** Goes on with a book's saving left by a killed process ([ExportJob]). */
    private fun resumeExport() {
        val job = com.brahmadeo.supertonic.tts.utils.ExportJob
        val pending = job.pending(this)
        if (isServiceActive()) {
            // reading or saving already (in the foreground): leave it, look in later
            if (pending != null) job.arm(this)
            return
        }
        // started with startForegroundService: in the foreground within 5 seconds, whatever follows
        try { startForegroundService(getString(R.string.notif_exporting), false) } catch (e: Exception) { Log.w(TAG, "resume fg: ${e.message}") }
        if (pending == null || job.runningHere) {
            stopForeground(STOP_FOREGROUND_REMOVE)
            return
        }
        serviceScope.launch {
            engineReady?.join()
            if (isServiceActive() || exporting) { job.arm(this@PlaybackService); return@launch }     // reading began meanwhile
            val book = com.brahmadeo.supertonic.tts.utils.BookSession.currentPath(this@PlaybackService)
            if (pending.book != null && book != pending.book) {
                // another book was opened since: its chapters are not this book's
                Log.w(TAG, "resume: the book changed, not continuing")
                job.notifyStopped(this@PlaybackService, gaveUp = true)
                job.finish(this@PlaybackService)
                stopForeground(STOP_FOREGROUND_REMOVE)
                return@launch
            }
            Log.i(TAG, "resuming the book's saving into ${pending.outputDir}")
            exportBook(pending.lang, pending.stylePath, pending.speed, pending.steps, File(pending.outputDir), -1, resumed = true, mark = pending.mark)
        }
    }

    /**
     * The book being read into its own folder ([outputDir] = Music/Supertonic Audio/<book>), a file
     * per chapter: "01 - <chapter title>.m4a" (the title from the book's contents; "Глава 5" if it
     * has none) — the number first, so players and file managers keep the order.
     * [onlyChapter] (an index in the reading order) >= 0: just that chapter, under the same name
     * (saved again — replaced). Otherwise the whole book; chapters already saved there are
     * skipped, so a stopped saving goes on where it stopped (progress: chapter x 1000 + the part
     * of it done, out of chapters x 1000).
     */
    fun exportBook(lang: String, stylePath: String, speed: Float, steps: Int, outputDir: File, onlyChapter: Int,
                   resumed: Boolean = false, mark: String? = null) {
        runExport {
            val job = com.brahmadeo.supertonic.tts.utils.ExportJob
            val prep = com.brahmadeo.supertonic.tts.utils.BookPrep
            autoSaving = mark != null
            val bookNow = com.brahmadeo.supertonic.tts.utils.BookSession.currentPath(this@PlaybackService)
            exportingBook = bookNow
            // a try is counted before it: whatever breaks it (no space, the app killed), it does not go on for ever
            if (mark != null && bookNow != null && !resumed) prep.saved(this@PlaybackService, bookNow, mark, false)
            engineReady?.join()
            if (onlyChapter < 0) {
                // written down until the saving ends; left behind only if the app is killed
                if (!resumed) job.start(this@PlaybackService, lang, stylePath, speed, steps, outputDir.absolutePath,
                    bookNow, mark)
                job.runningHere = true
                job.cancelNotification(this@PlaybackService)
                try {
                    startService(Intent(this@PlaybackService, PlaybackService::class.java).setAction(job.ACTION_STICKY))
                } catch (e: Exception) { Log.w(TAG, "sticky: ${e.message}") }
            }
            val publisher = com.brahmadeo.supertonic.tts.utils.AudioPublisher
            val relDir = publisher.relDirOf(outputDir)
            val shownDir = if (ownFolder()) com.brahmadeo.supertonic.tts.utils.AudioFolder.shown(this@PlaybackService, relDir.substringAfterLast('/'))
                else "${android.os.Environment.DIRECTORY_MUSIC}/$relDir"
            // (one of signs alone has nothing to voice)
            val chapters = com.brahmadeo.supertonic.tts.utils.BookSession.chaptersWithTitles(this@PlaybackService, bookNow)
                .filter { ch -> ch.text.any { it.isLetterOrDigit() } }
            if (chapters.isEmpty()) return@runExport false to shownDir
            val digits = maxOf(2, chapters.size.toString().length)
            // the book's title, author and cover go into every chapter file (players show the cover)
            val info = com.brahmadeo.supertonic.tts.utils.BookInfo.load(this@PlaybackService)
            fun tagsFor(k: Int) = com.brahmadeo.supertonic.tts.utils.Mp4Tags.Tags(
                title = chapters[k].title?.takeIf { it.isNotBlank() } ?: getString(R.string.outline_chapter_n, k + 1),
                album = info.title?.takeIf { it.isNotBlank() } ?: relDir.substringAfterLast('/'),
                artist = info.author, track = k + 1, tracks = chapters.size, coverJpeg = info.coverJpeg)
            fun fileName(k: Int): String {
                val c = chapters[k]
                val title = c.title?.let { publisher.safeName(it, 60) }?.takeIf { it.isNotEmpty() }
                    ?: getString(R.string.outline_chapter_n, k + 1)
                return (k + 1).toString().padStart(digits, '0') + " - " + title
            }
            if (onlyChapter >= 0) {
                val k = chapters.indexOfFirst { it.index == onlyChapter }
                if (k < 0) return@runExport false to shownDir
                val name = fileName(k)
                // (saved before: replaced by the new file once it is whole — AudioPublisher, AudioFolder)
                wakeLock?.acquire(3 * 60 * 60 * 1000L)
                val shown = exportChapter(chapters[k].text, lang, stylePath, speed, steps, relDir, name, tagsFor(k)) { s, n ->
                    withContext(Dispatchers.Main) { notifyListenerProgress(s, n) }
                }
                return@runExport (shown != null) to (shown ?: shownDir)
            }
            var saved = 0
            var all = true
            var stopped = false
            val lost = ArrayList<String>()
            for ((k, c) in chapters.withIndex()) {
                prep.now.value = getString(R.string.prep_saving, k + 1, chapters.size)
                if (!isActive || SupertonicTTS.isCancelled()) { all = false; stopped = true; break }
                val name = fileName(k)
                prepFailure = ""
                // (saved in another voice before: made again, the old file is replaced — 3.18)
                val voice = File(stylePath.substringBefore(';')).name
                if (!prep.otherVoice(this@PlaybackService, relDir, name, voice) &&
                    (savedAlready(relDir, "$name.m4a") || savedAlready(relDir, "$name.wav"))) {
                    saved++
                    continue
                }
                wakeLock?.acquire(3 * 60 * 60 * 1000L)
                // (in the user's folder: into the book's hidden folder until the whole book is there)
                val shown = exportChapter(c.text, lang, stylePath, speed, steps, relDir, name, tagsFor(k), hidden = true) { s, n ->
                    withContext(Dispatchers.Main) { notifyListenerProgress(k * 1000 + s * 1000 / maxOf(n, 1), chapters.size * 1000) }
                }
                if (shown != null) { saved++; prep.setFileVoice(this@PlaybackService, relDir, name, voice); job.chapterDone(this@PlaybackService, saved) }
                else {
                    all = false
                    if (!isActive || SupertonicTTS.isCancelled()) { stopped = true; break }
                    lost.add(getString(R.string.outline_chapter_n, k + 1) + if (prepFailure.isEmpty()) "" else ": $prepFailure")
                }
            }
            // the whole book is there: its hidden folder becomes the book's own — players see it complete
            if (all && saved > 0 && ownFolder() &&
                !com.brahmadeo.supertonic.tts.utils.AudioFolder.finish(this@PlaybackService, relDir.substringAfterLast('/'))) {
                // the chapters are whole but still in the hidden folder: not "done" — saving again finishes it
                Log.w(TAG, "Export: the book's folder could not be renamed")
                all = false
            }
            if ((resumed || mark != null) && all && saved > 0) job.notifyDone(this@PlaybackService, shownDir)
            // how it ended, in the settings (3.18)
            if (!stopped) {
                val ok = all && saved > 0
                prep.setNote(this@PlaybackService, if (ok) getString(R.string.export_job_done, shownDir)
                    else getString(R.string.prep_save_failed, lost.joinToString("; ").ifEmpty { shownDir }))
                if (mark != null && bookNow != null && ok) prep.saved(this@PlaybackService, bookNow, mark, true)
            }
            (all && saved > 0) to shownDir
        }
    }

    private fun updatePlaybackState(state: Int) {
        val playbackState = PlaybackStateCompat.Builder()
            .setActions(PlaybackStateCompat.ACTION_PLAY or PlaybackStateCompat.ACTION_PAUSE or PlaybackStateCompat.ACTION_STOP or
                PlaybackStateCompat.ACTION_PLAY_PAUSE or PlaybackStateCompat.ACTION_SKIP_TO_NEXT or PlaybackStateCompat.ACTION_SKIP_TO_PREVIOUS)
            .setState(state, PlaybackStateCompat.PLAYBACK_POSITION_UNKNOWN, 1.0f)
            .build()
        sessionState = state
        mediaSession.setPlaybackState(playbackState)
        com.brahmadeo.supertonic.tts.PlayerWidget.refresh(this)
    }

    private fun startForegroundService(status: String, showControls: Boolean) {
        val notification = buildNotification(status, showControls)
        ServiceCompat.startForeground(this, NOTIFICATION_ID, notification,
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK else 0)
    }

    // ---- synthesis speed in the notification (diagnostics, like the system engine) ----
    private var rtfOnSum = 0.0; private var rtfOnCount = 0
    private var rtfOffSum = 0.0; private var rtfOffCount = 0

    /** RTF = seconds of audio per second of synthesis; averaged separately for screen on / off. */
    private fun recordReaderRtf(audioBytes: Long, synthNanos: Long) {
        val rate = SupertonicTTS.getAudioSampleRate().coerceAtLeast(1)
        val audio = audioBytes / 2.0 / rate
        val synth = synthNanos / 1e9
        if (audio < 0.2 || synth < 0.02) return
        val rtf = audio / synth
        val screenOn = (getSystemService(POWER_SERVICE) as android.os.PowerManager).isInteractive
        if (screenOn) { rtfOnSum += rtf; rtfOnCount++ } else { rtfOffSum += rtf; rtfOffCount++ }
        fun avg(sum: Double, n: Int) = if (n == 0) "—" else String.format(java.util.Locale.US, "%.2f", sum / n)
        if ((rtfOnCount + rtfOffCount) % 3 == 0 && isPlaying) {
            try {
                updateNotification(getString(R.string.fg_speed_status, avg(rtfOnSum, rtfOnCount), avg(rtfOffSum, rtfOffCount)))
            } catch (e: Exception) { }
        }
        try {
            com.brahmadeo.supertonic.tts.utils.SmallLog.append(java.io.File(filesDir, "rtf.log"), String.format(java.util.Locale.US,
                "%tT  reader RTF %.2f (%.1f s)  screen %s  %s%n", java.util.Date(), rtf, audio, if (screenOn) "on" else "off",
                SupertonicTTS.phoneState() ?: ""))
        } catch (e: Exception) { }
    }

    private fun updateNotification(status: String) {
        val notificationManager = attributionContext.getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        notificationManager.notify(NOTIFICATION_ID, buildNotification(status, true))
    }

    private fun buildNotification(status: String, showControls: Boolean): android.app.Notification {
        val activityIntent = Intent(this, com.brahmadeo.supertonic.tts.PlaybackActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
            putExtra("is_resume", true)
            // 3.6: a tap on a paused card opens the book and waits for "play" (it began reading over the music)
            putExtra("no_autoplay", !isPlaying)
        }
        val pendingIntent = PendingIntent.getActivity(this, 0, activityIntent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        // the phrase being heard on top, the book under it (as Moon+ Reader shows it); the
        // speed diagnostics, if any, go to the small header line
        val builder = NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle(nowPhrase.ifEmpty { nowBook.ifEmpty { getString(R.string.app_name) } })
            .setContentText(if (nowPhrase.isNotEmpty()) nowBook else status)
            .setSubText(listOfNotNull(
                if (nowPhrase.isNotEmpty() && status.contains('×')) status else null,
                // 2.00: the sleep timer's minutes
                com.brahmadeo.supertonic.tts.utils.SleepTimer.left(this)?.let { m ->
                    if (m == com.brahmadeo.supertonic.tts.utils.SleepTimer.CHAPTER_END) getString(R.string.sleep_strip_chapter)
                    else getString(R.string.sleep_notif_minutes, m)
                },
                // from the prepared file, or voiced now (and why)
                if (showControls) com.brahmadeo.supertonic.tts.utils.BookPrep.source.value else null
            ).joinToString("  ·  ").ifEmpty { null })
            .setSmallIcon(R.drawable.ic_stat_tera)
            .setLargeIcon(appIcon())
            .setContentIntent(pendingIntent)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setCategory(NotificationCompat.CATEGORY_TRANSPORT)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)

        // the buttons go straight to this service (there is no media-button receiver in the app,
        // so the old MediaButtonReceiver intents did nothing)
        fun action(a: String, code: Int) = PendingIntent.getService(this, code,
            Intent(this, PlaybackService::class.java).setAction(a), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        if (showControls) {
            builder.addAction(android.R.drawable.ic_media_previous, getString(R.string.player_prev), action("TERA_PREV", 11))
            if (isPlaying) builder.addAction(android.R.drawable.ic_media_pause, getString(R.string.notif_paused), action("TERA_PAUSE", 12))
            else builder.addAction(android.R.drawable.ic_media_play, getString(R.string.notif_playing), action("TERA_PLAY", 13))
            builder.addAction(android.R.drawable.ic_media_next, getString(R.string.player_next), action("TERA_NEXT", 14))
            // 2.00: the sleep timer running — «+15 min» right here (seen in the expanded card)
            if (com.brahmadeo.supertonic.tts.utils.SleepTimer.active(this))
                builder.addAction(android.R.drawable.ic_lock_idle_alarm, getString(R.string.sleep_plus15), action("TERA_SLEEP15", 16))
            builder.setStyle(androidx.media.app.NotificationCompat.MediaStyle()
                .setMediaSession(mediaSession.sessionToken).setShowActionsInCompactView(0, 1, 2))
        } else {
            builder.addAction(android.R.drawable.ic_menu_close_clear_cancel, getString(R.string.cancel), action("STOP_PLAYBACK", 15))
            builder.setStyle(androidx.media.app.NotificationCompat.MediaStyle()
                .setMediaSession(mediaSession.sessionToken).setShowActionsInCompactView(0))
        }
        return builder.build()
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            // DEFAULT (but silent), not LOW: Huawei and others hide "silent" notifications from
            // the lock screen and the always-on display — and the reading card with them
            val channel = NotificationChannel(CHANNEL_ID, getString(R.string.notif_channel_reading), NotificationManager.IMPORTANCE_DEFAULT).apply {
                setSound(null, null)
                enableVibration(false)
                setShowBadge(false)
                lockscreenVisibility = android.app.Notification.VISIBILITY_PUBLIC
            }
            try { (attributionContext.getSystemService(NOTIFICATION_SERVICE) as NotificationManager).deleteNotificationChannel("supertonic_playback") } catch (_: Exception) {}
            val manager = attributionContext.getSystemService(NOTIFICATION_SERVICE) as NotificationManager
            manager.createNotificationChannel(channel)
        }
    }

    /** Once a minute while the service lives: the memory and what the app is doing (MemLog). */
    private fun startMemLog() {
        serviceScope.launch(Dispatchers.Default) {
            val power = getSystemService(POWER_SERVICE) as android.os.PowerManager
            while (isActive) {
                val state = buildString {
                    append(if (isPlaying) "reading" else if (isSynthesizing) "starting" else "idle")
                    if (fromFile) append(" from file")
                    if (preparing) append(", preparing")
                    if (com.brahmadeo.supertonic.tts.utils.ExportJob.runningHere) append(", saving")
                    append(if (SupertonicTTS.loaded()) ", engine" else ", no engine")
                    if (com.brahmadeo.supertonic.tts.utils.RoleModel.loaded()) append(", roles model")
                    append(if (SupertonicTTS.leanMemory) ", lean" else ", pools")
                    append(if (power.isInteractive) ", screen on" else ", screen off")
                    // what slows the phone down with the screen off (evenings, tolyos 23.11.2026):
                    // power saving, the system's deep sleep, heat, the battery
                    if (power.isPowerSaveMode) append(", power saving")
                    if (power.isDeviceIdleMode) append(", doze")
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && power.currentThermalStatus > 0)
                        append(", heat ${power.currentThermalStatus}")
                    try {
                        val bm = getSystemService(android.os.BatteryManager::class.java)
                        append(", battery ${bm?.getIntProperty(android.os.BatteryManager.BATTERY_PROPERTY_CAPACITY)}%")
                        if (bm?.isCharging == true) append(" charging")
                    } catch (_: Exception) { }
                }
                com.brahmadeo.supertonic.tts.utils.MemLog.log(state)
                delay(60_000L)
            }
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        if (self?.get() === this) self = null
        com.brahmadeo.supertonic.tts.PlayerWidget.refresh(this)
        try { unregisterReceiver(noisyReceiver) } catch (_: Exception) { }
        try { audioManager.unregisterAudioDeviceCallback(headphonesWatch) } catch (_: Exception) { }
        musicHandler.removeCallbacks(musicFollower)
        com.brahmadeo.supertonic.tts.utils.BackgroundMusic.release()
        mediaSession.release()
        // The track is let go only after the reading that writes into it has ended: released
        // here while the consumer was still inside write(WRITE_BLOCKING), the native track was
        // freed under it (SIGSEGV in AudioTrack::write, seen on a Huawei, 15.11.2026).
        // stop() lets a blocked write() return; the wait runs off the main thread.
        val track = synchronized(this) { audioTrack.also { audioTrack = null } }
        com.brahmadeo.supertonic.tts.utils.VoiceBoost.release()
        isPlaying = false
        try { track?.pause(); track?.flush(); track?.stop() } catch (_: Exception) {}
        val writer = synthesisJob
        endShakeWindow()
        try { shaker.enable(false) } catch (_: Exception) { }
        serviceScope.cancel()
        abandonAudioFocus()
        if (track != null) Thread {
            val ended = writer == null || try {
                kotlinx.coroutines.runBlocking {
                    kotlinx.coroutines.withTimeoutOrNull(5_000L) { writer.join() } != null
                }
            } catch (_: Throwable) { false }
            if (ended) {
                try { track.release() } catch (_: Exception) {}
            } else {
                // still writing: better a track left to the process's end than one freed under a write
                Log.w(TAG, "AudioTrack not released: the reading did not end in 5 s")
            }
        }.apply { name = "AudioTrackRelease"; isDaemon = true }.start()
    }
}