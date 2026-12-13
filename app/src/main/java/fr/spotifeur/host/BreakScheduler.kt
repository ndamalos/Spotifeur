package fr.spotifeur.host

/** What the scheduler remembers between songs. Pure data, so the decisions are testable. */
data class BreakState(
    /** Songs that ended on their own since the last break. */
    val songsSinceBreak: Int = 0,
    /** When the last break played, or 0. */
    val lastBreakAt: Long = 0,
    /** Whether the previous song change had a break. */
    val previousTransitionHadBreak: Boolean = false,
    /** The mode the counters belong to; a new mode starts fresh. */
    val modeId: String? = null,
    /** "Talk after this song" from the player sheet. */
    val forceNext: Boolean = false,
    /** "Quiet for 30 minutes": no break before this time. */
    val quietUntil: Long = 0,
    /** Breaks played since the host started; drives the language switch. */
    val breaksPlayed: Int = 0,
)

object BreakScheduler {
    /** Whether the next song change should carry a break. Call it ahead of the change. */
    fun isDue(mode: HostMode, state: BreakState, now: Long): Boolean {
        if (now < state.quietUntil) return false
        if (state.forceNext) return true
        if (state.modeId != mode.id) return mode.everySongs > 0 || mode.quietIntervalMinutes > 0
        if (state.previousTransitionHadBreak) return false
        if (mode.everySongs <= 0) {
            if (mode.quietIntervalMinutes <= 0) return false
            return state.lastBreakAt == 0L || now - state.lastBreakAt >= mode.quietIntervalMinutes * 60_000L
        }
        // The song about to end counts too.
        return state.songsSinceBreak + 1 >= mode.everySongs
    }

    /** Why [isDue] answered as it did, for the diagnostic report. */
    fun reason(mode: HostMode, state: BreakState, now: Long): String = when {
        now < state.quietUntil -> "quiet"
        state.forceNext -> "talk-after-this-song"
        state.modeId != mode.id -> "mode-start"
        state.previousTransitionHadBreak -> "just-had-break"
        mode.everySongs <= 0 -> "quiet-mode"
        else -> "songs ${state.songsSinceBreak + 1}/${mode.everySongs}"
    }

    /** The state after a song change, with or without a break. */
    fun afterTransition(mode: HostMode, state: BreakState, hadBreak: Boolean, now: Long): BreakState {
        val sameMode = state.modeId == mode.id
        return if (hadBreak) state.copy(songsSinceBreak = 0, lastBreakAt = now, previousTransitionHadBreak = true,
            modeId = mode.id, forceNext = false, breaksPlayed = state.breaksPlayed + 1)
        else state.copy(songsSinceBreak = if (sameMode) state.songsSinceBreak + 1 else 0,
            previousTransitionHadBreak = false, modeId = mode.id,
            lastBreakAt = if (sameMode) state.lastBreakAt else 0)
    }

    /**
     * Where the break about to be prepared goes. With both places allowed, a next song known to open
     * with an instrumental intro gets the voice over it and one known to start singing at once gets a
     * pause. When nothing is known about the intro, the two alternate, starting with a pause.
     * The host only ever speaks at a song change, never over a song already under way.
     */
    fun timingFor(settings: HostSettings, breakIndex: Int, hasNext: Boolean, instrumentalIntro: Boolean? = null): BreakTiming = when {
        !hasNext || !settings.overIntro -> BreakTiming.BETWEEN
        !settings.betweenSongs -> BreakTiming.OVER_INTRO
        instrumentalIntro != null -> if (instrumentalIntro) BreakTiming.OVER_INTRO else BreakTiming.BETWEEN
        else -> if (breakIndex % 2 == 1) BreakTiming.OVER_INTRO else BreakTiming.BETWEEN
    }

    /**
     * The language of the break about to play. With "switch", about one break in three is in the
     * secondary language. With "mix", the break is in the primary one and the prompt asks for both.
     */
    fun languageFor(settings: HostSettings, breakIndex: Int): String {
        val secondary = settings.secondaryLanguage ?: return settings.primaryLanguage
        return if (settings.secondaryStyle == SecondaryStyle.SWITCH && breakIndex % 3 == 2) secondary else settings.primaryLanguage
    }
}
