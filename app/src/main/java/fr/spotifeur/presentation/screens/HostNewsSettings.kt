package fr.spotifeur.presentation.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Newspaper
import androidx.compose.material.icons.rounded.RssFeed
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
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import fr.spotifeur.R
import fr.spotifeur.host.HostNewsSource
import fr.spotifeur.host.HostSettings
import fr.spotifeur.host.HostSettingsStore
import fr.spotifeur.host.NewsRules
import kotlinx.coroutines.launch

/** The opt-in news: a switch and the listener's own feeds, each checked before it is added. */
@Composable
internal fun HostNewsSection(settings: HostSettings) {
    val store = HostSettingsStore.get(LocalContext.current)
    val scope = rememberCoroutineScope()
    var draft by remember { mutableStateOf("") }
    var message by remember { mutableStateOf<String?>(null) }
    var checking by remember { mutableStateOf(false) }
    val invalid = stringResource(R.string.host_news_invalid)
    val full = stringResource(R.string.host_news_full, NewsRules.MAX_FEEDS)
    val addedFormat = stringResource(R.string.host_news_added, "%s")

    SettingsSection(stringResource(R.string.host_news_section), icon = {}) {
        SwitchSettingItem(stringResource(R.string.host_news_title), stringResource(R.string.host_news_subtitle),
            settings.newsEnabled, { on -> store.update { it.copy(newsEnabled = on) } },
            leadingIcon = { Icon(Icons.Rounded.Newspaper, null, tint = MaterialTheme.colorScheme.secondary) })
        if (settings.newsEnabled) {
            Surface(color = MaterialTheme.colorScheme.surfaceContainer, shape = RoundedCornerShape(10.dp), modifier = Modifier.fillMaxWidth()) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (settings.newsFeeds.isEmpty()) Text(stringResource(R.string.host_news_none), style = MaterialTheme.typography.bodyMedium)
                    settings.newsFeeds.forEach { feed ->
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Icon(Icons.Rounded.RssFeed, null, tint = MaterialTheme.colorScheme.secondary)
                            Text(feed, Modifier.weight(1f).padding(start = 12.dp), style = MaterialTheme.typography.bodySmall,
                                maxLines = 2, overflow = TextOverflow.Ellipsis)
                            TextButton(onClick = { store.update { s -> s.copy(newsFeeds = s.newsFeeds - feed) } }) {
                                Text(stringResource(R.string.host_news_remove))
                            }
                        }
                    }
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedTextField(draft, { draft = it }, Modifier.weight(1f), singleLine = true,
                            label = { Text(stringResource(R.string.host_news_field)) },
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri))
                        OutlinedButton(enabled = !checking && draft.isNotBlank(), onClick = {
                            val url = NewsRules.normalizeUrl(draft)
                            when {
                                url == null -> message = invalid
                                settings.newsFeeds.size >= NewsRules.MAX_FEEDS -> message = full
                                else -> {
                                    checking = true; message = null
                                    scope.launch {
                                        val name = HostNewsSource.probe(url)
                                        if (name == null) message = invalid else {
                                            store.update { s -> s.copy(newsFeeds = (s.newsFeeds + url).distinct().take(NewsRules.MAX_FEEDS)) }
                                            message = addedFormat.replace("%s", name); draft = ""
                                        }
                                        checking = false
                                    }
                                }
                            }
                        }) { Text(stringResource(if (checking) R.string.host_news_checking else R.string.host_news_add)) }
                    }
                    message?.let { Text(it, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.primary) }
                    Text(stringResource(R.string.host_news_privacy), style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
    }
}
