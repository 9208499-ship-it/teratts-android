package com.brahmadeo.supertonic.tts.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

/**
 * 2.39: the whole book on one line (owner, after Libby's timeline): the chapters' borders, the quotes (★),
 * the chapters whose audio is made for the voice chosen, the voice's place. A place picked on it is looked at
 * first («Посмотреть» — the voice goes on where it is), or read from at once («Читать отсюда»).
 */
internal class TimelineData(
    /** reading-order index → characters (the chapters with text, as BookProgress counts them) */
    val lens: Map<Int, Int>,
    val titles: Map<Int, String>,
    /** chapters made for the voice chosen now */
    val ready: Set<Int>,
    /** (share of the book, the quote's words) */
    val quotes: List<Pair<Float, String>>
) {
    private val keys = lens.keys.sorted()
    private val total = lens.values.sum().coerceAtLeast(1)
    /** (start share, end share) of each chapter */
    val spans: List<Triple<Int, Float, Float>> = run {
        var acc = 0
        keys.map { k -> val a = acc.toFloat() / total; acc += lens[k] ?: 0; Triple(k, a, acc.toFloat() / total) }
    }
    /** The chapter at book share [s] and the share inside it. */
    fun at(s: Float): Pair<Int, Float> {
        val sp = spans.firstOrNull { s < it.third } ?: spans.last()
        val w = (sp.third - sp.second).coerceAtLeast(1e-6f)
        return sp.first to ((s - sp.second) / w).coerceIn(0f, 0.999f)
    }
    fun number(ch: Int) = keys.indexOf(ch) + 1
    val count get() = keys.size
}

@Composable
internal fun BookTimelineDialog(
    data: TimelineData?,
    voiceShare: Float?,
    onLook: (Int, Float) -> Unit,
    onRead: (Int, Float) -> Unit,
    onDismiss: () -> Unit
) {
    var sel by remember(data) { mutableFloatStateOf(voiceShare ?: 0f) }
    val c = MaterialTheme.colorScheme
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Шкала книги") },
        text = {
            if (data == null || data.spans.isEmpty()) {
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    CircularProgressIndicator(modifier = Modifier.height(24.dp))
                    Text(if (data == null) "Считаю главы книги…" else "Не удалось разметить книгу.")
                }
            } else Column {
                Canvas(modifier = Modifier.fillMaxWidth().height(64.dp)
                    .pointerInput(data) {
                        detectTapGestures { o ->
                            var s = (o.x / size.width).coerceIn(0f, 1f)
                            // a tap near a quote's mark: the quote itself
                            data.quotes.minByOrNull { kotlin.math.abs(it.first - s) }?.let { q ->
                                if (kotlin.math.abs(q.first - s) * size.width < 24.dp.toPx()) s = q.first
                            }
                            sel = s
                        }
                    }
                    .pointerInput(data) {
                        detectHorizontalDragGestures { ch, _ -> sel = (ch.position.x / size.width).coerceIn(0f, 1f) }
                    }) {
                    val w = size.width
                    val top = 22.dp.toPx(); val h = 18.dp.toPx()
                    drawRect(c.surfaceVariant, Offset(0f, top), Size(w, h))
                    // the chapters made for this voice
                    for ((k, a, b) in data.spans) if (k in data.ready)
                        drawRect(c.primary.copy(alpha = 0.45f), Offset(a * w, top), Size(((b - a) * w).coerceAtLeast(1f), h))
                    // the chapters' borders (fewer drawn when there are very many)
                    val step = if (data.spans.size > 200) data.spans.size / 100 else 1
                    for ((n, sp) in data.spans.withIndex()) if (n > 0 && n % step == 0)
                        drawLine(c.onSurfaceVariant.copy(alpha = 0.55f), Offset(sp.second * w, top), Offset(sp.second * w, top + h), 1.dp.toPx())
                    // the quotes
                    for ((s, _) in data.quotes) drawCircle(c.tertiary, 3.5.dp.toPx(), Offset(s * w, top - 8.dp.toPx()))
                    // the voice
                    voiceShare?.let { v ->
                        drawLine(c.error, Offset(v * w, top - 4.dp.toPx()), Offset(v * w, top + h + 4.dp.toPx()), 2.5.dp.toPx())
                    }
                    // the place picked
                    drawLine(c.onSurface, Offset(sel * w, 2.dp.toPx()), Offset(sel * w, size.height - 2.dp.toPx()), 2.dp.toPx())
                }
                Text("▮ озвучено для этого голоса   ● цитаты   красная черта — голос", style = MaterialTheme.typography.labelSmall,
                    color = c.onSurfaceVariant)
                val (ch, inCh) = data.at(sel)
                val title = data.titles[ch]?.takeIf { it.isNotBlank() }
                Text("Глава ${data.number(ch)} из ${data.count}" + (title?.let { " · «$it»" } ?: "") +
                    " · ${(sel * 100).toInt()} % книги · " + (if (ch in data.ready) "озвучена" else "не озвучена"),
                    style = MaterialTheme.typography.bodyMedium, modifier = Modifier.padding(top = 8.dp), maxLines = 3, overflow = TextOverflow.Ellipsis)
                data.quotes.firstOrNull { kotlin.math.abs(it.first - sel) < 0.002f }?.let { q ->
                    Text("★ «${q.second.take(140)}»", style = MaterialTheme.typography.bodySmall, color = c.tertiary,
                        modifier = Modifier.padding(top = 4.dp), maxLines = 3, overflow = TextOverflow.Ellipsis)
                }
                Text("Посмотреть — место откроется на экране, голос продолжит читать своё; оттуда можно нажать «Читать отсюда».",
                    style = MaterialTheme.typography.bodySmall, color = c.onSurfaceVariant, modifier = Modifier.padding(top = 8.dp))
                Row(modifier = Modifier.fillMaxWidth().padding(top = 4.dp), horizontalArrangement = Arrangement.End) {
                    TextButton(onClick = { onLook(ch, inCh) }) { Text("Посмотреть") }
                    TextButton(onClick = { onRead(ch, inCh) }) { Text("Читать отсюда") }
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("Закрыть") } }
    )
}
