package fr.spotifeur.playback

/**
 * Decides whether reconnected headphones may bring back the music that unplugging them paused.
 *
 * The promise only holds shortly after the pause, and a call or any other interruption cancels it:
 * headsets and the phone add and remove audio devices around a call, and those must not start the music
 * long after the person has walked away from it.
 */
internal class HeadphoneResume(private val windowMs: Long = WINDOW_MS) {
    private var pausedAt: Long? = null

    /** Any change of play/pause. Only a pause caused by the output becoming noisy can be resumed. */
    fun onPlayWhenReadyChanged(playWhenReady: Boolean, byNoisyOutput: Boolean, now: Long) {
        pausedAt = if (!playWhenReady && byNoisyOutput) now else null
    }

    /** A call, or another app that took the audio focus. */
    fun onInterrupted() { pausedAt = null }

    /** Headphones were added. True at most once for each noisy pause. */
    fun onHeadphonesAdded(inCall: Boolean, now: Long): Boolean {
        val at = pausedAt ?: return false
        pausedAt = null
        return !inCall && now - at in 0..windowMs
    }

    val armed: Boolean get() = pausedAt != null

    companion object {
        const val WINDOW_MS = 5 * 60_000L
    }
}
