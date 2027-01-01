package com.brahmadeo.supertonic.tts

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.enableEdgeToEdge
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Book
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.SettingsBackupRestore
import androidx.compose.material.icons.filled.EditNote
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.GridView
import androidx.compose.material.icons.filled.Palette
import androidx.compose.material.icons.filled.FolderOpen
import androidx.compose.material.icons.filled.ViewAgenda
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.TextButton
import androidx.compose.material.icons.filled.Toc
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import kotlinx.coroutines.launch
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.brahmadeo.supertonic.tts.ui.theme.SupertonicTheme
import com.brahmadeo.supertonic.tts.utils.EbookManager
import com.brahmadeo.supertonic.tts.utils.RecentBook

class EbookLibraryActivity : ComponentActivity() {
    // 1.88: the app's own language on Android 12 and older
    override fun attachBaseContext(newBase: android.content.Context) =
        super.attachBaseContext(com.brahmadeo.supertonic.tts.utils.AppLanguage.wrap(newBase))


    companion object {
        /** 3.15: a book to open at once (a file sent to the app); "Back" from it leads to the library. */
        const val EXTRA_OPEN = "open_book"
        /** Opened as the app's home screen (MainActivity): "Back" leaves the app. */
        const val EXTRA_HOME = "library_home"
        /** In the result: the user left the home library — the app closes. */
        const val EXTRA_EXIT = "library_exit"
    }

    private val isHome get() = intent.getBooleanExtra(EXTRA_HOME, false)

    /** The screen's own tasks (importing a book), ended with it. */
    private val uiScope = kotlinx.coroutines.MainScope()

    /** Bumped on every return to the library: the books, their places and shares are read again. */
    private val resumeTick = androidx.compose.runtime.mutableIntStateOf(0)

    override fun onResume() {
        super.onResume()
        resumeTick.intValue++
        val sync = com.brahmadeo.supertonic.tts.utils.PlaceSync
        val auto = com.brahmadeo.supertonic.tts.utils.AutoBackup
        // the automatic copy — after the places of the other devices have come
        if (sync.folder(this) != null) uiScope.launch {
            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { sync.exchange(this@EbookLibraryActivity) }
            resumeTick.intValue++
            auto.maybe(this@EbookLibraryActivity)
        } else auto.maybe(this)
    }

    override fun onDestroy() {
        super.onDestroy()
        uiScope.coroutineContext[kotlinx.coroutines.Job]?.cancel()
    }

    private fun leave() {
        if (isHome) setResult(RESULT_CANCELED, Intent().putExtra(EXTRA_EXIT, true))
        finish()
    }

    private val ebookOutlineLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == RESULT_OK) {
            setResult(RESULT_OK, result.data)
            finish()
        }
    }

    private val ebookPickerLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        uri?.let {
            // copying and converting a book takes seconds: in the background (it froze the library)
            Toast.makeText(this, getString(R.string.book_opening), Toast.LENGTH_SHORT).show()
            uiScope.launch {
                val localPath = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                    try { EbookManager.importBook(this@EbookLibraryActivity, it) } catch (e: Exception) { null }
                }
                if (localPath != null) openBook(localPath)
                else Toast.makeText(this@EbookLibraryActivity, getString(R.string.book_open_failed), Toast.LENGTH_SHORT).show()
            }
        }
    }

    /** The folder looked through for new books (Android's folder picker; the right to read it is kept). */
    private val folderTick = androidx.compose.runtime.mutableIntStateOf(0)
    private val folderLauncher = registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri: Uri? ->
        if (uri != null) { com.brahmadeo.supertonic.tts.utils.BookFolder.set(this, uri); folderTick.intValue++ }
    }

    /** 2.07: books from the folder that could not be copied (shown with «Повторить»). */
    private var folderFailed by androidx.compose.runtime.mutableStateOf<List<com.brahmadeo.supertonic.tts.utils.BookFolder.Found>>(emptyList())

    /**
     * Books from the folder copied in and put in the library (they were copied but not listed — the
     * library got a book only when it was opened); those that failed are given back.
     */
    private suspend fun addFromFolder(add: List<com.brahmadeo.supertonic.tts.utils.BookFolder.Found>):
            List<com.brahmadeo.supertonic.tts.utils.BookFolder.Found> =
        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            val bf = com.brahmadeo.supertonic.tts.utils.BookFolder
            val ok = ArrayList<com.brahmadeo.supertonic.tts.utils.BookFolder.Found>()
            val bad = ArrayList<com.brahmadeo.supertonic.tts.utils.BookFolder.Found>()
            // the first one found goes on top of the library, as it was in the folder's list
            for (f in add.reversed()) {
                val path = try { EbookManager.importBook(this@EbookLibraryActivity, f.uri) } catch (e: Exception) { null }
                if (path == null) { bad.add(0, f); continue }
                EbookManager.addBook(this@EbookLibraryActivity,
                    f.name.replace(Regex("""(?i)(\.(fb2|fb3|epub|pdf|txt))?(\.zip)?$"""), "").trim().ifEmpty { f.name }, path)
                ok.add(f)
            }
            bf.markSeen(this@EbookLibraryActivity, ok)
            bad
        }

    // 2.41: the reading copy (places, quotes with notes, books' voices, characters, stresses, dictionary)
    private val backupSave = registerForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri: Uri? ->
        if (uri != null) Toast.makeText(this, if (com.brahmadeo.supertonic.tts.utils.ReadingBackup.save(this, uri))
            "Копия сохранена. На другом телефоне: Библиотека → значок копии → «Восстановить из копии»." else "Не удалось сохранить копию.",
            Toast.LENGTH_LONG).show()
    }
    private val backupOpen = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
        if (uri == null) return@registerForActivityResult
        val r = com.brahmadeo.supertonic.tts.utils.ReadingBackup.restore(this, uri)
        Toast.makeText(this, if (r == null) "Это не копия TeraTTS." else
            "Восстановлено: мест в книгах ${r.places}, цитат ${r.quotes}, слов словаря ${r.words}, прочих настроек ${r.other}. " +
                "Книги добавьте те же файлы — место найдётся само.", Toast.LENGTH_LONG).show()
    }

    /** The user's own shelf picture (a .9.png shelf, as AlReader's skins, or any picture of the wall). */
    private val shelfSkinLauncher = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
        if (uri != null && !com.brahmadeo.supertonic.tts.utils.Skins.importShelf(this, uri))
            Toast.makeText(this, getString(R.string.skin_bad_picture), Toast.LENGTH_SHORT).show()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        com.brahmadeo.supertonic.tts.utils.ReadingTools.load(this)
        com.brahmadeo.supertonic.tts.utils.NoAutofill.apply(this)
        if (savedInstanceState == null) intent.getStringExtra(EXTRA_OPEN)?.let { openBook(it) }
        setContent {
            SupertonicTheme {
                com.brahmadeo.supertonic.tts.ui.UpdateDialogHost()
                com.brahmadeo.supertonic.tts.ui.CommonDictAskHost()
                // the home screen: system "Back" leaves the app (as from Moon+ Reader's bookshelf)
                androidx.activity.compose.BackHandler(enabled = isHome) { leave() }
                LibraryScreen(
                    onBack = { leave() },
                    onOpenNew = { ebookPickerLauncher.launch(arrayOf("*/*")) },
                    onBookClick = { openBook(it.path) },
                    onTocClick = { openBook(it.path, toContents = true) }
                )
            }
        }
    }

    private fun openBook(path: String, toContents: Boolean = false) {
        val intent = Intent(this, EbookOutlineActivity::class.java).apply {
            putExtra(EbookOutlineActivity.EXTRA_URI, path)
            // a book read before opens at its place, as in reading apps; the list icon — its contents
            putExtra(EbookOutlineActivity.EXTRA_CONTINUE, !toContents)
        }
        ebookOutlineLauncher.launch(intent)
    }

    @OptIn(ExperimentalMaterial3Api::class, ExperimentalFoundationApi::class)
    @Composable
    fun LibraryScreen(
        onBack: () -> Unit,
        onOpenNew: () -> Unit,
        onBookClick: (RecentBook) -> Unit,
        onTocClick: (RecentBook) -> Unit = {}
    ) {
        var recentBooks by remember { mutableStateOf(EbookManager.getRecentBooks(this@EbookLibraryActivity)) }
        // back in the library (from a book, the contents, a new book): the list and places as they are now
        val tick = resumeTick.intValue
        // 3.27: books finished this year, for the line above the list
        var readThisYear by remember { mutableStateOf(0) }
        LaunchedEffect(tick) {
            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { com.brahmadeo.supertonic.tts.utils.BookFile.tidy(applicationContext) }
            recentBooks = EbookManager.getRecentBooks(this@EbookLibraryActivity)
            val paths = recentBooks.map { it.path }
            readThisYear = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                val rt = com.brahmadeo.supertonic.tts.utils.ReadingTools
                rt.catchUp(applicationContext, paths)
                rt.periods(rt.all(applicationContext), java.time.LocalDate.now())[3].books.size
            }
        }
        // the book whose menu is open, the one being renamed, the one asked about deleting
        var menuFor by remember { mutableStateOf<String?>(null) }
        var renaming by remember { mutableStateOf<RecentBook?>(null) }
        var deleting by remember { mutableStateOf<RecentBook?>(null) }
        val ctx = this@EbookLibraryActivity
        val untitled = getString(R.string.library_untitled)
        fun titleOf(book: RecentBook) = EbookManager.displayTitle(ctx, book) ?: untitled
        var extra by remember { mutableStateOf<String?>(null) }
        extra?.let { page ->
            com.brahmadeo.supertonic.tts.ui.ReaderExtras(page,
                remember(recentBooks) { recentBooks.associate { java.io.File(it.path).name to titleOf(it) } },
                { resumeTick.intValue++ }, { extra = null })
        }
        // a list or a shelf of covers (the button above switches, the choice is kept)
        var view by remember { mutableStateOf(com.brahmadeo.supertonic.tts.ui.LibraryView.get(ctx)) }
        // books in the user's folder not in the library yet: offered once
        val bf = com.brahmadeo.supertonic.tts.utils.BookFolder
        var found by remember { mutableStateOf<List<com.brahmadeo.supertonic.tts.utils.BookFolder.Found>>(emptyList()) }
        val fTick = folderTick.intValue
        LaunchedEffect(tick, fTick) {
            found = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { bf.scan(ctx) }
        }
        if (found.isNotEmpty()) {
            val chosen = remember(found) { androidx.compose.runtime.mutableStateListOf<Boolean>().apply { repeat(found.size) { add(true) } } }
            AlertDialog(
                onDismissRequest = { },
                title = { Text(getString(R.string.folder_new_books, bf.label(ctx) ?: "")) },
                text = {
                    LazyColumn(modifier = Modifier.height(300.dp)) {
                        items(found.size) { i ->
                            Row(verticalAlignment = Alignment.CenterVertically,
                                modifier = Modifier.combinedClickable(onClick = { chosen[i] = !chosen[i] })) {
                                androidx.compose.material3.Checkbox(checked = chosen[i], onCheckedChange = { chosen[i] = it })
                                Text(found[i].name, maxLines = 2, overflow = TextOverflow.Ellipsis)
                            }
                        }
                    }
                },
                confirmButton = {
                    TextButton(onClick = {
                        val add = found.filterIndexed { i, _ -> chosen[i] }
                        // the ones not wanted are not offered again; the wanted ones — once in the library
                        bf.markSeen(ctx, found.filterIndexed { i, _ -> !chosen[i] })
                        found = emptyList()
                        if (add.isNotEmpty()) {
                            Toast.makeText(ctx, getString(R.string.folder_adding, add.size), Toast.LENGTH_SHORT).show()
                            uiScope.launch { folderFailed = addFromFolder(add) ; recentBooks = EbookManager.getRecentBooks(ctx) }
                        }
                    }) { Text(getString(R.string.folder_add)) }
                },
                dismissButton = {
                    TextButton(onClick = { bf.markSeen(ctx, found); found = emptyList() }) { Text(getString(R.string.folder_skip)) }
                }
            )
        }

        // 2.07: books from the folder that could not be added: said, and tried again on a tap
        val failed = folderFailed
        if (failed.isNotEmpty()) {
            AlertDialog(
                onDismissRequest = { folderFailed = emptyList() },
                title = { Text(getString(R.string.folder_failed_title, failed.size)) },
                text = {
                    LazyColumn(modifier = Modifier.heightIn(max = 300.dp)) {
                        items(failed.size) { i -> Text(failed[i].name, maxLines = 2, overflow = TextOverflow.Ellipsis) }
                    }
                },
                confirmButton = {
                    TextButton(onClick = {
                        folderFailed = emptyList()
                        uiScope.launch { folderFailed = addFromFolder(failed); recentBooks = EbookManager.getRecentBooks(ctx) }
                    }) { Text(getString(R.string.folder_retry)) }
                },
                dismissButton = { TextButton(onClick = { folderFailed = emptyList() }) { Text(getString(R.string.cancel_action)) } }
            )
        }

        // 3.5: the automatic copy is offered once, when there is something to keep
        var askCopy by remember(tick) { mutableStateOf(com.brahmadeo.supertonic.tts.utils.AutoBackup.ask(ctx)) }
        if (askCopy && found.isEmpty() && failed.isEmpty()) {
            fun answer(on: Boolean) {
                com.brahmadeo.supertonic.tts.utils.AutoBackup.setOn(ctx, on)
                askCopy = false
                if (on) com.brahmadeo.supertonic.tts.utils.AutoBackup.maybe(ctx)
            }
            AlertDialog(
                onDismissRequest = { },
                title = { Text(getString(R.string.auto_copy_title)) },
                text = { Text(getString(R.string.auto_copy_ask)) },
                confirmButton = { TextButton(onClick = { answer(true) }) { Text(getString(R.string.auto_copy_yes)) } },
                dismissButton = { TextButton(onClick = { answer(false) }) { Text(getString(R.string.auto_copy_no)) } }
            )
        }

        renaming?.let { book ->
            var name by remember(book.path) { mutableStateOf(EbookManager.displayTitle(ctx, book) ?: "") }
            AlertDialog(
                onDismissRequest = { renaming = null },
                title = { Text(getString(R.string.library_rename)) },
                text = { OutlinedTextField(value = name, onValueChange = { name = it }, singleLine = true) },
                confirmButton = {
                    TextButton(enabled = name.isNotBlank(), onClick = {
                        EbookManager.renameBook(ctx, book.path, name)
                        recentBooks = EbookManager.getRecentBooks(ctx)
                        renaming = null
                    }) { Text(getString(R.string.ok)) }
                },
                dismissButton = { TextButton(onClick = { renaming = null }) { Text(getString(R.string.cancel_action)) } }
            )
        }
        com.brahmadeo.supertonic.tts.ui.BookFileDialog { path -> recentBooks.firstOrNull { it.path == path }?.let { titleOf(it) } ?: untitled }
        deleting?.let { book ->
            AlertDialog(
                onDismissRequest = { deleting = null },
                title = { Text(getString(R.string.library_delete_title)) },
                text = { Text(getString(R.string.library_delete_message, titleOf(book))) },
                confirmButton = {
                    TextButton(onClick = {
                        EbookManager.removeBook(ctx, book.path)
                        recentBooks = EbookManager.getRecentBooks(ctx)
                        deleting = null
                    }) { Text(getString(R.string.delete)) }
                },
                dismissButton = { TextButton(onClick = { deleting = null }) { Text(getString(R.string.cancel_action)) } }
            )
        }

        Scaffold(
            topBar = {
                TopAppBar(
                    title = { Text(getString(R.string.library_title)) },
                    navigationIcon = {
                        if (!isHome) IconButton(onClick = onBack) {
                            Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back")
                        }
                    },
                    actions = {
                        // a shelf of covers / a list
                        IconButton(onClick = {
                            view = if (view == com.brahmadeo.supertonic.tts.ui.LibraryView.SHELF) com.brahmadeo.supertonic.tts.ui.LibraryView.LIST
                                else com.brahmadeo.supertonic.tts.ui.LibraryView.SHELF
                            com.brahmadeo.supertonic.tts.ui.LibraryView.set(ctx, view)
                        }) {
                            if (view == com.brahmadeo.supertonic.tts.ui.LibraryView.SHELF)
                                Icon(Icons.Default.ViewAgenda, contentDescription = getString(R.string.library_view_list))
                            else Icon(Icons.Default.GridView, contentDescription = getString(R.string.library_view_shelf))
                        }
                        // the shelf's look: the user's own skin or the app's wood
                        if (view == com.brahmadeo.supertonic.tts.ui.LibraryView.SHELF) {
                            var skinMenu by remember { mutableStateOf(false) }
                            Box {
                                IconButton(onClick = { skinMenu = true }) {
                                    Icon(Icons.Default.Palette, contentDescription = getString(R.string.shelf_skin))
                                }
                                DropdownMenu(expanded = skinMenu, onDismissRequest = { skinMenu = false }) {
                                    DropdownMenuItem(text = { Text(getString(R.string.shelf_skin_pick)) },
                                        onClick = { skinMenu = false; shelfSkinLauncher.launch(arrayOf("image/*")) })
                                    if (com.brahmadeo.supertonic.tts.utils.Skins.version.intValue >= 0 && com.brahmadeo.supertonic.tts.utils.Skins.hasShelf(ctx))
                                        DropdownMenuItem(text = { Text(getString(R.string.shelf_skin_default)) },
                                            onClick = { skinMenu = false; com.brahmadeo.supertonic.tts.utils.Skins.removeShelf(ctx) })
                                }
                            }
                        }
                        // 2.41: the reading copy — to another phone or just to keep
                        var backupMenu by remember { mutableStateOf(false) }
                        Box {
                            IconButton(onClick = { backupMenu = true }) {
                                Icon(Icons.Default.SettingsBackupRestore, contentDescription = "Чтение, синхронизация и копии")
                            }
                            DropdownMenu(expanded = backupMenu, onDismissRequest = { backupMenu = false }) {
                                for (page in listOf("Все цитаты", "Статистика", "Что пропускать", "Синхронизация")) {
                                    DropdownMenuItem(text = { Text(page) }, onClick = { backupMenu = false; extra = page })
                                }
                                androidx.compose.material3.HorizontalDivider()
                                Text("Места в книгах, цитаты и заметки, голоса книг, ударения, словарь, статистика", style = MaterialTheme.typography.labelMedium,
                                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp))
                                DropdownMenuItem(text = { Text("Сохранить копию…") }, onClick = {
                                    backupMenu = false
                                    backupSave.launch("TeraTTS-копия-" + java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.US).format(java.util.Date()) + ".json")
                                })
                                DropdownMenuItem(text = { Text("Восстановить из копии…") }, onClick = {
                                    backupMenu = false
                                    backupOpen.launch(arrayOf("application/json", "application/octet-stream", "text/plain", "*/*"))
                                })
                                // 3.5: by itself, once a day, into Download/TeraTTS
                                val auto = com.brahmadeo.supertonic.tts.utils.AutoBackup
                                if (auto.available()) {
                                    var autoOn by remember { mutableStateOf(auto.on(ctx)) }
                                    fun toggle() {
                                        autoOn = !autoOn
                                        auto.setOn(ctx, autoOn)
                                        askCopy = false
                                        if (autoOn) auto.maybe(ctx)
                                    }
                                    DropdownMenuItem(
                                        text = {
                                            Column {
                                                Text(getString(R.string.auto_copy_title))
                                                val at = auto.lastAt(ctx)
                                                Text(when {
                                                    !autoOn -> getString(R.string.auto_copy_off)
                                                    auto.failed(ctx) -> getString(R.string.auto_copy_failed)
                                                    at == 0L -> getString(R.string.auto_copy_where)
                                                    else -> getString(R.string.auto_copy_last, java.text.DateFormat.getDateTimeInstance(
                                                        java.text.DateFormat.SHORT, java.text.DateFormat.SHORT).format(java.util.Date(at)))
                                                }, style = MaterialTheme.typography.labelSmall)
                                            }
                                        },
                                        trailingIcon = { androidx.compose.material3.Checkbox(checked = autoOn, onCheckedChange = { toggle() }) },
                                        onClick = { toggle() })
                                }
                            }
                        }
                        // the folder looked through for new books (Download, the card…)
                        var folderMenu by remember { mutableStateOf(false) }
                        Box {
                            IconButton(onClick = { if (bf.folder(ctx) == null) folderLauncher.launch(null) else folderMenu = true }) {
                                Icon(Icons.Default.FolderOpen, contentDescription = getString(R.string.folder_title))
                            }
                            DropdownMenu(expanded = folderMenu, onDismissRequest = { folderMenu = false }) {
                                Text(getString(R.string.folder_watching, bf.label(ctx) ?: ""), style = MaterialTheme.typography.labelLarge,
                                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp))
                                DropdownMenuItem(text = { Text(getString(R.string.folder_other)) },
                                    onClick = { folderMenu = false; folderLauncher.launch(null) })
                                DropdownMenuItem(text = { Text(getString(R.string.folder_stop)) },
                                    onClick = { folderMenu = false; bf.clear(ctx); folderTick.intValue++ })
                            }
                        }
                        // your own text (the old main screen) and the settings
                        if (!isHome) IconButton(onClick = { setResult(RESULT_CANCELED); finish() }) {
                            Icon(androidx.compose.material.icons.Icons.Default.EditNote, contentDescription = getString(R.string.library_paste_text))
                        }
                        IconButton(onClick = { startActivity(Intent(this@EbookLibraryActivity, LexiconActivity::class.java)) }) {
                            Icon(androidx.compose.material.icons.Icons.Default.Settings, contentDescription = getString(R.string.lexicon_title))
                        }
                    }
                )
            },
            floatingActionButton = {
                if (!isHome) FloatingActionButton(onClick = onOpenNew) {
                    Icon(Icons.Default.Add, contentDescription = "Open New Ebook")
                }
            }
        ) { paddingValues ->
            val home: (@Composable () -> Unit)? = if (!isHome) null else ({
                var latest by remember(recentBooks, tick) { mutableStateOf<RecentBook?>(null) }
                LaunchedEffect(recentBooks, tick) {
                    val snapshot = recentBooks
                    latest = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                        snapshot.mapNotNull { book ->
                            val file = java.io.File(book.path)
                            val pos = com.brahmadeo.supertonic.tts.utils.BookPositions.get(ctx, file.name)
                            if (pos != null && file.isFile) book to pos.time else null
                        }.maxByOrNull { it.second }?.first
                    }
                }
                val last = latest
                com.brahmadeo.supertonic.tts.ui.LibraryActions(
                    empty = recentBooks.isEmpty(),
                    title = last?.let { titleOf(it) },
                    onResume = { if (last != null) onBookClick(last) },
                    onOpen = onOpenNew,
                    onPaste = { setResult(RESULT_CANCELED); finish() },
                    onVoice = { startActivity(Intent(ctx, LexiconActivity::class.java).putExtra("page", "voice")) },
                    read = if (readThisYear == 0) null else "Прочитано в этом году: " + com.brahmadeo.supertonic.tts.utils.ReadingTools.books(readThisYear),
                    onRead = { extra = "Статистика" }
                )
            })
            if (recentBooks.isEmpty() && home != null) {
                LazyColumn(Modifier.fillMaxSize().padding(paddingValues)) { item { home() } }
            } else if (recentBooks.isEmpty()) {
                Box(modifier = Modifier.fillMaxSize().padding(paddingValues), contentAlignment = Alignment.Center) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        Text(getString(R.string.library_empty), style = MaterialTheme.typography.bodyLarge)
                        Button(onClick = onOpenNew, modifier = Modifier.padding(top = 16.dp)) {
                            Text(getString(R.string.library_open_first))
                        }
                    }
                }
            } else if (view == com.brahmadeo.supertonic.tts.ui.LibraryView.SHELF) {
                com.brahmadeo.supertonic.tts.ui.BookShelf(
                    books = recentBooks,
                    titleOf = { titleOf(it) },
                    modifier = Modifier.fillMaxSize().padding(paddingValues),
                    onOpen = onBookClick,
                    onToc = onTocClick,
                    onRename = { renaming = it },
                    onDelete = { deleting = it },
                    labels = com.brahmadeo.supertonic.tts.ui.ShelfLabels(getString(R.string.player_toc),
                        getString(R.string.library_rename), getString(R.string.delete)),
                    refresh = tick,
                    header = home
                )
            } else {
                LazyColumn(
                    modifier = Modifier.fillMaxSize().padding(paddingValues),
                    contentPadding = PaddingValues(bottom = 80.dp)
                ) {
                    if (home != null) item { home() }
                    items(recentBooks) { book ->
                        ListItem(
                            headlineContent = {
                                Text(titleOf(book), maxLines = 2, overflow = TextOverflow.Ellipsis)
                            },
                            supportingContent = {
                                val pos = remember(book.path, tick) {
                                    com.brahmadeo.supertonic.tts.utils.BookPositions.get(this@EbookLibraryActivity, java.io.File(book.path).name)
                                }
                                // how much of the book is read (its chapters are counted once, then kept)
                                var share by remember(book.path, tick) {
                                    mutableStateOf(com.brahmadeo.supertonic.tts.utils.BookProgress.savedShare(ctx, book.path))
                                }
                                LaunchedEffect(book.path, tick) {
                                    if (share == null && pos != null) {
                                        com.brahmadeo.supertonic.tts.utils.BookProgress.lengths(ctx, book.path)
                                        share = com.brahmadeo.supertonic.tts.utils.BookProgress.savedShare(ctx, book.path)
                                    }
                                }
                                Column {
                                    Text(if (pos != null && pos.quote.isNotBlank()) "▶ «" + pos.quote.trim().take(60) + "…»"
                                         else EbookManager.readableTitle(EbookManager.originalName(this@EbookLibraryActivity, book.path))
                                            ?: book.path.substringAfterLast('/'),
                                        maxLines = 1, overflow = TextOverflow.Ellipsis)
                                    com.brahmadeo.supertonic.tts.ui.voiceAheadStatus(book.path)?.let {
                                        Text(it, maxLines = 2, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.colorScheme.primary)
                                    }
                                    com.brahmadeo.supertonic.tts.ui.bookFileStatus(book.path)?.let {
                                        Text(it, maxLines = 3, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.colorScheme.primary)
                                    }
                                    share?.let { s ->
                                        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(top = 4.dp)) {
                                            LinearProgressIndicator(progress = { s }, modifier = Modifier.weight(1f).height(3.dp))
                                            Text(String.format(java.util.Locale.getDefault(), "  %.1f %%", s * 100f),
                                                style = MaterialTheme.typography.labelSmall)
                                        }
                                    }
                                }
                            },
                            leadingContent = {
                                // the book's cover (taken from it once and kept), else a book sign
                                var cover by remember(book.path) { mutableStateOf<android.graphics.Bitmap?>(null) }
                                LaunchedEffect(book.path) { cover = com.brahmadeo.supertonic.tts.utils.BookProgress.cover(ctx, book.path) }
                                Box(modifier = Modifier.width(48.dp).height(68.dp), contentAlignment = Alignment.Center) {
                                    val c = cover
                                    if (c != null) androidx.compose.foundation.Image(c.asImageBitmap(), contentDescription = null,
                                        contentScale = androidx.compose.ui.layout.ContentScale.Crop,
                                        modifier = Modifier.fillMaxSize().clip(MaterialTheme.shapes.extraSmall))
                                    else Icon(Icons.Default.Book, contentDescription = null)
                                }
                            },
                            trailingContent = {
                                Row {
                                    IconButton(onClick = { onTocClick(book) }) {
                                        Icon(Icons.Default.Toc, contentDescription = getString(R.string.player_toc))
                                    }
                                    // rename / delete: this button or a long press on the book
                                    Box {
                                        IconButton(onClick = { menuFor = book.path }) {
                                            Icon(Icons.Default.MoreVert, contentDescription = getString(R.string.library_actions))
                                        }
                                        DropdownMenu(expanded = menuFor == book.path, onDismissRequest = { menuFor = null }) {
                                            com.brahmadeo.supertonic.tts.ui.VoiceAheadItem(book.path) { menuFor = null }
                                            com.brahmadeo.supertonic.tts.ui.BookFileItem(book.path) { menuFor = null }
                                            DropdownMenuItem(text = { Text(getString(R.string.library_rename)) },
                                                onClick = { menuFor = null; renaming = book })
                                            DropdownMenuItem(text = { Text(getString(R.string.delete)) },
                                                onClick = { menuFor = null; deleting = book })
                                        }
                                    }
                                }
                            },
                            modifier = Modifier.combinedClickable(
                                onClick = { onBookClick(book) },
                                onLongClick = { menuFor = book.path }
                            )
                        )
                        HorizontalDivider()
                    }
                }
            }
        }
    }
}
