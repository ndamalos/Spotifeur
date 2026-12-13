package fr.spotifeur.host

import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.util.Collections
import java.util.concurrent.Executors

class HostVoicePlayerTest {
    /** Plays in real time from what was written, like a stream that drains as it is fed. */
    private class FakeSink : VoiceSink {
        val written = ByteArrayOutputStream()
        val writeThreads: MutableSet<Thread> = Collections.synchronizedSet(mutableSetOf())
        @Volatile var closed = false
        private var startedAt = 0L
        override val chunkBytes = 4_800
        override val framesPlayed: Int get() {
            val elapsed = ((System.nanoTime() - startedAt) / 1_000_000L * GeminiLive.SAMPLE_RATE / 1_000L).toInt()
            return minOf(elapsed, synchronized(written) { written.size() } / 2)
        }
        override fun start() { startedAt = System.nanoTime() }
        override fun write(pcm: ByteArray, offset: Int, length: Int): Int {
            writeThreads += Thread.currentThread()
            synchronized(written) { written.write(pcm, offset, length) }
            return length
        }
        override fun close() { closed = true }
    }

    private var writerThread: Thread? = null
    private val writer = Executors.newSingleThreadExecutor { Thread(it, "voice-writer").also { t -> writerThread = t } }.asCoroutineDispatcher()

    // Regression: the check read ExoPlayer from a background thread and crashed the app when the host went on air.
    @Test
    fun `the continue check runs on the caller's thread and writes do not`() = runBlocking {
        val sink = FakeSink()
        val player = HostVoicePlayer({ false }, { sink }, writer)
        val caller = Thread.currentThread()
        val checkThreads = mutableSetOf<Thread>()
        val clip = HostTestClip.pcm(1)
        val finished = player.play(clip) { checkThreads += Thread.currentThread(); true }
        assertTrue(finished)
        assertEquals(setOf(caller), checkThreads)
        assertEquals(setOf(writerThread), sink.writeThreads.toSet())
        assertTrue(sink.closed)
        // The whole clip, then silence.
        val out = sink.written.toByteArray()
        assertTrue(out.size >= clip.size)
        assertTrue(out.copyOf(clip.size).contentEquals(clip))
    }

    @Test
    fun `a false check or stop cuts the clip short and closes the sink`() = runBlocking {
        val sink = FakeSink()
        val player = HostVoicePlayer({ false }, { sink }, writer)
        var checks = 0
        assertFalse(player.play(HostTestClip.pcm(5)) { ++checks < 3 })
        assertTrue(sink.closed)

        val second = FakeSink()
        val stopper = HostVoicePlayer({ false }, { second }, writer)
        assertFalse(stopper.play(HostTestClip.pcm(5)) { stopper.stop(); true })
        assertTrue(second.closed)
    }

    @Test
    fun `a call in progress stops the clip`() = runBlocking {
        val sink = FakeSink()
        assertFalse(HostVoicePlayer({ true }, { sink }, writer).play(HostTestClip.pcm(5)) { true })
        assertTrue(sink.closed)
    }

    @Test
    fun `the test clip is 24 kHz mono 16-bit with sound in it`() {
        val pcm = HostTestClip.pcm(2)
        assertEquals(2 * GeminiLive.SAMPLE_RATE * 2, pcm.size)
        val peak = (0 until pcm.size / 2).maxOf { i -> kotlin.math.abs((pcm[2 * i].toInt() and 0xFF) or (pcm[2 * i + 1].toInt() shl 8)) }
        assertTrue(peak > 8_000)
    }
}
