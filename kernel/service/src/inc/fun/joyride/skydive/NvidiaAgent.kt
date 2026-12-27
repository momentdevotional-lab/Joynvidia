package inc.`fun`.joyride.skydive

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.graphics.Rect
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.util.Base64
import android.util.Log
import android.view.accessibility.AccessibilityNodeInfo
import inc.`fun`.joyride.MainActivity
import inc.`fun`.joyride.NvidiaKeyStore
import inc.`fun`.joyride.R
import kotlinx.coroutines.*
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.net.URL
import java.util.Locale
import java.util.UUID
import javax.net.ssl.HttpsURLConnection

/**
 * Free, open-source voice + vision screen agent powered by the user's NVIDIA NIM API key.
 * Replaces OpenAI Skydive WebRTC signaling with:
 *   Android SpeechRecognizer -> MediaProjection JPEG + Accessibility tree -> NVIDIA NIM VLM -> SkydiveForeground.dispatch
 */
internal class NvidiaAgent(
    private val owner: SkydiveForeground,
    private val ax: SkydiveWindows,
    private val permission: Intent,
    private val initialTask: String
) : AutoCloseable {

    companion object {
        private const val TAG = "JoyrideNVIDIA"
        private const val MAX_IMAGE_WIDTH = 720
        private const val JPEG_QUALITY = 65
        private const val MAX_STEPS_PER_COMMAND = 12
        private const val MAX_UI_NODES = 80
        private const val CONNECT_TIMEOUT_MS = 15_000
        private const val READ_TIMEOUT_MS = 45_000
    }

    private val main = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO + CoroutineName("NvidiaAgent"))
    private val keyStore = NvidiaKeyStore(owner)

    private var projection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null
    private var captureWidth = 0
    private var captureHeight = 0

    private var recognizer: SpeechRecognizer? = null
    private var tts: TextToSpeech? = null
    @Volatile private var ttsReady = false
    @Volatile private var closed = false
    @Volatile var muted: Boolean = false
        private set
    @Volatile private var runningTask = false

    private var currentJob: Job? = null

    fun start() {
        val apiKey = keyStore.apiKey()
        if (apiKey.isNullOrBlank()) {
            finish("Add your NVIDIA API key in Joyride settings.")
            return
        }
        try {
            setupProjection()
            setupTts()
            if (initialTask.isNotBlank()) {
                owner.connected(voice = false)
                runCommand(initialTask)
            } else {
                setupSpeechRecognizer()
                owner.connected(voice = true)
                speak("Listening.") {
                    if (!closed && !muted && !runningTask) startListening()
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "Failed to start NvidiaAgent", e)
            finish("Could not start screen capture: ${e.message ?: e.javaClass.simpleName}")
        }
    }

    fun setMuted(value: Boolean) {
        if (closed) return
        muted = value
        main.post {
            if (closed) return@post
            if (muted) {
                stopListening()
                MainActivity.update(owner.getString(R.string.microphone_muted))
            } else {
                MainActivity.update(owner.getString(R.string.listening))
                if (!runningTask) startListening()
            }
        }
    }

    fun interrupt() {
        currentJob?.cancel()
        currentJob = null
        runningTask = false
    }

    fun resize(width: Int, height: Int) {
        if (closed || width <= 0 || height <= 0) return
        val scale = if (width > MAX_IMAGE_WIDTH) MAX_IMAGE_WIDTH.toFloat() / width else 1f
        val nextW = (width * scale).toInt().coerceAtLeast(2)
        val nextH = (height * scale).toInt().coerceAtLeast(2)
        if (nextW == captureWidth && nextH == captureHeight) return
        captureWidth = nextW
        captureHeight = nextH
        main.post {
            if (closed) return@post
            imageReader?.close()
            val reader = ImageReader.newInstance(captureWidth, captureHeight, PixelFormat.RGBA_8888, 2)
            imageReader = reader
            virtualDisplay?.resize(captureWidth, captureHeight, owner.resources.displayMetrics.densityDpi)
            virtualDisplay?.surface = reader.surface
        }
    }

    private fun setupProjection() {
        val manager = owner.getSystemService(MediaProjectionManager::class.java)!!
        val proj = manager.getMediaProjection(android.app.Activity.RESULT_OK, permission)
            ?: error("MediaProjection unavailable")
        proj.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() = finish(null)
        }, main)
        projection = proj

        val metrics = owner.resources.displayMetrics
        val scale = if (metrics.widthPixels > MAX_IMAGE_WIDTH) MAX_IMAGE_WIDTH.toFloat() / metrics.widthPixels else 1f
        captureWidth = (metrics.widthPixels * scale).toInt().coerceAtLeast(2)
        captureHeight = (metrics.heightPixels * scale).toInt().coerceAtLeast(2)

        val reader = ImageReader.newInstance(captureWidth, captureHeight, PixelFormat.RGBA_8888, 2)
        imageReader = reader
        virtualDisplay = proj.createVirtualDisplay(
            "JoyrideNvidiaCapture",
            captureWidth,
            captureHeight,
            metrics.densityDpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            reader.surface,
            null,
            main
        )
    }

    private fun setupTts() {
        tts = TextToSpeech(owner) { status ->
            if (status == TextToSpeech.SUCCESS) {
                tts?.language = Locale.getDefault()
                ttsReady = true
            }
        }
    }

    private fun speak(text: String, onDone: (() -> Unit)? = null) {
        val clean = text.trim()
        if (closed || clean.isEmpty() || !ttsReady) {
            onDone?.invoke()
            return
        }
        val engine = tts ?: run { onDone?.invoke(); return }
        val utteranceId = UUID.randomUUID().toString()
        engine.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(id: String?) {}
            override fun onDone(id: String?) {
                if (id == utteranceId) main.post { onDone?.invoke() }
            }
            @Deprecated("Deprecated in Java")
            override fun onError(id: String?) {
                if (id == utteranceId) main.post { onDone?.invoke() }
            }
        })
        engine.speak(clean, TextToSpeech.QUEUE_FLUSH, null, utteranceId)
    }

    private fun setupSpeechRecognizer() {
        if (!SpeechRecognizer.isRecognitionAvailable(owner)) {
            MainActivity.update("Speech recognition unavailable on this device.")
            return
        }
        val sr = SpeechRecognizer.createSpeechRecognizer(owner)
        sr.setRecognitionListener(object : RecognitionListener {
            override fun onReadyForSpeech(params: Bundle?) {
                if (!closed && !muted) MainActivity.update(owner.getString(R.string.listening))
            }
            override fun onBeginningOfSpeech() {}
            override fun onRmsChanged(rmsdB: Float) {}
            override fun onBufferReceived(buffer: ByteArray?) {}
            override fun onEndOfSpeech() {}
            override fun onError(error: Int) {
                if (closed || muted || runningTask) return
                // Restart listening gently after transient silence/no-match errors.
                main.postDelayed({
                    if (!closed && !muted && !runningTask) startListening()
                }, 600)
            }
            override fun onResults(results: Bundle?) {
                val spoken = results
                    ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                    ?.firstOrNull()
                    ?.trim()
                    .orEmpty()
                if (spoken.isNotEmpty() && !closed) {
                    if (spoken.equals("stop", ignoreCase = true) ||
                        spoken.equals("stop joyride", ignoreCase = true)
                    ) {
                        finish(null)
                        return
                    }
                    runCommand(spoken)
                } else if (!closed && !muted && !runningTask) {
                    main.postDelayed({ if (!closed && !muted && !runningTask) startListening() }, 400)
                }
            }
            override fun onPartialResults(partialResults: Bundle?) {}
            override fun onEvent(eventType: Int, params: Bundle?) {}
        })
        recognizer = sr
    }

    private fun startListening() {
        if (closed || muted || runningTask) return
        val sr = recognizer ?: return
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, false)
            putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
        }
        runCatching { sr.startListening(intent) }
    }

    private fun stopListening() {
        runCatching { recognizer?.cancel() }
    }

    private fun runCommand(goal: String) {
        currentJob?.cancel()
        runningTask = true
        stopListening()
        MainActivity.update("Working: $goal")

        currentJob = scope.launch {
            val history = mutableListOf<String>()
            try {
                for (step in 1..MAX_STEPS_PER_COMMAND) {
                    if (closed || !isActive) break
                    owner.observe()
                    val frameJpeg = captureScreenshotBase64()
                    val uiTree = dumpUiElements()
                    val screenW = captureWidth
                    val screenH = captureHeight
                    if (screenW <= 0 || screenH <= 0) {
                        delay(300)
                        continue
                    }

                    // Register a valid frame with SkydiveForeground so dispatch() accepts coordinates.
                    withContext(Dispatchers.Main) {
                        owner.frame(owner.generation, System.currentTimeMillis(), screenW, screenH)
                    }

                    val actionJson = requestNextAction(
                        goal = goal,
                        step = step,
                        maxSteps = MAX_STEPS_PER_COMMAND,
                        width = screenW,
                        height = screenH,
                        uiElements = uiTree,
                        history = history,
                        screenshotBase64 = frameJpeg
                    ) ?: break

                    val action = actionJson.optString("action", "done").lowercase(Locale.ROOT)
                    val say = actionJson.optString("say", "").trim()
                    if (say.isNotEmpty()) {
                        showLabel(say)
                        history.add("step $step: $action ($say)")
                    } else {
                        history.add("step $step: $action")
                    }

                    if (action == "done") {
                        if (say.isNotEmpty()) {
                            speakAndWait(say)
                        }
                        break
                    }

                    if (action == "wait") {
                        delay(actionJson.optLong("ms", 900L).coerceIn(200L, 3000L))
                        continue
                    }

                    val ok = executeAction(action, actionJson)
                    if (!ok) history.add("step $step result: failed")
                    delay(750)
                }
            } catch (_: CancellationException) {
                // Cancelled cleanly.
            } catch (e: Exception) {
                Log.w(TAG, "Command loop error", e)
                speakAndWait("Sorry, I hit an error: ${e.message?.take(80) ?: "unknown error"}")
            } finally {
                runningTask = false
                if (!closed && !muted && initialTask.isBlank()) {
                    main.post {
                        MainActivity.update(owner.getString(R.string.listening))
                        startListening()
                    }
                } else if (!closed && initialTask.isNotBlank()) {
                    finish(null)
                }
            }
        }
    }

    private suspend fun speakAndWait(text: String) = suspendCancellableCoroutine<Unit> { cont ->
        speak(text) {
            if (cont.isActive) cont.resume(Unit) {}
        }
    }

    private fun showLabel(text: String) {
        val params = JSONObject()
            .put("text", text)
            .put("input_window", owner.generation)
        main.post {
            owner.dispatch("skydive_label", params) {}
        }
    }

    private suspend fun executeAction(action: String, p: JSONObject): Boolean =
        suspendCancellableCoroutine { cont ->
            main.post {
                val epoch = owner.generation
                val done: (Boolean) -> Unit = { ok ->
                    if (cont.isActive) cont.resume(ok) {}
                }
                when (action) {
                    "tap", "click" -> {
                        val payload = JSONObject()
                            .put("x", p.optInt("x", 0))
                            .put("y", p.optInt("y", 0))
                            .put("input_window", epoch)
                        owner.dispatch("click", payload, done)
                    }
                    "long_press" -> {
                        val payload = JSONObject()
                            .put("x", p.optInt("x", 0))
                            .put("y", p.optInt("y", 0))
                            .put("mouse_button", "right")
                            .put("input_window", epoch)
                        owner.dispatch("click", payload, done)
                    }
                    "swipe", "drag" -> {
                        val payload = JSONObject()
                            .put("from_x", p.optInt("from_x", p.optInt("x", 0)))
                            .put("from_y", p.optInt("from_y", p.optInt("y", 0)))
                            .put("to_x", p.optInt("to_x", p.optInt("x", 0)))
                            .put("to_y", p.optInt("to_y", p.optInt("y", 0)))
                            .put("input_window", epoch)
                        owner.dispatch("drag", payload, done)
                    }
                    "scroll" -> {
                        val dir = p.optString("direction", "down").lowercase(Locale.ROOT)
                        val cx = captureWidth / 2
                        val (fy, ty) = when (dir) {
                            "up" -> (captureHeight * 0.25).toInt() to (captureHeight * 0.75).toInt()
                            else -> (captureHeight * 0.75).toInt() to (captureHeight * 0.25).toInt()
                        }
                        val payload = JSONObject()
                            .put("from_x", cx)
                            .put("from_y", fy)
                            .put("to_x", cx)
                            .put("to_y", ty)
                            .put("input_window", epoch)
                        owner.dispatch("drag", payload, done)
                    }
                    "type" -> {
                        val payload = JSONObject()
                            .put("text", p.optString("text", ""))
                            .put("input_window", epoch)
                        owner.dispatch("type_text", payload, done)
                    }
                    "back" -> {
                        val payload = JSONObject()
                            .put("key", "back")
                            .put("input_window", epoch)
                        owner.dispatch("press_key", payload, done)
                    }
                    "home" -> {
                        val ok = ax.performGlobalAction(android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_HOME)
                        done(ok)
                    }
                    "enter" -> {
                        val payload = JSONObject()
                            .put("key", "enter")
                            .put("input_window", epoch)
                        owner.dispatch("press_key", payload, done)
                    }
                    "open_app" -> {
                        val pkg = p.optString("package", "").trim()
                        val launch = if (pkg.isNotEmpty()) owner.packageManager.getLaunchIntentForPackage(pkg) else null
                        if (launch != null) {
                            launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                            runCatching { ax.startActivity(launch); done(true) }.onFailure { done(false) }
                        } else {
                            done(false)
                        }
                    }
                    else -> done(false)
                }
            }
        }

    private fun captureScreenshotBase64(): String? {
        val reader = imageReader ?: return null
        val image = reader.acquireLatestImage() ?: return null
        return try {
            val plane = image.planes[0]
            val buffer = plane.buffer
            val pixelStride = plane.pixelStride
            val rowStride = plane.rowStride
            val rowPadding = rowStride - pixelStride * image.width
            val bitmap = Bitmap.createBitmap(
                image.width + rowPadding / pixelStride,
                image.height,
                Bitmap.Config.ARGB_8888
            )
            bitmap.copyPixelsFromBuffer(buffer)
            val cropped = Bitmap.createBitmap(bitmap, 0, 0, image.width, image.height)
            bitmap.recycle()
            val out = ByteArrayOutputStream()
            cropped.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, out)
            cropped.recycle()
            Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP)
        } catch (e: Exception) {
            Log.w(TAG, "Screenshot capture failed", e)
            null
        } finally {
            image.close()
        }
    }

    private fun dumpUiElements(): JSONArray {
        val items = JSONArray()
        val root = runCatching { ax.rootInActiveWindow }.getOrNull() ?: return items
        val realW = ax.resources.displayMetrics.widthPixels.coerceAtLeast(1)
        val realH = ax.resources.displayMetrics.heightPixels.coerceAtLeast(1)
        val sx = captureWidth.toFloat() / realW
        val sy = captureHeight.toFloat() / realH

        val queue = ArrayDeque<AccessibilityNodeInfo>()
        queue.add(root)
        val rect = Rect()

        while (queue.isNotEmpty() && items.length() < MAX_UI_NODES) {
            val node = queue.removeFirst()
            val text = node.text?.toString()?.trim().orEmpty()
            val desc = node.contentDescription?.toString()?.trim().orEmpty()
            val useful = node.isClickable || node.isEditable || text.isNotEmpty() || desc.isNotEmpty()
            if (useful && !node.isPassword) {
                node.getBoundsInScreen(rect)
                if (rect.width() > 0 && rect.height() > 0) {
                    val obj = JSONObject()
                        .put("cx", (rect.centerX() * sx).toInt())
                        .put("cy", (rect.centerY() * sy).toInt())
                    if (text.isNotEmpty()) obj.put("text", text.take(80))
                    if (desc.isNotEmpty()) obj.put("desc", desc.take(80))
                    if (node.isClickable) obj.put("click", true)
                    if (node.isEditable) obj.put("edit", true)
                    items.put(obj)
                }
            }
            for (i in 0 until node.childCount) {
                node.getChild(i)?.let(queue::addLast)
            }
        }
        return items
    }

    private fun requestNextAction(
        goal: String,
        step: Int,
        maxSteps: Int,
        width: Int,
        height: Int,
        uiElements: JSONArray,
        history: List<String>,
        screenshotBase64: String?
    ): JSONObject? {
        val apiKey = keyStore.apiKey() ?: return null
        val model = keyStore.model()

        val systemPrompt = """
            You are Joy, an Android phone control agent.
            Given the user's goal, current screen image (${width}x${height}), and UI elements JSON (coordinates cx,cy are in the same ${width}x${height} space), output EXACTLY ONE raw JSON object with no markdown fences and no extra text.
            Allowed actions:
            - {"action":"tap","x":int,"y":int,"say":"short status"}
            - {"action":"long_press","x":int,"y":int,"say":"short status"}
            - {"action":"swipe","from_x":int,"from_y":int,"to_x":int,"to_y":int,"say":"short status"}
            - {"action":"scroll","direction":"up|down","say":"short status"}
            - {"action":"type","text":"string","say":"short status"}
            - {"action":"enter","say":"short status"}
            - {"action":"back","say":"short status"}
            - {"action":"home","say":"short status"}
            - {"action":"open_app","package":"com.example.app","say":"short status"}
            - {"action":"wait","ms":800,"say":"short status"}
            - {"action":"done","say":"concise spoken reply"}
            Never enter passwords or payment info. If finished or stuck, return {"action":"done","say":"..."}.
        """.trimIndent()

        val userText = buildString {
            appendLine("Goal: $goal")
            appendLine("Step: $step / $maxSteps")
            if (history.isNotEmpty()) appendLine("History: ${history.takeLast(5).joinToString(" | ")}")
            appendLine("UI elements: $uiElements")
        }

        val content = JSONArray().put(JSONObject().put("type", "text").put("text", userText))
        if (!screenshotBase64.isNullOrEmpty()) {
            content.put(
                JSONObject()
                    .put("type", "image_url")
                    .put(
                        "image_url",
                        JSONObject().put("url", "data:image/jpeg;base64,$screenshotBase64")
                    )
            )
        }

        val body = JSONObject()
            .put("model", model)
            .put("temperature", 0.1)
            .put("max_tokens", 256)
            .put(
                "messages",
                JSONArray()
                    .put(JSONObject().put("role", "system").put("content", systemPrompt))
                    .put(JSONObject().put("role", "user").put("content", content))
            )

        // Retry with short backoff on HTTP 429 or transient 5xx.
        var lastError: Exception? = null
        for (attempt in 0..2) {
            val conn = (URL("${NvidiaKeyStore.API_BASE_URL}/chat/completions")
                .openConnection() as HttpsURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = CONNECT_TIMEOUT_MS
                readTimeout = READ_TIMEOUT_MS
                doOutput = true
                setRequestProperty("Authorization", "Bearer $apiKey")
                setRequestProperty("Content-Type", "application/json")
                setRequestProperty("Accept", "application/json")
            }
            try {
                conn.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }
                val code = conn.responseCode
                if (code == 429 || code in 500..599) {
                    lastError = IllegalStateException("NVIDIA API HTTP $code")
                    Thread.sleep(1000L * (attempt + 1))
                    continue
                }
                if (code !in 200..299) {
                    val errText = conn.errorStream?.bufferedReader()?.use { it.readText() }.orEmpty()
                    Log.w(TAG, "NVIDIA API error $code: ${errText.take(240)}")
                    throw IllegalStateException("NVIDIA API HTTP $code")
                }
                val raw = conn.inputStream.bufferedReader().use { it.readText() }
                val reply = JSONObject(raw)
                    .getJSONArray("choices")
                    .getJSONObject(0)
                    .getJSONObject("message")
                    .getString("content")
                return extractJsonObject(reply)
            } catch (e: Exception) {
                lastError = e
                if (attempt < 2) Thread.sleep(800L * (attempt + 1))
            } finally {
                conn.disconnect()
            }
        }
        throw lastError ?: IllegalStateException("NVIDIA API call failed")
    }

    private fun extractJsonObject(text: String): JSONObject {
        val cleaned = text.trim()
            .removePrefix("```json")
            .removePrefix("```")
            .removeSuffix("```")
            .trim()
        val start = cleaned.indexOf('{')
        val end = cleaned.lastIndexOf('}')
        if (start >= 0 && end > start) {
            return JSONObject(cleaned.substring(start, end + 1))
        }
        return JSONObject().put("action", "done").put("say", cleaned.take(160))
    }

    private fun finish(reason: String?) {
        main.post { if (!closed) owner.end(reason) }
    }

    override fun close() {
        closed = true
        currentJob?.cancel()
        scope.cancel()
        main.post {
            runCatching { recognizer?.destroy() }
            recognizer = null
            runCatching { tts?.stop(); tts?.shutdown() }
            tts = null
            runCatching { virtualDisplay?.release() }
            virtualDisplay = null
            runCatching { imageReader?.close() }
            imageReader = null
            runCatching { projection?.stop() }
            projection = null
        }
    }
}
