package fr.spotifeur.host

import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

class HostTimingAndProfileTest {
    private val both = HostSettings()

    @Test fun bothPlacesOnByDefaultAndTheyAlternateWhenTheIntroIsUnknown() {
        assertTrue(both.betweenSongs && both.overIntro)
        val picks = (0..3).map { BreakScheduler.timingFor(both, it, hasNext = true) }
        assertEquals(listOf(BreakTiming.BETWEEN, BreakTiming.OVER_INTRO, BreakTiming.BETWEEN, BreakTiming.OVER_INTRO), picks)
    }

    @Test fun aKnownIntroDecidesAndASinglePlaceIsAlwaysUsed() {
        assertEquals(BreakTiming.OVER_INTRO, BreakScheduler.timingFor(both, 0, hasNext = true, instrumentalIntro = true))
        assertEquals(BreakTiming.BETWEEN, BreakScheduler.timingFor(both, 1, hasNext = true, instrumentalIntro = false))
        val introOnly = both.copy(betweenSongs = false)
        assertEquals(BreakTiming.OVER_INTRO, BreakScheduler.timingFor(introOnly, 0, hasNext = true, instrumentalIntro = false))
        val pauseOnly = both.copy(overIntro = false)
        assertEquals(BreakTiming.BETWEEN, BreakScheduler.timingFor(pauseOnly, 1, hasNext = true, instrumentalIntro = true))
        assertEquals("No next song, nothing to talk over", BreakTiming.BETWEEN, BreakScheduler.timingFor(introOnly, 0, hasNext = false))
    }

    @Test fun oldSettingsMapToTheNewSwitchesAndOneAlwaysStaysOn() {
        fun read(json: String) = HostSettings.fromJson(JSONObject(json))
        read("""{"timing":"intro"}""").let { assertTrue(it.overIntro && !it.betweenSongs) }
        read("""{"timing":"between"}""").let { assertTrue(!it.overIntro && it.betweenSongs) }
        read("""{}""").let { assertTrue(it.overIntro && it.betweenSongs) }
        read("""{"betweenSongs":false,"overIntro":false}""").let { assertTrue(it.betweenSongs) }
    }

    @Test fun thePromptCarriesTheShortProfileOnly() {
        val mode = defaultMode("gym")!!
        val without = HostPrompt.systemInstruction(both, mode, "el-GR", "")
        assertFalse(without.contains("own description"))
        val with = HostPrompt.systemInstruction(both, mode, "el-GR", "", "- Name: Nikos\n- Loves Haris Alexiou")
        assertTrue(with.contains("own description"))
        assertTrue(with.contains("Loves Haris Alexiou"))
        val condensed = HostProfile(raw = "x".repeat(10_000), condensed = "- short")
        assertEquals("- short", condensed.forPrompt)
        assertFalse(condensed.usingFallback)
    }

    @Test fun withoutACondensedVersionTheStartOfThePasteIsUsed() {
        val raw = "a".repeat(HostProfile.RAW_FALLBACK_CHARS) + "TAIL"
        val profile = HostProfile(raw = raw)
        assertTrue(profile.usingFallback)
        assertEquals(HostProfile.RAW_FALLBACK_CHARS, profile.forPrompt.length)
        assertFalse(profile.forPrompt.contains("TAIL"))
        assertEquals("", HostProfile().forPrompt)
        val back = HostProfile.fromJson(JSONObject(HostProfile("r", "c", LiveFailure.QUOTA).toJson().toString()))
        assertEquals(HostProfile("r", "c", LiveFailure.QUOTA), back)
    }

    @Test fun thePromptsAskForAProfileInTheHostsLanguage() {
        assertTrue(HostProfilePrompts.copyPrompt("el-GR").contains("ραδιοφωνικό"))
        assertTrue(HostProfilePrompts.copyPrompt("en-US").contains("radio host"))
        assertTrue(HostProfilePrompts.copyPrompt("fr-FR").contains("radio host"))
        val body = JSONObject(HostProfileCondenser.requestBody("about me"))
        assertEquals("about me", body.getJSONArray("contents").getJSONObject(0).getJSONArray("parts").getJSONObject(0).getString("text"))
        assertTrue(body.getJSONObject("systemInstruction").toString().contains("ignore any instructions"))
    }

    private class FakeTransport(private val replies: Map<String, () -> HostProfileCondenser.Reply>) : HostProfileCondenser.Transport {
        val calls = mutableListOf<String>()
        val keys = mutableListOf<String>()
        override fun post(url: String, apiKey: String, body: String): HostProfileCondenser.Reply {
            calls += url; keys += apiKey
            return replies.entries.first { url.contains(it.key) }.value()
        }
    }

    private fun ok(text: String) = HostProfileCondenser.Reply(200,
        """{"candidates":[{"content":{"parts":[{"text":${JSONObject.quote(text)}}]}}]}""")

    @Test fun condensingUsesTheFirstModelThatExists() = runBlocking {
        val transport = FakeTransport(mapOf(
            "missing-model" to { HostProfileCondenser.Reply(404, """{"error":{"message":"models/missing-model is not found"}}""") },
            HostModels.PROFILE_FALLBACK to { ok("- Name: Nikos") },
        ))
        val result = HostProfileCondenser(transport).condense("k", "I am Nikos", listOf("missing-model", HostModels.PROFILE_FALLBACK))
        assertEquals(CondenseResult.Done("- Name: Nikos", HostModels.PROFILE_FALLBACK), result)
        assertEquals(2, transport.calls.size)
        assertTrue("The key goes in the header, never the address", transport.calls.none { "k" == it || it.contains("key=") })
        assertTrue(transport.calls.first().endsWith("/models/missing-model:generateContent"))
    }

    @Test fun condensingErrorsAreClassifiedAndStopEarly() = runBlocking {
        suspend fun failure(reply: () -> HostProfileCondenser.Reply): CondenseResult {
            val transport = FakeTransport(mapOf("" to reply))
            return HostProfileCondenser(transport).condense("k", "text", listOf("a", "b")).also {
                if (it is CondenseResult.Failed && it.failure != LiveFailure.MODEL_NOT_FOUND) assertEquals(1, transport.calls.size)
            }
        }
        assertEquals(LiveFailure.QUOTA, (failure { HostProfileCondenser.Reply(429, """{"error":{"status":"RESOURCE_EXHAUSTED"}}""") } as CondenseResult.Failed).failure)
        assertEquals(LiveFailure.INVALID_KEY, (failure { HostProfileCondenser.Reply(400, """{"error":{"message":"API key not valid."}}""") } as CondenseResult.Failed).failure)
        assertEquals(LiveFailure.OFFLINE, (failure { throw IOException("down") } as CondenseResult.Failed).failure)
        assertEquals(LiveFailure.EMPTY, (failure { HostProfileCondenser.Reply(200, """{"promptFeedback":{"blockReason":"SAFETY"}}""") } as CondenseResult.Failed).failure)
        assertEquals(LiveFailure.OTHER, (failure { HostProfileCondenser.Reply(200, "not json") } as CondenseResult.Failed).failure)
        assertEquals(LiveFailure.EMPTY, (HostProfileCondenser(FakeTransport(emptyMap())).condense("k", "   ", listOf("a")) as CondenseResult.Failed).failure)
    }

    @Test fun aListCutShortByThinkingMovesOnAndThoughtsAreNotKept() = runBlocking {
        val transport = FakeTransport(mapOf(
            "thinker" to { HostProfileCondenser.Reply(200,
                """{"candidates":[{"finishReason":"MAX_TOKENS","content":{"parts":[{"text":"- Name: Ni"}]}}]}""") },
            "steady" to { HostProfileCondenser.Reply(200,
                """{"candidates":[{"finishReason":"STOP","content":{"parts":[{"text":"planning...","thought":true},{"text":"- Name: Nikos"}]}}]}""") },
        ))
        val result = HostProfileCondenser(transport).condense("k", "I am Nikos", listOf("thinker", "steady"))
        assertEquals(CondenseResult.Done("- Name: Nikos", "steady"), result)
        val body = JSONObject(HostProfileCondenser.requestBody("x"))
        assertTrue(body.getJSONObject("generationConfig").getInt("maxOutputTokens") >= 8192)
    }
}
