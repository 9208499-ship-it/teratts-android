package com.brahmadeo.supertonic.tts.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.brahmadeo.supertonic.tts.R as AppR
import com.brahmadeo.supertonic.tts.utils.AssetManager
import com.brahmadeo.supertonic.tts.ui.components.WavyLinearProgressIndicator

@Composable
fun DownloadScreen(
    small: Boolean,
    onChooseAgain: () -> Unit,
    status: String,
    progress: Float,
    error: String? = null,
    onRetry: () -> Unit = {},
    /** 1.93: take Малёк Ванёк (smaller) instead of TeraTTS; null — not offered */
    onVanya: (() -> Unit)? = null
) {
    val name = stringResource(if (small) AppR.string.intro_vanya else AppR.string.engine_tera)
    val message = stringResource(AppR.string.intro_downloading, name, if (small) AssetManager.VANYA_DOWNLOAD_MB else AssetManager.TERA_DOWNLOAD_MB)

    Surface(
        modifier = Modifier.fillMaxSize(),
        color = MaterialTheme.colorScheme.background
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .safeDrawingPadding()
                .verticalScroll(rememberScrollState())
                .padding(24.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center
        ) {
            Text(
                text = stringResource(if (error != null) AppR.string.download_failed else AppR.string.download_in_progress),
                style = MaterialTheme.typography.headlineMedium,
                color = if (error != null) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary
            )
            Spacer(modifier = Modifier.height(16.dp))
            Text(
                text = if (error == null) message else stringResource(AppR.string.intro_connection, name),
                style = MaterialTheme.typography.bodyMedium,
                color = if (error != null) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = androidx.compose.ui.text.style.TextAlign.Center
            )

            if (error == null) {
                Spacer(modifier = Modifier.height(32.dp))
                WavyLinearProgressIndicator(
                    progress = { progress },
                    modifier = Modifier.fillMaxWidth(),
                )
                Spacer(modifier = Modifier.height(16.dp))
                Text(
                    text = (if (!small && status.startsWith("Voice ")) stringResource(AppR.string.intro_voices) else name) +
                        " · " + java.text.NumberFormat.getPercentInstance().format(progress.coerceIn(0f, 1f).toDouble()),
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurface
                )
            } else {
                Spacer(modifier = Modifier.height(32.dp))
                Button(
                    onClick = onRetry,
                    colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.primary)
                ) {
                    Text(stringResource(AppR.string.action_retry_download))
                }
                TextButton(onClick = onChooseAgain) {
                    Text(stringResource(AppR.string.intro_change))
                }
                var details by androidx.compose.runtime.remember { androidx.compose.runtime.mutableStateOf(false) }
                TextButton(onClick = { details = !details }) {
                    Text(stringResource(AppR.string.intro_details))
                }
                if (details) Text(error, style = MaterialTheme.typography.bodySmall)
            }
            if (error == null && onVanya != null) {
                Spacer(modifier = Modifier.height(24.dp))
                OutlinedButton(onClick = onVanya) {
                    Text(stringResource(AppR.string.download_use_vanya), textAlign = androidx.compose.ui.text.style.TextAlign.Center)
                }
            }
        }
    }
}
