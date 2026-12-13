package fr.spotifeur.playback

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class HeadphoneResumeTest {
    private val minute = 60_000L

    @Test fun headphonesBackSoonAfterUnpluggingResume() {
        val resume = HeadphoneResume()
        resume.onPlayWhenReadyChanged(playWhenReady = false, byNoisyOutput = true, now = 0)
        assertTrue(resume.onHeadphonesAdded(inCall = false, now = minute))
        assertFalse("only once for each pause", resume.onHeadphonesAdded(inCall = false, now = minute + 1))
    }

    @Test fun pressingPauseNeverArmsTheResume() {
        val resume = HeadphoneResume()
        resume.onPlayWhenReadyChanged(playWhenReady = false, byNoisyOutput = false, now = 0)
        assertFalse(resume.onHeadphonesAdded(inCall = false, now = 1))
    }

    @Test fun anotherPlayOrPauseDisarmsIt() {
        val resume = HeadphoneResume()
        resume.onPlayWhenReadyChanged(playWhenReady = false, byNoisyOutput = true, now = 0)
        resume.onPlayWhenReadyChanged(playWhenReady = true, byNoisyOutput = false, now = 1)
        resume.onPlayWhenReadyChanged(playWhenReady = false, byNoisyOutput = false, now = 2)
        assertFalse(resume.onHeadphonesAdded(inCall = false, now = 3))
    }

    @Test fun anUnansweredCallLongAfterThePauseDoesNotStartTheMusic() {
        val resume = HeadphoneResume()
        resume.onPlayWhenReadyChanged(playWhenReady = false, byNoisyOutput = true, now = 0)
        // The headset comes back for the ringing call 15 minutes later, then for media once it ends.
        assertFalse(resume.onHeadphonesAdded(inCall = true, now = 15 * minute))
        assertFalse(resume.onHeadphonesAdded(inCall = false, now = 15 * minute + 30_000))
    }

    @Test fun theWindowExpiresEvenWithoutACall() {
        val resume = HeadphoneResume()
        resume.onPlayWhenReadyChanged(playWhenReady = false, byNoisyOutput = true, now = 0)
        assertFalse(resume.onHeadphonesAdded(inCall = false, now = HeadphoneResume.WINDOW_MS + 1))
    }

    @Test fun aCallInsideTheWindowCancelsIt() {
        val resume = HeadphoneResume()
        resume.onPlayWhenReadyChanged(playWhenReady = false, byNoisyOutput = true, now = 0)
        resume.onInterrupted()
        assertFalse(resume.onHeadphonesAdded(inCall = false, now = minute))
    }
}
