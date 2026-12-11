package com.brahmadeo.supertonic.tts.ui

import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.PaddingValues

/** The slider moves the speed by 0.1; these two buttons by 0.01 (0.94, 0.95, 0.96… — asked by a reader, 2.01). */
const val SPEED_MIN = 0.5f
const val SPEED_MAX = 2.5f

fun speedStep(v: Float, delta: Int): Float =
    (Math.round(v * 100f) + delta).coerceIn(Math.round(SPEED_MIN * 100f), Math.round(SPEED_MAX * 100f)) / 100f

/** "1.0" for whole tenths, "0.95" otherwise. */
fun speedText(v: Float): String {
    val h = Math.round(v * 100f)
    return if (h % 10 == 0) String.format(java.util.Locale.US, "%.1f", h / 100f)
    else String.format(java.util.Locale.US, "%.2f", h / 100f)
}

@Composable
fun SpeedFine(speed: Float, onChange: (Float) -> Unit, modifier: Modifier = Modifier) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = modifier) {
        OutlinedButton(onClick = { onChange(speedStep(speed, -1)) }, enabled = speed > SPEED_MIN + 0.001f,
            contentPadding = PaddingValues(horizontal = 12.dp)) { Text("−0.01") }
        Text(speedText(speed) + "×", style = MaterialTheme.typography.titleSmall, textAlign = TextAlign.Center,
            modifier = Modifier.widthIn(min = 52.dp))
        OutlinedButton(onClick = { onChange(speedStep(speed, +1)) }, enabled = speed < SPEED_MAX - 0.001f,
            contentPadding = PaddingValues(horizontal = 12.dp)) { Text("+0.01") }
    }
}
