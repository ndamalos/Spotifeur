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
    /** Songs to wait before the next break, drawn around the mode's value; 0 means the mode's value. */
    val nextGap: Int = 0,
    /** Songs skipped within their first seconds, in a row. */
    val quickSkips: Int = 0,
)

/** How long one break is. Radio breaks vary: a one-liner, a normal break, now and then a little story. */
enum class BreakLength(val key: String, val seconds: Int) { LINER("liner", 4), SHORT("short", 10), STORY("story", 22) }

object BreakScheduler {
    /** Whether the next song change should carry a break. Call it ahead of the change. */
    fun isDue(mode: HostMode, state: BreakState, now: Long, session: HostSession? = null): Boolean {
        if (now < state.quietUntil) return false
        if (state.forceNext || SessionRules.due(session, now) != null) return true
        if (state.modeId != mode.id) return mode.everySongs > 0 || mode.quietIntervalMinutes > 0
        if (state.previousTransitionHadBreak) return false
        if (mode.everySongs <= 0) {
            if (mode.quietIntervalMinutes <= 0) return false
            return state.lastBreakAt == 0L || now - state.lastBreakAt >= mode.quietIntervalMinutes * 60_000L
        }
        // The song about to end counts too.
        return state.songsSinceBreak + 1 >= gap(mode, state)
    }

    private fun gap(mode: HostMode, state: BreakState): Int = state.nextGap.takeIf { it > 0 } ?: mode.everySongs

    /** Songs until the break after this one: around [everySongs], never fewer than one. [random] is in [0, 1). */
    fun nextGap(everySongs: Int, random: Double): Int {
        if (everySongs <= 0) return 0
        val low = maxOf(1, everySongs - 1)
        val high = everySongs + 1
        return (low + (random * (high - low + 1)).toInt()).coerceIn(low, high)
    }

    /**
     * The length of the next break. Quiet modes only get one-liners. Otherwise the mode's usual length
     * sets the odds of a one-liner, a normal break or a story. Over an intro of known length, the break
     * must end before the singing starts.
     */
    fun lengthFor(mode: HostMode, random: Double, stage: SessionRules.Stage? = null, introSeconds: Double? = null): BreakLength {
        val wanted = when {
            mode.everySongs <= 0 -> BreakLength.LINER
            stage == SessionRules.Stage.START || stage == SessionRules.Stage.FINISH -> BreakLength.SHORT
            stage != null -> BreakLength.LINER
            else -> {
                val (liner, short) = when {
                    mode.breakSeconds <= 8 -> 0.5 to 0.5
                    mode.breakSeconds <= 15 -> 0.25 to 0.6
                    else -> 0.15 to 0.45
                }
                when {
                    random < liner -> BreakLength.LINER
                    random < liner + short -> BreakLength.SHORT
                    else -> BreakLength.STORY
                }
            }
        }
        introSeconds ?: return wanted
        val room = introSeconds - INTRO_MARGIN_S
        return BreakLength.entries.filter { it.seconds <= room && it.ordinal <= wanted.ordinal }.maxByOrNull { it.seconds } ?: BreakLength.LINER
    }

    /** Words that fit in [seconds] of speech, radio pace. */
    fun wordBudget(seconds: Double): Int = (seconds * WORDS_PER_SECOND).toInt().coerceAtLeast(4)

    /** Two songs skipped in their first seconds: the listener is hunting for music, the host keeps quiet. */
    fun afterSkip(state: BreakState, playedMs: Long, now: Long): BreakState {
        if (playedMs >= QUICK_SKIP_MS) return state.copy(quickSkips = 0)
        val skips = state.quickSkips + 1
        return if (skips >= QUICK_SKIPS_FOR_QUIET) state.copy(quickSkips = 0, quietUntil = maxOf(state.quietUntil, now + SKIP_QUIET_MS))
        else state.copy(quickSkips = skips)
    }

    const val INTRO_MARGIN_S = 1.5
    const val WORDS_PER_SECOND = 2.6
    const val QUICK_SKIP_MS = 20_000L
    const val QUICK_SKIPS_FOR_QUIET = 2
    const val SKIP_QUIET_MS = 10 * 60_000L
    /** Shortest instrumental intro the host talks over. */
    const val MIN_INTRO_MS = 6_000L

    /** Why [isDue] answered as it did, for the diagnostic report. */
    fun reason(mode: HostMode, state: BreakState, now: Long, session: HostSession? = null): String = when {
        now < state.quietUntil -> "quiet"
        state.forceNext -> "talk-after-this-song"
        SessionRules.due(session, now) != null -> "session-${SessionRules.due(session, now)!!.name.lowercase()}"
        state.modeId != mode.id -> "mode-start"
        state.previousTransitionHadBreak -> "just-had-break"
        mode.everySongs <= 0 -> "quiet-mode"
        else -> "songs ${state.songsSinceBreak + 1}/${gap(mode, state)}"
    }

    /** The state after a song change, with or without a break. */
    fun afterTransition(mode: HostMode, state: BreakState, hadBreak: Boolean, now: Long, random: Double = 0.5): BreakState {
        val sameMode = state.modeId == mode.id
        return if (hadBreak) state.copy(songsSinceBreak = 0, lastBreakAt = now, previousTransitionHadBreak = true,
            modeId = mode.id, forceNext = false, breaksPlayed = state.breaksPlayed + 1, nextGap = nextGap(mode.everySongs, random))
        else state.copy(songsSinceBreak = if (sameMode) state.songsSinceBreak + 1 else 0,
            previousTransitionHadBreak = false, modeId = mode.id,
            lastBreakAt = if (sameMode) state.lastBreakAt else 0, nextGap = if (sameMode) state.nextGap else 0)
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
