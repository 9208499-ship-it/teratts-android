package com.brahmadeo.supertonic.tts.ui

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.brahmadeo.supertonic.tts.utils.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
internal fun HistoryList(entries: List<Quotes.Quote>, go: (Quotes.Quote) -> Unit) {
    if (entries.isEmpty()) Text("Здесь появятся последние 30 мест, откуда вы переходили в этой книге.")
    else LazyColumn(Modifier.heightIn(max = 380.dp)) {
        items(entries) { q ->
            Column(Modifier.fillMaxWidth().clickable { go(q) }.padding(vertical = 10.dp)) {
                Text(java.text.DateFormat.getDateTimeInstance(java.text.DateFormat.SHORT,
                    java.text.DateFormat.SHORT).format(java.util.Date(q.at)) + " · Глава ${q.ch + 1}",
                    style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
                Text(q.text, maxLines = 3, style = MaterialTheme.typography.bodyMedium)
            }
            HorizontalDivider()
        }
    }
}

@Composable
internal fun ReaderExtras(page: String, titles: Map<String, String>, refreshed: () -> Unit, close: () -> Unit) {
    val c = LocalContext.current
    AlertDialog(onDismissRequest = close, title = { Text(page) }, text = {
        when (page) {
            "Все цитаты" -> {
                var query by remember { mutableStateOf("") }
                val quotes by produceState<List<Quotes.Quote>?>(null) {
                    value = withContext(Dispatchers.IO) { Quotes.archive(c) }
                }
                val results = remember(query, quotes, titles) {
                    val s = query.trim()
                    quotes.orEmpty().filter { q ->
                        listOf(q.note, q.text, q.chapter, titles[q.book].orEmpty()).any { it.contains(s, true) }
                    }
                }
                Column {
                    OutlinedTextField(query, { query = it }, label = { Text("Книга, цитата или заметка") },
                        singleLine = true, modifier = Modifier.fillMaxWidth())
                    if (quotes == null) Text("Загрузка…")
                    else if (results.isEmpty()) Text(if (query.isBlank()) "Цитат пока нет" else "Ничего не найдено")
                    LazyColumn(Modifier.heightIn(max = 360.dp)) {
                        items(results) { q ->
                            Column(Modifier.padding(vertical = 10.dp)) {
                                Text(titles[q.book] ?: if (q.book.isBlank()) "Отдельный текст" else "Книга вне библиотеки",
                                    style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.primary)
                                if (q.chapter.isNotBlank()) Text(q.chapter, style = MaterialTheme.typography.labelMedium)
                                androidx.compose.foundation.text.selection.SelectionContainer { Text("«${q.text}»") }
                                if (q.note.isNotBlank()) Text("✎ ${q.note}", color = MaterialTheme.colorScheme.primary)
                            }
                            HorizontalDivider()
                        }
                    }
                }
            }
            "Статистика" -> {
                val all = remember { ReadingTools.all(c) }
                val today = remember { java.time.LocalDate.now() }
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    Text("Прочитано книг", style = MaterialTheme.typography.titleMedium, modifier = Modifier.padding(bottom = 8.dp))
                    for (p in ReadingTools.periods(all, today)) {
                        Row(Modifier.fillMaxWidth().padding(vertical = 6.dp)) {
                            Column(Modifier.weight(1f)) {
                                Text(p.label)
                                Text("звучало ${p.seconds / 3600} ч ${p.seconds / 60 % 60} мин", style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                            Text("${p.books.size}", style = MaterialTheme.typography.headlineSmall, color = MaterialTheme.colorScheme.primary)
                        }
                    }
                    val done = remember { ReadingTools.finished(all) }
                    if (done.isNotEmpty()) {
                        HorizontalDivider(Modifier.padding(vertical = 8.dp))
                        for (d in done.take(100)) Text("%02d.%02d.%d  ".format(d.day.dayOfMonth, d.day.monthValue, d.day.year) +
                            (titles[d.book] ?: "книга, которой уже нет в библиотеке"),
                            style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(vertical = 3.dp))
                    }
                    Text("Книга считается прочитанной, когда вы дошли до её конца, за каждый срок один раз. Время — это звучание голоса.",
                        style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(top = 10.dp))
                }
            }
            "Что пропускать" -> Column(Modifier.verticalScroll(rememberScrollState())) {
                FilterRow("Ссылки и адреса почты", ReadingTools.links) { ReadingTools.set(c, "links", it) }
                FilterRow("Текст в ( ), [ ] и { }", ReadingTools.brackets) { ReadingTools.set(c, "brackets", it) }
                FilterRow("Повторяющиеся заголовки PDF", ReadingTools.headers(c)) { ReadingTools.set(c, "headers", it) }
                Text("Скобки должны быть в одной озвучиваемой фразе. Готовые записи не изменятся. Заголовки убираются при новом открытии трёх и более страниц PDF с одинаковой первой строкой.", style = MaterialTheme.typography.bodySmall)
            }
            "Синхронизация" -> SyncOptions(refreshed)
        }
    }, confirmButton = { TextButton(onClick = close) { Text("Закрыть") } })
}

@Composable
private fun FilterRow(label: String, initial: Boolean, update: (Boolean) -> Unit) {
    var on by remember { mutableStateOf(initial) }
    Row(Modifier.fillMaxWidth().padding(vertical = 5.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(label, Modifier.weight(1f))
        Switch(checked = on, onCheckedChange = { on = it; update(it) })
    }
}

@Composable
private fun SyncOptions(refreshed: () -> Unit) {
    val c = LocalContext.current
    val scope = rememberCoroutineScope()
    var folder by remember { mutableStateOf(PlaceSync.folder(c)) }
    var status by remember { mutableStateOf(PlaceSync.status(c)) }
    var busy by remember { mutableStateOf(false) }
    fun sync() {
        busy = true
        scope.launch {
            status = withContext(Dispatchers.IO) { PlaceSync.exchange(c) }
            busy = false
            refreshed()
        }
    }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri != null) try {
            PlaceSync.choose(c, uri)
            folder = uri.toString()
            sync()
        } catch (_: Exception) { status = "Папка недоступна для записи. Выберите другую." }
    }
    Column(Modifier.verticalScroll(rememberScrollState())) {
        Text("Откройте одинаковые файлы книг на обоих устройствах. Выберите одну и ту же личную папку в облаке или папку, которую устройства синхронизируют между собой.")
        Text("В папке будут места чтения с короткими отрывками. На паузе они сохраняются, при входе в библиотеку загружаются более свежие. Книги не передаются.", Modifier.padding(vertical = 8.dp))
        Text(folder?.let { android.net.Uri.parse(it).lastPathSegment } ?: "Выключено", style = MaterialTheme.typography.labelLarge)
        if (busy) Text("Синхронизация…") else if (status.isNotBlank()) Text(status)
        if (folder != null) Button(onClick = { sync() }, enabled = !busy) { Text("Синхронизировать") }
        TextButton(onClick = { picker.launch(null) }, enabled = !busy) { Text("Выбрать папку…") }
        if (folder != null) TextButton(enabled = !busy, onClick = {
            PlaceSync.choose(c, null)
            folder = null
            status = "Файлы остались в папке."
        }) { Text("Отключить") }
    }
}
