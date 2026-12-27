package com.brahmadeo.supertonic.tts.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.brahmadeo.supertonic.tts.R
import com.brahmadeo.supertonic.tts.utils.SleepTimer
import java.text.NumberFormat

/** The book stays mounted behind the dialog, including its scroll and selection state. */
@Composable
internal fun ListeningPlayer(
    title: String, chapter: Pair<Int, Int>?, progress: Float, timeLeft: String,
    playing: Boolean, step: Int, canBack: Boolean, canForward: Boolean,
    speed: Float, sleepLeft: Int?,
    onClose: () -> Unit, onPlayPause: () -> Unit, onStep: (Int) -> Unit,
    onSpeed: (Float) -> Unit, onSleep: (Int) -> Unit,
    onUndo: (() -> Unit)?, onStop: () -> Unit
) {
    Dialog(onDismissRequest = onClose, properties = DialogProperties(
        usePlatformDefaultWidth = false, decorFitsSystemWindows = false
    )) {
        val name = stringResource(R.string.listen_large)
        // the dialog has a window of its own: its touches count too (BookFont.touched)
        Surface(Modifier.fillMaxSize().semantics { paneTitle = name }.pointerInput(Unit) {
            awaitPointerEventScope { while (true) { awaitPointerEvent(PointerEventPass.Initial); BookFont.touch() } }
        }) {
            BoxWithConstraints(Modifier.safeDrawingPadding(), contentAlignment = Alignment.TopCenter) {
                val short = maxHeight < 420.dp
                val wide = maxWidth >= 560.dp && short
                val scroll = rememberScrollState()
                Column(
                    Modifier.widthIn(max = if (wide) 860.dp else 520.dp)
                        .fillMaxSize().verticalScroll(scroll).padding(horizontal = 16.dp, vertical = 8.dp),
                    verticalArrangement = Arrangement.spacedBy(if (short) 6.dp else 16.dp),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    TextButton(onClick = onClose, modifier = Modifier.align(Alignment.Start).heightIn(min = 48.dp)) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = null)
                        Spacer(Modifier.width(8.dp))
                        Text(stringResource(R.string.listen_close))
                    }
                    @Composable fun details(modifier: Modifier) {
                        Column(modifier, horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            if (chapter != null) Text(stringResource(R.string.listen_chapter, chapter.first, chapter.second),
                                color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.labelLarge)
                            Text(title.ifBlank { stringResource(R.string.listen_title) },
                                modifier = Modifier.semantics { heading() }, textAlign = TextAlign.Center,
                                maxLines = if (short) 1 else 2, overflow = TextOverflow.Ellipsis,
                                style = MaterialTheme.typography.headlineSmall)
                            LinearProgressIndicator(progress = { progress }, modifier = Modifier.fillMaxWidth())
                            Text(timeLeft, textAlign = TextAlign.Center, style = MaterialTheme.typography.titleMedium)
                        }
                    }
                    @Composable fun transport(modifier: Modifier) {
                        TransportButtons(modifier, playing, step, canBack, canForward, onPlayPause, onStep)
                    }
                    if (wide) {
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(20.dp)) {
                            details(Modifier.weight(0.4f))
                            transport(Modifier.weight(0.6f))
                        }
                    } else {
                        details(Modifier.fillMaxWidth())
                        transport(Modifier.fillMaxWidth())
                    }
                    if (onUndo != null) {
                        FilledTonalButton(onClick = onUndo, modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp)) {
                            Text(stringResource(R.string.listen_undo), textAlign = TextAlign.Center)
                        }
                    }
                    HorizontalDivider()
                    ListeningOptions(speed, sleepLeft, onSpeed, onSleep)
                    TextButton(onClick = onStop, modifier = Modifier.heightIn(min = 52.dp)) {
                        Icon(Icons.Default.Stop, contentDescription = null)
                        Spacer(Modifier.width(8.dp))
                        Text(stringResource(R.string.player_stop_reading))
                    }
                }
            }
        }
    }
}

@Composable
private fun TransportButtons(
    modifier: Modifier, playing: Boolean, seconds: Int, canBack: Boolean, canForward: Boolean,
    onPlayPause: () -> Unit, onStep: (Int) -> Unit
) {
    BoxWithConstraints(modifier) {
        val stacked = maxWidth < 280.dp || maxWidth.value < 250 * LocalDensity.current.fontScale
        @Composable fun skip(direction: Int, size: Modifier) {
            val back = direction < 0
            val label = stringResource(if (back) R.string.listen_back else R.string.listen_forward, seconds)
            FilledTonalButton(
                onClick = { onStep(direction) }, enabled = if (back) canBack else canForward,
                modifier = size.heightIn(min = 80.dp).semantics { contentDescription = label },
                contentPadding = PaddingValues(horizontal = 2.dp, vertical = 8.dp),
                shape = MaterialTheme.shapes.extraLarge
            ) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Icon(if (back) Icons.Default.FastRewind else Icons.Default.FastForward,
                        contentDescription = null, modifier = Modifier.size(32.dp))
                    Text(stringResource(if (back) R.string.listen_short_back else R.string.listen_short_forward, seconds),
                        modifier = Modifier.clearAndSetSemantics { }, style = MaterialTheme.typography.titleMedium)
                }
            }
        }
        @Composable fun play(size: Modifier) {
            Button(onClick = onPlayPause, modifier = size.heightIn(min = 96.dp),
                contentPadding = PaddingValues(4.dp), shape = MaterialTheme.shapes.extraLarge) {
                Icon(if (playing) Icons.Default.Pause else Icons.Default.PlayArrow,
                    contentDescription = stringResource(if (playing) R.string.listen_pause else R.string.listen_resume),
                    modifier = Modifier.size(52.dp))
            }
        }
        if (stacked) {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                play(Modifier.fillMaxWidth())
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    skip(-1, Modifier.weight(1f))
                    skip(1, Modifier.weight(1f))
                }
            }
        } else {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically) {
                skip(-1, Modifier.weight(1f))
                play(Modifier.weight(1.2f))
                skip(1, Modifier.weight(1f))
            }
        }
    }
}

@Composable
private fun ListeningOptions(speed: Float, sleepLeft: Int?, onSpeed: (Float) -> Unit, onSleep: (Int) -> Unit) {
    var speedMenu by remember { mutableStateOf(false) }
    var sleepMenu by remember { mutableStateOf(false) }
    val number = remember { NumberFormat.getNumberInstance().apply { maximumFractionDigits = 2 } }
    Box {
        OutlinedButton(onClick = { speedMenu = true }, modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp)) {
            Icon(Icons.Default.Speed, contentDescription = null)
            Spacer(Modifier.width(8.dp))
            Text(stringResource(R.string.listen_speed, number.format(speed)))
        }
        DropdownMenu(expanded = speedMenu, onDismissRequest = { speedMenu = false }) {
            for (value in listOf(0.8f, 0.9f, 1f, 1.1f, 1.2f, 1.3f, 1.5f, 1.75f, 2f)) {
                DropdownMenuItem(
                    text = { Text(number.format(value) + "×") },
                    modifier = Modifier.semantics { selected = speed == value },
                    trailingIcon = { if (speed == value) Icon(Icons.Default.Check, contentDescription = null) },
                    onClick = { speedMenu = false; if (speed != value) onSpeed(value) }
                )
            }
        }
    }
    Box {
        OutlinedButton(onClick = { sleepMenu = true }, modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp)) {
            Icon(Icons.Default.Timer, contentDescription = null)
            Spacer(Modifier.width(8.dp))
            Text(when (sleepLeft) {
                null -> stringResource(R.string.sleep_title)
                SleepTimer.CHAPTER_END -> stringResource(R.string.sleep_strip_chapter)
                else -> stringResource(R.string.sleep_strip_minutes, sleepLeft)
            }, textAlign = TextAlign.Center)
        }
        DropdownMenu(expanded = sleepMenu, onDismissRequest = { sleepMenu = false }) {
            if (sleepLeft != null) DropdownMenuItem(text = { Text(stringResource(R.string.listen_timer_off)) },
                onClick = { sleepMenu = false; onSleep(0) })
            val times = SleepTimer.choices(androidx.compose.ui.platform.LocalContext.current)
            for (minutes in times) {
                DropdownMenuItem(text = { Text(if (minutes == SleepTimer.CHAPTER_END) stringResource(R.string.sleep_chapter) else stringResource(R.string.sleep_minutes_fmt, minutes)) },
                    onClick = { sleepMenu = false; onSleep(minutes) })
            }
            if (SleepTimer.CHAPTER_END !in times) DropdownMenuItem(text = { Text(stringResource(R.string.sleep_chapter)) },
                onClick = { sleepMenu = false; onSleep(SleepTimer.CHAPTER_END) })
        }
    }
}
