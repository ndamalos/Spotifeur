package fr.spotifeur.presentation.screens

import android.media.AudioManager
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Delete
import androidx.compose.material.icons.rounded.Person
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigation.NavHostController
import fr.spotifeur.R
import fr.spotifeur.SpotifeurModel
import fr.spotifeur.host.GeminiLive
import fr.spotifeur.host.HOST_VOICES
import fr.spotifeur.host.HostKeyVault
import fr.spotifeur.host.HostMemoryRules
import fr.spotifeur.host.HostMemoryStore
import fr.spotifeur.host.HostMode
import fr.spotifeur.host.HostPrompt
import fr.spotifeur.host.HostSettingsStore
import fr.spotifeur.host.HostVoice
import fr.spotifeur.host.HostVoicePlayer
import fr.spotifeur.host.LiveRequest
import fr.spotifeur.host.LiveResult
import fr.spotifeur.host.MAX_PERSONALITY
import fr.spotifeur.host.MemoryItem
import fr.spotifeur.host.defaultMode
import fr.spotifeur.presentation.navigation.Screen
import fr.spotifeur.presentation.navigation.navigateSafely
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private enum class VoiceFilter { SUGGESTED, ENERGETIC, CALM, ALL }

@Composable
internal fun HostModeScreen(navController: NavHostController, modeId: String) {
    val store = HostSettingsStore.get(LocalContext.current)
    val settings by store.settings.collectAsStateWithLifecycle()
    val mode = settings.modes.firstOrNull { it.id == modeId } ?: return
    fun save(change: (HostMode) -> HostMode) = store.update { it.withMode(change(it.mode(modeId))) }
    // Labels read here, in composition, so they follow configuration changes.
    val frequencyLabels = (0..10).map { if (it == 0) stringResource(R.string.host_frequency_quiet)
        else pluralStringResource(R.plurals.host_frequency_songs, it, it) }
    val lengthLabels = (5..30).associateWith { stringResource(R.string.host_length_value, it) }
    SettingsScaffold(hostModeName(modeId), navController) {
        SliderSettingsItem(stringResource(R.string.host_frequency_title), mode.everySongs.toFloat(), 0f..10f, 9,
            { value -> save { it.copy(everySongs = value.toInt(), quietIntervalMinutes = if (value.toInt() == 0) it.quietIntervalMinutes.takeIf { m -> m > 0 } ?: 45 else it.quietIntervalMinutes) } }) { value -> frequencyLabels[value.toInt().coerceIn(0, 10)] }
        SliderSettingsItem(stringResource(R.string.host_length_title), mode.breakSeconds.toFloat(), 5f..30f, 4,
            { value -> save { it.copy(breakSeconds = value.toInt()) } }) { value -> lengthLabels[value.toInt()].orEmpty() }
        SettingsSection(stringResource(R.string.host_personality_title), icon = {}) {
            OutlinedTextField(mode.personality, { text -> save { it.copy(personality = text.take(MAX_PERSONALITY)) } }, Modifier.fillMaxWidth(),
                minLines = 3, supportingText = { Text(stringResource(R.string.host_personality_hint)) })
        }
        SettingsSection(stringResource(R.string.host_voice_title), icon = {}) { VoicePicker(mode, modeId) { name -> save { it.copy(voice = name) } } }
        OutlinedButton(onClick = { defaultMode(modeId)?.let { default -> store.update { it.withMode(default) } } }, modifier = Modifier.fillMaxWidth()) {
            Text(stringResource(R.string.host_mode_reset))
        }
        FilledTonalButton(onClick = { store.update { it.copy(activeMode = modeId) } }, enabled = settings.activeMode != modeId,
            modifier = Modifier.fillMaxWidth()) { Text(stringResource(R.string.host_mode_use)) }
    }
}

@Composable
private fun VoicePicker(mode: HostMode, modeId: String, onPick: (String) -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var filter by remember { mutableStateOf(VoiceFilter.SUGGESTED) }
    var sampleState by remember { mutableStateOf<String?>(null) }
    val energeticMode = modeId in setOf("gym", "running", "cooking")
    val voices = when (filter) {
        VoiceFilter.SUGGESTED -> HOST_VOICES.filter { it.energetic == energeticMode || it.name == mode.voice || it.name == defaultMode(modeId)?.voice }
        VoiceFilter.ENERGETIC -> HOST_VOICES.filter(HostVoice::energetic)
        VoiceFilter.CALM -> HOST_VOICES.filterNot(HostVoice::energetic)
        VoiceFilter.ALL -> HOST_VOICES
    }
    val sampleFailed = stringResource(R.string.host_sample_failed)
    val sampleLoading = stringResource(R.string.host_sample_loading)
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            VoiceFilter.entries.forEach { entry ->
                FilterChip(filter == entry, { filter = entry }, label = { Text(stringResource(when (entry) {
                    VoiceFilter.SUGGESTED -> R.string.host_voices_suggested
                    VoiceFilter.ENERGETIC -> R.string.host_voices_energetic
                    VoiceFilter.CALM -> R.string.host_voices_calm
                    VoiceFilter.ALL -> R.string.host_voices_all
                })) })
            }
        }
        sampleState?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary) }
        voices.forEach { voice ->
            Surface(color = MaterialTheme.colorScheme.surfaceContainer, shape = RoundedCornerShape(10.dp),
                modifier = Modifier.fillMaxWidth().clickable { onPick(voice.name) }) {
                Row(Modifier.padding(horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                    RadioButton(voice.name == mode.voice, { onPick(voice.name) })
                    Column(Modifier.weight(1f)) {
                        Text(voice.name, style = MaterialTheme.typography.titleMedium)
                        Text(voice.trait, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    IconButton(onClick = {
                        sampleState = sampleLoading
                        scope.launch { sampleState = if (playSample(context, voice.name)) null else sampleFailed }
                    }) { Icon(Icons.Rounded.PlayArrow, stringResource(R.string.host_sample_play, voice.name)) }
                }
            }
        }
    }
}

/** A one-sentence introduction in the chosen voice and primary language. Uses the user's key. */
private suspend fun playSample(context: android.content.Context, voice: String): Boolean {
    val settings = HostSettingsStore.get(context).settings.value
    val key = withContext(Dispatchers.IO) { HostKeyVault.get(context).read() } ?: return false
    val instruction = HostPrompt.languageRule(settings.copy(secondaryLanguage = null), settings.primaryLanguage) +
        " You are a friendly radio host. Say one short sentence introducing yourself as the listener's radio host, without a name."
    val result = GeminiLive.generate(key, LiveRequest(settings.model, voice, settings.primaryLanguage, instruction, "Introduce yourself."))
    if (result !is LiveResult.Audio) return false
    return HostVoicePlayer(context.getSystemService(AudioManager::class.java)).play(result.pcm) { true }
}

@Composable
internal fun HostMemoryScreen(model: SpotifeurModel, navController: NavHostController) {
    val context = LocalContext.current
    val store = HostSettingsStore.get(context)
    val settings by store.settings.collectAsStateWithLifecycle()
    val memory = HostMemoryStore.get(context)
    val stored by memory.items.collectAsStateWithLifecycle()
    val history by model.listeningHistory.entries.collectAsStateWithLifecycle()
    val derived = HostMemoryRules.fromHistory(history, stored.hidden, System.currentTimeMillis())
    val items = stored.items.sortedByDescending { it.at } + derived
    SettingsScaffold(stringResource(R.string.host_knows_title), navController) {
        SwitchSettingItem(stringResource(R.string.host_memory_pause_title), stringResource(R.string.host_memory_pause_subtitle),
            settings.memoryPaused, { on -> store.update { it.copy(memoryPaused = on) } })
        Text(stringResource(R.string.host_memory_local), style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(8.dp))
        CategoryRow(stringResource(R.string.host_profile_title), stringResource(R.string.host_profile_row_subtitle), Icons.Rounded.Person) {
            navController.navigateSafely(Screen.SettingsCategory.createRoute("host_profile"))
        }
        if (items.isEmpty()) Text(stringResource(R.string.host_memory_empty), modifier = Modifier.padding(8.dp))
        items.forEach { item ->
            Surface(color = MaterialTheme.colorScheme.surfaceContainer, shape = RoundedCornerShape(10.dp), modifier = Modifier.fillMaxWidth()) {
                Row(Modifier.padding(start = 16.dp), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f).padding(vertical = 12.dp)) {
                        Text(stringResource(when (item.kind) {
                            MemoryItem.Kind.HISTORY -> R.string.host_memory_kind_history
                            MemoryItem.Kind.BREAK -> R.string.host_memory_kind_break
                            MemoryItem.Kind.NOTE -> R.string.host_memory_kind_note
                        }), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
                        Text(item.text, style = MaterialTheme.typography.bodyMedium)
                    }
                    IconButton(onClick = { memory.forget(item.id) }) { Icon(Icons.Rounded.Delete, stringResource(R.string.host_memory_forget_item)) }
                }
            }
        }
        OutlinedButton(onClick = { memory.forgetEverything(derived.map { it.id }) }, modifier = Modifier.fillMaxWidth().padding(top = 8.dp)) {
            Text(stringResource(R.string.host_memory_forget_all))
        }
    }
}
