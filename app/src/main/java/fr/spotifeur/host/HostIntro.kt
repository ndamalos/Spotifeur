package fr.spotifeur.host

import android.content.Context
import androidx.media3.common.MediaItem
import fr.spotifeur.data.model.Lyrics
import fr.spotifeur.data.model.Song
import fr.spotifeur.data.preferences.SettingsStore
import fr.spotifeur.data.repository.LyricsRepository

/**
 * How long a song plays before the singing starts, from its synced lyrics: the lyrics the app
 * already saved, else LRCLIB when the lyrics fallback setting allows it. Null when unknown
 * (no synced lyrics, an instrumental, offline).
 */
internal class HostIntro(private val context: Context) {
    private val lyrics by lazy { LyricsRepository(context) }
    private val known = mutableMapOf<String, Long?>()

    suspend fun introMs(item: MediaItem): Long? {
        known[item.mediaId]?.let { return it }
        if (item.mediaId in known) return null
        val metadata = item.mediaMetadata
        val song = Song(id = item.mediaId, title = metadata.title?.toString().orEmpty(), artist = metadata.artist?.toString().orEmpty(),
            album = metadata.albumTitle?.toString().orEmpty(), duration = metadata.durationMs ?: 0L)
        val found = runCatching {
            lyrics.cached(song.id)
                ?: if (song.title.isNotBlank() && song.duration > 0 && SettingsStore.get(context).settings.value.lyricsFallback) lyrics.fromLrcLib(song) else null
        }.getOrNull()
        return firstVocalMs(found).also { if (known.size > 200) known.clear(); known[item.mediaId] = it }
    }

    companion object {
        /** The time of the first sung line; lines of only symbols (♪, ...) do not count. */
        fun firstVocalMs(lyrics: Lyrics?): Long? =
            lyrics?.synced?.firstOrNull { line -> line.line.any(Char::isLetterOrDigit) }?.time?.toLong()?.takeIf { it > 0 }
    }
}
