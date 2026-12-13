package fr.spotifeur.presentation.screens

import android.Manifest
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.MyLocation
import androidx.compose.material.icons.rounded.Place
import androidx.compose.material.icons.rounded.WbSunny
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
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import fr.spotifeur.R
import fr.spotifeur.host.HostLocator
import fr.spotifeur.host.HostPlaceStore
import fr.spotifeur.host.HostSettings
import fr.spotifeur.host.HostSettingsStore
import fr.spotifeur.host.HostWeatherSource
import kotlinx.coroutines.launch

/**
 * The opt-in weather: a switch, then the town the listener types, then a "Use my location" switch.
 * Android's location prompt only appears when that second switch is turned on.
 */
@Composable
internal fun HostWeatherSection(settings: HostSettings) {
    val context = LocalContext.current
    val store = HostSettingsStore.get(context)
    val places = HostPlaceStore.get(context)
    val scope = rememberCoroutineScope()
    val uri = LocalUriHandler.current
    var typed by remember { mutableStateOf(places.typed()) }
    var device by remember { mutableStateOf(places.device()) }
    var message by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    var city by remember { mutableStateOf("") }
    val failed = stringResource(R.string.host_weather_locate_failed)
    val denied = stringResource(R.string.host_weather_denied)
    val notFound = stringResource(R.string.host_weather_city_not_found)
    val language = LocalConfiguration.current.locales[0].language.ifBlank { "en" }

    fun locate() {
        busy = true; message = null
        scope.launch {
            val found = runCatching { HostLocator.locate(context) }.getOrNull()
            if (found == null) message = failed else device = places.device()
            busy = false
        }
    }
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) locate() else {
            store.update { it.copy(weatherUseLocation = false) }
            message = denied
        }
    }

    SettingsSection(stringResource(R.string.host_weather_section), icon = {}) {
        SwitchSettingItem(stringResource(R.string.host_weather_title), stringResource(R.string.host_weather_subtitle),
            settings.weatherEnabled, { on -> store.update { it.copy(weatherEnabled = on) } },
            leadingIcon = { Icon(Icons.Rounded.WbSunny, null, tint = MaterialTheme.colorScheme.secondary) })
        if (settings.weatherEnabled) {
            Surface(color = MaterialTheme.colorScheme.surfaceContainer, shape = RoundedCornerShape(10.dp), modifier = Modifier.fillMaxWidth()) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(Icons.Rounded.Place, null, tint = MaterialTheme.colorScheme.secondary)
                        Text(typed?.let { stringResource(R.string.host_weather_place, it.name.ifBlank { "?" }) }
                            ?: stringResource(R.string.host_weather_no_place), Modifier.weight(1f).padding(start = 12.dp),
                            style = MaterialTheme.typography.bodyMedium)
                        if (typed != null) TextButton(onClick = { places.forget(fromDevice = false); typed = null }) {
                            Text(stringResource(R.string.host_weather_forget))
                        }
                    }
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedTextField(city, { city = it }, Modifier.weight(1f), singleLine = true,
                            label = { Text(stringResource(R.string.host_weather_city)) })
                        OutlinedButton(enabled = !busy && city.isNotBlank(), onClick = {
                            busy = true; message = null
                            scope.launch {
                                val found = HostWeatherSource.search(city, language)
                                if (found == null) message = notFound else {
                                    places.save(found, fromDevice = false)
                                    typed = places.typed(); city = ""
                                }
                                busy = false
                            }
                        }) { Text(stringResource(R.string.host_weather_city_set)) }
                    }
                }
            }
            SwitchSettingItem(stringResource(R.string.host_weather_locate),
                when {
                    busy && settings.weatherUseLocation -> stringResource(R.string.host_weather_locating)
                    settings.weatherUseLocation && device != null ->
                        stringResource(R.string.host_weather_place_device, device!!.name.ifBlank { stringResource(R.string.host_weather_place_unnamed) })
                    else -> stringResource(R.string.host_weather_locate_subtitle)
                },
                settings.weatherUseLocation, { on ->
                    store.update { it.copy(weatherUseLocation = on) }
                    message = null
                    // Android's prompt appears here, and only here.
                    if (on) { if (HostLocator.hasPermission(context)) locate() else permission.launch(Manifest.permission.ACCESS_COARSE_LOCATION) }
                    else { places.forget(fromDevice = true); device = null }
                },
                leadingIcon = { Icon(Icons.Rounded.MyLocation, null, tint = MaterialTheme.colorScheme.secondary) })
            message?.let { Text(it, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.error,
                modifier = Modifier.padding(horizontal = 8.dp)) }
            Text(stringResource(R.string.host_weather_privacy), style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(horizontal = 8.dp))
            TextButton(onClick = { uri.openUri("https://open-meteo.com/") }) { Text(stringResource(R.string.host_weather_credit)) }
        }
    }
}
