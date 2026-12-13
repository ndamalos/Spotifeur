package fr.spotifeur.host

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class HostMixTest {
    private val rate = 48_000
    private val ramp = 4_800

    /** Steady stereo "music" at [level], [frames] long. */
    private fun music(frames: Int, level: Short = 10_000) = ShortArray(frames * 2) { level }

    @Test fun speechIsResampledToTheMusicRate() {
        val voice = ShortArray(24_000) { (it % 100).toShort() }
        assertEquals(48_000, MixSession.resample(voice, 24_000, 48_000).size)
        assertEquals(44_100, MixSession.resample(voice, 24_000, 44_100).size)
        assertTrue(MixSession.resample(voice, 24_000, 24_000).contentEquals(voice))
    }

    @Test fun musicDucksUnderTheVoiceThenComesBack() {
        val voice = ShortArray(24_000) { 1_000 } // one second of a steady "voice"
        val session = MixSession(voice, rate, 0.25f, ramp)
        val total = 48_000 + ramp + ramp + 4_800
        val samples = music(total)
        session.mix(samples, samples.size, 2)
        fun left(frame: Int) = samples[frame * 2].toInt()
        fun right(frame: Int) = samples[frame * 2 + 1].toInt()
        assertEquals("Starts at full music plus the voice", 11_000, left(0))
        assertEquals("Held at a quarter under the voice", 2_500 + 1_000, left(20_000))
        assertEquals(left(20_000), right(20_000))
        assertEquals("Back to the music alone after the voice and the ramp", 10_000, left(48_000 + ramp + 10))
        assertTrue(session.finished)
    }

    @Test fun skipFadesTheVoiceAndRestoresTheMusicWithoutWaitingForTheEnd() {
        val session = MixSession(ShortArray(240_000) { 1_000 }, rate, 0.25f, ramp) // ten seconds
        val first = music(10_000)
        session.mix(first, first.size, 2)
        assertFalse(session.finished)
        session.skip()
        assertTrue(session.skipped)
        val rest = music(20_000)
        session.mix(rest, rest.size, 2)
        assertEquals("Voice gone and music back long before the ten seconds", 10_000, rest[(15_000) * 2].toInt())
        assertTrue(session.finished)
    }

    @Test fun mixingNeverWrapsAround() {
        val session = MixSession(ShortArray(2_400) { Short.MAX_VALUE }, rate, 1f, 1)
        val samples = ShortArray(200) { Short.MAX_VALUE }
        session.mix(samples, samples.size, 1)
        assertTrue(samples.all { it == Short.MAX_VALUE })
    }

    @Test fun pcmBytesAreLittleEndian() {
        val shorts = MixSession.fromPcm(byteArrayOf(0x34, 0x12, 0xFF.toByte(), 0xFF.toByte()))
        assertEquals(0x1234, shorts[0].toInt())
        assertEquals(-1, shorts[1].toInt())
    }
}
