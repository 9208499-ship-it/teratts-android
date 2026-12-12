package com.brahmadeo.supertonic.tts.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import com.brahmadeo.supertonic.tts.SupertonicTTS
import com.brahmadeo.supertonic.tts.utils.StressHere
import com.brahmadeo.supertonic.tts.utils.TextNormalizer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** One homograph in one phrase: where, how it is read now, what else it can be. */
private class HomographItem(
    val phrase: Int, val key: String, val word: String, val nth: Int,
    val before: String, val after: String,
    val variants: List<String>, val auto: String, var chosen: String?
)

/** '+' before a vowel → the vowel with an acute accent (as the reader sees stress). */
private fun shownStress(w: String): String {
    val sb = StringBuilder()
    var mark = false
    for (c in w) {
        if (c == '+') { mark = true; continue }
        sb.append(c)
        if (mark) { if (c != 'ё' && c != 'Ё') sb.append('́'); mark = false }
    }
    return sb.toString()
}

/**
 * 2.07: «Ударения в главе» — the homographs of the chapter (or of one phrase) with the stress the
 * program gives each, as the voice gets it; a tap on another variant — «исправить только здесь»
 * (that place only; the dictionary is for the word everywhere). A chapter made beforehand keeps its
 * old stress until made again: «Озвучить главу заново».
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun HomographDialog(chapterText: String, sentences: List<String>, only: Int?, onRedoChapter: () -> Unit, onDismiss: () -> Unit) {
    val context = LocalContext.current
    val list = remember { mutableStateListOf<HomographItem>() }
    val accent = MaterialTheme.colorScheme.primary
    var done by remember { mutableIntStateOf(0) }
    var finished by remember { mutableStateOf(false) }
    var noEngine by remember { mutableStateOf(false) }
    var changed by remember { mutableStateOf(false) }
    val range = if (only != null) (only..only).filter { it in sentences.indices } else sentences.indices.toList()
    LaunchedEffect(Unit) {
        if (!SupertonicTTS.loaded()) { noEngine = true; finished = true; return@LaunchedEffect }
        val norm = TextNormalizer()
        val adv = context.getSharedPreferences("SupertonicPrefs", android.content.Context.MODE_PRIVATE)
            .getBoolean("is_advanced_normalization", false)
        val place = withContext(Dispatchers.IO) { StressHere.place(context, chapterText) }
        for (i in range) {
            val found = withContext(Dispatchers.IO) {
                val n = norm.normalize(sentences[i], "ru", adv)
                val auto = SupertonicTTS.stressHomographs(n, "ru") ?: n
                val key = StressHere.key(place, i, n)
                val mine = StressHere.get(context, key)
                val out = ArrayList<HomographItem>()
                val seen = HashMap<String, Int>()
                val words = StressHere.WORD.findAll(auto).toList()
                for ((wi, m) in words.withIndex()) {
                    val base = m.value.replace("+", "").lowercase().replace('ё', 'е')
                    val nth = seen.getOrDefault(base, 0).also { seen[base] = it + 1 }
                    val vars = SupertonicTTS.homographVariants(base)
                    if (vars.size < 2) continue
                    val before = words.subList(maxOf(0, wi - 4), wi).joinToString(" ") { shownStress(it.value) }
                    val after = words.subList(wi + 1, minOf(words.size, wi + 5)).joinToString(" ") { shownStress(it.value) }
                    out.add(HomographItem(i, key, base, nth, before, after, vars, m.value, mine["$base|$nth"]))
                }
                out
            }
            list.addAll(found)
            done++
        }
        finished = true
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(if (only != null) "Ударения во фразе" else "Ударения в главе") },
        text = {
            Column {
                when {
                    noEngine -> Text("Голос ещё не загружен. Начните чтение и откройте снова.")
                    !finished -> Text("Ищу омографы: фраза $done из ${range.size}…", style = MaterialTheme.typography.bodySmall)
                    list.isEmpty() -> Text("Омографов здесь нет.")
                    else -> Text("Так голос прочитает эти слова. Нажмите другой вариант, чтобы исправить только это место.",
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                LazyColumn(modifier = Modifier.heightIn(max = 420.dp).padding(top = 8.dp)) {
                    items(list.size) { k ->
                        val it = list[k]
                        var chosen by remember(it) { mutableStateOf(it.chosen) }
                        Column(modifier = Modifier.fillMaxWidth().padding(vertical = 6.dp)) {
                            Text(buildAnnotatedString {
                                if (only == null) append("${it.phrase + 1}. ")
                                append("…${it.before} ")
                                withStyle(SpanStyle(fontWeight = FontWeight.Bold, color = accent)) {
                                    append(shownStress(HomographShim.withStress(it.auto, chosen)))
                                }
                                append(" ${it.after}…")
                            }, style = MaterialTheme.typography.bodyMedium)
                            FlowRow {
                                for (v in it.variants) {
                                    val sel = (chosen ?: it.auto.lowercase()).replace('ё', 'е') == v.lowercase().replace('ё', 'е')
                                    FilterChip(selected = sel, modifier = Modifier.padding(end = 6.dp), onClick = {
                                        // the program's own choice again: nothing kept
                                        val pick = if (v.lowercase() == it.auto.lowercase()) null else v
                                        StressHere.set(context, it.key, it.word, it.nth, pick)
                                        chosen = pick; it.chosen = pick; changed = true
                                    }, label = { Text(shownStress(v)) })
                                }
                            }
                            if (chosen != null) Text("исправлено только здесь", style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.tertiary)
                        }
                        HorizontalDivider()
                    }
                }
                if (changed) Text("Новое ударение звучит со следующей озвучиваемой фразы. Если глава уже подготовлена заранее или на сервере, озвучьте её заново.",
                    style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(top = 8.dp))
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("Готово") } },
        dismissButton = { TextButton(onClick = { onRedoChapter(); onDismiss() }) { Text("Озвучить главу заново") } }
    )
}

/** The word as it is read: the reader's choice over the program's. */
private object HomographShim {
    fun withStress(auto: String, chosen: String?): String =
        if (chosen == null) auto else com.brahmadeo.supertonic.tts.utils.StressContext.withStressOf(auto.replace("+", ""), chosen)
}
