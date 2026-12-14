package fr.spotifeur.karaoke

import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.AudioProcessor.AudioFormat
import androidx.media3.common.util.UnstableApi
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Removes the vocals from the decoded audio, in the sink, so it works for every source including
 * the Spotify path, whose decoded PCM only exists here.
 *
 * While karaoke is off the audio passes through untouched. While it is on, input goes to a
 * [StreamSeparator] on a worker thread and comes out later with the same number of frames: the
 * sink's position follows the written output, so the lyrics stay in time. The decoder runs ahead
 * while the first batch is separated, which costs a short pause at the start of a song or after a
 * seek; input is held back (not consumed) once [MAX_QUEUED_FRAMES] are waiting.
 *
 * [model] returns the model to use now, or null when karaoke is off or not ready.
 */
@UnstableApi
class KaraokeProcessor(
    private val model: () -> StemModel?,
    private val worker: Executor = Executors.newSingleThreadExecutor { Thread(it, "karaoke").apply { priority = Thread.NORM_PRIORITY + 1 } },
    /** Called with each batch's time in milliseconds, for the log. */
    private val onBatch: (Long) -> Unit = {},
) : AudioProcessor {
    private var format = AudioFormat.NOT_SET
    private var pendingFormat = AudioFormat.NOT_SET
    private var outputBuffer: ByteBuffer = AudioProcessor.EMPTY_BUFFER
    private var buffer: ByteBuffer = AudioProcessor.EMPTY_BUFFER
    private var inputEnded = false
    @Volatile private var separator: StreamSeparator? = null
    /** Set when karaoke was turned off mid-song: the separator finishes what it has, then audio passes through. */
    private var draining = false
    private val scheduled = AtomicBoolean(false)
    private var scratch = FloatArray(0)

    override fun configure(inputAudioFormat: AudioFormat): AudioFormat {
        val supported = (inputAudioFormat.encoding == C.ENCODING_PCM_16BIT || inputAudioFormat.encoding == C.ENCODING_PCM_FLOAT) &&
            inputAudioFormat.channelCount in 1..2
        // Other formats (surround, 24-bit) pass by untouched: the processor is inactive for them.
        pendingFormat = if (supported) inputAudioFormat else AudioFormat.NOT_SET
        return pendingFormat
    }

    override fun isActive(): Boolean = pendingFormat != AudioFormat.NOT_SET

    override fun queueInput(inputBuffer: ByteBuffer) {
        if (!inputBuffer.hasRemaining()) return
        val active = separator
        if (active == null) {
            val now = model()
            if (now == null) { passThrough(inputBuffer); return }
            separator = StreamSeparator(now, format.channelCount, format.sampleRate)
            draining = false
        }
        val current = separator!!
        if (!draining && model() == null) { draining = true; current.end(); schedule(current) }
        if (draining) {
            if (current.isFinished()) { separator = null; draining = false; passThrough(inputBuffer) }
            return // Hold the input until the separated audio before it is out.
        }
        val room = MAX_QUEUED_FRAMES - current.queuedInputFrames()
        if (room <= 0) { schedule(current); return }
        val frameBytes = format.bytesPerFrame
        val frames = minOf(room, inputBuffer.remaining() / frameBytes)
        if (frames <= 0) return
        val samples = frames * format.channelCount
        if (scratch.size < samples) scratch = FloatArray(samples)
        val source = inputBuffer.slice().order(ByteOrder.LITTLE_ENDIAN)
        if (format.encoding == C.ENCODING_PCM_16BIT) for (i in 0 until samples) scratch[i] = source.short / 32768f
        else for (i in 0 until samples) scratch[i] = source.float
        inputBuffer.position(inputBuffer.position() + frames * frameBytes)
        current.offer(scratch, frames)
        schedule(current)
    }

    override fun queueEndOfStream() {
        inputEnded = true
        separator?.let { it.end(); schedule(it) }
    }

    override fun getOutput(): ByteBuffer {
        if (!outputBuffer.hasRemaining()) {
            val active = separator
            // The sink passes new input only when this returns nothing, and writes output at playback
            // speed. While the lead is short, hand out nothing: the decoder's next buffers come at
            // once, and the lead stays ahead of the next batch instead of arriving in real time.
            val hungry = active != null && !draining && !inputEnded &&
                active.queuedInputFrames() < MAX_QUEUED_FRAMES && active.queuedInputFrames() + active.availableFrames() < TARGET_LEAD_FRAMES
            if (hungry) {
                schedule(active!!)
            } else if (active != null) {
                // Small pieces: the pipeline only passes new input while this output is still waiting
                // to be written, so a whole batch at once would starve the next one.
                val frames = minOf(active.availableFrames(), MAX_OUTPUT_FRAMES)
                if (frames > 0) writeSeparated(active, frames)
                else if (!draining) schedule(active)
            }
        }
        val output = outputBuffer
        outputBuffer = AudioProcessor.EMPTY_BUFFER
        return output
    }

    override fun isEnded(): Boolean = inputEnded && !outputBuffer.hasRemaining() && (separator?.isFinished() ?: true)

    @Deprecated("Deprecated in Media3")
    override fun flush() {
        format = pendingFormat
        outputBuffer = AudioProcessor.EMPTY_BUFFER
        inputEnded = false
        // A seek or a new stream: what was being separated is dropped.
        separator = null
        draining = false
    }

    override fun reset() {
        @Suppress("DEPRECATION") flush()
        pendingFormat = AudioFormat.NOT_SET
        format = AudioFormat.NOT_SET
        buffer = AudioProcessor.EMPTY_BUFFER
    }

    private fun passThrough(input: ByteBuffer) {
        val size = input.remaining()
        replaceOutputBuffer(size).put(input).flip()
    }

    private fun writeSeparated(active: StreamSeparator, frames: Int) {
        val samples = frames * format.channelCount
        if (scratch.size < samples) scratch = FloatArray(samples)
        val got = active.poll(scratch, frames)
        val out = replaceOutputBuffer(got * format.bytesPerFrame)
        val count = got * format.channelCount
        if (format.encoding == C.ENCODING_PCM_16BIT) for (i in 0 until count) {
            out.putShort((scratch[i] * 32768f).toInt().coerceIn(-32768, 32767).toShort())
        } else for (i in 0 until count) out.putFloat(scratch[i])
        out.flip()
    }

    private fun schedule(active: StreamSeparator) {
        if (!scheduled.compareAndSet(false, true)) return
        worker.execute {
            try {
                while (separator === active) {
                    val started = System.nanoTime()
                    if (!active.step()) break
                    onBatch((System.nanoTime() - started) / 1_000_000)
                }
            } catch (e: Throwable) {
                // Give up on this song's separation: the rest plays as it is.
                active.abandon()
                Karaoke.failed(e)
            } finally {
                scheduled.set(false)
            }
        }
    }

    private fun replaceOutputBuffer(size: Int): ByteBuffer {
        if (buffer.capacity() < size) buffer = ByteBuffer.allocateDirect(size).order(ByteOrder.nativeOrder())
        else buffer.clear()
        outputBuffer = buffer
        return buffer
    }

    companion object {
        /** About two model batches: enough to keep the worker busy without holding a whole song. */
        const val MAX_OUTPUT_FRAMES = 4096
        /** Input waiting plus separated output kept ahead of playback: two model batches, about 24 s. */
        const val TARGET_LEAD_FRAMES = 2 * 512 * StreamSeparator.HOP
        const val MAX_QUEUED_FRAMES = 2 * 512 * StreamSeparator.HOP + StreamSeparator.N
    }
}
