package fr.spotifeur.host

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.util.Log
import androidx.core.content.ContextCompat
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import fr.spotifeur.BuildConfig
import fr.spotifeur.data.ListeningHistoryStore
import fr.spotifeur.data.NetworkMonitor
import fr.spotifeur.data.diagnostics.DiagnosticLog
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.time.Instant
import java.time.ZoneId

/**
 * The radio host, owned by the playback service. About 30 s before a song ends it decides whether
 * the next change carries a break; if so it asks Gemini Live for one short clip. At the change it
 * makes the music quieter (or holds it), plays the clip, then brings the music back. Any failure
 * leaves plain music. "Skip host" stops the clip and never skips the song.
 */
internal class RadioHost(private val context: Context, private val player: Player, private val scope: CoroutineScope) : HostCommands {
    private val settingsStore = HostSettingsStore.get(context)
    private val keys = HostKeyVault.get(context)
    private val memory = HostMemoryStore.get(context)
    private val profiles = HostProfileStore.get(context)
    private val voice = HostVoicePlayer(context.getSystemService(AudioManager::class.java))
    private var state = BreakState()
    private var decidedFor: String? = null
    private var fetch: Job? = null
    private var prepared: Prepared? = null
    private var breakJob: Job? = null
    private var quotaStrikes = 0
    private var lastItemId: String? = null

    /** A clip ready for the change from [afterId] to [beforeId]. */
    private class Prepared(val afterId: String, val beforeId: String?, val pcm: ByteArray, val transcript: String, val createdAt: Long,
        val timing: BreakTiming)

    private val listener = object : Player.Listener {
        override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
            try { onTransition(mediaItem, reason) } catch (e: Exception) { report("transition", e) }
        }
    }

    fun start() {
        HostRuntime.commands = this
        lastItemId = player.currentMediaItem?.mediaId
        player.addListener(listener)
        scope.launch {
            while (true) {
                delay(1_000)
                runCatching { watchEnding() }.onFailure { Log.w(TAG, "host watch failed", it) }
            }
        }
    }

    fun close() {
        player.removeListener(listener)
        if (HostRuntime.commands === this) HostRuntime.commands = null
        fetch?.cancel(); breakJob?.cancel(); voice.stop()
        HostRuntime.update { it.copy(onAir = false, preparing = false) }
    }

    private fun available(settings: HostSettings): Boolean = unavailableReason(settings) == null

    /** Why the host cannot talk right now, or null when it can. */
    private fun unavailableReason(settings: HostSettings): String? {
        val status = HostRuntime.status.value
        return when {
            !settings.enabled || !settings.noticeAccepted -> "off"
            !keys.hasKey.value -> "no-key"
            status.keyRefused -> "key-refused"
            System.currentTimeMillis() < status.restingUntil -> "resting"
            BuildConfig.FORCE_OFFLINE || !NetworkMonitor.online.value -> "offline"
            else -> null
        }
    }

    private fun watchEnding() {
        val settings = settingsStore.settings.value
        val item = player.currentMediaItem ?: return
        val duration = player.duration
        if (!player.isPlaying || duration == C.TIME_UNSET || duration <= 0) return
        if (duration - player.currentPosition > PREPARE_AHEAD_MS || decidedFor == item.mediaId) return
        decidedFor = item.mediaId
        val now = System.currentTimeMillis()
        state = state.copy(quietUntil = HostRuntime.status.value.quietUntil)
        val unavailable = unavailableReason(settings)
        val due = unavailable == null && BreakScheduler.isDue(settings.mode(), state, now)
        note("decision mode=${settings.activeMode} due=$due reason=${unavailable ?: BreakScheduler.reason(settings.mode(), state, now)} " +
            "between=${settings.betweenSongs} intro=${settings.overIntro}")
        if (!due) return
        val nextIndex = player.nextMediaItemIndex
        val next = if (nextIndex == C.INDEX_UNSET) null else player.getMediaItemAt(nextIndex)
        fetch?.cancel()
        fetch = scope.launch { guarded("prepare") { prepare(settings, item, next) } }
    }

    private suspend fun prepare(settings: HostSettings, ending: MediaItem, next: MediaItem?) {
        val timing = BreakScheduler.timingFor(settings, state.breaksPlayed, hasNext = next != null)
        if (BuildConfig.DEBUG && withContext(Dispatchers.IO) { File(context.filesDir, DEBUG_CLIP_FLAG).exists() }) {
            // Debug builds only: a synthetic clip stands in for Gemini, to test breaks without a key.
            prepared = Prepared(ending.mediaId, next?.mediaId, HostTestClip.pcm(DEBUG_CLIP_SECONDS), "", System.currentTimeMillis(), timing)
            note("ready synthetic ${DEBUG_CLIP_SECONDS}s timing=${timing.key}")
            return
        }
        val apiKey = withContext(Dispatchers.IO) { keys.read() } ?: return
        HostRuntime.update { it.copy(preparing = true) }
        try {
            val mode = settings.mode()
            val language = BreakScheduler.languageFor(settings, state.breaksPlayed)
            val now = System.currentTimeMillis()
            val clock = Instant.ofEpochMilli(now).atZone(ZoneId.systemDefault())
            val remembers = settings.memoryEnabled && !settings.memoryPaused
            val memoryText = if (remembers) withContext(Dispatchers.IO) { memorySummary(now) } else ""
            // Only the shortened profile (or its first part) goes in a break, never the whole pasted text.
            val profileText = if (remembers) profiles.profile.value.forPrompt else ""
            val breakContext = BreakContext(ending.asHostTrack(), next?.asHostTrack(), "%02d:%02d".format(clock.hour, clock.minute),
                HostPrompt.partOfDay(clock.hour), timing == BreakTiming.OVER_INTRO)
            val mixing = settings.secondaryStyle == SecondaryStyle.MIX && settings.secondaryLanguage != null
            var request = LiveRequest(settings.model, mode.voice, language.takeUnless { mixing },
                HostPrompt.systemInstruction(settings, mode, language, memoryText, profileText), HostPrompt.userTurn(breakContext))
            var result = GeminiLive.generate(apiKey, request)
            if (result is LiveResult.Failed && result.failure == LiveFailure.MODEL_NOT_FOUND && request.model != HostModels.STANDARD) {
                settingsStore.update { it.copy(model = HostModels.STANDARD) }
                request = request.copy(model = HostModels.STANDARD)
                result = GeminiLive.generate(apiKey, request)
            }
            when (result) {
                is LiveResult.Audio -> {
                    note("ready ${"%.1f".format(result.pcm.size / 2f / GeminiLive.SAMPLE_RATE)}s firstAudio=${result.firstAudioMs}ms " +
                        "total=${result.totalMs}ms model=${request.model} voice=${request.voice} timing=${timing.key}")
                    quotaStrikes = 0
                    prepared = Prepared(ending.mediaId, next?.mediaId, result.pcm, result.transcript, System.currentTimeMillis(), timing)
                }
                is LiveResult.Failed -> onFailure(result)
            }
        } finally {
            HostRuntime.update { it.copy(preparing = false) }
        }
    }

    private fun onFailure(result: LiveResult.Failed) {
        note("not ready ${result.failure} ${result.detail.take(80)}")
        when (result.failure) {
            LiveFailure.INVALID_KEY -> HostRuntime.update { it.copy(keyRefused = true) }
            // A per-minute limit clears quickly; three in a row means the daily quota is used.
            LiveFailure.QUOTA -> if (++quotaStrikes >= 3) {
                HostRuntime.update { it.copy(restingUntil = HostQuota.resetAfter(Instant.now()).toEpochMilli()) }
                quotaStrikes = 0
            } else HostRuntime.update { it.copy(restingUntil = System.currentTimeMillis() + QUOTA_BACKOFF_MS) }
            else -> Unit
        }
    }

    private fun memorySummary(now: Long): String {
        val history = runCatching { ListeningHistoryStore(context).apply { load() }.entries.value }.getOrDefault(emptyList())
        val stored = memory.items.value
        return HostMemoryRules.summary(stored.items + HostMemoryRules.fromHistory(history, stored.hidden, now))
    }

    private fun onTransition(item: MediaItem?, reason: Int) {
        val previous = lastItemId
        lastItemId = item?.mediaId
        decidedFor = null
        val settings = settingsStore.settings.value
        val clip = prepared
        prepared = null
        if (breakJob?.isActive == true) { voice.stop(); HostMix.skip(); breakJob?.cancel() }
        val now = System.currentTimeMillis()
        val skip = when {
            clip == null -> if (fetch?.isActive == true) "still-preparing" else null
            reason != Player.MEDIA_ITEM_TRANSITION_REASON_AUTO -> "not-auto reason=$reason"
            clip.afterId != previous || clip.beforeId != item?.mediaId -> "queue-changed"
            now - clip.createdAt >= STALE_MS -> "stale"
            else -> unavailableReason(settings)
        }
        val play = clip != null && skip == null
        if (!play) fetch?.cancel()
        state = BreakScheduler.afterTransition(settings.mode(), state, hadBreak = play, now = now)
        if (clip != null || skip != null) note(if (play) "transition play timing=${clip!!.timing.key}" else "transition no break: $skip")
        if (play && clip != null) breakJob = scope.launch { guarded("break") { playBreak(clip, clip.timing, item?.mediaId) } }
    }

    private suspend fun playBreak(clip: Prepared, timing: BreakTiming, trackId: String?) {
        val settings = settingsStore.settings.value
        HostRuntime.update { it.copy(onAir = true) }
        try {
            val outcome = when {
                // Mixed into the music in the player's own sink: pauses, calls and voice messages hold the voice too.
                timing == BreakTiming.OVER_INTRO && HostMix.available -> mixIntoMusic(clip, trackId)
                timing == BreakTiming.OVER_INTRO -> overIntroSeparately(clip, trackId)
                else -> betweenSongs(clip, trackId)
            }
            note("break $outcome timing=${timing.key}")
            if (settings.memoryEnabled && !settings.memoryPaused && clip.transcript.isNotBlank()) {
                withContext(Dispatchers.IO) { memory.addBreak(clip.transcript) }
            }
        } finally {
            withContext(NonCancellable) { HostRuntime.update { it.copy(onAir = false) } }
        }
    }

    private suspend fun mixIntoMusic(clip: Prepared, trackId: String?): String {
        val session = HostMix.start(clip.pcm, DUCKED, RAMP_MS.toInt()) ?: return overIntroSeparately(clip, trackId)
        try {
            // The session advances only as the music plays, so this waits through pauses.
            while (!session.finished) {
                if (player.currentMediaItem?.mediaId != trackId) { session.skip(); return "song-changed" }
                if (HostMix.sampleRate != session.sampleRate) return "format-changed"
                delay(POLL_MS)
            }
            return if (session.skipped) "skipped" else "complete"
        } finally {
            HostMix.clear(session)
        }
    }

    /** The voice on its own AudioTrack over the ducked music, when the sink cannot mix (float output). */
    private suspend fun overIntroSeparately(clip: Prepared, trackId: String?): String {
        val originalVolume = player.volume
        var unplugged = false
        val noisy = noisyReceiver { unplugged = true }
        try {
            ramp(originalVolume, originalVolume * DUCKED)
            // A lost audio focus (call, voice message) suppresses the music: the voice stops with it.
            val complete = voice.play(clip.pcm) {
                player.playWhenReady && player.playbackSuppressionReason == Player.PLAYBACK_SUPPRESSION_REASON_NONE &&
                    player.currentMediaItem?.mediaId == trackId && !unplugged
            }
            return if (complete) "complete separate" else "stopped separate"
        } finally {
            withContext(NonCancellable) {
                try { ramp(player.volume, originalVolume) } catch (e: Exception) { runCatching { player.volume = originalVolume }; report("restore", e) }
                runCatching { context.unregisterReceiver(noisy) }
            }
        }
    }

    /**
     * The music holds while the host talks. The voice asks for transient audio focus, so another app
     * that takes focus (a call, a voice message) stops it; the music then resumes when focus allows.
     */
    private suspend fun betweenSongs(clip: Prepared, trackId: String?): String {
        var unplugged = false
        var focusLost = false
        val noisy = noisyReceiver { unplugged = true }
        val audioManager = context.getSystemService(AudioManager::class.java)
        val focus = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
            .setAudioAttributes(android.media.AudioAttributes.Builder().setUsage(android.media.AudioAttributes.USAGE_MEDIA)
                .setContentType(android.media.AudioAttributes.CONTENT_TYPE_SPEECH).build())
            .setOnAudioFocusChangeListener { change -> if (change < 0) { focusLost = true; voice.stop() } }
            .build()
        player.pause()
        try {
            if (audioManager.requestAudioFocus(focus) != AudioManager.AUDIOFOCUS_REQUEST_GRANTED) return "no-focus"
            val complete = voice.play(clip.pcm) { !player.playWhenReady && !unplugged && !focusLost }
            return when {
                complete -> "complete"
                focusLost -> "focus-lost"
                else -> "stopped"
            }
        } finally {
            withContext(NonCancellable) {
                runCatching { audioManager.abandonAudioFocusRequest(focus) }
                runCatching { context.unregisterReceiver(noisy) }
                // Play pressed during the break already resumed the music; unplugged headphones keep it paused.
                try {
                    if (!unplugged && !player.playWhenReady && player.currentMediaItem?.mediaId == trackId) player.play()
                } catch (e: Exception) { report("restore", e) }
            }
        }
    }

    private fun noisyReceiver(onNoisy: () -> Unit): BroadcastReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) { onNoisy(); voice.stop() }
    }.also { ContextCompat.registerReceiver(context, it, IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY), ContextCompat.RECEIVER_NOT_EXPORTED) }

    /** About 400 ms in small steps. The normalization factor stays applied on top, in the audio sink. */
    private suspend fun ramp(from: Float, to: Float) {
        for (step in 1..RAMP_STEPS) {
            player.volume = from + (to - from) * step / RAMP_STEPS
            delay(RAMP_MS / RAMP_STEPS)
        }
    }

    /** The host must never take the app down: a failure ends the break and leaves plain music. */
    private suspend fun guarded(stage: String, block: suspend () -> Unit) {
        try { block() } catch (e: CancellationException) { throw e } catch (e: Exception) { report(stage, e) }
    }

    /** Logcat and the diagnostic report. Never song names, transcripts or the profile. */
    private fun note(message: String) {
        Log.i(TAG, "host $message")
        DiagnosticLog.record("host", message)
    }

    private fun report(stage: String, e: Exception) {
        Log.w(TAG, "host $stage failed", e)
        DiagnosticLog.record("host", "$stage failed ${e.javaClass.simpleName} ${e.message.orEmpty().take(120)}")
    }

    override fun skipBreak() {
        voice.stop()
        HostMix.skip()
        if (!HostRuntime.status.value.onAir) prepared = null
    }

    override fun talkAfterThisSong() {
        state = state.copy(forceNext = true, quietUntil = 0)
        HostRuntime.update { it.copy(quietUntil = 0) }
        // Decide again for the current song, even inside its last 30 seconds.
        decidedFor = null
    }

    override fun quietFor(minutes: Int) {
        val until = System.currentTimeMillis() + minutes * 60_000L
        state = state.copy(quietUntil = until, forceNext = false)
        prepared = null; fetch?.cancel()
        HostRuntime.update { it.copy(quietUntil = until) }
    }

    private fun MediaItem.asHostTrack(): HostTrack = HostTrack(
        mediaMetadata.title?.toString().orEmpty(), mediaMetadata.artist?.toString().orEmpty(), mediaMetadata.albumTitle?.toString().orEmpty())

    private companion object {
        const val TAG = "SpotifeurHost"
        const val PREPARE_AHEAD_MS = 30_000L
        const val STALE_MS = 120_000L
        const val QUOTA_BACKOFF_MS = 120_000L
        const val DUCKED = 0.25f
        const val RAMP_MS = 400L
        const val RAMP_STEPS = 8
        const val POLL_MS = 100L
        const val DEBUG_CLIP_FLAG = "host-debug-synthetic-break"
        const val DEBUG_CLIP_SECONDS = 12
    }
}
