package fr.spotifeur.host

import fr.spotifeur.data.HistoryEntry
import fr.spotifeur.data.Music
import fr.spotifeur.data.MusicKind
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.time.Instant
import java.time.LocalTime
import java.time.ZoneId

class RadioHostTest {
    private val gym = defaultMode("gym")!!
    private val study = defaultMode("study")!!
    private val now = 1_800_000_000_000L

    @Test fun breakComesEveryNSongsAndNeverTwiceInARow() {
        var state = BreakState(modeId = "gym")
        val decisions = (1..9).map {
            val due = BreakScheduler.isDue(gym, state, now)
            state = BreakScheduler.afterTransition(gym, state, due, now)
            due
        }
        // Every 4 songs: the 4th and 8th changes.
        assertEquals(listOf(false, false, false, true, false, false, false, true, false), decisions)
        val forced = BreakState(modeId = "gym", previousTransitionHadBreak = true, forceNext = true)
        assertTrue("Talk after this song overrides the spacing", BreakScheduler.isDue(gym, forced, now))
        assertFalse(BreakScheduler.isDue(gym, BreakState(modeId = "gym", songsSinceBreak = 9, previousTransitionHadBreak = true), now))
    }

    @Test fun quietTimeAndNewModes() {
        assertFalse(BreakScheduler.isDue(gym, BreakState(modeId = "gym", forceNext = true, quietUntil = now + 1), now))
        assertTrue("A new mode opens with a break", BreakScheduler.isDue(gym, BreakState(modeId = "work"), now))
        val switched = BreakScheduler.afterTransition(gym, BreakState(modeId = "work", songsSinceBreak = 3, lastBreakAt = now - 1), false, now)
        assertEquals(0, switched.songsSinceBreak)
        assertEquals(0L, switched.lastBreakAt)
    }

    @Test fun studyIsAlmostSilent() {
        assertTrue("Once when the mode starts", BreakScheduler.isDue(study, BreakState(modeId = "gym"), now))
        val after = BreakScheduler.afterTransition(study, BreakState(modeId = "gym"), true, now)
        val next = BreakScheduler.afterTransition(study, after, false, now + 60_000)
        assertFalse(BreakScheduler.isDue(study, next.copy(songsSinceBreak = 12), now + 44 * 60_000))
        assertTrue(BreakScheduler.isDue(study, next, now + 45 * 60_000))
    }

    @Test fun secondaryLanguageSwitchesAboutOneBreakInThree() {
        val settings = HostSettings(primaryLanguage = "el-GR", secondaryLanguage = "en-US")
        assertEquals(listOf("el-GR", "el-GR", "en-US", "el-GR", "el-GR", "en-US"), (0..5).map { BreakScheduler.languageFor(settings, it) })
        assertEquals("el-GR", BreakScheduler.languageFor(settings.copy(secondaryStyle = SecondaryStyle.MIX), 2))
        assertEquals("el-GR", BreakScheduler.languageFor(settings.copy(secondaryLanguage = null), 2))
    }

    @Test fun languageRuleIsExplicit() {
        val greek = HostSettings(primaryLanguage = "el-GR")
        assertEquals("RESPOND IN Greek. Speak only Greek.", HostPrompt.languageRule(greek, "el-GR"))
        val mixed = greek.copy(secondaryLanguage = "en-US", secondaryStyle = SecondaryStyle.MIX)
        assertTrue(HostPrompt.languageRule(mixed, "el-GR").startsWith("RESPOND IN Greek, mixing in some English"))
    }

    @Test fun promptCarriesModeEnergyNamesAndMemory() {
        val settings = HostSettings()
        val system = HostPrompt.systemInstruction(settings, gym, "el-GR", "- Often listens to Muse")
        assertTrue(system.contains("exactly as written"))
        assertTrue(system.contains(gym.personality))
        assertTrue(system.contains("Energy: high"))
        assertTrue(system.contains("never read out web addresses", ignoreCase = true))
        assertTrue(system.endsWith("- Often listens to Muse"))
        assertFalse(HostPrompt.systemInstruction(settings, gym, "el-GR", "").contains("What you know"))
        val turn = HostPrompt.userTurn(BreakContext(HostTrack("Uprising", "Muse"), HostTrack("Ζάλη", "Μίλτος Πασχαλίδης", "Αφανείς"),
            "07:30", HostPrompt.partOfDay(7), overIntro = false))
        assertTrue(turn.startsWith("It is 07:30 (morning). The song that just played: \"Uprising\" by Muse. " +
            "Up next: \"Ζάλη\" by Μίλτος Πασχαλίδης (album \"Αφανείς\")."))
        assertTrue(turn.endsWith("A short break: at most 26 words, then stop. Go."))
        assertTrue(HostPrompt.userTurn(BreakContext(null, HostTrack("A", ""), "23:00", "night", overIntro = true))
            .contains("over the intro of: \"A\" by an unknown artist"))
    }

    @Test fun quotaResetsAtMidnightPacificInLocalTime() {
        // 2026-12-13 10:00 UTC is 02:00 in Los Angeles (PST, UTC-8): reset at 08:00 UTC, 10:00 in Athens.
        val instant = Instant.parse("2026-12-13T10:00:00Z")
        assertEquals(Instant.parse("2026-12-14T08:00:00Z"), HostQuota.resetAfter(instant))
        assertEquals(LocalTime.of(10, 0), HostQuota.resetLocalTime(instant, ZoneId.of("Europe/Athens")))
        // Summer time (PDT, UTC-7).
        assertEquals(Instant.parse("2026-07-02T07:00:00Z"), HostQuota.resetAfter(Instant.parse("2026-07-01T20:00:00Z")))
    }

    @Test fun failuresAreClassifiedFromCloseReasons() {
        assertEquals(LiveFailure.QUOTA, GeminiLive.classify(1011, "RESOURCE_EXHAUSTED: You exceeded your current quota", null))
        assertEquals(LiveFailure.INVALID_KEY, GeminiLive.classify(1008, "API key not valid. Please pass a valid API key.", null))
        assertEquals(LiveFailure.MODEL_NOT_FOUND, GeminiLive.classify(1008, "models/gemini-9-live is not found for API version v1beta", null))
        assertEquals(LiveFailure.QUOTA, GeminiLive.classify(null, null, 429))
        assertEquals(LiveFailure.INVALID_KEY, GeminiLive.classify(null, "Forbidden", 403))
        assertEquals(LiveFailure.OTHER, GeminiLive.classify(1011, "Internal error", null))
    }

    @Test fun setupMessageHasVoiceLanguageAndNoKey() {
        val setup = JSONObject(GeminiLive.setupMessage(LiveRequest("gemini-3.8-live", "Alnilam", "el-GR", "system", "turn"))).getJSONObject("setup")
        assertEquals("models/gemini-3.8-live", setup.getString("model"))
        val speech = setup.getJSONObject("generationConfig").getJSONObject("speechConfig")
        assertEquals("Alnilam", speech.getJSONObject("voiceConfig").getJSONObject("prebuiltVoiceConfig").getString("voiceName"))
        assertEquals("el-GR", speech.getString("languageCode"))
        assertEquals("AUDIO", setup.getJSONObject("generationConfig").getJSONArray("responseModalities").getString(0))
        val mixed = JSONObject(GeminiLive.setupMessage(LiveRequest("m", "Puck", null, "s", "t"))).getJSONObject("setup")
        assertFalse(mixed.getJSONObject("generationConfig").getJSONObject("speechConfig").has("languageCode"))
        val turn = JSONObject(GeminiLive.turnMessage("hello")).getJSONObject("clientContent")
        assertTrue(turn.getBoolean("turnComplete"))
    }

    @Test fun settingsSurviveARoundTripAndBadInput() {
        val custom = HostSettings(enabled = true, model = HostModels.NEWER, primaryLanguage = "en-US", secondaryLanguage = "el-GR",
            secondaryStyle = SecondaryStyle.MIX, betweenSongs = false, overIntro = true, profileModel = HostModels.PROFILE_FALLBACK, activeMode = "cooking", memoryPaused = true, noticeAccepted = true)
            .withMode(gym.copy(voice = "Fenrir", everySongs = 2, personality = "Loud"))
        assertEquals(custom, HostSettings.fromJson(JSONObject(custom.toJson().toString())))
        val broken = HostSettings.fromJson(JSONObject("""{"primaryLanguage":"xx","secondaryLanguage":"el-GR","activeMode":"nope",
            "modes":[{"id":"gym","voice":"Nobody","everySongs":99}],"timing":"later"}"""))
        assertEquals("el-GR", broken.primaryLanguage)
        assertNull("The secondary language never equals the primary one", broken.secondaryLanguage)
        assertEquals("gym", broken.activeMode)
        assertEquals(DEFAULT_HOST_VOICE, broken.mode("gym").voice)
        assertEquals(20, broken.mode("gym").everySongs)
        assertTrue("An unknown old timing value means between songs only", broken.betweenSongs && !broken.overIntro)
        assertEquals(DEFAULT_MODES.map { it.id }, broken.modes.map { it.id })
        assertEquals(30, HOST_VOICES.map { it.name }.distinct().size)
    }

    @Test fun memoryUsesRecentLocalPlaysAndRespectsDeletions() {
        fun play(id: String, artist: String, ago: Long, spotify: Boolean = false) =
            HistoryEntry(Music(id, "Song $id", artist, MusicKind.Track), now - ago, fromSpotify = spotify)
        val history = listOf(play("1", "Muse", 1_000), play("2", "Muse", 2_000), play("3", "Haris Alexiou", 3_000),
            play("4", "Remote", 4_000, spotify = true), play("5", "Old", 40L * 24 * 3600_000))
        val items = HostMemoryRules.fromHistory(history, emptySet(), now)
        assertEquals("Often listens to Muse (2 plays in the last 30 days)", items.first().text)
        assertTrue(items.none { "Remote" in it.text || "Old" in it.text })
        assertTrue(HostMemoryRules.fromHistory(history, setOf("artist:muse"), now).none { it.id == "artist:muse" })
        val breaks = (1..12).map { MemoryItem("break:$it", MemoryItem.Kind.BREAK, "Break $it", it.toLong()) }
        val summary = HostMemoryRules.summary(breaks + MemoryItem("note:1", MemoryItem.Kind.NOTE, "I train at 7", 0))
        assertTrue(summary.startsWith("- The listener says: I train at 7"))
        assertTrue(summary.contains("Break 12") && summary.contains("Break 3") && !summary.contains("Break 2\n"))
    }
}
