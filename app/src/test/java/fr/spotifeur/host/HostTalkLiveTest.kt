package fr.spotifeur.host

import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/**
 * A success against the real service, kept apart from the tests with doubles: it only runs when
 * GEMINI_LIVE_TEST_KEY is set. It sends a typed request in place of the microphone and checks that
 * the Live model accepts the tools and calls them in order, with a fake search result.
 */
class HostTalkLiveTest {
    private val key = System.getenv("GEMINI_LIVE_TEST_KEY").orEmpty()

    @Test fun theLiveModelQueuesASongAndChangesTheMode() {
        assumeTrue("GEMINI_LIVE_TEST_KEY is not set", key.isNotBlank())
        val settings = HostSettings(enabled = true, primaryLanguage = "en-US")
        val mode = settings.modes.first { it.id == "driving" }
        val modeIds = settings.modes.map { it.id }
        val messages = LinkedBlockingQueue<String>()
        val client = OkHttpClient.Builder().readTimeout(0, TimeUnit.MILLISECONDS).build()
        val socket = client.newWebSocket(Request.Builder().url(GeminiLive.ENDPOINT).header("x-goog-api-key", key).build(), object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) { webSocket.send(TalkTools.setupMessage(settings, mode, "en-US")) }
            override fun onMessage(webSocket: WebSocket, text: String) { messages.put(text) }
            override fun onMessage(webSocket: WebSocket, bytes: ByteString) { messages.put(bytes.utf8()) }
            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) { messages.put("""{"closed":${JSONObject.quote("$code $reason")}}""") }
            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) { messages.put("""{"closed":${JSONObject.quote(t.toString())}}""") }
        })
        val found = mutableSetOf<String>()
        val actions = mutableListOf<Any>()
        val said = StringBuilder()
        try {
            val deadline = System.currentTimeMillis() + 45_000
            while (System.currentTimeMillis() < deadline) {
                val message = JSONObject(messages.poll(deadline - System.currentTimeMillis(), TimeUnit.MILLISECONDS) ?: break)
                if (message.has("closed")) error("closed: ${message.getString("closed")}")
                if (message.has("setupComplete")) socket.send(JSONObject().put("realtimeInput", JSONObject()
                    .put("text", "Play Get Lucky by Daft Punk after this song, and switch to cooking mode.")).toString())
                message.optJSONObject("toolCall")?.optJSONArray("functionCalls")?.let { calls ->
                    val responses = JSONArray()
                    for (i in 0 until calls.length()) {
                        val call = calls.getJSONObject(i)
                        val name = call.getString("name")
                        val action = TalkTools.validate(name, call.optJSONObject("args") ?: JSONObject(), modeIds, found)
                        actions += action
                        val result = when (action) {
                            is TalkAction.Search -> {
                                val tracks = listOf(TalkTrack("yt:1", "Get Lucky (Karaoke Version)", "Sing Along"), TalkTrack("yt:2", "Get Lucky", "Daft Punk"))
                                found += tracks.map { it.id }
                                JSONObject().put("tracks", TalkTools.tracksJson(tracks))
                            }
                            is String -> JSONObject().put("error", action)
                            else -> JSONObject().put("ok", true)
                        }
                        responses.put(JSONObject().put("id", call.optString("id")).put("name", name).put("response", result))
                    }
                    socket.send(JSONObject().put("toolResponse", JSONObject().put("functionResponses", responses)).toString())
                }
                message.optJSONObject("serverContent")?.let { content ->
                    content.optJSONObject("outputTranscription")?.optString("text")?.let(said::append)
                    if (content.optBoolean("turnComplete") && actions.any { it is TalkAction.Queue } && said.isNotBlank()) break
                }
            }
        } finally { socket.close(1000, null); client.dispatcher.executorService.shutdown() }
        println("actions=$actions said=\"$said\"")
        assertTrue(actions.toString(), actions.any { it is TalkAction.Search })
        assertEquals(actions.toString(), TalkAction.Queue("yt:2", "next"), actions.firstOrNull { it is TalkAction.Queue })
        assertTrue(actions.toString(), TalkAction.SetMode("cooking") in actions)
        assertTrue("no spoken confirmation", said.isNotBlank())
    }
}
