package fr.spotifeur.karaoke

import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.AudioProcessor.AudioFormat
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.log10
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Signal checks of the karaoke path with a fake separator (a test double, not the real model):
 * the fake calls everything under [SPLIT_HZ] accompaniment and everything above it vocals. The
 * checks run on the decoded output, past the start, after a seek, across a track change and when
 * karaoke is switched off mid-song.
 */
@Suppress("DEPRECATION")
class KaraokeProcessorTest {
    private var rate = 44_100
    /** Model bins per hertz: the model always works in 44.1 kHz bins, whatever the decoder gives. */
    private val band = 4096.0 / 44_100

    private class SplitModel(private val splitBin: Int) : StemModel {
        override val frames = 512
        override val bins = 1024
        var calls = 0
        override fun separate(magnitude: FloatArray): Pair<FloatArray, FloatArray> {
            calls++
            val vocals = FloatArray(magnitude.size); val accompaniment = FloatArray(magnitude.size)
            for (i in magnitude.indices) if (i % bins >= splitBin) vocals[i] = magnitude[i] else accompaniment[i] = magnitude[i]
            return vocals to accompaniment
        }
    }

    /** Calls only the bins within [width] of [centerBin] vocals: it finds the voice only where a 44.1 kHz model would. */
    private class BandModel(private val centerBin: Int, private val width: Int) : StemModel {
        override val frames = 512
        override val bins = 1024
        override fun separate(magnitude: FloatArray): Pair<FloatArray, FloatArray> {
            val vocals = FloatArray(magnitude.size); val accompaniment = FloatArray(magnitude.size)
            for (i in magnitude.indices) if (kotlin.math.abs(i % bins - centerBin) <= width) vocals[i] = magnitude[i] else accompaniment[i] = magnitude[i]
            return vocals to accompaniment
        }
    }

    /** Like [SplitModel], but its single top bin says accompaniment: a noisy edge bin. */
    private class NoisyTopModel(private val splitBin: Int) : StemModel {
        override val frames = 512
        override val bins = 1024
        override fun separate(magnitude: FloatArray): Pair<FloatArray, FloatArray> {
            val vocals = FloatArray(magnitude.size); val accompaniment = FloatArray(magnitude.size)
            for (i in magnitude.indices) {
                val b = i % bins
                if (b >= splitBin && b != bins - 1) vocals[i] = magnitude[i] else accompaniment[i] = magnitude[i]
            }
            return vocals to accompaniment
        }
    }

    /**
     * Like [SplitModel], but it gets the last [EDGE] frames it is shown wrong and calls them all
     * vocals, as a real network is weakest at the edge of what it sees.
     */
    private class EdgeModel(private val splitBin: Int) : StemModel {
        override val frames = 512
        override val bins = 1024
        override fun separate(magnitude: FloatArray): Pair<FloatArray, FloatArray> {
            val vocals = FloatArray(magnitude.size); val accompaniment = FloatArray(magnitude.size)
            for (c in 0 until 2) {
                var used = 0
                for (t in 0 until frames) if ((0 until bins).any { magnitude[(c * frames + t) * bins + it] != 0f }) used = t + 1
                for (t in 0 until frames) for (b in 0 until bins) {
                    val i = (c * frames + t) * bins + b
                    if (b >= splitBin || t >= used - EDGE) vocals[i] = magnitude[i] else accompaniment[i] = magnitude[i]
                }
            }
            return vocals to accompaniment
        }
    }

    private var model: StemModel = SplitModel((SPLIT_HZ * band).toInt())
    private var on = true
    private fun processor() = KaraokeProcessor({ if (on) model else null }, worker = { it.run() })

    /** A song: accompaniment at 220 Hz and a "voice" at 1500 Hz, stereo. */
    private fun song(seconds: Double, startFrame: Int = 0): ShortArray {
        val frames = (seconds * rate).toInt()
        return ShortArray(frames * 2) { i ->
            val t = (startFrame + i / 2).toDouble() / rate
            ((0.3 * sin(2 * PI * ACCOMPANIMENT_HZ * t) + 0.3 * sin(2 * PI * VOICE_HZ * t + (i % 2))) * 32767).toInt().toShort()
        }
    }

    private fun run(processor: KaraokeProcessor, input: ShortArray, end: Boolean = true, chunkFrames: Int = 4096): ShortArray {
        val out = ArrayList<Short>(input.size)
        var at = 0
        var guard = 0
        fun drain() {
            while (true) {
                val b = processor.output.order(ByteOrder.LITTLE_ENDIAN)
                if (!b.hasRemaining()) break
                // Separated audio comes in small pieces, so the sink keeps passing input meanwhile.
                if (on) check(b.remaining() <= KaraokeProcessor.MAX_OUTPUT_FRAMES * 4) { "output piece of ${b.remaining()} bytes" }
                while (b.remaining() >= 2) out.add(b.short)
            }
        }
        while (at < input.size) {
            val count = minOf(chunkFrames * 2, input.size - at)
            val buffer = ByteBuffer.allocateDirect(count * 2).order(ByteOrder.LITTLE_ENDIAN)
            for (i in 0 until count) buffer.putShort(input[at + i]); buffer.flip()
            while (buffer.hasRemaining()) {
                val before = buffer.remaining()
                processor.queueInput(buffer)
                at += (before - buffer.remaining()) / 2
                drain()
                check(++guard < 1_000_000) { "no progress" }
            }
        }
        if (end) { processor.queueEndOfStream(); while (!processor.isEnded) { drain(); check(++guard < 1_000_000) { "never ended" } } }
        drain()
        return out.toShortArray()
    }

    private fun configured() = processor().apply { configure(AudioFormat(rate, 2, C.ENCODING_PCM_16BIT)); flush() }

    /** Level of [hz] in the left channel of [pcm] between two times, in dB re full scale. */
    private fun level(pcm: ShortArray, hz: Double, from: Double, to: Double): Double {
        val a = (from * rate).toInt(); val b = (to * rate).toInt()
        var re = 0.0; var im = 0.0
        for (i in a until b) {
            val x = pcm[i * 2] / 32768.0
            re += x * cos(2 * PI * hz * i / rate); im += x * sin(2 * PI * hz * i / rate)
        }
        val amplitude = 2 * sqrt(re * re + im * im) / (b - a)
        return 20 * log10(amplitude + 1e-12)
    }

    private fun assertKaraoke(pcm: ShortArray, from: Double, to: Double, label: String) {
        val voice = level(pcm, VOICE_HZ, from, to)
        val accompaniment = level(pcm, ACCOMPANIMENT_HZ, from, to)
        val original = 20 * log10(0.3)
        assertTrue("$label: voice still at $voice dB", voice < original - 40)
        assertTrue("$label: accompaniment at $accompaniment dB, expected about $original", abs(accompaniment - original) < 0.5)
    }

    @Test fun offPassesTheAudioThroughUntouched() {
        on = false
        val input = song(3.0)
        val output = run(configured(), input)
        assertArrayEquals(input, output)
        assertEquals(0, (model as SplitModel).calls)
    }

    @Test fun at48kHzTheModelSeesTheVoiceWhereItWasTrainedToFindIt() {
        rate = 48_000
        // At 48 kHz the 1500 Hz voice falls in our bin 128; the model knows it as its bin 139.
        model = BandModel((VOICE_HZ * band).toInt(), width = 4)
        val input = song(20.0)
        val output = run(configured(), input)
        assertEquals(input.size, output.size)
        assertKaraoke(output, 0.5, 19.5, "48 kHz")
    }

    @Test fun aboveTheModelsBandTheMaskFollowsTheTopBinsNotOneNoisyBin() {
        model = NoisyTopModel((SPLIT_HZ * band).toInt())
        val frames = rate * 15
        val input = ShortArray(frames * 2) { i ->
            val t = (i / 2).toDouble() / rate
            ((0.3 * sin(2 * PI * ACCOMPANIMENT_HZ * t) + 0.3 * sin(2 * PI * SIBILANCE_HZ * t)) * 32767).toInt().toShort()
        }
        val output = run(configured(), input)
        // Copying the one noisy bin would keep it at full level. Bins of near silence in the top band
        // get a mask of about one half from the ratio's epsilon, so expect a strong cut, not a total one.
        assertTrue("sibilance still at ${level(output, SIBILANCE_HZ, 1.0, 14.0)} dB", level(output, SIBILANCE_HZ, 1.0, 14.0) < 20 * log10(0.3) - 30)
        assertTrue(abs(level(output, ACCOMPANIMENT_HZ, 1.0, 14.0) - 20 * log10(0.3)) < 0.5)
    }

    @Test fun batchEdgesLeaveNoGaps() {
        model = EdgeModel((SPLIT_HZ * band).toInt())
        val input = song(40.0)
        val output = run(configured(), input)
        assertEquals(input.size, output.size)
        // Every tenth of a second keeps the accompaniment, across all the batch boundaries.
        var t = 0.5
        while (t < 38.0) {
            val accompaniment = level(output, ACCOMPANIMENT_HZ, t, t + 0.1)
            assertTrue("accompaniment at $accompaniment dB at $t s", abs(accompaniment - 20 * log10(0.3)) < 1.0)
            t += 0.1
        }
        assertKaraoke(output, 0.5, 38.0, "whole song")
    }

    @Test fun removesTheVoiceAndKeepsTheMusicInPlace() {
        val input = song(30.0)
        val output = run(configured(), input)
        assertEquals("one output frame for each input frame", input.size, output.size)
        assertKaraoke(output, 0.5, 29.5, "whole song")
        assertKaraoke(output, 12.0, 13.0, "across the first batch boundary")
        // No shift: the output follows the accompaniment sample for sample.
        var error = 0.0
        for (i in rate * 10 until rate * 11) error = maxOf(error, abs(output[i * 2] / 32768.0 - 0.3 * sin(2 * PI * ACCOMPANIMENT_HZ * i / rate)))
        assertTrue("max error $error", error < 0.01)
    }

    @Test fun startsAgainCleanlyAfterASeek() {
        val processor = configured()
        run(processor, song(8.0), end = false)
        processor.flush() // what the sink does on a seek
        val after = song(20.0, startFrame = rate * 60)
        val output = run(processor, after)
        assertEquals(after.size, output.size)
        assertKaraoke(output, 0.5, 19.5, "after the seek")
    }

    @Test fun carriesOnAcrossATrackChange() {
        val processor = configured()
        val first = song(14.0)
        val firstOut = run(processor, first)
        assertEquals("the end of the first song is all there", first.size, firstOut.size)
        assertKaraoke(firstOut, 13.0, 13.9, "end of the first song")
        processor.configure(AudioFormat(rate, 2, C.ENCODING_PCM_16BIT)); processor.flush()
        val second = song(10.0, startFrame = 12345)
        val secondOut = run(processor, second)
        assertEquals(second.size, secondOut.size)
        assertKaraoke(secondOut, 0.0 + 0.1, 9.9, "second song")
    }

    @Test fun switchingOffMidSongLosesNothing() {
        val processor = configured()
        val input = song(20.0)
        val half = input.size / 2
        val firstOut = run(processor, input.copyOfRange(0, half), end = false)
        on = false
        val secondOut = run(processor, input.copyOfRange(half, input.size))
        val output = firstOut + secondOut
        assertEquals(input.size, output.size)
        assertKaraoke(output, 1.0, 9.5, "before switching off")
        // After the switch the voice is back.
        assertTrue(level(output, VOICE_HZ, 12.0, 19.0) > 20 * log10(0.3) - 1)
    }

    @Test fun monoAndFloatWork() {
        val processor = processor().apply { configure(AudioFormat(rate, 1, C.ENCODING_PCM_FLOAT)); flush() }
        val frames = rate * 15
        val input = FloatArray(frames) { (0.3 * sin(2 * PI * ACCOMPANIMENT_HZ * it / rate) + 0.3 * sin(2 * PI * VOICE_HZ * it / rate)).toFloat() }
        val buffer = ByteBuffer.allocateDirect(frames * 4).order(ByteOrder.LITTLE_ENDIAN)
        input.forEach(buffer::putFloat); buffer.flip()
        val out = ArrayList<Float>()
        var guard = 0
        while (buffer.hasRemaining()) {
            processor.queueInput(buffer)
            val b = processor.output.order(ByteOrder.LITTLE_ENDIAN); while (b.remaining() >= 4) out.add(b.float)
            check(++guard < 100_000)
        }
        processor.queueEndOfStream()
        while (!processor.isEnded) { val b = processor.output.order(ByteOrder.LITTLE_ENDIAN); while (b.remaining() >= 4) out.add(b.float); check(++guard < 100_000) }
        assertEquals(frames, out.size)
        val stereo = ShortArray(frames * 2) { (out[it / 2] * 32767).toInt().toShort() }
        assertKaraoke(stereo, 0.5, 14.5, "mono float")
    }

    @Test fun theFftRoundTrips() {
        val fft = Fft(4096)
        val re = FloatArray(4096) { sin(it * 0.37f) + 0.25f }; val im = FloatArray(4096)
        val copy = re.copyOf()
        fft.transform(re, im, inverse = false); fft.transform(re, im, inverse = true)
        for (i in re.indices) assertEquals(copy[i], re[i], 1e-4f)
    }

    private companion object {
        const val ACCOMPANIMENT_HZ = 220.0
        const val VOICE_HZ = 1500.0
        const val SPLIT_HZ = 700.0
        const val SIBILANCE_HZ = 15_000.0
        const val EDGE = 8
    }
}

private val AudioProcessor.output: ByteBuffer get() = getOutput()
