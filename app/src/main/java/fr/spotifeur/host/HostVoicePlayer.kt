package fr.spotifeur.host

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Where a break's samples go. Writes run on a background thread; everything else on the caller's. */
internal interface VoiceSink {
    /** Size of one write, in bytes. */
    val chunkBytes: Int
    /** Frames the hardware has played so far. */
    val framesPlayed: Int
    fun start()
    /** Blocks until written; returns the number of bytes accepted, or a negative error. */
    fun write(pcm: ByteArray, offset: Int, length: Int): Int
    fun close()
}

/**
 * Plays one break. The clip goes through its own AudioTrack with media usage and does not ask for
 * audio focus: the music player keeps focus and is only made quieter while the host speaks.
 *
 * Only the blocking sample writes leave the caller's thread. [play]'s `shouldContinue` check reads the
 * music player, which must only be touched on its application thread, so it runs where [play] was called.
 */
internal class HostVoicePlayer(
    private val inCall: () -> Boolean,
    private val openSink: () -> VoiceSink,
    private val writeDispatcher: CoroutineDispatcher = Dispatchers.IO,
) {
    constructor(audioManager: AudioManager) : this({ inCall(audioManager) }, ::AudioTrackSink)

    @Volatile private var playing: VoiceSink? = null

    /** Plays [pcm] to the end, or until [stop], cancellation or a false [shouldContinue]. Returns false if it was cut short. */
    suspend fun play(pcm: ByteArray, shouldContinue: () -> Boolean): Boolean = coroutineScope {
        val frames = pcm.size / 2
        if (frames == 0) return@coroutineScope true
        val sink = withContext(writeDispatcher) { openSink() }
        playing = sink
        // Silence after the clip lets the last real samples leave the buffer before the head stops.
        val padded = pcm.copyOf(frames * 2 + sink.chunkBytes)
        // Started before any write: a blocking write into a stopped stream would never return.
        try { sink.start() } catch (e: Throwable) {
            playing = null
            withContext(NonCancellable + writeDispatcher) { runCatching { sink.close() } }
            throw e
        }
        val writer = launch(writeDispatcher) {
            var offset = 0
            while (offset < padded.size && isActive && playing === sink) {
                val written = sink.write(padded, offset, minOf(sink.chunkBytes, padded.size - offset))
                if (written <= 0) break
                offset += written
            }
        }
        val deadline = System.currentTimeMillis() + frames * 1_000L / GeminiLive.SAMPLE_RATE + END_SLACK_MS
        try {
            while (playing === sink && sink.framesPlayed < frames) {
                if (!shouldContinue() || inCall()) return@coroutineScope false
                if (System.currentTimeMillis() > deadline) break
                delay(POLL_MS)
            }
            playing === sink
        } finally {
            withContext(NonCancellable) {
                if (playing === sink) playing = null
                writer.cancelAndJoin()
                withContext(writeDispatcher) { runCatching { sink.close() } }
            }
        }
    }

    fun stop() { playing = null }

    private companion object {
        const val POLL_MS = 100L
        const val END_SLACK_MS = 3_000L

        fun inCall(audioManager: AudioManager): Boolean = audioManager.mode == AudioManager.MODE_IN_CALL ||
            audioManager.mode == AudioManager.MODE_IN_COMMUNICATION || audioManager.mode == AudioManager.MODE_RINGTONE
    }
}

/** A streaming AudioTrack: a static one would need the whole clip in shared memory, which some devices refuse for long breaks. */
private class AudioTrackSink : VoiceSink {
    private val minBuffer = AudioTrack.getMinBufferSize(GeminiLive.SAMPLE_RATE, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT)
    override val chunkBytes = (if (minBuffer > 0) minBuffer else GeminiLive.SAMPLE_RATE / 5) and 1.inv()
    private val track = AudioTrack.Builder()
        .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
        .setAudioFormat(AudioFormat.Builder().setSampleRate(GeminiLive.SAMPLE_RATE)
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT).setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build())
        .setTransferMode(AudioTrack.MODE_STREAM).setBufferSizeInBytes(chunkBytes * 2).build()

    override val framesPlayed: Int get() = track.playbackHeadPosition
    override fun start() = track.play()
    override fun write(pcm: ByteArray, offset: Int, length: Int): Int = track.write(pcm, offset, length)
    override fun close() {
        runCatching { track.pause(); track.flush() }
        track.release()
    }
}
