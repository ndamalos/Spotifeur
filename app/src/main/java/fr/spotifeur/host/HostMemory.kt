package fr.spotifeur.host

import android.content.Context
import fr.spotifeur.data.HistoryEntry
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/** One thing the host knows. [kind] says where it comes from, for the "What the host knows" screen. */
data class MemoryItem(val id: String, val kind: Kind, val text: String, val at: Long) {
    enum class Kind { HISTORY, BREAK, NOTE }
}

/** Builds the memory the host gets, from the listening history and the stored notes. Pure. */
object HostMemoryRules {
    const val KEPT_BREAKS = 10
    const val TOP_ARTISTS = 5
    private const val WINDOW_MS = 30L * 24 * 3600_000

    /** Most played artists of the last 30 days, then the last tracks, minus what the user deleted. */
    fun fromHistory(history: List<HistoryEntry>, hidden: Set<String>, now: Long): List<MemoryItem> {
        val recent = history.filter { !it.fromSpotify && now - it.playedAt in 0..WINDOW_MS }
        val artists = recent.map { it.track.subtitle.trim() }.filter(String::isNotEmpty)
            .groupingBy { it }.eachCount().entries.sortedByDescending { it.value }.take(TOP_ARTISTS)
            .map { (artist, plays) -> MemoryItem("artist:${artist.lowercase()}", MemoryItem.Kind.HISTORY,
                "Often listens to $artist ($plays ${if (plays == 1) "play" else "plays"} in the last 30 days)", now) }
        val lastTracks = recent.take(3).map { entry ->
            MemoryItem("track:${entry.track.id}", MemoryItem.Kind.HISTORY,
                "Recently played \"${entry.track.title}\" by ${entry.track.subtitle}", entry.playedAt)
        }
        return (artists + lastTracks).filter { it.id !in hidden }.distinctBy { it.id }
    }

    /** The text added to the system instruction. Short: the free quota counts every token. */
    fun summary(items: List<MemoryItem>): String = buildString {
        items.filter { it.kind == MemoryItem.Kind.NOTE }.forEach { appendLine("- The listener says: ${it.text}") }
        items.filter { it.kind == MemoryItem.Kind.HISTORY }.forEach { appendLine("- ${it.text}") }
        val breaks = items.filter { it.kind == MemoryItem.Kind.BREAK }.sortedByDescending { it.at }.take(KEPT_BREAKS)
        if (breaks.isNotEmpty()) {
            appendLine("- What you said in your last breaks (say something different):")
            breaks.forEach { appendLine("  - ${it.text.take(160)}") }
        }
    }.trim()
}

/** Notes and break transcripts, kept on the device only, in one small JSON file. */
class HostMemoryStore private constructor(context: Context) {
    private val file = File(context.applicationContext.filesDir, "radio-host-memory.json")
    private val mutable = MutableStateFlow(read())
    /** Stored items (breaks and notes). History items are derived on demand. */
    val items: StateFlow<Stored> = mutable.asStateFlow()

    data class Stored(val items: List<MemoryItem> = emptyList(), val hidden: Set<String> = emptySet())

    @Synchronized fun addBreak(text: String, at: Long = System.currentTimeMillis()) {
        if (text.isBlank()) return
        val breaks = (mutable.value.items.filter { it.kind == MemoryItem.Kind.BREAK } +
            MemoryItem("break:$at", MemoryItem.Kind.BREAK, text.trim(), at)).sortedByDescending { it.at }.take(HostMemoryRules.KEPT_BREAKS)
        write(mutable.value.copy(items = mutable.value.items.filter { it.kind != MemoryItem.Kind.BREAK } + breaks))
    }

    @Synchronized fun addNote(text: String, at: Long = System.currentTimeMillis()) {
        if (text.isBlank()) return
        write(mutable.value.copy(items = mutable.value.items + MemoryItem("note:$at", MemoryItem.Kind.NOTE, text.trim().take(200), at)))
    }

    /** Removes a stored item, or hides a history item so it is not derived again. */
    @Synchronized fun forget(id: String) {
        val stored = mutable.value
        write(if (stored.items.any { it.id == id }) stored.copy(items = stored.items.filter { it.id != id })
            else stored.copy(hidden = stored.hidden + id))
    }

    @Synchronized fun forgetEverything(historyIds: Collection<String>) = write(Stored(hidden = historyIds.toSet()))

    private fun write(stored: Stored) {
        mutable.value = stored
        val json = JSONObject()
            .put("items", JSONArray(stored.items.map { JSONObject().put("id", it.id).put("kind", it.kind.name).put("text", it.text).put("at", it.at) }))
            .put("hidden", JSONArray(stored.hidden.toList()))
        runCatching { file.writeText(json.toString()) }
    }

    private fun read(): Stored = runCatching {
        val json = JSONObject(file.readText())
        val array = json.optJSONArray("items") ?: JSONArray()
        val items = (0 until array.length()).mapNotNull { index ->
            val item = array.optJSONObject(index) ?: return@mapNotNull null
            val kind = runCatching { MemoryItem.Kind.valueOf(item.optString("kind")) }.getOrNull() ?: return@mapNotNull null
            MemoryItem(item.optString("id"), kind, item.optString("text"), item.optLong("at"))
        }
        val hidden = json.optJSONArray("hidden")?.let { h -> (0 until h.length()).map { h.optString(it) }.toSet() }.orEmpty()
        Stored(items, hidden)
    }.getOrDefault(Stored())

    companion object {
        @Volatile private var instance: HostMemoryStore? = null
        fun get(context: Context): HostMemoryStore = instance ?: synchronized(this) {
            instance ?: HostMemoryStore(context).also { instance = it }
        }
    }
}
