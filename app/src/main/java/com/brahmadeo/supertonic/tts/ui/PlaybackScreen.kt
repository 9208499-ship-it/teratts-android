package com.brahmadeo.supertonic.tts.ui

import androidx.compose.animation.animateColorAsState
import com.brahmadeo.supertonic.tts.utils.mainPhrase
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.contentDescription
import com.brahmadeo.supertonic.tts.utils.ListeningProgress
import androidx.compose.foundation.clickable
import androidx.compose.ui.graphics.luminance
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.interaction.collectIsDraggedAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.List
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.MoreHoriz
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.LockOpen
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.FastForward
import androidx.compose.material.icons.filled.FastRewind
import androidx.compose.material.icons.filled.Replay
import androidx.compose.material.icons.filled.Replay5
import androidx.compose.material.icons.filled.Replay10
import androidx.compose.material.icons.filled.Replay30
import androidx.compose.material.icons.filled.Forward5
import androidx.compose.material.icons.filled.Forward10
import androidx.compose.material.icons.filled.Forward30
import androidx.compose.material.icons.automirrored.filled.VolumeUp
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.People
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Save
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.SkipNext
import androidx.compose.material.icons.filled.SkipPrevious
import androidx.compose.material.icons.filled.Speed
import androidx.compose.material.icons.filled.Subject
import androidx.compose.material.icons.filled.Toc
import androidx.compose.material.icons.filled.Timer
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowLeft
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.zIndex
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.gestures.animateScrollBy
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.waitForUpOrCancellation
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.em
import androidx.compose.ui.unit.sp
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.ParagraphStyle
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextIndent
import androidx.compose.ui.text.withStyle
import com.brahmadeo.supertonic.tts.R as AppR
import com.brahmadeo.supertonic.tts.ui.components.IndeterminateWavyProgressIndicator
import com.brahmadeo.supertonic.tts.ui.components.WavyCircularProgressIndicator

private fun formatTime(seconds: Int): String {
    val s = seconds.coerceAtLeast(0)
    val h = s / 3600
    val m = (s % 3600) / 60
    val sec = s % 60
    return if (h > 0) String.format(java.util.Locale.US, "%d:%02d:%02d", h, m, sec)
    else String.format(java.util.Locale.US, "%02d:%02d", m, sec)
}

/**
 * The chapter laid out as a book page: its own paragraphs, and for every spoken
 * phrase (chunk) where it lies in the text. null when the phrases cannot be found
 * in the text — then the player falls back to the list of phrases.
 */
private class BookPage(val text: String, val paragraphs: List<IntRange>, val ranges: List<IntRange?>) {
    private val starts = IntArray(paragraphs.size) { paragraphs[it].first }
    val paraOfChunk: IntArray = IntArray(ranges.size).also { a ->
        var last = 0
        for (i in ranges.indices) { ranges[i]?.let { last = paraAt(it.first) }; a[i] = last }
    }
    /** chunk indices per paragraph: tap on a paragraph without phrases → the next one */
    fun paraAt(abs: Int): Int {
        var lo = 0
        var hi = starts.size - 1
        var ans = 0
        while (lo <= hi) {
            val mid = (lo + hi) ushr 1
            if (starts[mid] <= abs) { ans = mid; lo = mid + 1 } else hi = mid - 1
        }
        return ans
    }
    /** the phrase at this place of the text (or the nearest one after it) */
    fun chunkAt(abs: Int): Int {
        var best = -1
        for (i in ranges.indices) {
            val r = ranges[i] ?: continue
            if (abs in r) return i
            if (r.first > abs) return if (best >= 0 && abs - (ranges[best]?.last ?: 0) < r.first - abs) best else i
            best = i
        }
        return best.coerceAtLeast(0)
    }
}

private fun bookPageOf(text: String, sentences: List<String>): BookPage? {
    if (text.isBlank() || sentences.isEmpty()) return null
    val ranges = try {
        com.brahmadeo.supertonic.tts.utils.DialogueAnalyzer2.locateRanges(text, sentences)
    } catch (e: Throwable) { return null }
    if (ranges.count { it == null } > sentences.size / 5) return null
    val paras = ArrayList<IntRange>()
    var s = 0
    for (i in 0..text.length) {
        if (i == text.length || text[i] == '\n') {
            var a = s
            var b = i - 1
            while (a <= b && text[a].isWhitespace()) a++
            while (b >= a && text[b].isWhitespace()) b--
            if (a <= b) paras.add(a..b)
            s = i + 1
        }
    }
    if (paras.isEmpty()) return null
    // 3.21: before Android 13 the system breaks no Russian words: the places are marked here
    if (android.os.Build.VERSION.SDK_INT < 33 && BookFont.isCyrillic(text)) {
        val (marked, at) = com.brahmadeo.supertonic.tts.utils.SoftHyphens.mark(text)
        fun to(r: IntRange) = at[r.first.coerceIn(0, text.length)]..at[r.last.coerceIn(0, text.length)]
        return BookPage(marked, paras.map { to(it) }, ranges.map { r -> r?.let { to(it) } })
    }
    return BookPage(text, paras, ranges)
}

/** The part [sub] of phrase [chunk] (lying at [r] in [text]) — found in the text by letters. */
private fun mapSub(text: String, r: IntRange, chunk: String, sub: IntRange): IntRange? {
    fun lettersBefore(end: Int): Int {
        var n = 0
        for (k in 0 until end.coerceAtMost(chunk.length)) if (chunk[k].isLetterOrDigit()) n++
        return n
    }
    val a = lettersBefore(sub.first)
    val b = lettersBefore(sub.last + 1)
    if (b <= a) return null
    var cnt = 0
    var start = -1
    for (i in r) {
        if (i >= text.length) break
        if (text[i].isLetterOrDigit()) {
            if (cnt == a && start < 0) start = i
            cnt++
            if (cnt == b) return start..i
        }
    }
    return if (start >= 0) start..r.last else null
}

/**
 * The player, laid out like a reader app: the chapter as a book page (paragraphs,
 * serif type, the phrase being read shaded, the page turns after the voice), a
 * thin progress line with the time left, one compact row of controls. Tap a place
 * in the text: read from there; long press: who says this line. The karaoke view
 * (one big phrase) is one button away.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PlaybackScreen(
    sentences: List<String>,
    chapterText: String = "",   // 2.08: «Исправить только здесь» is kept for this book and chapter
    currentIndex: Int,
    isPlaying: Boolean,
    isServiceActive: Boolean,
    isExporting: Boolean,
    exportCurrent: Int,
    exportTotal: Int,
    exportNote: String? = null,
    onBackClick: () -> Unit,
    onItemClick: (Int) -> Unit,
    onPlayPauseClick: () -> Unit,
    onStopClick: () -> Unit,
    onExportClick: () -> Unit,
    onCancelExportClick: () -> Unit,
    speed: Float = 1.0f,
    onSpeedChange: (Float) -> Unit = {},
    onPrevClick: () -> Unit = {},
    onNextClick: () -> Unit = {},
    onCharactersClick: () -> Unit = {},
    onWordsClick: (() -> Unit)? = null,
    onSentenceLongClick: (Int) -> Unit = {},
    currentFraction: Float = -1f,     // share of the current phrase heard; < 0 = no word highlight
    text: String = "",                // the whole chapter, for the book page
    title: String = "",               // shown in the top bar (the chapter's first line)
    // a book: its contents and the chapters around this one (null — not a book)
    onToc: (() -> Unit)? = null,
    onPrevChapter: (() -> Unit)? = null,
    // 2.09: a step past the chapter's start / end goes on in the chapter before / after; [pick] gives
    // the phrase to start from in it (from its text and phrases)
    onCrossChapter: ((dir: Int, pick: (String, List<String>) -> Int) -> Unit)? = null,
    onNextChapter: (() -> Unit)? = null,
    // sleep timer: minutes left, SleepTimer.CHAPTER_END, or null (off); set: minutes / CHAPTER_END / 0
    sleepLeft: Int? = null,
    onSleepTimer: (Int) -> Unit = {},
    // 2.00: the phrase of this text where the timer was started (-1 — not here), and «back there» (null — no mark)
    sleepMark: Int = -1,
    onSleepMark: (() -> Unit)? = null,
    // a double tap on a word of the book page: its stress, for the user's dictionary
    onWordDoubleTap: (String, List<String>, List<String>) -> Unit = { _, _, _ -> },
    // search the whole book (null — not a book)
    onSearch: (() -> Unit)? = null,
    // the chapter's number in the book and how many there are ("3/37"), null — not a book / not known yet
    chapterNumber: Pair<Int, Int>? = null,
    // the share of the whole book read at a share (0..1) of this chapter, null — not known
    bookShare: ((Float) -> Float?)? = null,
    // stop reading aloud but stay with the text (the reader goes on by eye)
    onStopReading: () -> Unit = onStopClick,
    // all the settings / straight to "Голос и модель"
    onSettings: () -> Unit = {},
    onVoiceSettings: () -> Unit = onSettings,
    // the reading's sheet (⚙ on the panel): the voice now (its file), choosing a voice / the model / the roles
    voiceNow: String = "",
    onVoicePick: (String) -> Unit = {},
    onEngine: (String) -> Unit = {},
    onRoles: (Boolean) -> Unit = {},
    onFootnotes: (Boolean) -> Unit = {},
    onPocketVariant: (String) -> Unit = {},
    // ★: phrase i to the book's quotes; the list of the quotes
    onQuote: ((Int) -> Unit)? = null,
    onQuotes: (() -> Unit)? = null,
    // read by eye: the phrase at the top after scrolling / turning a page by hand (kept as the book's place)
    onEyePlace: (Int) -> Unit = {},
    // bumped when a place in this chapter is chosen (search, contents, a quote): the screen goes to it
    jumpSeq: Int = 0,
    // 2.17: another chapter is looked at while the voice reads its own; past the last page (to look on);
    // «К голосу» back to the voice's chapter; «Читать отсюда» — the voice moves to phrase i of the screen
    peeking: Boolean = false,
    onPageEnd: (() -> Unit)? = null,
    onToVoice: () -> Unit = {},
    onReadHere: (Int) -> Unit = {},
    // 2.18: show phrase lookAt (bumped lookSeq) without the voice going there; the voice's chapter number
    // while another is looked at
    lookSeq: Int = 0,
    lookAt: Int = -1,
    voiceChapterNo: Int? = null,
    // 2.19: another chapter looked at — what the voice has left of its own (characters), -1 — not so
    voiceLeftChars: Int = -1,
    voiceLeftSec: Int = -1,
    onSkipTime: (Int) -> Boolean = { false },
    // 2.36: «Вернуть на прежнее место» after a jump the reader made (null — nothing to go back to)
    onUndoJump: (() -> Unit)? = null,
    // 2.39: the book's timeline (null — not a book)
    onTimeline: (() -> Unit)? = null
) {
    // ⚙ while reading: the sheet of the reading's settings
    var sheetOpen by remember { mutableStateOf(false) }
    // 2.13: «Аа» — the look of the book, also while listening
    var lookOpen by remember { mutableStateOf(false) }
    var panelPx by remember { mutableStateOf(0) }
    // the page under the text: plain, paper, parchment, dark (chosen in the reading's sheet)
    val pageCtx = androidx.compose.ui.platform.LocalContext.current
    // the type, and the user's own page picture (taken again when it is changed)
    remember { BookFont.load(pageCtx) }
    val skinVersion = com.brahmadeo.supertonic.tts.utils.Skins.version.intValue
    remember(skinVersion) { PageStyles.loadCustom(pageCtx); skinVersion }
    var pageStyle by remember { mutableStateOf(PageStyles.get(pageCtx)) }
    // the user's picture for the page: chosen in the reading sheet
    val pagePicker = androidx.activity.compose.rememberLauncherForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null && com.brahmadeo.supertonic.tts.utils.Skins.importPage(pageCtx, uri)) {
            PageStyles.loadCustom(pageCtx)
            pageStyle = PageStyles.CUSTOM; PageStyles.set(pageCtx, PageStyles.CUSTOM)
        } else if (uri != null) android.widget.Toast.makeText(pageCtx, pageCtx.getString(AppR.string.skin_bad_picture), android.widget.Toast.LENGTH_SHORT).show()
    }
    // the book as pages to turn (or the ribbon), how a page turns, whether it rustles
    var pageMode by remember { mutableStateOf(PageMode.paged(pageCtx)) }
    var pageAnim by remember { mutableStateOf(PageMode.anim(pageCtx)) }
    var pageSound by remember { mutableStateOf(PageMode.sound(pageCtx)) }
    // the pages' own "phrase at the top" and "show phrase i" (the paged view registers them)
    var pagedTop by remember { mutableStateOf<(() -> Int)?>(null) }
    var pagedJump by remember { mutableStateOf<((Int) -> Unit)?>(null) }
    // the book text, scrollable by finger, is the main view (karaoke is the second one)
    var showList by remember { mutableStateOf(true) }
    val listState = rememberLazyListState()
    val scope = rememberCoroutineScope()
    val n = sentences.size
    val index = currentIndex.coerceIn(0, (n - 1).coerceAtLeast(0))
    val book = remember(text, sentences) { bookPageOf(text, sentences) }
    val layouts = remember(book) { HashMap<Int, TextLayoutResult>() }

    // followVoice: the text scrolls after the voice until the user scrolls it by hand;
    // then "Play" starts from the top visible phrase (as in Moon+ Reader)
    // another chapter (from the contents or the search) follows the voice / the found place again
    var followVoice by remember(text) { mutableStateOf(true) }
    val dragged by listState.interactionSource.collectIsDraggedAsState()
    LaunchedEffect(dragged) { if (dragged) followVoice = false }
    // 2.30: moved away by hand (or a page turned): after a quiet while the text goes back to the voice by
    // itself, as in Moon+ Reader and Voice Dream — before, it stayed away until «К голосу» was pressed and
    // the place being read was lost. A place looked up (search, contents, a bookmark) is left longer.
    var awayTouch by remember { mutableIntStateOf(0) }
    var awayLong by remember { mutableStateOf(false) }
    var awaySince by remember { mutableLongStateOf(0L) }      // 3.8: when the text was last moved by hand
    LaunchedEffect(listState.isScrollInProgress) { if (listState.isScrollInProgress) awayTouch++ }
    LaunchedEffect(awayTouch, followVoice) { if (!followVoice) awaySince = android.os.SystemClock.elapsedRealtime() }
    // looking at another chapter: the screen does not follow the voice (it is elsewhere)
    LaunchedEffect(peeking, text) { if (peeking) followVoice = false }
    // the phrase shaded as heard: none in a chapter only looked at
    val heardIdx = if (peeking) -1 else currentIndex
    // read by eye: the phrase at the top after scrolling / turning by hand — the place shown (%, the
    // line, ★) follows it, not the voice's place; and where the pages stand (kept through a rotation)
    var eyeAt by remember(text) { mutableStateOf<Int?>(null) }
    var pageAnchor by remember(text) { mutableIntStateOf(-1) }
    // (2.24: in a chapter looked at while the voice reads, only the slider follows — the book's place is the voice's)
    val eyePlace: (Int) -> Unit = { i -> eyeAt = i; if (!peeking) onEyePlace(i) }
    // the chapter cut into pages, kept while the voice reads in the ribbon (cutting it again on every
    // stop made the screen freeze for a moment)
    val pageCache = remember(book) { PageCache() }
    // a place chosen in this chapter: shown even after scrolling by hand
    LaunchedEffect(jumpSeq) { if (jumpSeq > 0) { followVoice = true; pageAnchor = -1; eyeAt = null } }
    // what is being heard right now: the sentence inside the phrase (a phrase may be long and run
    // over several short paragraphs — following only its start let the voice go on below the
    // control panel, out of sight)
    val heard: IntRange? = if (book != null && index in sentences.indices) {
        val r = book.ranges.getOrNull(index)
        if (r == null) null
        else if (currentFraction < 0f || sentences.mainPhrase(index) != index) r
        else com.brahmadeo.supertonic.tts.utils.SpokenProgress.sentenceAt(sentences[index], currentFraction)
            ?.let { mapSub(book.text, r, sentences[index], it) } ?: r
    } else null
    val heardKey = heard?.first ?: -1
    // 2.26: «чтение глазами» on — while the voice reads its own chapter
    val focusOn = BookFont.focus.value && (isServiceActive || isPlaying) && !peeking
    // 2.14: the word being heard (an estimate inside the phrase): the page turns when the voice reaches the
    // next page, also in the middle of a sentence running over the page's end
    val heardWord: Int? = if (book != null && index in sentences.indices && sentences.mainPhrase(index) == index && currentFraction >= 0f) {
        book.ranges.getOrNull(index)?.let { r ->
            com.brahmadeo.supertonic.tts.utils.SpokenProgress.wordAt(sentences[index], currentFraction)
                ?.let { mapSub(book.text, r, sentences[index], it)?.first }
        }
    } else null
    LaunchedEffect(currentIndex, heardKey, showList, followVoice, book, isServiceActive || isPlaying, focusOn) {
        if (!showList || !followVoice || currentIndex !in sentences.indices || (pageMode && book != null && !(isServiceActive || isPlaying))) return@LaunchedEffect
        if (focusOn && !pageMode && book != null) return@LaunchedEffect      // (kept mid-screen below)
        if (book == null) { listState.animateScrollToItem(currentIndex); return@LaunchedEffect }
        val target = heard ?: return@LaunchedEffect
        val p1 = book.paraAt(target.first)
        val p2 = book.paraAt(target.last)
        fun lineY(p: Int, abs: Int, bottom: Boolean): Float? {
            val lay = layouts[p] ?: return null
            val len = lay.layoutInput.text.length
            val line = lay.getLineForOffset((abs - book.paragraphs[p].first).coerceIn(0, (len - 1).coerceAtLeast(0)))
            return if (bottom) lay.getLineBottom(line) else lay.getLineTop(line)
        }
        val info = listState.layoutInfo
        val view = info.viewportEndOffset - info.viewportStartOffset
        val item1 = info.visibleItemsInfo.firstOrNull { it.index == p1 }
        val item2 = info.visibleItemsInfo.firstOrNull { it.index == p2 }
        val top = lineY(p1, target.first, false)
        val bottom = lineY(p2, target.last, true)
        // turn the page only when what is heard leaves the screen (or comes close to its lower
        // edge — a few lines are kept free above the panel), as a reader does
        if (item1 != null && item2 != null && top != null && bottom != null &&
            item1.offset + top >= info.viewportStartOffset &&
            item2.offset + bottom <= info.viewportEndOffset - view / 8) return@LaunchedEffect
        val pad = view / 8
        listState.animateScrollToItem(p1, ((top ?: 0f).toInt() - pad).coerceAtLeast(0))
    }
    // 2.26: «чтение глазами»: the sentence heard is kept at two fifths of the screen's height (the line read
    // stays where the eye is; the text moves under it, sentence by sentence)
    LaunchedEffect(heardKey, focusOn, followVoice, showList, pageMode) {
        if (!focusOn || !followVoice || !showList || pageMode || book == null) return@LaunchedEffect
        val target = heard ?: return@LaunchedEffect
        val p1 = book.paraAt(target.first)
        val lay = layouts[p1]
        val info = listState.layoutInfo
        val view = info.viewportEndOffset - info.viewportStartOffset
        val item = info.visibleItemsInfo.firstOrNull { it.index == p1 }
        if (item == null || lay == null) { listState.scrollToItem(p1); return@LaunchedEffect }
        val len = lay.layoutInput.text.length
        val line = lay.getLineForOffset((target.first - book.paragraphs[p1].first).coerceIn(0, (len - 1).coerceAtLeast(0)))
        val y = item.offset + lay.getLineTop(line) - info.viewportStartOffset
        val delta = y - view * 0.4f
        if (kotlin.math.abs(delta) > 4f) listState.animateScrollBy(delta, androidx.compose.animation.core.tween(450))
    }
    val backAfter = BookFont.back.intValue
    LaunchedEffect(followVoice, isServiceActive || isPlaying, peeking, awayTouch, backAfter) {
        if (followVoice) { awayLong = false; return@LaunchedEffect }
        if (!(isServiceActive || isPlaying) || peeking) return@LaunchedEffect
        // 2.36: the reader's choice («Аа»): 15 s, a minute, or only by «К голосу»
        if (backAfter <= 0) return@LaunchedEffect
        kotlinx.coroutines.delay(if (awayLong) maxOf(60_000L, backAfter * 1000L) else backAfter * 1000L)
        if (!listState.isScrollInProgress) followVoice = true
    }
    val playFrom: (Int) -> Unit = { i -> followVoice = true; onItemClick(i) }
    LaunchedEffect(lookSeq) {
        if (lookSeq <= 0 || lookAt !in sentences.indices) return@LaunchedEffect
        followVoice = false
        awayLong = true
        val j = pagedJump
        if (pageMode && showList && book != null && j != null) j(lookAt)
        else onItemClickSilently(lookAt, book, layouts, listState, scope)
    }
    // the phrase at the top of the screen (after scrolling by hand)
    fun topVisibleChunk(): Int {
        // pages: the first phrase of the page shown
        pagedTop?.let { if (pageMode && showList && book != null) return it() }
        if (book == null) return listState.firstVisibleItemIndex.coerceIn(0, (n - 1).coerceAtLeast(0))
        val p = listState.firstVisibleItemIndex.coerceIn(0, book.paragraphs.size - 1)
        val local = layouts[p]?.getOffsetForPosition(Offset(0f, listState.firstVisibleItemScrollOffset.toFloat())) ?: 0
        return book.chunkAt(book.paragraphs[p].first + local).coerceIn(0, (n - 1).coerceAtLeast(0))
    }
    // ⏪ ⏩ a paragraph back / on: the start of this paragraph (or of the one before, if already
    // there), the start of the next one; plain text without paragraphs — five phrases
    fun paraStep(d: Int): Int {
        if (n == 0) return 0
        val pc = book?.paraOfChunk ?: return (index + 5 * d).coerceIn(0, n - 1)
        val p = pc.getOrElse(index) { 0 }
        if (d > 0) {
            for (i in index + 1 until n) if (pc.getOrElse(i) { p } > p) return i
            return n - 1
        }
        var first = index
        while (first > 0 && pc.getOrElse(first - 1) { -1 } == p) first--
        if (first < index) return first
        if (first == 0) return 0
        val pp = pc.getOrElse(first - 1) { 0 }
        var s = first - 1
        while (s > 0 && pc.getOrElse(s - 1) { -1 } == pp) s--
        return s
    }
    // a step asked while another chapter was looked at: made once the voice's chapter is on the screen again
    var pendingSkip by remember { mutableStateOf<String?>(null) }
    // 2.09: the steps go through chapters: past the start — the chapter before (its last paragraph,
    // or the last seconds), past the end — the next chapter from its start
    fun paraGo(d: Int) {
        if (peeking) { pendingSkip = "p$d"; onToVoice(); return }
        val atStart = index <= 0
        val atEnd = index >= n - 1
        if (d < 0 && atStart && onCrossChapter != null) onCrossChapter(-1) { t, s -> com.brahmadeo.supertonic.tts.utils.SkipStep.lastParagraph(t, s) }
        else if (d > 0 && atEnd && onCrossChapter != null) onCrossChapter(1) { _, _ -> 0 }
        else playFrom(paraStep(d))
    }
    fun timeGo(d: Int) {
        // 2.20: another chapter looked at — the step is the voice's: back to it first, then the step
        if (peeking) { pendingSkip = "t$d"; onToVoice(); return }
        if (onSkipTime(d)) { followVoice = true; return }
        val sec = com.brahmadeo.supertonic.tts.utils.SkipStep.seconds(pageCtx)
        val to = com.brahmadeo.supertonic.tts.utils.SkipStep.byTime(sentences, index, d, sec, speed)
        when {
            to != null -> playFrom(to)
            onCrossChapter == null -> playFrom(if (d < 0) 0 else (n - 1).coerceAtLeast(0))
            d < 0 -> onCrossChapter(-1) { _, s -> com.brahmadeo.supertonic.tts.utils.SkipStep.fromEnd(s, sec, speed) }
            else -> onCrossChapter(1) { _, _ -> 0 }
        }
    }
    LaunchedEffect(peeking, text) {
        val p = pendingSkip ?: return@LaunchedEffect
        if (peeking) return@LaunchedEffect
        pendingSkip = null
        val d = p.substring(1).toInt()
        when (p[0]) { 't' -> timeGo(d); 'p' -> paraGo(d); else -> playFrom((index + d).coerceIn(0, (n - 1).coerceAtLeast(0))) }
    }

    // time left: remaining characters at the current pace
    var sliderSpeed by remember(speed) { mutableStateOf(speed) }
    val chapterClock = remember(sentences) { ListeningProgress(sentences) }
    // A pause clears the word highlight but should not reset the time to the start of the phrase.
    var lastPart by remember(sentences, index) { mutableFloatStateOf(0f) }
    if (currentFraction >= 0f && !peeking) SideEffect { lastPart = currentFraction }
    val heardPart = if (currentFraction >= 0f) currentFraction else if (!isPlaying && isServiceActive) lastPart else 0f
    val progressNow = chapterClock.at(index, heardPart, sliderSpeed, voiceLeftSec, voiceLeftChars)
    val timeLabel = stringResource(if (progressNow.approximate) AppR.string.listen_approx else AppR.string.listen_left,
        formatTime(progressNow.seconds))
    var largePlayer by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf(false) }

    // As in Moon+ Reader: the text takes the whole screen. Not reading aloud — a tap shows the bars
    // (title above; below: the place in the book and the buttons, 🔊 first); reading aloud — the
    // narrow panel of the voice stays below and a tap on the text reads from there.
    val speaking = isServiceActive || isPlaying
    // read by eye: where the ribbon was left after scrolling by hand is the book's place (the next
    // opening of the book comes back to it, as after listening)
    LaunchedEffect(listState, speaking, book, peeking) {
        if (speaking && !peeking) return@LaunchedEffect
        // 3.8: the sleep timer stopped the voice long after the text was moved by hand: the place is the voice's,
        // not the page left on the screen in the evening («Возврат к голосу» by the button only)
        if (!peeking && !followVoice && com.brahmadeo.supertonic.tts.utils.SleepTimer.stoppedMs - awaySince > 5 * 60_000L) followVoice = true
        snapshotFlow { listState.isScrollInProgress }.collect { moving ->
            if (!moving && !followVoice && !(pageMode && book != null)) eyePlace(topVisibleChunk())
        }
    }
    LaunchedEffect(speaking) { if (speaking) { pageAnchor = -1; eyeAt = null } }
    var chrome by remember { mutableStateOf(false) }
    // 🔒 while reading: the jumps are locked — ‹ › ⏪ ⏮ ⏭ ⏩, the slider, a tap on the text and
    // «К текущему месту»; a stray tap while looking for a place lost the place (4PDA, 11.2026).
    // Pause, ⚙ and ■ still work.
    // 2.15: the lock is gone (owner): a tap no longer jumps, so there is nothing left to lock
    val navLocked = false
    // 1.89: with the lock on, a tap on the text hides the voice's panel and the phone's buttons below —
    // only the text, the time and the battery stay; a tap again brings them back (4PDA: «только ты и
    // книга», handy lying on the side). The lock already means "I read, don't jump", so no new setting.
    // 2.13 («Читать и слушать», as Voice Dream): a tap on the text never moves the voice — it hides or shows
    // the panel, lock or not; the voice goes elsewhere only by «Читать отсюда» (long press) or the buttons
    var barsHidden by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf(false) }
    LaunchedEffect(speaking) { if (!speaking) barsHidden = false }
    val hideBars = speaking && barsHidden
    val barsView = androidx.compose.ui.platform.LocalView.current
    DisposableEffect(hideBars) {
        val win = (barsView.context as? android.app.Activity
            ?: (barsView.context as? android.content.ContextWrapper)?.baseContext as? android.app.Activity)?.window
        val ctl = win?.let { androidx.core.view.WindowCompat.getInsetsController(it, barsView) }
        if (hideBars) {
            ctl?.systemBarsBehavior = androidx.core.view.WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            ctl?.hide(androidx.core.view.WindowInsetsCompat.Type.navigationBars())
        } else ctl?.show(androidx.core.view.WindowInsetsCompat.Type.navigationBars())
        onDispose { ctl?.show(androidx.core.view.WindowInsetsCompat.Type.navigationBars()) }
    }
    // reading starts: the bars go; it stops (■, the sleep timer, a long pause): they come back, so
    // "play" is at hand at once
    var wasSpeaking by remember { mutableStateOf(speaking) }
    LaunchedEffect(speaking) {
        if (speaking) chrome = false else if (wasSpeaking) chrome = true
        wasSpeaking = speaking
    }
    // the place shown: the voice's, or, read by eye after scrolling, the phrase at the top
    // (2.24: and in a chapter looked at while the voice reads — the slider's thumb sprang back to the phrase
    // the chapter was opened at after each move)
    val shown = if ((!speaking || peeking) && !followVoice) (eyeAt ?: index) else index
    // a long press on the text: read from here / who says this
    var longFor by remember { mutableStateOf<Int?>(null) }
    // 2.07: «Ударения»: -1 — the whole chapter, else one phrase
    var stressFor by remember { mutableStateOf<Int?>(null) }
    stressFor?.let { at ->
        HomographDialog(chapterText = chapterText, sentences = sentences, only = at.takeIf { it >= 0 }, onDismiss = { stressFor = null }, onRedoChapter = {
            try {
                pageCtx.startService(android.content.Intent(pageCtx, com.brahmadeo.supertonic.tts.service.PlaybackService::class.java)
                    .setAction(com.brahmadeo.supertonic.tts.utils.BookPrep.ACTION_REDO_CHAPTER))
            } catch (_: Exception) { }
        })
    }
    val tapText: (Int) -> Unit = { _ -> if (speaking) barsHidden = !barsHidden else chrome = !chrome }
    // reading by eye: the screen stays on; listening: too, unless turned off in «Аа» (2.13: listening
    // and reading at once, the screen went dark under the eyes)
    val view = androidx.compose.ui.platform.LocalView.current
    val awake = BookFont.awake.value
    // 3.17: read by eye — while the pages are touched: after a pause or the end of the book the screen
    // stayed on all night. EYE_MINUTES without a touch, and the phone turns it off as it is set to.
    // (a paused chapter is still «speaking» for half an hour: what counts here is the sound)
    LaunchedEffect(isPlaying, awake) {
        if (isPlaying) { view.keepScreenOn = awake; return@LaunchedEffect }
        androidx.compose.runtime.snapshotFlow { BookFont.touched.longValue }.collectLatest {
            view.keepScreenOn = true
            kotlinx.coroutines.delay(EYE_MINUTES * 60_000L)
            view.keepScreenOn = false
        }
    }
    DisposableEffect(Unit) { onDispose { view.keepScreenOn = false } }
    // the place: share of this chapter (by characters where the text is laid out) and of the whole book
    val chapterShare = run {
        val r = book?.ranges?.getOrNull(shown)
        if (n == 0) 0f else if (book != null && r != null) r.first.toFloat() / book.text.length.coerceAtLeast(1) else shown.toFloat() / n
    }
    // how the chapter is voiced: from the prepared file or now (only when preparing is in play)
    val source = com.brahmadeo.supertonic.tts.utils.BookPrep.source.value
    val sourceShort = source?.let {
        if (it == stringResource(AppR.string.src_file)) stringResource(AppR.string.src_file_short)
        else if (it == stringResource(AppR.string.src_live, stringResource(AppR.string.src_other_voice))) stringResource(AppR.string.src_live_voice_short)
        else stringResource(AppR.string.src_live_short)
    }
    val placeLabel = listOfNotNull(
        voiceChapterNo?.let { stringResource(AppR.string.player_voice_in, it) },
        chapterNumber?.let { "${it.first}/${it.second}" },
        (bookShare?.invoke(chapterShare) ?: chapterShare).let { String.format(java.util.Locale.getDefault(), "%.1f %%", it * 100f) },
        sourceShort
    ).joinToString("  ·  ")
    val startReading: () -> Unit = {
        if (isServiceActive) onPlayPauseClick()
        else if (n > 0) playFrom(if (followVoice) index else topVisibleChunk())
    }

    longFor?.let { i ->
        AlertDialog(
            onDismissRequest = { longFor = null },
            text = {
                Column {
                    Text(sentences.getOrNull(i)?.take(200) ?: "", style = MaterialTheme.typography.bodyMedium)
                    if (onQuote != null) TextButton(onClick = { longFor = null; onQuote(i) }) { Text(stringResource(AppR.string.player_quote)) }
                    TextButton(onClick = { longFor = null; stressFor = i }) { Text(stringResource(AppR.string.stress_phrase)) }
                }
            },
            confirmButton = { TextButton(onClick = { longFor = null; playFrom(i) }) { Text(stringResource(AppR.string.player_read_here)) } },
            dismissButton = { TextButton(onClick = { longFor = null; onSentenceLongClick(i) }) { Text(stringResource(AppR.string.player_who_says)) } }
        )
    }

    if (largePlayer) {
        val seconds = remember { com.brahmadeo.supertonic.tts.utils.SkipStep.seconds(pageCtx) }
        ListeningPlayer(
            title = title, chapter = chapterNumber, progress = progressNow.fraction, timeLeft = timeLabel,
            playing = isPlaying, step = seconds, canBack = n > 0 && (index > 0 || onCrossChapter != null || heardPart > 0f),
            canForward = n > 0 && (index < n - 1 || onCrossChapter != null),
            speed = sliderSpeed, sleepLeft = sleepLeft,
            onClose = { largePlayer = false },
            onPlayPause = onPlayPauseClick, onStep = { timeGo(it) },
            onSpeed = { sliderSpeed = it; onSpeedChange(it) }, onSleep = onSleepTimer,
            onUndo = onUndoJump,
            onStop = { largePlayer = false; onStopReading() }
        )
    }

    if (sheetOpen) {
        ReadingSheet(
            onDismiss = { sheetOpen = false },
            speed = sliderSpeed,
            onSpeedChange = { v -> sliderSpeed = v; onSpeedChange(v) },
            sleepLeft = sleepLeft,
            onSleepTimer = onSleepTimer,
            onSleepMark = onSleepMark,
            voiceNow = voiceNow,
            onVoicePick = onVoicePick,
            onEngine = onEngine,
            onRoles = onRoles,
            onFootnotes = onFootnotes,
            onPocketVariant = onPocketVariant,
            onQuote = onQuote?.let { q -> { q(if (speaking || followVoice) index else topVisibleChunk()) } },
            onQuotes = onQuotes,
            onToc = onToc,
            onSearch = onSearch,
            onTimeline = onTimeline,
            onCharacters = onCharactersClick,
            onStress = { stressFor = -1 },
            onWords = onWordsClick,
            showList = showList,
            onToggleList = { showList = !showList },
            onSettings = onSettings,
            onVoiceSettings = onVoiceSettings,
            speaking = speaking,
            pageStyle = pageStyle,
            onPageStyle = { s -> pageStyle = s; PageStyles.set(pageCtx, s) },
            hasCustomPage = com.brahmadeo.supertonic.tts.utils.Skins.version.intValue >= 0 && com.brahmadeo.supertonic.tts.utils.Skins.hasPage(pageCtx),
            onPickPage = { pagePicker.launch(arrayOf("image/*")) },
            fontSize = BookFont.size.floatValue, onFontSize = { v -> BookFont.setSize(pageCtx, v) },
            fontFamily = BookFont.family.value, onFontFamily = { f -> BookFont.setFamily(pageCtx, f) },
            paged = pageMode, onPaged = { v -> pageMode = v; PageMode.setPaged(pageCtx, v) },
            pageAnim = pageAnim, onPageAnim = { a -> pageAnim = a; PageMode.setAnim(pageCtx, a) },
            pageSound = pageSound, onPageSound = { v -> pageSound = v; PageMode.setSound(pageCtx, v) },
            typeset = BookFont.typeset.value, onTypeset = { v -> BookFont.setTypeset(pageCtx, v) }
        )
    }

    if (lookOpen) {
        LookSheet(
            onDismiss = { lookOpen = false },
            pageStyle = pageStyle,
            onPageStyle = { st -> pageStyle = st; PageStyles.set(pageCtx, st) },
            hasCustomPage = com.brahmadeo.supertonic.tts.utils.Skins.version.intValue >= 0 && com.brahmadeo.supertonic.tts.utils.Skins.hasPage(pageCtx),
            onPickPage = { pagePicker.launch(arrayOf("image/*")) },
            fontSize = BookFont.size.floatValue, onFontSize = { v -> BookFont.setSize(pageCtx, v) },
            fontFamily = BookFont.family.value, onFontFamily = { f -> BookFont.setFamily(pageCtx, f) },
            typeset = BookFont.typeset.value, onTypeset = { v -> BookFont.setTypeset(pageCtx, v) },
            paged = pageMode, onPaged = { v -> pageMode = v; PageMode.setPaged(pageCtx, v) },
            pageAnim = pageAnim, onPageAnim = { an -> pageAnim = an; PageMode.setAnim(pageCtx, an) },
            pageSound = pageSound, onPageSound = { v -> pageSound = v; PageMode.setSound(pageCtx, v) }
        )
    }

    PageTheme(pageStyle) {
    Scaffold(
        topBar = {
            if (chrome && !speaking) {
                TopAppBar(
                    title = {
                        Text(
                            title.ifEmpty { stringResource(AppR.string.playback_now_playing) },
                            style = MaterialTheme.typography.titleMedium,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    },
                    navigationIcon = {
                        IconButton(onClick = onBackClick) {
                            Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = stringResource(AppR.string.back))
                        }
                    },
                    actions = {
                        PlayerMoreMenu(
                            showList = showList, onToggleList = { showList = !showList },
                            onExport = if (!isExporting) onExportClick else null,
                            onVoiceSettings = onVoiceSettings, onSettings = onSettings, onQuotes = onQuotes
                        )
                    },
                    colors = TopAppBarDefaults.topAppBarColors(
                        containerColor = MaterialTheme.colorScheme.surface,
                        titleContentColor = MaterialTheme.colorScheme.onSurface,
                    )
                )
            }
        }
    ) { paddingValues ->
        // 2.13: pages stay pages while the voice reads (they turn after it, as Kindle's Immersion Reading);
        // the voice's panel gets its own room under the page, so the lines being read are never under it
        val paged = pageMode && showList && book != null
        Box(
            modifier = Modifier
                .fillMaxSize()
                // pages: under the bars (the top bar lies over the page, as in readers)
                .padding(if (paged) PaddingValues(bottom = paddingValues.calculateBottomPadding())
                    else PaddingValues(top = WindowInsets.statusBars.asPaddingValues().calculateTopPadding(),
                        bottom = paddingValues.calculateBottomPadding()))
        ) {
            if (paged && book != null) {
                PagedBookView(
                    book = book, sentences = sentences, index = if (peeking) -1 else index,
                    fraction = currentFraction,
                    heardAt = if (pageAnchor >= 0) pageAnchor else heardWord ?: heard?.first ?: book.ranges.getOrNull(index)?.first ?: -1,
                    speaking = speaking, followVoice = followVoice, onFollow = { followVoice = it; if (!it) awayTouch++ },
                    toCurrent = true, peeking = peeking,
                    onToVoice = { if (peeking) onToVoice() else followVoice = true },
                    onReadHere = { i -> if (peeking) onReadHere(i) else playFrom(i) },
                    anim = pageAnim, pageStyle = pageStyle,
                    // not reading: only the line of the place under the text (the bars, when shown, lie over
                    // the page); reading: the panel's height (the largest seen, so the pages are not cut anew
                    // each time it changes)
                    // (2.14: hidden by a tap — the page takes the whole screen again; the pages are cut anew,
                    // the phrase heard or the page being looked at stays in sight)
                    reserve = if (speaking && !hideBars) maxOf(28.dp, with(LocalDensity.current) { panelPx.toDp() }) else 28.dp,
                    cache = pageCache, onAnchor = { a -> pageAnchor = a },
                    onBlankTap = { if (speaking) barsHidden = !barsHidden else chrome = !chrome },
                    footer = if (!speaking && !chrome) placeLabel else null,
                    onTap = { i -> tapText(i) }, onLongPress = { i -> longFor = i }, onWord = onWordDoubleTap,
                    onNextChapter = onPageEnd ?: onNextChapter,
                    register = { t, j -> pagedTop = t; pagedJump = j },
                    onPageShown = eyePlace,
                    focus = focusOn,
                    modifier = Modifier.fillMaxSize()
                )
            }
            Column(modifier = Modifier.fillMaxSize()) {
                // ---- the text ----
                val side = BookFont.sidePad(androidx.compose.ui.platform.LocalConfiguration.current.screenWidthDp.toFloat(), LocalDensity.current.fontScale).dp
                Box(modifier = Modifier.weight(1f).fillMaxWidth().pageTexture(if (paged) PageStyles.PLAIN else pageStyle).padding(horizontal = side)) {
                    if (paged) {
                        // the pages are drawn under this column (PagedBookView)
                    } else if (showList && book != null) {
                        // a phrase may run over several short paragraphs (dialogue lines)
                        val curParas = if (n == 0) IntRange.EMPTY else
                            book.ranges[index]?.let { book.paraAt(it.first)..book.paraAt(it.last) }
                                ?: book.paraOfChunk[index]..book.paraOfChunk[index]
                        LazyColumn(
                            state = listState,
                            contentPadding = PaddingValues(vertical = 12.dp),
                            verticalArrangement = Arrangement.spacedBy(10.dp),
                            modifier = Modifier.fillMaxSize().pointerInput(Unit) {
                                detectTapGestures(onTap = { if (!(isServiceActive || isPlaying)) chrome = !chrome else barsHidden = !barsHidden })
                            }
                        ) {
                            items(book.paragraphs.size) { p ->
                                BookParagraph(
                                    book = book, p = p, sentences = sentences,
                                    current = if (p in curParas && heardIdx >= 0) index else -1,
                                    mark = sleepMark,
                                    focus = focusOn,
                                    fraction = if (p in curParas) currentFraction else -1f,
                                    onLayout = { layouts[p] = it },
                                    onTap = { i -> tapText(i) },
                                    onLongPress = { i -> longFor = i },
                                    onWord = onWordDoubleTap
                                )
                            }
                        }
                        AwayButtons(!followVoice && speaking, listState.isScrollInProgress, stay = peeking,
                            onToVoice = { if (peeking) onToVoice() else followVoice = true },
                            onReadHere = { val i = topVisibleChunk(); if (peeking) onReadHere(i) else playFrom(i) })
                    } else if (showList) {
                        LazyColumn(
                            state = listState,
                            contentPadding = PaddingValues(vertical = 12.dp),
                            verticalArrangement = Arrangement.spacedBy(10.dp),
                            modifier = Modifier.fillMaxSize()
                        ) {
                            itemsIndexed(sentences) { i, sentence ->
                                SentenceItem(text = sentence, isActive = i == heardIdx, sleepMark = i == sleepMark,
                                    spokenFraction = if (i == currentIndex) currentFraction else -1f, onClick = {
                                    tapText(i)
                                }, onLongClick = { longFor = i })
                            }
                        }
                        AwayButtons(!followVoice && speaking, listState.isScrollInProgress, stay = peeking,
                            onToVoice = { if (peeking) onToVoice() else followVoice = true },
                            onReadHere = { val i = topVisibleChunk(); if (peeking) onReadHere(i) else playFrom(i) })
                    } else {
                        KaraokeText(sentences, index, onClick = { if (speaking) { if (navLocked) barsHidden = !barsHidden else showList = true } else chrome = !chrome },
                            onLongClick = { longFor = index }, fraction = currentFraction)
                    }
                    // the bars hidden: only the place, small, in the corner (as Moon+ does)
                    if (!speaking && !chrome && !paged) {
                        Text(
                            placeLabel,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.align(Alignment.BottomEnd).padding(bottom = 2.dp)
                        )
                    }
                    // 2.36 (as KOReader's «back», Smart AudioBook Player's «undo»): a skip, «Читать отсюда»,
                    // the contents or the search moved the place — one tap takes it back
                    if (onUndoJump != null) androidx.compose.material3.FilledTonalButton(onClick = onUndoJump,
                        modifier = Modifier.align(Alignment.TopCenter).padding(top = 8.dp)) {
                        Text(stringResource(AppR.string.listen_undo))
                    }
                }

                if ((speaking && !hideBars) || chrome) {
                    // ---- the place and the buttons: one narrow panel ----
                    Surface(tonalElevation = 3.dp, modifier = Modifier.fillMaxWidth()
                        .onSizeChanged { if (speaking && it.height != panelPx) panelPx = it.height }) {
                        Column(modifier = Modifier.padding(horizontal = 12.dp).padding(top = 2.dp, bottom = 6.dp)) {
                            var seeking by remember { mutableStateOf<Float?>(null) }
                            val fraction = if (n > 1) shown.toFloat() / (n - 1) else 0f
                            // 2.14 (as Moon+): while reading, a thin line above — the place, the time left, «Аа»;
                            // then ‹ the slider ›; then the buttons. Everything on one line each, nothing pushed off.
                            if (speaking) {
                                Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
                                    val largeLabel = stringResource(AppR.string.listen_large)
                                    FilledTonalButton(
                                        onClick = {
                                            if (peeking) onToVoice()
                                            largePlayer = true
                                        },
                                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp),
                                        modifier = Modifier.heightIn(min = 48.dp).semantics { contentDescription = largeLabel }
                                    ) {
                                        Text(stringResource(AppR.string.listen_open))
                                    }
                                    Text(
                                        placeLabel,
                                        style = MaterialTheme.typography.labelMedium,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        maxLines = 1, overflow = TextOverflow.Ellipsis,
                                        textAlign = TextAlign.Center,
                                        modifier = Modifier.weight(1f)
                                    )
                                    Text(
                                        (if (progressNow.approximate) "≈" else "") + formatTime(progressNow.seconds),
                                        modifier = Modifier.semantics { contentDescription = timeLabel },
                                        style = MaterialTheme.typography.labelMedium,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                    AaButton { lookOpen = true }
                                }
                            }
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                val jumpsOn = !(speaking && navLocked)
                                // ‹ › around the line: the chapter before / after, as in Moon+
                                if (onPrevChapter != null) {
                                    IconButton(onClick = onPrevChapter, enabled = jumpsOn, modifier = Modifier.size(36.dp)) {
                                        Icon(Icons.AutoMirrored.Filled.KeyboardArrowLeft,
                                            contentDescription = stringResource(AppR.string.player_prev_chapter))
                                    }
                                }
                                Slider(
                                    value = seeking ?: fraction,
                                    onValueChange = { seeking = it },
                                    onValueChangeFinished = {
                                        seeking?.let { v ->
                                            if (n > 1) {
                                                val i = Math.round(v * (n - 1))
                                                // reading: go on from there; not (or another chapter looked at, 2.23:
                                                // the voice moves only by «Читать отсюда»): just show that place
                                                if (speaking && !peeking) playFrom(i) else {
                                                    followVoice = false
                                                    eyePlace(i)
                                                    val jump = pagedJump
                                                    if (pageMode && showList && jump != null) jump(i)
                                                    else onItemClickSilently(i, book, layouts, listState, scope)
                                                }
                                            }
                                        }
                                        seeking = null
                                    },
                                    enabled = n > 1 && jumpsOn,
                                    modifier = Modifier.weight(1f).padding(horizontal = 8.dp)
                                )
                                if (!speaking) Text(
                                    placeLabel,
                                    style = MaterialTheme.typography.labelMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 1
                                )
                                if (onNextChapter != null) {
                                    IconButton(onClick = onNextChapter, enabled = jumpsOn, modifier = Modifier.size(36.dp)) {
                                        Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight,
                                            contentDescription = stringResource(AppR.string.player_next_chapter))
                                    }
                                }
                            }
                            Row(
                                modifier = Modifier.fillMaxWidth().then(if (androidx.compose.ui.platform.LocalConfiguration.current.screenWidthDp < 364) Modifier.horizontalScroll(rememberScrollState()) else Modifier),
                                horizontalArrangement = Arrangement.SpaceEvenly,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                if (speaking) {
                                    // the voice: ⚙ the reading's sheet, ⏮ paragraph back, ↺ 30 s back (long press: a
                                    // phrase), play/pause, ↻ 30 s on (long press: a phrase), ⏭ paragraph on, ■ stop
                                    // (2.09, as audiobook players; all of them go through chapters)
                                    IconButton(onClick = { sheetOpen = true }, modifier = Modifier.size(44.dp)) {
                                        Icon(Icons.Default.Settings, contentDescription = stringResource(AppR.string.sheet_title))
                                    }
                                    val canBack = !navLocked && (index > 0 || onCrossChapter != null)
                                    val canOn = !navLocked && (index < n - 1 || onCrossChapter != null)
                                    val sec = remember(sheetOpen) { com.brahmadeo.supertonic.tts.utils.SkipStep.seconds(pageCtx) }
                                    SkipButton(
                                        icon = Icons.Default.SkipPrevious,
                                        description = stringResource(AppR.string.player_prev_para),
                                        enabled = canBack,
                                        onClick = { paraGo(-1) },
                                        onLongClick = { paraGo(-1) }
                                    )
                                    SkipButton(
                                        icon = when (sec) { 10 -> Icons.Default.Replay10; 30 -> Icons.Default.Replay30; 5 -> Icons.Default.Replay5; else -> Icons.Default.Replay },
                                        description = stringResource(AppR.string.player_back_time, sec),
                                        enabled = canBack,
                                        onClick = { timeGo(-1) },
                                        onLongClick = { if (peeking) { pendingSkip = "l-1"; onToVoice() } else playFrom((index - 1).coerceAtLeast(0)) }
                                    )
                                    FilledIconButton(
                                        onClick = {
                                            // 2.17: a pause goes on where it stopped (another place: «Читать отсюда»);
                                            // stopped, read by eye and scrolled: from the top phrase on screen
                                            if (!isServiceActive && !isPlaying && showList && !followVoice && n > 0) {
                                                playFrom(topVisibleChunk())
                                            } else onPlayPauseClick()
                                        },
                                        shape = CircleShape,
                                        modifier = Modifier.size(56.dp)
                                    ) {
                                        Icon(
                                            imageVector = if (isPlaying) Icons.Default.Pause else Icons.Default.PlayArrow,
                                            contentDescription = stringResource(if (isPlaying) AppR.string.reader_pause else AppR.string.reader_play),
                                            modifier = Modifier.size(32.dp)
                                        )
                                    }
                                    SkipButton(
                                        icon = when (sec) { 10 -> Icons.Default.Forward10; 30 -> Icons.Default.Forward30; 5 -> Icons.Default.Forward5; else -> Icons.Default.FastForward },
                                        description = stringResource(AppR.string.player_on_time, sec),
                                        enabled = canOn,
                                        onClick = { timeGo(1) },
                                        onLongClick = { if (peeking) { pendingSkip = "l1"; onToVoice() } else playFrom((index + 1).coerceAtMost((n - 1).coerceAtLeast(0))) }
                                    )
                                    SkipButton(
                                        icon = Icons.Default.SkipNext,
                                        description = stringResource(AppR.string.player_next_para),
                                        enabled = canOn,
                                        onClick = { paraGo(1) },
                                        onLongClick = { paraGo(1) }
                                    )
                                    IconButton(onClick = onStopReading, modifier = Modifier.size(44.dp)) {
                                        Icon(Icons.Default.Stop, contentDescription = stringResource(AppR.string.player_stop_reading))
                                    }
                                } else {
                                    // the reader: read aloud, contents, search, characters, sleep timer
                                    IconButton(onClick = startReading) {
                                        Icon(Icons.AutoMirrored.Filled.VolumeUp, contentDescription = stringResource(AppR.string.player_read_aloud),
                                            tint = MaterialTheme.colorScheme.primary)
                                    }
                                    if (onToc != null) {
                                        IconButton(onClick = onToc) {
                                            Icon(Icons.Default.Toc, contentDescription = stringResource(AppR.string.player_toc))
                                        }
                                    }
                                    if (onSearch != null) {
                                        IconButton(onClick = onSearch) {
                                            Icon(Icons.Default.Search, contentDescription = stringResource(AppR.string.search_title))
                                        }
                                    }
                                    IconButton(onClick = onCharactersClick) {
                                        Icon(Icons.Default.People, contentDescription = stringResource(AppR.string.characters_title))
                                    }
                                    SleepButton(sleepLeft, onSleepTimer, onSleepMark)
                                    AaButton { lookOpen = true }
                                    // the reading's sheet here too (the page, the voice…; all the settings from it)
                                    IconButton(onClick = { sheetOpen = true }) {
                                        Icon(Icons.Default.Settings, contentDescription = stringResource(AppR.string.sheet_title))
                                    }
                                }
                            }
                            // the sleep timer while it is on: how long is left, +15 min, off
                            if (speaking && sleepLeft != null) SleepStrip(sleepLeft, onSleepTimer, onSleepMark)
                        }
                    }
                }
            }

            // Export Overlay
            if (isExporting) {
                Surface(
                    modifier = Modifier.fillMaxSize(),
                    color = MaterialTheme.colorScheme.scrim.copy(alpha = 0.6f)
                ) {
                    Box(
                        contentAlignment = Alignment.Center,
                        modifier = Modifier.fillMaxSize()
                    ) {
                        Card(
                            modifier = Modifier
                                .width(300.dp)
                                .padding(16.dp),
                            shape = MaterialTheme.shapes.extraLarge
                        ) {
                            Column(
                                modifier = Modifier.padding(24.dp),
                                horizontalAlignment = Alignment.CenterHorizontally
                            ) {
                                Text(
                                    text = stringResource(AppR.string.saving_audio),
                                    style = MaterialTheme.typography.titleMedium
                                )
                                Spacer(modifier = Modifier.height(24.dp))
                                if (exportTotal > 0) {
                                    val progress = exportCurrent.toFloat() / exportTotal
                                    Box(contentAlignment = Alignment.Center) {
                                        WavyCircularProgressIndicator(
                                            progress = { progress },
                                            modifier = Modifier.size(80.dp),
                                            strokeWidth = 6.dp,
                                            waveAmplitude = 3.dp
                                        )
                                        Text(
                                            // 1.94: a whole book (chapters × 1000) — with tenths, else 0% stood for minutes
                                            text = if (exportTotal >= 1000) String.format(java.util.Locale.getDefault(), "%.1f%%", progress * 100)
                                                else "${(progress * 100).toInt()}%",
                                            style = MaterialTheme.typography.titleMedium,
                                            fontWeight = FontWeight.Bold
                                        )
                                    }
                                    Spacer(modifier = Modifier.height(16.dp))
                                    Text(
                                        text = exportNote ?: "$exportCurrent / $exportTotal",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                } else {
                                    IndeterminateWavyProgressIndicator(
                                        modifier = Modifier.size(80.dp),
                                        strokeWidth = 6.dp
                                    )
                                }
                                Spacer(modifier = Modifier.height(24.dp))
                                TextButton(
                                    onClick = onCancelExportClick,
                                    colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error)
                                ) {
                                    Text(stringResource(AppR.string.cancel_action))
                                }
                            }
                        }
                    }
                }
            }
        }
    }
    } // PageTheme
}

/** One piece of a paragraph on a page: its lines `first..last`, where they start in its layout, how tall. */
private class PageFrag(val p: Int, val first: Int, val last: Int, val top: Int, val height: Int)

/** A page: its pieces and where it starts in the chapter's text. */
private class BookPageOut(val frags: List<PageFrag>, val start: Int)

/** The pages of one chapter for one size of the screen (kept while the ribbon is shown). */
/**
 * «К текущему месту»: shown when the text was scrolled away from the voice, and gone by itself after
 * a few seconds of no scrolling (it covered the text: pallado, 4PDA) — back on the next scroll.
 */
@Composable
private fun androidx.compose.foundation.layout.BoxScope.AwayButtons(
    show: Boolean, scrolling: Boolean, stay: Boolean = false, onToVoice: () -> Unit, onReadHere: () -> Unit
) {
    var visible by remember { mutableStateOf(false) }
    LaunchedEffect(show, scrolling, stay) {
        visible = show
        if (show && !scrolling && !stay) { kotlinx.coroutines.delay(5000); visible = false }
    }
    if (visible) {
        // 2.17 (as Voice Dream): the screen apart from the voice — back to it, or the voice comes here
        Row(modifier = Modifier.align(Alignment.BottomEnd).padding(8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            androidx.compose.material3.FilledTonalButton(onClick = onReadHere) { Text(stringResource(AppR.string.player_read_here)) }
            ExtendedFloatingActionButton(onClick = onToVoice) { Text(stringResource(AppR.string.player_to_current)) }
        }
    }
}

private class PageCache {
    var key: Any? = null
    var pages: List<BookPageOut> = emptyList()
}

/** The chapter cut into pages of [heightPx] (the same type the page is drawn with). */
private fun paginate(
    book: BookPage, measure: (Int) -> TextLayoutResult, heightPx: Int, gapPx: Int
): List<BookPageOut> {
    val pages = ArrayList<BookPageOut>()
    var cur = ArrayList<PageFrag>()
    var start = 0
    var y = 0
    fun close() { if (cur.isNotEmpty()) { pages.add(BookPageOut(cur, start)); cur = ArrayList(); y = 0 } }
    for (p in book.paragraphs.indices) {
        val lay = measure(p)
        val lines = lay.lineCount
        if (cur.isNotEmpty()) y += gapPx
        var a = 0
        while (a < lines) {
            var b = a
            while (b < lines && (lay.getLineBottom(b) - lay.getLineTop(a)).toInt() <= heightPx - y) b++
            if (b == a) {
                if (cur.isEmpty()) b = a + 1 else { close(); continue }
            }
            if (cur.isEmpty()) start = book.paragraphs[p].first + lay.getLineStart(a)
            val top = lay.getLineTop(a).toInt()
            val h = (lay.getLineBottom(b - 1) - lay.getLineTop(a)).toInt()
            cur.add(PageFrag(p, a, b - 1, top, h))
            y += h
            a = b
            if (a < lines) close()
        }
    }
    close()
    return pages
}

/**
 * The chapter as pages to turn with a finger (as in paper-book readers): the same paragraphs, stress,
 * taps and highlight as the ribbon, cut to the screen. While the voice reads, the page turns after it;
 * a turn by hand (a swipe, or a tap at the left / right edge) leaves the voice where it is. The page
 * slides away or is turned over like a leaf; a turn by hand rustles (if so chosen). At the end of the
 * chapter one more swipe opens the next one.
 */
@Composable
private fun PagedBookView(
    book: BookPage,
    sentences: List<String>,
    index: Int,
    fraction: Float,
    heardAt: Int,
    speaking: Boolean,
    followVoice: Boolean,
    onFollow: (Boolean) -> Unit,
    anim: String,
    pageStyle: String,
    reserve: androidx.compose.ui.unit.Dp,
    footer: String?,
    onTap: (Int) -> Unit,
    onLongPress: (Int) -> Unit,
    onWord: (String, List<String>, List<String>) -> Unit,
    onNextChapter: (() -> Unit)?,
    register: (top: (() -> Int)?, jump: ((Int) -> Unit)?) -> Unit,
    onPageShown: (Int) -> Unit = {},
    cache: PageCache = PageCache(),
    onAnchor: (Int) -> Unit = {},
    onBlankTap: () -> Unit = {},
    toCurrent: Boolean = true,      // «К текущему месту» may be shown (not while the jumps are locked)
    peeking: Boolean = false,
    focus: Boolean = false,         // 2.26: «чтение глазами» — all but what is heard paler
    onToVoice: () -> Unit = { onFollow(true) },
    onReadHere: (Int) -> Unit = {},
    modifier: Modifier = Modifier
) {
    val dens = LocalDensity.current
    val measurer = rememberTextMeasurer(cacheSize = 0)
    // the type chosen in the reading sheet (size, with serifs or without)
    val cyrillic = remember(book) { BookFont.isCyrillic(book.text) }
    val style = BookFont.style(MaterialTheme.typography.bodyLarge, cyrillic)
    val ctx = androidx.compose.ui.platform.LocalContext.current
    val bg = MaterialTheme.colorScheme.background
    Column(modifier = modifier.background(bg).pageTexture(pageStyle).windowInsetsPadding(WindowInsets.statusBars)) {
        BoxWithConstraints(modifier = Modifier.weight(1f).fillMaxWidth()) {
            val side = BookFont.sidePad(with(dens) { constraints.maxWidth.toDp().value }, dens.fontScale).dp
            val padX = with(dens) { side.roundToPx() }
            val padTop = with(dens) { 12.dp.roundToPx() }
            val padBottom = with(dens) { 6.dp.roundToPx() }
            val gap = with(dens) { 10.dp.roundToPx() }
            val wPx = constraints.maxWidth - 2 * padX
            val hPx = constraints.maxHeight - padTop - padBottom
            val pageKey = listOf(wPx, hPx, style, dens.density, dens.fontScale)
            val pages: List<BookPageOut> = if (wPx <= 0 || hPx <= 0) emptyList()
            else if (cache.key == pageKey) cache.pages
            else remember(book, wPx, hPx, style, dens) {
                paginate(book, { p ->
                    val r = book.paragraphs[p]
                    measurer.measure(
                        buildAnnotatedString {
                            withStyle(ParagraphStyle(textIndent = TextIndent(firstLine = 1.5.em))) { append(book.text.substring(r.first, r.last + 1)) }
                        },
                        style = style,
                        constraints = Constraints(maxWidth = wPx)
                    )
                }, hPx, gap).also { cache.key = pageKey; cache.pages = it }
            }
            val starts = remember(pages) { IntArray(pages.size) { pages[it].start } }
            fun pageOf(abs: Int): Int {
                var lo = 0; var hi = starts.size - 1; var ans = 0
                while (lo <= hi) { val m = (lo + hi) ushr 1; if (starts[m] <= abs) { ans = m; lo = m + 1 } else hi = m - 1 }
                return ans
            }
            val extra = if (onNextChapter != null) 1 else 0
            // the first letter of the page on screen, kept over a new cut of the pages
            var lookedAt by remember(book) { mutableStateOf(-1) }
            if (pages.isNotEmpty()) key(pages) {
                // cut anew (the panel shown or hidden, the type changed): the voice's page, or the page looked at
                val pager = rememberPagerState(initialPage = pageOf((if (!followVoice && lookedAt >= 0) lookedAt else heardAt).coerceAtLeast(0))) { pages.size + extra }
                val scope = rememberCoroutineScope()
                // a swipe by hand: the pages no longer follow the voice (the button brings them back)
                val dragged by pager.interactionSource.collectIsDraggedAsState()
                LaunchedEffect(dragged) { if (dragged) onFollow(false) }
                // the voice moved on to another page: turn it (silently)
                LaunchedEffect(heardAt, followVoice, speaking) {
                    if (!followVoice || heardAt < 0) return@LaunchedEffect
                    val t = pageOf(heardAt)
                    if (t != pager.currentPage && !pager.isScrollInProgress) pager.animateScrollToPage(t)
                }
                // a page turned by hand rustles; the page after the last one opens the next chapter
                var lastSettled by remember { mutableStateOf(pager.settledPage) }
                LaunchedEffect(pager.settledPage) {
                    val s = pager.settledPage
                    // 2.27: the pager keeps its page over a restart (an update of the app): a page number of a
                    // longer chapter is cut down to the page after the last one, and the screen opened on
                    // «Следующая глава» with no text. Not turned there by hand: the page of the place instead.
                    if (s >= pages.size && s == lastSettled) {
                        val to = pageOf((if (!followVoice && lookedAt >= 0) lookedAt else heardAt).coerceAtLeast(0))
                        lastSettled = to
                        pager.scrollToPage(to)
                        return@LaunchedEffect
                    }
                    if (s < pages.size) lookedAt = starts[s]
                    val lastSettled0 = lastSettled
                    if (s != lastSettled && !speaking) PageSound.play(ctx)
                    lastSettled = s
                    if (s != lastSettled0 && !speaking && s < pages.size) { onAnchor(starts[s]); onPageShown(book.chunkAt(starts[s])) }
                    else if (s != lastSettled0 && peeking && s < pages.size) onPageShown(book.chunkAt(starts[s]))
                    if (s >= pages.size) {
                        onNextChapter?.invoke()
                        // 2.27: no next chapter came (none, or it could not be opened): back to the last page,
                        // not left on a page with nothing to do
                        kotlinx.coroutines.delay(2500)
                        if (pager.settledPage >= pages.size) pager.animateScrollToPage(pages.size - 1)
                    }
                }
                DisposableEffect(pages) {
                    register(
                        { book.chunkAt(starts[pager.currentPage.coerceIn(0, pages.size - 1)]) },
                        { i -> book.ranges.getOrNull(i)?.let { r -> scope.launch { pager.scrollToPage(pageOf(r.first)) } } }
                    )
                    onDispose { register(null, null) }
                }
                val curParas = book.ranges.getOrNull(index)?.let { book.paraAt(it.first)..book.paraAt(it.last) } ?: IntRange.EMPTY
                HorizontalPager(state = pager, beyondViewportPageCount = 1, modifier = Modifier.fillMaxSize()) { page ->
                    val o = (pager.currentPage - page) + pager.currentPageOffsetFraction
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .zIndex(if (anim == PageMode.FLIP && o > 0f) 1f else 0f)
                            .graphicsLayer {
                                if (anim == PageMode.FLIP) {
                                    if (o > 0f) {
                                        // the leaf being turned: it stays, swinging round its left edge
                                        translationX = o * size.width
                                        transformOrigin = TransformOrigin(0f, 0.5f)
                                        rotationY = -90f * o.coerceIn(0f, 1f)
                                        cameraDistance = 14f * density
                                    } else if (o < 0f) {
                                        // the page under it: stays where it is
                                        translationX = o * size.width
                                    }
                                }
                            }
                            .background(bg)
                            .pageTexture(pageStyle)
                            // a tap at the left / right edge turns the page (a swipe still goes to the pages)
                            .pointerInput(pager) {
                                awaitEachGesture {
                                    val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
                                    val w = size.width
                                    val zone = if (down.position.x < w * 0.16f) -1 else if (down.position.x > w * 0.84f) 1 else 0
                                    if (zone != 0) {
                                        val up = waitForUpOrCancellation(pass = PointerEventPass.Initial)
                                        if (up != null && (up.position - down.position).getDistance() < viewConfiguration.touchSlop &&
                                            up.uptimeMillis - down.uptimeMillis < 400) {
                                            up.consume()
                                            val to = pager.currentPage + zone
                                            if (to in 0 until pager.pageCount) {
                                                onFollow(false)
                                                scope.launch { pager.animateScrollToPage(to) }
                                            }
                                        }
                                    }
                                }
                            }
                    ) {
                        if (page >= pages.size) {
                            Text(
                                stringResource(AppR.string.page_next_chapter),
                                style = MaterialTheme.typography.titleMedium,
                                color = MaterialTheme.colorScheme.primary,
                                // 2.27: a tap on it opens the next chapter too
                                modifier = Modifier.align(Alignment.Center)
                                    .clickable { onNextChapter?.invoke() }
                                    .padding(16.dp)
                            )
                        } else {
                            // a tap on what is not text (between paragraphs, the margins, below the last line):
                            // the bars come and go, as on the text
                            Column(modifier = Modifier.fillMaxSize()
                                .pointerInput(Unit) { detectTapGestures(onTap = { onBlankTap() }) }
                                .padding(horizontal = side).padding(top = 12.dp)) {
                                val frags = pages[page].frags
                                for ((k, f) in frags.withIndex()) {
                                    if (k > 0) Spacer(modifier = Modifier.height(10.dp))
                                    Box(modifier = Modifier.fillMaxWidth().height(with(dens) { f.height.toDp() }).clipToBounds()) {
                                        Box(modifier = Modifier.layout { m, c ->
                                            val pl = m.measure(c.copy(minHeight = 0, maxHeight = Constraints.Infinity))
                                            layout(pl.width, c.maxHeight) { pl.place(0, -f.top) }
                                        }) {
                                            BookParagraph(
                                                book = book, p = f.p, sentences = sentences,
                                                current = if (f.p in curParas) index else -1,
                                                fraction = if (f.p in curParas) fraction else -1f,
                                                focus = focus,
                                                onLayout = { },
                                                onTap = onTap, onLongPress = onLongPress, onWord = onWord
                                            )
                                        }
                                    }
                                }
                            }
                            // the page's shade while the leaf above it is being turned
                            if (anim == PageMode.FLIP && o < 0f) {
                                Box(modifier = Modifier.fillMaxSize().background(androidx.compose.ui.graphics.Color.Black.copy(alpha = 0.22f * (-o).coerceIn(0f, 1f))))
                            }
                        }
                    }
                }
                if ((!followVoice || peeking) && speaking && toCurrent) {
                    Row(modifier = Modifier.align(Alignment.BottomEnd).padding(8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        androidx.compose.material3.FilledTonalButton(onClick = {
                            onReadHere(book.chunkAt(starts[pager.currentPage.coerceIn(0, pages.size - 1)]))
                        }) { Text(stringResource(AppR.string.player_read_here)) }
                        ExtendedFloatingActionButton(onClick = onToVoice) { Text(stringResource(AppR.string.player_to_current)) }
                    }
                }
                // under the text: the page of the chapter and the place in the book (the panel covers it)
                if (footer != null) {
                    Text(
                        "${(pager.currentPage + 1).coerceAtMost(pages.size)} / ${pages.size}  ·  $footer",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.align(Alignment.BottomCenter).offset(y = reserve - 18.dp)
                    )
                }
            }
        }
        Spacer(modifier = Modifier.height(reserve))
    }
}

/** Shows phrase [i] at the top of the screen without reading it (the progress line while reading by eye). */
private fun onItemClickSilently(
    i: Int, book: BookPage?, layouts: Map<Int, TextLayoutResult>,
    listState: androidx.compose.foundation.lazy.LazyListState, scope: kotlinx.coroutines.CoroutineScope
) {
    scope.launch {
        if (book == null) { listState.scrollToItem(i); return@launch }
        val r = book.ranges.getOrNull(i)
        val p = r?.let { book.paraAt(it.first) } ?: book.paraOfChunk.getOrNull(i) ?: return@launch
        val lay = layouts[p]
        val y = if (r != null && lay != null) {
            val len = lay.layoutInput.text.length
            lay.getLineTop(lay.getLineForOffset((r.first - book.paragraphs[p].first).coerceIn(0, (len - 1).coerceAtLeast(0)))).toInt()
        } else 0
        listState.scrollToItem(p, y)
    }
}

/**
 * "More": contents, search, characters (when not on the panel), saving to an audio file, and the
 * big-phrase view instead of the page.
 */
@Composable
private fun PlayerMoreMenu(
    showList: Boolean,
    onToggleList: () -> Unit,
    onToc: (() -> Unit)? = null,
    onSearch: (() -> Unit)? = null,
    onCharacters: (() -> Unit)? = null,
    onExport: (() -> Unit)?,
    horizontal: Boolean = false,
    onVoiceSettings: (() -> Unit)? = null,
    onSettings: (() -> Unit)? = null,
    onQuotes: (() -> Unit)? = null
) {
    var open by remember { mutableStateOf(false) }
    Box {
        IconButton(onClick = { open = true }) {
            Icon(if (horizontal) Icons.Default.MoreHoriz else Icons.Default.MoreVert, contentDescription = stringResource(AppR.string.player_more))
        }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            onToc?.let { f -> DropdownMenuItem(text = { Text(stringResource(AppR.string.player_toc)) }, onClick = { open = false; f() }) }
            onSearch?.let { f -> DropdownMenuItem(text = { Text(stringResource(AppR.string.search_title)) }, onClick = { open = false; f() }) }
            onCharacters?.let { f -> DropdownMenuItem(text = { Text(stringResource(AppR.string.characters_title)) }, onClick = { open = false; f() }) }
            onExport?.let { f -> DropdownMenuItem(text = { Text(stringResource(AppR.string.player_save_audio)) }, onClick = { open = false; f() }) }
            DropdownMenuItem(
                text = { Text(stringResource(if (showList) AppR.string.player_view_phrase else AppR.string.player_view_page)) },
                onClick = { open = false; onToggleList() }
            )
            onVoiceSettings?.let { f -> DropdownMenuItem(text = { Text(stringResource(AppR.string.player_voice_settings)) }, onClick = { open = false; f() }) }
            onQuotes?.let { f -> DropdownMenuItem(text = { Text(stringResource(AppR.string.quotes_title)) }, onClick = { open = false; f() }) }
        }
    }
}

/** The word around [i] in [s] ("кто-то" whole), without stress marks and soft hyphens; null if none. */
internal fun wordAt(s: String, i: Int): String? {
    if (s.isEmpty()) return null
    fun isW(c: Char) = c.isLetter() || c == '\u0301' || c == '\u00AD' || c == '+'
    var a = i.coerceIn(0, s.length - 1)
    if (!isW(s[a])) { if (a > 0 && isW(s[a - 1])) a-- else return null }
    var st = a
    while (st > 0 && (isW(s[st - 1]) || (s[st - 1] == '-' && st > 1 && s[st - 2].isLetter()))) st--
    var en = a + 1
    while (en < s.length && (isW(s[en]) || (s[en] == '-' && en + 1 < s.length && s[en + 1].isLetter()))) en++
    return s.substring(st, en).filter { it.isLetter() || it == '-' }.takeIf { w -> w.any { it.isLetter() } }
}

/**
 * The word at [i] and up to [n] words before it (nearest first) and after it. 1.91: across commas,
 * dashes and quotes too (a context word for «все/всё» is often behind a comma), but not past the end
 * of the sentence (. ! ? …).
 */
internal fun wordsAround(s: String, i: Int, n: Int = 3): Triple<List<String>, String, List<String>>? {
    val w = wordAt(s, i) ?: return null
    fun isW(c: Char) = c.isLetter() || c == '\u0301' || c == '\u00AD' || c == '+' || c == '-'
    fun end(c: Char) = c == '.' || c == '!' || c == '?' || c == '…' || c == '\n' || c == '\u2029'
    var a = i.coerceIn(0, s.length - 1)
    if (!isW(s[a]) && a > 0) a--
    var st = a; while (st > 0 && isW(s[st - 1])) st--
    var en = a + 1; while (en < s.length && isW(s[en])) en++
    val before = ArrayList<String>()
    var j = st - 1
    while (before.size < n) {
        while (j >= 0 && !isW(s[j]) && !end(s[j])) j--
        if (j < 0 || end(s[j])) break
        var b = j; while (b > 0 && isW(s[b - 1])) b--
        wordAt(s, j)?.let { before += it }
        j = b - 1
    }
    val after = ArrayList<String>()
    var k = en
    while (after.size < n) {
        while (k < s.length && !isW(s[k]) && !end(s[k])) k++
        if (k >= s.length || end(s[k])) break
        var e = k; while (e < s.length && isW(s[e])) e++
        wordAt(s, k)?.let { after += it }
        k = e
    }
    return Triple(before, w, after)
}

/** One paragraph of the book page; the phrase being read is shaded, the sentence heard — darker. */
@Composable
private fun BookParagraph(
    book: BookPage,
    p: Int,
    sentences: List<String>,
    current: Int,
    fraction: Float,
    mark: Int = -1,                 // 2.00: the phrase where the sleep timer was started — underlined
    focus: Boolean = false,         // 2.26: «чтение глазами» — all but what is heard paler
    onLayout: (TextLayoutResult) -> Unit,
    onTap: (Int) -> Unit,
    onLongPress: (Int) -> Unit,
    onWord: (String, List<String>, List<String>) -> Unit = { _, _, _ -> }
) {
    val pr = book.paragraphs[p]
    val onSurface = MaterialTheme.colorScheme.onSurface
    // 2.30: a marker, as in Moon+ Reader: the theme's colour at a fifth was hardly seen on the paper pages.
    // 2.32: a calm blue, as Google Play Books reads aloud (the yellow of 2.30 was too loud on the paper);
    // the word being heard a little deeper, as in Voice Dream.
    val darkPage = onSurface.luminance() > 0.5f
    val blue = androidx.compose.ui.graphics.Color(if (darkPage) 0xFF6E9BE0 else 0xFF4A7FC9)
    val shade = blue.copy(alpha = if (darkPage) 0.20f else 0.12f)
    val strong = blue.copy(alpha = if (darkPage) 0.30f else 0.20f)
    val ann = buildAnnotatedString {
        withStyle(ParagraphStyle(textIndent = TextIndent(firstLine = 1.5.em))) {
            append(book.text.substring(pr.first, pr.last + 1))
        }
        val r = book.ranges.getOrNull(current)
        if (r != null && r.last >= pr.first && r.first <= pr.last) {
            fun shadeRange(a: Int, b: Int, color: androidx.compose.ui.graphics.Color) {
                val s = maxOf(a, pr.first) - pr.first
                val e = minOf(b, pr.last) + 1 - pr.first
                if (e > s) addStyle(SpanStyle(background = color), s, e)
            }
            // while reading: just the sentence being heard, as in Moon+; paused: the whole phrase
            val heard = if (fraction < 0f || sentences.mainPhrase(current) != current) null else
                com.brahmadeo.supertonic.tts.utils.SpokenProgress.sentenceAt(sentences[current], fraction)
                    ?.let { mapSub(book.text, r, sentences[current], it) }
            if (heard != null) shadeRange(heard.first, heard.last, strong) else shadeRange(r.first, r.last, shade)
            // (2.33: no word lit inside the sentence — it ran not quite with the voice and drew the eye; the
            // sentence is enough, owner's choice)
            if (focus) {
                val f = heard ?: r
                val s = maxOf(f.first, pr.first) - pr.first
                val e = minOf(f.last, pr.last) + 1 - pr.first
                if (e > s) addStyle(SpanStyle(color = onSurface), s, e)
            }
        }
        val m = book.ranges.getOrNull(mark)
        if (m != null && m.last >= pr.first && m.first <= pr.last) {
            val s = maxOf(m.first, pr.first) - pr.first
            val e = minOf(m.last, pr.last) + 1 - pr.first
            if (e > s) addStyle(SpanStyle(textDecoration = androidx.compose.ui.text.style.TextDecoration.Underline), s, e)
        }
    }
    var layout by remember { mutableStateOf<TextLayoutResult?>(null) }
    val tap by rememberUpdatedState(onTap)
    val long by rememberUpdatedState(onLongPress)
    val word by rememberUpdatedState(onWord)
    Text(
        ann,
        style = BookFont.style(MaterialTheme.typography.bodyLarge, remember(book) { BookFont.isCyrillic(book.text) }),
        color = if (focus) onSurface.copy(alpha = 0.42f) else onSurface,
        onTextLayout = { layout = it; onLayout(it) },
        modifier = Modifier
            .fillMaxWidth()
            .pointerInput(book, p) {
                detectTapGestures(
                    onTap = { pos -> layout?.let { tap(book.chunkAt(pr.first + it.getOffsetForPosition(pos))) } },
                    onLongPress = { pos -> layout?.let { long(book.chunkAt(pr.first + it.getOffsetForPosition(pos))) } },
                    // the word under the finger → "where is the stress?"
                    onDoubleTap = { pos ->
                        layout?.let { l ->
                            val para = book.text.substring(pr.first, pr.last + 1)
                            wordsAround(para, l.getOffsetForPosition(pos))?.let { (b, w, a) -> word(w, b, a) }
                        }
                    }
                )
            }
    )
}

/** Sleep timer: a clock (or the minutes left); tap — 15…60 minutes, to the end of the chapter, off. */
@Composable
private fun SleepButton(left: Int?, onSet: (Int) -> Unit, onMark: (() -> Unit)? = null) {
    var open by remember { mutableStateOf(false) }
    val chapterEnd = com.brahmadeo.supertonic.tts.utils.SleepTimer.CHAPTER_END
    Box {
        IconButton(onClick = { open = true }) {
            when {
                left == null -> Icon(Icons.Default.Timer, contentDescription = stringResource(AppR.string.sleep_title))
                left == chapterEnd -> Text(stringResource(AppR.string.sleep_chapter_short), style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.primary)
                else -> Text("$left′", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
            }
        }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            val times = com.brahmadeo.supertonic.tts.utils.SleepTimer.choices(androidx.compose.ui.platform.LocalContext.current)
            for (m in times) {
                DropdownMenuItem(text = { Text(if (m == chapterEnd) stringResource(AppR.string.sleep_chapter) else stringResource(AppR.string.sleep_minutes_fmt, m)) },
                    onClick = { open = false; onSet(m) })
            }
            if (chapterEnd !in times) DropdownMenuItem(text = { Text(stringResource(AppR.string.sleep_chapter)) },
                onClick = { open = false; onSet(chapterEnd) })
            if (left != null) {
                DropdownMenuItem(text = { Text(stringResource(AppR.string.sleep_off)) },
                    onClick = { open = false; onSet(0) })
            }
            if (onMark != null) {
                HorizontalDivider()
                DropdownMenuItem(text = { Text(stringResource(AppR.string.sleep_to_mark)) },
                    leadingIcon = { Icon(Icons.Default.Timer, contentDescription = null) },
                    onClick = { open = false; onMark() })
            }
        }
    }
}

/** Speed: a small "1.0×" button; tap — a slider and quick values. */
@Composable
private fun SpeedButton(speed: Float, onChange: (Float) -> Unit, onDone: () -> Unit) {
    var open by remember { mutableStateOf(false) }
    Box {
        TextButton(onClick = { open = true }) {
            Text(speedText(speed) + "×", style = MaterialTheme.typography.titleSmall)
        }
        DropdownMenu(expanded = open, onDismissRequest = { open = false; onDone() }) {
            Column(modifier = Modifier.width(290.dp).padding(horizontal = 16.dp, vertical = 4.dp)) {
                Text(stringResource(AppR.string.speed_label), style = MaterialTheme.typography.titleSmall)
                Slider(
                    value = speed,
                    onValueChange = { onChange(Math.round(it * 10f) / 10f) },
                    onValueChangeFinished = onDone,
                    valueRange = SPEED_MIN..SPEED_MAX,
                    steps = 19
                )
                SpeedFine(speed, { onChange(it); onDone() }, Modifier.align(Alignment.CenterHorizontally))
                Row(horizontalArrangement = Arrangement.SpaceBetween, modifier = Modifier.fillMaxWidth()) {
                    for (v in listOf(1.0f, 1.3f, 1.6f, 2.0f)) {
                        TextButton(onClick = { onChange(v); onDone(); open = false }) {
                            Text(String.format(java.util.Locale.US, "%.1f", v))
                        }
                    }
                }
            }
        }
    }
}

/** A phrase-skip button; a long press jumps five phrases. */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun SkipButton(
    icon: ImageVector,
    description: String,
    enabled: Boolean,
    onClick: () -> Unit,
    onLongClick: () -> Unit
) {
    Box(
        modifier = Modifier
            .size(44.dp)
            .clip(CircleShape)
            .combinedClickable(enabled = enabled, onClick = onClick, onLongClick = onLongClick),
        contentAlignment = Alignment.Center
    ) {
        Icon(
            icon,
            contentDescription = description,
            modifier = Modifier.size(30.dp),
            tint = if (enabled) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurface.copy(alpha = 0.3f)
        )
    }
}

/** [text] with the word being spoken at [fraction] lit (karaoke); fraction < 0 → plain. */
@Composable
private fun withSpokenWord(text: String, fraction: Float): androidx.compose.ui.text.AnnotatedString {
    if (fraction < 0f) return androidx.compose.ui.text.AnnotatedString(text)
    // the sentence being heard, shaded — calmer than a jumping word
    val r = com.brahmadeo.supertonic.tts.utils.SpokenProgress.sentenceAt(text, fraction) ?: return androidx.compose.ui.text.AnnotatedString(text)
    val lit = androidx.compose.ui.text.SpanStyle(
        background = MaterialTheme.colorScheme.primary.copy(alpha = 0.22f)
    )
    return androidx.compose.ui.text.buildAnnotatedString {
        append(text)
        addStyle(lit, r.first, r.last + 1)
    }
}

/** The sentence being read, large; the previous and next ones faded. Tap: the full list. */
@Composable
@OptIn(ExperimentalFoundationApi::class)
private fun KaraokeText(sentences: List<String>, index: Int, onClick: () -> Unit, onLongClick: () -> Unit = {}, fraction: Float = -1f) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .combinedClickable(onClick = onClick, onLongClick = onLongClick)
            .padding(vertical = 12.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        if (sentences.isEmpty()) return@Column
        val faded = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.55f)
        sentences.getOrNull(index - 1)?.let {
            Text(it, style = MaterialTheme.typography.bodyLarge, color = faded, textAlign = TextAlign.Center,
                maxLines = 3, overflow = TextOverflow.Ellipsis)
            Spacer(modifier = Modifier.height(20.dp))
        }
        Text(
            withSpokenWord(sentences[index], fraction),
            style = MaterialTheme.typography.headlineSmall,
            fontWeight = FontWeight.Medium,
            color = MaterialTheme.colorScheme.onSurface,
            textAlign = TextAlign.Center
        )
        sentences.getOrNull(index + 1)?.let {
            Spacer(modifier = Modifier.height(20.dp))
            Text(it, style = MaterialTheme.typography.bodyLarge, color = faded, textAlign = TextAlign.Center,
                maxLines = 3, overflow = TextOverflow.Ellipsis)
        }
    }
}

@Composable
@OptIn(ExperimentalFoundationApi::class)
fun SentenceItem(
    text: String,
    isActive: Boolean,
    onClick: () -> Unit,
    onLongClick: () -> Unit = {},
    spokenFraction: Float = -1f,
    sleepMark: Boolean = false       // 2.00: the sleep timer was started at this phrase
) {
    val containerColor by animateColorAsState(
        if (isActive) MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.7f) else MaterialTheme.colorScheme.surface
    )
    val contentColor by animateColorAsState(
        if (isActive) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.onSurface
    )

    Card(
        colors = CardDefaults.cardColors(
            containerColor = containerColor,
            contentColor = contentColor
        ),
        border = if (isActive) BorderStroke(1.dp, MaterialTheme.colorScheme.primary) else BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f)),
        shape = MaterialTheme.shapes.medium,
        modifier = Modifier
            .fillMaxWidth()
            .combinedClickable(onClick = onClick, onLongClick = onLongClick)
    ) {
        Row(
            modifier = Modifier.padding(16.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            if (isActive) {
                Box(
                    modifier = Modifier
                        .width(4.dp)
                        .height(24.dp)
                        .background(MaterialTheme.colorScheme.primary, MaterialTheme.shapes.extraSmall)
                )
                Spacer(modifier = Modifier.width(12.dp))
            }
            Text(
                text = if (isActive) withSpokenWord(text, spokenFraction) else androidx.compose.ui.text.AnnotatedString(text),
                style = if (isActive) MaterialTheme.typography.bodyLarge.copy(fontWeight = FontWeight.Bold) else MaterialTheme.typography.bodyLarge,
                modifier = Modifier.weight(1f)
            )
            if (sleepMark) Icon(Icons.Default.Timer, contentDescription = stringResource(AppR.string.sleep_mark_here),
                tint = MaterialTheme.colorScheme.tertiary, modifier = Modifier.padding(start = 8.dp).size(18.dp))
        }
    }
}

/** 2.13: «Аа» on the panel — the look of the book (type, lines, margins, page), as in Kobo and Moon+. */
@Composable
private fun AaButton(onClick: () -> Unit) {
    IconButton(onClick = onClick, modifier = Modifier.size(36.dp)) {
        Text("Аа", style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}
