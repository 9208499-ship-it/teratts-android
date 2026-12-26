package com.brahmadeo.supertonic.tts

import android.Manifest
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.util.Log
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.enableEdgeToEdge
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.runtime.remember
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.core.content.ContextCompat
import com.brahmadeo.supertonic.tts.service.IPlaybackListener
import com.brahmadeo.supertonic.tts.service.IPlaybackService
import com.brahmadeo.supertonic.tts.service.PlaybackService
import com.brahmadeo.supertonic.tts.ui.DownloadScreen
import com.brahmadeo.supertonic.tts.ui.MainScreen
import com.brahmadeo.supertonic.tts.ui.theme.SupertonicTheme
import com.brahmadeo.supertonic.tts.utils.AssetManager
import com.brahmadeo.supertonic.tts.utils.EbookManager
import com.brahmadeo.supertonic.tts.utils.EbookParser
import com.brahmadeo.supertonic.tts.utils.HistoryManager
import com.brahmadeo.supertonic.tts.utils.LexiconManager
import com.brahmadeo.supertonic.tts.utils.QueueManager
import com.brahmadeo.supertonic.tts.viewmodel.MainViewModel
import com.tom_roush.pdfbox.android.PDFBoxResourceLoader
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import androidx.core.content.edit

class MainActivity : ComponentActivity() {
    companion object {
        /** 1.93: TeraTTS was chosen in the settings without its files — download it */
        const val EXTRA_DOWNLOAD_TERA = "download_tera"
    }
    // 1.88: the app's own language on Android 12 and older
    override fun attachBaseContext(newBase: android.content.Context) =
        super.attachBaseContext(com.brahmadeo.supertonic.tts.utils.AppLanguage.wrap(newBase))


    private val viewModel: MainViewModel by viewModels()
    private lateinit var ebookParser: EbookParser

    // Data — the languages of the voice list
    private val languages = mapOf(
        R.string.lang_russian to "ru",
        R.string.lang_english to "en"
    )

    // Service
    private var playbackService: IPlaybackService? = null
    private var isBound = false

    private val playbackListener = object : IPlaybackListener.Stub() {
        override fun onStateChanged(isPlaying: Boolean, hasContent: Boolean, isSynthesizing: Boolean) {
            runOnUiThread {
                viewModel.miniPlayerIsPlaying.value = isPlaying
                viewModel.isSynthesizing.value = isSynthesizing
                if (hasContent || isSynthesizing) {
                    viewModel.showMiniPlayer.value = true
                    val lastText = getSharedPreferences("SupertonicPrefs", MODE_PRIVATE).getString("last_text", "")
                    if (!lastText.isNullOrEmpty()) {
                        viewModel.miniPlayerTitle.value = lastText
                    }
                } else {
                    viewModel.showMiniPlayer.value = false
                }
            }
        }
        override fun onProgress(current: Int, total: Int) { }
        override fun onPlaybackStopped() {
            runOnUiThread {
                viewModel.showMiniPlayer.value = false
                viewModel.miniPlayerIsPlaying.value = false
            }
        }
        override fun onExportComplete(success: Boolean, path: String) { }
        override fun onTextChanged() {
            // the next chapter started: the input follows, so "Synthesize" does not go back to the old one
            runOnUiThread {
                val t = getSharedPreferences("SupertonicPrefs", MODE_PRIVATE).getString("last_text", "") ?: ""
                if (t.isNotEmpty()) viewModel.inputText.value = t
            }
        }
        override fun onSpokenPosition(index: Int, fraction: Float) { }
    }

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(className: ComponentName, service: IBinder) {
            playbackService = IPlaybackService.Stub.asInterface(service)
            isBound = true
            try {
                playbackService?.setListener(playbackListener)
                checkResumeState()
            } catch (e: Exception) { e.printStackTrace() }
        }

        override fun onServiceDisconnected(arg0: ComponentName) {
            isBound = false
            playbackService = null
        }
    }

    private val requestPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { }

    private val ebookLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        uri?.let {
            // copying and converting a book takes seconds: not on the screen's thread (it froze the app)
            Toast.makeText(this, getString(R.string.book_opening), Toast.LENGTH_SHORT).show()
            uiScope.launch {
                val localPath = withContext(Dispatchers.IO) { try { EbookManager.importBook(this@MainActivity, it) } catch (e: Exception) { null } }
                if (localPath != null) {
                    val intent = Intent(this@MainActivity, EbookOutlineActivity::class.java).apply {
                        putExtra(EbookOutlineActivity.EXTRA_URI, localPath)
                    }
                    ebookOutlineLauncher.launch(intent)
                } else {
                    Toast.makeText(this@MainActivity, getString(R.string.book_open_failed), Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    private val ebookOutlineLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        Log.d("MainActivity", "ebookOutlineLauncher result: ${result.resultCode}")
        if (result.resultCode != RESULT_OK) {
            // "Back" in the library that is the home screen: leave the app; «Вставить текст»: stay here
            if (result.data?.getBooleanExtra(EbookLibraryActivity.EXTRA_EXIT, false) == true) finish()
            else {
                // «Вставить текст»: an empty field for the user's own text (not the chapter being read)
                libraryIsHome = false
                libraryBehind.value = true
                viewModel.inputText.value = ""
            }
        }
        if (result.resultCode == RESULT_OK) {
            val text = com.brahmadeo.supertonic.tts.utils.TextHandoff.unwrap(this, result.data?.getStringExtra(EbookOutlineActivity.EXTRA_TEXT))
            Log.d("MainActivity", "Received text length: ${text?.length ?: 0}")
            if (!text.isNullOrEmpty()) {
                // the book opens over the library again: "Back" from it returns to the books
                if (libraryIsHome) openLibraryHome()
                // Reset state before loading new ebook text
                viewModel.inputText.value = ""
                val stopIntent = Intent(this, PlaybackService::class.java).apply { action = "STOP_PLAYBACK" }
                startService(stopIntent)
                
                viewModel.inputText.value = prepareTextForTts(text, viewModel.currentLang.value)
                // "Continue where I stopped" in the outline: start reading at once (it resumes at the place)
                val autoPlay = result.data?.getBooleanExtra("auto_play", false) == true
                // the library is the home screen: a chapter chosen in the contents opens in the reader
                // (the text screen under the library is not seen — the chapter used to wait there)
                if (result.data?.getBooleanExtra("open_player", false) == true || libraryIsHome) openPlayerAtPlace(viewModel.inputText.value, autoPlay)
                else if (autoPlay) generateAndPlay(viewModel.inputText.value)
            } else {
                Log.e("MainActivity", "Received empty or null text from ebook activity")
            }
        }
    }

    private fun prepareTextForTts(text: String?, lang: String): String {
        if (text.isNullOrEmpty()) return ""
        val trimmed = text.trim()
        
        // Append " ." to prevent diffusion model from cutting off abruptly at the end
        // RESTRICTED for Korean
        if (lang.lowercase().startsWith("ko")) {
            return trimmed
        }
        
        return if (trimmed.endsWith(" .")) trimmed else "$trimmed ."
    }

    private val historyLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == RESULT_OK) {
            val selectedText = com.brahmadeo.supertonic.tts.utils.TextHandoff.unwrap(this, result.data?.getStringExtra("selected_text"))
            if (!selectedText.isNullOrEmpty()) {
                viewModel.inputText.value = selectedText
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        com.brahmadeo.supertonic.tts.utils.NoAutofill.apply(this)
        com.brahmadeo.supertonic.tts.utils.CrashReport.install(this)
        PDFBoxResourceLoader.init(this)

        loadPreferences()

        val bindIntent = Intent(this, PlaybackService::class.java)
        bindService(bindIntent, connection, BIND_AUTO_CREATE)

        ebookParser = EbookParser(this)
        LexiconManager.load(this)
        com.brahmadeo.supertonic.tts.utils.AccentDictionaryManager.load(this)
        QueueManager.initialize(this)

        // the job that makes the open book's audio beforehand (if it is on)
        com.brahmadeo.supertonic.tts.utils.BookPrep.schedule(this)

        // Wipe v1/v2 leftovers from prior versions of the app so we don't waste storage.
        AssetManager.cleanupOldVersions(this)

        viewModel.isDownloading.value = false
        // The two short recordings are bundled. Wait for a choice before
        // downloading a voice pack or opening an incoming book or shared link.
        if (AssetManager.isReady(this)) {
            checkNotificationPermission()
            initializeEngine()
            // the screen made anew (turned, brought back by the system): the file sent was opened already
            if (savedInstanceState == null || intent?.action != Intent.ACTION_VIEW) handleIntent(intent)
        } else {
            deferredIntent = intent
            choosingVoice.value = true
        }

        // once a day: is a newer TeraTTS out on GitHub (offered on whatever screen is open)
        if (savedInstanceState == null) uiScope.launch { com.brahmadeo.supertonic.tts.utils.Updater.checkAtStart(applicationContext) }
        // (1.78) народный словарь: скачать свежий (раз в сутки), отправить свои новые ударения (если делиться)
        if (savedInstanceState == null) uiScope.launch(Dispatchers.IO) {
            try { com.brahmadeo.supertonic.tts.utils.CommonDictionary.sync(applicationContext) } catch (e: Exception) { }
        }
        // the prepared audio of deleted books (and, if turned on, of books read) is let go
        if (savedInstanceState == null) uiScope.launch(Dispatchers.IO) {
            try { com.brahmadeo.supertonic.tts.utils.BookPrep.cleanUp(applicationContext) } catch (e: Exception) { }
        }
        // 2.07: the server voicing left unfinished when the app was closed goes on
        if (savedInstanceState == null) try { com.brahmadeo.supertonic.tts.utils.RemotePrep.resume(applicationContext) } catch (e: Exception) { }

        // As in Moon+ Reader: launching the app opens the last book at its place (paused), with the
        // library under it — "Back" from the book leads to the books, not to this text screen
        // (it is «Вставить текст» in the library now)
        if (savedInstanceState == null && intent?.action == Intent.ACTION_MAIN && AssetManager.isReady(this)) {
            openLibraryHome()
            val sp = getSharedPreferences("SupertonicPrefs", MODE_PRIVATE)
            // (or the library alone, if so chosen: «Открывать с библиотеки»)
            if (!sp.getBoolean("start_in_library", false) && !sp.getString("last_text", "").isNullOrEmpty()) {
                startActivity(Intent(this, PlaybackActivity::class.java)
                    .putExtra("is_resume", true)
                    .putExtra("no_autoplay", true))
            }
        }

        setContent {
            SupertonicTheme(voiceFile = viewModel.selectedVoiceFile.value) {
                if (choosingVoice.value) {
                    com.brahmadeo.supertonic.tts.ui.FirstVoiceScreen(
                        lifecycle = lifecycle,
                        onTera = { choosePack(false) },
                        onVanya = { choosePack(true) }
                    )
                } else if (viewModel.isDownloading.value) {
                    DownloadScreen(
                        small = vanyaInstead.value,
                        onChooseAgain = {
                            cancelPack()
                            viewModel.isDownloading.value = false
                            choosingVoice.value = true
                        },
                        status = viewModel.downloadStatus.value,
                        progress = viewModel.downloadProgress.floatValue,
                        error = viewModel.downloadError.value,
                        onRetry = { if (vanyaInstead.value) startVanyaInstead() else startDownload() },
                        onVanya = if (vanyaInstead.value) null else ({ startVanyaInstead() })
                    )
                } else {
                    if (viewModel.showQueueDialog.value) {
                        androidx.compose.material3.AlertDialog(
                            onDismissRequest = { viewModel.showQueueDialog.value = false },
                            title = { Text(getString(R.string.playback_active_title)) },
                            text = { Text(getString(R.string.playback_active_message)) },
                            confirmButton = {
                                TextButton(onClick = {
                                    addToQueue(viewModel.queueDialogText)
                                    viewModel.showQueueDialog.value = false
                                }) { Text(getString(R.string.add_to_queue)) }
                            },
                            dismissButton = {
                                TextButton(onClick = {
                                    playNow(viewModel.queueDialogText)
                                    viewModel.showQueueDialog.value = false
                                }) { Text(getString(R.string.play_now)) }
                            }
                        )
                    }

                    if (viewModel.showModelDeleteDialog.value) {
                        androidx.compose.material3.AlertDialog(
                            onDismissRequest = { viewModel.showModelDeleteDialog.value = false },
                            title = { Text(getString(R.string.model_delete_title)) },
                            text = { Text(getString(R.string.model_delete_message)) },
                            confirmButton = {
                                TextButton(
                                    onClick = {
                                        AssetManager.delete(this@MainActivity)
                                        viewModel.showModelDeleteDialog.value = false
                                        Toast.makeText(this@MainActivity, getString(R.string.model_deleted_msg), Toast.LENGTH_SHORT).show()
                                        choosingVoice.value = true
                                    },
                                    colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error)
                                ) { Text(getString(R.string.delete)) }
                            },
                            dismissButton = {
                                TextButton(onClick = { viewModel.showModelDeleteDialog.value = false }) { Text(getString(R.string.cancel)) }
                            }
                        )
                    }

                    // Get localized placeholder and languages
                    val placeholder = remember(viewModel.currentLang.value) {
                        getLocalizedResource(this@MainActivity, viewModel.currentLang.value, R.string.default_input_text)
                    }
                    val localizedLanguages = remember(viewModel.currentLang.value) {
                        languages.mapKeys { getLocalizedResource(this@MainActivity, viewModel.currentLang.value, it.key) }
                    }

                    // came from the library («Вставить текст»): system "Back" returns to the books, not out of the app
                    androidx.activity.compose.BackHandler(enabled = libraryBehind.value) { openLibraryHome() }
                    MainScreen(
                        onLibraryClick = if (AssetManager.isReady(this@MainActivity)) ({ openLibraryHome() }) else null,
                        inputText = viewModel.inputText.value,
                        onInputTextChange = { 
                            val before = viewModel.inputText.value
                            viewModel.inputText.value = it
                            saveStringPref("last_text", it)
                            // a link pasted into the box (not typed letter by letter): the page's text instead
                            if (it.length - before.length >= 10) com.brahmadeo.supertonic.tts.utils.WebPage.linkIn(it)?.let { url ->
                                if (com.brahmadeo.supertonic.tts.utils.WebPage.linkIn(before) == null) loadWebPage(url, play = false)
                            }
                        },
                        placeholderText = placeholder,
                        isInitializing = viewModel.isInitializing.value,
                        isSynthesizing = viewModel.isSynthesizing.value,
                        onSynthesizeClick = {
                            val textToPlay = viewModel.inputText.value.ifEmpty { placeholder }
                            val url = com.brahmadeo.supertonic.tts.utils.WebPage.linkIn(textToPlay)
                            if (url != null) loadWebPage(url, play = true) else generateAndPlay(textToPlay)
                        },

                        languages = localizedLanguages,
                        currentLangCode = viewModel.currentLang.value,
                        onLangChange = {
                            viewModel.currentLang.value = it
                            saveStringPref("selected_lang", it)
                            val resetIntent = Intent(this, PlaybackService::class.java).apply { action = "RESET_ENGINE" }
                            startService(resetIntent)
                        },

                        voices = viewModel.voiceFiles,
                        selectedVoiceFile = viewModel.selectedVoiceFile.value,
                        onVoiceChange = {
                            if (viewModel.selectedVoiceFile.value != it) {
                                viewModel.selectedVoiceFile.value = it
                                saveStringPref("selected_voice", it)
                                // no engine reload: the voice goes with every phrase, the models stay the same
                            }
                        },

                        isMixingEnabled = viewModel.isMixingEnabled.value,
                        onMixingEnabledChange = { 
                            viewModel.isMixingEnabled.value = it
                            getSharedPreferences("SupertonicPrefs", MODE_PRIVATE).edit {
                                putBoolean(
                                    "is_mixing_enabled",
                                    it
                                )
                            }
                        },
                        selectedVoiceFile2 = viewModel.selectedVoiceFile2.value,
                        onVoice2Change = {
                            viewModel.selectedVoiceFile2.value = it
                            saveStringPref("selected_voice_2", it)
                        },
                        mixAlpha = viewModel.mixAlpha.floatValue,
                        onMixAlphaChange = { 
                            viewModel.mixAlpha.floatValue = it
                            getSharedPreferences("SupertonicPrefs", MODE_PRIVATE).edit {
                                putFloat(
                                    "mix_alpha",
                                    it
                                )
                            }
                        },

                        onStopClick = { try { playbackService?.stop() } catch (e: Exception) { } },
                        speed = viewModel.currentSpeed.floatValue,
                        onSpeedChange = { viewModel.currentSpeed.floatValue = it },
                        steps = viewModel.currentSteps.intValue,
                        onStepsChange = {
                            viewModel.currentSteps.intValue = it
                            getSharedPreferences("SupertonicPrefs", MODE_PRIVATE).edit {
                                putInt(
                                    "diffusion_steps",
                                    it
                                )
                            }
                        },

                        isAdvancedNormalizationEnabled = viewModel.isAdvancedNormalizationEnabled.value,
                        onAdvancedNormalizationEnabledChange = {
                            viewModel.isAdvancedNormalizationEnabled.value = it
                            getSharedPreferences("SupertonicPrefs", MODE_PRIVATE).edit {
                                putBoolean(
                                    "is_advanced_normalization",
                                    it
                                )
                            }
                        },

                        onResetClick = {
                            viewModel.inputText.value = ""
                            val stopIntent = Intent(this, PlaybackService::class.java).apply { action = "STOP_PLAYBACK" }
                            startService(stopIntent)
                        },
                        onSavedAudioClick = { startActivity(Intent(this, SavedAudioActivity::class.java)) },
                        onHistoryClick = { historyLauncher.launch(Intent(this, HistoryActivity::class.java)) },
                        onQueueClick = { startActivity(Intent(this, QueueActivity::class.java)) },
                        onLexiconClick = { startActivity(Intent(this, LexiconActivity::class.java)) },
                        // ✕ in the voice list: an imported voice is deleted, a bundled one hidden
                        hiddenVoiceCount = com.brahmadeo.supertonic.tts.utils.RolePrefs.hiddenVoices(this).size,
                        onVoiceDelete = { file ->
                            com.brahmadeo.supertonic.tts.utils.RolePrefs.removeVoice(this, file)
                            setupVoicesMap(viewModel.currentLang.value)
                        },
                        onRestoreVoices = {
                            com.brahmadeo.supertonic.tts.utils.RolePrefs.restoreVoices(this)
                            setupVoicesMap(viewModel.currentLang.value)
                        },
                        onTtsSettingsClick = { openSystemTtsSettings() },
                        onDeleteModelClick = { viewModel.showModelDeleteDialog.value = true },
                        onOpenEbookClick = {
                            try {
                                if (EbookManager.getRecentBooks(this).isEmpty()) {
                                    ebookLauncher.launch(arrayOf("*/*"))
                                } else {
                                    openLibraryHome()
                                }
                            } catch (e: Exception) {
                                Log.e("MainActivity", "Failed to open ebook library", e)
                                ebookLauncher.launch(arrayOf("*/*"))
                            }
                        },

                        canResume = viewModel.canResume.value,
                        onResumeClick = {
                            val intent = Intent(this, PlaybackActivity::class.java)
                            intent.putExtra("is_resume", true)
                            intent.flags = Intent.FLAG_ACTIVITY_REORDER_TO_FRONT
                            startActivity(intent)
                        },

                        showMiniPlayer = viewModel.showMiniPlayer.value,
                        miniPlayerTitle = viewModel.miniPlayerTitle.value,
                        miniPlayerIsPlaying = viewModel.miniPlayerIsPlaying.value,
                        onMiniPlayerClick = {
                            val intent = Intent(this, PlaybackActivity::class.java)
                            intent.putExtra("is_resume", true)
                            intent.flags = Intent.FLAG_ACTIVITY_REORDER_TO_FRONT
                            startActivity(intent)
                        },
                        onMiniPlayerPlayPauseClick = {
                             if (playbackService?.isServiceActive == true) {
                                try {
                                    if (viewModel.miniPlayerIsPlaying.value) playbackService?.pause() else playbackService?.play()
                                } catch (e: Exception) { e.printStackTrace() }
                            }
                        }
                    )
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        // the main voice may have been chosen in Settings → «Голос и модель»
        getSharedPreferences("SupertonicPrefs", MODE_PRIVATE).getString("selected_voice", null)
            ?.takeIf { it.isNotEmpty() }?.let { viewModel.selectedVoiceFile.value = it }
        checkResumeState()
        startKeepAlive()
        // a voice imported in the settings shows up in the list at once
        setupVoicesMap(viewModel.currentLang.value)
        if (!offerCrashReport()) offerAccentDictionary()
        // a book's saving cut short by the system (the app killed): go on with it
        com.brahmadeo.supertonic.tts.utils.ExportJob.revive(this, byUser = true)
    }

    /** After a crash (here or while another reader used the engine): offer to send the report. */
    private fun offerCrashReport(): Boolean {
        val report = com.brahmadeo.supertonic.tts.utils.CrashReport.pending(this) ?: return false
        com.google.android.material.dialog.MaterialAlertDialogBuilder(this)
            .setTitle(R.string.crash_title)
            .setMessage(R.string.crash_msg)
            .setPositiveButton(R.string.crash_send) { _, _ ->
                com.brahmadeo.supertonic.tts.utils.CrashReport.share(this, report)
            }
            .setNegativeButton(R.string.dict_offer_later, null)
            .show()
        return true
    }

    /**
     * While the Silero dictionary is not installed (none, or an old one — which is no longer
     * used): offer it, once a day. It used to be offered once, and after "later" a phone kept
     * reading with wrong stresses for good.
     */
    private fun offerAccentDictionary() {
        val prefs = getSharedPreferences("SupertonicPrefs", MODE_PRIVATE)
        if (!com.brahmadeo.supertonic.tts.utils.AssetManager.isReady(this)) return
        val adm = com.brahmadeo.supertonic.tts.utils.AccentDictionaryManager
        if (adm.isSilero(this)) return
        val other = adm.isInstalled(this)
        val now = System.currentTimeMillis()
        if (now - prefs.getLong("dict_offer_last", 0L) < 20 * 60 * 60 * 1000L) return
        prefs.edit().putLong("dict_offer_last", now).apply()
        com.google.android.material.dialog.MaterialAlertDialogBuilder(this)
            .setTitle(if (other) R.string.dict_switch_title else R.string.dict_offer_title)
            .setMessage(if (other) getString(R.string.dict_switch_msg, adm.getMetadata(this)?.source ?: "", adm.SILERO_DICT_SIZE_MB)
                else getString(R.string.dict_offer_msg, adm.SILERO_DICT_SIZE_MB))
            .setPositiveButton(R.string.dict_offer_download) { _, _ ->
                startActivity(Intent(this, LexiconActivity::class.java)
                    .putExtra(LexiconActivity.EXTRA_AUTO_DOWNLOAD_URL,
                        com.brahmadeo.supertonic.tts.utils.AccentDictionaryManager.SILERO_DICT_URL)
                    .putExtra(LexiconActivity.EXTRA_AUTO_DOWNLOAD_NAME,
                        com.brahmadeo.supertonic.tts.utils.AccentDictionaryManager.SILERO_DICT_NAME))
            }
            .setNegativeButton(R.string.dict_offer_later, null)
            .show()
    }

    /**
     * Keep the TTS engine in the foreground (SmartVoice-style ongoing notification).
     * Started from the open app it is always allowed; from the background Huawei /
     * Android 12+ may refuse, and with the screen off the engine would then be
     * throttled. Turned off with the button in the notification.
     */
    private fun startKeepAlive() {
        val prefs = getSharedPreferences("SupertonicPrefs", MODE_PRIVATE)
        // "keep the engine ready" (permanent foreground) — on by default only on Huawei
        if (!com.brahmadeo.supertonic.tts.utils.EngineIdle.keepAlive(this)) return
        try {
            val intent = android.content.Intent(this, com.brahmadeo.supertonic.tts.service.SupertonicTextToSpeechService::class.java)
                .setAction(com.brahmadeo.supertonic.tts.service.SupertonicTextToSpeechService.ACTION_KEEP_ALIVE)
            androidx.core.content.ContextCompat.startForegroundService(this, intent)
        } catch (e: Exception) {
            android.util.Log.w("TeraTTS", "keep-alive start failed: ${e.message}")
        }
    }

    private fun loadPreferences() {
        val prefs = getSharedPreferences("SupertonicPrefs", MODE_PRIVATE)
        viewModel.inputText.value = prefs.getString("last_text", "") ?: ""
        viewModel.currentLang.value = prefs.getString("selected_lang", MainViewModel.DEFAULT_LANG) ?: MainViewModel.DEFAULT_LANG
        viewModel.selectedVoiceFile.value = prefs.getString("selected_voice", MainViewModel.DEFAULT_VOICE) ?: MainViewModel.DEFAULT_VOICE
        viewModel.selectedVoiceFile2.value = prefs.getString("selected_voice_2", MainViewModel.DEFAULT_VOICE_2) ?: MainViewModel.DEFAULT_VOICE_2
        // voice mixing is no longer offered: make sure it is off
        viewModel.isMixingEnabled.value = false
        if (prefs.getBoolean("is_mixing_enabled", false)) prefs.edit().putBoolean("is_mixing_enabled", false).apply()
        viewModel.mixAlpha.floatValue = prefs.getFloat("mix_alpha", 0.5f)
        viewModel.currentSpeed.floatValue = prefs.getFloat("speed", MainViewModel.DEFAULT_SPEED)
        viewModel.currentSteps.intValue = prefs.getInt("diffusion_steps", MainViewModel.DEFAULT_STEPS)
        viewModel.isAdvancedNormalizationEnabled.value = prefs.getBoolean("is_advanced_normalization", false)
    }

    private fun checkNotificationPermission() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                requestPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
        }
    }

    private fun getLocalizedResource(context: Context, lang: String, resId: Int): String {
        val locale = java.util.Locale.forLanguageTag(lang)
        val config = android.content.res.Configuration(context.resources.configuration)
        config.setLocales(android.os.LocaleList(locale))
        val localizedContext = context.createConfigurationContext(config)
        return localizedContext.resources.getString(resId)
    }

    /**
     * A web page by its link (shared from the browser, pasted, or played): its article into the text box,
     * and read at once if [play]. The fetching is in the background; a page that did not open — a message.
     */
    private var webJob: kotlinx.coroutines.Job? = null
    private fun loadWebPage(url: String, play: Boolean) {
        webJob?.cancel()
        Toast.makeText(this, getString(R.string.web_loading), Toast.LENGTH_SHORT).show()
        webJob = CoroutineScope(Dispatchers.Main).launch {
            val r = withContext(Dispatchers.IO) { runCatching { com.brahmadeo.supertonic.tts.utils.WebPage.load(url) } }
            r.onSuccess { page ->
                val text = prepareTextForTts(page.text, viewModel.currentLang.value)
                viewModel.inputText.value = text
                saveStringPref("last_text", text)
                if (play) generateAndPlay(text)
            }.onFailure { e ->
                Log.w("MainActivity", "web page $url: ${e.message}")
                val why = (e as? org.jsoup.HttpStatusException)?.let { "HTTP ${it.statusCode}" } ?: e.message ?: e.javaClass.simpleName
                Toast.makeText(this@MainActivity, getString(R.string.web_failed, why), Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun saveStringPref(key: String, value: String) {
        // in the background (it was written to disk synchronously on every typed letter)
        getSharedPreferences("SupertonicPrefs", MODE_PRIVATE).edit {
            putString(key, value)
        }
    }

    private fun openSystemTtsSettings() {
        // Android exposes the dedicated TTS settings screen via an
        // undocumented action. If the device's launcher activity isn't
        // present (some custom OEM ROMs), fall back to the generic
        // Accessibility settings — the user can navigate to TTS from there.
        val candidates = listOf(
            Intent("com.android.settings.TTS_SETTINGS"),
            Intent(android.provider.Settings.ACTION_ACCESSIBILITY_SETTINGS)
        )
        for (intent in candidates) {
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            if (intent.resolveActivity(packageManager) != null) {
                startActivity(intent)
                return
            }
        }
        Toast.makeText(this, getString(R.string.tts_settings_unavailable), Toast.LENGTH_LONG).show()
    }

    /** Which download the screen shows: a stopped one does not report its error over the next one. */
    @Volatile private var downloadSeq = 0
    private var packJob: kotlinx.coroutines.Job? = null

    private fun cancelPack() {
        downloadSeq++
        packJob?.cancel()
        packJob = null
    }

    /** The download screen is getting Vanya (not TeraTTS). */
    private val vanyaInstead = androidx.compose.runtime.mutableStateOf(false)

    private val choosingVoice = androidx.compose.runtime.mutableStateOf(false)
    private var deferredIntent: Intent? = null

    private fun choosePack(small: Boolean) {
        if (!choosingVoice.value) return
        choosingVoice.value = false
        if (small) startVanyaInstead() else startDownload()
        checkNotificationPermission()
    }

    private fun downloadFinished() {
        viewModel.isDownloading.value = false
        initializeEngine()
        val incoming = deferredIntent
        deferredIntent = null
        if (incoming != null) handleIntent(incoming)
        if ((incoming ?: intent)?.action == Intent.ACTION_MAIN && !libraryIsHome) openLibraryHome()
    }

    private fun startDownload() {
        cancelPack()
        val seq = downloadSeq
        vanyaInstead.value = false
        viewModel.downloadProgress.floatValue = 0f
        viewModel.downloadStatus.value = getString(R.string.engine_tera)
        viewModel.isDownloading.value = true
        viewModel.downloadError.value = null
        packJob = uiScope.launch(Dispatchers.IO) {
            try {
                AssetManager.download(this@MainActivity) { status, progress ->
                    runOnUiThread {
                        if (seq != downloadSeq) return@runOnUiThread
                        viewModel.downloadStatus.value = status
                        viewModel.downloadProgress.floatValue = progress
                    }
                }
                withContext(Dispatchers.Main) {
                    if (seq != downloadSeq) return@withContext
                    downloadFinished()
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                withContext(Dispatchers.Main) {
                    if (seq != downloadSeq) return@withContext
                    viewModel.downloadError.value = e.message ?: "Unknown error"
                    Log.e("MainActivity", "Download failed", e)
                }
            }
        }
    }

    /**
     * 1.93: the download screen's «Малёк Ванёк instead»: TeraTTS's download stops, Vanya (≈105 MB) comes
     * and becomes the model — the app speaks without TeraTTS (it can be downloaded later in the settings).
     */
    private fun startVanyaInstead() {
        cancelPack()
        val seq = downloadSeq
        vanyaInstead.value = true
        viewModel.isDownloading.value = true
        viewModel.downloadError.value = null
        val label = getString(R.string.engine_vanya)
        viewModel.downloadStatus.value = label
        viewModel.downloadProgress.floatValue = 0f
        packJob = uiScope.launch(Dispatchers.IO) {
            try {
                AssetManager.downloadVanya(this@MainActivity) { p ->
                    runOnUiThread { if (seq == downloadSeq) viewModel.downloadProgress.floatValue = p }
                }
                withContext(Dispatchers.Main) {
                    if (seq != downloadSeq) return@withContext
                    AssetManager.setEngine(this@MainActivity, AssetManager.ENGINE_VANYA)
                    downloadFinished()
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                withContext(Dispatchers.Main) {
                    if (seq != downloadSeq) return@withContext
                    viewModel.downloadError.value = e.message ?: "Unknown error"
                    Log.e("MainActivity", "Vanya download failed", e)
                }
            }
        }
    }

    private fun initializeEngine() {
        val modelPath = com.brahmadeo.supertonic.tts.utils.AssetManager.modelDir(applicationContext).absolutePath
        val libPath = applicationInfo.nativeLibraryDir + "/libonnxruntime.so"

        if (SupertonicTTS.isInitialized(modelPath)) {
            Log.i("MainActivity", "Engine already initialized, skipping reload")
            viewModel.isInitializing.value = false
            setupVoicesMap(viewModel.currentLang.value)
            return
        }

        viewModel.isInitializing.value = true

        CoroutineScope(Dispatchers.IO).launch {
            withContext(Dispatchers.Main) {
                setupVoicesMap(viewModel.currentLang.value)
            }

            com.brahmadeo.supertonic.tts.utils.AssetManager.ensureHomosolver(applicationContext)
            SupertonicTTS.appContext = applicationContext
            if (SupertonicTTS.initialize(modelPath, libPath)) {
                withContext(Dispatchers.Main) {
                    viewModel.isInitializing.value = false
                }
            }
        }
    }

    private fun setupVoicesMap(lang: String) {
        com.brahmadeo.supertonic.tts.utils.VoiceLibrary.install(this)
        viewModel.voiceFiles.clear()
        val voiceResources = emptyMap<String, Int>() // TeraTTS voices are listed by file name (ru_f1, ru_m5, …)

        voiceResources.forEach { (filename, resId) ->
            viewModel.voiceFiles[getLocalizedResource(this, lang, resId)] = filename
        }

        // Check dynamic dir for default listing
        val voiceDir = File(filesDir, "${AssetManager.MODEL_VERSION}/voice_styles")
        // the voices of the chosen model: voice files (.json) for TeraTTS, recordings (.wav) for Shtorm
        val ext = AssetManager.voiceExtension(this)
        if (voiceDir.exists()) {
            val hidden = com.brahmadeo.supertonic.tts.utils.RolePrefs.hiddenVoices(this)
            val files = voiceDir.listFiles { _, name -> name.endsWith(ext) }
            files?.forEach { file ->
                if (!voiceResources.containsKey(file.name) && file.name !in hidden) {
                    val friendlyName = com.brahmadeo.supertonic.tts.utils.VoiceLibrary.label(file.name)
                    viewModel.voiceFiles[friendlyName] = file.name
                }
            }
        }
        // the chosen voice in this model's form (ru_m5.json ↔ ru_m5.wav), or its default voice
        val chosen = viewModel.selectedVoiceFile.value
        if (viewModel.voiceFiles.isNotEmpty() && chosen !in viewModel.voiceFiles.values) {
            val stem = chosen.substringBeforeLast('.')
            val fallback = AssetManager.defaultVoiceFor(ext)
            viewModel.selectedVoiceFile.value = listOf("$stem$ext", fallback).firstOrNull { it in viewModel.voiceFiles.values }
                ?: viewModel.voiceFiles.values.sorted().first()
        }
        // the main voice is in use: a grey Shtorm recording chosen as it is ticked
        val sel = viewModel.selectedVoiceFile.value
        if (com.brahmadeo.supertonic.tts.utils.ShtormVoices.isOff(this, sel)) com.brahmadeo.supertonic.tts.utils.ShtormVoices.setOn(this, sel, true)
    }

    private fun generateAndPlay(text: String) {
        if (!AssetManager.isReady(this)) {
            startDownload()
            return
        }

        if (viewModel.isInitializing.value) return

        val voiceDir = File(filesDir, "${AssetManager.MODEL_VERSION}/voice_styles")
        var stylePath = File(voiceDir, viewModel.selectedVoiceFile.value).absolutePath
        if (!File(stylePath).exists()) {
             startDownload()
             return
        }

        if (viewModel.isMixingEnabled.value) {
            val stylePath2 = File(voiceDir, viewModel.selectedVoiceFile2.value).absolutePath
            if (File(stylePath2).exists()) {
                stylePath = "$stylePath;$stylePath2;${viewModel.mixAlpha.floatValue}"
            }
        }
        
        val v1Name = viewModel.voiceFiles.entries.find { it.value == viewModel.selectedVoiceFile.value }?.key ?: "Voice 1"
        val v2Name = viewModel.voiceFiles.entries.find { it.value == viewModel.selectedVoiceFile2.value }?.key ?: "Voice 2"
        val voiceName = if (viewModel.isMixingEnabled.value) "Mixed: $v1Name + $v2Name" else v1Name

        HistoryManager.saveItem(this, text, voiceName)

        try {
            if (playbackService?.isServiceActive == true) {
                viewModel.queueDialogText = text
                viewModel.showQueueDialog.value = true
            } else {
                launchPlaybackActivity(text, stylePath)
            }
        } catch (_: Exception) {
            launchPlaybackActivity(text, stylePath)
        }
    }

    private fun addToQueue(text: String) {
        if (!AssetManager.isReady(this)) {
            startDownload()
            return
        }

        if (viewModel.isInitializing.value) return

        val voiceDir = File(filesDir, "${AssetManager.MODEL_VERSION}/voice_styles")
        var stylePath = File(voiceDir, viewModel.selectedVoiceFile.value).absolutePath
        if (viewModel.isMixingEnabled.value) {
            val stylePath2 = File(voiceDir, viewModel.selectedVoiceFile2.value).absolutePath
            stylePath = "$stylePath;$stylePath2;${viewModel.mixAlpha.floatValue}"
        }

        try {
            playbackService?.addToQueue(
                text,
                viewModel.currentLang.value,
                stylePath,
                viewModel.currentSpeed.floatValue,
                viewModel.currentSteps.intValue,
                0
            )
            Toast.makeText(this, getString(R.string.added_to_queue), Toast.LENGTH_SHORT).show()
        } catch (e: Exception) {
            e.printStackTrace()
        }
    }

    private fun playNow(text: String) {
        if (!AssetManager.isReady(this)) {
            startDownload()
            return
        }

        if (viewModel.isInitializing.value) return

        val voiceDir = File(filesDir, "${AssetManager.MODEL_VERSION}/voice_styles")
        var stylePath = File(voiceDir, viewModel.selectedVoiceFile.value).absolutePath
        if (viewModel.isMixingEnabled.value) {
            val stylePath2 = File(voiceDir, viewModel.selectedVoiceFile2.value).absolutePath
            stylePath = "$stylePath;$stylePath2;${viewModel.mixAlpha.floatValue}"
        }
        launchPlaybackActivity(text, stylePath)
    }

    /** A book continued at its place: the player opens there; "Play" (or [autoPlay]) goes on from it. */
    private fun openPlayerAtPlace(text: String, autoPlay: Boolean) {
        if (!AssetManager.isReady(this)) {
            startDownload()
            return
        }
        val voiceDir = File(filesDir, "${AssetManager.MODEL_VERSION}/voice_styles")
        val stylePath = File(voiceDir, viewModel.selectedVoiceFile.value).absolutePath
        startActivity(Intent(this, PlaybackActivity::class.java).apply {
            putExtra(PlaybackActivity.EXTRA_TEXT, com.brahmadeo.supertonic.tts.utils.TextHandoff.wrap(this@MainActivity, text))
            putExtra(PlaybackActivity.EXTRA_VOICE_PATH, stylePath)
            putExtra(PlaybackActivity.EXTRA_SPEED, viewModel.currentSpeed.floatValue)
            putExtra(PlaybackActivity.EXTRA_STEPS, viewModel.currentSteps.intValue)
            putExtra(PlaybackActivity.EXTRA_LANG, viewModel.currentLang.value)
            putExtra("is_resume", true)
            putExtra("fresh", true)
            if (!autoPlay) putExtra("no_autoplay", true)
        })
    }

    /** The library as the home screen (for its result: the book chosen there opens over it). */
    private var libraryIsHome = false

    /** On this screen from the library («Вставить текст»): "Back" goes to the books again. */
    private val libraryBehind = androidx.compose.runtime.mutableStateOf(false)

    private fun openLibraryHome(book: String? = null) {
        libraryIsHome = true
        libraryBehind.value = false
        ebookOutlineLauncher.launch(Intent(this, EbookLibraryActivity::class.java).putExtra(EbookLibraryActivity.EXTRA_HOME, true)
            .putExtra(EbookLibraryActivity.EXTRA_OPEN, book))
    }

    /** A book file sent to the app (a file manager, a browser): imported and opened like one from the library. */
    private fun openBookFile(uri: Uri): Boolean {
        Toast.makeText(this, getString(R.string.book_opening), Toast.LENGTH_SHORT).show()
        uiScope.launch {
            // copying and converting the book: in the background (on the screen's thread it froze the start)
            val localPath = withContext(Dispatchers.IO) { try { EbookManager.importBook(this@MainActivity, uri) } catch (e: Exception) { null } }
            if (localPath == null) {
                Toast.makeText(this@MainActivity, getString(R.string.book_open_failed), Toast.LENGTH_LONG).show()
                return@launch
            }
            // 3.15: the library opens the book itself. It used to be put under the contents, both started from here:
            // the chapter chosen came back to this screen, lying under the library, and was never opened — the book
            // sent from a file manager was seen in the library, its text was not
            if (AssetManager.isReady(this@MainActivity)) { openLibraryHome(localPath); return@launch }
            ebookOutlineLauncher.launch(Intent(this@MainActivity, EbookOutlineActivity::class.java).apply {
                putExtra(EbookOutlineActivity.EXTRA_URI, localPath)
            })
        }
        return true
    }

    /** The screen's own tasks (importing a book), ended with it. */
    private val uiScope = kotlinx.coroutines.MainScope()

    private fun launchPlaybackActivity(text: String, stylePath: String) {
        val intent = Intent(this, PlaybackActivity::class.java).apply {
            putExtra(PlaybackActivity.EXTRA_TEXT, com.brahmadeo.supertonic.tts.utils.TextHandoff.wrap(this@MainActivity, text))
            putExtra(PlaybackActivity.EXTRA_VOICE_PATH, stylePath)
            putExtra(PlaybackActivity.EXTRA_SPEED, viewModel.currentSpeed.floatValue)
            putExtra(PlaybackActivity.EXTRA_STEPS, viewModel.currentSteps.intValue)
            putExtra(PlaybackActivity.EXTRA_LANG, viewModel.currentLang.value)
        }
        startActivity(intent)
    }

    private fun handleIntent(intent: Intent?) {
        if (intent == null) return
        // a book file opened with / sent to TeraTTS
        val bookUri: Uri? = when {
            intent.action == Intent.ACTION_VIEW && intent.data?.scheme in listOf<String?>("content", "file") -> intent.data
            intent.action == Intent.ACTION_SEND && intent.type != "text/plain" ->
                @Suppress("DEPRECATION") (intent.getParcelableExtra<android.os.Parcelable>(Intent.EXTRA_STREAM) as? Uri)
            intent.action == Intent.ACTION_SEND && intent.type == "text/plain" && intent.getStringExtra(Intent.EXTRA_TEXT) == null ->
                @Suppress("DEPRECATION") (intent.getParcelableExtra<android.os.Parcelable>(Intent.EXTRA_STREAM) as? Uri)
            else -> null
        }
        if (bookUri != null) { openBookFile(bookUri); return }
        if (intent.action == Intent.ACTION_SEND && intent.type == "text/plain") {
            // a text sent from an app that read it in a wrong encoding ("Âàñèëèé") is turned back
            val sharedText = intent.getStringExtra(Intent.EXTRA_TEXT)?.let { com.brahmadeo.supertonic.tts.utils.TextEncoding.repair(it) }
            val url = com.brahmadeo.supertonic.tts.utils.WebPage.linkIn(sharedText)
            if (url != null) loadWebPage(url, play = true)
            else if (!sharedText.isNullOrEmpty()) {
                viewModel.inputText.value = prepareTextForTts(sharedText, viewModel.currentLang.value)
            }
        } else {
            val text = (intent.getStringExtra(Intent.EXTRA_TEXT) ?: intent.data?.getQueryParameter("text"))
                ?.let { com.brahmadeo.supertonic.tts.utils.TextEncoding.repair(it) }
            if (!text.isNullOrEmpty()) {
                viewModel.inputText.value = prepareTextForTts(text, viewModel.currentLang.value)
            }
        }
    }

    private fun checkResumeState() {
        if (viewModel.isDownloading.value) return

        val prefs = getSharedPreferences("SupertonicPrefs", MODE_PRIVATE)
        val lastText = prefs.getString("last_text", null)
        val isPlayingPref = prefs.getBoolean("is_playing", false)

        if (lastText.isNullOrEmpty()) {
            viewModel.canResume.value = false
            return
        }

        // If service is already active, we just sync the mini player state
        try {
            if (playbackService != null && playbackService?.isServiceActive == true) {
                runOnUiThread {
                    viewModel.showMiniPlayer.value = true
                    viewModel.miniPlayerTitle.value = lastText
                    viewModel.canResume.value = false // Mini player handles it
                }
                return
            }
        } catch (e: Exception) { }

        viewModel.canResume.value = isPlayingPref
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (choosingVoice.value || viewModel.isDownloading.value) {
            if (intent.action != Intent.ACTION_MAIN) deferredIntent = intent
            return
        }
        // 1.93: TeraTTS chosen in the settings while its files are not here: its download starts
        if (intent.getBooleanExtra(EXTRA_DOWNLOAD_TERA, false)) {
            if (!AssetManager.isReady(this) && !viewModel.isDownloading.value) startDownload()
            return
        }
        handleIntent(intent)
    }

    override fun onDestroy() {
        cancelPack()
        super.onDestroy()
        uiScope.coroutineContext[kotlinx.coroutines.Job]?.cancel()
        if (isBound) {
            try {
                playbackService?.removeListener(playbackListener)
            } catch (_: Exception) { }
            unbindService(connection)
            isBound = false
        }
    }
}
