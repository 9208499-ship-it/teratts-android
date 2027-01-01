package com.brahmadeo.supertonic.tts

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Bundle
import android.os.Environment
import android.os.IBinder
import android.os.RemoteException
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.enableEdgeToEdge
import androidx.activity.compose.setContent
import androidx.compose.runtime.*
import com.brahmadeo.supertonic.tts.service.IPlaybackListener
import com.brahmadeo.supertonic.tts.service.IPlaybackService
import com.brahmadeo.supertonic.tts.service.PlaybackService
import com.brahmadeo.supertonic.tts.ui.PlaybackScreen
import com.brahmadeo.supertonic.tts.ui.theme.SupertonicTheme
import com.brahmadeo.supertonic.tts.utils.TextNormalizer
import com.brahmadeo.supertonic.tts.utils.BookSpeech
import com.brahmadeo.supertonic.tts.utils.DialogueAnalyzer2
import com.brahmadeo.supertonic.tts.utils.mainPhrase
import java.io.File
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.ui.unit.dp
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import androidx.core.content.edit
import kotlinx.coroutines.launch

private const val BACK_SHOWN = 20_000L

class PlaybackActivity : ComponentActivity() {
    // 1.88: the app's own language on Android 12 and older
    override fun attachBaseContext(newBase: android.content.Context) =
        super.attachBaseContext(com.brahmadeo.supertonic.tts.utils.AppLanguage.wrap(newBase))


    private var playbackService: IPlaybackService? = null
    private var isBound = false

    // Reactive State
    private val notesMode = mutableStateOf(false)
    private var sentencesState = mutableStateOf<List<String>>(emptyList())
    private var textState = mutableStateOf("")   // the chapter as it is, for the book page
    private var isBookState = mutableStateOf(false)  // the text is a chapter of the open book
    private var sleepLeftState = mutableStateOf<Int?>(null)  // sleep timer, see SleepTimer.left
    private var sleepMarkState = mutableStateOf(-1)          // 2.00: the phrase of this text where the timer was set
    private var sleepHasMark = mutableStateOf(false)

    private fun refreshSleep() {
        val st = com.brahmadeo.supertonic.tts.utils.SleepTimer
        sleepLeftState.value = st.left(this)
        val m = st.markPlace(this)
        sleepHasMark.value = m != null
        sleepMarkState.value = if (m != null && m.prefix.isNotEmpty() && currentText.trim().take(160) == m.prefix) m.index else -1
    }

    /** 2.00: back to the phrase where the sleep timer was set (another chapter of this book — it is opened). */
    private fun goToSleepMark() {
        markBack()   // 2.36
        endPeek(show = true)
        val m = com.brahmadeo.supertonic.tts.utils.SleepTimer.markPlace(this) ?: return
        val session = com.brahmadeo.supertonic.tts.utils.BookSession
        if (currentText.trim().take(160) == m.prefix) {
            val idx = m.index.coerceIn(0, (sentencesState.value.size - 1).coerceAtLeast(0))
            currentIndexState.intValue = idx
            jumpSeq.intValue++
            if (isPlayingState.value) playFromIndex(idx)
            return
        }
        if (m.path.isNotEmpty() && m.path == session.currentPath(this) && m.chapter >= 0) {
            uiScope.launch {
                val text = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                    try { session.chapterAt(this@PlaybackActivity, m.chapter) } catch (e: Exception) { null }
                }
                if (text != null) {
                    openChapterAt(text, m.offset.coerceAtLeast(0))
                    refreshSleep()
                }
            }
            return
        }
        Toast.makeText(this, getString(R.string.sleep_mark_other), Toast.LENGTH_SHORT).show()
    }

    /** The book's contents opened from the player: the chosen chapter is read here. */
    private val tocLauncher = registerForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode != RESULT_OK) return@registerForActivityResult
        val text = com.brahmadeo.supertonic.tts.utils.TextHandoff.unwrap(this, result.data?.getStringExtra(EbookOutlineActivity.EXTRA_TEXT)) ?: return@registerForActivityResult
        val atPlace = result.data?.getBooleanExtra("open_player", false) == true
        // 2.20: opened while the voice read — the chapter is only looked at (the contents did not move the book's
        // chapter; the voice may have gone on to its next one meanwhile, and that one stays)
        val bs = com.brahmadeo.supertonic.tts.utils.BookSession
        val look = result.data?.getIntExtra(EbookOutlineActivity.EXTRA_LOOK_CHAPTER, -1) ?: -1
        if (result.data?.hasExtra(EbookOutlineActivity.EXTRA_LOOK_CHAPTER) == true) {
            if (look >= 0 && voiceAlive()) {
                if (look == bs.currentIndex(this)) { endPeek(show = true); return@registerForActivityResult }
                val pr = prepared(text)
                lookAside(look, text, 0, pick = { s -> if (atPlace) PlaybackService.resumeIndex(this, pr, s, currentSpeed) ?: 0 else 0 })
                return@registerForActivityResult
            }
            // the voice stopped while the contents were open: the chapter chosen becomes the book's
            if (look >= 0) bs.currentPath(this)?.let { bs.start(this, it, look, text) }
        }
        // "continue where I stopped" in the contents: its place; a chapter: its beginning
        openChapter(text, atPlace = atPlace)
    }

    /** Search across the book: the chosen place is opened (and read from, if it was reading). */
    private val searchLauncher = registerForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode != RESULT_OK) return@registerForActivityResult
        val chapter = result.data?.getIntExtra(BookSearchActivity.EXTRA_CHAPTER, -1) ?: -1
        val offset = result.data?.getIntExtra(BookSearchActivity.EXTRA_OFFSET, 0) ?: 0
        if (chapter < 0) return@registerForActivityResult
        uiScope.launch {
            val alive = voiceAlive()
            val text = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                try {
                    // 2.19: the voice on — the chapter is only looked at, the book's (the voice's) stays
                    if (alive) com.brahmadeo.supertonic.tts.utils.BookSession.peekAt(this@PlaybackActivity, chapter)
                    else com.brahmadeo.supertonic.tts.utils.BookSession.chapterAt(this@PlaybackActivity, chapter)
                } catch (e: Exception) { null }
            }
            if (text != null) {
                // 2.18: the voice on — only the screen goes to the place found
                if (alive) {
                    val pr = prepared(text)
                    lookAside(chapter, text, -1, pick = { s ->
                        val ranges = com.brahmadeo.supertonic.tts.utils.DialogueAnalyzer2.locateRanges(pr, s)
                        s.mainPhrase(ranges.indexOfLast { it != null && it.first <= offset }.coerceAtLeast(0))
                    })
                } else openChapterAt(text, offset)
            }
        }
    }

    private fun openSearch() {
        endPeek(show = true)
        com.brahmadeo.supertonic.tts.utils.BookSession.adopt(this, currentText)
        if (com.brahmadeo.supertonic.tts.utils.BookSession.currentPath(this) == null) {
            Toast.makeText(this, getString(R.string.search_no_book), Toast.LENGTH_SHORT).show(); return
        }
        searchLauncher.launch(Intent(this, BookSearchActivity::class.java))
    }

    /** A chapter shown at a found place ([offset] in its text): that phrase lit, read from it if it was reading. */
    private fun openChapterAt(raw: String, offset: Int) {
        markBack()
        peekState.value = null
        val wasPlaying = isPlayingState.value
        val t = raw.trim()
        val prepared = if (currentLang.lowercase().startsWith("ko") || t.endsWith(" .")) t else "$t ."
        currentText = prepared
        getSharedPreferences("SupertonicPrefs", MODE_PRIVATE).edit()
            .putString("last_text", prepared)
            .putLong("last_text_time", System.currentTimeMillis().also { textLoadedAt = it }).apply()
        setupList(prepared)
        val ranges = com.brahmadeo.supertonic.tts.utils.DialogueAnalyzer2.locateRanges(prepared, sentencesState.value)
        val idx = sentencesState.value.mainPhrase(ranges.indexOfLast { it != null && it.first <= offset }.coerceAtLeast(0))
        currentIndexState.intValue = idx
        jumpSeq.intValue++
        if (wasPlaying) playFromIndex(idx)
        else try { if (playbackService?.isServiceActive == true) playbackService?.stop() } catch (_: Exception) {}
    }

    // ---- a word's stress, from a double tap on the book page ----
    private val stressWordState = mutableStateOf<Triple<List<String>, String, List<String>>?>(null)
    private var stressPaused = false     // reading was paused for the dialog: go on after it

    private fun askStress(word: String, before: List<String>, after: List<String>) {
        stressPaused = isPlayingState.value
        if (stressPaused) try { playbackService?.pause() } catch (_: Exception) {}
        stressWordState.value = Triple(before, word, after)
    }

    private fun stressDone(saved: Boolean) {
        stressWordState.value = null
        if (!stressPaused) return
        stressPaused = false
        try {
            // saved: the phrase is made again, now with the new stress; the "listen" button
            // stopped the reading — start from the phrase too; otherwise just go on
            if (!saved && playbackService?.isServiceActive == true) playbackService?.play()
            else playFromIndex(currentIndexState.intValue.coerceAtLeast(0))
        } catch (_: Exception) {}
    }

    private fun openToc() {
        endPeek(show = true)
        val path = com.brahmadeo.supertonic.tts.utils.BookSession.currentPath(this) ?: return
        tocLauncher.launch(Intent(this, EbookOutlineActivity::class.java).putExtra(EbookOutlineActivity.EXTRA_URI, path)
            // the contents themselves, even of a book that opens straight at its text (3.15)
            .putExtra(EbookOutlineActivity.EXTRA_CONTINUE, false)
            .putExtra(EbookOutlineActivity.EXTRA_LOOK, voiceAlive()))
    }

    /** Show [raw] (a chapter of the book) in the player; keep reading if it was reading. */
    private fun openChapter(raw: String, atPlace: Boolean, pick: ((String, List<String>) -> Int)? = null, play: Boolean? = null,
                            mark: Boolean = true) {
        if (mark) markBack()
        peekState.value = null
        val wasPlaying = isPlayingState.value
        val t = raw.trim()
        val prepared = if (currentLang.lowercase().startsWith("ko") || t.endsWith(" .")) t else "$t ."
        currentText = prepared
        getSharedPreferences("SupertonicPrefs", MODE_PRIVATE).edit()
            .putString("last_text", prepared)
            .putLong("last_text_time", System.currentTimeMillis().also { textLoadedAt = it }).apply()
        setupList(prepared)
        currentIndexState.intValue = if (pick != null) {
            // 2.09: a step through the chapter's edge: where in this one (reading goes on from there)
            pick(prepared, sentencesState.value).coerceIn(0, (sentencesState.value.size - 1).coerceAtLeast(0))
        } else if (atPlace) {
            PlaybackService.resumeIndex(this, prepared, sentencesState.value, currentSpeed) ?: 0
        } else 0
        jumpSeq.intValue++
        if (play ?: (wasPlaying || atPlace || pick != null)) playFromIndex(currentIndexState.intValue)
        else try { if (playbackService?.isServiceActive == true) playbackService?.stop() } catch (_: Exception) {}
    }

    // ---- 2.17: another chapter looked at by eye while the voice reads its own (as Voice Dream: the place on
    // the screen and the voice's place are apart; «К голосу» brings the screen back, «Читать отсюда» moves
    // the voice there). The book's session stays with the voice, so it goes on to its own next chapter.
    class Peek(val voiceText: String, val shown: Int, val voiceSentences: List<String> = emptyList())
    private val peekState = mutableStateOf<Peek?>(null)
    private var voiceIndex by mutableIntStateOf(0)
    private var voiceFraction = -1f
    /** 2.30: when the voice last said it stopped (a late place report right after it is not "reading"). */
    private var quietAt = 0L

    private fun voiceAlive() = isPlayingState.value || isServiceActiveState.value ||
        (try { playbackService?.isServiceActive == true } catch (_: Exception) { false })

    /** Past the last page (or ‹ › while looking): the next / previous chapter, to look at only. */
    private fun peekStep(dir: Int) {
        val bs = com.brahmadeo.supertonic.tts.utils.BookSession
        val p = peekState.value
        if (p == null && !voiceAlive()) { stepChapter(dir); return }
        // 2.27: from the chapter on the screen (the session's index could be behind it: the next chapter
        // was then the one on the screen, and nothing happened)
        val from = p?.shown ?: bs.indexOf(this, currentText) ?: bs.currentIndex(this)
        uiScope.launch {
            val got = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                try { bs.peekChapter(this@PlaybackActivity, from, dir) } catch (e: Exception) { null }
            }
            if (got == null) { Toast.makeText(this@PlaybackActivity, getString(R.string.player_no_chapter), Toast.LENGTH_SHORT).show(); return@launch }
            val t = got.second.trim()
            val prepared = if (currentLang.lowercase().startsWith("ko") || t.endsWith(" .")) t else "$t ."
            val cur = peekState.value
            val voiceText = cur?.voiceText ?: currentText
            if (cur == null) { voiceIndex = currentIndexState.intValue.coerceAtLeast(0) }
            if (prepared == voiceText) {
                if (cur != null) endPeek(show = true)
                else Toast.makeText(this@PlaybackActivity, getString(R.string.player_no_chapter), Toast.LENGTH_SHORT).show()
                return@launch
            }
            peekState.value = Peek(voiceText, got.first, cur?.voiceSentences ?: sentencesState.value)
            currentText = prepared
            setupList(prepared, adopt = false)
            currentIndexState.intValue = if (dir < 0) (sentencesState.value.size - 1).coerceAtLeast(0) else 0
        }
    }

    /** «К голосу»: the voice's chapter on the screen again, at the phrase heard ([show] false: only forgotten). */
    private fun endPeek(show: Boolean) {
        val p = peekState.value ?: return
        peekState.value = null
        if (!show) return
        currentText = p.voiceText
        setupList(p.voiceText)
        currentIndexState.intValue = voiceIndex
        spokenFractionState.floatValue = voiceFraction
        jumpSeq.intValue++
    }

    /** «Читать отсюда» in a chapter looked at: it becomes the book's chapter and the voice reads from [i]. */
    private fun readHere(i: Int) {
        markBack()
        currentIndexState.intValue = i
        playFromIndex(i)
    }

    /** The chapter before ([dir] = -1) or after (+1) the one on screen. */
    private fun stepChapter(dir: Int, pick: ((String, List<String>) -> Int)? = null) {
        com.brahmadeo.supertonic.tts.utils.BookSession.adopt(this, currentText)
        uiScope.launch {
            val text = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                try { com.brahmadeo.supertonic.tts.utils.BookSession.stepChapter(this@PlaybackActivity, dir) } catch (e: Exception) { null }
            }
            if (text == null) Toast.makeText(this@PlaybackActivity, getString(R.string.player_no_chapter), Toast.LENGTH_SHORT).show()
            else openChapter(text, atPlace = false, pick = pick)
        }
    }
    private var currentIndexState = mutableIntStateOf(-1)
    private var isPlayingState = mutableStateOf(false)
    private var isServiceActiveState = mutableStateOf(false)
    /** When this screen got its text; a newer "last_text" from the service wins on resume. */
    private var textLoadedAt = 0L
    private var isExportingState = mutableStateOf(false)
    private var exportCurrentState = mutableIntStateOf(0)
    private var exportTotalState = mutableIntStateOf(0)
    // saving the whole book (a file per chapter): progress is chapter × 1000 + the part of it
    private var exportBookState = mutableStateOf(false)
    // "this chapter or the whole book?" is being asked
    private var exportAskState = mutableStateOf(false)
    // background music on: saving asks whether to mix it into the file
    private var exportMusicState = mutableStateOf(false)
    private var musicAskState = mutableStateOf(false)

    // State persistence
    private var currentText = ""
    private var currentVoicePath = ""
    private var currentSpeed = 1.0f
    private var currentSteps = 5
    private var currentLang = "en"

    companion object {
        const val EXTRA_TEXT = "extra_text"
        const val EXTRA_VOICE_PATH = "extra_voice_path"
        const val EXTRA_SPEED = "extra_speed"
        const val EXTRA_STEPS = "extra_steps"
        const val EXTRA_LANG = "extra_lang"
    }

    /** Share of the current phrase already heard: lights the word being spoken. */
    private val spokenFractionState = mutableFloatStateOf(0f)

    private val playbackListenerStub = object : IPlaybackListener.Stub() {
        override fun onStateChanged(isPlaying: Boolean, hasContent: Boolean, isSynthesizing: Boolean) {
            runOnUiThread {
                if (!isPlaying) quietAt = android.os.SystemClock.elapsedRealtime()
                isPlayingState.value = isPlaying
                isServiceActiveState.value = isPlaying || isSynthesizing
            }
        }

        override fun onProgress(current: Int, total: Int) {
            runOnUiThread {
                if (isExportingState.value) {
                    exportCurrentState.intValue = current
                    exportTotalState.intValue = total
                } else if (PlaybackService.exporting) {
                    // a book being saved by itself or from the settings (3.18): not the reading's place
                } else if (peekState.value != null) {
                    voiceIndex = current
                    updateIndexState(current)
                } else {
                    currentIndexState.intValue = current
                    updateIndexState(current)
                    if (total > 0 && current !in 0 until total) {
                        clearState()
                    }
                }
            }
        }

        override fun onPlaybackStopped() {
            runOnUiThread {
                quietAt = android.os.SystemClock.elapsedRealtime()
                isPlayingState.value = false
                isServiceActiveState.value = false
                // the voice stopped while another chapter was looked at: the screen's chapter is the book's now
                peekState.value?.let { p -> peekState.value = null; adoptPeek(p) }
            }
        }

        override fun onSpokenPosition(index: Int, fraction: Float) {
            runOnUiThread {
                // 2.30: the place heard moves on — the voice is reading, whatever the screen thought (a lost
                // "playing" left the screen still, the place line showing, no following)
                if ((index != voiceIndex || fraction != voiceFraction) && !isPlayingState.value &&
                    android.os.SystemClock.elapsedRealtime() - quietAt > 2000) {
                    isPlayingState.value = true; isServiceActiveState.value = true
                }
                voiceIndex = index; voiceFraction = fraction
                if (peekState.value != null) return@runOnUiThread
                if (index != currentIndexState.intValue) currentIndexState.intValue = index
                spokenFractionState.floatValue = fraction
            }
        }

        override fun onTextChanged() {
            // the next chapter started by itself: show its text
            runOnUiThread {
                val newText = getSharedPreferences("SupertonicPrefs", MODE_PRIVATE).getString("last_text", "") ?: ""
                val p = peekState.value
                if (p != null && newText.isNotEmpty()) {
                    voiceIndex = 0
                    // the voice came to the chapter being looked at: they are together again
                    // (2.18: the page looked at stays; «К голосу» shows where it reads)
                    if (newText == currentText) { peekState.value = null; currentIndexState.intValue = 0 }
                    else if (newText != p.voiceText) peekState.value = Peek(newText, p.shown, splitOf(newText))
                    return@runOnUiThread
                }
                if (newText.isNotEmpty() && newText != currentText) {
                    currentText = newText
                    textLoadedAt = System.currentTimeMillis()
                    setupList(currentText)
                    currentIndexState.intValue = 0
                }
            }
        }

        override fun onExportComplete(success: Boolean, path: String) {
            runOnUiThread {
                if (!isExportingState.value) return@runOnUiThread
                isExportingState.value = false
                if (success) {
                    Toast.makeText(this@PlaybackActivity, getString(R.string.saved_to_fmt, path), Toast.LENGTH_LONG).show()
                } else {
                    Toast.makeText(this@PlaybackActivity, getString(R.string.export_failed), Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(className: ComponentName, service: IBinder) {
            playbackService = IPlaybackService.Stub.asInterface(service)
            try {
                playbackService?.setListener(playbackListenerStub)
                isBound = true

                if (intent.getBooleanExtra("is_resume", false)) {
                    // a book just opened at its place: whatever the service was playing is not it
                    val isActive = playbackService?.isServiceActive == true && !intent.getBooleanExtra("fresh", false)
                    if (isActive) {
                        val serviceIndex = playbackService?.getCurrentIndex() ?: -1
                        if (serviceIndex != -1) {
                            currentIndexState.intValue = serviceIndex
                        }
                    } else if (!intent.getBooleanExtra("no_autoplay", false)) {
                        // Not playing in service, but user wants to resume:
                        // Start playback from the saved index
                        playFromIndex(currentIndexState.intValue)
                    }
                    // opened at app launch: show the book at its place and wait for "Play"
                    restoreState()
                } else if (recreated) {
                    // the window was made anew (rotation, theme, language): what the service is doing
                    // goes on — before, the text started again and a saving to a file was stopped
                    val serviceIndex = playbackService?.getCurrentIndex() ?: -1
                    if (serviceIndex != -1) currentIndexState.intValue = serviceIndex
                } else {
                    startPlaybackFromIntent()
                }
            } catch (e: RemoteException) {
                e.printStackTrace()
            }
        }

        override fun onServiceDisconnected(arg0: ComponentName) {
            isBound = false
            playbackService = null
        }
    }

    /** Made anew by the system (not opened by the user): don't start the text again. */
    private var recreated = false

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        com.brahmadeo.supertonic.tts.utils.NoAutofill.apply(this)
        recreated = savedInstanceState != null
        // 3.8: made anew (the phone closed the app overnight): the Intent still held the chapter the book was
        // OPENED at. The voice had gone on to later chapters since — and the book went back to that old chapter,
        // from its start, and the place reached was written over. The text read last is taken instead, at its
        // place, and waits for "Play".
        if (recreated && !getSharedPreferences("SupertonicPrefs", MODE_PRIVATE).getString("last_text", "").isNullOrEmpty()) {
            intent.removeExtra(EXTRA_TEXT)
            intent.removeExtra("fresh")
            intent.putExtra("is_resume", true).putExtra("no_autoplay", true)
        }
        notesMode.value = com.brahmadeo.supertonic.tts.utils.ReadingTools.footnotes(this)

        currentText = com.brahmadeo.supertonic.tts.utils.TextHandoff.unwrap(this, intent.getStringExtra(EXTRA_TEXT)) ?: ""
        currentVoicePath = intent.getStringExtra(EXTRA_VOICE_PATH) ?: ""
        currentSpeed = intent.getFloatExtra(EXTRA_SPEED, 1.0f)
        currentSteps = intent.getIntExtra(EXTRA_STEPS, 5)
        currentLang = intent.getStringExtra(EXTRA_LANG) ?: "en"
        textLoadedAt = System.currentTimeMillis()

        if (intent.getBooleanExtra("is_resume", false) && currentText.isEmpty()) {
             val prefs = getSharedPreferences("SupertonicPrefs", MODE_PRIVATE)
             currentText = prefs.getString("last_text", "") ?: ""
             currentVoicePath = prefs.getString("last_voice_path", "") ?: ""
             currentSpeed = prefs.getFloat("last_speed", 1.0f)
             currentSteps = prefs.getInt("last_steps", 5)
             currentLang = prefs.getString("last_lang", "en") ?: "en"
             currentIndexState.intValue = prefs.getInt("last_index", 0)
             textLoadedAt = prefs.getLong("last_text_time", 0L)
        }

        setupList(currentText)
        // 2.41: a book opened: its own voice and pace (the first time — the ones set now, kept for it)
        if (intent.getBooleanExtra("fresh", false) && isBookState.value) bookVoiceOnOpen()
        // a book opened at its place: it is now "the text in the player" (the app's next
        // launch and the lock-screen Play continue it, not what was read before)
        if (intent.getBooleanExtra("fresh", false) && currentText.isNotEmpty()) {
            getSharedPreferences("SupertonicPrefs", MODE_PRIVATE).edit()
                .putString("last_text", currentText).putLong("last_text_time", textLoadedAt)
                .putString("last_voice_path", currentVoicePath).putFloat("last_speed", currentSpeed)
                .putInt("last_steps", currentSteps).putString("last_lang", currentLang).apply()
        }
        if (intent.getBooleanExtra("is_resume", false)) {
            // the place reached by the voice in this text, a minute back — shown and lit before "Play"
            com.brahmadeo.supertonic.tts.utils.BookSession.log(this, "reader opened to resume" +
                if (savedInstanceState != null) " (recreated after the app was closed by the system)" else "")
            com.brahmadeo.supertonic.tts.utils.BookSession.adopt(this, currentText)
            val at = PlaybackService.resumeIndex(this, currentText, sentencesState.value, currentSpeed)
            // (3.8: made anew with no place kept for this text: its start, not the phrase number of another book)
            if (at != null) currentIndexState.intValue = at else if (recreated) currentIndexState.intValue = 0
        }

        setContent {
            // the sleep timer's minutes left, refreshed while the screen is shown
            LaunchedEffect(Unit) {
                while (true) {
                    refreshSleep()
                    kotlinx.coroutines.delay(3000)
                }
            }
            SupertonicTheme(voiceFile = currentVoicePath) {
                com.brahmadeo.supertonic.tts.ui.UpdateDialogHost()
                com.brahmadeo.supertonic.tts.ui.CommonDictAskHost()
                // the place in the whole book: its chapters counted once (in the background), then kept
                var bookLens by remember { mutableStateOf<Map<Int, Int>?>(null) }
                var chapterIdx by remember { mutableStateOf(-1) }
                LaunchedEffect(textState.value, isBookState.value, notesMode.value) {
                    if (!isBookState.value) { bookLens = null; return@LaunchedEffect }
                    chapterIdx = peekState.value?.shown ?: com.brahmadeo.supertonic.tts.utils.BookSession.currentIndex(this@PlaybackActivity)
                    val path = com.brahmadeo.supertonic.tts.utils.BookSession.currentPath(this@PlaybackActivity) ?: return@LaunchedEffect
                    bookLens = com.brahmadeo.supertonic.tts.utils.BookProgress.lengths(this@PlaybackActivity, path)
                }
                val lens = bookLens
                PlaybackScreen(
                    chapterNumber = lens?.let { com.brahmadeo.supertonic.tts.utils.BookProgress.chapterNumber(it, chapterIdx) },
                    bookShare = lens?.let { l -> { s: Float -> com.brahmadeo.supertonic.tts.utils.BookProgress.share(l, chapterIdx, s) } },
                    // ■ stops the voice; the text stays open for reading by eye
                    onStopReading = { try { playbackService?.stop() } catch (_: Exception) { } },
                    onSettings = { startActivity(android.content.Intent(this@PlaybackActivity, LexiconActivity::class.java)) },
                    onVoiceSettings = {
                        startActivity(android.content.Intent(this@PlaybackActivity, LexiconActivity::class.java).putExtra("page", "voice"))
                    },
                    // the reading's sheet: the voice, the model, the roles — reading goes on in them
                    voiceNow = File(currentVoicePath.substringBefore(';')).name,
                    onVoicePick = { v -> useVoice(v) },
                    onEngine = { e -> useEngine(e) },
                    onPocketVariant = { v ->
                        com.brahmadeo.supertonic.tts.utils.AssetManager.chooseShtormVariant(this@PlaybackActivity, v)
                        try { startService(Intent(this@PlaybackActivity, PlaybackService::class.java).setAction("RESET_ENGINE")) } catch (_: Exception) { }
                    },
                    onFootnotes = { on -> changeFootnotes(on) },
                    onRoles = { on -> com.brahmadeo.supertonic.tts.utils.RolePrefs.setEnabled(this@PlaybackActivity, on); restartReading() },
                    onQuote = { i -> addQuote(i) },
                    onQuotes = { quotesOpenState.value = true },
                    onEyePlace = { i -> saveEyePlace(i) },
                    jumpSeq = jumpSeq.intValue,
                    sentences = sentencesState.value,
                    chapterText = currentText,
                    text = textState.value,
                    title = textState.value.lineSequence().map { it.trim() }.firstOrNull { it.isNotEmpty() }?.take(80) ?: "",
                    currentIndex = currentIndexState.intValue,
                    isPlaying = isPlayingState.value,
                    isServiceActive = isServiceActiveState.value,
                    isExporting = isExportingState.value,
                    exportCurrent = exportCurrentState.intValue,
                    exportTotal = exportTotalState.intValue,
                    exportNote = if (exportBookState.value && exportTotalState.intValue >= 1000)
                        getString(R.string.export_book_progress_pct, exportCurrentState.intValue / 1000 + 1, exportTotalState.intValue / 1000,
                            (exportCurrentState.intValue % 1000) / 10)
                        else null,
                    onBackClick = { finish() },
                    onItemClick = { index ->
                        // 2.36: a phrase far from the voice's: a jump that can be taken back
                        if (kotlin.math.abs(index - currentIndexState.intValue) > 1 || peekState.value != null) markBack()
                        playFromIndex(index)
                    },
                    onPlayPauseClick = { handlePlayPause() },
                    onStopClick = { handleStop() },
                    onExportClick = { startExport() },
                    speed = currentSpeed,
                    onSpeedChange = { v ->
                        val changed = Math.abs(v - currentSpeed) > 0.001f
                        currentSpeed = v
                        try { playbackService?.setSpeed(v) } catch (e: Exception) { }
                        getSharedPreferences("SupertonicPrefs", MODE_PRIVATE).edit()
                            .putFloat("last_speed", v).putFloat("speed", v).apply()
                        if (changed) bookVoiceKeep()
                        // what is already made (up to a minute ahead) was made at the old pace: while
                        // reading, the phrase being heard is made again at the new one, so the change
                        // is heard at once; paused — the next "play" starts afresh at the new pace
                        if (changed) try {
                            endPeek(show = true)
                            val i = currentIndexState.intValue
                            if (isPlayingState.value && i >= 0) playFromIndex(i)
                            else if (isServiceActiveState.value) restartOnPlay = true
                        } catch (_: Exception) { }
                    },
                    onSentenceLongClick = { i -> showSpeakerDialog(i) },
                    currentFraction = if (isPlayingState.value && peekState.value == null) spokenFractionState.floatValue else -1f,
                    peeking = peekState.value != null,
                    voiceLeftChars = peekState.value?.let { p -> p.voiceSentences.drop(voiceIndex).sumOf { it.length } } ?: -1,
                    voiceLeftSec = com.brahmadeo.supertonic.tts.utils.PhraseTimes.remaining.value
                        ?.takeIf { it.text == (peekState.value?.voiceText ?: currentText) }?.seconds ?: -1,
                    onUndoJump = run {
                        val b = backState.value
                        // shown 20 s after the last jump (backTick: a new jump in a run keeps it longer)
                        var live by remember(b, backTick.intValue) { mutableStateOf(b != null) }
                        LaunchedEffect(b, backTick.intValue) { if (b != null) { kotlinx.coroutines.delay(BACK_SHOWN); live = false } }
                        if (b != null && live) ({ undoJump() }) else null
                    },
                    onSkipTime = { direction ->
                        try {
                            val service = playbackService
                            if (service?.isServiceActive == true) {
                                markBack()
                                service.skipTime(direction)
                                true
                            } else false
                        } catch (_: RemoteException) { false }
                    },
                    lookSeq = lookAtState.value.first, lookAt = lookAtState.value.second,
                    voiceChapterNo = if (peekState.value != null) lens?.let { com.brahmadeo.supertonic.tts.utils.BookProgress.chapterNumber(it,
                        com.brahmadeo.supertonic.tts.utils.BookSession.currentIndex(this@PlaybackActivity))?.first } else null,
                    onPageEnd = if (isBookState.value) ({ peekStep(1) }) else null,
                    onToVoice = { endPeek(show = true) },
                    onReadHere = { i -> readHere(i) },
                    onToc = if (isBookState.value) ({ openToc() }) else null,
                    onTimeline = if (isBookState.value) ({ openTimeline() }) else null,
                    // ‹ ›: while another chapter is looked at — on looking; else the voice's chapter, as before
                    onPrevChapter = if (isBookState.value) ({ if (peekState.value != null) peekStep(-1) else stepChapter(-1) }) else null,
                    onCrossChapter = if (isBookState.value) ({ dir, pick -> endPeek(show = true); stepChapter(dir, pick) }) else null,
                    onNextChapter = if (isBookState.value) ({ if (peekState.value != null) peekStep(1) else stepChapter(1) }) else null,
                    sleepLeft = sleepLeftState.value,
                    sleepMark = sleepMarkState.value,
                    onSleepMark = if (sleepHasMark.value) ({ goToSleepMark() }) else null,
                    onWordDoubleTap = { w, b, a -> askStress(w, b, a) },
                    onSearch = if (isBookState.value) ({ openSearch() }) else null,
                    onSleepTimer = { m ->
                        com.brahmadeo.supertonic.tts.utils.SleepTimer.set(this@PlaybackActivity, m)
                        refreshSleep()
                    },
                    onCharactersClick = {
                        saveState()
                        startActivity(android.content.Intent(this@PlaybackActivity, CharactersActivity::class.java))
                    },
                    onWordsClick = if (isBookState.value) ({
                        saveState()
                        startActivity(android.content.Intent(this@PlaybackActivity, UnknownWordsActivity::class.java))
                    }) else null,
                    onPrevClick = { if (currentIndexState.intValue > 0) playFromIndex(currentIndexState.intValue - 1) },
                    onNextClick = {
                        if (currentIndexState.intValue < sentencesState.value.size - 1) playFromIndex(currentIndexState.intValue + 1)
                    },
                    onCancelExportClick = {
                        try { playbackService?.stop() } catch (e: Exception) {}
                        if (isExportingState.value) {
                            isExportingState.value = false
                            Toast.makeText(this@PlaybackActivity, "Audio saving cancelled", Toast.LENGTH_SHORT).show()
                        }
                    }
                )
                if (timelineOpen.value) com.brahmadeo.supertonic.tts.ui.BookTimelineDialog(
                    data = timelineData.value, voiceShare = timelineVoice.value,
                    onLook = { ch, f -> timelineOpen.value = false; timelineGo(ch, f, read = false) },
                    onRead = { ch, f -> timelineOpen.value = false; timelineGo(ch, f, read = true) },
                    onDismiss = { timelineOpen.value = false })
                if (quotesOpenState.value) {
                    val qBook = com.brahmadeo.supertonic.tts.utils.BookSession.scopeFor(this@PlaybackActivity, textState.value)
                    val qList = remember(quotesTick.intValue, qBook) { com.brahmadeo.supertonic.tts.utils.Quotes.of(this@PlaybackActivity, qBook) }
                    com.brahmadeo.supertonic.tts.ui.QuotesDialog(
                        quotes = qList,
                        history = remember(qBook) { com.brahmadeo.supertonic.tts.utils.ReadingTools.history(this@PlaybackActivity, qBook) },
                        onGo = { q -> openQuote(q) },
                        onShare = { q ->
                            try {
                                startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).setType("text/plain")
                                    .putExtra(Intent.EXTRA_TEXT, "«" + q.text + "»" + (if (q.chapter.isNotEmpty()) "\n— " + q.chapter else "") +
                                        (if (q.note.isNotEmpty()) "\n\nЗаметка: " + q.note else "")), null))
                            } catch (_: Exception) { }
                        },
                        onDelete = { q -> com.brahmadeo.supertonic.tts.utils.Quotes.remove(this@PlaybackActivity, q); quotesTick.intValue++ },
                        onNote = { q, t -> com.brahmadeo.supertonic.tts.utils.Quotes.setNote(this@PlaybackActivity, q, t); quotesTick.intValue++ },
                        onExport = {
                            // 2.39: the book's quotes and notes as text: to the notes app, a messenger, a file
                            val path = com.brahmadeo.supertonic.tts.utils.BookSession.currentPath(this@PlaybackActivity)
                            val title = path?.let { com.brahmadeo.supertonic.tts.utils.EbookManager.customName(this@PlaybackActivity, it) } ?: "Книга"
                            val text = com.brahmadeo.supertonic.tts.utils.Quotes.export(this@PlaybackActivity, qBook, title)
                            try {
                                startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).setType("text/plain")
                                    .putExtra(Intent.EXTRA_SUBJECT, "$title — цитаты и заметки").putExtra(Intent.EXTRA_TEXT, text), null))
                            } catch (_: Exception) { }
                        },
                        onDismiss = { quotesOpenState.value = false }
                    )
                }
                if (exportAskState.value) {
                    androidx.compose.material3.AlertDialog(
                        onDismissRequest = { exportAskState.value = false },
                        title = { androidx.compose.material3.Text(getString(R.string.export_choose_title)) },
                        text = {
                            androidx.compose.foundation.layout.Column {
                                androidx.compose.material3.Text(getString(R.string.export_choose_message))
                                androidx.compose.foundation.layout.Spacer(androidx.compose.ui.Modifier.height(12.dp))
                                // background music on: mix it into the files? (the last answer is ticked)
                                if (com.brahmadeo.supertonic.tts.utils.BackgroundMusic.ready(this@PlaybackActivity)) {
                                    androidx.compose.foundation.layout.Row(
                                        verticalAlignment = androidx.compose.ui.Alignment.CenterVertically,
                                        modifier = androidx.compose.ui.Modifier.fillMaxWidth()
                                            .clickable { exportMusicState.value = !exportMusicState.value }
                                    ) {
                                        androidx.compose.material3.Checkbox(checked = exportMusicState.value, onCheckedChange = { exportMusicState.value = it })
                                        androidx.compose.material3.Text(getString(R.string.export_with_music))
                                    }
                                }
                                androidx.compose.material3.OutlinedButton(
                                    onClick = { exportAskState.value = false; com.brahmadeo.supertonic.tts.utils.BackgroundMusic.setExportChoice(this@PlaybackActivity, exportMusicState.value); exportChapter() },
                                    modifier = androidx.compose.ui.Modifier.fillMaxWidth()
                                ) { androidx.compose.material3.Text(getString(R.string.export_this_chapter)) }
                                androidx.compose.material3.OutlinedButton(
                                    onClick = { exportAskState.value = false; com.brahmadeo.supertonic.tts.utils.BackgroundMusic.setExportChoice(this@PlaybackActivity, exportMusicState.value); exportWholeBook() },
                                    modifier = androidx.compose.ui.Modifier.fillMaxWidth()
                                ) { androidx.compose.material3.Text(getString(R.string.export_whole_book)) }
                            }
                        },
                        confirmButton = {},
                        dismissButton = {
                            androidx.compose.material3.TextButton(onClick = { exportAskState.value = false }) {
                                androidx.compose.material3.Text(getString(R.string.cancel_action))
                            }
                        }
                    )
                }
                if (musicAskState.value) {
                    androidx.compose.material3.AlertDialog(
                        onDismissRequest = { musicAskState.value = false },
                        title = { androidx.compose.material3.Text(getString(R.string.export_music_title)) },
                        text = { androidx.compose.material3.Text(getString(R.string.export_music_question)) },
                        confirmButton = {
                            androidx.compose.material3.TextButton(onClick = {
                                musicAskState.value = false; com.brahmadeo.supertonic.tts.utils.BackgroundMusic.setExportChoice(this@PlaybackActivity, true); exportChapter()
                            }) { androidx.compose.material3.Text(getString(R.string.export_music_yes)) }
                        },
                        dismissButton = {
                            androidx.compose.material3.TextButton(onClick = {
                                musicAskState.value = false; com.brahmadeo.supertonic.tts.utils.BackgroundMusic.setExportChoice(this@PlaybackActivity, false); exportChapter()
                            }) { androidx.compose.material3.Text(getString(R.string.export_music_no)) }
                        }
                    )
                }
                stressWordState.value?.let { (before, w, after) ->
                    com.brahmadeo.supertonic.tts.ui.StressDialog(
                        word = w, before = before, after = after,
                        initial = remember(w) {
                            com.brahmadeo.supertonic.tts.utils.LexiconManager.stressOf(this@PlaybackActivity, w).takeIf { it >= 0 }
                                ?: w.lowercase().indexOf('ё')
                        },
                        said = remember(w) {
                            // a pronunciation of its own (not only a stress) is shown to be edited
                            com.brahmadeo.supertonic.tts.utils.LexiconManager.let { lm ->
                                if (lm.stressOf(this@PlaybackActivity, w) >= 0) null else lm.replacementOf(this@PlaybackActivity, w)
                            }
                        },
                        meaning = remember(w) { com.brahmadeo.supertonic.tts.utils.DictStore.any(this@PlaybackActivity) },
                        onListen = { stressed ->
                            startService(Intent(this@PlaybackActivity, PlaybackService::class.java)
                                .setAction(PlaybackService.ACTION_PREVIEW)
                                .putExtra("text", stressed).putExtra("voice", currentVoicePath).putExtra("speed", currentSpeed))
                        },
                        onSave = { term, stressed ->
                            try {
                                com.brahmadeo.supertonic.tts.utils.LexiconManager.putStress(this@PlaybackActivity, term, stressed)
                            } catch (e: Exception) {
                                android.util.Log.e("Lexicon", "Could not save stress", e)
                                Toast.makeText(this@PlaybackActivity, R.string.import_error, Toast.LENGTH_LONG).show()
                                return@StressDialog
                            }
                            Toast.makeText(this@PlaybackActivity, getString(R.string.stress_saved, stressed.replace(Regex("\\+(.)"), "$1\u0301")), Toast.LENGTH_SHORT).show()
                            stressDone(saved = true)
                        },
                        onDismiss = { stressDone(saved = false) }
                    )
                }
            }
        }

        val intent = Intent(this, PlaybackService::class.java)
        bindService(intent, connection, BIND_AUTO_CREATE)
    }

    override fun onResume() {
        super.onResume()
        val prefs0 = getSharedPreferences("SupertonicPrefs", MODE_PRIVATE)
        var again = false
        // the main voice changed in Settings → «Голос и модель»: read on in it
        val chosen = prefs0.getString("selected_voice", null)
        if (!chosen.isNullOrEmpty() && currentVoicePath.isNotEmpty() && !currentVoicePath.contains(";") &&
            chosen.substringBeforeLast('.') != File(currentVoicePath).name.substringBeforeLast('.')) {
            currentVoicePath = File(File(currentVoicePath).parentFile, chosen).absolutePath
            prefs0.edit().putString("last_voice_path", currentVoicePath).apply()
            bookVoiceKeep()
            again = true
        } else if (readersLeft != null && readersLeft != readersNow()) {
            // 3.31: the narrator's voice, a role's voice… changed in the settings: read on with them (with the narrator
            // put back, the chapter goes on from its ready file, not by the voicing begun meanwhile)
            com.brahmadeo.supertonic.tts.utils.BookSession.log(this, "voices changed in the settings: the phrase begun again")
            again = true
        }
        readersLeft = null
        followService(prefs0)

        if (isBound && playbackService != null) {
            try {
                playbackService?.setListener(playbackListenerStub)
                val serviceIndex = playbackService?.getCurrentIndex() ?: -1
                if (serviceIndex != -1) {
                    if (peekState.value != null) voiceIndex = serviceIndex
                    else currentIndexState.intValue = serviceIndex
                }
            } catch (e: RemoteException) {
                e.printStackTrace()
            }
        }
        // (only now, the screen being with the voice again: another chapter looked at must not be read instead of its own)
        if (again) { endPeek(show = true); restartReading() }
        // 2.25: while the screen is shown, it checks every two seconds that it is with the voice: a new chapter
        // begun by the voice, or the reading going on, whose news the screen missed (the old chapter stayed on
        // the screen with ▶ while the voice read the next one) — caught up with
        watch?.cancel()
        watch = uiScope.launch {
            while (true) {
                kotlinx.coroutines.delay(2_000)
                val svc = playbackService ?: continue
                val active = try { svc.isServiceActive } catch (_: Exception) { continue }
                if (active && !isServiceActiveState.value) {
                    com.brahmadeo.supertonic.tts.utils.BookSession.log(this@PlaybackActivity, "screen: the voice reads — caught up")
                    isServiceActiveState.value = true; isPlayingState.value = true
                    try { svc.setListener(playbackListenerStub) } catch (_: Exception) { }
                }
                if (active) {
                    val p0 = getSharedPreferences("SupertonicPrefs", MODE_PRIVATE)
                    val voiceText = peekState.value?.voiceText ?: currentText
                    if (p0.getLong("last_text_time", 0L) > textLoadedAt && (p0.getString("last_text", "") ?: "") != voiceText) {
                        com.brahmadeo.supertonic.tts.utils.BookSession.log(this@PlaybackActivity, "screen: the voice's new chapter caught up")
                        followService(p0)
                    }
                }
            }
        }
    }

    private var watch: kotlinx.coroutines.Job? = null

    /** 3.17: a touch or a key — the screen stays on for reading by eye (see EYE_MINUTES). */
    override fun onUserInteraction() {
        super.onUserInteraction()
        com.brahmadeo.supertonic.tts.ui.BookFont.touch()
    }

    /** 3.31: who read when this screen was left (BookPrep.readers). */
    private var readersLeft: String? = null
    private fun readersNow(): String? =
        if (currentVoicePath.isEmpty()) null else try { com.brahmadeo.supertonic.tts.utils.BookPrep.readers(this, currentVoicePath) } catch (_: Exception) { null }

    override fun onPause() {
        super.onPause()
        watch?.cancel(); watch = null
        readersLeft = readersNow()
        PlayerWidget.refresh(this)     // (another book or chapter may have been opened)
    }

    /** The service moved on (the next chapter) while this screen did not hear of it: the screen follows. */
    private fun followService(prefs0: android.content.SharedPreferences) {
        val newer = prefs0.getLong("last_text_time", 0L) > textLoadedAt
        // only when the service really moved on (a newer text): a book just opened from the
        // library ("is_resume" + its own text) used to be replaced here by the old last_text
        val peek = peekState.value
        if (newer && peek != null) {
            // another chapter is looked at: the screen stays on it, only the voice's chapter is kept up to date
            val newText = prefs0.getString("last_text", "") ?: ""
            textLoadedAt = prefs0.getLong("last_text_time", 0L)
            // (2.25: the voice came to the chapter being looked at — they are together again, its phrase lit, as
            // when the screen hears of the new chapter in time; before, the light stayed off)
            if (newText.isNotEmpty() && newText == currentText) {
                peekState.value = null
                val at = try { playbackService?.getCurrentIndex() ?: -1 } catch (_: Exception) { -1 }
                voiceIndex = at.coerceAtLeast(0)
                currentIndexState.intValue = voiceIndex
                spokenFractionState.floatValue = -1f
                jumpSeq.intValue++
            } else if (newText.isNotEmpty() && newText != peek.voiceText) peekState.value = Peek(newText, peek.shown, splitOf(newText))
        } else if (newer) {
            val prefs = prefs0
            val newText = prefs.getString("last_text", "") ?: ""
            if (newText != currentText) {
                currentText = newText
                currentVoicePath = prefs.getString("last_voice_path", "") ?: ""
                currentSpeed = prefs.getFloat("last_speed", 1.0f)
                currentSteps = prefs.getInt("last_steps", 5)
                currentLang = prefs.getString("last_lang", "en") ?: "en"
                currentIndexState.intValue = prefs.getInt("last_index", 0)
                textLoadedAt = prefs.getLong("last_text_time", 0L)
                setupList(currentText)
                if (playbackService?.isServiceActive != true) {
                    com.brahmadeo.supertonic.tts.utils.BookSession.adopt(this, currentText)
                    PlaybackService.resumeIndex(this, currentText, sentencesState.value, currentSpeed)
                        ?.let { currentIndexState.intValue = it }
                }
            }
        }
    }

    private fun splitOf(text: String): List<String> {
        val peekBook = if (peekState.value != null)
            com.brahmadeo.supertonic.tts.utils.BookSession.currentPath(this)?.let { File(it).name } else null
        return BookSpeech.split(this, TextNormalizer(), text, currentLang, peekBook)
    }

    private fun changeFootnotes(on: Boolean) {
        val bs = com.brahmadeo.supertonic.tts.utils.BookSession
        endPeek(show = true)
        com.brahmadeo.supertonic.tts.utils.ReadingTools.set(this, "footnotes", on)
        notesMode.value = on
        val path = bs.currentPath(this) ?: return
        val before = currentText
        val chapter = bs.indexOf(this, before) ?: return
        val old = sentencesState.value
        uiScope.launch {
            val raw = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                val parser = com.brahmadeo.supertonic.tts.utils.EbookParser(this@PlaybackActivity)
                val pub = parser.openPublication(File(path)).getOrNull() ?: return@withContext null
                try {
                    val link = pub.readingOrder.getOrNull(chapter) ?: return@withContext null
                    parser.extractText(pub, link).getOrNull()
                } finally { pub.close() }
            }
            if (raw.isNullOrBlank() || currentText != before || bs.currentPath(this@PlaybackActivity) != path ||
                com.brahmadeo.supertonic.tts.utils.ReadingTools.footnotes(this@PlaybackActivity) != on) return@launch
            val idx = currentIndexState.intValue.coerceAtLeast(0)
            val offset = DialogueAnalyzer2.locateRanges(before, old).getOrNull(idx)?.first ?: 0
            val position = com.brahmadeo.supertonic.tts.utils.BookPositions
            val place = com.brahmadeo.supertonic.tts.utils.BookPositions.Pos(chapter, offset.toFloat() / before.length.coerceAtLeast(1), before.drop(offset).take(80))
            bs.moveTo(this@PlaybackActivity, chapter, raw)
            if (prepared(raw) == before && splitOf(before) == old) return@launch
            backState.value = null
            pendingAt = -1.0
            openChapter(raw, atPlace = false, play = isPlayingState.value, mark = false, pick = { text, phrases ->
                val at = position.offsetIn(text, place)
                DialogueAnalyzer2.locateRanges(text, phrases).indexOfFirst { it != null && it.last >= at }.coerceAtLeast(0)
            })
        }
    }

    private fun setupList(text: String, adopt: Boolean = true) {
        val sentences = splitOf(text)
        textState.value = text
        // a chapter of the open book (seen before): contents and chapter arrows are offered
        if (adopt) com.brahmadeo.supertonic.tts.utils.BookSession.adopt(this, text)
        isBookState.value = com.brahmadeo.supertonic.tts.utils.BookSession.scopeFor(this, text).isNotEmpty()
        sentencesState.value = sentences
    }

    private fun handlePlayPause() {
        try {
            if (isPlayingState.value) {
                // a real pause: the sound stops at once and goes on from the same word
                playbackService?.pause()
            } else if (isServiceActiveState.value) {
                if (restartOnPlay) { endPeek(show = true); restartOnPlay = false; playFromIndex(currentIndexState.intValue.coerceAtLeast(0)) }
                else playbackService?.play()
            } else {
                if (currentIndexState.intValue >= 0) {
                    playFromIndex(currentIndexState.intValue)
                } else {
                    startPlaybackFromIntent()
                }
            }
        } catch (e: RemoteException) {
            e.printStackTrace()
        }
    }

    private fun handleStop() {
        try {
            playbackService?.stop()
        } catch (e: RemoteException) { }
        clearState()
        finish()
    }

    private fun startPlaybackFromIntent() {
        if (currentText.isEmpty()) return
        saveState()
        try {
            // continue where this text was left off (or from the start if it is new / finished)
            playbackService?.synthesizeAndPlay(currentText, currentLang, currentVoicePath, currentSpeed, currentSteps,
                com.brahmadeo.supertonic.tts.service.PlaybackService.RESUME_INDEX)
        } catch (e: RemoteException) {
            e.printStackTrace()
        }
    }

    // ---- the reading's sheet (⚙ on the panel) and the quotes ----
    private val quotesOpenState = mutableStateOf(false)
    private val quotesTick = mutableIntStateOf(0)

    /** The reading goes on (from the phrase heard) with what was just changed; paused — the next "play" starts afresh. */
    private fun restartReading() {
        try {
            val i = currentIndexState.intValue
            if (isPlayingState.value && i >= 0) playFromIndex(i)
            // paused: stays paused with its panel; "play" starts afresh from the phrase, with the change
            else if (isServiceActiveState.value) restartOnPlay = true
        } catch (_: Exception) { }
    }

    /** Something that changes the sound was changed while paused: the next "play" makes the phrase again. */
    private var restartOnPlay = false

    /** A place chosen in this chapter (search, contents, a quote): the screen goes there. */
    private val jumpSeq = mutableIntStateOf(0)

    /** The screen's own tasks: ended with it (a dialog must not come up on a closed window). */
    private val uiScope = kotlinx.coroutines.MainScope()

    /** A voice chosen in the sheet: it becomes the main one, the reading goes on in it. */
    private fun useVoice(file: String) {
        if (com.brahmadeo.supertonic.tts.utils.ShtormVoices.isOff(this, file)) com.brahmadeo.supertonic.tts.utils.ShtormVoices.setOn(this, file, true)
        val dir = File(filesDir, "${com.brahmadeo.supertonic.tts.utils.AssetManager.MODEL_VERSION}/voice_styles")
        currentVoicePath = File(dir, file).absolutePath
        getSharedPreferences("SupertonicPrefs", MODE_PRIVATE).edit()
            .putString("selected_voice", file).putString("last_voice_path", currentVoicePath).apply()
        bookVoiceKeep()
        restartReading()
    }

    /** 2.41: the book's own voice and pace (BookVoice): brought back on opening it, the first time taken from now. */
    private fun bookVoiceOnOpen() {
        val book = com.brahmadeo.supertonic.tts.utils.BookSession.scopeFor(this, currentText)
        if (book.isEmpty()) return
        val bv = com.brahmadeo.supertonic.tts.utils.BookVoice
        val got = bv.get(this, book)
        if (got == null) { bv.save(this, book, currentVoicePath, currentSpeed); return }
        val prefs = getSharedPreferences("SupertonicPrefs", MODE_PRIVATE).edit()
        if (got.speed in 0.3f..3f && Math.abs(got.speed - currentSpeed) > 0.001f) {
            currentSpeed = got.speed
            prefs.putFloat("last_speed", got.speed).putFloat("speed", got.speed)
            com.brahmadeo.supertonic.tts.utils.BookSession.log(this, "book's own pace: ${got.speed}")
        }
        val v = got.voice
        if (v != null && !currentVoicePath.contains(';') && File(currentVoicePath).name != v) {
            val dir = File(filesDir, "${com.brahmadeo.supertonic.tts.utils.AssetManager.MODEL_VERSION}/voice_styles")
            val f = File(dir, v)
            if (f.exists() && !com.brahmadeo.supertonic.tts.utils.ShtormVoices.isOff(this, v)) {
                currentVoicePath = f.absolutePath
                prefs.putString("selected_voice", v).putString("last_voice_path", currentVoicePath)
                com.brahmadeo.supertonic.tts.utils.BookSession.log(this, "book's own voice: $v")
            }
        }
        prefs.apply()
    }

    private fun bookVoiceKeep() {
        if (!isBookState.value) return
        val book = com.brahmadeo.supertonic.tts.utils.BookSession.scopeFor(this, peekState.value?.voiceText ?: currentText)
        com.brahmadeo.supertonic.tts.utils.BookVoice.save(this, book, currentVoicePath, currentSpeed)
    }

    /** The model chosen in the sheet: the service restarts the engine and, if reading, goes on with it. */
    private fun useEngine(e: String) {
        val assets = com.brahmadeo.supertonic.tts.utils.AssetManager
        if (assets.engine(this) == e) return
        assets.setEngine(this, e)
        try { startService(Intent(this, PlaybackService::class.java).setAction("RESET_ENGINE")) } catch (_: Exception) { }
    }

    /**
     * Read by eye (no voice): the phrase at the top of the screen becomes the book's place, as the voice
     * keeps it — so going to another book and back lands where the reading stopped.
     */
    private fun saveEyePlace(i: Int) {
        val text = currentText
        val s = sentencesState.value
        if (i !in s.indices || text.isEmpty()) return
        val ctx = applicationContext
        kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Default).launch {
            try {
                val r = com.brahmadeo.supertonic.tts.utils.DialogueAnalyzer2.locateRanges(text, s).getOrNull(i) ?: return@launch
                val scope = com.brahmadeo.supertonic.tts.utils.BookSession.scopeFor(ctx, text)
                // only while this text is the session's chapter: a late save after another book was
                // opened wrote that book's chapter number into this book's place — and coming back,
                // the book began from the start
                // the place's journal: who moved it (reading by eye: a scroll, a page turned, the slider)
                com.brahmadeo.supertonic.tts.utils.BookSession.log(ctx, "place: eye → phrase ${i + 1}/${s.size} «${s[i].take(40)}»" +
                    if (scope.isNotEmpty() && com.brahmadeo.supertonic.tts.utils.BookSession.isCurrent(ctx, text)) "" else " (not the book's chapter: only this text's place)")
                if (scope.isNotEmpty() && com.brahmadeo.supertonic.tts.utils.BookSession.isCurrent(ctx, text))
                    com.brahmadeo.supertonic.tts.utils.BookPositions.save(ctx, scope,
                    com.brahmadeo.supertonic.tts.utils.BookSession.currentIndex(ctx),
                    r.first.toFloat() / text.length.coerceAtLeast(1), text.substring(r.first, minOf(text.length, r.first + 80)))
                val now = System.currentTimeMillis()
                val key = PlaybackService.positionKey(text)
                ctx.getSharedPreferences("TeraReadingPositions", MODE_PRIVATE).edit()
                    .putInt(key, i).putLong(key + "_t", now)
                    .putString("last_pos_prefix", text.trim().take(160)).putInt("last_pos_index", i)
                    .putLong("last_pos_time", now).apply()
            } catch (_: Exception) { }
        }
    }

    /**
     * 2.17: a quote is a bookmark — it opens in its own chapter, also from another one (the chapter is kept
     * with it; quotes kept before 2.17 are looked for in the book's chapters). Listening: the voice reads on
     * from it; reading by eye: it is just shown.
     */
    private fun openQuote(q: com.brahmadeo.supertonic.tts.utils.Quotes.Quote) {
        markBack()   // 2.36
        fun at(text: String, sentences: List<String>): Int =
            com.brahmadeo.supertonic.tts.utils.Quotes.Locations(text, currentLang).phrase(q, sentences)
        val bs = com.brahmadeo.supertonic.tts.utils.BookSession
        val shownCh = peekState.value?.shown ?: bs.currentIndex(this)
        val here = if (q.ch >= 0 && q.ch != shownCh) -1 else at(currentText, sentencesState.value)
        if (here >= 0) { quotesOpenState.value = false; lookAside(shownCh, null, here); return }
        uiScope.launch {
            val ch = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                if (q.ch >= 0) q.ch else {
                    var found = -1
                    try { bs.forEachChapter(this@PlaybackActivity) { i, _, text -> if (text.contains(q.text)) { found = i; false } else true } } catch (_: Exception) { }
                    found
                }
            }
            val text = if (ch < 0) null else kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                try { bs.peekAt(this@PlaybackActivity, ch) } catch (e: Exception) { null }
            }
            if (text == null) {
                Toast.makeText(this@PlaybackActivity, getString(R.string.quote_other_chapter, q.chapter), Toast.LENGTH_SHORT).show()
                return@launch
            }
            quotesOpenState.value = false
            lookAside(ch, text, -1, pick = { s -> at(prepared(text), s).coerceAtLeast(0) })
        }
    }

    private fun prepared(raw: String): String {
        val t = raw.trim()
        return if (currentLang.lowercase().startsWith("ko") || t.endsWith(" .")) t else "$t ."
    }

    /**
     * 2.18: a place chosen (search, a bookmark) — chapter [ch], phrase [i] (or [pick] from its phrases);
     * [raw] null — the chapter on the screen. While the voice is on, only the screen goes there (the voice
     * moves by «Читать отсюда»); else the chapter becomes the book's, as before.
     */
    private fun lookAside(ch: Int, raw: String?, i: Int, pick: ((List<String>) -> Int)? = null) {
        val bs = com.brahmadeo.supertonic.tts.utils.BookSession
        if (!voiceAlive()) {
            if (raw == null) { currentIndexState.intValue = i; jumpSeq.intValue++ }
            else openChapter(raw, atPlace = false, pick = { _, s -> pick?.invoke(s) ?: i }, play = false, mark = false)
            return
        }
        val voiceCh = bs.currentIndex(this)
        if (raw == null || ch == voiceCh) {
            // in the voice's chapter, or in the one looked at: the screen shows the place
            if (raw != null) endPeek(show = true)
            val idx = if (raw == null) i else (pick?.invoke(sentencesState.value) ?: i)
            lookAtState.value = (lookAtState.value.first + 1) to idx.coerceAtLeast(0)
            return
        }
        val text = prepared(raw)
        val cur = peekState.value
        if (cur == null) voiceIndex = currentIndexState.intValue.coerceAtLeast(0)
        peekState.value = Peek(cur?.voiceText ?: currentText, ch, cur?.voiceSentences ?: sentencesState.value)
        currentText = text
        setupList(text, adopt = false)
        currentIndexState.intValue = (pick?.invoke(sentencesState.value) ?: i).coerceIn(0, (sentencesState.value.size - 1).coerceAtLeast(0))
    }
    /** (seq, phrase): show the phrase without the voice going there. */
    private val lookAtState = mutableStateOf(0 to -1)

    /** ★: phrase [index] (the one being heard) to the book's quotes. */
    private fun addQuote(index: Int) {
        val phrases = sentencesState.value
        val i = phrases.mainPhrase(index)
        val s = phrases.getOrNull(i) ?: return
        val text = currentText
        val book = com.brahmadeo.supertonic.tts.utils.BookSession.scopeFor(this, text)
        val chapter = currentText.lineSequence().map { it.trim() }.firstOrNull { it.isNotEmpty() }?.take(80) ?: ""
        val ch = peekState.value?.shown ?: if (com.brahmadeo.supertonic.tts.utils.BookSession.isCurrent(this, currentText))
            com.brahmadeo.supertonic.tts.utils.BookSession.currentIndex(this) else -1
        val offset = com.brahmadeo.supertonic.tts.utils.DialogueAnalyzer2.locateRanges(text, phrases)[i]?.first ?: -1
        val added = com.brahmadeo.supertonic.tts.utils.Quotes.add(this, book, chapter, s, ch, i, offset)
        Toast.makeText(this, getString(if (added) R.string.quote_added else R.string.quote_already), Toast.LENGTH_SHORT).show()
    }

    /**
     * The chapter looked at becomes the book's — by its place in the book (2.23–2.24: by its text alone a chapter
     * never opened from the contents was not found — the session stayed with the old chapter and the reading
     * stopped at this one's end; so after «Читать отсюда», and after «Стоп» there and ▶ again).
     */
    private fun adoptPeek(p: Peek) {
        if (p.shown >= 0) com.brahmadeo.supertonic.tts.utils.BookSession.moveTo(this, p.shown, currentText)
        else com.brahmadeo.supertonic.tts.utils.BookSession.adopt(this, currentText)
    }

    // ---- 2.36: «Вернуть на прежнее место» (owner, after KOReader and Smart AudioBook Player): a jump the reader
    // made — a skip, «Читать отсюда», a phrase tapped far off, the contents, the search, a quote — is undone by
    // one tap. The place before the first of a run of jumps is kept; the button stays 20 s after the last one.
    class Back(val text: String, val index: Int, var at: Long, val seconds: Double = -1.0)
    private val backState = mutableStateOf<Back?>(null)
    private fun markBack() {
        val now = android.os.SystemClock.elapsedRealtime()
        // 2.38: any new jump forgets a second kept for «play» (it was applied to another chapter opened after)
        pendingAt = -1.0; pendingAtIndex = -1; pendingAtText = ""
        val p = peekState.value
        val text = p?.voiceText ?: currentText
        val idx = if (p != null) voiceIndex else currentIndexState.intValue
        if (text.isEmpty() || idx < 0) return
        val bs = com.brahmadeo.supertonic.tts.utils.BookSession
        val phrases = p?.voiceSentences ?: sentencesState.value
        val ch = bs.indexOf(this, text)
        if (ch != null && ch >= 0 && idx in phrases.indices) {
            com.brahmadeo.supertonic.tts.utils.ReadingTools.rememberPlace(this, bs.scopeFor(this, text),
                ch, phrases.mainPhrase(idx), phrases[phrases.mainPhrase(idx)],
                DialogueAnalyzer2.locateRanges(text, phrases).getOrNull(idx)?.first ?: -1)
        }
        backState.value?.let { b -> if (now - b.at < BACK_SHOWN) { b.at = now; backTick.intValue++; return } }
        // 2.37: the very second heard (a chapter from its file), not only the phrase
        val sec = try { playbackService?.positionSeconds ?: -1.0 } catch (_: Exception) { -1.0 }
        pendingAt = -1.0
        backState.value = Back(text, idx, now, sec)
        backTick.intValue++
    }
    /** 2.37: a place to start from at its second (undone while paused): used by the next play of [pendingAtIndex]. */
    private var pendingAt = -1.0
    private var pendingAtIndex = -1
    private var pendingAtText = ""   // 2.38: the chapter it is of: kept for that chapter only
    private val backTick = mutableIntStateOf(0)
    private fun undoJump() {
        val b = backState.value ?: return
        backState.value = null
        markBack()   // the place left now: the button takes it back again
        // 2.37: to the very second; paused (or stopped) — it stays so, and «play» starts there
        val playing = isPlayingState.value
        pendingAt = b.seconds; pendingAtIndex = b.index; pendingAtText = b.text
        val p = peekState.value
        if (p == null && b.text == currentText) {
            currentIndexState.intValue = b.index
            jumpSeq.intValue++
            if (playing) playFromIndex(b.index)
            else if (isServiceActiveState.value) restartOnPlay = true
        } else openChapter(b.text, atPlace = false, pick = { _, _ -> b.index }, play = playing, mark = false)
    }

    // ---- 2.39: the book's timeline (owner, after Libby): chapters, quotes, made audio, the voice; a place on it is
    // looked at first or read from at once ----
    private val timelineOpen = mutableStateOf(false)
    private val timelineData = mutableStateOf<com.brahmadeo.supertonic.tts.ui.TimelineData?>(null)
    private val timelineVoice = mutableStateOf<Float?>(null)

    private fun openTimeline() {
        val bs = com.brahmadeo.supertonic.tts.utils.BookSession
        val path = bs.currentPath(this) ?: return
        timelineData.value = null
        timelineVoice.value = null
        timelineOpen.value = true
        val voiceCh = bs.currentIndex(this)
        val p = peekState.value
        val vIdx = if (p != null) voiceIndex else currentIndexState.intValue.coerceAtLeast(0)
        val voicePhrases = p?.voiceSentences ?: sentencesState.value
        val voiceText = p?.voiceText ?: currentText
        val qBook = bs.scopeFor(this, p?.voiceText ?: currentText)
        uiScope.launch {
            val ctx = this@PlaybackActivity
            val got = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                try {
                    val lens = com.brahmadeo.supertonic.tts.utils.BookProgress.lengths(ctx, path) ?: return@withContext null
                    val chapters = bs.chaptersWithTitles(ctx, path)
                    val voice = com.brahmadeo.supertonic.tts.utils.BookPrep.voicePathFor(ctx, path)
                    val ready = chapters.filter { com.brahmadeo.supertonic.tts.utils.BookPrep.readySeconds(ctx, path, it.text, voice, currentLang) != null }
                        .map { it.index }.toSet()
                    val texts = chapters.associate { it.index to it.text }
                    val all = com.brahmadeo.supertonic.tts.utils.Quotes.of(ctx, qBook)
                    val locations = HashMap<Int, com.brahmadeo.supertonic.tts.utils.Quotes.Locations>()
                    val quotes = all.mapNotNull { q ->
                        val t = texts[q.ch] ?: return@mapNotNull null
                        val at = locations.getOrPut(q.ch) {
                            com.brahmadeo.supertonic.tts.utils.Quotes.Locations(prepared(t), currentLang)
                        }.offset(q)
                        if (at !in t.indices) return@mapNotNull null
                        com.brahmadeo.supertonic.tts.utils.BookProgress.share(lens, q.ch, at.toFloat() / t.length.coerceAtLeast(1))?.let { it to q.text }
                    }
                    val voiceOffset = DialogueAnalyzer2.locateRanges(voiceText, voicePhrases).getOrNull(vIdx)?.first
                    val share = if (voiceOffset != null) voiceOffset.toFloat() / voiceText.length.coerceAtLeast(1)
                        else vIdx.toFloat() / voicePhrases.size.coerceAtLeast(1)
                    com.brahmadeo.supertonic.tts.ui.TimelineData(lens, chapters.associate { it.index to (it.title ?: "") }, ready, quotes) to
                        com.brahmadeo.supertonic.tts.utils.BookProgress.share(lens, voiceCh, share)
                } catch (e: Exception) { null }
            }
            timelineVoice.value = got?.second
            timelineData.value = got?.first ?: com.brahmadeo.supertonic.tts.ui.TimelineData(emptyMap(), emptyMap(), emptySet(), emptyList())
        }
    }

    /** The phrase of [s] at [share] of its letters. */
    private fun phraseAt(s: List<String>, share: Float): Int {
        val total = s.indices.sumOf { if (it == s.mainPhrase(it)) s[it].length else 0 }.coerceAtLeast(1)
        val want = share * total
        var acc = 0
        for ((k, x) in s.withIndex()) { if (s.mainPhrase(k) == k) acc += x.length; if (acc > want) return k }
        return s.mainPhrase(s.lastIndex.coerceAtLeast(0))
    }

    /** Chapter [ch] at [share]: looked at (the voice reads on) or read from ([read]). */
    private fun timelineGo(ch: Int, share: Float, read: Boolean) {
        val bs = com.brahmadeo.supertonic.tts.utils.BookSession
        val voiceCh = bs.currentIndex(this)
        if (ch == voiceCh && peekState.value == null) {
            val idx = phraseAt(sentencesState.value, share)
            if (read) { markBack(); currentIndexState.intValue = idx; jumpSeq.intValue++; playFromIndex(idx) }
            else lookAside(ch, null, idx)
            return
        }
        uiScope.launch {
            val raw = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                try { bs.peekAt(this@PlaybackActivity, ch) } catch (e: Exception) { null }
            }
            if (raw == null) { Toast.makeText(this@PlaybackActivity, getString(R.string.player_no_chapter), Toast.LENGTH_SHORT).show(); return@launch }
            if (read) {
                markBack()
                bs.moveTo(this@PlaybackActivity, ch, prepared(raw))
                openChapter(raw, atPlace = false, pick = { _, s -> phraseAt(s, share) }, play = true, mark = false)
            } else lookAside(ch, raw, 0) { s -> phraseAt(s, share) }
        }
    }

    private fun playFromIndex(index: Int) {
        if (currentText.isEmpty()) return
        // 2.17: the voice comes to the chapter looked at — it is the book's chapter now
        peekState.value?.let { p -> peekState.value = null; adoptPeek(p) }
        restartOnPlay = false
        saveState()
        val at = if (pendingAtIndex == index && pendingAtText == currentText) pendingAt else -1.0
        pendingAt = -1.0; pendingAtIndex = -1; pendingAtText = ""
        try {
            if (at >= 0.0) playbackService?.synthesizeAndPlayAt(currentText, currentLang, currentVoicePath, currentSpeed, currentSteps, index, at)
            else playbackService?.synthesizeAndPlay(currentText, currentLang, currentVoicePath, currentSpeed, currentSteps, index)
        } catch (e: RemoteException) {
            e.printStackTrace()
        }
    }

    /** Long press on a phrase: "who says this?" — saved for the book and applied right away. */
    private fun showSpeakerDialog(index: Int) {
        val text = currentText
        val sentences = sentencesState.value
        if (index !in sentences.indices) return
        val ctx = this
        uiScope.launch {
            val scope = com.brahmadeo.supertonic.tts.utils.BookSession.scopeFor(ctx, text)
            val roster = com.brahmadeo.supertonic.tts.utils.BookRoster.cached(ctx, scope)
            val (result, line, now) = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) {
                val roleAliases = (roster?.aliases ?: emptyMap()) + com.brahmadeo.supertonic.tts.utils.CharacterVoices.aliases(ctx, scope)
                val (r0, probes) = com.brahmadeo.supertonic.tts.utils.DialogueAnalyzer2.analyzeLines(text,
                    com.brahmadeo.supertonic.tts.utils.DialogueAnalyzer2.Prior(roster?.genders ?: emptyMap(),
                        com.brahmadeo.supertonic.tts.utils.SpeakerOverrides.all(ctx, scope), roster?.aliases ?: emptyMap()))
                // with the role model's guesses, as the line is read (until 1.54 the window named the rules' speaker, not the one heard)
                val r = com.brahmadeo.supertonic.tts.utils.RoleModelGlue.improve(ctx, scope, text,
                    com.brahmadeo.supertonic.tts.utils.DialogueAnalyzer2.applyAliases(r0, roleAliases), probes, roster, roleAliases, 0) { false }
                val rg = com.brahmadeo.supertonic.tts.utils.DialogueAnalyzer2.locateRanges(text, sentences)[index]
                // the whole line (a span) this phrase belongs to
                val span = if (rg == null) null else r.spans.firstOrNull { it.start <= rg.last && it.end > rg.first &&
                    it.role != com.brahmadeo.supertonic.tts.utils.DialogueAnalyzer2.Role.NARRATOR }
                Triple(r, span?.let { text.substring(it.start, it.end) }, span?.speaker)
            }
            if (line == null) {
                android.widget.Toast.makeText(ctx, getString(R.string.speaker_no_line), android.widget.Toast.LENGTH_SHORT).show()
                return@launch
            }
            val hero = com.brahmadeo.supertonic.tts.utils.DialogueAnalyzer2.HERO
            val names = (result.characters.map { it.name } + (roster?.ranking ?: emptyList())).distinct()
            val labels = names.map { if (it == hero) getString(R.string.characters_hero) else it } +
                listOf(getString(R.string.speaker_unknown), getString(R.string.speaker_narrator))
            // the screen was closed while the chapter was being analysed: no dialog on a closed window
            if (isFinishing || isDestroyed) return@launch
            com.google.android.material.dialog.MaterialAlertDialogBuilder(ctx)
                .setTitle(getString(R.string.speaker_who) + "\n«" + line.trim().take(80) + "»\n" +
                    getString(R.string.speaker_now, when (now) { null -> getString(R.string.speaker_unknown)
                        hero -> getString(R.string.characters_hero); else -> now }))
                .setItems(labels.toTypedArray()) { _, which ->
                    val choice = when {
                        which < names.size -> names[which]
                        which == names.size -> com.brahmadeo.supertonic.tts.utils.DialogueAnalyzer2.FORCE_UNKNOWN
                        else -> com.brahmadeo.supertonic.tts.utils.DialogueAnalyzer2.FORCE_NARRATOR
                    }
                    com.brahmadeo.supertonic.tts.utils.SpeakerOverrides.set(ctx, scope, line, choice)
                    playFromIndex(index)   // apply right away
                }
                .setNegativeButton(android.R.string.cancel, null)
                .show()
        }
    }

    private fun saveState() {
        getSharedPreferences("SupertonicPrefs", MODE_PRIVATE).edit {
            putString("last_text", peekState.value?.voiceText ?: currentText)
                .putString("last_voice_path", currentVoicePath)
                .putFloat("last_speed", currentSpeed)
                .putInt("last_steps", currentSteps)
                .putString("last_lang", currentLang)
                .putBoolean("is_playing", true)
                .putLong("last_text_time", System.currentTimeMillis().also { textLoadedAt = it })
        }
    }

    private fun updateIndexState(index: Int) {
        getSharedPreferences("SupertonicPrefs", MODE_PRIVATE).edit {
            putInt("last_index", index)
        }
    }

    private fun clearState() {
        getSharedPreferences("SupertonicPrefs", MODE_PRIVATE).edit {
            putBoolean("is_playing", false)
        }
    }

    private fun restoreState() {
        try {
            if (playbackService?.isServiceActive == false) {
                 playbackListenerStub.onStateChanged(false, true, false)
            }
        } catch (e: RemoteException) { }
    }

    // Android 7–9: saving to Music needs the storage permission (asked once, at the first saving)
    private var afterWritePermission: (() -> Unit)? = null
    private val writePermissionLauncher = registerForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.RequestPermission()
    ) { granted ->
        val next = afterWritePermission
        afterWritePermission = null
        if (granted) next?.invoke()
        else Toast.makeText(this, getString(R.string.export_need_permission), Toast.LENGTH_LONG).show()
    }

    private fun askBatteryOnce() {
        if (android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.M) return
        val prefs = getSharedPreferences("SupertonicPrefs", MODE_PRIVATE)
        if (prefs.getBoolean("battery_asked", false)) return
        val pm = getSystemService(POWER_SERVICE) as android.os.PowerManager
        if (pm.isIgnoringBatteryOptimizations(packageName)) return
        prefs.edit().putBoolean("battery_asked", true).apply()
        try {
            startActivity(Intent(android.provider.Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                android.net.Uri.parse("package:$packageName")))
        } catch (_: Exception) { }
    }

    /** A chapter of a book: "this chapter or the whole book?"; any other text is saved at once. */
    private fun startExport() {
        if (currentText.isEmpty()) {
            Toast.makeText(this, "No text to save", Toast.LENGTH_SHORT).show()
            return
        }
        val go: () -> Unit = {
            val inBook = com.brahmadeo.supertonic.tts.utils.BookSession.currentPath(this) != null &&
                com.brahmadeo.supertonic.tts.utils.BookSession.matches(this, currentText)
            val music = com.brahmadeo.supertonic.tts.utils.BackgroundMusic.ready(this)
            exportMusicState.value = music && com.brahmadeo.supertonic.tts.utils.BackgroundMusic.exportChoice(this)
            when {
                inBook -> exportAskState.value = true
                music -> musicAskState.value = true
                else -> exportChapter()
            }
        }
        // saving runs for a long time with the screen off: once, ask to be let off battery
        // optimisation — Huawei, MIUI and others stop the app otherwise
        askBatteryOnce()
        val perm = android.Manifest.permission.WRITE_EXTERNAL_STORAGE
        if (android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.Q &&
            androidx.core.content.ContextCompat.checkSelfPermission(this, perm) != android.content.pm.PackageManager.PERMISSION_GRANTED) {
            afterWritePermission = go
            writePermissionLauncher.launch(perm)
        } else go()
    }

    /** Music/Supertonic Audio: only a name here — the service saves into it through MediaStore. */
    private fun audioDir(): File =
        File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MUSIC), "Supertonic Audio")

    /** The book's name, fit for a folder name; null if no book is being read. */
    private fun bookFileName(): String? = com.brahmadeo.supertonic.tts.utils.BookSession.folderName(this)

    /**
     * The text on screen to an audio file. A chapter of a book goes to the book's folder as
     * "05 - <chapter title>.m4a" (as when the whole book is saved); any other text — to
     * Music/Supertonic Audio/TeraTTS_<date>.m4a.
     */
    private fun exportChapter() {
        exportBookState.value = false
        exportCurrentState.intValue = 0
        exportTotalState.intValue = 0
        isExportingState.value = true

        val chapter = com.brahmadeo.supertonic.tts.utils.BookSession.currentIndex(this)
        val book = if (chapter >= 0 && com.brahmadeo.supertonic.tts.utils.BookSession.matches(this, currentText)) bookFileName() else null
        try {
            if (book != null) {
                playbackService?.exportBook(currentLang, currentVoicePath, currentSpeed, currentSteps,
                    File(audioDir(), book).absolutePath, chapter)
            } else {
                val timestamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
                val file = File(audioDir(), "TeraTTS_$timestamp.m4a")
                exportTotalState.intValue = sentencesState.value.size
                playbackService?.exportAudio(currentText, currentLang, currentVoicePath, currentSpeed, currentSteps, file.absolutePath)
            }
        } catch (e: RemoteException) {
            e.printStackTrace()
            isExportingState.value = false
            Toast.makeText(this, getString(R.string.export_failed), Toast.LENGTH_SHORT).show()
        }
    }

    /** Every chapter to its own file in a folder named after the book; saved chapters are skipped. */
    private fun exportWholeBook() {
        val name = bookFileName() ?: return exportChapter()
        exportBookState.value = true
        exportCurrentState.intValue = 0
        exportTotalState.intValue = 0
        isExportingState.value = true
        val dir = File(audioDir(), name)
        try {
            playbackService?.exportBook(currentLang, currentVoicePath, currentSpeed, currentSteps, dir.absolutePath, -1)
        } catch (e: RemoteException) {
            e.printStackTrace()
            isExportingState.value = false
            Toast.makeText(this, getString(R.string.export_failed), Toast.LENGTH_SHORT).show()
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        // what this screen started (a chapter being opened, a dialog being prepared) ends with it
        uiScope.coroutineContext[kotlinx.coroutines.Job]?.cancel()
        if (isBound) {
            try {
                playbackService?.removeListener(playbackListenerStub)
            } catch (e: Exception) { }
            unbindService(connection)
            isBound = false
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
    }
}
