package fr.spotifeur.host

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import androidx.core.content.edit
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import org.json.JSONException
import org.json.JSONObject
import java.security.GeneralSecurityException
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** The radio host settings, shared by the screens and the playback service (same process). */
class HostSettingsStore private constructor(context: Context) {
    private val preferences = context.applicationContext.getSharedPreferences("radio_host", Context.MODE_PRIVATE)
    private val mutable = MutableStateFlow(read())
    val settings: StateFlow<HostSettings> = mutable.asStateFlow()

    private fun read(): HostSettings = preferences.getString(KEY, null)?.let { saved ->
        try { HostSettings.fromJson(JSONObject(saved)) } catch (_: JSONException) { null }
    } ?: HostSettings()

    fun update(change: (HostSettings) -> HostSettings) {
        mutable.update(change)
        preferences.edit { putString(KEY, mutable.value.toJson().toString()) }
    }

    companion object {
        private const val KEY = "settings"
        @Volatile private var instance: HostSettingsStore? = null
        fun get(context: Context): HostSettingsStore = instance ?: synchronized(this) {
            instance ?: HostSettingsStore(context).also { instance = it }
        }
    }
}

/**
 * The user's own Gemini API key, encrypted with an AES key that never leaves Android Keystore.
 * The app does not allow backups, so the key stays on this device.
 */
class HostKeyVault private constructor(context: Context) {
    private val preferences = context.applicationContext.getSharedPreferences("radio_host_key", Context.MODE_PRIVATE)
    private val mutable = MutableStateFlow(preferences.contains(BLOB))
    /** Whether a key is stored. The key itself is read only when a request needs it. */
    val hasKey: StateFlow<Boolean> = mutable.asStateFlow()

    fun read(): String? = preferences.getString(BLOB, null)?.let(::open)

    /** Encrypts [text] with this device's host key, for other host data kept on the device. */
    internal fun seal(text: String): String = Cipher.getInstance(CIPHER).run {
        init(Cipher.ENCRYPT_MODE, secretKey())
        check(iv.size == IV_SIZE)
        Base64.encodeToString(iv + doFinal(text.encodeToByteArray()), Base64.NO_WRAP)
    }

    /** Reverses [seal]; null if the key is gone (app data cleared) or the text was damaged. */
    internal fun open(blob: String): String? = try {
        val key = keyStore().getKey(ALIAS, null) as? SecretKey
        if (key == null) null else {
            val bytes = Base64.decode(blob, Base64.NO_WRAP)
            Cipher.getInstance(CIPHER).run {
                init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, bytes.copyOfRange(0, IV_SIZE)))
                doFinal(bytes, IV_SIZE, bytes.size - IV_SIZE)
            }.decodeToString()
        }
    } catch (_: GeneralSecurityException) { null } catch (_: IllegalArgumentException) { null }

    fun save(apiKey: String) {
        val clean = apiKey.trim()
        if (clean.isEmpty()) return clear()
        preferences.edit { putString(BLOB, seal(clean)) }
        mutable.value = true
    }

    fun clear() {
        preferences.edit { remove(BLOB) }
        mutable.value = false
    }

    private fun secretKey(): SecretKey = keyStore().getKey(ALIAS, null) as? SecretKey ?: KeyGenerator.getInstance(
        KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore",
    ).apply {
        init(KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .build())
    }.generateKey()

    private fun keyStore() = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }

    companion object {
        private const val ALIAS = "spotifeur_radio_host"
        private const val BLOB = "gemini"
        private const val CIPHER = "AES/GCM/NoPadding"
        private const val IV_SIZE = 12
        @Volatile private var instance: HostKeyVault? = null
        fun get(context: Context): HostKeyVault = instance ?: synchronized(this) {
            instance ?: HostKeyVault(context).also { instance = it }
        }
    }
}
