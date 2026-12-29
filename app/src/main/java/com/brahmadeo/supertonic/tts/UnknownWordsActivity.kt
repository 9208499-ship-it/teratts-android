package com.brahmadeo.supertonic.tts

import android.content.Intent
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.brahmadeo.supertonic.tts.service.PlaybackService
import com.brahmadeo.supertonic.tts.ui.StressDialog
import com.brahmadeo.supertonic.tts.ui.theme.SupertonicTheme
import com.brahmadeo.supertonic.tts.utils.BookSession
import com.brahmadeo.supertonic.tts.utils.BookWords
import com.brahmadeo.supertonic.tts.utils.LexiconManager
import com.brahmadeo.supertonic.tts.utils.NetStress
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import com.brahmadeo.supertonic.tts.R as AppR

/**
 * 3.25: «Незнакомые слова книги» — the names and rare words no dictionary has, with the stress the voice will give
 * them: listen, and if it is wrong, tap the right vowel — all the forms of the name are then said right everywhere.
 */
class UnknownWordsActivity : ComponentActivity() {
    override fun attachBaseContext(newBase: android.content.Context) =
        super.attachBaseContext(com.brahmadeo.supertonic.tts.utils.AppLanguage.wrap(newBase))

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent { SupertonicTheme { UnknownWordsScreen(onBack = { finish() }) } }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun UnknownWordsScreen(onBack: () -> Unit) {
    val context = LocalContext.current
    val path = remember { BookSession.currentPath(context) }
    var list by remember { mutableStateOf<List<BookWords.Item>?>(null) }
    var failed by remember { mutableStateOf(false) }
    var progress by remember { mutableStateOf<Pair<Int, Int>?>(null) }
    // words put right here: the first form → how it is said now
    val fixed = remember { mutableStateMapOf<String, String>() }
    var open by remember { mutableStateOf<BookWords.Item?>(null) }
    val scope = rememberCoroutineScope()

    LaunchedEffect(path) {
        if (path == null) return@LaunchedEffect
        val r = withContext(Dispatchers.IO) {
            try { BookWords.of(context, path) { done, all -> progress = done to all } }
            catch (e: kotlinx.coroutines.CancellationException) { throw e }
            catch (e: Exception) { android.util.Log.e("BookWords", "failed", e); null }
        }
        if (r == null) failed = true else list = r
    }

    fun listen(marked: String) {
        val prefs = context.getSharedPreferences("SupertonicPrefs", android.content.Context.MODE_PRIVATE)
        val voice = prefs.getString("last_voice_path", "")?.substringBefore(";").orEmpty()
        if (voice.isEmpty()) { Toast.makeText(context, AppR.string.words_no_voice, Toast.LENGTH_LONG).show(); return }
        context.startService(Intent(context, PlaybackService::class.java).setAction(PlaybackService.ACTION_PREVIEW)
            .putExtra("text", marked).putExtra("voice", voice).putExtra("speed", 1f))
    }

    Scaffold(topBar = {
        TopAppBar(
            title = { Text(stringResource(AppR.string.words_title)) },
            navigationIcon = {
                IconButton(onClick = onBack) {
                    Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = stringResource(AppR.string.back))
                }
            }
        )
    }) { pad ->
        val l = list
        val message = when {
            path == null -> stringResource(AppR.string.words_no_book)
            failed -> stringResource(AppR.string.words_failed)
            l != null && l.isEmpty() -> stringResource(AppR.string.words_empty)
            else -> null
        }
        when {
            message != null -> Box(Modifier.fillMaxSize().padding(pad), contentAlignment = Alignment.Center) {
                Text(message, modifier = Modifier.padding(24.dp))
            }
            l == null -> Box(Modifier.fillMaxSize().padding(pad), contentAlignment = Alignment.Center) {
                Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    CircularProgressIndicator()
                    progress?.let { (done, all) -> Text(stringResource(AppR.string.words_progress, done, all)) }
                }
            }
            else -> {
                val doubtful = remember(l) { l.filter { it.doubt } }
                val rest = remember(l) { l.filter { !it.doubt } }
                LazyColumn(modifier = Modifier.fillMaxSize().padding(pad), contentPadding = PaddingValues(bottom = 24.dp)) {
                    item {
                        Text(stringResource(AppR.string.words_hint), style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(16.dp, 8.dp))
                    }
                    if (!NetStress.on) item {
                        Text(stringResource(AppR.string.words_off), style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error, modifier = Modifier.padding(16.dp, 4.dp))
                    }
                    if (!LexiconManager.isEnabled()) item {
                        Text(stringResource(AppR.string.words_own_off), style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error, modifier = Modifier.padding(16.dp, 4.dp))
                    }
                    for ((title, part) in listOf(AppR.string.words_doubtful to doubtful, AppR.string.words_rest to rest)) {
                        if (part.isEmpty()) continue
                        item(key = title) {
                            Text(stringResource(title, part.size), style = MaterialTheme.typography.titleSmall,
                                color = MaterialTheme.colorScheme.primary, modifier = Modifier.padding(16.dp, 12.dp, 16.dp, 4.dp))
                        }
                        items(part, key = { it.forms[0].word }) { w ->
                            val now = fixed[w.forms[0].word]
                            WordRow(w, now, onOpen = { open = w }, onListen = { listen(now ?: w.marked) })
                        }
                    }
                }
            }
        }
    }

    open?.let { item ->
        val word = item.forms[0].word
        val marked = fixed[word] ?: item.marked
        val letters = marked.replace("+", "")
        // a pronunciation of its own, not a stress: shown to be edited
        val said = marked.takeIf { letters.replace('ё', 'е') != word.replace('ё', 'е') }
        StressDialog(
            word = word, before = emptyList(), after = emptyList(),
            initial = if (said != null) -1 else marked.indexOf('+').takeIf { it >= 0 } ?: letters.indexOf('ё'),
            said = said,
            initialYo = if (said != null) emptySet() else letters.indices.filter { letters[it] == 'ё' && word[it] == 'е' }.toSet(),
            onListen = { listen(it) },
            onSave = { term, stressed ->
                open = null
                scope.launch {
                    val saved = withContext(Dispatchers.IO + kotlinx.coroutines.NonCancellable) {
                        try {
                            LexiconManager.putStresses(context, BookWords.spread(term, stressed, item.forms.drop(1).map { it.word }))
                            true
                        } catch (e: Exception) { android.util.Log.e("Lexicon", "Could not save stress", e); false }
                    }
                    if (saved) fixed[word] = stressed
                    Toast.makeText(context, if (saved) context.getString(AppR.string.stress_saved, shown(stressed))
                        else context.getString(AppR.string.words_not_saved), Toast.LENGTH_SHORT).show()
                }
            },
            onDismiss = { open = null }
        )
    }
}

/** «меж+уев» → «межу́ев» («ё» needs no mark). */
private fun shown(marked: String): String = NetStress.acute(marked).replace("ё\u0301", "ё")

@Composable
private fun WordRow(w: BookWords.Item, now: String?, onOpen: () -> Unit, onListen: () -> Unit) {
    val text = shown(now ?: w.marked).let { if (w.forms[0].capital) it.replaceFirstChar { c -> c.uppercase() } else it }
    ListItem(
        modifier = Modifier.clickable(onClick = onOpen),
        headlineContent = {
            Text(text, color = if (now != null) MaterialTheme.colorScheme.tertiary else MaterialTheme.colorScheme.onSurface)
        },
        supportingContent = {
            val forms = w.forms.drop(1).take(4).joinToString(", ") { it.word } + if (w.forms.size > 5) "…" else ""
            Column {
                Text(stringResource(AppR.string.words_count, w.count) + if (forms.isEmpty()) "" else " · $forms",
                    style = MaterialTheme.typography.bodySmall)
                if (now != null) Text(stringResource(AppR.string.words_fixed), style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.tertiary)
            }
        },
        trailingContent = {
            IconButton(onClick = onListen) {
                Icon(Icons.Default.PlayArrow, contentDescription = stringResource(AppR.string.characters_listen))
            }
        }
    )
}
