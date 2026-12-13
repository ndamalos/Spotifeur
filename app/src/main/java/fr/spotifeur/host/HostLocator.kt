package fr.spotifeur.host

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.location.Address
import android.location.Geocoder
import android.location.Location
import android.location.LocationManager
import android.os.Build
import androidx.core.content.ContextCompat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.IOException
import java.util.Locale
import kotlin.coroutines.resume
import kotlin.math.roundToInt

/**
 * One coarse location fix, taken only while the app is on screen and only when the listener turned
 * the weather on and allowed approximate location. The fix becomes a town name on the device and
 * coordinates rounded to about 10 km; nothing else is kept.
 */
object HostLocator {
    private const val FIX_TIMEOUT_MS = 10_000L
    private const val GEOCODE_TIMEOUT_MS = 6_000L

    fun hasPermission(context: Context): Boolean =
        ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED

    /** A new place from the phone's location, saved for the host; null when no fix came. */
    suspend fun locate(context: Context): HostPlace? {
        if (!hasPermission(context)) return null
        val fix = withTimeoutOrNull(FIX_TIMEOUT_MS) { currentFix(context) } ?: lastKnown(context) ?: return null
        // The system geocoder first; phones without one (or when it fails) ask BigDataCloud's free client endpoint.
        val name = withTimeoutOrNull(GEOCODE_TIMEOUT_MS) { townName(context, fix.latitude, fix.longitude) }
            ?: HostWeatherSource.reverse(fix.latitude, fix.longitude).orEmpty()
        return HostPlace(name, fix.latitude, fix.longitude, System.currentTimeMillis()).also {
            HostPlaceStore.get(context).save(it, fromDevice = true)
        }
    }

    /** Called when the app comes to the front: with "Use my location" on, a place older than a few hours is taken again. */
    suspend fun refreshIfStale(context: Context) {
        val settings = HostSettingsStore.get(context).settings.value
        if (!settings.enabled || !settings.weatherEnabled || !settings.weatherUseLocation || !hasPermission(context)) return
        val place = HostPlaceStore.get(context).device()
        if (place != null && System.currentTimeMillis() - place.savedAt < HostPlaceStore.PLACE_TTL_MS) return
        runCatching { locate(context) }
    }

    @SuppressLint("MissingPermission")
    private suspend fun currentFix(context: Context): Location? {
        val manager = context.getSystemService(LocationManager::class.java) ?: return null
        val provider = listOf(LocationManager.NETWORK_PROVIDER, LocationManager.GPS_PROVIDER)
            .firstOrNull { runCatching { manager.isProviderEnabled(it) }.getOrDefault(false) } ?: return null
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return null
        return suspendCancellableCoroutine { continuation ->
            val cancel = android.os.CancellationSignal()
            continuation.invokeOnCancellation { cancel.cancel() }
            try {
                manager.getCurrentLocation(provider, cancel, ContextCompat.getMainExecutor(context)) { location ->
                    if (continuation.isActive) continuation.resume(location)
                }
            } catch (_: Exception) { if (continuation.isActive) continuation.resume(null) }
        }
    }

    @SuppressLint("MissingPermission")
    private fun lastKnown(context: Context): Location? {
        val manager = context.getSystemService(LocationManager::class.java) ?: return null
        return listOf(LocationManager.NETWORK_PROVIDER, LocationManager.PASSIVE_PROVIDER, LocationManager.GPS_PROVIDER)
            .mapNotNull { runCatching { manager.getLastKnownLocation(it) }.getOrNull() }
            .maxByOrNull { it.time }
    }

    /** The town for a point, from the system geocoder, asked about a point rounded to about 1 km. */
    private suspend fun townName(context: Context, latitude: Double, longitude: Double): String? {
        if (!Geocoder.isPresent()) return null
        val geocoder = Geocoder(context, Locale.getDefault())
        val lat = (latitude * 100).roundToInt() / 100.0
        val lon = (longitude * 100).roundToInt() / 100.0
        val address: Address? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            suspendCancellableCoroutine { continuation ->
                geocoder.getFromLocation(lat, lon, 1, object : Geocoder.GeocodeListener {
                    override fun onGeocode(addresses: MutableList<Address>) { if (continuation.isActive) continuation.resume(addresses.firstOrNull()) }
                    override fun onError(errorMessage: String?) { if (continuation.isActive) continuation.resume(null) }
                })
            }
        } else withContext(Dispatchers.IO) {
            try {
                @Suppress("DEPRECATION")
                geocoder.getFromLocation(lat, lon, 1)?.firstOrNull()
            } catch (_: IOException) { null } catch (_: IllegalArgumentException) { null }
        }
        return address?.let { it.locality ?: it.subAdminArea ?: it.adminArea }?.let(WeatherFacts::clean)?.takeIf { it.isNotBlank() }
    }
}
