package fr.spotifeur.host

import android.util.Base64
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.UnknownHostException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume

/** Why a request to Gemini gave no audio. Every case falls back to plain music. */
enum class LiveFailure { OFFLINE, INVALID_KEY, QUOTA, MODEL_NOT_FOUND, TIMEOUT, EMPTY, OTHER }

sealed interface LiveResult {
    /** 24 kHz, 16-bit, mono little-endian PCM, and what the host said when the server sent a transcript. */
    class Audio(val pcm: ByteArray, val transcript: String, val firstAudioMs: Long = -1, val totalMs: Long = -1) : LiveResult
    data class Failed(val failure: LiveFailure, val detail: String = "") : LiveResult
}

/** What a voice request needs. [languageCode] is left out when the break mixes two languages. */
data class LiveRequest(
    val model: String,
    val voice: String,
    val languageCode: String?,
    val systemInstruction: String,
    val userTurn: String,
)

/**
 * One short Live API session per break: setup, one text turn, the audio until the turn is complete,
 * then close. The key goes in the `x-goog-api-key` header, never in the address.
 */
object GeminiLive {
    const val SAMPLE_RATE = 24_000
    private const val HOST = "generativelanguage.googleapis.com"
    internal const val ENDPOINT = "wss://$HOST/ws/google.ai.generativelanguage.v1beta.GenerativeService.BidiGenerateContent"

    internal val client: OkHttpClient by lazy {
        OkHttpClient.Builder().connectTimeout(10, TimeUnit.SECONDS).readTimeout(30, TimeUnit.SECONDS)
            .pingInterval(15, TimeUnit.SECONDS).build()
    }

    fun setupMessage(request: LiveRequest): String {
        val speech = JSONObject().put("voiceConfig", JSONObject().put("prebuiltVoiceConfig", JSONObject().put("voiceName", request.voice)))
        request.languageCode?.let { speech.put("languageCode", it) }
        return JSONObject().put("setup", JSONObject()
            .put("model", "models/${request.model}")
            .put("generationConfig", JSONObject().put("responseModalities", JSONArray().put("AUDIO")).put("speechConfig", speech))
            .put("systemInstruction", JSONObject().put("parts", JSONArray().put(JSONObject().put("text", request.systemInstruction))))
            .put("outputAudioTranscription", JSONObject())).toString()
    }

    fun turnMessage(text: String): String = JSONObject().put("clientContent", JSONObject()
        .put("turns", JSONArray().put(JSONObject().put("role", "user").put("parts", JSONArray().put(JSONObject().put("text", text)))))
        .put("turnComplete", true)).toString()

    /** Maps a WebSocket close or an HTTP error to a failure; the Live API reports most errors in the close reason. */
    fun classify(closeCode: Int?, reason: String?, httpStatus: Int?): LiveFailure {
        val text = reason.orEmpty().lowercase()
        return when {
            httpStatus == 429 || "quota" in text || "resource_exhausted" in text || "rate limit" in text -> LiveFailure.QUOTA
            httpStatus == 401 || httpStatus == 403 || "api key" in text || "api_key" in text || "permission" in text ||
                "unauthenticated" in text -> LiveFailure.INVALID_KEY
            httpStatus == 404 || ("model" in text && ("not found" in text || "not supported" in text)) -> LiveFailure.MODEL_NOT_FOUND
            closeCode == 1011 && "exceeded" in text -> LiveFailure.QUOTA
            else -> LiveFailure.OTHER
        }
    }

    suspend fun generate(apiKey: String, request: LiveRequest, timeoutMs: Long = 25_000): LiveResult =
        withTimeoutOrNull(timeoutMs) { session(apiKey, request) } ?: LiveResult.Failed(LiveFailure.TIMEOUT)

    private suspend fun session(apiKey: String, request: LiveRequest): LiveResult = suspendCancellableCoroutine { continuation ->
        val audio = ByteArrayOutputStream()
        val transcript = StringBuilder()
        val startedAt = System.nanoTime()
        var firstAudioMs = -1L
        fun elapsedMs() = (System.nanoTime() - startedAt) / 1_000_000
        fun finish(result: LiveResult) { if (continuation.isActive) continuation.resume(result) }
        val listener = object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) { webSocket.send(setupMessage(request)) }
            override fun onMessage(webSocket: WebSocket, bytes: ByteString) = onMessage(webSocket, bytes.utf8())
            override fun onMessage(webSocket: WebSocket, text: String) {
                val message = runCatching { JSONObject(text) }.getOrNull() ?: return
                if (message.has("setupComplete")) { webSocket.send(turnMessage(request.userTurn)); return }
                val content = message.optJSONObject("serverContent") ?: return
                content.optJSONObject("outputTranscription")?.optString("text")?.let(transcript::append)
                val parts = content.optJSONObject("modelTurn")?.optJSONArray("parts")
                for (index in 0 until (parts?.length() ?: 0)) {
                    val data = parts!!.optJSONObject(index)?.optJSONObject("inlineData") ?: continue
                    if (data.optString("mimeType").startsWith("audio/pcm")) {
                        if (firstAudioMs < 0) firstAudioMs = elapsedMs()
                        audio.write(Base64.decode(data.optString("data"), Base64.DEFAULT))
                    }
                }
                if (content.optBoolean("turnComplete")) {
                    webSocket.close(1000, null)
                    finish(if (audio.size() == 0) LiveResult.Failed(LiveFailure.EMPTY)
                        else LiveResult.Audio(audio.toByteArray(), transcript.toString().trim(), firstAudioMs, elapsedMs()))
                }
            }
            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                webSocket.close(code, null)
                finish(LiveResult.Failed(classify(code, reason, null), "$code $reason"))
            }
            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                val failure = when {
                    response != null -> classify(null, response.message, response.code)
                    t is UnknownHostException -> LiveFailure.OFFLINE
                    else -> LiveFailure.OTHER
                }
                finish(LiveResult.Failed(failure, t.javaClass.simpleName))
            }
        }
        val socket = client.newWebSocket(Request.Builder().url(ENDPOINT).header("x-goog-api-key", apiKey).build(), listener)
        continuation.invokeOnCancellation { socket.cancel() }
    }

    /** The "Test key" button: lists one model, which costs no generation quota. */
    suspend fun testKey(apiKey: String): LiveFailure? = withContext(Dispatchers.IO) {
        val request = Request.Builder().url("https://$HOST/v1beta/models?pageSize=1").header("x-goog-api-key", apiKey).build()
        try {
            client.newCall(request).execute().use { response ->
                if (response.isSuccessful) null
                else classify(null, response.body?.string()?.take(2000), response.code).let { if (it == LiveFailure.OTHER && response.code == 400) LiveFailure.INVALID_KEY else it }
            }
        } catch (_: UnknownHostException) { LiveFailure.OFFLINE } catch (_: IOException) { LiveFailure.OFFLINE }
    }
}
