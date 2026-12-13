package fr.spotifeur.playback

import android.content.Context
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build
import android.os.Handler
import android.os.SystemClock
import androidx.media3.common.Player
import fr.spotifeur.data.preferences.SettingsStore

/** The playback rules of the settings that depend on the audio output. */
internal class PlaybackBehavior(context: Context, private val player: Player) : AutoCloseable {
    private val settings = SettingsStore.get(context)
    private val audio = context.getSystemService(AudioManager::class.java)
    private val resume = HeadphoneResume()
    private val listener = object : Player.Listener {
        override fun onDeviceVolumeChanged(volume: Int, muted: Boolean) {
            if ((volume == 0 || muted) && settings.settings.value.pauseOnVolumeZero && player.isPlaying) player.pause()
        }
        override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
            resume.onPlayWhenReadyChanged(playWhenReady, reason == Player.PLAY_WHEN_READY_CHANGE_REASON_AUDIO_BECOMING_NOISY, SystemClock.elapsedRealtime())
        }
        // A paused player keeps the audio focus: a ringing call shows up here as a transient loss.
        override fun onPlaybackSuppressionReasonChanged(playbackSuppressionReason: Int) {
            if (playbackSuppressionReason == Player.PLAYBACK_SUPPRESSION_REASON_TRANSIENT_AUDIO_FOCUS_LOSS) resume.onInterrupted()
        }
    }
    private val modes = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) AudioManager.OnModeChangedListener { mode ->
        if (mode != AudioManager.MODE_NORMAL) resume.onInterrupted()
    } else null
    private val devices = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>) {
            if (!resume.armed || !settings.settings.value.resumeOnHeadphones || addedDevices.none { it.isSink && it.type in HEADPHONES }) return
            if (resume.onHeadphonesAdded(inCall = audio.mode != AudioManager.MODE_NORMAL, now = SystemClock.elapsedRealtime())) player.play()
        }
    }
    fun start() {
        player.addListener(listener)
        val handler = Handler(player.applicationLooper)
        audio.registerAudioDeviceCallback(devices, handler)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) modes?.let { audio.addOnModeChangedListener({ handler.post(it) }, it) }
    }
    override fun close() {
        player.removeListener(listener)
        audio.unregisterAudioDeviceCallback(devices)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) modes?.let { audio.removeOnModeChangedListener(it) }
    }
    private companion object {
        val HEADPHONES = setOf(
            AudioDeviceInfo.TYPE_WIRED_HEADPHONES, AudioDeviceInfo.TYPE_WIRED_HEADSET, AudioDeviceInfo.TYPE_BLUETOOTH_A2DP,
            AudioDeviceInfo.TYPE_USB_HEADSET, AudioDeviceInfo.TYPE_BLE_HEADSET,
        )
    }
}
