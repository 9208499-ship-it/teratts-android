package com.brahmadeo.supertonic.tts.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.FormatQuote
import androidx.compose.material.icons.filled.Share
import androidx.compose.material.icons.filled.People
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Spellcheck
import androidx.compose.material.icons.filled.Star
import androidx.compose.material.icons.filled.Subject
import androidx.compose.material.icons.filled.Timer
import androidx.compose.material.icons.filled.Toc
import androidx.compose.material.icons.filled.Translate
import androidx.compose.material.icons.filled.LinearScale
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.brahmadeo.supertonic.tts.R as AppR

/**
 * The reading's own settings, a sheet from below the player (after eReader Prestigio's TTS panel).
 * What is in it depends on what is going on (as in readers: pallado, 4PDA): reading by eye — the look
 * of the book (the page, own picture, the type, pages or ribbon); listening — the voice (the pace,
 * the sleep timer, the voice, the model, the roles). The quotes, the contents, the search — in both.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ReadingSheet(
    onDismiss: () -> Unit,
    speed: Float,
    onSpeedChange: (Float) -> Unit,
    sleepLeft: Int?,
    onSleepTimer: (Int) -> Unit,
    onSleepMark: (() -> Unit)? = null,
    voiceNow: String,
    onVoicePick: (String) -> Unit,
    onEngine: (String) -> Unit,
    onRoles: (Boolean) -> Unit,
    onFootnotes: (Boolean) -> Unit,
    onQuote: (() -> Unit)?,
    onQuotes: (() -> Unit)?,
    onToc: (() -> Unit)?,
    onSearch: (() -> Unit)?,
    // 2.39: the whole book on one line
    onTimeline: (() -> Unit)? = null,
    onCharacters: () -> Unit,
    onStress: (() -> Unit)? = null,
    // 3.25: a book's names and rare words
    onWords: (() -> Unit)? = null,
    showList: Boolean,
    onToggleList: () -> Unit,
    onSettings: () -> Unit,
    onVoiceSettings: () -> Unit,
    pageStyle: String = PageStyles.PLAIN,
    onPageStyle: (String) -> Unit = {},
    paged: Boolean = false,
    onPaged: (Boolean) -> Unit = {},
    pageAnim: String = PageMode.FLIP,
    onPageAnim: (String) -> Unit = {},
    pageSound: Boolean = true,
    onPageSound: (Boolean) -> Unit = {},
    typeset: Boolean = true,
    onTypeset: (Boolean) -> Unit = {},
    // the voice is reading (its settings) or not (the book's look)
    speaking: Boolean = true,
    hasCustomPage: Boolean = false,
    onPickPage: () -> Unit = {},
    fontSize: Float = BookFont.DEFAULT,
    onFontSize: (Float) -> Unit = {},
    fontFamily: String = BookFont.SERIF,
    onFontFamily: (String) -> Unit = {},
    // Pocket: the fast or the slow model
    onPocketVariant: (String) -> Unit = {}
) {
    val context = LocalContext.current
    val assets = com.brahmadeo.supertonic.tts.utils.AssetManager
    val sheet = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    var engine by remember { mutableStateOf(assets.engine(context)) }
    val pocketReady = remember { assets.shtormReady(context) }
    val vanyaReady = remember { assets.vanyaReady(context) }
    val teraReady = remember { assets.teraReady(context) }
    val voices = remember(engine) { com.brahmadeo.supertonic.tts.utils.RolePrefs.availableVoices(context) }
    var voice by remember { mutableStateOf(voiceNow) }
    var voicesOpen by remember { mutableStateOf(false) }
    var roles by remember { mutableStateOf(com.brahmadeo.supertonic.tts.utils.RolePrefs.enabled(context)) }
    var pace by remember(speed) { mutableStateOf(speed) }
    fun stem(f: String) = f.substringAfterLast('/').substringBeforeLast('.')

    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = sheet) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp)
                .navigationBarsPadding()
                .padding(bottom = 12.dp)
        ) {
            // ---- at hand: the phrase to the quotes, the quotes, the contents, the search, the characters, the view ----
            // (2.07: seven at most — scrolls sideways on a narrow screen)
            Row(modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.SpaceEvenly) {
                if (onQuote != null) SheetAction(Icons.Default.Star, stringResource(AppR.string.quote_add_short)) { onQuote() }
                if (onQuotes != null) SheetAction(Icons.Default.FormatQuote, stringResource(AppR.string.quotes_title)) { onDismiss(); onQuotes() }
                if (onToc != null) SheetAction(Icons.Default.Toc, stringResource(AppR.string.player_toc)) { onDismiss(); onToc() }
                if (onTimeline != null) SheetAction(Icons.Default.LinearScale, "Шкала") { onDismiss(); onTimeline() }
                if (onSearch != null) SheetAction(Icons.Default.Search, stringResource(AppR.string.sheet_search)) { onDismiss(); onSearch() }
                SheetAction(Icons.Default.People, stringResource(AppR.string.characters_title)) { onDismiss(); onCharacters() }
                if (onStress != null) SheetAction(Icons.Default.Spellcheck, stringResource(AppR.string.stress_chapter_short)) { onDismiss(); onStress() }
                if (onWords != null) SheetAction(Icons.Default.Translate, stringResource(AppR.string.words_short)) { onDismiss(); onWords() }
                SheetAction(Icons.Default.Subject, stringResource(if (showList) AppR.string.sheet_view_phrase else AppR.string.sheet_view_page)) {
                    onDismiss(); onToggleList()
                }
            }
            HorizontalDivider(modifier = Modifier.padding(vertical = 8.dp))

            val notesOn = remember { com.brahmadeo.supertonic.tts.utils.ReadingTools.footnotes(context) }
            Text(stringResource(AppR.string.footnotes), style = MaterialTheme.typography.titleSmall)
            Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                for (on in listOf(false, true)) {
                    FilterChip(selected = notesOn == on, onClick = {
                        if (on != notesOn) { onDismiss(); onFootnotes(on) }
                    }, label = { Text(stringResource(if (on) AppR.string.footnotes_read else AppR.string.footnotes_skip)) })
                }
            }
            Text(stringResource(AppR.string.footnotes_hint), style = MaterialTheme.typography.bodySmall)
            HorizontalDivider(modifier = Modifier.padding(vertical = 8.dp))

            if (!speaking) LookControls(
                pageStyle = pageStyle, onPageStyle = onPageStyle, hasCustomPage = hasCustomPage, onPickPage = onPickPage,
                fontSize = fontSize, onFontSize = onFontSize, fontFamily = fontFamily, onFontFamily = onFontFamily,
                typeset = typeset, onTypeset = onTypeset, paged = paged, onPaged = onPaged,
                pageAnim = pageAnim, onPageAnim = onPageAnim, pageSound = pageSound, onPageSound = onPageSound
            )

            if (speaking) {

            // ---- the pace ----
            Text(stringResource(AppR.string.speed_label), style = MaterialTheme.typography.titleSmall)
            Slider(
                value = pace,
                onValueChange = { pace = Math.round(it * 10f) / 10f },
                onValueChangeFinished = { onSpeedChange(pace) },
                valueRange = SPEED_MIN..SPEED_MAX,
                steps = 19
            )
            SpeedFine(pace, { pace = it; onSpeedChange(it) }, Modifier.align(Alignment.CenterHorizontally))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState())) {
                for (v in listOf(0.8f, 1.0f, 1.3f, 1.6f, 2.0f)) {
                    FilterChip(
                        selected = Math.abs(pace - v) < 0.005f,
                        onClick = { pace = v; onSpeedChange(v) },
                        label = { Text(String.format(java.util.Locale.US, "%.1f", v)) }
                    )
                }
            }

            // ---- the sleep timer ----
            Spacer(modifier = Modifier.padding(top = 6.dp))
            Text(stringResource(AppR.string.sleep_title), style = MaterialTheme.typography.titleSmall)
            val chapterEnd = com.brahmadeo.supertonic.tts.utils.SleepTimer.CHAPTER_END
            val sleepCtx = androidx.compose.ui.platform.LocalContext.current
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState())) {
                // the last choice first; the order does not jump while the sheet is open
                val times = remember { com.brahmadeo.supertonic.tts.utils.SleepTimer.choices(sleepCtx) }
                for (m in times) {
                    if (m == chapterEnd) FilterChip(selected = sleepLeft == chapterEnd, onClick = { onSleepTimer(m) },
                        label = { Text(stringResource(AppR.string.sleep_chapter_chip)) })
                    else FilterChip(selected = false, onClick = { onSleepTimer(m) },
                        label = { Text(stringResource(AppR.string.sleep_minutes_fmt, m)) })
                }
                if (chapterEnd !in times) FilterChip(selected = sleepLeft == chapterEnd, onClick = { onSleepTimer(chapterEnd) },
                    label = { Text(stringResource(AppR.string.sleep_chapter_chip)) })
                if (sleepLeft != null) {
                    FilterChip(selected = false, onClick = { onSleepTimer(0) },
                        label = { Text(stringResource(AppR.string.sleep_off)) })
                }
            }
            if (onSleepMark != null) {
                TextButton(onClick = { onDismiss(); onSleepMark() }) {
                    Icon(Icons.Default.Timer, contentDescription = null, modifier = Modifier.size(18.dp))
                    Text(stringResource(AppR.string.sleep_to_mark), modifier = Modifier.padding(start = 6.dp))
                }
            }
            SleepSettings()

            HorizontalDivider(modifier = Modifier.padding(vertical = 8.dp))

            // ---- the voice: tap — the list right here; a voice chosen — the reading goes on in it ----
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.fillMaxWidth().clickable { voicesOpen = !voicesOpen }.padding(vertical = 6.dp)
            ) {
                Text(stringResource(AppR.string.main_voice_label), style = MaterialTheme.typography.titleSmall, modifier = Modifier.weight(1f))
                Text(
                    com.brahmadeo.supertonic.tts.utils.VoiceLibrary.label(voices.firstOrNull { stem(it) == stem(voice) } ?: voice),
                    style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.primary,
                    maxLines = 1, overflow = TextOverflow.Ellipsis
                )
                Text(if (voicesOpen) "  ▴" else "  ▾", color = MaterialTheme.colorScheme.primary)
            }
            if (voicesOpen) {
                Surface(color = MaterialTheme.colorScheme.surfaceVariant, shape = MaterialTheme.shapes.small) {
                    Column(modifier = Modifier.fillMaxWidth().heightIn(max = 260.dp).verticalScroll(rememberScrollState())) {
                        for (v in voices) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                modifier = Modifier.fillMaxWidth().clickable {
                                    voice = v; voicesOpen = false; onVoicePick(v)
                                }.padding(horizontal = 4.dp)
                            ) {
                                RadioButton(selected = stem(v) == stem(voice), onClick = { voice = v; voicesOpen = false; onVoicePick(v) })
                                Text(com.brahmadeo.supertonic.tts.utils.VoiceLibrary.label(v), style = MaterialTheme.typography.bodyMedium)
                            }
                        }
                    }
                }
            }

            // ---- the model ----
            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth().padding(top = 4.dp)) {
                Text(stringResource(AppR.string.sheet_model), style = MaterialTheme.typography.titleSmall, modifier = Modifier.weight(1f))
                FilterChip(
                    selected = engine == assets.ENGINE_TERA,
                    onClick = {
                        // 1.93: TeraTTS not downloaded (Pocket or Vanya alone): its download is in the settings
                        if (!teraReady) { onDismiss(); onVoiceSettings() }
                        else if (engine != assets.ENGINE_TERA) { engine = assets.ENGINE_TERA; onEngine(engine) }
                    },
                    label = { Text(stringResource(AppR.string.engine_tera)) }
                )
                Spacer(modifier = Modifier.width(8.dp))
                FilterChip(
                    selected = engine == assets.ENGINE_SHTORM,
                    onClick = {
                        // not downloaded yet: it is downloaded in the settings
                        if (!pocketReady) { onDismiss(); onVoiceSettings() }
                        else if (engine != assets.ENGINE_SHTORM) { engine = assets.ENGINE_SHTORM; onEngine(engine) }
                    },
                    label = { Text(stringResource(AppR.string.sheet_engine_pocket)) }
                )
                Spacer(modifier = Modifier.width(8.dp))
                FilterChip(
                    selected = engine == assets.ENGINE_VANYA,
                    onClick = {
                        if (!vanyaReady) { onDismiss(); onVoiceSettings() }
                        else if (engine != assets.ENGINE_VANYA) { engine = assets.ENGINE_VANYA; onEngine(engine) }
                    },
                    label = { Text(stringResource(AppR.string.sheet_engine_vanya)) }
                )
            }
            // Pocket's two models (when both are here): fast or slow — the reading goes on in the chosen one
            if (engine == assets.ENGINE_SHTORM && remember { assets.shtormSlowReady(context) }) {
                var variant by remember { mutableStateOf(assets.shtormVariant(context)) }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth().padding(top = 2.dp),
                    verticalAlignment = Alignment.CenterVertically) {
                    Spacer(modifier = Modifier.weight(1f))
                    FilterChip(selected = variant == assets.VARIANT_FAST, onClick = {
                        if (variant != assets.VARIANT_FAST) { variant = assets.VARIANT_FAST; onPocketVariant(variant) }
                    }, label = { Text(stringResource(AppR.string.shtorm_variant_fast_short)) })
                    FilterChip(selected = variant == assets.VARIANT_SLOW, onClick = {
                        if (variant != assets.VARIANT_SLOW) { variant = assets.VARIANT_SLOW; onPocketVariant(variant) }
                    }, label = { Text(stringResource(AppR.string.shtorm_variant_slow_short)) })
                }
            }

            // ---- the roles ----
            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
                Text(stringResource(AppR.string.roles_title), style = MaterialTheme.typography.titleSmall, modifier = Modifier.weight(1f))
                Switch(checked = roles, onCheckedChange = { roles = it; onRoles(it) })
            }
            // ---- 1.85: «Звучание» at hand — switched while listening, to compare by ear ----
            run {
                val sc = com.brahmadeo.supertonic.tts.utils.SoundColor
                var sound by remember { mutableStateOf(sc.preset(context)) }
                var open by remember { mutableStateOf(false) }
                Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
                    Text(stringResource(AppR.string.sound_title), style = MaterialTheme.typography.titleSmall, modifier = Modifier.weight(1f))
                    androidx.compose.foundation.layout.Box {
                        TextButton(onClick = { open = true }) { Text(sc.label(context, sound), maxLines = 1, overflow = TextOverflow.Ellipsis) }
                        androidx.compose.material3.DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
                            for (id in sc.choices(context)) androidx.compose.material3.DropdownMenuItem(
                                text = { Text(sc.label(context, id)) },
                                onClick = { sound = id; sc.setPreset(context, id); open = false }
                            )
                        }
                    }
                }
            }
            // ---- 2.06: «Усиление громкости» at hand — set while listening ----
            run {
                val vb = com.brahmadeo.supertonic.tts.utils.VoiceBoost
                var boost by remember { mutableStateOf(vb.db(context)) }
                var open by remember { mutableStateOf(false) }
                fun label(v: Int) = if (v == 0) context.getString(AppR.string.boost_off) else "+$v дБ"
                Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
                    Text(stringResource(AppR.string.boost_short), style = MaterialTheme.typography.titleSmall, modifier = Modifier.weight(1f))
                    androidx.compose.foundation.layout.Box {
                        TextButton(onClick = { open = true }) { Text(label(boost), maxLines = 1) }
                        androidx.compose.material3.DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
                            for (v in listOf(0, 3, 6, 9, 12)) androidx.compose.material3.DropdownMenuItem(
                                text = { Text(label(v)) },
                                onClick = { boost = v; vb.setDb(context, v); open = false }
                            )
                        }
                    }
                }
            }
            // ---- 2.09: the step of ⏪ ⏩ (and of the headphones' buttons) ----
            run {
                val ss = com.brahmadeo.supertonic.tts.utils.SkipStep
                var sec by remember { mutableStateOf(ss.seconds(context)) }
                var open by remember { mutableStateOf(false) }
                Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
                    Text(stringResource(AppR.string.skip_short), style = MaterialTheme.typography.titleSmall, modifier = Modifier.weight(1f))
                    androidx.compose.foundation.layout.Box {
                        TextButton(onClick = { open = true }) { Text("$sec с", maxLines = 1) }
                        androidx.compose.material3.DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
                            for (v in ss.CHOICES) androidx.compose.material3.DropdownMenuItem(
                                text = { Text("$v с") },
                                onClick = { sec = v; ss.setSeconds(context, v); open = false }
                            )
                        }
                    }
                }
            }
            // ---- the background music (when music is chosen in the settings): on / off at hand ----
            val music = com.brahmadeo.supertonic.tts.utils.BackgroundMusic
            if (remember { music.track(context) != null }) {
                var musicOn by remember { mutableStateOf(music.enabled(context)) }
                Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
                    Text(stringResource(AppR.string.music_title), style = MaterialTheme.typography.titleSmall, modifier = Modifier.weight(1f))
                    Switch(checked = musicOn, onCheckedChange = { musicOn = it; music.setEnabled(context, it) })
                }
            }
            }

            HorizontalDivider(modifier = Modifier.padding(vertical = 6.dp))
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                if (speaking) TextButton(onClick = { onDismiss(); onVoiceSettings() }) { Text(stringResource(AppR.string.player_voice_settings)) }
                else Spacer(modifier = Modifier.width(1.dp))
                TextButton(onClick = { onDismiss(); onSettings() }) { Text(stringResource(AppR.string.sheet_all_settings)) }
            }
        }
    }
}

/** One of the actions at hand: a sign and a short word under it. */
@Composable
private fun SheetAction(icon: ImageVector, label: String, onClick: () -> Unit) {
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        modifier = Modifier
            .width(58.dp)
            .clickable(onClick = onClick)
            .padding(vertical = 6.dp)
    ) {
        Icon(icon, contentDescription = label, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(26.dp))
        Text(
            label, style = MaterialTheme.typography.labelSmall, textAlign = TextAlign.Center,
            maxLines = 2, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(top = 2.dp)
        )
    }
}

/**
 * The sleep timer while it is on, a thin line under the buttons: how long is left, "+15 min" and off
 * (as in eReader Prestigio — the timer is in sight and is put off with one tap).
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun SleepStrip(left: Int, onSet: (Int) -> Unit, onMark: (() -> Unit)? = null) {
    val chapterEnd = com.brahmadeo.supertonic.tts.utils.SleepTimer.CHAPTER_END
    // 3.14: with a large font the text was squeezed into a narrow column between the buttons; now the buttons
    // go to the next line when they do not fit beside it.
    FlowRow(
        horizontalArrangement = Arrangement.SpaceBetween,
        modifier = Modifier.fillMaxWidth().padding(horizontal = 4.dp)
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.heightIn(min = 48.dp)) {
            Icon(Icons.Default.Timer, contentDescription = null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(18.dp))
            Text(
                if (left == chapterEnd) stringResource(AppR.string.sleep_strip_chapter)
                else stringResource(AppR.string.sleep_strip_minutes, left),
                style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(start = 6.dp)
            )
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            if (onMark != null) IconButton(onClick = onMark) {
                Icon(Icons.Default.Timer, contentDescription = stringResource(AppR.string.sleep_to_mark), tint = MaterialTheme.colorScheme.tertiary)
            }
            TextButton(onClick = { onSet(com.brahmadeo.supertonic.tts.utils.SleepTimer.PLUS15) }) { Text(stringResource(AppR.string.sleep_plus15)) }
            TextButton(onClick = { onSet(0) }) { Text(stringResource(AppR.string.sleep_off)) }
        }
    }
}

/**
 * 2.00: the sleep timer's settings, folded under the times: always on, fading out, shaking, the mark.
 */
@Composable
private fun SleepSettings() {
    val context = LocalContext.current
    val st = com.brahmadeo.supertonic.tts.utils.SleepTimer
    var open by remember { mutableStateOf(false) }
    var auto by remember { mutableStateOf(st.auto(context)) }
    var fade by remember { mutableStateOf(st.fade(context)) }
    var shake by remember { mutableStateOf(st.shake(context)) }
    var after by remember { mutableStateOf(st.shakeAfter(context)) }
    var sens by remember { mutableStateOf(st.shakeSens(context)) }
    var vibrate by remember { mutableStateOf(st.shakeVibrate(context)) }
    var mark by remember { mutableStateOf(st.markOn(context)) }
    Row(verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier.fillMaxWidth().clickable { open = !open }.padding(vertical = 6.dp)) {
        Text(stringResource(AppR.string.sleep_settings), style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.primary, modifier = Modifier.weight(1f))
        Icon(if (open) Icons.Default.ExpandLess else Icons.Default.ExpandMore, contentDescription = null)
    }
    if (!open) return
    @Composable
    fun SwitchRow(title: Int, desc: Int?, on: Boolean, set: (Boolean) -> Unit) {
        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth().padding(vertical = 2.dp)) {
            Column(modifier = Modifier.weight(1f)) {
                Text(stringResource(title), style = MaterialTheme.typography.bodyMedium)
                if (desc != null) Text(stringResource(desc), style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            Switch(checked = on, onCheckedChange = set)
        }
    }
    @Composable
    fun Chips(values: List<Int>, now: Int, label: @Composable (Int) -> String, set: (Int) -> Unit) {
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState())) {
            for (v in values) FilterChip(selected = v == now, onClick = { set(v) }, label = { Text(label(v)) })
        }
    }
    SwitchRow(AppR.string.sleep_auto, AppR.string.sleep_auto_desc, auto) { auto = it; st.setAuto(context, it) }
    Text(stringResource(AppR.string.sleep_fade), style = MaterialTheme.typography.bodyMedium, modifier = Modifier.padding(top = 6.dp))
    Chips(st.FADES, fade, { v -> if (v == 0) stringResource(AppR.string.sleep_none) else stringResource(AppR.string.sleep_seconds_fmt, v) }) {
        fade = it; st.setFade(context, it)
    }
    SwitchRow(AppR.string.sleep_shake, AppR.string.sleep_shake_desc, shake) { shake = it; st.setShake(context, it) }
    if (shake) {
        Text(stringResource(AppR.string.sleep_shake_after), style = MaterialTheme.typography.bodyMedium, modifier = Modifier.padding(top = 4.dp))
        Chips(st.SHAKE_AFTER, after, { v -> if (v == 0) stringResource(AppR.string.sleep_none) else stringResource(AppR.string.sleep_minutes_fmt, v) }) {
            after = it; st.setShakeAfter(context, it)
        }
        Text(stringResource(AppR.string.sleep_shake_sens), style = MaterialTheme.typography.bodyMedium, modifier = Modifier.padding(top = 4.dp))
        val sensNames = listOf(AppR.string.sleep_sens_light, AppR.string.sleep_sens_medium, AppR.string.sleep_sens_strong)
        Chips(listOf(0, 1, 2), sens, { v -> stringResource(sensNames[v]) }) { sens = it; st.setShakeSens(context, it) }
        SwitchRow(AppR.string.sleep_vibrate, null, vibrate) { vibrate = it; st.setShakeVibrate(context, it) }
    }
    SwitchRow(AppR.string.sleep_mark, AppR.string.sleep_mark_desc, mark) { mark = it; st.setMarkOn(context, it) }
}

/**
 * The quotes of this book: a tap — to the place (if it is in this chapter), share, delete.
 */
@Composable
internal fun QuotesDialog(
    history: List<com.brahmadeo.supertonic.tts.utils.Quotes.Quote>,
    quotes: List<com.brahmadeo.supertonic.tts.utils.Quotes.Quote>,
    onGo: (com.brahmadeo.supertonic.tts.utils.Quotes.Quote) -> Unit,
    onShare: (com.brahmadeo.supertonic.tts.utils.Quotes.Quote) -> Unit,
    onDelete: (com.brahmadeo.supertonic.tts.utils.Quotes.Quote) -> Unit,
    onDismiss: () -> Unit,
    // 2.39: a note to a quote, and all of them out (as Voice Dream)
    onNote: (com.brahmadeo.supertonic.tts.utils.Quotes.Quote, String) -> Unit = { _, _ -> },
    onExport: (() -> Unit)? = null
) {
    var showHistory by remember { mutableStateOf(false) }
    var noteFor by androidx.compose.runtime.remember { androidx.compose.runtime.mutableStateOf<com.brahmadeo.supertonic.tts.utils.Quotes.Quote?>(null) }
    noteFor?.let { q ->
        var t by androidx.compose.runtime.remember(q) { androidx.compose.runtime.mutableStateOf(q.note) }
        androidx.compose.material3.AlertDialog(
            onDismissRequest = { noteFor = null },
            title = { Text("Заметка к цитате") },
            text = {
                Column {
                    Text("«" + q.text + "»", style = MaterialTheme.typography.bodySmall, maxLines = 4, overflow = TextOverflow.Ellipsis,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                    androidx.compose.material3.OutlinedTextField(value = t, onValueChange = { t = it }, minLines = 3,
                        modifier = Modifier.fillMaxWidth().padding(top = 8.dp), placeholder = { Text("Ваша мысль, вопрос, связь с другим местом…") })
                }
            },
            confirmButton = { TextButton(onClick = { onNote(q, t); noteFor = null }) { Text("Сохранить") } },
            dismissButton = { TextButton(onClick = { noteFor = null }) { Text(stringResource(android.R.string.cancel)) } }
        )
    }
    androidx.compose.material3.AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Column {
                Text(if (showHistory) "История переходов" else stringResource(AppR.string.quotes_title))
                TextButton(onClick = { showHistory = !showHistory }) {
                    Text(if (showHistory) "К цитатам" else "История переходов")
                }
            }
        },
        text = {
            if (showHistory) HistoryList(history, onGo)
            else if (quotes.isEmpty()) Text(stringResource(AppR.string.quotes_empty), style = MaterialTheme.typography.bodyMedium)
            else Column(modifier = Modifier.heightIn(max = 420.dp).verticalScroll(rememberScrollState())) {
                for (q in quotes) {
                    Row(verticalAlignment = Alignment.Top, modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
                        Column(modifier = Modifier.weight(1f).clickable { onGo(q) }.padding(end = 4.dp)) {
                            Text("«" + q.text + "»", style = MaterialTheme.typography.bodyMedium, maxLines = 6, overflow = TextOverflow.Ellipsis)
                            if (q.chapter.isNotEmpty()) Text(q.chapter, style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            if (q.note.isNotEmpty()) Text("✎ " + q.note, style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.primary, maxLines = 4, overflow = TextOverflow.Ellipsis)
                        }
                        androidx.compose.material3.IconButton(onClick = { noteFor = q }, modifier = Modifier.size(36.dp)) {
                            Icon(Icons.Default.Edit, contentDescription = "Заметка", modifier = Modifier.size(20.dp))
                        }
                        androidx.compose.material3.IconButton(onClick = { onShare(q) }, modifier = Modifier.size(36.dp)) {
                            Icon(Icons.Default.Share, contentDescription = stringResource(AppR.string.quotes_share), modifier = Modifier.size(20.dp))
                        }
                        androidx.compose.material3.IconButton(onClick = { onDelete(q) }, modifier = Modifier.size(36.dp)) {
                            Icon(Icons.Default.Delete, contentDescription = stringResource(AppR.string.quotes_delete), modifier = Modifier.size(20.dp))
                        }
                    }
                    HorizontalDivider()
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text(stringResource(AppR.string.quotes_close)) } },
        dismissButton = if (showHistory || onExport == null || quotes.isEmpty()) null else { { TextButton(onClick = onExport) { Text("Выгрузить") } } }
    )
}
