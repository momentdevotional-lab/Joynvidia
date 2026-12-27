package inc.`fun`.joyride.skydive

import android.content.Context
import android.util.Log
import com.google.mediapipe.tasks.genai.llminference.LlmInference
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

/**
 * Optional on-device local LLM engine powered by MediaPipe LLM Inference (`tasks-genai`).
 *
 * Stores downloaded `.task` / `.litertlm` model files inside `context.filesDir/models/`.
 * No cloud API key is required when a quantized model (such as Gemma 3n / Gemma 4 E2B or
 * Qwen 2.5 1.5B/3B) is installed locally.
 */
class OnDeviceLlmBrain(private val context: Context) : AutoCloseable {

    data class ModelPreset(
        val id: String,
        val displayName: String,
        val fileName: String,
        val sizeHint: String,
        val downloadUrl: String
    )

    companion object {
        private const val TAG = "OnDeviceLlmBrain"

        val PRESETS = listOf(
            ModelPreset(
                id = "gemma_3n_e2b",
                displayName = "Gemma 3n E2B (INT4)",
                fileName = "gemma-3n-e2b-it-int4.task",
                sizeHint = "~1.9 GB",
                downloadUrl = "https://huggingface.co/google/gemma-3n-E2B-it-litert-preview/resolve/main/gemma-3n-E2B-it-int4.task"
            ),
            ModelPreset(
                id = "qwen_25_15b",
                displayName = "Qwen 2.5 1.5B Instruct (INT4)",
                fileName = "qwen2.5-1.5b-instruct-int4.task",
                sizeHint = "~1.1 GB",
                downloadUrl = "https://huggingface.co/litert-community/Qwen2.5-1.5B-Instruct/resolve/main/Qwen2.5-1.5B-Instruct_multi-prefill-seq_q8_ekv1280.task"
            ),
            ModelPreset(
                id = "qwen_25_3b",
                displayName = "Qwen 2.5 3B Instruct (INT4)",
                fileName = "qwen2.5-3b-instruct-int4.task",
                sizeHint = "~2.0 GB",
                downloadUrl = "https://huggingface.co/litert-community/Qwen2.5-3B-Instruct/resolve/main/Qwen2.5-3B-Instruct_multi-prefill-seq_q8_ekv1280.task"
            )
        )

        fun modelsDir(context: Context): File = File(context.filesDir, "models").apply { mkdirs() }

        fun listInstalledModels(context: Context): List<File> =
            modelsDir(context)
                .listFiles { f -> f.isFile && (f.name.endsWith(".task") || f.name.endsWith(".litertlm")) && f.length() > 1_000_000L }
                ?.sortedBy { it.name }
                ?: emptyList()
    }

    private var inference: LlmInference? = null
    private var loadedPath: String? = null

    fun isModelLoaded(): Boolean = inference != null

    suspend fun loadModel(modelFile: File): Boolean = withContext(Dispatchers.IO) {
        if (!modelFile.exists() || modelFile.length() < 1_000_000L) return@withContext false
        if (loadedPath == modelFile.absolutePath && inference != null) return@withContext true
        close()
        runCatching {
            val options = LlmInference.LlmInferenceOptions.builder()
                .setModelPath(modelFile.absolutePath)
                .setMaxTokens(256)
                .build()
            inference = LlmInference.createFromOptions(context, options)
            loadedPath = modelFile.absolutePath
            Log.i(TAG, "Loaded local model: ${modelFile.name}")
            true
        }.getOrElse { err ->
            Log.e(TAG, "Failed to load local model ${modelFile.name}", err)
            false
        }
    }

    suspend fun generateReply(prompt: String): String? = withContext(Dispatchers.IO) {
        val engine = inference ?: return@withContext null
        runCatching {
            engine.generateResponse(prompt)?.trim()?.takeIf { it.isNotEmpty() }
        }.getOrElse { err ->
            Log.e(TAG, "Local inference error", err)
            null
        }
    }

    suspend fun downloadModel(
        url: String,
        targetFileName: String,
        onProgress: (percent: Int) -> Unit
    ): File? = withContext(Dispatchers.IO) {
        val dest = File(modelsDir(context), targetFileName)
        val tmp = File(modelsDir(context), "$targetFileName.part")
        var conn: HttpURLConnection? = null
        try {
            conn = (URL(url).openConnection() as HttpURLConnection).apply {
                instanceFollowRedirects = true
                connectTimeout = 20_000
                readTimeout = 60_000
                setRequestProperty("User-Agent", "Nano-Android/1.0")
            }
            if (conn.responseCode !in 200..299) {
                Log.w(TAG, "Download HTTP ${conn.responseCode} for $url")
                return@withContext null
            }
            val total = conn.contentLengthLong.coerceAtLeast(1L)
            var downloaded = 0L
            var lastPct = -1
            conn.inputStream.use { input ->
                tmp.outputStream().use { output ->
                    val buf = ByteArray(64 * 1024)
                    while (true) {
                        val read = input.read(buf)
                        if (read <= 0) break
                        output.write(buf, 0, read)
                        downloaded += read
                        val pct = ((downloaded * 100L) / total).toInt().coerceIn(0, 100)
                        if (pct != lastPct) {
                            lastPct = pct
                            onProgress(pct)
                        }
                    }
                }
            }
            if (dest.exists()) dest.delete()
            if (tmp.renameTo(dest)) dest else null
        } catch (e: Exception) {
            Log.e(TAG, "Model download failed", e)
            tmp.delete()
            null
        } finally {
            conn?.disconnect()
        }
    }

    override fun close() {
        runCatching { inference?.close() }
        inference = null
        loadedPath = null
    }
}
