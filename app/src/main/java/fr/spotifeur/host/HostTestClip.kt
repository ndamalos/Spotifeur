package fr.spotifeur.host

import kotlin.math.PI
import kotlin.math.sin

/** A synthetic clip in the Gemini Live output format (24 kHz, mono, 16-bit little-endian), for debug builds and tests. */
internal object HostTestClip {
    const val TONE_HZ = 440.0

    fun pcm(seconds: Int): ByteArray {
        val frames = GeminiLive.SAMPLE_RATE * seconds
        val out = ByteArray(frames * 2)
        for (i in 0 until frames) {
            // A tone that rises and falls four times a second, roughly like speech syllables.
            val envelope = 0.5 * (1 - kotlin.math.cos(2 * PI * 4 * i / GeminiLive.SAMPLE_RATE))
            val sample = (sin(2 * PI * TONE_HZ * i / GeminiLive.SAMPLE_RATE) * envelope * 12_000).toInt()
            out[2 * i] = (sample and 0xFF).toByte()
            out[2 * i + 1] = (sample shr 8 and 0xFF).toByte()
        }
        return out
    }
}
