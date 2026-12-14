package fr.spotifeur.host

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class HostWeatherTest {
    /** A real Open-Meteo answer (Paris, an overcast December evening), trimmed to the fields asked for. */
    private val forecast = """{"latitude":48.9,"longitude":2.3,"timezone":"Europe/Paris",
        "current":{"time":"2026-12-13T21:00","interval":900,"temperature_2m":9.4,"apparent_temperature":7.1,"weather_code":3,"wind_speed_10m":7.6,"is_day":0},
        "hourly":{"time":["2026-12-13T21:00","2026-12-13T22:00","2026-12-13T23:00"],"precipitation_probability":[0,0,0]},
        "daily":{"time":["2026-12-13"],"sunset":["2026-12-13T16:53"],"temperature_2m_max":[12.4],"temperature_2m_min":[8.7]}}"""

    private fun weather(temperature: Double = 16.0, code: Int = 0, wind: Double = 8.0, day: Boolean = true, rain: Int? = 0) =
        WeatherNow(temperature, temperature, code, wind, day, rain, "17:10", 18.0, 9.0, fahrenheit = false)

    @Test fun parsesTheForecast() {
        val now = OpenMeteo.parseForecast(forecast, fahrenheit = false)!!
        assertEquals(9.4, now.temperature, 0.001)
        assertEquals(3, now.code)
        assertFalse(now.isDay)
        assertEquals(0, now.rainChance)
        assertEquals("16:53", now.sunset)
        assertEquals(12.4, now.high!!, 0.001)
        assertNull(OpenMeteo.parseForecast("{}", false))
        assertNull(OpenMeteo.parseForecast("not json", false))
    }

    @Test fun onlyRoundedCoordinatesLeaveTheDevice() {
        val url = OpenMeteo.forecastUrl(37.98376, 23.72784, fahrenheit = false)
        assertEquals("38.0", url.queryParameter("latitude"))
        assertEquals("23.7", url.queryParameter("longitude"))
        assertNull(url.queryParameter("temperature_unit"))
        assertEquals("fahrenheit", OpenMeteo.forecastUrl(40.71, -74.0, fahrenheit = true).queryParameter("temperature_unit"))
        assertEquals("api.open-meteo.com", url.host)
    }

    @Test fun findsATypedTown() {
        val body = """{"results":[{"name":"Athens","latitude":37.98376,"longitude":23.72784,"country":"Greece"}]}"""
        val place = OpenMeteo.parseSearch(body, 5)!!
        assertEquals("Athens, Greece", place.name)
        assertNull(OpenMeteo.parseSearch("""{"generationtime_ms":0.1}""", 5))
        assertEquals("Athens", OpenMeteo.searchUrl("  Athens ", "el").queryParameter("name"))
    }

    @Test fun reverseLookupSendsTheRoundedPointAndReadsTheCity() {
        val url = OpenMeteo.reverseUrl(37.98376, 23.72784, "en")
        assertEquals("38.0", url.queryParameter("latitude"))
        assertEquals("23.7", url.queryParameter("longitude"))
        assertEquals("Athens", OpenMeteo.parseReverse("""{"city":"Athens","locality":"4th District of Peristeri","countryName":"Greece"}"""))
        assertEquals("Kifisia", OpenMeteo.parseReverse("""{"city":"","locality":"Kifisia"}"""))
        assertNull(OpenMeteo.parseReverse("""{"city":""}"""))
    }

    @Test fun aMildDryDayIsANiceDayForARun() {
        assertEquals(Outdoors.PLEASANT, WeatherFacts.outdoors(weather()))
        val line = WeatherFacts.line("Athens", weather())
        assertTrue(line, line.startsWith("Weather in Athens now: 16 degrees, clear sky, a light breeze."))
        assertTrue(line, "a nice time for a run or a walk" in line)
        assertTrue(line, "Sunset at 17:10" in line)
    }

    @Test fun otherWeatherGetsAnHonestVerdict() {
        assertEquals(Outdoors.WET, WeatherFacts.outdoors(weather(code = 61)))
        assertEquals(Outdoors.WET, WeatherFacts.outdoors(weather(rain = 70)))
        assertEquals(Outdoors.HOT, WeatherFacts.outdoors(weather(temperature = 35.0)))
        assertEquals(Outdoors.FREEZING, WeatherFacts.outdoors(weather(temperature = -2.0)))
        assertEquals(Outdoors.WINDY, WeatherFacts.outdoors(weather(wind = 55.0)))
        assertEquals(Outdoors.DARK, WeatherFacts.outdoors(weather(day = false)))
        // Fahrenheit is compared in Celsius: 61 °F is mild.
        assertEquals(Outdoors.PLEASANT, WeatherFacts.outdoors(weather(temperature = 61.0).copy(fahrenheit = true)))
        assertTrue("Rain likely" in WeatherFacts.line(null, weather(rain = 55)))
        assertFalse("Sunset" in WeatherFacts.line(null, weather(day = false)))
    }

    @Test fun theFactIsCleanWords() {
        val parsed = OpenMeteo.parseForecast(forecast, false)!!
        val line = WeatherFacts.line("Saint-Denis <a href=\"https://x.io\">", parsed)
        for (bad in listOf("°", "http", "www", "<", ">", "\"", "/", "%")) assertFalse("$bad in $line", bad in line)
        assertTrue(line, line.startsWith("Weather in Saint-Denis now: 9 degrees"))
        assertEquals("Αθήνα", WeatherFacts.clean("Αθήνα"))
    }

    @Test fun weatherStaysOutOfGymAndStudyAndDoesNotRepeat() {
        assertFalse(HostFeeds.weatherAllowed("gym"))
        assertFalse(HostFeeds.weatherAllowed("study"))
        assertTrue(HostFeeds.weatherAllowed("running"))
        assertTrue(HostFeeds.weatherAllowed("custom"))
        val hour = 60 * 60_000L
        assertTrue(HostFeeds.weatherDue(0, hour, runStarting = false))
        assertFalse(HostFeeds.weatherDue(hour, hour + 10 * 60_000L, runStarting = false))
        assertTrue(HostFeeds.weatherDue(hour, hour + 10 * 60_000L, runStarting = true))
        assertTrue(HostFeeds.weatherDue(hour, hour + HostFeeds.WEATHER_EVERY_MS, runStarting = false))
    }

    @Test fun thePromptCarriesTheFactOnlyWhenGiven() {
        val base = BreakContext(HostTrack("A", "B"), HostTrack("C", "D"), "18:00", "evening", overIntro = false)
        assertFalse("Facts you may use" in HostPrompt.userTurn(base))
        val line = WeatherFacts.line("Athens", weather())
        val turn = HostPrompt.userTurn(base.copy(facts = listOf(line)))
        assertTrue(turn, "Facts you may use" in turn && line in turn)
    }

    @Test fun theSettingIsOffByDefaultAndSurvivesSaving() {
        assertFalse(HostSettings().weatherEnabled)
        assertFalse(HostSettings.fromJson(JSONObject()).weatherEnabled)
        assertTrue(HostSettings.fromJson(HostSettings(weatherEnabled = true).toJson()).weatherEnabled)
        // Location is a second opt-in, off by default: the typed town is used until it is turned on.
        assertFalse(HostSettings(weatherEnabled = true).weatherUseLocation)
        assertTrue(HostSettings.fromJson(HostSettings(weatherUseLocation = true).toJson()).weatherUseLocation)
        assertNotNull(HostPlace.rounded(37.98376).takeIf { it == 38.0 })
    }
}
