package fr.spotifeur.presentation.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.GraphicEq
import androidx.compose.material.icons.rounded.Key
import androidx.compose.material.icons.rounded.Language
import androidx.compose.material.icons.rounded.Memory
import androidx.compose.material.icons.rounded.Mic
import androidx.compose.material.icons.rounded.Person
import androidx.compose.material.icons.rounded.Psychology
import androidx.compose.material.icons.rounded.RecordVoiceOver
import androidx.compose.material.icons.rounded.Schedule
import androidx.compose.material.icons.rounded.Translate
import androidx.compose.material3.Button
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigation.NavHostController
import fr.spotifeur.R
import fr.spotifeur.host.GeminiLive
import fr.spotifeur.host.HOST_LANGUAGES
import fr.spotifeur.host.HostKeyVault
import fr.spotifeur.host.HostModels
import fr.spotifeur.host.HostRuntime
import fr.spotifeur.host.HostSettingsStore
import fr.spotifeur.host.LiveFailure
import fr.spotifeur.host.SecondaryStyle
import fr.spotifeur.host.hostVoice
import fr.spotifeur.presentation.navigation.Screen
import fr.spotifeur.presentation.navigation.navigateSafely
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle

internal const val HOST_MODE_PREFIX = "host_mode_"

@Composable
internal fun ExperimentalSettings(navController: NavHostController) {
    val settings by HostSettingsStore.get(LocalContext.current).settings.collectAsStateWithLifecycle()
    SettingsScaffold(stringResource(R.string.experimental_title), navController) {
        Text(stringResource(R.string.experimental_description), style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(horizontal = 8.dp, vertical = 8.dp))
        CategoryRow(stringResource(R.string.host_title),
            stringResource(if (settings.enabled) R.string.host_row_on else R.string.host_row_off),
            Icons.Rounded.RecordVoiceOver) { navController.navigateSafely(Screen.SettingsCategory.createRoute("host")) }
    }
}

@Composable
internal fun hostModeName(id: String): String = stringResource(when (id) {
    "gym" -> R.string.host_mode_gym
    "running" -> R.string.host_mode_running
    "driving" -> R.string.host_mode_driving
    "study" -> R.string.host_mode_study
    "work" -> R.string.host_mode_work
    else -> R.string.host_mode_cooking
})

@Composable
internal fun HostSettingsScreen(navController: NavHostController) {
    val context = LocalContext.current
    val store = HostSettingsStore.get(context)
    val vault = HostKeyVault.get(context)
    val settings by store.settings.collectAsStateWithLifecycle()
    val hasKey by vault.hasKey.collectAsStateWithLifecycle()
    val status by HostRuntime.status.collectAsStateWithLifecycle()
    fun open(id: String) = navController.navigateSafely(Screen.SettingsCategory.createRoute(id))
    SettingsScaffold(stringResource(R.string.host_title), navController) {
        if (!settings.noticeAccepted) HostNotice { store.update { it.copy(noticeAccepted = true) } }
        SwitchSettingItem(stringResource(R.string.host_switch_title),
            stringResource(if (hasKey) R.string.host_switch_subtitle else R.string.host_switch_needs_key),
            settings.enabled && hasKey, { on -> store.update { it.copy(enabled = on) } },
            leadingIcon = { Icon(Icons.Rounded.Mic, null, tint = MaterialTheme.colorScheme.secondary) },
            enabled = hasKey && settings.noticeAccepted)
        HostStatusLine(status)
        SettingsSection(stringResource(R.string.host_key_section), icon = {}) { HostKeyEditor(hasKey) }
        SettingsSection(stringResource(R.string.host_voice_section), icon = {}) {
            ThemeSelectorItem(stringResource(R.string.host_model_title), stringResource(R.string.host_model_description),
                mapOf(HostModels.STANDARD to stringResource(R.string.host_model_standard), HostModels.NEWER to stringResource(R.string.host_model_newer)),
                settings.model, { key -> store.update { it.copy(model = key) } },
                leadingIcon = { Icon(Icons.Rounded.Psychology, null, tint = MaterialTheme.colorScheme.secondary) })
        }
        SettingsSection(stringResource(R.string.host_timing_title), icon = {}) {
            Text(stringResource(R.string.host_timing_description), style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp))
            // One of the two always stays on: the switch of the last one left is disabled.
            SwitchSettingItem(stringResource(R.string.host_timing_between), stringResource(R.string.host_timing_between_subtitle),
                settings.betweenSongs, { on -> store.update { it.copy(betweenSongs = on || !it.overIntro) } },
                leadingIcon = { Icon(Icons.Rounded.Schedule, null, tint = MaterialTheme.colorScheme.secondary) },
                enabled = settings.overIntro)
            SwitchSettingItem(stringResource(R.string.host_timing_intro), stringResource(R.string.host_timing_intro_subtitle),
                settings.overIntro, { on -> store.update { it.copy(overIntro = on || !it.betweenSongs) } },
                leadingIcon = { Icon(Icons.Rounded.GraphicEq, null, tint = MaterialTheme.colorScheme.secondary) },
                enabled = settings.betweenSongs)
        }
        SettingsSection(stringResource(R.string.host_language_section), icon = {}) {
            val languages = HOST_LANGUAGES.associate { it.code to it.native }
            ThemeSelectorItem(stringResource(R.string.host_primary_language), stringResource(R.string.host_primary_language_description),
                languages, settings.primaryLanguage, { code -> store.update { s -> s.copy(primaryLanguage = code,
                    secondaryLanguage = s.secondaryLanguage?.takeIf { it != code }) } },
                leadingIcon = { Icon(Icons.Rounded.Language, null, tint = MaterialTheme.colorScheme.secondary) })
            ThemeSelectorItem(stringResource(R.string.host_secondary_language), stringResource(R.string.host_secondary_language_description),
                mapOf(NONE to stringResource(R.string.host_language_none)) + (languages - settings.primaryLanguage),
                settings.secondaryLanguage ?: NONE, { code -> store.update { it.copy(secondaryLanguage = code.takeIf { c -> c != NONE }) } },
                leadingIcon = { Icon(Icons.Rounded.Translate, null, tint = MaterialTheme.colorScheme.secondary) })
            if (settings.secondaryLanguage != null) ThemeSelectorItem(stringResource(R.string.host_secondary_style), "",
                mapOf(SecondaryStyle.SWITCH.key to stringResource(R.string.host_secondary_switch), SecondaryStyle.MIX.key to stringResource(R.string.host_secondary_mix)),
                settings.secondaryStyle.key, { key -> store.update { it.copy(secondaryStyle = SecondaryStyle.of(key)) } },
                leadingIcon = { Icon(Icons.Rounded.Translate, null, tint = MaterialTheme.colorScheme.secondary) })
        }
        SettingsSection(stringResource(R.string.host_modes_section), icon = {}) {
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                settings.modes.forEach { mode ->
                    val voice = hostVoice(mode.voice)
                    val frequency = if (mode.everySongs == 0) stringResource(R.string.host_frequency_quiet)
                        else pluralStringResource(R.plurals.host_frequency_songs, mode.everySongs, mode.everySongs)
                    val active = if (mode.id == settings.activeMode) " · " + stringResource(R.string.host_mode_active) else ""
                    CategoryRow(hostModeName(mode.id), "${voice.name} (${voice.trait}) · $frequency$active", Icons.Rounded.RecordVoiceOver) {
                        open(HOST_MODE_PREFIX + mode.id)
                    }
                }
            }
        }
        HostWeatherSection(settings)
        HostNewsSection(settings)
        SettingsSection(stringResource(R.string.host_memory_section), icon = {}) {
            SwitchSettingItem(stringResource(R.string.host_memory_title), stringResource(R.string.host_memory_subtitle),
                settings.memoryEnabled, { on -> store.update { it.copy(memoryEnabled = on) } },
                leadingIcon = { Icon(Icons.Rounded.Memory, null, tint = MaterialTheme.colorScheme.secondary) })
            CategoryRow(stringResource(R.string.host_profile_title), stringResource(R.string.host_profile_row_subtitle), Icons.Rounded.Person) { open("host_profile") }
            CategoryRow(stringResource(R.string.host_knows_title), stringResource(R.string.host_knows_subtitle), Icons.Rounded.Memory) { open("host_memory") }
        }
    }
}

private const val NONE = "none"

@Composable
private fun HostNotice(onAccept: () -> Unit) {
    Surface(color = MaterialTheme.colorScheme.tertiaryContainer, shape = RoundedCornerShape(20.dp), modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(stringResource(R.string.host_notice_title), style = MaterialTheme.typography.titleMedium)
            Text(stringResource(R.string.host_notice_body), style = MaterialTheme.typography.bodyMedium)
            Button(onClick = onAccept) { Text(stringResource(R.string.host_notice_accept)) }
        }
    }
}

@Composable
private fun HostStatusLine(status: fr.spotifeur.host.HostStatus) {
    val now = System.currentTimeMillis()
    val text = when {
        status.keyRefused -> stringResource(R.string.host_status_key_refused)
        status.restingUntil > now -> stringResource(R.string.host_status_resting,
            DateTimeFormatter.ofLocalizedTime(FormatStyle.SHORT).format(Instant.ofEpochMilli(status.restingUntil).atZone(ZoneId.systemDefault())))
        else -> return
    }
    Text(text, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.padding(8.dp))
}

@Composable
private fun HostKeyEditor(hasKey: Boolean) {
    val context = LocalContext.current
    val vault = HostKeyVault.get(context)
    val scope = rememberCoroutineScope()
    val uri = LocalUriHandler.current
    var draft by remember { mutableStateOf("") }
    var result by remember { mutableStateOf<String?>(null) }
    var testing by remember { mutableStateOf(false) }
    val labels = mapOf(
        null to stringResource(R.string.host_key_ok), LiveFailure.INVALID_KEY to stringResource(R.string.host_key_invalid),
        LiveFailure.QUOTA to stringResource(R.string.host_key_quota), LiveFailure.OFFLINE to stringResource(R.string.host_key_offline),
    )
    val otherError = stringResource(R.string.host_key_other)
    val noKey = stringResource(R.string.host_key_missing)
    Surface(color = MaterialTheme.colorScheme.surfaceContainer, shape = RoundedCornerShape(10.dp), modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Rounded.Key, null, tint = MaterialTheme.colorScheme.secondary)
                Text(stringResource(if (hasKey) R.string.host_key_saved else R.string.host_key_none), Modifier.padding(start = 12.dp),
                    style = MaterialTheme.typography.bodyMedium)
            }
            OutlinedTextField(draft, { draft = it }, Modifier.fillMaxWidth(), singleLine = true,
                label = { Text(stringResource(R.string.host_key_field)) }, visualTransformation = PasswordVisualTransformation(),
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FilledTonalButton(enabled = draft.isNotBlank(), onClick = {
                    scope.launch { withContext(Dispatchers.IO) { vault.save(draft) }; draft = ""; result = null; HostRuntime.keyChanged() }
                }) { Text(stringResource(R.string.host_key_save)) }
                OutlinedButton(enabled = !testing && (hasKey || draft.isNotBlank()), onClick = {
                    testing = true
                    scope.launch {
                        val key = draft.takeIf { it.isNotBlank() } ?: withContext(Dispatchers.IO) { vault.read() }
                        result = if (key == null) noKey else GeminiLive.testKey(key).let { labels[it] ?: otherError }
                        testing = false
                    }
                }) { Text(stringResource(if (testing) R.string.host_key_testing else R.string.host_key_test)) }
            }
            result?.let { Text(it, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.primary) }
            Row {
                TextButton(onClick = { uri.openUri("https://aistudio.google.com/apikey") }) { Text(stringResource(R.string.host_key_get)) }
                if (hasKey) TextButton(onClick = { vault.clear() }) { Text(stringResource(R.string.host_key_remove)) }
            }
        }
    }
}

