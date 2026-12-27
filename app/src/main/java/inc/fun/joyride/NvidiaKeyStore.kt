package inc.`fun`.joyride

import android.content.Context
import android.util.Log
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties.*
import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.net.URL
import java.security.Key
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.spec.GCMParameterSpec
import javax.net.ssl.HttpsURLConnection

/**
 * Encrypted local storage for the user's BYOK AI API keys across multiple providers
 * (NVIDIA NIM, Google Gemini, OpenRouter, Groq, OpenAI, or any OpenAI-compatible endpoint).
 */
class NvidiaKeyStore(context: Context) {

    enum class BrainMode(val id: String, val label: String, val description: String) {
        ZERO_KEY_INSTANT(
            "zero_key_instant",
            "Zero-Key Instant Mode",
            "0 MB extra storage — instant native Accessibility commands & voice"
        ),
        OFFLINE_LOCAL_LLM(
            "offline_local_llm",
            "Zero-Key Offline AI Brain",
            "Runs a local Gemma / Qwen model on-device with no API key"
        ),
        CLOUD_BYOK(
            "cloud_byok",
            "Cloud BYOK Mode",
            "Optional user API key (Gemini, Groq, NVIDIA NIM, Ollama, custom)"
        );

        companion object {
            fun fromId(id: String?): BrainMode =
                entries.firstOrNull { it.id.equals(id, ignoreCase = true) } ?: ZERO_KEY_INSTANT
        }
    }

    enum class VoiceGender(val id: String, val label: String) {
        AUTO("auto", "Default voice"),
        MALE("male", "Male voice"),
        FEMALE("female", "Female voice");

        companion object {
            fun fromId(id: String?): VoiceGender =
                entries.firstOrNull { it.id.equals(id, ignoreCase = true) } ?: AUTO
        }
    }

    enum class Provider(
        val id: String,
        val displayName: String,
        val baseUrl: String,
        val getKeyUrl: String,
        val keyHint: String,
        val defaultModel: String,
        val presetModels: List<String>
    ) {
        NVIDIA(
            id = "nvidia",
            displayName = "NVIDIA NIM",
            baseUrl = "https://integrate.api.nvidia.com/v1",
            getKeyUrl = "https://build.nvidia.com/settings/api-keys",
            keyHint = "nvapi-...",
            defaultModel = "nvidia/nemotron-3.5-super-vl-120b-a12b",
            presetModels = listOf(
                "nvidia/nemotron-3.5-super-vl-120b-a12b",
                "deepseek-ai/deepseek-v4.1-flash",
                "meta/llama-3.2-90b-vision-instruct",
                "meta/llama-3.2-11b-vision-instruct"
            )
        ),
        GEMINI(
            id = "gemini",
            displayName = "Google Gemini",
            baseUrl = "https://generativelanguage.googleapis.com/v1beta/openai",
            getKeyUrl = "https://aistudio.google.com/apikey",
            keyHint = "AIza...",
            // flash-lite answers in roughly half the time of 2.5-flash on a screen-image prompt,
            // with a free tier on the same key.
            defaultModel = "gemini-2.5-flash-lite",
            presetModels = listOf(
                "gemini-2.5-flash-lite",
                "gemini-2.5-flash",
                "gemini-2.0-flash",
                "gemini-2.5-pro"
            )
        ),
        OPENROUTER(
            id = "openrouter",
            displayName = "OpenRouter",
            baseUrl = "https://openrouter.ai/api/v1",
            getKeyUrl = "https://openrouter.ai/keys",
            keyHint = "sk-or-v1-...",
            defaultModel = "openrouter/free",
            presetModels = listOf(
                "openrouter/free",
                "nvidia/nemotron-3.5-super-vl-120b-a12b:free",
                "google/gemma-4-26b-a4b-it:free",
                "meta-llama/llama-3.2-11b-vision-instruct",
                "openai/gpt-4o-mini",
                "anthropic/claude-3.5-sonnet"
            )
        ),
        GROQ(
            id = "groq",
            displayName = "Groq",
            baseUrl = "https://api.groq.com/openai/v1",
            getKeyUrl = "https://console.groq.com/keys",
            keyHint = "gsk_...",
            defaultModel = "meta-llama/llama-4-scout-17b-16e-instruct",
            presetModels = listOf(
                "meta-llama/llama-4-scout-17b-16e-instruct",
                "llama-3.3-70b-versatile",
                "llama-3.1-8b-instant"
            )
        ),
        OPENAI(
            id = "openai",
            displayName = "OpenAI",
            baseUrl = "https://api.openai.com/v1",
            getKeyUrl = "https://platform.openai.com/api-keys",
            keyHint = "sk-...",
            defaultModel = "gpt-4o-mini",
            presetModels = listOf(
                "gpt-4o-mini",
                "gpt-4o"
            )
        ),
        CUSTOM(
            id = "custom",
            displayName = "Custom / Ollama endpoint",
            baseUrl = "",
            getKeyUrl = "https://openrouter.ai/keys",
            keyHint = "API key (Bearer token)",
            defaultModel = "",
            presetModels = emptyList()
        );

        companion object {
            fun fromId(id: String?): Provider =
                entries.firstOrNull { it.id.equals(id, ignoreCase = true) } ?: NVIDIA
        }
    }

    companion object {
        const val DEFAULT_MODEL = "nvidia/nemotron-3.5-super-vl-120b-a12b"
        const val API_BASE_URL = "https://integrate.api.nvidia.com/v1"
        const val GET_KEY_URL = "https://build.nvidia.com/settings/api-keys"
        val PRESET_MODELS = Provider.NVIDIA.presetModels

        fun candidateModels(provider: Provider, preferred: String): List<String> {
            val cleanPreferred = preferred.trim()
            val list = mutableListOf<String>()
            if (cleanPreferred.isNotEmpty()) list.add(cleanPreferred)
            for (m in provider.presetModels) {
                if (m !in list) list.add(m)
            }
            return list
        }

        /**
         * Probes the provider with the preferred model first; if autoSelectFree is enabled and
         * the model fails with 402/404/429/5xx, automatically tries the next free/available model.
         */
        fun testConnectionAuto(
            provider: Provider,
            rawApiKey: String,
            rawModel: String,
            rawCustomBaseUrl: String = "",
            autoSelectFree: Boolean = true
        ): Triple<Boolean, String, String> {
            val candidates = if (autoSelectFree && provider != Provider.CUSTOM) {
                candidateModels(provider, rawModel)
            } else {
                listOf(rawModel.trim().ifEmpty { provider.defaultModel })
            }
            var lastMsg = "No models available."
            for (m in candidates) {
                val (ok, msg) = testConnection(provider, rawApiKey, m, rawCustomBaseUrl)
                if (ok) {
                    val note = if (m != rawModel.trim() && rawModel.trim().isNotEmpty()) {
                        "Auto-selected free/working model: $m"
                    } else {
                        msg
                    }
                    return Triple(true, note, m)
                }
                lastMsg = msg
                if (msg.startsWith("HTTP 401") || msg.startsWith("HTTP 403")) {
                    return Triple(false, msg, rawModel.trim())
                }
            }
            return Triple(false, lastMsg, rawModel.trim())
        }

        /**
         * Performs a lightweight test request against the provider's OpenAI-compatible
         * /chat/completions endpoint. Must be called off the main thread.
         */
        fun testConnection(
            provider: Provider,
            rawApiKey: String,
            rawModel: String,
            rawCustomBaseUrl: String = ""
        ): Pair<Boolean, String> {
            val apiKey = rawApiKey.trim()
            if (apiKey.isEmpty()) return false to "API key cannot be empty."

            val baseUrl = (if (provider == Provider.CUSTOM) rawCustomBaseUrl else provider.baseUrl)
                .trim().trimEnd('/')
            if (baseUrl.isEmpty() || !baseUrl.startsWith("https://")) {
                return false to "Enter a valid https:// base URL."
            }

            val model = rawModel.trim().ifEmpty { provider.defaultModel }
            if (model.isEmpty()) return false to "Enter a model ID."

            val body = JSONObject()
                .put("model", model)
                .put("max_tokens", 16)
                .put("temperature", 0)
                .put(
                    "messages",
                    JSONArray().put(
                        JSONObject()
                            .put("role", "user")
                            .put("content", "Reply with OK.")
                    )
                )

            val endpoint = "$baseUrl/chat/completions"
            val conn = try {
                (URL(endpoint).openConnection() as HttpsURLConnection).apply {
                    requestMethod = "POST"
                    connectTimeout = 12_000
                    readTimeout = 20_000
                    doOutput = true
                    setRequestProperty("Authorization", "Bearer $apiKey")
                    setRequestProperty("Content-Type", "application/json")
                    setRequestProperty("Accept", "application/json")
                    setRequestProperty("User-Agent", "Nano-Android/1.0")
                    if (provider == Provider.OPENROUTER) {
                        setRequestProperty("X-Title", "Nano")
                    }
                }
            } catch (e: Exception) {
                return false to "Invalid URL or network error: ${e.message ?: e.javaClass.simpleName}"
            }

            return try {
                conn.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }
                val code = conn.responseCode
                if (code in 200..299) {
                    true to "Connected! $model responded (HTTP $code)."
                } else {
                    val errBody = conn.errorStream?.bufferedReader()?.use { it.readText() }.orEmpty()
                    val parsed = extractErrorMessage(errBody)
                    false to "HTTP $code: $parsed"
                }
            } catch (e: Exception) {
                false to "Connection failed: ${e.message ?: e.javaClass.simpleName}"
            } finally {
                conn.disconnect()
            }
        }

        private val EMAIL_RE = Regex("[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\\.[A-Za-z]{2,}")
        private val UPI_RE = Regex("\b[A-Za-z0-9._-]{2,}@(?:upi|okaxis|okhdfcbank|okicici|oksbi|ybl|ibl|axl|paytm|apl)\b", RegexOption.IGNORE_CASE)
        private val PHONE_RE = Regex("(?<!\\d)(?:\\+?\\d{1,3}[\\s.-]?)?(?:\\(?\\d{3,5}\\)?[\\s.-]?)\\d{3,5}[\\s.-]?\\d{4}(?!\\d)")
        private val CARD_OR_ID_RE = Regex("(?<!\\d)(?:\\d[ -]?){12,19}(?!\\d)")
        private val OTP_RE = Regex("(?i)(otp|pin|passcode|password|cvv|code)\\s*[:=-]?\\s*\\d{4,8}")
        private val API_KEY_RE = Regex("\b(?:nvapi-|sk-or-v1-|sk-|gsk_|AIza)[A-Za-z0-9_-]{12,}\b")

        private val SENSITIVE_PACKAGE_HINTS = listOf(
            "bank", "paytm", "phonepe", "paisa", "gpay", "tez", "bhim", "upi",
            "wallet", "credit", "finance", "1password", "bitwarden", "keepass",
            "lastpass", "dashlane", "authy", "authenticator", "keystore", "wallet"
        )

        /** Strips personal data (emails, phone numbers, card/ID numbers, OTPs, UPI IDs, API keys). */
        fun redactPii(input: String): String {
            if (input.isEmpty()) return input
            return input
                .replace(API_KEY_RE, "[REDACTED_KEY]")
                .replace(OTP_RE, "$1: [REDACTED]")
                .replace(EMAIL_RE, "[REDACTED_EMAIL]")
                .replace(UPI_RE, "[REDACTED_UPI]")
                .replace(CARD_OR_ID_RE, "[REDACTED_NUMBER]")
                .replace(PHONE_RE, "[REDACTED_PHONE]")
        }

        fun isSensitivePackage(pkg: String?): Boolean {
            if (pkg.isNullOrBlank()) return false
            val lower = pkg.lowercase()
            return SENSITIVE_PACKAGE_HINTS.any { lower.contains(it) }
        }

        fun noTrainingNote(provider: Provider): String = when (provider) {
            Provider.OPENROUTER -> "No-training flag ON (data_collection: deny)."
            Provider.OPENAI -> "No-training flag ON (store: false)."
            Provider.GEMINI -> "No-training note: use a paid Gemini API key to disable logging."
            else -> "PII redaction ON. Check ${provider.displayName} API retention terms."
        }

        fun extractErrorMessage(raw: String): String {
            if (raw.isBlank()) return "Empty error response"
            return runCatching {
                val json = JSONObject(raw)
                when {
                    json.has("error") -> {
                        val err = json.get("error")
                        when (err) {
                            is JSONObject -> err.optString("message", err.toString())
                            else -> err.toString()
                        }
                    }
                    json.has("detail") -> json.optString("detail")
                    json.has("message") -> json.optString("message")
                    else -> raw
                }
            }.getOrDefault(raw).replace('\n', ' ').trim().take(160)
        }
    }

    private val store = context.getSharedPreferences("nvidia_account", Context.MODE_PRIVATE)
    private val alias = "joyride.nvidia"

    init {
        migrateLegacyKeyIfNeeded()
    }

    private fun migrateLegacyKeyIfNeeded() {
        val legacyKey = store.getString("api_key", null) ?: return
        if (!store.contains(keyPref(Provider.NVIDIA))) {
            val legacyModel = store.getString("model", null)
            val editor = store.edit()
                .putString(keyPref(Provider.NVIDIA), legacyKey)
                .putString("active_provider", Provider.NVIDIA.id)
            if (!legacyModel.isNullOrBlank()) {
                editor.putString(modelPref(Provider.NVIDIA), legacyModel.trim())
            }
            editor.remove("api_key").remove("model").apply()
        }
    }

    private fun keyPref(provider: Provider) = "api_key_${provider.id}"
    private fun modelPref(provider: Provider) = "model_${provider.id}"
    private fun baseUrlPref() = "custom_base_url"

    val activeProvider: Provider
        get() = Provider.fromId(store.getString("active_provider", Provider.NVIDIA.id))

    val hasKey: Boolean
        get() = !apiKey().isNullOrBlank()

    fun hasKeyFor(provider: Provider): Boolean = !apiKey(provider).isNullOrBlank()

    private fun key(recreate: Boolean = false): Key {
        val keys = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        if (recreate) {
            runCatching { keys.deleteEntry(alias) }
        }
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

    private fun encrypt(plain: String): String {
        return try {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, key())
            Base64.encodeToString(cipher.iv + cipher.doFinal(plain.toByteArray(Charsets.UTF_8)), Base64.NO_WRAP)
        } catch (_: Exception) {
            // Recreate keystore entry if invalidated by OS / lock-screen change.
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, key(recreate = true))
            Base64.encodeToString(cipher.iv + cipher.doFinal(plain.toByteArray(Charsets.UTF_8)), Base64.NO_WRAP)
        }
    }

    private fun decrypt(encoded: String?): String? {
        if (encoded.isNullOrBlank()) return null
        val data = runCatching { Base64.decode(encoded, Base64.NO_WRAP) }.getOrNull() ?: return null
        if (data.size <= 12) return null
        // One attempt with the current key, then one after rebuilding the Keystore entry. Rebuilding
        // cannot recover an old ciphertext, but it keeps later saves working instead of failing
        // forever behind a stale, undecryptable blob.
        runCatching {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, data.copyOf(12)))
            String(cipher.doFinal(data, 12, data.size - 12), Charsets.UTF_8).trim().ifEmpty { null }
        }.onSuccess { if (it != null) return it }
        runCatching {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, key(recreate = true), GCMParameterSpec(128, data.copyOf(12)))
            String(cipher.doFinal(data, 12, data.size - 12), Charsets.UTF_8).trim().ifEmpty { null }
        }.onSuccess { if (it != null) return it }
        Log.w("nano", "Stored API key could not be decrypted — ask the user to re-enter it once")
        return null
    }

    /** Wipes only the stored ciphertext for [provider], keeping every other setting intact. */
    private fun dropKey(provider: Provider) {
        store.edit().remove(keyPref(provider)).apply()
    }

    fun save(
        rawApiKey: String,
        selectedModel: String = model(),
        provider: Provider = activeProvider,
        customBaseUrl: String = customBaseUrl()
    ) {
        val trimmedKey = rawApiKey.trim()
        require(trimmedKey.isNotEmpty()) { "API key cannot be empty" }
        val modelToSave = selectedModel.trim().ifEmpty { provider.defaultModel }
        val editor = store.edit()
            .putString("active_provider", provider.id)
            .putString(keyPref(provider), encrypt(trimmedKey))
            .putString(modelPref(provider), modelToSave)
        if (provider == Provider.CUSTOM) {
            editor.putString(baseUrlPref(), customBaseUrl.trim().trimEnd('/'))
        }
        check(editor.commit())
    }

    fun saveActiveProvider(provider: Provider) {
        store.edit().putString("active_provider", provider.id).apply()
    }

    fun saveModel(selectedModel: String, provider: Provider = activeProvider) {
        val modelToSave = selectedModel.trim().ifEmpty { provider.defaultModel }
        store.edit().putString(modelPref(provider), modelToSave).apply()
    }

    fun apiKey(provider: Provider = activeProvider): String? {
        val blob = store.getString(keyPref(provider), null) ?: return null
        val plain = decrypt(blob)
        // A blob that will never decrypt is dead weight: clear it so the next save is clean.
        if (plain == null) dropKey(provider)
        return plain
    }

    fun model(provider: Provider = activeProvider): String =
        store.getString(modelPref(provider), null)
            ?.trim()
            ?.takeUnless { it.isNullOrEmpty() }
            ?: provider.defaultModel

    fun customBaseUrl(): String =
        store.getString(baseUrlPref(), "").orEmpty().trim().trimEnd('/')

    fun baseUrl(provider: Provider = activeProvider): String =
        (if (provider == Provider.CUSTOM) customBaseUrl() else provider.baseUrl).trimEnd('/')

    fun autoModelEnabled(): Boolean =
        store.getBoolean("auto_model", true)

    fun saveAutoModel(enabled: Boolean) {
        store.edit().putBoolean("auto_model", enabled).apply()
    }

    fun privacyShieldEnabled(): Boolean =
        store.getBoolean("privacy_shield", true)

    fun savePrivacyShield(enabled: Boolean) {
        store.edit().putBoolean("privacy_shield", enabled).apply()
    }

    fun sendScreenshotsEnabled(): Boolean =
        store.getBoolean("send_screenshots", true)

    fun saveSendScreenshots(enabled: Boolean) {
        store.edit().putBoolean("send_screenshots", enabled).apply()
    }

    fun voiceGender(): VoiceGender =
        VoiceGender.fromId(store.getString("voice_gender", VoiceGender.AUTO.id))

    fun saveVoiceGender(gender: VoiceGender) {
        store.edit().putString("voice_gender", gender.id).apply()
    }

    /** Speech engine: "system" (Android TTS) or "offline" (bundled Kokoro, no network). */
    fun ttsEngine(): String = store.getString("tts_engine", "system").orEmpty()

    fun saveTtsEngine(engine: String) {
        store.edit().putString("tts_engine", engine).apply()
    }

    fun offlineVoice(): String =
        store.getString("offline_voice", "af_heart").orEmpty().ifEmpty { "af_heart" }

    fun saveOfflineVoice(voice: String) {
        store.edit().putString("offline_voice", voice).apply()
    }

    /** 0..1 where .5 is normal pace. Only the offline engine uses it. */
    fun voiceSpeed(): Float = store.getFloat("voice_speed", .5f)

    fun saveVoiceSpeed(speed: Float) {
        store.edit().putFloat("voice_speed", speed.coerceIn(0f, 1f)).apply()
    }

    fun brainMode(): BrainMode =
        BrainMode.fromId(store.getString("brain_mode", BrainMode.ZERO_KEY_INSTANT.id))

    fun saveBrainMode(mode: BrainMode) {
        store.edit().putString("brain_mode", mode.id).apply()
    }

    fun localModelFile(): java.io.File? {
        val path = store.getString("local_model_path", null)?.takeIf { it.isNotBlank() } ?: return null
        return java.io.File(path).takeIf { it.exists() && it.length() > 1_000_000L }
    }

    fun saveLocalModelFile(file: java.io.File?) {
        if (file == null) store.edit().remove("local_model_path").apply()
        else store.edit().putString("local_model_path", file.absolutePath).apply()
    }

    fun userName(): String =
        store.getString("user_name", "").orEmpty().trim()

    fun saveUserName(name: String) {
        store.edit().putString("user_name", name.trim().take(40)).apply()
    }

    fun getKeyUrl(provider: Provider = activeProvider): String = provider.getKeyUrl

    fun clear() {
        store.edit().clear().apply()
        runCatching {
            KeyStore.getInstance("AndroidKeyStore").apply { load(null) }.deleteEntry(alias)
        }
    }
}
