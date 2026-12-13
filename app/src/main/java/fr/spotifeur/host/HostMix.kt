package fr.spotifeur.host

import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor.AudioFormat
import androidx.media3.common.audio.BaseAudioProcessor
import androidx.media3.common.util.UnstableApi
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * One break mixed into the music inside the player's own audio pipeline. The music is ducked to
 * [duckTo] over [rampFrames], the voice is added on top, then the music comes back. Because it runs
 * in the player's sink, a pause, a lost audio focus (a call, a voice message) or a new output device
 * applies to the voice exactly as to the music. Pure arithmetic, so it is unit-tested.
 */
internal class MixSession(voice24k: ShortArray, val sampleRate: Int, private val duckTo: Float, private val rampFrames: Int,
    /** Music frames played untouched before the ramp down, so the voice ends as the singing starts. */
    startDelayFrames: Int = 0) {
    /** The voice at the music's sample rate, mono. */
    private val voice: ShortArray = resample(voice24k, GeminiLive.SAMPLE_RATE, sampleRate)
    /** Negative while waiting for the start; 0 is the start of the ramp down. */
    private var frame = -startDelayFrames.coerceAtLeast(0)
    @Volatile private var skipAt = -1
    val voiceFrames: Int get() = voice.size
    @Volatile var finished = false
        private set
    /** Frames of music that went through, for the diagnostic report. */
    val framesMixed: Int get() = frame.coerceAtLeast(0)

    val skipped: Boolean get() = skipAt >= 0

    /** Fades the voice out at once and brings the music back. */
    fun skip() {
        if (skipAt >= 0) return
        // Skipped before the voice began: nothing was ducked, so nothing to bring back.
        if (frame <= 0) { skipAt = 0; finished = true } else skipAt = frame
    }

    /** Gain of the music at [f]: down, held, then up after the voice (or after a skip). */
    fun musicGain(f: Int): Float {
        val end = endOfVoice()
        return when {
            f < rampFrames -> 1f + (duckTo - 1f) * f / rampFrames
            f < end -> duckTo
            f < end + rampFrames -> duckTo + (1f - duckTo) * (f - end) / rampFrames
            else -> 1f
        }
    }

    private fun endOfVoice(): Int = if (skipAt >= 0) minOf(skipAt, voice.size) else voice.size

    /** Voice sample at [f], with a short fade after a skip so there is no click. */
    fun voiceSample(f: Int): Float {
        if (f >= voice.size) return 0f
        val into = if (skipAt < 0) -1 else f - skipAt
        return when {
            into < 0 -> voice[f].toFloat()
            into >= FADE_FRAMES -> 0f
            else -> voice[f] * (1f - into.toFloat() / FADE_FRAMES)
        }
    }

    /** Mixes interleaved 16-bit [samples] of [channels] channels in place. */
    fun mix(samples: ShortArray, count: Int, channels: Int) {
        var i = 0
        while (i + channels <= count) {
            val waiting = frame < 0 || finished
            val gain = if (waiting) 1f else musicGain(frame)
            val v = if (waiting) 0f else voiceSample(frame)
            for (c in 0 until channels) {
                val mixed = samples[i + c] * gain + v
                samples[i + c] = mixed.coerceIn(Short.MIN_VALUE.toFloat(), Short.MAX_VALUE.toFloat()).toInt().toShort()
            }
            i += channels
            frame++
        }
        if (frame >= 0 && frame >= endOfVoice() + maxOf(rampFrames, FADE_FRAMES)) finished = true
    }

    companion object {
        const val FADE_FRAMES = 2_400

        /** Linear resampling: speech at 24 kHz into the music's rate. */
        fun resample(input: ShortArray, from: Int, to: Int): ShortArray {
            if (from == to || input.isEmpty()) return input.copyOf()
            val length = (input.size.toLong() * to / from).toInt()
            return ShortArray(length) { i ->
                val position = i.toDouble() * from / to
                val left = position.toInt().coerceAtMost(input.size - 1)
                val right = minOf(left + 1, input.size - 1)
                val t = position - left
                (input[left] * (1 - t) + input[right] * t).toInt().toShort()
            }
        }

        fun fromPcm(pcm: ByteArray): ShortArray {
            val shorts = ShortArray(pcm.size / 2)
            ByteBuffer.wrap(pcm).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().get(shorts)
            return shorts
        }
    }
}

/** The bridge between the host (main thread) and the processor (playback thread). */
internal object HostMix {
    /** The music's sample rate while the processor can mix, or 0 (float output, passthrough). */
    @Volatile var sampleRate: Int = 0
        internal set
    @Volatile var session: MixSession? = null
        private set

    val available: Boolean get() = sampleRate > 0

    /** Starts mixing [pcm] (24 kHz mono 16-bit) into the music from the next buffer on. */
    fun start(pcm: ByteArray, duckTo: Float, rampMs: Int, delayMs: Long = 0): MixSession? {
        val rate = sampleRate.takeIf { it > 0 } ?: return null
        val delayFrames = (rate * delayMs / 1000).toInt()
        return MixSession(MixSession.fromPcm(pcm), rate, duckTo, rate * rampMs / 1000, delayFrames).also { session = it }
    }

    fun skip() { session?.skip() }

    fun clear(which: MixSession? = session) { if (session === which) session = null }
}

/** Sits in the player's audio sink; mixes the current [HostMix.session] into the music. */
@UnstableApi
internal class HostMixProcessor : BaseAudioProcessor() {
    private var buffer = ShortArray(0)

    override fun onConfigure(inputAudioFormat: AudioFormat): AudioFormat {
        val usable = inputAudioFormat.encoding == C.ENCODING_PCM_16BIT && inputAudioFormat.channelCount in 1..8
        HostMix.sampleRate = if (usable) inputAudioFormat.sampleRate else 0
        return if (usable) inputAudioFormat else AudioFormat.NOT_SET
    }

    override fun queueInput(inputBuffer: ByteBuffer) {
        val size = inputBuffer.remaining()
        if (size == 0) return
        val output = replaceOutputBuffer(size)
        val session = HostMix.session
        val format = inputAudioFormat
        if (session == null || session.finished || session.sampleRate != format.sampleRate) {
            output.put(inputBuffer).flip()
            return
        }
        val count = size / 2
        if (buffer.size < count) buffer = ShortArray(count)
        inputBuffer.order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().get(buffer, 0, count)
        inputBuffer.position(inputBuffer.position() + count * 2)
        session.mix(buffer, count, format.channelCount)
        output.order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().put(buffer, 0, count)
        output.position(count * 2)
        output.flip()
    }

    /** A seek or a new stream ends the break: the voice belongs to the start of one song. */
    override fun onFlush() { HostMix.session?.skip() }

    override fun onReset() { HostMix.sampleRate = 0 }
}
