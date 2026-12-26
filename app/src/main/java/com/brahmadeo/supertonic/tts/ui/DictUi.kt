package com.brahmadeo.supertonic.tts.ui

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.ParagraphStyle
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextIndent
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.brahmadeo.supertonic.tts.R as AppR
import com.brahmadeo.supertonic.tts.utils.DictStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

private val MARK = Regex("<(/?)(b|i|u|c|ex|m[1-9]|br)>")

/** An article's own markup (DictFormats) as text with styles; every line is a paragraph with its indent. */
fun articleText(src: String, grey: Color, example: Color): AnnotatedString = buildAnnotatedString {
    val open = ArrayList<String>()
    fun style(): SpanStyle = SpanStyle(
        fontWeight = if ("b" in open) FontWeight.Bold else null,
        fontStyle = if ("i" in open) FontStyle.Italic else null,
        textDecoration = if ("u" in open) TextDecoration.Underline else null,
        color = if ("c" in open) grey else if ("ex" in open) example else Color.Unspecified)
    for (line0 in src.split("<br>")) {
        var level = 0
        val line = Regex("^\\s*<m([1-9])>").find(line0)?.let { level = it.groupValues[1].toInt(); line0.substring(it.range.last + 1) } ?: line0
        withStyle(ParagraphStyle(textIndent = TextIndent(firstLine = (level * 8).sp, restLine = (level * 8).sp))) {
            var p = 0
            fun put(t: String) { if (t.isNotEmpty()) withStyle(style()) { append(t.replace("&lt;", "<").replace("&gt;", ">").replace("&amp;", "&")) } }
            for (m in MARK.findAll(line)) {
                put(line.substring(p, m.range.first)); p = m.range.last + 1
                val t = m.groupValues[2]
                if (t[0] == 'm') continue
                if (m.groupValues[1].isEmpty()) open.add(t) else open.lastIndexOf(t).let { if (it >= 0) open.removeAt(it) }
            }
            put(line.substring(p))
        }
    }
}

/** 3.16: what the user's dictionaries say of [word]; another word can be typed in. */
@Composable
fun WordMeaning(word: String) {
    val context = LocalContext.current
    var typed by remember(word) { mutableStateOf(word) }
    var asked by remember(word) { mutableStateOf(word) }
    var found by remember(word) { mutableStateOf<List<DictStore.Found>?>(null) }
    LaunchedEffect(asked) {
        found = null
        found = withContext(Dispatchers.IO) { DictStore.find(context.applicationContext, asked) }
    }
    Column(modifier = Modifier.fillMaxWidth()) {
        OutlinedTextField(value = typed, onValueChange = { typed = it }, singleLine = true,
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
            keyboardActions = KeyboardActions(onSearch = { if (typed.isNotBlank()) asked = typed.trim() }),
            trailingIcon = { IconButton(onClick = { if (typed.isNotBlank()) asked = typed.trim() }) {
                Icon(Icons.Default.Search, contentDescription = stringResource(AppR.string.dict_look)) } },
            modifier = Modifier.fillMaxWidth().padding(bottom = 8.dp))
        val f = found
        if (f == null) LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
        else if (f.isEmpty()) Text(stringResource(AppR.string.dict_none), color = MaterialTheme.colorScheme.onSurfaceVariant)
        else {
            val grey = MaterialTheme.colorScheme.onSurfaceVariant; val ex = MaterialTheme.colorScheme.primary
            val many = remember(f) { f.map { it.dict }.distinct().size > 1 }
            SelectionContainer {
                LazyColumn(modifier = Modifier.fillMaxWidth().heightIn(max = 420.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    items(f) { a ->
                        Column {
                            if (many) Text(a.dict, style = MaterialTheme.typography.labelSmall, color = grey)
                            Text(a.word, style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.onSurface)
                            // a very long article (a whole «set» of a big dictionary) is laid out in part
                            Text(remember(a, grey, ex) { articleText(if (a.article.length <= 40_000) a.article else a.article.take(40_000).substringBeforeLast("<") + "<br>…", grey, ex) },
                                style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurface)
                        }
                    }
                }
            }
        }
    }
}

@Composable
fun dictError(code: String): String = stringResource(when (code) {
    "no_ifo", "no_idx", "no_dict" -> AppR.string.dict_err_parts
    "locked" -> AppR.string.dict_err_locked
    "mdx3" -> AppR.string.dict_err_mdx3
    "no_space" -> AppR.string.dict_err_space
    "too_big" -> AppR.string.dict_err_big
    "unknown", "no_entries" -> AppR.string.dict_err_unknown
    else -> AppR.string.dict_err_broken
})

/** 3.16: the settings' «Словари без интернета»: what there is, add, take away. */
@Composable
fun DictsRow() {
    val context = LocalContext.current
    val job = DictStore.job.value
    var again by remember { mutableStateOf(0) }
    val dicts = remember(again, job is DictStore.Job.Running) { DictStore.list(context) }
    var ask by remember { mutableStateOf<DictStore.Dict?>(null) }
    val pick = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris: List<Uri> ->
        if (uris.isNotEmpty()) DictStore.start(context, uris)
    }
    Column(modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)) {
        Text(stringResource(AppR.string.dict_title), style = MaterialTheme.typography.titleSmall)
        Text(stringResource(AppR.string.dict_desc), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        for (d in dicts) Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth().padding(top = 4.dp)) {
            Column(modifier = Modifier.weight(1f)) {
                Text(d.title, style = MaterialTheme.typography.bodyMedium)
                Text(stringResource(AppR.string.dict_size, d.format, d.words, d.bytes / 1_048_576.0),
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            IconButton(onClick = { ask = d }) { Icon(Icons.Default.Delete, contentDescription = stringResource(AppR.string.dict_delete)) }
        }
        if (job is DictStore.Job.Running) {
            Text(stringResource(AppR.string.dict_adding), style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(top = 8.dp))
            LinearProgressIndicator(progress = { job.part }, modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp))
        } else {
            if (job is DictStore.Job.Failed) Text(dictError(job.code), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error,
                modifier = Modifier.padding(top = 4.dp))
            if (job is DictStore.Job.Added) Text(stringResource(AppR.string.dict_added, job.titles.joinToString(", ")), style = MaterialTheme.typography.bodySmall,
                modifier = Modifier.padding(top = 4.dp))
            TextButton(onClick = { pick.launch(arrayOf("*/*")) }) { Text(stringResource(AppR.string.dict_add)) }
        }
    }
    ask?.let { d ->
        AlertDialog(onDismissRequest = { ask = null },
            title = { Text(stringResource(AppR.string.dict_delete_ask, d.title)) },
            confirmButton = { TextButton(onClick = { DictStore.delete(context, d.id); ask = null; again++ }) { Text(stringResource(AppR.string.dict_delete)) } },
            dismissButton = { TextButton(onClick = { ask = null }) { Text(stringResource(AppR.string.cancel_action)) } })
    }
}
