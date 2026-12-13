package fr.spotifeur.host

import fr.spotifeur.data.model.Lyrics
import fr.spotifeur.data.model.SyncedLine
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class HostV2Test {
    private val gym = defaultMode("gym")!!
    private val study = defaultMode("study")!!
    private val cooking = defaultMode("cooking")!!

    @Test fun gapsVaryAroundTheModeValueAndNeverReachZero() {
        assertEquals(setOf(3, 4, 5), (0 until 100).map { BreakScheduler.nextGap(4, it / 100.0) }.toSet())
        assertEquals(setOf(1, 2), (0 until 100).map { BreakScheduler.nextGap(1, it / 100.0) }.toSet())
        assertEquals(0, BreakScheduler.nextGap(0, 0.3))
        // A drawn gap replaces the mode's value until the next break.
        val state = BreakState(modeId = "gym", songsSinceBreak = 1, nextGap = 2)
        assertTrue(BreakScheduler.isDue(gym, state, 0))
        assertEquals("songs 2/2", BreakScheduler.reason(gym, state, 0))
        val after = BreakScheduler.afterTransition(gym, state, hadBreak = true, now = 0, random = 0.99)
        assertEquals(5, after.nextGap)
    }

    @Test fun lengthsFollowTheModeAndFitTheIntro() {
        assertEquals(BreakLength.LINER, BreakScheduler.lengthFor(study, 0.9))
        val cookingLengths = (0 until 100).map { BreakScheduler.lengthFor(cooking, it / 100.0) }
        assertTrue(BreakLength.STORY in cookingLengths && BreakLength.LINER in cookingLengths)
        // Over a 7 s intro only a one-liner fits; over 13 s a normal break does, never a story.
        assertEquals(BreakLength.LINER, BreakScheduler.lengthFor(cooking, 0.99, introSeconds = 7.0))
        assertEquals(BreakLength.SHORT, BreakScheduler.lengthFor(cooking, 0.99, introSeconds = 13.0))
        assertEquals(BreakLength.LINER, BreakScheduler.lengthFor(cooking, 0.0, introSeconds = 30.0))
        assertEquals(BreakLength.SHORT, BreakScheduler.lengthFor(gym, 0.0, SessionRules.Stage.START))
        assertEquals(26, BreakScheduler.wordBudget(10.0))
    }

    @Test fun twoQuickSkipsQuietTheHostForTenMinutes() {
        var state = BreakState()
        state = BreakScheduler.afterSkip(state, playedMs = 5_000, now = 1_000)
        assertEquals(1, state.quickSkips)
        assertEquals(0L, state.quietUntil)
        state = BreakScheduler.afterSkip(state, playedMs = 8_000, now = 2_000)
        assertEquals(2_000 + BreakScheduler.SKIP_QUIET_MS, state.quietUntil)
        assertFalse(BreakScheduler.isDue(gym, state.copy(modeId = "gym", songsSinceBreak = 10), 3_000))
        // Skipping a song after listening to it a while is not hunting.
        assertEquals(0, BreakScheduler.afterSkip(BreakState(quickSkips = 1), 90_000, 0).quickSkips)
    }

    @Test fun aSessionChecksInAtTheStartHalfwayNearTheEndAndAtTheFinish() {
        val minute = 60_000L
        var session: HostSession? = HostSession("a 5 km run", SessionKind.RUN, 30, startedAt = 0)
        assertEquals(SessionRules.Stage.START, SessionRules.due(session, 0))
        assertTrue(BreakScheduler.isDue(study, BreakState(modeId = "study", previousTransitionHadBreak = true), 0, session))
        session = SessionRules.after(session!!, SessionRules.Stage.START)
        assertNull(SessionRules.due(session, 10 * minute))
        assertEquals(SessionRules.Stage.HALFWAY, SessionRules.due(session, 16 * minute))
        session = SessionRules.after(session!!, SessionRules.Stage.HALFWAY)
        assertEquals(SessionRules.Stage.ALMOST, SessionRules.due(session, 27 * minute))
        // Ending early skips straight to the finish, which is spoken once.
        val ended = session!!.copy(endedAt = 20 * minute)
        assertEquals(SessionRules.Stage.FINISH, SessionRules.due(ended, 20 * minute))
        assertNull(SessionRules.after(ended, SessionRules.Stage.FINISH))
        assertTrue(SessionRules.expired(session, 80 * minute))
        val text = SessionRules.describe(session, SessionRules.Stage.HALFWAY, 16 * minute)
        assertTrue(text.contains("a 5 km run") && text.contains("16 minutes") && text.contains("kindness first"))
    }

    @Test fun theIntroEndsAtTheFirstSungLine() {
        val lyrics = Lyrics(synced = listOf(SyncedLine(0, "♪"), SyncedLine(14_200, "Is this the real life?")))
        assertEquals(14_200L, HostIntro.firstVocalMs(lyrics))
        assertNull(HostIntro.firstVocalMs(Lyrics(plain = listOf("words"))))
        assertNull(HostIntro.firstVocalMs(null))
    }

    @Test fun overAKnownIntroThePromptGivesTheWordBudgetAndTheRiff() {
        val turn = HostPrompt.userTurn(BreakContext(null, HostTrack("Take On Me", "a-ha"), "18:10", "evening", overIntro = true,
            length = BreakLength.SHORT, introSeconds = 9.0, riff = true, mentionTime = false, useProfile = false,
            recentOpenings = listOf("Okay okay okay")))
        assertTrue(turn.contains("intro is 9 seconds"))
        assertTrue(turn.contains("scatting the song's riff"))
        assertTrue(turn.contains("at most 19 words"))
        assertTrue(turn.contains("\"Okay okay okay\""))
        assertFalse(turn.contains("It is 18:10"))
        assertEquals("one two three four five", HostPrompt.opening("one two  three four five six"))
    }

    @Test fun oldDefaultCharactersGetTheNewOnes() {
        val old = org.json.JSONObject().put("id", "gym").put("personality", "A hype coach. Short, punchy lines that push me through the next set.")
        assertEquals(gym.personality, HostMode.fromJson(old)!!.personality)
        val mine = org.json.JSONObject().put("id", "gym").put("personality", "My own words")
        assertEquals("My own words", HostMode.fromJson(mine)!!.personality)
    }

    @Test fun aDelayedMixLeavesTheMusicAloneUntilItsStart() {
        val session = MixSession(ShortArray(2_400) { 1_000 }, 48_000, 0.25f, 480, startDelayFrames = 1_000)
        val samples = ShortArray(2_000) { 10_000 }
        session.mix(samples, samples.size, 1)
        assertEquals(10_000, samples[999].toInt())
        assertTrue(samples[1_600] < 10_000)
        // A skip before the start finishes at once and never ducks.
        val early = MixSession(ShortArray(2_400) { 1_000 }, 48_000, 0.25f, 480, startDelayFrames = 10_000)
        early.skip()
        val untouched = ShortArray(500) { 10_000 }
        early.mix(untouched, untouched.size, 1)
        assertTrue(early.finished && untouched.all { it.toInt() == 10_000 })
    }
}
