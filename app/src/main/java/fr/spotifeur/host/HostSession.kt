package fr.spotifeur.host

/** What the listener says they are doing: a run gets a coach, anything else a companion. */
enum class SessionKind(val key: String) { RUN("run"), TASK("task") }

/**
 * "This session": a goal the listener set in the host sheet (a 5 km run, the dishes). The host
 * talks at its start, around halfway, near the end and when it is done, on top of its usual breaks.
 */
data class HostSession(
    val goal: String,
    val kind: SessionKind,
    val minutes: Int,
    val startedAt: Long,
    /** Check-ins already done: 0 start, 1 halfway, 2 almost there, 3 finished. */
    val stagesDone: Int = 0,
    /** Set by "End session"; the next break is the finish. */
    val endedAt: Long = 0,
) {
    fun elapsedMinutes(now: Long): Int = ((now - startedAt) / 60_000).toInt().coerceAtLeast(0)
}

/** A preset in the host sheet. [goal] is in English: it only goes into the prompt. */
data class SessionPreset(val id: String, val goal: String, val kind: SessionKind, val minutes: Int)

val SESSION_PRESETS = listOf(
    SessionPreset("run_5k", "a 5 km run", SessionKind.RUN, 35),
    SessionPreset("run_30", "a 30-minute easy run", SessionKind.RUN, 30),
    SessionPreset("intervals", "an interval run: 8 x 1 minute fast, 1 minute easy, with warm-up and cool-down", SessionKind.RUN, 30),
    SessionPreset("chores", "household chores, like washing the dishes", SessionKind.TASK, 20),
    SessionPreset("focus", "a focused work or study block", SessionKind.TASK, 50),
)

object SessionRules {
    enum class Stage(val prompt: String) {
        START("They just started. Kick it off: name the goal back to them in a fun way and set the tone."),
        HALFWAY("They are about halfway. One short check-in: how it should feel now, one cue, keep them going."),
        ALMOST("They are nearly done. Lift them for the final stretch."),
        FINISH("They finished. Celebrate the finish itself, not the pace or the result, and let the music take over."),
    }

    /** The stage reached at [now]; an ended session is finished. */
    fun reached(session: HostSession, now: Long): Stage {
        val fraction = session.elapsedMinutes(now).toDouble() / session.minutes.coerceAtLeast(1)
        return when {
            session.endedAt > 0 || fraction >= 1.0 -> Stage.FINISH
            fraction >= 0.85 -> Stage.ALMOST
            fraction >= 0.5 -> Stage.HALFWAY
            else -> Stage.START
        }
    }

    /** The check-in owed at [now], or null: each stage is spoken once, skipped stages are not caught up. */
    fun due(session: HostSession?, now: Long): Stage? {
        session ?: return null
        val stage = reached(session, now)
        return stage.takeIf { it.ordinal >= session.stagesDone }
    }

    /** The session after a break that carried [stage]; null once the finish was spoken. */
    fun after(session: HostSession, stage: Stage): HostSession? =
        if (stage == Stage.FINISH) null else session.copy(stagesDone = stage.ordinal + 1)

    /** A session forgotten long past its length ends on its own, without a finish. */
    fun expired(session: HostSession, now: Long): Boolean = session.elapsedMinutes(now) > session.minutes * 2 + 15

    /** The lines the prompt gets about the session. */
    fun describe(session: HostSession, stage: Stage, now: Long): String = buildString {
        append("The listener told you what they are doing this session: ${session.goal}, about ${session.minutes} minutes. ")
        append("${session.elapsedMinutes(now)} minutes have passed. ")
        append(stage.prompt)
        if (session.kind == SessionKind.RUN) append(" Coach them like a great running coach: warm, a little playful, honest; " +
            "short cues about breathing, posture or effort; on easy runs give permission to go slow; kindness first, never shame.")
    }
}
