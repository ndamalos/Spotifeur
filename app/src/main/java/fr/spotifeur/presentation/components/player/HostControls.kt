package fr.spotifeur.presentation.components.player

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.RecordVoiceOver
import androidx.compose.material3.AssistChip
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import fr.spotifeur.R
import fr.spotifeur.host.HostKeyVault
import fr.spotifeur.host.HostRuntime
import fr.spotifeur.host.HostSession
import fr.spotifeur.host.SESSION_PRESETS
import fr.spotifeur.host.HostSettingsStore
import fr.spotifeur.presentation.screens.hostModeName

/** Whether the host is set up, so the player shows its pill. */
@Composable
internal fun hostVisible(): Boolean {
    val context = LocalContext.current
    val settings by HostSettingsStore.get(context).settings.collectAsStateWithLifecycle()
    val hasKey by HostKeyVault.get(context).hasKey.collectAsStateWithLifecycle()
    return settings.enabled && hasKey && settings.noticeAccepted && !fr.spotifeur.BuildConfig.FORCE_OFFLINE
}

/** "Host · Gym" in the full player's top bar, before Cast. */
@Composable
internal fun HostPill(background: Color, content: Color, onClick: () -> Unit) {
    val settings by HostSettingsStore.get(LocalContext.current).settings.collectAsStateWithLifecycle()
    val status by HostRuntime.status.collectAsStateWithLifecycle()
    val label = stringResource(R.string.host_pill, hostModeName(settings.activeMode))
    Row(
        Modifier.height(42.dp).clip(CircleShape).background(background).clickable(onClick = onClick).padding(horizontal = 12.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        if (status.onAir) Box(Modifier.size(8.dp).clip(CircleShape).background(Color(0xFFE53935)))
        else Icon(Icons.Rounded.RecordVoiceOver, null, Modifier.size(18.dp), tint = content)
        Text(label, color = content, style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.SemiBold,
            maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

@OptIn(ExperimentalMaterial3Api::class, androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
@Composable
internal fun HostSheet(onDismiss: () -> Unit, onOpenSettings: () -> Unit, model: fr.spotifeur.SpotifeurModel? = null) {
    val store = HostSettingsStore.get(LocalContext.current)
    val settings by store.settings.collectAsStateWithLifecycle()
    val status by HostRuntime.status.collectAsStateWithLifecycle()
    ModalBottomSheet(onDismissRequest = onDismiss) {
        Column(Modifier.fillMaxWidth().padding(horizontal = 24.dp, vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(stringResource(R.string.host_title), style = MaterialTheme.typography.titleLarge)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                settings.modes.forEach { mode ->
                    FilterChip(mode.id == settings.activeMode, { store.update { it.copy(activeMode = mode.id) } },
                        label = { Text(hostModeName(mode.id)) })
                }
            }
            model?.let { HostTalkButton(it) }
            HostSessionSection(status.session)
            if (status.quietUntil > System.currentTimeMillis()) Text(stringResource(R.string.host_sheet_quiet_on), color = MaterialTheme.colorScheme.primary)
            FilledTonalButton(onClick = { HostRuntime.talkAfterThisSong(); onDismiss() }, Modifier.fillMaxWidth()) {
                Text(stringResource(R.string.host_sheet_talk_next))
            }
            OutlinedButton(onClick = { HostRuntime.quietFor(30); onDismiss() }, Modifier.fillMaxWidth()) {
                Text(stringResource(R.string.host_sheet_quiet))
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                TextButton(onClick = { store.update { it.copy(enabled = false) }; onDismiss() }) { Text(stringResource(R.string.host_sheet_off)) }
                TextButton(onClick = { onDismiss(); onOpenSettings() }) { Text(stringResource(R.string.host_sheet_settings)) }
            }
        }
    }
}

/** "This session": tell the host what you are doing, so it checks in at the start, halfway and at the end. */
@OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
@Composable
private fun HostSessionSection(session: HostSession?) {
    Text(stringResource(R.string.host_session_title), style = MaterialTheme.typography.titleSmall)
    if (session == null) {
        Text(stringResource(R.string.host_session_hint), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            SESSION_PRESETS.forEach { preset ->
                AssistChip(onClick = { HostRuntime.startSession(preset) }, label = { Text(sessionPresetName(preset.id)) })
            }
        }
    } else {
        val preset = SESSION_PRESETS.firstOrNull { it.goal == session.goal }
        val minutes = session.elapsedMinutes(System.currentTimeMillis())
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
            Text(stringResource(R.string.host_session_running, preset?.let { sessionPresetName(it.id) } ?: session.goal, minutes, session.minutes),
                Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
            TextButton(onClick = HostRuntime::endSession, enabled = session.endedAt == 0L) {
                Text(stringResource(if (session.endedAt == 0L) R.string.host_session_end else R.string.host_session_ending))
            }
        }
    }
}

@Composable
private fun sessionPresetName(id: String): String = stringResource(when (id) {
    "run_5k" -> R.string.host_session_run_5k
    "run_30" -> R.string.host_session_run_30
    "intervals" -> R.string.host_session_intervals
    "chores" -> R.string.host_session_chores
    else -> R.string.host_session_focus
})

/** ON AIR over the cover while the host speaks, with "Skip host" (the song keeps playing). */
@Composable
internal fun BoxScope.HostOnAirOverlay() {
    val status by HostRuntime.status.collectAsStateWithLifecycle()
    AnimatedVisibility(status.onAir, Modifier.align(Alignment.BottomCenter).padding(16.dp), enter = fadeIn(), exit = fadeOut()) {
        Row(
            Modifier.clip(RoundedCornerShape(24.dp)).background(Color.Black.copy(alpha = 0.65f)).padding(start = 16.dp, end = 4.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Box(Modifier.size(10.dp).clip(CircleShape).background(Color(0xFFE53935)))
            Text(stringResource(R.string.host_on_air), color = Color.White, fontWeight = FontWeight.Bold)
            TextButton(onClick = HostRuntime::skipBreak) { Text(stringResource(R.string.host_skip), color = Color.White) }
        }
    }
}

/** The small red dot on the mini player cover while the host speaks. */
@Composable
internal fun BoxScope.HostMiniDot() {
    val status by HostRuntime.status.collectAsStateWithLifecycle()
    if (status.onAir) Box(Modifier.align(Alignment.TopEnd).size(12.dp).clip(CircleShape).background(Color(0xFFE53935)))
}
