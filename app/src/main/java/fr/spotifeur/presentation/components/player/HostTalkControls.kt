package fr.spotifeur.presentation.components.player

import android.Manifest
import android.content.pm.PackageManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Mic
import androidx.compose.material.icons.rounded.Stop
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import fr.spotifeur.R
import fr.spotifeur.SpotifeurModel
import fr.spotifeur.data.Music
import fr.spotifeur.host.HostTalkSession
import fr.spotifeur.host.LiveFailure
import fr.spotifeur.host.TalkDj
import fr.spotifeur.host.TalkState
import fr.spotifeur.host.TalkTrack

/**
 * The app side of the host's DJ tools. Signed in, it searches Spotify; without an account,
 * YouTube Music, the same sources the app itself plays from.
 */
internal class ModelTalkDj(private val model: SpotifeurModel) : TalkDj {
    private val found = mutableMapOf<String, Music>()

    override suspend fun search(query: String): List<TalkTrack> {
        val source = if (model.guest.value) SpotifeurModel.TRACKS_YOUTUBE else SpotifeurModel.TRACKS_SPOTIFY
        return model.searchTracks(query, source).take(5).onEach { found[it.id] = it }.map { TalkTrack(it.id, it.title, it.subtitle) }
    }

    override suspend fun queue(id: String, where: String): Boolean {
        val track = found[id] ?: return false
        when (where) {
            "later" -> model.player.addToQueue(listOf(track))
            else -> model.player.playNext(listOf(track))
        }
        if (where == "now") model.player.next()
        return true
    }

    override suspend fun upNext(): List<TalkTrack> = model.player.state.value.let { state ->
        state.queue.drop(state.index + 1).take(5).map { TalkTrack(it.id, it.title, it.subtitle) }
    }
}

/** "Talk to host": tap, speak, and the host does it. The microphone is only asked for on the first tap. */
@Composable
internal fun HostTalkButton(model: SpotifeurModel) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val session = remember(model) { HostTalkSession(context.applicationContext, ModelTalkDj(model), scope) }
    val state by session.state.collectAsStateWithLifecycle()
    val heard by session.transcript.collectAsStateWithLifecycle()
    var denied by remember { mutableStateOf(false) }
    val microphone = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        denied = !granted
        if (granted) session.start()
    }
    // Leaving the sheet ends the request: the microphone is never used out of sight.
    DisposableEffect(session) { onDispose { session.stop() } }
    val busy = state is TalkState.Connecting || state is TalkState.Listening || state is TalkState.Working || state is TalkState.Speaking
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Button(onClick = {
            when {
                busy -> session.stop()
                ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED -> session.start()
                else -> microphone.launch(Manifest.permission.RECORD_AUDIO)
            }
        }, Modifier.fillMaxWidth(), colors = if (state is TalkState.Listening) ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error)
            else ButtonDefaults.buttonColors()) {
            Icon(if (state is TalkState.Listening) Icons.Rounded.Stop else Icons.Rounded.Mic, null)
            Text(stringResource(when (state) {
                TalkState.Connecting -> R.string.host_talk_connecting
                TalkState.Listening -> R.string.host_talk_listening
                TalkState.Working -> R.string.host_talk_working
                TalkState.Speaking -> R.string.host_talk_speaking
                else -> R.string.host_talk_button
            }), Modifier.padding(start = 8.dp))
        }
        val line = when {
            denied -> stringResource(R.string.host_talk_denied)
            heard.isNotBlank() && busy -> "“${heard.trim()}”"
            state is TalkState.Done -> (state as TalkState.Done).said.ifBlank { heard.trim() }.takeIf { it.isNotBlank() }?.let { "“$it”" }
            state is TalkState.Failed -> stringResource(when ((state as TalkState.Failed).reason) {
                LiveFailure.EMPTY -> R.string.host_talk_no_answer
                LiveFailure.OFFLINE -> R.string.host_talk_offline
                LiveFailure.QUOTA -> R.string.host_talk_quota
                LiveFailure.INVALID_KEY -> R.string.host_status_key_refused
                else -> R.string.host_talk_failed
            })
            state is TalkState.Idle -> stringResource(R.string.host_talk_hint)
            else -> null
        }
        line?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 3, overflow = TextOverflow.Ellipsis) }
    }
}

