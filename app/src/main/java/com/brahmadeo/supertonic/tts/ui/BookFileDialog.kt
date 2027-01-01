package com.brahmadeo.supertonic.tts.ui

import android.widget.Toast
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.brahmadeo.supertonic.tts.R
import com.brahmadeo.supertonic.tts.utils.BookFile
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** 3.28: in a book's menu in the library: its ready audio into one .m4b ([BookFile]). */
@Composable
internal fun BookFileItem(book: String, close: () -> Unit) {
    val c = LocalContext.current
    val mine = BookFile.nowBook.value == book
    BookFile.waitTick.intValue
    val waits = BookFile.waits(c, book)
    DropdownMenuItem(text = { Text(stringResource(if (mine) R.string.book_file_stop_item
        else if (waits) R.string.book_file_forget_item else R.string.book_file_item)) }, onClick = {
        close()
        when {
            mine -> BookFile.stop()
            waits -> BookFile.forget(c, book)
            BookFile.nowBook.value != null -> Toast.makeText(c, R.string.book_file_busy, Toast.LENGTH_LONG).show()
            else -> BookFile.asking.value = book
        }
    })
}

/** How the saving goes or how it ended, for the book's line in the library. */
@Composable
internal fun bookFileStatus(book: String): String? {
    if (BookFile.nowBook.value == book) return BookFile.now.value
    val c = LocalContext.current
    BookFile.waitTick.intValue
    return if (BookFile.waits(c, book)) stringResource(R.string.book_file_waits) else BookFile.result(c, book)
}

/** What will be saved and where; begins on «Сохранить». Shown over the library ([BookFile.asking]). */
@Composable
internal fun BookFileDialog(title: (String) -> String) {
    val book = BookFile.asking.value ?: return
    val c = LocalContext.current
    var plan by remember(book) { mutableStateOf<BookFile.Plan?>(null) }
    var bad by remember(book) { mutableStateOf(false) }
    LaunchedEffect(book) {
        try { plan = withContext(Dispatchers.IO) { BookFile.plan(c.applicationContext, book) } }
        catch (e: kotlinx.coroutines.CancellationException) { throw e }
        catch (e: Throwable) { bad = true }
    }
    val close = { BookFile.asking.value = null }
    val p = plan
    val can = p != null && p.ready.count > 0
    // 3.30: chapters without audio: voiced first, then the file is made by itself
    val voice = p != null && p.chapters.isNotEmpty() && p.ready.count < p.chapters.size
    AlertDialog(
        onDismissRequest = close,
        title = { Text(stringResource(R.string.book_file_title)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("«" + title(book) + "»", style = MaterialTheme.typography.titleSmall)
                when {
                    bad -> Text(stringResource(R.string.book_file_unread))
                    p == null -> Text(stringResource(R.string.book_file_looking))
                    p.chapters.isEmpty() -> Text(stringResource(R.string.book_file_unread))
                    voice -> {
                        Text(if (!can) stringResource(R.string.book_file_none_yet)
                            else stringResource(R.string.book_file_rest_first, p.chapters.size - p.missing, p.chapters.size))
                        Text(stringResource(R.string.book_file_where, BookFile.where(c)))
                        // (only what is there already, as it is)
                        if (can) TextButton(onClick = { close(); BookFile.start(c.applicationContext, book) }) {
                            Text(stringResource(R.string.book_file_only_ready, p.ready.count))
                        }
                    }
                    else -> {
                        Text(if (p.ready.count == p.chapters.size) stringResource(R.string.book_file_all, p.chapters.size)
                            else stringResource(R.string.book_file_part, p.ready.count, p.chapters.size))
                        val min = Math.round(p.seconds / 60).toInt().coerceAtLeast(1)
                        Text(stringResource(R.string.book_file_size, min / 60, min % 60, (p.bytes / 1_000_000).coerceAtLeast(1)))
                        if (kotlin.math.abs(p.speed - 1f) >= 0.01f)
                            Text(stringResource(R.string.book_file_pace, String.format(java.util.Locale.getDefault(), "%.2f", p.speed)))
                        if (p.ready.otherVoice) Text(stringResource(R.string.book_file_voice))
                        Text(stringResource(R.string.book_file_where, BookFile.where(c)))
                    }
                }
            }
        },
        confirmButton = {
            if (voice) TextButton(onClick = {
                close()
                BookFile.await(c, book)
                if (!voiceAhead(c, book)) BookFile.forget(c, book)
            }) { Text(stringResource(R.string.book_file_voice_save)) }
            else if (can) TextButton(onClick = { close(); BookFile.start(c.applicationContext, book) }) { Text(stringResource(R.string.book_file_save)) }
            else TextButton(onClick = close) { Text(stringResource(R.string.ok)) }
        },
        dismissButton = if (can || voice) { { TextButton(onClick = close) { Text(stringResource(R.string.cancel_action)) } } } else null
    )
}
