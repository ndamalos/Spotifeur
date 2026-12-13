package fr.spotifeur.presentation.screens

import android.content.ClipData
import android.content.ClipboardManager
import android.widget.Toast
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.Psychology
import androidx.compose.material3.Button
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigation.NavHostController
import fr.spotifeur.R
import fr.spotifeur.host.CondenseResult
import fr.spotifeur.host.HostKeyVault
import fr.spotifeur.host.HostModels
import fr.spotifeur.host.HostProfile
import fr.spotifeur.host.HostProfileCondenser
import fr.spotifeur.host.HostProfilePrompts
import fr.spotifeur.host.HostProfileStore
import fr.spotifeur.host.HostSettingsStore
import fr.spotifeur.host.LiveFailure
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** "About me": the listener pastes what their usual AI knows about them; Gemini shortens it for the host. */
@Composable
internal fun HostProfileScreen(navController: NavHostController) {
    val context = LocalContext.current
    val settingsStore = HostSettingsStore.get(context)
    val settings by settingsStore.settings.collectAsStateWithLifecycle()
    val store = HostProfileStore.get(context)
    val profile by store.profile.collectAsStateWithLifecycle()
    val hasKey by HostKeyVault.get(context).hasKey.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    var pasted by remember { mutableStateOf(profile.raw) }
    var short by remember { mutableStateOf(profile.condensed) }
    var working by remember { mutableStateOf(false) }
    LaunchedEffect(profile.condensed) { short = profile.condensed }
    val prompt = HostProfilePrompts.copyPrompt(settings.primaryLanguage)
    val copied = stringResource(R.string.host_profile_copied)
    val clipLabel = stringResource(R.string.host_profile_title)
    val reasons = mapOf(
        LiveFailure.INVALID_KEY to stringResource(R.string.host_key_invalid), LiveFailure.QUOTA to stringResource(R.string.host_key_quota),
        LiveFailure.OFFLINE to stringResource(R.string.host_key_offline),
    )
    val otherReason = stringResource(R.string.host_key_other)
    val noKey = stringResource(R.string.host_key_missing)

    fun shorten(text: String) {
        store.update { it.copy(raw = text.take(HostProfile.MAX_RAW), condensed = "", failure = null) }
        working = true
        scope.launch {
            val key = withContext(Dispatchers.IO) { HostKeyVault.get(context).read() }
            val models = listOf(settings.profileModel) + HostModels.profile
            val result = if (key == null) CondenseResult.Failed(LiveFailure.INVALID_KEY)
                else HostProfileCondenser().condense(key, text, models)
            when (result) {
                is CondenseResult.Done -> store.update { it.copy(condensed = result.profile, failure = null) }
                is CondenseResult.Failed -> store.update { it.copy(failure = result.failure) }
            }
            working = false
        }
    }

    SettingsScaffold(stringResource(R.string.host_profile_title), navController) {
        Text(stringResource(R.string.host_profile_intro), style = MaterialTheme.typography.bodyMedium,
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp))
        Text(stringResource(R.string.host_profile_step_copy), style = MaterialTheme.typography.titleSmall,
            color = MaterialTheme.colorScheme.primary, modifier = Modifier.padding(start = 8.dp, top = 8.dp))
        Surface(color = MaterialTheme.colorScheme.surfaceContainer, shape = RoundedCornerShape(16.dp), modifier = Modifier.fillMaxWidth()) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                SelectionContainer { Text(prompt, style = MaterialTheme.typography.bodySmall) }
                FilledTonalButton(onClick = {
                    context.getSystemService(ClipboardManager::class.java)
                        ?.setPrimaryClip(ClipData.newPlainText(clipLabel, prompt))
                    Toast.makeText(context, copied, Toast.LENGTH_SHORT).show()
                }) {
                    Icon(Icons.Rounded.ContentCopy, null, Modifier.padding(end = 8.dp))
                    Text(stringResource(R.string.host_profile_copy))
                }
            }
        }
        Text(stringResource(R.string.host_profile_step_paste), style = MaterialTheme.typography.titleSmall,
            color = MaterialTheme.colorScheme.primary, modifier = Modifier.padding(start = 8.dp, top = 8.dp))
        OutlinedTextField(pasted, { pasted = it.take(HostProfile.MAX_RAW) }, Modifier.fillMaxWidth(), minLines = 5, maxLines = 12,
            label = { Text(stringResource(R.string.host_profile_paste_hint)) },
            supportingText = { Text(stringResource(R.string.host_profile_count, pasted.length, HostProfile.MAX_RAW)) })
        Button(onClick = { shorten(pasted) }, enabled = hasKey && pasted.isNotBlank() && !working, modifier = Modifier.fillMaxWidth()) {
            Text(stringResource(if (working) R.string.host_profile_working else R.string.host_profile_save))
        }
        if (!hasKey) Text(noKey, style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(horizontal = 8.dp))
        profile.failure?.let { failure ->
            Text(stringResource(R.string.host_profile_failed, reasons[failure] ?: otherReason), style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error, modifier = Modifier.padding(horizontal = 8.dp))
        }
        if (profile.usingFallback && !working) Text(stringResource(R.string.host_profile_fallback), style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(horizontal = 8.dp))
        if (profile.condensed.isNotBlank()) {
            SettingsSection(stringResource(R.string.host_profile_short_title), icon = {}) {
                OutlinedTextField(short, { short = it.take(HostProfile.MAX_CONDENSED) }, Modifier.fillMaxWidth(), minLines = 4, maxLines = 14,
                    label = { Text(stringResource(R.string.host_profile_short_hint)) })
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilledTonalButton(onClick = { store.update { it.copy(condensed = short.trim()) } },
                        enabled = short.trim() != profile.condensed && short.isNotBlank()) { Text(stringResource(R.string.host_profile_save_edits)) }
                    OutlinedButton(onClick = { shorten(profile.raw) }, enabled = hasKey && profile.raw.isNotBlank() && !working) {
                        Text(stringResource(R.string.host_profile_shorten_again))
                    }
                }
            }
        }
        ThemeSelectorItem(stringResource(R.string.host_profile_model), "",
            HostModels.profile.associateWith { it }, settings.profileModel, { id -> settingsStore.update { it.copy(profileModel = id) } },
            leadingIcon = { Icon(Icons.Rounded.Psychology, null, tint = MaterialTheme.colorScheme.secondary) })
        Text(stringResource(R.string.host_profile_private), style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(8.dp))
        if (profile != HostProfile()) OutlinedButton(onClick = { store.delete(); pasted = ""; short = "" }, modifier = Modifier.fillMaxWidth()) {
            Text(stringResource(R.string.host_profile_delete))
        }
    }
}
