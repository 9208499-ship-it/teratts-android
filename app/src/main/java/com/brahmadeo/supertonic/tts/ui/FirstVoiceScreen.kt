package com.brahmadeo.supertonic.tts.ui

import android.media.MediaPlayer
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import com.brahmadeo.supertonic.tts.R
import com.brahmadeo.supertonic.tts.utils.AssetManager

@Composable
internal fun FirstVoiceScreen(lifecycle: Lifecycle, onTera: () -> Unit, onVanya: () -> Unit) {
    val context = LocalContext.current
    var player by remember { mutableStateOf<MediaPlayer?>(null) }
    var playing by remember { mutableIntStateOf(0) }
    var failed by remember { mutableIntStateOf(0) }
    fun stopSample() {
        val previous = player
        player = null
        playing = 0
        previous?.release()
    }
    fun preview(id: Int) {
        val stop = playing == id
        stopSample()
        failed = 0
        if (stop) return
        try {
            val clip = MediaPlayer.create(context, id) ?: run { failed = id; return }
            player = clip
            playing = id
            clip.setOnCompletionListener { if (player === it) stopSample() }
            clip.setOnErrorListener { broken, _, _ ->
                if (player === broken) {
                    stopSample()
                    failed = id
                }
                true
            }
            clip.start()
        } catch (_: Exception) {
            stopSample()
            failed = id
        }
    }
    DisposableEffect(lifecycle) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_PAUSE) stopSample()
        }
        lifecycle.addObserver(observer)
        onDispose {
            lifecycle.removeObserver(observer)
            stopSample()
        }
    }

    Surface(modifier = Modifier.fillMaxSize()) {
        Column(Modifier.safeDrawingPadding().verticalScroll(rememberScrollState()).padding(20.dp),
            horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(16.dp)) {
            Column(Modifier.widthIn(max = 520.dp).fillMaxWidth()) {
                Text(stringResource(R.string.intro_title), style = MaterialTheme.typography.headlineMedium,
                    modifier = Modifier.semantics { heading() })
                Spacer(Modifier.height(8.dp))
                Text(stringResource(R.string.intro_hint), style = MaterialTheme.typography.bodyLarge)
            }
            for (small in listOf(false, true)) {
                val id = if (small) R.raw.sample_vanya else R.raw.sample_tera
                val name = stringResource(if (small) R.string.intro_vanya else R.string.engine_tera)
                val size = if (small) AssetManager.VANYA_DOWNLOAD_MB else AssetManager.TERA_DOWNLOAD_MB
                ElevatedCard(Modifier.widthIn(max = 520.dp).fillMaxWidth()) {
                    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(name, style = MaterialTheme.typography.titleLarge, modifier = Modifier.semantics { heading() })
                        Text(stringResource(if (small) R.string.intro_small else R.string.intro_full))
                        OutlinedButton(onClick = { preview(id) }, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
                            Text(stringResource(if (playing == id) R.string.intro_stop else R.string.intro_play, name))
                        }
                        if (failed == id) Text(stringResource(R.string.intro_audio_error), color = MaterialTheme.colorScheme.error)
                        Button(onClick = {
                            stopSample()
                            if (small) onVanya() else onTera()
                        }, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
                            Text(stringResource(R.string.intro_get, name, size))
                        }
                    }
                }
            }
        }
    }
}
