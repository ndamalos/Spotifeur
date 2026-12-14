package fr.spotifeur.host

import android.content.Context
import androidx.core.content.edit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONException
import org.json.JSONObject
import java.io.IOException
import java.util.Locale
import java.util.concurrent.TimeUnit
import kotlin.math.roundToInt

/** Where the weather is for: a place name the host may say, and coordinates rounded to about 10 km. */
data class HostPlace(val name: String, val latitude: Double, val longitude: Double, val savedAt: Long) {
    companion object {
        /** One decimal: about 11 km, enough for the weather and no closer to the listener. */
        fun rounded(value: Double): Double = (value * 10).roundToInt() / 10.0
    }
}

/** The weather now and for the next hours, as Open-Meteo gives it. */
data class WeatherNow(
    val temperature: Double,
    val feelsLike: Double,
    /** WMO weather code. */
    val code: Int,
    val windKmh: Double,
    val isDay: Boolean,
    /** Highest chance of rain over the next three hours, in percent; null when unknown. */
    val rainChance: Int?,
    /** Local "HH:mm"; null when unknown. */
    val sunset: String?,
    val high: Double?,
    val low: Double?,
    val fahrenheit: Boolean,
)

/** What the outside is good for. The host turns it into a line like "nice day for a run". */
enum class Outdoors { PLEASANT, WET, HOT, FREEZING, WINDY, DARK, PLAIN }

/**
 * Open-Meteo: free, no key, CC BY 4.0, for non-commercial use (https://open-meteo.com/en/terms).
 * Only rounded coordinates are sent; the place name never leaves the device except in the host's prompt.
 */
object OpenMeteo {
    private const val FORECAST = "https://api.open-meteo.com/v1/forecast"
    private const val GEOCODING = "https://geocoding-api.open-meteo.com/v1/search"

    fun forecastUrl(latitude: Double, longitude: Double, fahrenheit: Boolean): HttpUrl = FORECAST.toHttpUrl().newBuilder()
        .addQueryParameter("latitude", HostPlace.rounded(latitude).toString())
        .addQueryParameter("longitude", HostPlace.rounded(longitude).toString())
        .addQueryParameter("current", "temperature_2m,apparent_temperature,weather_code,wind_speed_10m,is_day")
        .addQueryParameter("hourly", "precipitation_probability")
        .addQueryParameter("forecast_hours", "3")
        .addQueryParameter("daily", "sunset,temperature_2m_max,temperature_2m_min")
        .addQueryParameter("forecast_days", "1")
        .addQueryParameter("timezone", "auto")
        .apply { if (fahrenheit) addQueryParameter("temperature_unit", "fahrenheit") }
        .build()

    fun searchUrl(name: String, language: String): HttpUrl = GEOCODING.toHttpUrl().newBuilder()
        .addQueryParameter("name", name.trim().take(80))
        .addQueryParameter("count", "1")
        .addQueryParameter("language", language)
        .addQueryParameter("format", "json")
        .build()

    /**
     * BigDataCloud's free reverse geocoding for client apps (no key), asked about the rounded point:
     * used only when the phone has no working system geocoder.
     */
    fun reverseUrl(latitude: Double, longitude: Double, language: String): HttpUrl =
        "https://api.bigdatacloud.net/data/reverse-geocode-client".toHttpUrl().newBuilder()
            .addQueryParameter("latitude", HostPlace.rounded(latitude).toString())
            .addQueryParameter("longitude", HostPlace.rounded(longitude).toString())
            .addQueryParameter("localityLanguage", language)
            .build()

    /** The town of a reverse lookup: the city, else the locality; null when neither is given. */
    fun parseReverse(body: String): String? = try {
        val json = JSONObject(body)
        listOf("city", "locality").map { json.optString(it) }.firstOrNull { it.isNotBlank() }?.let(WeatherFacts::clean)?.takeIf { it.isNotBlank() }
    } catch (_: JSONException) { null }

    /** Null when the answer lacks the current conditions. */
    fun parseForecast(body: String, fahrenheit: Boolean): WeatherNow? = try {
        val json = JSONObject(body)
        val current = json.getJSONObject("current")
        val hourly = json.optJSONObject("hourly")?.optJSONArray("precipitation_probability")
        val daily = json.optJSONObject("daily")
        fun dailyFirst(name: String): Double? = daily?.optJSONArray(name)?.takeIf { it.length() > 0 && !it.isNull(0) }?.optDouble(0)
        WeatherNow(
            temperature = current.getDouble("temperature_2m"),
            feelsLike = current.optDouble("apparent_temperature", current.getDouble("temperature_2m")),
            code = current.getInt("weather_code"),
            windKmh = current.optDouble("wind_speed_10m", 0.0),
            isDay = current.optInt("is_day", 1) == 1,
            rainChance = hourly?.let { array -> (0 until array.length()).filterNot(array::isNull).maxOfOrNull { array.optInt(it) } },
            sunset = daily?.optJSONArray("sunset")?.optString(0)?.substringAfter('T', "")?.takeIf { it.length == 5 },
            high = dailyFirst("temperature_2m_max"),
            low = dailyFirst("temperature_2m_min"),
            fahrenheit = fahrenheit,
        )
    } catch (_: JSONException) { null }

    /** The first match of a typed city, named as "City, Country"; null when nothing matches. */
    fun parseSearch(body: String, now: Long): HostPlace? = try {
        JSONObject(body).optJSONArray("results")?.optJSONObject(0)?.let { result ->
            val name = result.getString("name")
            val country = result.optString("country").takeIf { it.isNotBlank() && it != name }
            HostPlace(listOfNotNull(name, country).joinToString(", "), result.getDouble("latitude"), result.getDouble("longitude"), now)
        }
    } catch (_: JSONException) { null }
}

/**
 * Turns the weather into one clean line of facts for the prompt: words, no symbols, no links.
 * Pure, so it is unit-tested.
 */
object WeatherFacts {
    fun sky(code: Int): String = when (code) {
        0 -> "clear sky"
        1 -> "mostly clear"
        2 -> "partly cloudy"
        3 -> "overcast"
        45, 48 -> "fog"
        51, 53, 55, 56, 57 -> "drizzle"
        61, 63, 66, 80, 81 -> "rain"
        65, 67, 82 -> "heavy rain"
        71, 73, 75, 77, 85, 86 -> "snow"
        95, 96, 99 -> "thunderstorms"
        else -> "changeable"
    }

    private fun wet(code: Int) = code in 51..99

    fun outdoors(weather: WeatherNow): Outdoors {
        val celsius = if (weather.fahrenheit) (weather.feelsLike - 32) * 5 / 9 else weather.feelsLike
        return when {
            wet(weather.code) || (weather.rainChance ?: 0) >= 60 -> Outdoors.WET
            celsius >= 32 -> Outdoors.HOT
            celsius <= 0 -> Outdoors.FREEZING
            weather.windKmh >= 40 -> Outdoors.WINDY
            !weather.isDay -> Outdoors.DARK
            celsius in 8.0..26.0 && weather.windKmh < 30 -> Outdoors.PLEASANT
            else -> Outdoors.PLAIN
        }
    }

    private fun verdict(outdoors: Outdoors): String? = when (outdoors) {
        Outdoors.PLEASANT -> "Good weather to be outside right now: a nice time for a run or a walk."
        Outdoors.WET -> "Wet outside: an indoor kind of day, or take a jacket."
        Outdoors.HOT -> "Very hot outside: easy does it, drink water, shade is your friend."
        Outdoors.FREEZING -> "Freezing outside: wrap up warm."
        Outdoors.WINDY -> "Strong wind outside."
        Outdoors.DARK -> "It is dark outside."
        Outdoors.PLAIN -> null
    }

    private fun degrees(value: Double, fahrenheit: Boolean) =
        "${value.roundToInt()} degrees${if (fahrenheit) " Fahrenheit" else ""}"

    private fun wind(kmh: Double): String = when {
        kmh < 6 -> "no wind"
        kmh < 20 -> "a light breeze"
        kmh < 40 -> "a fresh wind"
        else -> "strong wind"
    }

    /** One line, for example "Weather in Athens now: 16 degrees, clear sky, a light breeze. ..." */
    fun line(place: String?, weather: WeatherNow): String = buildString {
        append("Weather").append(place?.takeIf { it.isNotBlank() }?.let { " in ${clean(it)}" }.orEmpty()).append(" now: ")
        append(degrees(weather.temperature, weather.fahrenheit))
        if ((weather.feelsLike - weather.temperature).let { it >= 3 || it <= -3 }) append(" (feels like ${degrees(weather.feelsLike, weather.fahrenheit).substringBefore(" Fahrenheit")})")
        append(", ").append(sky(weather.code)).append(", ").append(wind(weather.windKmh)).append(". ")
        if (weather.high != null && weather.low != null) append("Today between ${weather.low.roundToInt()} and ${weather.high.roundToInt()}. ")
        weather.rainChance?.let { chance ->
            if (!wet(weather.code)) append(if (chance >= 50) "Rain likely in the next three hours. " else if (chance < 20) "Dry for the next three hours. " else "")
        }
        if (weather.isDay) weather.sunset?.let { append("Sunset at $it. ") }
        verdict(outdoors(weather))?.let(::append)
    }.trim()

    /** A place name as the host may say it: letters, spaces and a few separators, nothing that reads as a link. */
    fun clean(name: String): String = name.replace(Regex("<[^>]*>"), " ").replace(Regex("(?i)(https?://|www\\.)\\S*"), " ").replace(Regex("[^\\p{L}\\p{M}\\p{N} ,.'-]"), " ").replace(Regex("\\s+"), " ").trim().take(60)
}

/** Which modes may hear the weather. Gym and Study stay on the music; custom modes may. */
object HostFeeds {
    private val noWeather = setOf("gym", "study")
    fun weatherAllowed(modeId: String): Boolean = modeId !in noWeather

    /** The weather comes back at most this often, unless a run is starting. */
    const val WEATHER_EVERY_MS = 45 * 60_000L

    fun weatherDue(lastOfferedAt: Long, now: Long, runStarting: Boolean): Boolean =
        runStarting || lastOfferedAt == 0L || now - lastOfferedAt >= WEATHER_EVERY_MS
}

/**
 * The places and the last weather, kept on the device: the town the listener typed, and the place
 * from the phone's approximate location when "Use my location" is on. The screens set them; the
 * playback service only reads them and asks Open-Meteo, so it never needs location in the background.
 */
class HostPlaceStore private constructor(context: Context) {
    private val preferences = context.applicationContext.getSharedPreferences("radio_host_place", Context.MODE_PRIVATE)

    /** The town the listener typed. */
    fun typed(): HostPlace? = read(TYPED)

    /** The place from the phone's location. */
    fun device(): HostPlace? = read(DEVICE)

    /** The place the weather is for: the phone's location when it is used and known, else the typed town. */
    fun current(useLocation: Boolean): HostPlace? = (if (useLocation) device() else null) ?: typed()

    private fun read(slot: String): HostPlace? {
        val name = preferences.getString("$slot.name", null) ?: return null
        return HostPlace(name, preferences.getFloat("$slot.lat", 0f).toDouble(), preferences.getFloat("$slot.lon", 0f).toDouble(),
            preferences.getLong("$slot.at", 0))
    }

    /** Stores [place] rounded, as the typed town or as the device place. */
    fun save(place: HostPlace, fromDevice: Boolean) = preferences.edit {
        val slot = if (fromDevice) DEVICE else TYPED
        putString("$slot.name", WeatherFacts.clean(place.name))
        putFloat("$slot.lat", HostPlace.rounded(place.latitude).toFloat())
        putFloat("$slot.lon", HostPlace.rounded(place.longitude).toFloat())
        putLong("$slot.at", place.savedAt)
    }

    fun forget(fromDevice: Boolean) = preferences.edit {
        val slot = if (fromDevice) DEVICE else TYPED
        listOf("name", "lat", "lon", "at").forEach { remove("$slot.$it") }
    }

    /** The cached forecast, only when it is recent and for the same rounded point. */
    internal fun cachedWeather(place: HostPlace, now: Long): String? =
        preferences.getString(WEATHER, null)?.takeIf {
            now - preferences.getLong(WEATHER_AT, 0) < WEATHER_TTL_MS && preferences.getString(WEATHER_FOR, null) == key(place)
        }

    internal fun cacheWeather(place: HostPlace, body: String, now: Long) =
        preferences.edit { putString(WEATHER, body); putLong(WEATHER_AT, now); putString(WEATHER_FOR, key(place)) }

    private fun key(place: HostPlace) = "${HostPlace.rounded(place.latitude)},${HostPlace.rounded(place.longitude)}"

    companion object {
        private const val TYPED = "typed"
        private const val DEVICE = "device"
        private const val WEATHER = "weather"
        private const val WEATHER_AT = "weather_at"
        private const val WEATHER_FOR = "weather_for"
        /** Open-Meteo updates every 15 minutes; once every 45 is plenty and keeps far under its limits. */
        const val WEATHER_TTL_MS = 45 * 60_000L
        /** A device location older than this is refreshed the next time the app is visible. */
        const val PLACE_TTL_MS = 3 * 60 * 60_000L

        @Volatile private var instance: HostPlaceStore? = null
        fun get(context: Context): HostPlaceStore = instance ?: synchronized(this) {
            instance ?: HostPlaceStore(context).also { instance = it }
        }
    }
}

/** Fetches the weather for the stored place, with a cache. Every failure means "no weather fact". */
internal class HostWeatherSource(context: Context) {
    private val places = HostPlaceStore.get(context)

    /** The weather line for the current place, or null (no place, offline, slow answer). */
    suspend fun line(useLocation: Boolean, now: Long = System.currentTimeMillis()): String? = withContext(Dispatchers.IO) {
        val place = places.current(useLocation) ?: return@withContext null
        val fahrenheit = usesFahrenheit()
        val body = places.cachedWeather(place, now) ?: withTimeoutOrNull(TIMEOUT_MS) { fetch(OpenMeteo.forecastUrl(place.latitude, place.longitude, fahrenheit)) }
            ?.also { places.cacheWeather(place, it, now) } ?: return@withContext null
        OpenMeteo.parseForecast(body, fahrenheit)?.let { WeatherFacts.line(place.name, it) }
    }

    companion object {
        private const val TIMEOUT_MS = 5_000L
        private val client by lazy {
            OkHttpClient.Builder().connectTimeout(4, TimeUnit.SECONDS).readTimeout(4, TimeUnit.SECONDS).build()
        }

        fun usesFahrenheit(): Boolean = Locale.getDefault().country in setOf("US", "LR", "MM")

        /** The body of a GET, or null on any failure. */
        internal fun fetch(url: HttpUrl): String? = try {
            client.newCall(Request.Builder().url(url).header("Accept", "application/json").build()).execute().use { response ->
                if (response.isSuccessful) response.body?.string() else null
            }
        } catch (_: IOException) { null }

        /** The town near a point, from BigDataCloud; null on any failure. */
        suspend fun reverse(latitude: Double, longitude: Double): String? = withContext(Dispatchers.IO) {
            withTimeoutOrNull(TIMEOUT_MS) { fetch(OpenMeteo.reverseUrl(latitude, longitude, Locale.getDefault().language.ifBlank { "en" })) }
                ?.let(OpenMeteo::parseReverse)
        }

        /** Looks up a typed city with Open-Meteo's geocoding; null when nothing matches or offline. */
        suspend fun search(name: String, language: String): HostPlace? = withContext(Dispatchers.IO) {
            if (name.isBlank()) return@withContext null
            fetch(OpenMeteo.searchUrl(name, language))?.let { OpenMeteo.parseSearch(it, System.currentTimeMillis()) }
        }
    }
}
