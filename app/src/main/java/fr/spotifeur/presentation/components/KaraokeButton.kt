package fr.spotifeur.presentation.components

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Mic
import androidx.compose.material.icons.rounded.MicExternalOff
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import fr.spotifeur.R
import fr.spotifeur.karaoke.Karaoke
import fr.spotifeur.karaoke.SpleeterFiles
import kotlinx.coroutines.launch

/**
 * The karaoke switch beside the lyrics. The first time, it offers to download the vocal model
 * (about 39 MB); after that it turns the vocal remover on and off.
 */
@Composable
fun KaraokeButton(backgroundColor: Color, onBackgroundColor: Color, accentColor: Color, onAccentColor: Color) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    LaunchedEffect(Unit) { Karaoke.init(context) }
    val enabled by Karaoke.enabled.collectAsState()
    val state by Karaoke.modelState.collectAsState()
    var dialog by remember { mutableStateOf(false) }
    var loading by remember { mutableStateOf(false) }

    IconButton(
        colors = IconButtonDefaults.iconButtonColors(
            containerColor = if (enabled) accentColor else backgroundColor,
            contentColor = if (enabled) onAccentColor else onBackgroundColor,
        ),
        enabled = !loading,
        onClick = {
            when {
                enabled -> scope.launch { Karaoke.setEnabled(context, false) }
                state == Karaoke.ModelState.Ready -> scope.launch {
                    loading = true
                    if (!Karaoke.setEnabled(context, true)) dialog = true
                    loading = false
                }
                else -> dialog = true
            }
        },
    ) {
        Icon(
            imageVector = if (enabled) Icons.Rounded.Mic else Icons.Rounded.MicExternalOff,
            contentDescription = stringResource(if (enabled) R.string.karaoke_off else R.string.karaoke_on),
        )
    }

    if (dialog) {
        val downloading = state as? Karaoke.ModelState.Downloading
        AlertDialog(
            onDismissRequest = { dialog = false },
            title = { Text(stringResource(R.string.karaoke_title)) },
            text = {
                Column {
                    Text(stringResource(R.string.karaoke_explain, SpleeterFiles.totalBytes / 1_000_000))
                    Text(stringResource(R.string.karaoke_credit), style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(top = 8.dp))
                    if (downloading != null) LinearProgressIndicator(progress = { downloading.fraction }, modifier = Modifier.fillMaxWidth().padding(top = 12.dp))
                    when (state) {
                        is Karaoke.ModelState.Failed -> Text(stringResource(R.string.karaoke_failed), color = MaterialTheme.colorScheme.error, modifier = Modifier.padding(top = 8.dp))
                        else -> Unit
                    }
                }
            },
            confirmButton = {
                TextButton(enabled = downloading == null, onClick = {
                    scope.launch {
                        val ready = state == Karaoke.ModelState.Ready || Karaoke.download(context)
                        if (ready && Karaoke.setEnabled(context, true)) dialog = false
                    }
                }) { Text(stringResource(if (state == Karaoke.ModelState.Ready) R.string.karaoke_turn_on else R.string.karaoke_download)) }
            },
            dismissButton = {
                if (state == Karaoke.ModelState.Ready) TextButton(onClick = { Karaoke.delete(context); dialog = false }) { Text(stringResource(R.string.karaoke_delete)) }
                else TextButton(onClick = { dialog = false }) { Text(stringResource(R.string.karaoke_cancel)) }
            },
        )
    }
}
