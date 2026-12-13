package fr.spotifeur.host

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class HostTalkTest {
    private val modes = DEFAULT_MODES.map { it.id }
    private fun check(name: String, args: String = "{}", found: Set<String> = emptySet()) = TalkTools.validate(name, JSONObject(args), modes, found)

    @Test fun declaresOnlyTheAllowedTools() {
        val functions = TalkTools.declarations(modes).getJSONObject(0).getJSONArray("functionDeclarations")
        val names = (0 until functions.length()).map { functions.getJSONObject(it).getString("name") }.toSet()
        assertEquals(setOf("set_mode", "talk_amount", "quiet_for", "talk_after_this_song", "host_off", "start_session", "end_session",
            "search_tracks", "queue_track", "get_queue"), names)
        val setMode = (0 until functions.length()).map(functions::getJSONObject).first { it.getString("name") == "set_mode" }
        assertEquals(modes.size, setMode.getJSONObject("parameters").getJSONObject("properties").getJSONObject("mode").getJSONArray("enum").length())
    }

    @Test fun validatesSettings() {
        assertEquals(TalkAction.SetMode("gym"), check("set_mode", """{"mode":"gym"}"""))
        assertTrue(check("set_mode", """{"mode":"party"}""") is String)
        assertEquals(TalkAction.TalkAmount(false), check("talk_amount", """{"direction":"less"}"""))
        assertTrue(check("talk_amount", """{"direction":"silent"}""") is String)
        assertEquals(TalkAction.QuietFor(60), check("quiet_for", """{"minutes":60}"""))
        assertTrue(check("quiet_for", """{"minutes":100000}""") is String)
        assertTrue(check("quiet_for") is String)
        assertTrue(check("delete_everything") is String)
    }

    @Test fun sessionsAreCleanedAndBounded() {
        assertEquals(TalkAction.StartSession("a 5 km run", SessionKind.RUN, 35), check("start_session", """{"goal":"a 5 km run","kind":"run","minutes":35}"""))
        val messy = check("start_session", """{"goal":"dishes <b>{now}</b>\n","kind":"task","minutes":20}""") as TalkAction.StartSession
        assertFalse(messy.goal.any { it in "<>{}\n" })
        assertTrue(check("start_session", """{"goal":"run","kind":"run","minutes":2}""") is String)
        assertTrue(check("start_session", """{"goal":"","kind":"task","minutes":20}""") is String)
    }

    @Test fun onlyTracksTheSearchReturnedCanBeQueued() {
        assertEquals(TalkAction.Search("daft punk"), check("search_tracks", """{"query":"  daft punk "}"""))
        assertTrue(check("search_tracks", """{"query":"a"}""") is String)
        assertEquals(TalkAction.Queue("t1", "now"), check("queue_track", """{"id":"t1","where":"now"}""", setOf("t1")))
        assertEquals(TalkAction.Queue("t1", "next"), check("queue_track", """{"id":"t1","where":"tomorrow"}""", setOf("t1")))
        assertTrue(check("queue_track", """{"id":"made-up","where":"next"}""", setOf("t1")) is String)
    }

    @Test fun talkLessOrMoreStaysInRange() {
        val gym = defaultMode("gym")!!
        assertEquals(gym.everySongs + 1, TalkTools.talkAmount(gym, more = false).everySongs)
        assertEquals(1, TalkTools.talkAmount(gym.copy(everySongs = 1), more = true).everySongs)
        assertEquals(10, TalkTools.talkAmount(gym.copy(everySongs = 10), more = false).everySongs)
        val study = defaultMode("study")!!
        assertEquals(study.quietIntervalMinutes + 15, TalkTools.talkAmount(study, more = false).quietIntervalMinutes)
        assertEquals(0, TalkTools.talkAmount(study, more = false).everySongs)
    }

    @Test fun theInstructionKeepsTheHostShortAndHonest() {
        val settings = HostSettings()
        val text = TalkTools.systemInstruction(settings, settings.mode(), "en-US")
        assertTrue("search_tracks did not return" in text)
        assertTrue("under twelve words" in text)
        assertTrue("RESPOND IN English" in text)
    }
}
