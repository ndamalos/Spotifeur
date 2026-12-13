package fr.spotifeur.karaoke

import ai.onnxruntime.OnnxJavaType
import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.content.Context
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.nio.FloatBuffer
import java.nio.ShortBuffer
import java.security.MessageDigest

/**
 * Spleeter 2-stems (Deezer, MIT licence) as ONNX, converted by the sherpa-onnx project. Two
 * networks estimate the vocals and the accompaniment from the same magnitudes; the separator turns
 * them into a soft mask. The files are downloaded on request and checked against these hashes.
 */
internal object SpleeterFiles {
    private const val BASE = "https://huggingface.co/csukuangfj/sherpa-onnx-spleeter-2stems-fp16/resolve/main/"

    data class ModelFile(val name: String, val sha256: String, val bytes: Long) { val url get() = BASE + name }

    val vocals = ModelFile("vocals.fp16.onnx", "24cef84aedcd1fe87c0b743ef3370ad34dc1fabf6c9014d6128a75a538c7b668", 19_681_017)
    val accompaniment = ModelFile("accompaniment.fp16.onnx", "d14cea55793cc531a5875f5f4da08207d1c5ab9292e8e0099a104eecb014fcc0", 19_681_024)
    val all = listOf(vocals, accompaniment)
    val totalBytes = all.sumOf { it.bytes }
}

/** The two ONNX sessions. Input `[2, 1, 512, 1024]` magnitudes, output the stem's magnitudes. */
internal class SpleeterModel(vocalsFile: File, accompanimentFile: File) : StemModel {
    override val frames = 512
    override val bins = 1024
    private val env = OrtEnvironment.getEnvironment()
    private val options = OrtSession.SessionOptions().apply {
        setIntraOpNumThreads(Runtime.getRuntime().availableProcessors().coerceIn(1, 4))
        setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
    }
    private val vocals = env.createSession(vocalsFile.absolutePath, options)
    private val accompaniment = env.createSession(accompanimentFile.absolutePath, options)

    override fun separate(magnitude: FloatArray): Pair<FloatArray, FloatArray> = run(vocals, magnitude) to run(accompaniment, magnitude)

    // Half.toHalf returns the half's bits as a short, which is what a FLOAT16 tensor takes.
    @android.annotation.SuppressLint("HalfFloat")
    private fun run(session: OrtSession, magnitude: FloatArray): FloatArray {
        val name = session.inputNames.first()
        val shape = longArrayOf(2, 1, frames.toLong(), bins.toLong())
        val half = (session.inputInfo[name]?.info as? ai.onnxruntime.TensorInfo)?.type == OnnxJavaType.FLOAT16
        val tensor = if (half) {
            val halves = ShortBuffer.allocate(magnitude.size)
            for (value in magnitude) halves.put(android.util.Half.toHalf(value))
            halves.flip()
            OnnxTensor.createTensor(env, halves, shape, OnnxJavaType.FLOAT16)
        } else OnnxTensor.createTensor(env, FloatBuffer.wrap(magnitude), shape)
        tensor.use {
            session.run(mapOf(name to it)).use { result ->
                val output = result.get(0) as OnnxTensor
                val buffer = output.floatBuffer
                return FloatArray(buffer.remaining()).also { array -> buffer.get(array) }
            }
        }
    }

    override fun close() { vocals.close(); accompaniment.close(); options.close() }
}

/** Karaoke state for the app: the switch, the model files and the loaded model the player uses. */
object Karaoke {
    sealed interface ModelState {
        data object Missing : ModelState
        data class Downloading(val fraction: Float) : ModelState
        data object Ready : ModelState
        data class Failed(val reason: String) : ModelState
    }

    private const val TAG = "SpotifeurKaraoke"
    private val enabledFlow = MutableStateFlow(false)
    val enabled: StateFlow<Boolean> = enabledFlow.asStateFlow()
    private val stateFlow = MutableStateFlow<ModelState>(ModelState.Missing)
    val modelState: StateFlow<ModelState> = stateFlow.asStateFlow()

    @Volatile private var loaded: StemModel? = null
    @Volatile private var directory: File? = null

    /** The model the player separates with: only while karaoke is on and the model is loaded. */
    fun activeModel(): StemModel? = if (enabledFlow.value) loaded else null

    fun init(context: Context) {
        val dir = File(context.applicationContext.noBackupFilesDir, "karaoke").also { directory = it }
        if (stateFlow.value !is ModelState.Downloading) stateFlow.value = if (filesPresent(dir)) ModelState.Ready else ModelState.Missing
    }

    /** Turns karaoke on (loading the model first) or off. Needs the model on the device. */
    suspend fun setEnabled(context: Context, on: Boolean): Boolean {
        init(context)
        if (!on) { enabledFlow.value = false; return true }
        val dir = directory ?: return false
        if (!filesPresent(dir)) return false
        if (loaded == null) {
            val model = withContext(Dispatchers.Default) {
                runCatching { SpleeterModel(File(dir, SpleeterFiles.vocals.name), File(dir, SpleeterFiles.accompaniment.name)) }
                    .onFailure { Log.w(TAG, "model load failed", it) }.getOrNull()
            } ?: run { stateFlow.value = ModelState.Failed("load"); return false }
            loaded = model
        }
        enabledFlow.value = true
        return true
    }

    /** Called by the player when separation fails: karaoke turns itself off. */
    internal fun failed(error: Throwable) {
        Log.w(TAG, "separation failed, karaoke off", error)
        enabledFlow.value = false
    }

    /** Downloads both files, each checked against its SHA-256, into the app's own storage. */
    suspend fun download(context: Context, client: OkHttpClient = OkHttpClient()): Boolean = withContext(Dispatchers.IO) {
        init(context)
        val dir = directory ?: return@withContext false
        dir.mkdirs()
        var done = 0L
        stateFlow.value = ModelState.Downloading(0f)
        try {
            for (file in SpleeterFiles.all) {
                val target = File(dir, file.name)
                if (target.length() == file.bytes && sha256(target) == file.sha256) { done += file.bytes; continue }
                val part = File(dir, file.name + ".part")
                client.newCall(Request.Builder().url(file.url).build()).execute().use { response ->
                    check(response.isSuccessful) { "HTTP ${response.code}" }
                    val body = response.body ?: error("empty")
                    val digest = MessageDigest.getInstance("SHA-256")
                    part.outputStream().use { out ->
                        body.byteStream().use { input ->
                            val chunk = ByteArray(1 shl 16)
                            var total = 0L
                            while (true) {
                                val read = input.read(chunk)
                                if (read < 0) break
                                total += read
                                check(total <= file.bytes) { "too large" }
                                digest.update(chunk, 0, read); out.write(chunk, 0, read)
                                stateFlow.value = ModelState.Downloading(((done + total).toFloat() / SpleeterFiles.totalBytes).coerceIn(0f, 1f))
                            }
                        }
                    }
                    val hash = digest.digest().joinToString("") { "%02x".format(it) }
                    if (hash != file.sha256) { part.delete(); error("checksum") }
                }
                check(part.renameTo(target)) { "rename" }
                done += file.bytes
            }
            stateFlow.value = ModelState.Ready
            true
        } catch (e: Exception) {
            Log.w(TAG, "download failed", e)
            stateFlow.value = ModelState.Failed(e.message ?: e.javaClass.simpleName)
            false
        }
    }

    /** Turns karaoke off and deletes the model files. */
    fun delete(context: Context) {
        init(context)
        enabledFlow.value = false
        // Not closed: the player may still be finishing a batch with it.
        loaded = null
        directory?.listFiles()?.forEach { it.delete() }
        stateFlow.value = ModelState.Missing
    }

    private fun filesPresent(dir: File) = SpleeterFiles.all.all { File(dir, it.name).length() == it.bytes }

    private fun sha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val chunk = ByteArray(1 shl 16)
            while (true) { val read = input.read(chunk); if (read < 0) break; digest.update(chunk, 0, read) }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }
}
