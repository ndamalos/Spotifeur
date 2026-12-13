package fr.spotifeur.host

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/** What the screens show about the host. */
data class HostStatus(
    val onAir: Boolean = false,
    val preparing: Boolean = false,
    /** Daily quota used: no break before this time. */
    val restingUntil: Long = 0,
    /** "Quiet for 30 minutes": no break before this time. */
    val quietUntil: Long = 0,
    /** Gemini refused the key; no request is made until it changes. */
    val keyRefused: Boolean = false,
)

/** The commands the player screens send to the host running in the playback service. */
interface HostCommands {
    fun skipBreak()
    fun talkAfterThisSong()
    fun quietFor(minutes: Int)
}

/** Shared between the playback service, which runs the host, and the screens (same process). */
object HostRuntime {
    private val mutable = MutableStateFlow(HostStatus())
    val status: StateFlow<HostStatus> = mutable.asStateFlow()
    @Volatile internal var commands: HostCommands? = null

    internal fun update(change: (HostStatus) -> HostStatus) = mutable.update(change)

    /** A new key gets a new chance. */
    fun keyChanged() = mutable.update { it.copy(keyRefused = false, restingUntil = 0) }

    fun skipBreak() { commands?.skipBreak() }
    fun talkAfterThisSong() { commands?.talkAfterThisSong() }
    fun quietFor(minutes: Int) { commands?.quietFor(minutes) }
}
