package fr.spotifeur.host

import org.json.JSONArray
import org.json.JSONObject

/** One Gemini prebuilt voice and the one-word trait Google gives it. */
data class HostVoice(val name: String, val trait: String, val energetic: Boolean)

/** The 30 prebuilt voices of the Live API, with Google's traits. */
val HOST_VOICES: List<HostVoice> = listOf(
    HostVoice("Zephyr", "Bright", true), HostVoice("Puck", "Upbeat", true),
    HostVoice("Charon", "Informative", false), HostVoice("Kore", "Firm", true),
    HostVoice("Fenrir", "Excitable", true), HostVoice("Leda", "Youthful", true),
    HostVoice("Orus", "Firm", true), HostVoice("Aoede", "Breezy", false),
    HostVoice("Callirrhoe", "Easy-going", false), HostVoice("Autonoe", "Bright", true),
    HostVoice("Enceladus", "Breathy", false), HostVoice("Iapetus", "Clear", false),
    HostVoice("Umbriel", "Easy-going", false), HostVoice("Algieba", "Smooth", false),
    HostVoice("Despina", "Smooth", false), HostVoice("Erinome", "Clear", false),
    HostVoice("Algenib", "Gravelly", false), HostVoice("Rasalgethi", "Informative", false),
    HostVoice("Laomedeia", "Upbeat", true), HostVoice("Achernar", "Soft", false),
    HostVoice("Alnilam", "Firm", true), HostVoice("Schedar", "Even", false),
    HostVoice("Gacrux", "Mature", false), HostVoice("Pulcherrima", "Forward", true),
    HostVoice("Achird", "Friendly", true), HostVoice("Zubenelgenubi", "Casual", false),
    HostVoice("Vindemiatrix", "Gentle", false), HostVoice("Sadachbia", "Lively", true),
    HostVoice("Sadaltager", "Knowledgeable", false), HostVoice("Sulafat", "Warm", false),
)

const val DEFAULT_HOST_VOICE = "Puck"

fun hostVoice(name: String): HostVoice = HOST_VOICES.firstOrNull { it.name == name } ?: HOST_VOICES.first { it.name == DEFAULT_HOST_VOICE }

/** A language the host can speak. [code] is a BCP-47 tag; [english] is how the prompt names it. */
data class HostLanguage(val code: String, val english: String, val native: String)

/** Greek and English first, then the other languages the Live API speaks. */
val HOST_LANGUAGES: List<HostLanguage> = listOf(
    HostLanguage("el-GR", "Greek", "Ελληνικά"), HostLanguage("en-US", "English", "English"),
    HostLanguage("fr-FR", "French", "Français"), HostLanguage("de-DE", "German", "Deutsch"),
    HostLanguage("es-ES", "Spanish", "Español"), HostLanguage("it-IT", "Italian", "Italiano"),
    HostLanguage("pt-BR", "Portuguese", "Português"), HostLanguage("nl-NL", "Dutch", "Nederlands"),
    HostLanguage("pl-PL", "Polish", "Polski"), HostLanguage("ro-RO", "Romanian", "Română"),
    HostLanguage("tr-TR", "Turkish", "Türkçe"), HostLanguage("ru-RU", "Russian", "Русский"),
    HostLanguage("uk-UA", "Ukrainian", "Українська"), HostLanguage("ar-EG", "Arabic", "العربية"),
    HostLanguage("hi-IN", "Hindi", "हिन्दी"), HostLanguage("ja-JP", "Japanese", "日本語"),
    HostLanguage("ko-KR", "Korean", "한국어"), HostLanguage("cmn-CN", "Mandarin Chinese", "中文"),
)

fun hostLanguage(code: String?): HostLanguage? = HOST_LANGUAGES.firstOrNull { it.code == code }

/** How the secondary language is used. */
enum class SecondaryStyle(val key: String) { SWITCH("switch"), MIX("mix");
    companion object { fun of(key: String?) = entries.firstOrNull { it.key == key } ?: SWITCH }
}

/** Where one break goes: in a pause between two songs, or over the start of the next one. */
enum class BreakTiming(val key: String) { BETWEEN("between"), OVER_INTRO("intro");
    companion object { fun of(key: String?) = entries.firstOrNull { it.key == key } ?: BETWEEN }
}

/** Live models the host can use. The ids are configuration: Google renames models. */
object HostModels {
    const val STANDARD = "gemini-3.8-live"
    const val NEWER = "gemini-4-live"
    val all = listOf(STANDARD, NEWER)

    /** Text models that shorten the "About me" profile, on the same key. The first one that exists is used. */
    const val PROFILE = "gemini-3.1-flash-lite"
    const val PROFILE_FALLBACK = "gemini-3.5-flash-lite"
    val profile = listOf(PROFILE, PROFILE_FALLBACK)
}

/**
 * A listening mode. [everySongs] is how many songs pass between breaks; 0 means "almost silent":
 * one break when the mode starts, then one every [quietIntervalMinutes].
 */
data class HostMode(
    val id: String,
    val voice: String,
    val everySongs: Int,
    val breakSeconds: Int,
    val personality: String,
    val quietIntervalMinutes: Int = 0,
) {
    fun toJson(): JSONObject = JSONObject().put("id", id).put("voice", voice).put("everySongs", everySongs)
        .put("breakSeconds", breakSeconds).put("personality", personality).put("quietIntervalMinutes", quietIntervalMinutes)

    companion object {
        fun fromJson(json: JSONObject): HostMode? {
            val id = json.optString("id").takeIf { it.isNotBlank() } ?: return null
            val fallback = DEFAULT_MODES.firstOrNull { it.id == id }
            return HostMode(
                id = id,
                voice = hostVoice(json.optString("voice", fallback?.voice ?: DEFAULT_HOST_VOICE)).name,
                everySongs = json.optInt("everySongs", fallback?.everySongs ?: 4).coerceIn(0, 20),
                breakSeconds = json.optInt("breakSeconds", fallback?.breakSeconds ?: 10).coerceIn(5, 40),
                personality = json.optString("personality", fallback?.personality.orEmpty()).take(MAX_PERSONALITY)
                    .let { if (it in V1_PERSONALITIES && fallback != null) fallback.personality else it },
                quietIntervalMinutes = json.optInt("quietIntervalMinutes", fallback?.quietIntervalMinutes ?: 0).coerceIn(0, 180),
            )
        }
    }
}

const val MAX_PERSONALITY = 400

val DEFAULT_MODES: List<HostMode> = listOf(
    HostMode("gym", "Alnilam", 4, 10, "A loud, funny gym DJ who lives for the next rep. Punchy lines, one form or rest cue, then slam into the song."),
    HostMode("running", "Sadachbia", 3, 8, "A running coach who is also your mate: warm, playful, honest. Short cues on breathing and effort, kindness first, " +
        "permission to go slow on easy days, a lift on the hard bits."),
    HostMode("driving", "Iapetus", 3, 12, "A smooth drive-time presenter. Easy charm, one thought at a time, never asks anything."),
    HostMode("study", "Algenib", 0, 8, "A quiet late-night presenter keeping you company. A few calm words, then lets you focus.", quietIntervalMinutes = 45),
    HostMode("work", "Sulafat", 5, 10, "A bright daytime presenter. Light, witty, never distracting."),
    HostMode("cooking", "Aoede", 2, 20, "A chatty friend in the kitchen with great taste in music. Little stories about the songs, good vibes, a food joke now and then."),
)

/** The first default characters: a mode still carrying one gets the current default instead. */
private val V1_PERSONALITIES = setOf(
    "A hype coach. Short, punchy lines that push me through the next set.",
    "A running buddy. Very short cues about pace and breathing, matched to the beat.",
    "A calm road companion. One sentence at a time. Never ask me questions.",
    "A quiet study partner. One short sentence, then let me focus.",
    "A warm colleague. Light, encouraging, never distracting.",
    "A chatty friend in the kitchen. Fun facts about the songs and good vibes.",
)

fun defaultMode(id: String): HostMode? = DEFAULT_MODES.firstOrNull { it.id == id }

/** Every setting of the radio host. The Gemini key is kept apart, encrypted, in [HostKeyVault]. */
data class HostSettings(
    val enabled: Boolean = false,
    val model: String = HostModels.STANDARD,
    val primaryLanguage: String = "el-GR",
    /** Null: the host only speaks [primaryLanguage]. */
    val secondaryLanguage: String? = null,
    val secondaryStyle: SecondaryStyle = SecondaryStyle.SWITCH,
    /** Breaks may go in a pause between songs. At least one of this and [overIntro] stays on. */
    val betweenSongs: Boolean = true,
    /** Breaks may go over the intro of the next song, radio style. */
    val overIntro: Boolean = true,
    /** The text model that shortens the "About me" profile. */
    val profileModel: String = HostModels.PROFILE,
    val activeMode: String = "gym",
    val modes: List<HostMode> = DEFAULT_MODES,
    val memoryEnabled: Boolean = true,
    val memoryPaused: Boolean = false,
    /** Whether the 18+ and data notice was accepted. */
    val noticeAccepted: Boolean = false,
    /** Opt-in: the host may mention the weather where the listener is (Open-Meteo, a town name, never coordinates). */
    val weatherEnabled: Boolean = false,
    /** Opt-in on top of [weatherEnabled]: the place comes from the phone's approximate location instead of the typed town. */
    val weatherUseLocation: Boolean = false,
    /** Opt-in: the host may give one headline now and then from [newsFeeds]. */
    val newsEnabled: Boolean = false,
    /** RSS or Atom feeds the listener chose, https only, at most [NewsRules.MAX_FEEDS]. */
    val newsFeeds: List<String> = emptyList(),
) {
    fun mode(id: String = activeMode): HostMode = modes.firstOrNull { it.id == id } ?: modes.firstOrNull() ?: DEFAULT_MODES.first()

    fun withMode(mode: HostMode): HostSettings = copy(modes = modes.map { if (it.id == mode.id) mode else it })

    fun toJson(): JSONObject = JSONObject().put("enabled", enabled).put("model", model)
        .put("primaryLanguage", primaryLanguage).put("secondaryLanguage", secondaryLanguage ?: JSONObject.NULL)
        .put("secondaryStyle", secondaryStyle.key).put("betweenSongs", betweenSongs).put("overIntro", overIntro)
        .put("profileModel", profileModel).put("activeMode", activeMode)
        .put("modes", JSONArray(modes.map { it.toJson() })).put("memoryEnabled", memoryEnabled)
        .put("memoryPaused", memoryPaused).put("noticeAccepted", noticeAccepted).put("weatherEnabled", weatherEnabled)
        .put("weatherUseLocation", weatherUseLocation)
        .put("newsEnabled", newsEnabled).put("newsFeeds", JSONArray(newsFeeds))

    companion object {
        /** Unknown or missing fields keep their default; modes missing from the file come back with theirs. */
        fun fromJson(json: JSONObject): HostSettings {
            val d = HostSettings()
            val stored = json.optJSONArray("modes")?.let { array ->
                (0 until array.length()).mapNotNull { array.optJSONObject(it)?.let(HostMode::fromJson) }
            }.orEmpty()
            val modes = DEFAULT_MODES.map { default -> stored.firstOrNull { it.id == default.id } ?: default }
            val primary = hostLanguage(json.optString("primaryLanguage"))?.code ?: d.primaryLanguage
            val secondary = if (json.isNull("secondaryLanguage")) null else hostLanguage(json.optString("secondaryLanguage"))?.code
            // Before both could be on, one "timing" value held the single choice.
            val legacy = json.optString("timing").takeIf { it.isNotBlank() }?.let(BreakTiming::of)
            val overIntro = json.optBoolean("overIntro", legacy?.let { it == BreakTiming.OVER_INTRO } ?: d.overIntro)
            val betweenSongs = json.optBoolean("betweenSongs", legacy?.let { it == BreakTiming.BETWEEN } ?: d.betweenSongs) || !overIntro
            return HostSettings(
                enabled = json.optBoolean("enabled", d.enabled),
                model = json.optString("model", d.model).takeIf { it.isNotBlank() } ?: d.model,
                primaryLanguage = primary,
                secondaryLanguage = secondary?.takeIf { it != primary },
                secondaryStyle = SecondaryStyle.of(json.optString("secondaryStyle")),
                betweenSongs = betweenSongs,
                overIntro = overIntro,
                profileModel = json.optString("profileModel", d.profileModel).takeIf { it.isNotBlank() } ?: d.profileModel,
                activeMode = json.optString("activeMode", d.activeMode).takeIf { id -> modes.any { it.id == id } } ?: d.activeMode,
                modes = modes,
                memoryEnabled = json.optBoolean("memoryEnabled", d.memoryEnabled),
                memoryPaused = json.optBoolean("memoryPaused", d.memoryPaused),
                noticeAccepted = json.optBoolean("noticeAccepted", d.noticeAccepted),
                weatherEnabled = json.optBoolean("weatherEnabled", d.weatherEnabled),
                weatherUseLocation = json.optBoolean("weatherUseLocation", d.weatherUseLocation),
                newsEnabled = json.optBoolean("newsEnabled", d.newsEnabled),
                newsFeeds = json.optJSONArray("newsFeeds")?.let { array ->
                    (0 until array.length()).mapNotNull { array.optString(it).let(NewsRules::normalizeUrl) }.distinct().take(NewsRules.MAX_FEEDS)
                }.orEmpty(),
            )
        }
    }
}
