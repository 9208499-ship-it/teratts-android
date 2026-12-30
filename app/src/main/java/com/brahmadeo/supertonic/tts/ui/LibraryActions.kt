package com.brahmadeo.supertonic.tts.ui

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.brahmadeo.supertonic.tts.R

@Composable
internal fun LibraryActions(
    empty: Boolean, title: String?,
    onResume: () -> Unit, onOpen: () -> Unit, onPaste: () -> Unit, onVoice: () -> Unit,
    read: String? = null, onRead: () -> Unit = {}
) {
    Surface(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(8.dp)) {
            val full = Modifier.widthIn(max = 560.dp).fillMaxWidth()
            if (empty) {
                Text(stringResource(R.string.home_start), modifier = full.semantics { heading() },
                    style = MaterialTheme.typography.headlineSmall)
                Text(stringResource(R.string.home_hint), modifier = full.padding(bottom = 12.dp))
            }
            if (title != null) {
                Button(onClick = onResume, modifier = full.heightIn(min = 60.dp)) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        Text(stringResource(R.string.home_continue), style = MaterialTheme.typography.titleMedium)
                        Text(title, maxLines = 2, overflow = TextOverflow.Ellipsis, textAlign = TextAlign.Center)
                    }
                }
            }
            if (empty) {
                Button(onClick = onOpen, modifier = full.heightIn(min = 52.dp)) {
                    Text(stringResource(R.string.library_open_first))
                }
                OutlinedButton(onClick = onPaste, modifier = full.heightIn(min = 52.dp)) {
                    Text(stringResource(R.string.library_paste_text))
                }
            } else {
                FlowRow(modifier = full, horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilledTonalButton(onClick = onOpen, modifier = Modifier.weight(1f).widthIn(min = 144.dp).heightIn(min = 48.dp),
                        contentPadding = PaddingValues(10.dp)) {
                        Text(stringResource(R.string.library_open_first), textAlign = TextAlign.Center)
                    }
                    FilledTonalButton(onClick = onPaste, modifier = Modifier.weight(1f).widthIn(min = 144.dp).heightIn(min = 48.dp),
                        contentPadding = PaddingValues(10.dp)) {
                        Text(stringResource(R.string.library_paste_text), textAlign = TextAlign.Center)
                    }
                }
            }
            TextButton(onClick = onVoice, modifier = full.heightIn(min = 48.dp)) {
                Text(stringResource(R.string.home_voice))
            }
            if (read != null) TextButton(onClick = onRead, modifier = full.heightIn(min = 48.dp)) { Text(read) }
        }
    }
}
