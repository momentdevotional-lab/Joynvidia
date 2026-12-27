package inc.`fun`.joyride

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties.*
import android.util.Base64
import java.security.Key
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.spec.GCMParameterSpec

/** Encrypted local storage for the user's own NVIDIA NIM API key (BYOK) and selected model. */
class NvidiaKeyStore(context: Context) {
    companion object {
        const val DEFAULT_MODEL = "nvidia/nemotron-3.5-super-vl-120b-a12b"
        const val API_BASE_URL = "https://integrate.api.nvidia.com/v1"
        const val GET_KEY_URL = "https://build.nvidia.com/settings/api-keys"

        val PRESET_MODELS = listOf(
            "nvidia/nemotron-3.5-super-vl-120b-a12b",
            "deepseek-ai/deepseek-v4.1-flash",
            "meta/llama-3.2-90b-vision-instruct",
            "meta/llama-3.2-11b-vision-instruct"
        )
    }

    private val store = context.getSharedPreferences("nvidia_account", Context.MODE_PRIVATE)
    private val alias = "joyride.nvidia"

    val hasKey: Boolean get() = store.contains("api_key")

    private fun key(): Key {
        val keys = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        return keys.getKey(alias, null) ?: KeyGenerator.getInstance("AES", "AndroidKeyStore").run {
            init(
                KeyGenParameterSpec.Builder(alias, PURPOSE_ENCRYPT or PURPOSE_DECRYPT)
                    .setBlockModes(BLOCK_MODE_GCM)
                    .setEncryptionPaddings(ENCRYPTION_PADDING_NONE)
                    .build()
            )
            generateKey()
        }
    }

    fun save(rawApiKey: String, selectedModel: String = model()) {
        val trimmedKey = rawApiKey.trim()
        require(trimmedKey.isNotEmpty()) { "API key cannot be empty" }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key())
        val encrypted = cipher.iv + cipher.doFinal(trimmedKey.toByteArray(Charsets.UTF_8))
        val modelToSave = selectedModel.trim().ifEmpty { DEFAULT_MODEL }
        check(
            store.edit()
                .putString("api_key", Base64.encodeToString(encrypted, Base64.NO_WRAP))
                .putString("model", modelToSave)
                .commit()
        )
    }

    fun saveModel(selectedModel: String) {
        val modelToSave = selectedModel.trim().ifEmpty { DEFAULT_MODEL }
        store.edit().putString("model", modelToSave).apply()
    }

    fun apiKey(): String? {
        val encoded = store.getString("api_key", null) ?: return null
        return runCatching {
            val data = Base64.decode(encoded, Base64.NO_WRAP)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, data.copyOf(12)))
            String(cipher.doFinal(data, 12, data.size - 12), Charsets.UTF_8).trim().ifEmpty { null }
        }.getOrNull()
    }

    fun model(): String = store.getString("model", null)?.trim().takeUnless { it.isNullOrEmpty() } ?: DEFAULT_MODEL

    fun clear() {
        store.edit().clear().apply()
        runCatching {
            KeyStore.getInstance("AndroidKeyStore").apply { load(null) }.deleteEntry(alias)
        }
    }
}
