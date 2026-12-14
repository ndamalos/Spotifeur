package fr.spotifeur.karaoke

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/** In-place radix-2 complex FFT of a fixed power-of-two size. Forward is unnormalised; inverse divides by n. */
internal class Fft(val n: Int) {
    private val levels = Integer.numberOfTrailingZeros(n)
    private val cosTable = DoubleArray(n / 2) { cos(2 * PI * it / n) }
    private val sinTable = DoubleArray(n / 2) { sin(2 * PI * it / n) }
    private val reversed = IntArray(n) { Integer.reverse(it) ushr (32 - levels) }

    init { require(n >= 2 && n and (n - 1) == 0) { "size must be a power of two" } }

    fun transform(re: FloatArray, im: FloatArray, inverse: Boolean) {
        for (i in 0 until n) {
            val j = reversed[i]
            if (j > i) {
                var t = re[i]; re[i] = re[j]; re[j] = t
                t = im[i]; im[i] = im[j]; im[j] = t
            }
        }
        val sign = if (inverse) -1.0 else 1.0
        var size = 2
        while (size <= n) {
            val half = size / 2
            val step = n / size
            var start = 0
            while (start < n) {
                var k = 0
                for (j in start until start + half) {
                    val c = cosTable[k]; val s = sign * sinTable[k]
                    val l = j + half
                    val tre = (re[l] * c + im[l] * s).toFloat()
                    val tim = (-re[l] * s + im[l] * c).toFloat()
                    re[l] = re[j] - tre; im[l] = im[j] - tim
                    re[j] += tre; im[j] += tim
                    k += step
                }
                start += size
            }
            size *= 2
        }
        if (inverse) { val scale = 1f / n; for (i in 0 until n) { re[i] *= scale; im[i] *= scale } }
    }
}

/** A growable float queue: append at the end, drop from the front. */
internal class FloatQueue(capacity: Int = 1 shl 16) {
    private var data = FloatArray(capacity)
    private var start = 0
    var size = 0
        private set

    operator fun get(index: Int): Float = data[start + index]

    operator fun set(index: Int, value: Float) { data[start + index] = value }

    fun add(value: Float) { ensure(1); data[start + size++] = value }

    fun addAll(values: FloatArray, from: Int, count: Int) {
        ensure(count); System.arraycopy(values, from, data, start + size, count); size += count
    }

    fun addZeros(count: Int) { ensure(count); java.util.Arrays.fill(data, start + size, start + size + count, 0f); size += count }

    fun copyTo(dest: FloatArray, from: Int, count: Int) = System.arraycopy(data, start + from, dest, 0, count)

    fun drop(count: Int) { val c = count.coerceAtMost(size); start += c; size -= c; if (size == 0) start = 0 }

    fun clear() { start = 0; size = 0 }

    private fun ensure(extra: Int) {
        if (start + size + extra <= data.size) return
        if (size + extra <= data.size / 2) { System.arraycopy(data, start, data, 0, size); start = 0; return }
        val grown = FloatArray(maxOf(data.size * 2, size + extra))
        System.arraycopy(data, start, grown, 0, size); data = grown; start = 0
    }
}

/**
 * A two-stem separator: given the mixture magnitudes `[2 channels][frames][bins]`, time-major,
 * it returns its estimates of the vocals and of the accompaniment in the same layout.
 */
interface StemModel : AutoCloseable {
    val frames: Int
    val bins: Int
    fun separate(magnitude: FloatArray): Pair<FloatArray, FloatArray>
    override fun close() {}
}

/**
 * Streaming vocal removal: Spleeter's STFT (4096-point periodic Hann, hop 1024), the model's
 * soft mask on the mixture, and overlap-add back to samples. Output frames match input frames
 * one for one, with no shift. Input and output are thread-safe; [step] runs on one worker.
 *
 * Three things keep the model's view close to what it was trained on:
 * - It was trained at 44.1 kHz. At another [sampleRate] the magnitudes are read off at the model's
 *   bin frequencies, and its mask is read back at ours, so a voice sits in the bins it expects.
 * - Each batch gives the model [CONTEXT] frames of real audio on both sides of the frames it keeps,
 *   and the masks of consecutive batches are blended over [CROSSFADE] frames, so there is no seam.
 * - Above the model's band (about 11 kHz) the mask is the mean of its top [HIGH_BAND] bins, not
 *   the single top bin, which is the noisiest.
 */
internal class StreamSeparator(private val model: StemModel, val channels: Int, sampleRate: Int = MODEL_RATE) {
    private val lock = Any()
    private val fft = Fft(N)
    private val window = FloatArray(N) { (0.5 - 0.5 * cos(2 * PI * it / N)).toFloat() }
    /** Our bin per model bin and model bin per our bin, as fractional indexes. */
    private val toOurs = MODEL_RATE.toFloat() / sampleRate
    private val toModel = sampleRate.toFloat() / MODEL_RATE

    // Shared, under [lock].
    private val input = Array(channels) { FloatQueue() }
    private val output = FloatQueue()
    private var inputEnded = false
    private var finished = false

    // Worker-owned. Positions count from the start of the stream padded with N - HOP zeros.
    private val pending = Array(MODEL_CHANNELS) { FloatQueue().apply { addZeros(N - HOP) } }
    private var pendingStart = 0L
    private val ola = Array(MODEL_CHANNELS) { FloatQueue() }
    private var olaStart = 0L
    private var nextFrame = 0L
    private var realSamples = 0L
    private var emitted = 0L
    private var batches = 0
    private var flushed = false
    /** The last batch's masks for the frames from [nextFrame] on, to blend into the next batch's. */
    private var carried: Array<Array<FloatArray>> = emptyArray()

    fun offer(interleaved: FloatArray, frames: Int) = synchronized(lock) {
        for (f in 0 until frames) for (c in 0 until channels) input[c].add(interleaved[f * channels + c])
    }

    /** Frames taken in and not yet separated: the producer holds back above a limit. */
    fun queuedInputFrames(): Int = synchronized(lock) { input[0].size } + backlog

    @Volatile private var backlog = 0

    fun end() = synchronized(lock) { inputEnded = true }

    fun isFinished(): Boolean = synchronized(lock) { finished && output.size == 0 }

    fun availableFrames(): Int = synchronized(lock) { output.size / channels }

    /** Moves up to [maxFrames] of finished interleaved output into [dest]; returns the frame count. */
    fun poll(dest: FloatArray, maxFrames: Int): Int = synchronized(lock) {
        val frames = minOf(maxFrames, output.size / channels)
        output.copyTo(dest, 0, frames * channels); output.drop(frames * channels)
        frames
    }

    /** Does one batch of work if there is enough input; false when there is nothing to do yet. */
    fun step(): Boolean {
        val ended: Boolean
        synchronized(lock) {
            if (finished) return false
            val count = input[0].size
            val scratch = FloatArray(count)
            for (c in 0 until MODEL_CHANNELS) {
                input[minOf(c, channels - 1)].copyTo(scratch, 0, count)
                pending[c].addAll(scratch, 0, count)
            }
            for (c in 0 until channels) input[c].drop(count)
            realSamples += count
            backlog = pending[0].size
            ended = inputEnded
        }
        if (ended && !flushed) {
            // Enough zeros that every real sample is covered by all of its frames.
            for (c in 0 until MODEL_CHANNELS) pending[c].addZeros(N)
            flushed = true
        }
        val needed = realSamples + (N - HOP) // padded position of the last real sample + 1
        if (nextFrame * HOP >= needed) { if (ended) finish(); return false }
        val left = minOf(CONTEXT.toLong(), nextFrame).toInt()
        val want = if (batches == 0) FIRST_BATCH else model.frames - left - CONTEXT
        val available = framesAvailable()
        val keep = when {
            available >= want + CONTEXT -> want
            ended && available > 0 -> minOf(want, available)
            else -> return false
        }
        runBatch(left, keep, right = minOf(CONTEXT, available - keep))
        backlog = pending[0].size
        batches++
        emit()
        if (ended && nextFrame * HOP >= needed) finish()
        return true
    }

    /** Frames from [nextFrame] on whose samples have all arrived. */
    private fun framesAvailable(): Int {
        val end = pendingStart + pending[0].size
        // Frame k needs padded samples [k*HOP, k*HOP + N).
        val last = (end - N) / HOP
        return if (end < N) 0 else (last - nextFrame + 1).coerceAtLeast(0L).toInt()
    }

    /**
     * Separates frames [nextFrame, nextFrame + keep), showing the model [left] frames before them
     * and [right] after them for context.
     */
    private fun runBatch(left: Int, keep: Int, right: Int) {
        val frames = model.frames
        val bins = model.bins
        val spectrumBins = N / 2 + 1
        val span = left + keep + right
        val first = nextFrame - left
        val re = Array(MODEL_CHANNELS) { Array(keep) { FloatArray(spectrumBins) } }
        val im = Array(MODEL_CHANNELS) { Array(keep) { FloatArray(spectrumBins) } }
        val magnitude = FloatArray(MODEL_CHANNELS * frames * bins)
        val fr = FloatArray(N); val fi = FloatArray(N); val mag = FloatArray(spectrumBins)
        for (c in 0 until MODEL_CHANNELS) for (w in 0 until span) {
            val from = ((first + w) * HOP - pendingStart).toInt()
            pending[c].copyTo(fr, from, N)
            for (i in 0 until N) { fr[i] *= window[i]; fi[i] = 0f }
            fft.transform(fr, fi, inverse = false)
            val t = w - left
            if (t in 0 until keep) { System.arraycopy(fr, 0, re[c][t], 0, spectrumBins); System.arraycopy(fi, 0, im[c][t], 0, spectrumBins) }
            for (b in 0 until spectrumBins) mag[b] = sqrt(fr[b] * fr[b] + fi[b] * fi[b])
            val base = (c * frames + w) * bins
            for (b in 0 until bins) magnitude[base + b] = sample(mag, b * toOurs, spectrumBins)
        }
        val (vocals, accompaniment) = model.separate(magnitude)
        // Masks for the kept frames, plus the frames after them that the next batch blends with.
        val tail = minOf(CROSSFADE, right)
        val masks = Array(MODEL_CHANNELS) { c -> Array(keep + tail) { t -> maskAt(vocals, accompaniment, (c * frames + left + t) * bins, bins, spectrumBins) } }
        for (c in 0 until MODEL_CHANNELS) for (t in 0 until keep) {
            val mask = masks[c][t]
            val earlier = carried.getOrNull(c)?.getOrNull(t)
            if (earlier != null) {
                // Linear blend from the last batch's mask to this one's.
                val weight = (t + 0.5f) / carried[c].size
                for (b in 0 until spectrumBins) mask[b] = earlier[b] + (mask[b] - earlier[b]) * weight
            }
            for (b in 0 until spectrumBins) { re[c][t][b] *= mask[b]; im[c][t][b] *= mask[b] }
            // Mirror to a full spectrum, back to time, window and overlap-add.
            for (b in 0 until spectrumBins) { fr[b] = re[c][t][b]; fi[b] = im[c][t][b] }
            for (b in spectrumBins until N) { fr[b] = re[c][t][N - b]; fi[b] = -im[c][t][N - b] }
            fft.transform(fr, fi, inverse = true)
            val at = ((nextFrame + t) * HOP - olaStart).toInt()
            val acc = ola[c]
            if (acc.size < at + N) acc.addZeros(at + N - acc.size)
            for (i in 0 until N) acc[at + i] += fr[i] * window[i] / WINDOW_SUM
        }
        carried = if (tail > 0) Array(MODEL_CHANNELS) { c -> Array(tail) { masks[c][keep + it] } } else emptyArray()
        nextFrame += keep
        // Input before the next batch's left context is no longer needed.
        val keepFrom = maxOf(0L, nextFrame - CONTEXT) * HOP
        for (c in 0 until MODEL_CHANNELS) pending[c].drop((keepFrom - pendingStart).toInt())
        pendingStart = keepFrom
    }

    /** The accompaniment mask of one frame over our bins, from the model's stems at [base]. */
    private fun maskAt(vocals: FloatArray, accompaniment: FloatArray, base: Int, bins: Int, spectrumBins: Int): FloatArray {
        val modelMask = FloatArray(bins) {
            val v = vocals[base + it].let { x -> x * x }; val a = accompaniment[base + it].let { x -> x * x }
            (a + EPS / 2) / (a + v + EPS)
        }
        var sum = 0f
        for (b in bins - HIGH_BAND until bins) sum += modelMask[b]
        val high = sum / HIGH_BAND
        return FloatArray(spectrumBins) { b ->
            val at = b * toModel
            if (at <= bins - 1) sample(modelMask, at, bins) else high // Above the model's band.
        }
    }

    /** Linear interpolation of [values] at fractional index [at]; zero past the end. */
    private fun sample(values: FloatArray, at: Float, size: Int): Float {
        val i = at.toInt()
        if (i >= size - 1) return if (i == size - 1 && at == i.toFloat()) values[i] else 0f
        val f = at - i
        return values[i] + (values[i + 1] - values[i]) * f
    }

    /** Samples before the next frame's start have all their contributions: hand them out. */
    private fun emit() {
        val finalUntil = nextFrame * HOP
        val ready = (finalUntil - olaStart).toInt().coerceAtMost(ola[0].size)
        if (ready <= 0) return
        val skip = ((N - HOP) - olaStart).coerceIn(0L, ready.toLong()).toInt() // the leading padding
        val realLeft = realSamples - emitted
        val count = minOf((ready - skip).toLong(), realLeft).toInt().coerceAtLeast(0)
        if (count > 0) {
            val out = FloatArray(count * channels)
            for (i in 0 until count) for (c in 0 until channels) out[i * channels + c] = ola[c][skip + i]
            synchronized(lock) { output.addAll(out, 0, out.size) }
            emitted += count
        }
        for (c in 0 until MODEL_CHANNELS) ola[c].drop(ready)
        olaStart += ready
    }

    private fun finish() = synchronized(lock) { finished = true }

    /** After a failure: the input not yet separated is handed out as it is, and nothing more is done. */
    fun abandon() = synchronized(lock) {
        val count = input[0].size
        for (i in 0 until count) for (c in 0 until channels) output.add(input[c][i])
        for (c in 0 until channels) input[c].clear()
        finished = true
    }

    companion object {
        const val N = 4096
        const val HOP = 1024
        const val MODEL_CHANNELS = 2
        /** The rate Spleeter was trained at. */
        const val MODEL_RATE = 44_100
        /** The first batch is short, so sound starts a few seconds sooner. */
        const val FIRST_BATCH = 128
        /** Frames of real audio the model sees on each side of the frames a batch keeps: about 1.5 s. */
        const val CONTEXT = 64
        /** Frames over which one batch's masks blend into the next's: about 0.7 s. */
        const val CROSSFADE = 32
        /** Model bins averaged for the mask above its band: about 8.3 to 11 kHz. */
        const val HIGH_BAND = 256
        private const val EPS = 1e-10f
        /** The sum of the squared periodic Hann window at a quarter-window hop. */
        private const val WINDOW_SUM = 1.5f
    }
}
