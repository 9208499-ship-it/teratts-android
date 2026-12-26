package com.brahmadeo.supertonic.tts
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.pdf.PdfRenderer
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.enableEdgeToEdge
import androidx.activity.compose.setContent
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.ui.res.stringResource
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.wrapContentHeight
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Description
import androidx.compose.material.icons.filled.Spellcheck
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Tab
import androidx.compose.material3.SecondaryTabRow
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import com.brahmadeo.supertonic.tts.ui.theme.SupertonicTheme
import com.brahmadeo.supertonic.tts.utils.EbookManager
import com.brahmadeo.supertonic.tts.utils.EbookParser
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.readium.r2.shared.publication.Link
import org.readium.r2.shared.publication.Publication
import org.readium.r2.shared.publication.services.positions
import org.readium.r2.shared.util.mediatype.MediaType
import java.io.File
import kotlin.math.max
import androidx.core.graphics.createBitmap

/** 2.37: «42 мин», «1 ч 05 мин». */
private fun hm(mins: Int): String = if (mins < 60) "$mins мин" else "${mins / 60} ч %02d мин".format(mins % 60)
/** 2.38: «55 с», then as [hm]. */
private fun dur(sec: Int): String = if (sec < 60) "$sec с" else hm(sec / 60)

class EbookOutlineActivity : ComponentActivity() {
    // 1.88: the app's own language on Android 12 and older
    override fun attachBaseContext(newBase: android.content.Context) =
        super.attachBaseContext(com.brahmadeo.supertonic.tts.utils.AppLanguage.wrap(newBase))

    private var bookPath: String? = null
    /** "Continue": the main screen starts reading right away, from the saved place. */
    private var autoPlay = false
    // 2.20: opened from the player while the voice reads — a chapter chosen is only looked at: the book's
    // chapter (the voice's) is not moved; the chapter's number goes back with the text
    private val lookOnly by lazy { intent.getBooleanExtra(EXTRA_LOOK, false) }
    private var lookChapter = -1
    private fun startOrLook(book: String, index: Int, text: String) {
        if (lookOnly) lookChapter = index
        else com.brahmadeo.supertonic.tts.utils.BookSession.start(this, book, index, text)
    }
    /** The book is continued at its saved place: the main screen opens the player there. */
    private var openPlayer = false


    private lateinit var ebookParser: EbookParser

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        ebookParser = EbookParser(this)

        val ebookPath = intent.getStringExtra(EXTRA_URI)
        if (ebookPath == null) {
            finish()
            return
        }

        val ebookFile = File(ebookPath)
        bookPath = ebookFile.absolutePath

        setContent {
            SupertonicTheme {
                OutlineScreen(
                    ebookFile = ebookFile,
                    onTextExtracted = { text ->
                        // a chapter has just started a book session; pages picked by hand
                        // (PDF) do not continue into the book, so the session ends
                        if (!lookOnly && !com.brahmadeo.supertonic.tts.utils.BookSession.matches(this, text)) {
                            com.brahmadeo.supertonic.tts.utils.BookSession.clear(this)
                        }
                        val resultIntent = Intent()
                        resultIntent.putExtra(EXTRA_TEXT, com.brahmadeo.supertonic.tts.utils.TextHandoff.wrap(this, text))
                        resultIntent.putExtra("auto_play", autoPlay)
                        resultIntent.putExtra("open_player", openPlayer)
                        if (lookOnly) resultIntent.putExtra(EXTRA_LOOK_CHAPTER, lookChapter)
                        setResult(RESULT_OK, resultIntent)
                        finish()
                    },
                    onBack = { finish() }
                )
            }
        }
    }

    @OptIn(ExperimentalMaterial3Api::class, androidx.compose.foundation.ExperimentalFoundationApi::class)
    @Composable
    fun OutlineScreen(
        ebookFile: File,
        onTextExtracted: (String) -> Unit,
        onBack: () -> Unit
    ) {
        var publication by remember { mutableStateOf<Publication?>(null) }
        var isLoading by remember { mutableStateOf(true) }
        var isExtracting by remember { mutableStateOf(false) }
        // «Сохранить исправленную книгу»: what the overlay says while the book is gone through
        var fixSaving by remember { mutableStateOf<String?>(null) }
        var selectedTabIndex by remember { mutableIntStateOf(0) }
        
        var isPdf by remember { mutableStateOf(ebookFile.extension.lowercase() == "pdf") }

        LaunchedEffect(ebookFile) {
            val result = ebookParser.openPublication(ebookFile)
            publication = result.getOrNull()
            isLoading = false
            if (publication == null) {
                Toast.makeText(this@EbookOutlineActivity, getString(R.string.book_open_failed), Toast.LENGTH_SHORT).show()
                onBack()
            } else {
                // Better detection using Readium metadata
                val conformsToPdf = publication?.metadata?.conformsTo?.contains(Publication.Profile.PDF) == true
                val isPdfMediaType = publication?.readingOrder?.firstOrNull()?.mediaType?.matches(MediaType.PDF) == true
                
                if (conformsToPdf || isPdfMediaType) {
                    isPdf = true
                }

                // the book's own title; for a book without one — the name its file had on the phone
                // (the name the reader gave it first; a title in a broken encoding is fixed or skipped)
                val title = EbookManager.customName(this@EbookOutlineActivity, ebookFile.absolutePath)
                    ?: EbookManager.readableTitle(publication?.metadata?.title?.takeIf { !it.startsWith("book_") })
                    ?: EbookManager.readableTitle(EbookManager.originalName(this@EbookOutlineActivity, ebookFile.absolutePath))
                    ?: EbookManager.originalName(this@EbookOutlineActivity, ebookFile.absolutePath)
                    ?: ebookFile.nameWithoutExtension
                EbookManager.addBook(this@EbookOutlineActivity, title, ebookFile.absolutePath)
                if (isPdf) selectedTabIndex = 1 // Default to Pages for PDF
                // opened from the library: straight to the place where the book was left
                val pub = publication
                val book = bookPath
                val saved = book?.let { com.brahmadeo.supertonic.tts.utils.BookPositions.get(this@EbookOutlineActivity, File(it).name) }
                // 3.15: a book with nothing to choose from (a .txt without headings: the contents were a lone «1»,
                // taken for a book that does not open) goes straight to its text; the list icon still shows it
                val toContents = intent.hasExtra(EXTRA_CONTINUE) && !intent.getBooleanExtra(EXTRA_CONTINUE, false)
                val plain = pub != null && (pub.readingOrder.size == 1 || pub.tableOfContents.isNotEmpty() &&
                    pub.tableOfContents.all { l -> l.children.isEmpty() && l.title?.trim()?.toIntOrNull() != null })
                val chapter = when {
                    lookOnly || toContents || isPdf || pub == null -> -1
                    intent.getBooleanExtra(EXTRA_CONTINUE, false) && saved != null && saved.chapter in pub.readingOrder.indices -> saved.chapter
                    plain -> saved?.chapter?.takeIf { it in pub.readingOrder.indices } ?: 0
                    else -> -1
                }
                if (chapter >= 0 && pub != null && book != null) {
                    isExtracting = true
                    val text = ebookParser.extractText(pub, pub.readingOrder[chapter]).getOrNull()
                    isExtracting = false
                    if (!text.isNullOrBlank()) {
                        startOrLook(book, chapter, text)
                        openPlayer = true
                        onTextExtracted(text)
                    }
                }
            }
        }

        Scaffold(
            topBar = {
                Column {
                    TopAppBar(
                        title = { Text(EbookManager.customName(this@EbookOutlineActivity, ebookFile.absolutePath)
                            ?: EbookManager.readableTitle(publication?.metadata?.title)
                            ?: EbookManager.originalName(this@EbookOutlineActivity, ebookFile.absolutePath)
                            ?: getString(R.string.outline_book), maxLines = 1, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis) },
                        navigationIcon = {
                            IconButton(onClick = onBack) {
                                Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back")
                            }
                        },
                        actions = {
                            val pub = publication
                            if (!isLoading && pub != null) {
                                IconButton(enabled = fixSaving == null, onClick = {
                                    saveFixedBook(ebookFile, pub, isPdf) { fixSaving = it }
                                }) {
                                    Icon(Icons.Default.Spellcheck,
                                        contentDescription = getString(R.string.book_fix_save))
                                }
                            }
                        }
                    )
                    if (!isLoading && publication != null) {
                        SecondaryTabRow(selectedTabIndex = selectedTabIndex) {
                            Tab(
                                selected = selectedTabIndex == 0,
                                onClick = { selectedTabIndex = 0 },
                                text = { Text(getString(R.string.outline_chapters)) }
                            )
                            if (isPdf) {
                                Tab(
                                    selected = selectedTabIndex == 1,
                                    onClick = { selectedTabIndex = 1 },
                                    text = { Text(getString(R.string.outline_pages)) }
                                )
                            }
                        }
                    }
                }
            }
        ) { paddingValues ->
            Box(modifier = Modifier.fillMaxSize().padding(paddingValues)) {
                if (isLoading) {
                    CircularProgressIndicator(modifier = Modifier.align(Alignment.Center))
                } else if (publication != null) {
                    when (selectedTabIndex) {
                        0 -> ChapterTab(publication!!, onTextExtracted) { isExtracting = it }
                        1 -> PagesTab(ebookFile, publication!!, isPdf, onTextExtracted) { isExtracting = it }
                    }
                }

                if (isExtracting || fixSaving != null) {
                    Surface(
                        modifier = Modifier.fillMaxSize(),
                        color = MaterialTheme.colorScheme.surface.copy(alpha = 0.8f)
                    ) {
                        Column(
                            modifier = Modifier.fillMaxSize(),
                            verticalArrangement = Arrangement.Center,
                            horizontalAlignment = Alignment.CenterHorizontally
                        ) {
                            CircularProgressIndicator()
                            Spacer(modifier = Modifier.height(16.dp))
                            Text(fixSaving ?: getString(R.string.outline_opening), fontWeight = FontWeight.Bold)
                        }
                    }
                }
            }
        }
    }

    /** «Сохранить исправленную книгу» (BookFixExport); [status] — the overlay's words, null when done. */
    private fun saveFixedBook(file: File, publication: Publication, isPdf: Boolean, status: (String?) -> Unit) {
        val ctx = this@EbookOutlineActivity
        if (!com.brahmadeo.supertonic.tts.utils.WordFixer.available(ctx)) {
            Toast.makeText(ctx, getString(R.string.book_fix_no_dict), Toast.LENGTH_LONG).show()
            return
        }
        val title = EbookManager.customName(ctx, file.absolutePath)
            ?: EbookManager.readableTitle(publication.metadata.title?.takeIf { !it.startsWith("book_") })
            ?: EbookManager.readableTitle(EbookManager.originalName(ctx, file.absolutePath))
            ?: file.nameWithoutExtension
        status(getString(R.string.book_fix_saving, 0))
        CoroutineScope(Dispatchers.Main).launch {
            val result = com.brahmadeo.supertonic.tts.utils.BookFixExport.save(ctx, file, publication, title, isPdf) { done, all ->
                val pct = if (all > 0) done * 100 / all else 0
                runOnUiThread { status(getString(R.string.book_fix_saving, pct)) }
            }
            status(null)
            result.onSuccess {
                Toast.makeText(ctx, getString(R.string.book_fix_saved, it.fixes, it.folder), Toast.LENGTH_LONG).show()
            }.onFailure {
                Toast.makeText(ctx, getString(R.string.book_fix_failed), Toast.LENGTH_LONG).show()
            }
        }
    }

    @Composable
    fun ChapterTab(
        publication: Publication,
        onTextExtracted: (String) -> Unit,
        setExtracting: (Boolean) -> Unit
    ) {
        val toc = publication.tableOfContents
        val links = toc.ifEmpty { publication.readingOrder }
        
        // "Continue where I stopped": the book's saved place (chapter + quote), as reading apps offer
        val book = bookPath
        val saved = book?.let { com.brahmadeo.supertonic.tts.utils.BookPositions.get(this@EbookOutlineActivity, java.io.File(it).name) }
        // The chapter being read, marked in the list (and the list opens at it): after falling
        // asleep one taps the chapter above it, without hunting for it
        val order = publication.readingOrder
        val reading = run {
            val session = com.brahmadeo.supertonic.tts.utils.BookSession
            if (book != null && session.currentPath(this@EbookOutlineActivity) == book) session.currentIndex(this@EbookOutlineActivity)
            else saved?.chapter ?: -1
        }
        val current: Link? = remember(publication, reading) {
            if (reading < 0) null else {
                // the contents entry of that chapter; if it has none, the last entry before it
                var best: Link? = null
                var bestIdx = -1
                for (l in links.flatMap { listOf(it) + it.children }) {
                    val path = l.url().toString().substringBefore('#')
                    val i = order.indexOfFirst { sameResource(it.url().toString().substringBefore('#'), path) }
                    if (i in 0..reading && i > bestIdx) { best = l; bestIdx = i }
                }
                best
            }
        }
        // 2.37 (as Libby shows what is downloaded): the chapters made for the voice chosen now, and how long the
        // made audio lasts on from the place reached — e.g. before a trip
        var ready by remember(publication) { mutableStateOf<Map<Int, Double>?>(null) }
        // 2.38: chapters with no words (a picture, a blank page): the voice passes them by — so does the count
        var wordless by remember(publication) { mutableStateOf<Set<Int>>(emptySet()) }
        LaunchedEffect(publication, book) {
            if (book == null) return@LaunchedEffect
            ready = kotlinx.coroutines.withContext(Dispatchers.IO) {
                try {
                    val ctx = this@EbookOutlineActivity
                    val voice = com.brahmadeo.supertonic.tts.utils.BookPrep.voicePathFor(ctx, book)
                    val lang = ctx.getSharedPreferences("SupertonicPrefs", MODE_PRIVATE).getString("last_lang", "ru") ?: "ru"
                    val all = com.brahmadeo.supertonic.tts.utils.BookSession.chaptersWithTitles(ctx, book)
                    // 2.42: what the voice passes by: a page without words, and a page so short the reading skips it
                    // (a cover, a picture: it is not among the chapters at all — 2.41 broke the count there). A short
                    // chapter the voice does read (with words, not made) breaks it, as it should.
                    val listed = all.map { it.index }.toSet()
                    wordless = all.filter { c -> c.text.none { it.isLetterOrDigit() } }.map { it.index }.toSet() +
                        order.indices.filter { it !in listed }
                    all.mapNotNull { c ->
                        com.brahmadeo.supertonic.tts.utils.BookPrep.readySeconds(ctx, book, c.text, voice, lang)?.let { c.index to it }
                    }.toMap()
                } catch (e: Exception) { emptyMap() }
            }
        }
        val bookPace = book?.let {
            com.brahmadeo.supertonic.tts.utils.BookVoice.get(this, java.io.File(it).name)?.speed
        }
        val defaultPace = getSharedPreferences("SupertonicPrefs", MODE_PRIVATE).getFloat("last_speed", 1f)
        val pace = bookPace?.takeIf { it in 0.3f..3f } ?: defaultPace.takeIf { it in 0.3f..3f } ?: 1f
        fun indexOf(l: Link): Int {
            val path = l.url().toString().substringBefore('#')
            return order.indexOfFirst { sameResource(it.url().toString().substringBefore('#'), path) }
        }
        val topIndex = links.indexOfFirst { it === current || it.children.any { c -> c === current } }
        val listState = androidx.compose.foundation.lazy.rememberLazyListState(
            initialFirstVisibleItemIndex = if (topIndex < 0) 0
                else (topIndex + (if (book != null && saved != null) 1 else 0) - 2).coerceAtLeast(0))
        LazyColumn(state = listState, modifier = Modifier.fillMaxSize()) {
            if (book != null) item {
                val r = ready
                val line = when {
                    r == null -> "Смотрю, какие главы уже озвучены…"
                    r.isEmpty() -> "Для выбранного голоса готовых глав нет: книга читается вживую."
                    else -> {
                        // on from the place reached: the rest of its chapter, then the next ones while they are made
                        val from = if (reading >= 0) reading else 0
                        var sec = 0.0
                        var i = from
                        while (i < order.size) {
                            val d = r[i] ?: if (i in wordless) { i++; continue } else break
                            sec += if (i == reading && saved?.chapter == reading) d * (1f - saved!!.progression.coerceIn(0f, 1f)) else d
                            i++
                        }
                        // 2.38: under a minute in seconds (55 s showed as «нет»)
                        val left = (sec / pace).toInt()
                        (if (left > 0) "Готово ещё ${dur(left)} подряд от текущего места" else "С текущего места готового звука нет") +
                            " · всего готово глав: ${r.size} из ${order.size}"
                    }
                }
                Text(line, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp))
            }
            if (book != null && saved != null && saved.chapter in publication.readingOrder.indices) {
                item {
                    val link = publication.readingOrder[saved.chapter]
                    ListItem(
                        headlineContent = { Text(stringResource(R.string.outline_continue), style = MaterialTheme.typography.titleMedium) },
                        supportingContent = {
                            Text((link.title ?: stringResource(R.string.outline_chapter_n, saved.chapter + 1)) +
                                ": «" + saved.quote.take(50) + "…»", maxLines = 2, overflow = TextOverflow.Ellipsis)
                        },
                        modifier = Modifier.clickable {
                            setExtracting(true)
                            CoroutineScope(Dispatchers.Main).launch {
                                val result = ebookParser.extractText(publication, link)
                                setExtracting(false)
                                result.onSuccess { text ->
                                    if (text.isBlank()) return@onSuccess
                                    startOrLook(book, saved.chapter, text)
                                    autoPlay = true
                                    openPlayer = true
                                    onTextExtracted(text)
                                }.onFailure {
                                    android.widget.Toast.makeText(this@EbookOutlineActivity, getString(R.string.book_open_failed),
                                        android.widget.Toast.LENGTH_SHORT).show()
                                }
                            }
                        }
                    )
                }
            }
            items(links) { link ->
                ChapterItem(link, publication, onTextExtracted, setExtracting, current = link === current,
                    readySec = ready?.get(indexOf(link))?.div(pace))
                link.children.forEach { child ->
                    ChapterItem(child, publication, onTextExtracted, setExtracting, level = 1, current = child === current,
                        readySec = ready?.get(indexOf(child))?.div(pace))
                }
            }
        }
    }

    /** The contents and the reading order may spell one file differently. */
    private fun sameResource(a: String, b: String) =
        a == b || a.endsWith("/$b") || b.endsWith("/$a") ||
            a.substringAfterLast('/') == b.substringAfterLast('/')

    @Composable
    fun ChapterItem(
        link: Link,
        publication: Publication,
        onTextExtracted: (String) -> Unit,
        setExtracting: (Boolean) -> Unit,
        level: Int = 0,
        current: Boolean = false,
        // 2.37: the chapter's made audio for the voice chosen now (seconds at today's pace); null — not made
        readySec: Double? = null
    ) {
        val readyText = readySec?.let { "✓ озвучена · " + dur(maxOf(1, it.toInt())) }
        val readingNow: (@Composable () -> Unit)? = if (current || readyText != null) {
            {
                Text(listOfNotNull(if (current) stringResource(R.string.outline_reading_now) else null, readyText).joinToString(" · "),
                    style = MaterialTheme.typography.bodySmall,
                    color = if (current) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.primary,
                    modifier = Modifier.padding(start = (level * 16).dp))
            }
        } else null
        ListItem(
            headlineContent = { 
                Text(
                    text = (if (current) "▶ " else "") + (link.title ?: link.href.toString()),
                    maxLines = 1, 
                    overflow = TextOverflow.Ellipsis,
                    fontWeight = if (current) FontWeight.Bold else null,
                    color = if (current) MaterialTheme.colorScheme.onPrimaryContainer else androidx.compose.ui.graphics.Color.Unspecified,
                    modifier = Modifier.padding(start = (level * 16).dp)
                ) 
            },
            supportingContent = readingNow,
            colors = if (current) androidx.compose.material3.ListItemDefaults.colors(
                containerColor = MaterialTheme.colorScheme.primaryContainer) else androidx.compose.material3.ListItemDefaults.colors(),
            modifier = Modifier.clickable {
                setExtracting(true)
                CoroutineScope(Dispatchers.Main).launch {
                    val result = ebookParser.extractText(publication, link)
                    setExtracting(false)
                    result.onSuccess { text ->
                        if (text.isBlank()) {
                            Toast.makeText(this@EbookOutlineActivity, getString(R.string.footnotes_inline), Toast.LENGTH_SHORT).show()
                            return@onSuccess
                        }
                        // remember the book and the chapter: the next one follows by itself
                        val order = publication.readingOrder
                        val path = link.url().toString().substringBefore('#')
                        // the TOC and the reading order may spell one file differently
                        fun sameResource(a: String, b: String) =
                            a == b || a.endsWith("/$b") || b.endsWith("/$a") ||
                                a.substringAfterLast('/') == b.substringAfterLast('/')
                        val index = order.indexOfFirst { sameResource(it.url().toString().substringBefore('#'), path) }
                        if (index < 0) {
                            com.brahmadeo.supertonic.tts.utils.BookSession.log(this@EbookOutlineActivity,
                                "chapter not found in reading order: toc=$path; order=" +
                                    order.take(5).joinToString { it.url().toString() })
                        }
                        val book = bookPath
                        if (index >= 0 && book != null) {
                            startOrLook(book, index, text)
                        }
                        onTextExtracted(text)
                    }
                        .onFailure { Toast.makeText(this@EbookOutlineActivity, it.message, Toast.LENGTH_SHORT).show() }
                }
            }
        )
    }

    @OptIn(ExperimentalMaterial3Api::class, androidx.compose.foundation.ExperimentalFoundationApi::class)
    @Composable
    fun PagesTab(
        file: File,
        publication: Publication,
        isPdf: Boolean,
        onTextExtracted: (String) -> Unit,
        setExtracting: (Boolean) -> Unit
    ) {
        var pageCount by remember { mutableIntStateOf(0) }
        val selectedPages = remember { mutableStateListOf<Int>() }
        var showPagePreviewDialog by remember { mutableStateOf(false) }
        var previewPageIndex by remember { mutableIntStateOf(0) }
        var multiSelectMode by remember { mutableStateOf(false) }

        LaunchedEffect(publication) {
            pageCount = publication.positions().size
        }

        Box(modifier = Modifier.fillMaxSize()) {
            LazyVerticalGrid(
                columns = GridCells.Fixed(2),
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(16.dp, 16.dp, 16.dp, max(if (selectedPages.isNotEmpty()) 80 else 16, 16).dp),
                horizontalArrangement = Arrangement.spacedBy(16.dp),
                verticalArrangement = Arrangement.spacedBy(16.dp)
            ) {
                items(pageCount) { index ->
                    PageThumbnailItem(
                        file = file,
                        pageIndex = index,
                        isPdf = isPdf,
                        isSelected = selectedPages.contains(index),
                        multiSelectMode = multiSelectMode,
                        onClick = { 
                            if (multiSelectMode) {
                                if (selectedPages.contains(index)) selectedPages.remove(index) else selectedPages.add(index)
                            } else {
                                previewPageIndex = index
                                showPagePreviewDialog = true
                            }
                        },
                        onLongClick = {
                            multiSelectMode = !multiSelectMode
                            if (!multiSelectMode) selectedPages.clear()
                            if (multiSelectMode && !selectedPages.contains(index)) selectedPages.add(index)
                        }
                    )
                }
            }

            if (selectedPages.isNotEmpty()) {
                Button(
                    onClick = {
                        setExtracting(true)
                        multiSelectMode = false
                        CoroutineScope(Dispatchers.Main).launch {
                            val result = ebookParser.extractPages(file, publication, selectedPages.toList())
                            setExtracting(false)
                            selectedPages.clear()
                            result.onSuccess { onTextExtracted(it) }
                                .onFailure { Toast.makeText(this@EbookOutlineActivity, it.message, Toast.LENGTH_SHORT).show() }
                        }
                    },
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .padding(bottom = 16.dp)
                        .fillMaxWidth(0.8f)
                ) {
                    Text(getString(R.string.outline_load_pages, selectedPages.size))
                }
            }
        }
        
        if (showPagePreviewDialog) {
            PagePreviewDialog(
                file = file,
                pageIndex = previewPageIndex,
                isPdf = isPdf,
                onDismiss = { showPagePreviewDialog = false },
                onLoadPage = { pageIndexToLoad ->
                    showPagePreviewDialog = false
                    setExtracting(true)
                    CoroutineScope(Dispatchers.Main).launch {
                        val result = ebookParser.extractPages(file, publication, listOf(pageIndexToLoad))
                        setExtracting(false)
                        result.onSuccess { onTextExtracted(it) }
                            .onFailure { Toast.makeText(this@EbookOutlineActivity, it.message, Toast.LENGTH_SHORT).show() }
                    }
                }
            )
        }
    }

    @OptIn(ExperimentalMaterial3Api::class)
    @Composable
    fun PagePreviewDialog(
        file: File,
        pageIndex: Int,
        isPdf: Boolean,
        onDismiss: () -> Unit,
        onLoadPage: (Int) -> Unit
    ) {
        val windowInfo = LocalWindowInfo.current
        val density = LocalDensity.current
        val maxHeight = with(density) { windowInfo.containerSize.height.toDp() }

        var thumbnail by remember { mutableStateOf<Bitmap?>(null) }
        var isLoadingPreview by remember { mutableStateOf(true) }

        LaunchedEffect(file, pageIndex) {
            if (!isPdf) {
                isLoadingPreview = false
                return@LaunchedEffect
            }
            isLoadingPreview = true
            withContext(Dispatchers.IO) {
                try {
                    val pfd = ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
                    val renderer = PdfRenderer(pfd)
                    val page = renderer.openPage(pageIndex)
                    val bitmap = createBitmap(page.width, page.height)
                    page.render(bitmap, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                    thumbnail = bitmap
                    page.close()
                    renderer.close()
                    pfd.close()
                } catch (e: Exception) {
                    e.printStackTrace()
                    thumbnail = null
                } finally {
                    isLoadingPreview = false
                }
            }
        }
        
        Dialog(onDismissRequest = onDismiss) {
            Card(
                modifier = Modifier.fillMaxWidth().wrapContentHeight(),
                shape = RoundedCornerShape(8.dp)
            ) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    Text(getString(R.string.outline_page_n, pageIndex + 1), style = MaterialTheme.typography.headlineSmall)
                    Spacer(modifier = Modifier.height(16.dp))
                    
                    if (isLoadingPreview) {
                        CircularProgressIndicator(modifier = Modifier.size(48.dp))
                    } else if (thumbnail != null) {
                        Image(
                            bitmap = thumbnail!!.asImageBitmap(),
                            contentDescription = "Page ${pageIndex + 1}",
                            modifier = Modifier.fillMaxWidth().heightIn(max = maxHeight * 0.6f),
                            contentScale = ContentScale.FillWidth
                        )
                    } else if (!isPdf) {
                        Column(horizontalAlignment = Alignment.CenterHorizontally) {
                            Icon(
                                imageVector = Icons.Default.Description,
                                contentDescription = null,
                                modifier = Modifier.size(64.dp),
                                tint = MaterialTheme.colorScheme.primary.copy(alpha = 0.5f)
                            )
                            Spacer(modifier = Modifier.height(8.dp))
                            Text(getString(R.string.outline_preview_na), style = MaterialTheme.typography.bodyMedium)
                        }
                    } else {
                        Text(getString(R.string.outline_preview_error), color = MaterialTheme.colorScheme.error)
                    }
                    
                    Spacer(modifier = Modifier.height(16.dp))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceAround
                    ) {
                        TextButton(onClick = onDismiss) { Text(getString(R.string.cancel_action)) }
                        Button(onClick = { onLoadPage(pageIndex) }) { Text(getString(R.string.outline_load_page)) }
                    }
                }
            }
        }
    }


    @OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
    @Composable
    fun PageThumbnailItem(
        file: File,
        pageIndex: Int,
        isPdf: Boolean,
        isSelected: Boolean,
        multiSelectMode: Boolean,
        onClick: () -> Unit,
        onLongClick: () -> Unit
    ) {
        var thumbnail by remember { mutableStateOf<Bitmap?>(null) }

        if (isPdf) {
            LaunchedEffect(file, pageIndex) {
                withContext(Dispatchers.IO) {
                    try {
                        val pfd = ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
                        val renderer = PdfRenderer(pfd)
                        val page = renderer.openPage(pageIndex)
                        val bitmap = createBitmap(300, 400)
                        page.render(bitmap, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                        thumbnail = bitmap
                        page.close()
                        renderer.close()
                        pfd.close()
                    } catch (e: Exception) {
                        e.printStackTrace()
                    }
                }
            }
        }

        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            modifier = Modifier.combinedClickable(
                onClick = onClick,
                onLongClick = onLongClick
            )
        ) {
            Box(
                modifier = Modifier
                    .aspectRatio(0.75f)
                    .clip(RoundedCornerShape(8.dp))
                    .background(MaterialTheme.colorScheme.surfaceVariant)
                    .border(
                        width = if (isSelected || multiSelectMode) 3.dp else 1.dp,
                        color = when {
                            isSelected -> MaterialTheme.colorScheme.primary
                            multiSelectMode -> MaterialTheme.colorScheme.secondary
                            else -> MaterialTheme.colorScheme.outline
                        },
                        shape = RoundedCornerShape(8.dp)
                    )
            ) {
                if (isPdf) {
                    thumbnail?.let {
                        Image(
                            bitmap = it.asImageBitmap(),
                            contentDescription = "Page ${pageIndex + 1}",
                            modifier = Modifier.fillMaxSize(),
                            contentScale = ContentScale.Crop
                        )
                    } ?: CircularProgressIndicator(
                        modifier = Modifier.size(24.dp).align(Alignment.Center),
                        strokeWidth = 2.dp
                    )
                } else {
                    Icon(
                        imageVector = Icons.Default.Description,
                        contentDescription = null,
                        modifier = Modifier.size(32.dp).align(Alignment.Center),
                        tint = MaterialTheme.colorScheme.primary.copy(alpha = 0.5f)
                    )
                }
                
                if (isSelected) {
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .background(MaterialTheme.colorScheme.primary.copy(alpha = 0.2f))
                    )
                    Icon(
                        imageVector = Icons.Default.CheckCircle,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.align(Alignment.TopEnd).padding(4.dp)
                    )
                } else if (multiSelectMode) {
                    Icon(
                        imageVector = Icons.Default.Check,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.secondary,
                        modifier = Modifier.align(Alignment.TopEnd).padding(4.dp)
                    )
                }
            }
            Text(
                text = "${pageIndex + 1}",
                style = MaterialTheme.typography.labelMedium,
                modifier = Modifier.padding(top = 4.dp)
            )
        }
    }

    companion object {
        const val EXTRA_URI = "ebook_uri"
        const val EXTRA_TEXT = "extracted_text"
        const val EXTRA_CONTINUE = "continue_book"
        const val EXTRA_LOOK = "look_only"
        const val EXTRA_LOOK_CHAPTER = "look_chapter"
    }
}
