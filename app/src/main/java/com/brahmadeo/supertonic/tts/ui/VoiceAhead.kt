package com.brahmadeo.supertonic.tts.ui

import android.content.Context
import android.widget.Toast
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import com.brahmadeo.supertonic.tts.R
import com.brahmadeo.supertonic.tts.utils.AssetManager
import com.brahmadeo.supertonic.tts.utils.BookFile
import com.brahmadeo.supertonic.tts.utils.BookPrep
import com.brahmadeo.supertonic.tts.utils.RemotePrep

/** 3.27: in a book's menu in the library: its audio made ahead of the reading, without opening it (BookPrep). */
@Composable
internal fun VoiceAheadItem(book: String, close: () -> Unit) {
    val c = LocalContext.current
    if (RemotePrep.configured(c)) {
        val mine = RemotePrep.nowBook.value == book
        val waits = book in RemotePrep.queued.value
        DropdownMenuItem(text = { Text(when {
            mine -> if (RemotePrep.queued.value.isEmpty()) "Остановить озвучку" else "Остановить озвучку и очередь"
            waits -> "Убрать из очереди на сервер"
            else -> "Озвучить на сервере"
        }) }, onClick = {
            close()
            when {
                mine -> RemotePrep.stop(c)
                waits -> RemotePrep.dequeue(c, book)
                else -> voiceAhead(c, book)
            }
        })
        return
    }
    BookPrep.askedTick.intValue
    val asked = book in BookPrep.asked(c)
    DropdownMenuItem(text = { Text(stringResource(if (asked) R.string.library_voice_stop else R.string.library_voice)) }, onClick = {
        close()
        if (asked) {
            BookPrep.ask(c, book, false)
            BookFile.forget(c, book)     // (nor is it saved into one file then)
            if (BookPrep.nowBook.value == book) BookPrep.stop(c, next = true)
        } else {
            voiceAhead(c, book)
        }
    })
}

/** Begins making [book]'s audio (or puts it in the queue) and says so; false — it cannot be made now at all. */
internal fun voiceAhead(c: Context, book: String): Boolean {
    if (RemotePrep.configured(c)) {
        if (AssetManager.engine(c) != AssetManager.ENGINE_SHTORM) {
            toast(c, "Сервер озвучивает только голосами Pocket. Выберите Pocket в настройках.")
            return false
        }
        val busy = RemotePrep.nowBook.value != null
        RemotePrep.start(c, book)
        toast(c, if (busy) "Книга поставлена в очередь на сервер" else "Книга отправляется на сервер")
        return true
    }
    BookPrep.ask(c, book, true)
    val why = BookPrep.why(c)
    if (why == null) {
        BookPrep.kick(c, byHand = true)
        toast(c, c.getString(R.string.library_voice_started))
    } else {
        toast(c, c.getString(R.string.library_voice_waits, why))
        // it begins later by itself: Android must let the app start work in the background
        if (!BookPrep.mayRunInBackground(c)) BookPrep.askBackground(c)
    }
    return true
}

/** How the book's making goes, for its line in the library; null — nothing is asked for. */
@Composable
internal fun voiceAheadStatus(book: String): String? {
    val c = LocalContext.current
    if (RemotePrep.nowBook.value == book) return RemotePrep.now.value
    if (book in RemotePrep.queued.value) return "В очереди на озвучку"
    BookPrep.askedTick.intValue
    val now = BookPrep.now.value
    if (now != null && BookPrep.nowBook.value == book) return now
    return if (book in BookPrep.asked(c)) stringResource(R.string.library_voice_queued) else null
}

private fun toast(c: Context, s: String) = Toast.makeText(c, s, Toast.LENGTH_LONG).show()
