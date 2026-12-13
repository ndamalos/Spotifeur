package fr.spotifeur.host

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.MediaRecorder
import android.util.Base64
import android.util.Log
import fr.spotifeur.data.diagnostics.DiagnosticLog
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.net.UnknownHostException

/** A track the DJ tools found. [id] is the app's own id, only ever one search returned. */
data class TalkTrack(val id: String, val title: String, val artist: String)

/** What the voice tools need from the app: search, the queue and the player. Implemented by the screens. */
interface TalkDj {
    suspend fun search(query: String): List<TalkTrack>
    /** Adds [id] to the queue; [where] is "now", "next" or "later". False when it could not be queued. */
    suspend fun queue(id: String, where: String): Boolean
    suspend fun upNext(): List<TalkTrack>
}

/** One validated change the listener asked for by voice. */
sealed interface TalkAction {
    data class SetMode(val mode: String) : TalkAction
    data class TalkAmount(val more: Boolean) : TalkAction
    data class QuietFor(val minutes: Int) : TalkAction
    data object TalkAfterThisSong : TalkAction
    data object HostOff : TalkAction
    data class StartSession(val goal: String, val kind: SessionKind, val minutes: Int) : TalkAction
    data object EndSession : TalkAction
    data class Search(val query: String) : TalkAction
    data class Queue(val id: String, val where: String) : TalkAction
    data object UpNext : TalkAction
}

/**
 * The fixed list of things the voice session may do, and the checks on every argument the model
 * sends. Anything else is refused with an error the model can say back. Pure, so it is unit-tested.
 */
object TalkTools {
    val WHERE = listOf("now", "next", "later")

    private fun property(type: String, description: String, enum: List<String>? = null) = JSONObject()
        .put("type", type).put("description", description).apply { enum?.let { put("enum", JSONArray(it)) } }

    private fun function(name: String, description: String, properties: Map<String, JSONObject> = emptyMap(), required: List<String> = emptyList()) =
        JSONObject().put("name", name).put("description", description).apply {
            if (properties.isNotEmpty()) put("parameters", JSONObject().put("type", "OBJECT")
                .put("properties", JSONObject().apply { properties.forEach { (key, value) -> put(key, value) } })
                .put("required", JSONArray(required)))
        }

    /** The `tools` entry of the session setup. */
    fun declarations(modeIds: List<String>): JSONArray = JSONArray().put(JSONObject().put("functionDeclarations", JSONArray(listOf(
        function("set_mode", "Switch the listening mode, which changes the host's voice and how often it talks.",
            mapOf("mode" to property("STRING", "The mode.", modeIds)), listOf("mode")),
        function("talk_amount", "Make the host talk less often or more often in the current mode.",
            mapOf("direction" to property("STRING", "less or more", listOf("less", "more"))), listOf("direction")),
        function("quiet_for", "Keep the host quiet for a number of minutes. Music keeps playing.",
            mapOf("minutes" to property("INTEGER", "5 to 180")), listOf("minutes")),
        function("talk_after_this_song", "The host speaks at the next song change."),
        function("host_off", "Turn the radio host off completely. Only when the listener clearly asks for that."),
        function("start_session", "The listener says what they are doing now (a run, the dishes, studying); the host checks in during it.",
            mapOf("goal" to property("STRING", "What they are doing, in a few words of English."),
                "kind" to property("STRING", "run for running, task for anything else", listOf("run", "task")),
                "minutes" to property("INTEGER", "How long, 5 to 240. Guess sensibly if not said.")), listOf("goal", "kind", "minutes")),
        function("end_session", "The listener is done with what they were doing."),
        function("search_tracks", "Search the music catalogue. Returns up to five tracks with their ids.",
            mapOf("query" to property("STRING", "Song and/or artist.")), listOf("query")),
        function("queue_track", "Queue a track that search_tracks returned. now plays it right away, next after this song, later after the queue.",
            mapOf("id" to property("STRING", "An id from search_tracks."), "where" to property("STRING", "now, next or later", WHERE)), listOf("id", "where")),
        function("get_queue", "The next few tracks in the queue."),
    ))))

    /** Checks one call; a [String] is the error to send back instead. [found] holds the ids search returned in this session. */
    fun validate(name: String, args: JSONObject, modeIds: List<String>, found: Set<String>): Any = when (name) {
        "set_mode" -> args.optString("mode").takeIf { it in modeIds }?.let(TalkAction::SetMode) ?: "unknown mode"
        "talk_amount" -> when (args.optString("direction")) { "less" -> TalkAction.TalkAmount(false); "more" -> TalkAction.TalkAmount(true); else -> "direction must be less or more" }
        "quiet_for" -> args.optInt("minutes", -1).takeIf { it in 5..180 }?.let(TalkAction::QuietFor) ?: "minutes must be 5 to 180"
        "talk_after_this_song" -> TalkAction.TalkAfterThisSong
        "host_off" -> TalkAction.HostOff
        "start_session" -> {
            val goal = args.optString("goal").replace(Regex("[\\p{Cntrl}<>{}\\[\\]]"), " ").replace(Regex("\\s+"), " ").trim().take(80)
            val kind = when (args.optString("kind")) { "run" -> SessionKind.RUN; "task" -> SessionKind.TASK; else -> null }
            val minutes = args.optInt("minutes", -1)
            when {
                goal.isBlank() -> "goal is missing"
                kind == null -> "kind must be run or task"
                minutes !in 5..240 -> "minutes must be 5 to 240"
                else -> TalkAction.StartSession(goal, kind, minutes)
            }
        }
        "end_session" -> TalkAction.EndSession
        "search_tracks" -> args.optString("query").trim().take(100).takeIf { it.length >= 2 }?.let(TalkAction::Search) ?: "query is too short"
        "queue_track" -> {
            val id = args.optString("id")
            val where = args.optString("where").takeIf { it in WHERE } ?: "next"
            if (id in found) TalkAction.Queue(id, where) else "unknown id: search first and use an id it returned"
        }
        "get_queue" -> TalkAction.UpNext
        else -> "unknown tool"
    }

    /** "Talk less/more": one song more or fewer between breaks; quiet modes change their interval instead. */
    fun talkAmount(mode: HostMode, more: Boolean): HostMode =
        if (mode.everySongs <= 0) mode.copy(quietIntervalMinutes = (mode.quietIntervalMinutes + if (more) -15 else 15).coerceIn(15, 180))
        else mode.copy(everySongs = (mode.everySongs + if (more) -1 else 1).coerceIn(1, 10))

    fun tracksJson(tracks: List<TalkTrack>): JSONArray =
        JSONArray(tracks.map { JSONObject().put("id", it.id).put("title", it.title).put("artist", it.artist) })

    /** The Live session setup: voice, the talk instruction, the tools and both transcriptions. */
    fun setupMessage(settings: HostSettings, mode: HostMode, language: String): String {
        val mixing = settings.secondaryStyle == SecondaryStyle.MIX && settings.secondaryLanguage != null
        val speech = JSONObject().put("voiceConfig", JSONObject().put("prebuiltVoiceConfig", JSONObject().put("voiceName", mode.voice)))
        if (!mixing) speech.put("languageCode", language)
        return JSONObject().put("setup", JSONObject()
            .put("model", "models/${settings.model}")
            .put("generationConfig", JSONObject().put("responseModalities", JSONArray().put("AUDIO")).put("speechConfig", speech))
            .put("systemInstruction", JSONObject().put("parts", JSONArray().put(JSONObject().put("text", TalkTools.systemInstruction(settings, mode, language)))))
            .put("tools", TalkTools.declarations(settings.modes.map { it.id }))
            .put("inputAudioTranscription", JSONObject())
            .put("outputAudioTranscription", JSONObject())).toString()
    }

    fun systemInstruction(settings: HostSettings, mode: HostMode, language: String): String = buildString {
        appendLine("You are the host of the listener's personal music radio. Your character: ${mode.personality}")
        appendLine("The listener just pressed \"Talk to host\" to ask you something by voice. Do what they ask with your tools.")
        appendLine(HostPrompt.languageRule(settings, language))
        appendLine("- To play or queue a song: call search_tracks, pick the best match (the original recording over covers, karaoke or live versions unless asked), then queue_track with its id. \"Play X\" means now; \"after this\" means next; \"add X\" means later.")
        appendLine("- Never queue or name a track that search_tracks did not return. If nothing fits, say so.")
        appendLine("- Settings: talk less or more, a mode (${settings.modes.joinToString { it.id }}), quiet for a while, talk after this song, start or end a session, turn the host off. Nothing else can be changed.")
        appendLine("- After acting, confirm in one short sentence, under twelve words, like a DJ (\"Done, less talk, more music\"). Name a queued song as title and artist.")
        appendLine("- If something failed or is not possible, say so in one short sentence. Never ask a question back; never read out ids, links or symbols.")
        appendLine("- If they only chat, answer in one short, friendly sentence.")
    }.trim()
}

/** Where a voice request is. */
sealed interface TalkState {
    data object Idle : TalkState
    data object Connecting : TalkState
    data object Listening : TalkState
    data object Working : TalkState
    data object Speaking : TalkState
    /** Finished. [said] is the host's reply as transcribed, possibly empty. */
    data class Done(val said: String) : TalkState
    data class Failed(val reason: LiveFailure?) : TalkState
}

/**
 * "Talk to host": one push-to-talk request. The phone's microphone streams to a Live session with
 * the [TalkTools]; the app runs the calls itself, then plays the host's short spoken answer. The
 * music is ducked (transient focus) while the session runs. It only runs while the app is visible,
 * so no microphone foreground service is needed.
 */
class HostTalkSession(private val context: Context, private val dj: TalkDj, private val scope: CoroutineScope) {
    private val mutable = MutableStateFlow<TalkState>(TalkState.Idle)
    val state: StateFlow<TalkState> = mutable.asStateFlow()
    private val heard = MutableStateFlow("")
    /** What the listener said, as the server transcribed it. */
    val transcript: StateFlow<String> = heard.asStateFlow()
    private var job: Job? = null

    val running: Boolean get() = job?.isActive == true

    fun start() {
        if (running) return
        heard.value = ""
        job = scope.launch { run() }
    }

    /** Stops listening (the request is sent) or, if already answering, cancels it. */
    fun stop() {
        if (mutable.value == TalkState.Listening) stopMic = true else { job?.cancel(); mutable.value = TalkState.Idle }
    }

    @Volatile private var stopMic = false

    private suspend fun run() {
        val settingsStore = HostSettingsStore.get(context)
        val settings = settingsStore.settings.value
        val apiKey = withContext(Dispatchers.IO) { HostKeyVault.get(context).read() } ?: return fail(LiveFailure.INVALID_KEY)
        val audioManager = context.getSystemService(AudioManager::class.java)
        val focus = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
            .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ASSISTANT)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build()).build()
        stopMic = false
        mutable.value = TalkState.Connecting
        // The music ducks under the listener's voice and the answer.
        audioManager.requestAudioFocus(focus)
        try {
            val result = withTimeoutOrNull(SESSION_TIMEOUT_MS) { converse(apiKey, settings) } ?: Outcome(ByteArray(0), "", LiveFailure.TIMEOUT)
            if (result.failure != null && result.pcm.isEmpty()) return fail(result.failure)
            if (result.pcm.isNotEmpty()) {
                mutable.value = TalkState.Speaking
                HostVoicePlayer(audioManager).play(result.pcm) { true }
            }
            mutable.value = TalkState.Done(result.said)
        } finally {
            withContext(NonCancellable) { audioManager.abandonAudioFocusRequest(focus) }
        }
    }

    private fun fail(reason: LiveFailure?) {
        note("failed ${reason ?: "-"}")
        mutable.value = TalkState.Failed(reason)
    }

    private class Outcome(val pcm: ByteArray, val said: String, val failure: LiveFailure?)

    private sealed interface Event {
        class Text(val text: String) : Event
        class Closed(val failure: LiveFailure) : Event
    }

    private suspend fun converse(apiKey: String, settings: HostSettings): Outcome {
        val mode = settings.mode()
        val language = settings.primaryLanguage
        val events = Channel<Event>(Channel.UNLIMITED)
        val socket = GeminiLive.client.newWebSocket(
            Request.Builder().url(GeminiLive.ENDPOINT).header("x-goog-api-key", apiKey).build(),
            object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: Response) {
                    webSocket.send(TalkTools.setupMessage(settings, mode, language))
                }
                override fun onMessage(webSocket: WebSocket, text: String) { events.trySend(Event.Text(text)) }
                override fun onMessage(webSocket: WebSocket, bytes: ByteString) { events.trySend(Event.Text(bytes.utf8())) }
                override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                    webSocket.close(code, null)
                    events.trySend(Event.Closed(GeminiLive.classify(code, reason, null)))
                }
                override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                    events.trySend(Event.Closed(when {
                        response != null -> GeminiLive.classify(null, response.message, response.code)
                        t is UnknownHostException -> LiveFailure.OFFLINE
                        else -> LiveFailure.OTHER
                    }))
                }
            })
        val audio = ByteArrayOutputStream()
        val said = StringBuilder()
        val found = mutableSetOf<String>()
        var mic: Job? = null
        var listenedUntil = 0L
        // Set once a tool ran: the model can close that turn without audio and confirm in the next one.
        var acted = false
        try {
            while (true) {
                val listening = mic?.isActive == true
                if (mic != null && !listening && listenedUntil == 0L) listenedUntil = System.currentTimeMillis()
                // After the listener stops, a model that answers nothing (proactive audio) ends the request.
                val wait = when {
                    listening -> POLL_MS
                    listenedUntil > 0 -> (listenedUntil + SILENT_REPLY_MS - System.currentTimeMillis()).coerceAtLeast(1)
                    else -> POLL_MS
                }
                val event = withTimeoutOrNull(wait) { events.receive() }
                if (event == null) {
                    if (!listening && listenedUntil > 0 && System.currentTimeMillis() >= listenedUntil + SILENT_REPLY_MS)
                        return Outcome(audio.toByteArray(), said.toString().trim(), if (audio.size() == 0 && !acted) LiveFailure.EMPTY else null)
                    continue
                }
                if (event is Event.Closed) return Outcome(audio.toByteArray(), said.toString().trim(), event.failure)
                val message = runCatching { JSONObject((event as Event.Text).text) }.getOrNull() ?: continue
                if (message.has("setupComplete")) {
                    mutable.value = TalkState.Listening
                    mic = scope.launch(Dispatchers.IO) { streamMic(socket) }
                    continue
                }
                message.optJSONObject("toolCall")?.let { call ->
                    // No realtime input may be sent while a call is pending: the listener's turn is over.
                    stopMic = true; mic?.join()
                    if (listenedUntil == 0L) listenedUntil = System.currentTimeMillis()
                    mutable.value = TalkState.Working
                    socket.send(toolResponse(call.optJSONArray("functionCalls") ?: JSONArray(), settings, found))
                    acted = true
                    // The silent-reply wait starts again once the tools have answered.
                    listenedUntil = System.currentTimeMillis()
                }
                val content = message.optJSONObject("serverContent") ?: continue
                content.optJSONObject("inputTranscription")?.optString("text")?.takeIf { it.isNotEmpty() }?.let { text -> heard.update { it + text } }
                content.optJSONObject("outputTranscription")?.optString("text")?.let(said::append)
                val parts = content.optJSONObject("modelTurn")?.optJSONArray("parts")
                for (index in 0 until (parts?.length() ?: 0)) {
                    val data = parts!!.optJSONObject(index)?.optJSONObject("inlineData") ?: continue
                    if (data.optString("mimeType").startsWith("audio/pcm")) {
                        if (mic?.isActive == true) { stopMic = true; mic?.join() }
                        audio.write(Base64.decode(data.optString("data"), Base64.DEFAULT))
                    }
                }
                if (content.optBoolean("turnComplete") && (audio.size() > 0 || (mic?.isActive != true && !acted))) {
                    return Outcome(audio.toByteArray(), said.toString().trim(), if (audio.size() == 0) LiveFailure.EMPTY else null)
                }
            }
        } finally {
            stopMic = true
            withContext(NonCancellable) { mic?.join() }
            socket.close(1000, null)
            events.close()
        }
    }

    /** 16 kHz mono PCM in 100 ms chunks, until [stop], the model's turn or [LISTEN_MAX_MS]. */
    @SuppressLint("MissingPermission")
    private suspend fun streamMic(socket: WebSocket) {
        val minBuffer = AudioRecord.getMinBufferSize(MIC_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        val recorder = try {
            AudioRecord(MediaRecorder.AudioSource.VOICE_RECOGNITION, MIC_RATE, AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT, maxOf(minBuffer, CHUNK_BYTES * 4))
        } catch (e: Exception) { note("mic unavailable ${e.javaClass.simpleName}"); return }
        if (recorder.state != AudioRecord.STATE_INITIALIZED) { recorder.release(); note("mic not initialized"); return }
        val chunk = ByteArray(CHUNK_BYTES)
        val startedAt = System.currentTimeMillis()
        try {
            recorder.startRecording()
            while (kotlinx.coroutines.currentCoroutineContext().isActive && !stopMic && System.currentTimeMillis() - startedAt < LISTEN_MAX_MS) {
                val read = recorder.read(chunk, 0, chunk.size)
                if (read <= 0) break
                socket.send(audioMessage(chunk, read))
            }
            socket.send(JSONObject().put("realtimeInput", JSONObject().put("audioStreamEnd", true)).toString())
        } finally {
            runCatching { recorder.stop() }
            recorder.release()
        }
    }

    private suspend fun toolResponse(calls: JSONArray, settings: HostSettings, found: MutableSet<String>): String {
        val modeIds = settings.modes.map { it.id }
        val responses = JSONArray()
        for (i in 0 until calls.length()) {
            val call = calls.optJSONObject(i) ?: continue
            val name = call.optString("name")
            val checked = TalkTools.validate(name, call.optJSONObject("args") ?: JSONObject(), modeIds, found)
            val result = if (checked is TalkAction) runCatching { perform(checked, found) }.getOrElse { JSONObject().put("error", "failed") }
                else JSONObject().put("error", checked.toString())
            note("tool $name ${if (result.has("error")) "refused" else "ok"}")
            responses.put(JSONObject().put("id", call.optString("id")).put("name", name).put("response", result))
        }
        return JSONObject().put("toolResponse", JSONObject().put("functionResponses", responses)).toString()
    }

    private suspend fun perform(action: TalkAction, found: MutableSet<String>): JSONObject {
        val store = HostSettingsStore.get(context)
        val ok = JSONObject().put("ok", true)
        when (action) {
            is TalkAction.SetMode -> store.update { it.copy(activeMode = action.mode) }
            is TalkAction.TalkAmount -> store.update { it.withMode(TalkTools.talkAmount(it.mode(), action.more)) }
            is TalkAction.QuietFor -> HostRuntime.quietFor(action.minutes)
            TalkAction.TalkAfterThisSong -> HostRuntime.talkAfterThisSong()
            TalkAction.HostOff -> store.update { it.copy(enabled = false) }
            is TalkAction.StartSession -> HostRuntime.startSession(SessionPreset("voice", action.goal, action.kind, action.minutes))
            TalkAction.EndSession -> HostRuntime.endSession()
            is TalkAction.Search -> {
                val tracks = dj.search(action.query).take(5)
                found += tracks.map { it.id }
                return JSONObject().put("tracks", TalkTools.tracksJson(tracks))
            }
            is TalkAction.Queue -> if (!dj.queue(action.id, action.where)) return JSONObject().put("error", "could not queue it")
            TalkAction.UpNext -> return JSONObject().put("tracks", TalkTools.tracksJson(dj.upNext().take(5)))
        }
        return ok
    }

    private fun audioMessage(chunk: ByteArray, length: Int): String = JSONObject().put("realtimeInput", JSONObject().put("audio", JSONObject()
        .put("data", Base64.encodeToString(chunk, 0, length, Base64.NO_WRAP)).put("mimeType", "audio/pcm;rate=$MIC_RATE"))).toString()

    /** Logcat and the diagnostic report: what happened, never what was said. */
    private fun note(message: String) {
        Log.i("SpotifeurHost", "talk $message")
        DiagnosticLog.record("host", "talk $message")
    }

    companion object {
        const val MIC_RATE = 16_000
        private const val CHUNK_BYTES = MIC_RATE / 10 * 2
        private const val LISTEN_MAX_MS = 15_000L
        private const val SILENT_REPLY_MS = 6_000L
        private const val SESSION_TIMEOUT_MS = 45_000L
        private const val POLL_MS = 250L
    }
}
