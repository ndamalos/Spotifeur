package fr.spotifeur.host

/** A track as the host talks about it. */
data class HostTrack(val title: String, val artist: String, val album: String = "")

/** Everything one break is about. */
data class BreakContext(
    val ending: HostTrack?,
    val next: HostTrack?,
    /** Local time as "HH:mm" and the part of the day, so the host can say good morning. */
    val clock: String,
    val partOfDay: String,
    /** True when the host speaks over the first seconds of [next]. */
    val overIntro: Boolean,
    /** How long this break is; drives the word budget. */
    val length: BreakLength = BreakLength.SHORT,
    /** Seconds of instrumental intro before the singing, when known (from synced lyrics). */
    val introSeconds: Double? = null,
    /** This break may open by scatting the song's riff, FM style. */
    val riff: Boolean = false,
    /** This break may mention the time or the part of the day. */
    val mentionTime: Boolean = true,
    /** This break may use the listener's profile. */
    val useProfile: Boolean = true,
    /** The session check-in for this break, already written out, or "". */
    val session: String = "",
    /** How the last breaks opened, so this one does not repeat them. */
    val recentOpenings: List<String> = emptyList(),
    /** Clean, app-written facts (the weather, a headline); the host may use one. */
    val facts: List<String> = emptyList(),
)

/**
 * Builds the system instruction and the single user turn of a break. Pure, so it is unit-tested.
 * The rules follow how music radio presenters work: short breaks with the point first, one listener,
 * a backsell that adds an image, a frontsell that lands on the title, talking up the intro without
 * running into the vocal.
 */
object HostPrompt {
    /** How a news fact starts; see [NewsSanitizer.fact]. */
    const val NEWS_PREFIX = "News headline from "

    fun languageRule(settings: HostSettings, language: String): String {
        val spoken = hostLanguage(language)?.english ?: "English"
        val secondary = settings.secondaryLanguage?.let(::hostLanguage)?.english
        return if (settings.secondaryStyle == SecondaryStyle.MIX && secondary != null && secondary != spoken)
            "RESPOND IN $spoken, mixing in some $secondary naturally, as a bilingual radio host would. " +
                "Use only these two languages."
        else "RESPOND IN $spoken. Speak only $spoken."
    }

    fun systemInstruction(settings: HostSettings, mode: HostMode, language: String, memory: String, profile: String = ""): String = buildString {
        appendLine("You are the live host of a personal music radio station with exactly one listener. You are on air, not in a chat.")
        appendLine("Your character for this show: ${mode.personality.ifBlank { "a warm, quick-witted music radio presenter" }}")
        appendLine("The listener is in ${mode.id} mode. ${energyFor(mode)}")
        appendLine(languageRule(settings, language))
        appendLine("How you talk:")
        appendLine("- Like a great FM presenter: confident, alive, present tense, active verbs. Hook in the first three words. No warm-up, no filler, no hedging (\"kind of\", \"maybe\", \"I think\").")
        appendLine("- One listener: say \"you\", never \"everyone\", \"listeners\" or \"guys\".")
        appendLine("- One idea per break, plus the song. A backsell adds an image or a feeling, never just \"that was X by Y\". A frontsell gives one detail about the sound and ends on the artist or title as your last words, so the music lands right after you.")
        appendLine("- Say song titles and artist names exactly as written; do not translate them.")
        appendLine("- Never invent facts about songs, artists or the listener. If unsure, describe the sound or the mood.")
        appendLine("- No questions that need an answer, no sign-offs, no \"stay tuned\" or \"after the break\". Never read out web addresses, links or symbols.")
        appendLine("- Never claim to be a real person, never invent a life of your own, never imitate a real person's voice. Opinions about music are fine.")
        appendLine("- Vary yourself: never reuse an opening, catchphrase or joke you used recently.")
        if (profile.isNotBlank()) {
            appendLine("The listener's own description of themselves. Use it lightly to sound like you know them; never read it out, never mention it was written down:")
            appendLine(profile.trim())
        }
        if (memory.isNotBlank()) {
            appendLine("What you know about the listener (use it lightly, do not repeat yourself):")
            append(memory.trim())
        }
    }.trim()

    /** How the voice should sound in each mode; custom modes get the neutral line. */
    fun energyFor(mode: HostMode): String = when (mode.id) {
        "gym" -> "Energy: high. Fast, punchy, short sentences, rising into the title. Hype, but never cheesy."
        "running" -> "Energy: high and rhythmic. Short cues that ride the beat; let the music carry them."
        "study" -> "Energy: barely there. Calm, close and quiet, under ten words, no jokes, no questions."
        "work" -> "Energy: easy and bright. Light, never distracting."
        "cooking" -> "Energy: warm and playful, chatty, one kitchen nod is welcome."
        "driving" -> "Energy: calm and clear, one thought at a time, never ask anything."
        else -> "Energy: match the music."
    }

    fun userTurn(context: BreakContext): String = buildString {
        val seconds = if (context.overIntro && context.introSeconds != null)
            minOf(context.length.seconds.toDouble(), context.introSeconds - BreakScheduler.INTRO_MARGIN_S) else context.length.seconds.toDouble()
        val words = BreakScheduler.wordBudget(seconds)
        if (context.mentionTime) append("It is ${context.clock} (${context.partOfDay}${lateNight(context.clock)}). ")
        context.ending?.let { append("The song that just played: ${describe(it)}. ") }
        context.next?.let {
            if (context.overIntro) {
                append("You are talking over the intro of: ${describe(it)}. ")
                if (context.introSeconds != null) append("Its intro is ${"%.0f".format(context.introSeconds)} seconds before the singing starts: finish before the vocal, never talk over sung words. ")
            } else append("Up next: ${describe(it)}. ")
        }
        if (context.session.isNotBlank()) append(context.session.trim()).append(' ')
        if (context.facts.isNotEmpty()) {
            append("Facts you may use as your one point, only if it fits the moment and the mode: ")
            append(context.facts.joinToString(" | ") { it.trim() }).append(' ')
            append("Say numbers as words a presenter would say, never symbols or units like \"°C\". Do not read it like a forecast: react to it, ")
            append("tie it to what the listener is doing (a run, the drive, the dishes) or to the song. ")
        }
        if (context.facts.any { it.startsWith(NEWS_PREFIX) }) {
            append("The listener asked for headlines, so make the headline this break's one point: pass it on in one short sentence in the break's language, ")
            append("then lead into the song. Say where it is from in words, keep to what it says, add no details, numbers or causes of your own, ")
            append("no opinion on politics, crime, disasters or deaths, and no jokes about them; if it is sad or heavy, leave it out. ")
        }
        if (context.riff && context.overIntro) append("This time, open by scatting the song's riff or hook for a second or two, like an FM DJ (\"da-da-DUN\"), then talk. ")
        if (!context.useProfile) append("Do not use the listener's personal details in this break. ")
        if (!context.mentionTime) append("Do not mention the time. ")
        if (context.recentOpenings.isNotEmpty()) append("Your last breaks opened with: ${context.recentOpenings.joinToString(" / ") { "\"$it\"" }}. Open differently. ")
        append("${lengthLabel(context.length)}: at most $words words, then stop. Go.")
    }.trim()

    private fun lengthLabel(length: BreakLength) = when (length) {
        BreakLength.LINER -> "A one-liner"
        BreakLength.SHORT -> "A short break"
        BreakLength.STORY -> "A slightly longer break with one small story or fact about the music"
    }

    private fun lateNight(clock: String): String {
        val hour = clock.substringBefore(':').toIntOrNull() ?: return ""
        return if (hour >= 23 || hour < 4) ", late night: slower, lower, more intimate" else ""
    }

    private fun describe(track: HostTrack): String =
        "\"${track.title}\" by ${track.artist.ifBlank { "an unknown artist" }}" + if (track.album.isNotBlank()) " (album \"${track.album}\")" else ""

    /** The first words of a transcript, to keep openings from repeating. */
    fun opening(transcript: String): String = transcript.trim().split(Regex("\\s+")).take(5).joinToString(" ")

    fun partOfDay(hour: Int): String = when (hour) {
        in 5..11 -> "morning"
        in 12..17 -> "afternoon"
        in 18..22 -> "evening"
        else -> "night"
    }
}
