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
)

/** Builds the system instruction and the single user turn of a break. Pure, so it is unit-tested. */
object HostPrompt {
    fun languageRule(settings: HostSettings, language: String): String {
        val spoken = hostLanguage(language)?.english ?: "English"
        val secondary = settings.secondaryLanguage?.let(::hostLanguage)?.english
        return if (settings.secondaryStyle == SecondaryStyle.MIX && secondary != null && secondary != spoken)
            "RESPOND IN $spoken, mixing in some $secondary naturally, as a bilingual radio host would. " +
                "Use only these two languages."
        else "RESPOND IN $spoken. Speak only $spoken."
    }

    fun systemInstruction(settings: HostSettings, mode: HostMode, language: String, memory: String, profile: String = ""): String = buildString {
        appendLine("You are the host of a personal music radio show for one listener.")
        appendLine("Style: ${mode.personality.ifBlank { "friendly and natural" }}")
        appendLine("The listener is in ${mode.id} mode.")
        appendLine(languageRule(settings, language))
        appendLine("Say song titles and artist names exactly as they are written; do not translate them.")
        appendLine("Speak for about ${mode.breakSeconds} seconds, then stop. One short turn, no greetings at the end, no questions that need an answer.")
        appendLine("Never claim to be a real person and never imitate a real person's voice.")
        appendLine("Do not invent facts about songs or artists; if unsure, talk about the mood instead.")
        if (profile.isNotBlank()) {
            appendLine("The listener's own description of themselves. Use it to sound like you know them; never read it out, never mention it was written down:")
            appendLine(profile.trim())
        }
        if (memory.isNotBlank()) {
            appendLine("What you know about the listener (do not repeat yourself, use it lightly):")
            append(memory.trim())
        }
    }.trim()

    fun userTurn(context: BreakContext): String = buildString {
        append("It is ${context.clock} (${context.partOfDay}). ")
        context.ending?.let { append("The song that just played: ${describe(it)}. ") }
        context.next?.let {
            append(if (context.overIntro) "You are talking over the intro of: ${describe(it)}. " else "Up next: ${describe(it)}. ")
        }
        append("Do your radio break now.")
    }.trim()

    private fun describe(track: HostTrack): String =
        "\"${track.title}\" by ${track.artist.ifBlank { "an unknown artist" }}" + if (track.album.isNotBlank()) " (album \"${track.album}\")" else ""

    fun partOfDay(hour: Int): String = when (hour) {
        in 5..11 -> "morning"
        in 12..17 -> "afternoon"
        in 18..22 -> "evening"
        else -> "night"
    }
}
