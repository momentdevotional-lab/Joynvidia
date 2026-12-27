package inc.`fun`.joyride.skydive

import android.accessibilityservice.AccessibilityService
import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.graphics.Rect
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.BatteryManager
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.os.StatFs
import android.provider.Settings
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.speech.tts.Voice
import android.util.Base64
import android.util.Log
import android.view.accessibility.AccessibilityNodeInfo
import inc.`fun`.joyride.MainActivity
import inc.`fun`.joyride.NvidiaKeyStore
import inc.`fun`.joyride.R
import kotlinx.coroutines.*
import kotlin.coroutines.resume
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID
import javax.net.ssl.HttpsURLConnection

/**
 * Smooth, low-lag voice + vision screen agent supporting multiple AI providers:
 * NVIDIA NIM, Google Gemini, OpenRouter, Groq, OpenAI, and custom OpenAI-compatible endpoints.
 */
internal class NvidiaAgent(
    private val owner: SkydiveForeground,
    private val ax: SkydiveWindows,
    private val permission: Intent,
    private val initialTask: String
) : AutoCloseable {

    companion object {
        private const val TAG = "nanoAgent"
        private const val MAX_IMAGE_WIDTH = 480
        private const val JPEG_QUALITY = 52
        private const val MAX_STEPS_PER_COMMAND = 12
        private const val MAX_UI_NODES = 65
        private const val CONNECT_TIMEOUT_MS = 8_000
        private const val READ_TIMEOUT_MS = 25_000
        private const val ECHO_GUARD_MS = 180L
        private const val CAPTURE_WAIT_MS = 250L
        private const val MAX_TOKENS = 320
        private const val MAX_TTS_WAIT_MS = 10_000L
        /** How long the cursor takes to fly to a target before the press is injected. */
        private const val FLIGHT_MS = 220L
        /** Post-gesture settle before the next screenshot. */
        private const val STEP_SETTLE_MS = 220L
    }

    private val main = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO + CoroutineName("nanoAgent"))
    private val keyStore = NvidiaKeyStore(owner)
    private val audioManager = owner.getSystemService(AudioManager::class.java)

    private var projection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null
    private var captureWidth = 0
    private var captureHeight = 0
    private var reusableBitmap: Bitmap? = null

    private var recognizer: SpeechRecognizer? = null
    private var isListening = false
    private var consecutiveListenErrors = 0
    private var restartListenRunnable: Runnable? = null
    private var listenWatchdogRunnable: Runnable? = null

    private var tts: TextToSpeech? = null
    private var offlineTts: KokoroTts? = null
    @Volatile private var ttsReady = false
    private var pendingSpeech: Pair<String, (() -> Unit)?>? = null
    private var activeFocusRequest: AudioFocusRequest? = null

    @Volatile private var closed = false
    @Volatile var muted: Boolean = false
        private set
    @Volatile private var runningTask = false
    @Volatile private var speaking = false

    private var currentJob: Job? = null

    fun start() {
        val provider = keyStore.activeProvider
        val apiKey = keyStore.apiKey(provider)
        if (apiKey.isNullOrBlank()) {
            finish("Add your ${provider.displayName} API key in nano settings.")
            return
        }
        try {
            setupProjection()
            owner.setFrameSize(captureWidth, captureHeight)
            setupTts()
            if (initialTask.isNotBlank()) {
                owner.connected(voice = false)
                runCommand(initialTask)
            } else {
                setupSpeechRecognizer()
                owner.connected(voice = true)
                speak("Hi, I'm ready. Tell me what to do.") {
                    scheduleListen(ECHO_GUARD_MS)
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "Failed to start agent", e)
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
                consecutiveListenErrors = 0
                MainActivity.update(owner.getString(R.string.listening))
                if (!runningTask && !speaking) scheduleListen(120L)
            }
        }
    }

    fun interrupt() {
        currentJob?.cancel()
        currentJob = null
        runningTask = false
        main.post {
            runCatching { tts?.stop() }
            runCatching { offlineTts?.stop() }
            speaking = false
            abandonAudioFocus()
        }
    }

    fun resize(width: Int, height: Int) {
        if (closed || width <= 0 || height <= 0) return
        val scale = if (width > MAX_IMAGE_WIDTH) MAX_IMAGE_WIDTH.toFloat() / width else 1f
        val nextW = ((width * scale).toInt() and 1.inv()).coerceAtLeast(2)
        val nextH = ((height * scale).toInt() and 1.inv()).coerceAtLeast(2)
        if (nextW == captureWidth && nextH == captureHeight) return
        captureWidth = nextW
        captureHeight = nextH
        main.post {
            if (closed) return@post
            owner.setFrameSize(captureWidth, captureHeight)
            reusableBitmap?.recycle()
            reusableBitmap = null
            imageReader?.close()
            imageReader = ImageReader.newInstance(captureWidth, captureHeight, PixelFormat.RGBA_8888, 2)
            virtualDisplay?.resize(captureWidth, captureHeight, owner.resources.displayMetrics.densityDpi)
            // Keep surface detached while idle so the compositor doesn't burn CPU/GPU.
            virtualDisplay?.surface = null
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

        val bounds = owner.getSystemService(android.view.WindowManager::class.java)!!.maximumWindowMetrics.bounds
        val realW = bounds.width().coerceAtLeast(2)
        val realH = bounds.height().coerceAtLeast(2)
        val scale = if (realW > MAX_IMAGE_WIDTH) MAX_IMAGE_WIDTH.toFloat() / realW else 1f
        captureWidth = ((realW * scale).toInt() and 1.inv()).coerceAtLeast(2)
        captureHeight = ((realH * scale).toInt() and 1.inv()).coerceAtLeast(2)

        imageReader = ImageReader.newInstance(captureWidth, captureHeight, PixelFormat.RGBA_8888, 2)
        // Start with surface = null so we only capture on demand (prevents phone lag while talking!).
        virtualDisplay = proj.createVirtualDisplay(
            "nanoCapture",
            captureWidth,
            captureHeight,
            owner.resources.displayMetrics.densityDpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            null,
            null,
            main
        )
    }

    private fun setupTts() {
        if (keyStore.ttsEngine() == "offline") {
            val engine = KokoroTts(owner)
            offlineTts = engine
            scope.launch {
                val ok = engine.ensureLoaded(keyStore.offlineVoice())
                main.post {
                    if (closed) return@post
                    if (!ok) {
                        Log.w(TAG, "Kokoro unavailable, falling back to system TTS")
                        offlineTts = null
                        setupTts()
                        return@post
                    }
                    ttsReady = true
                    val queued = pendingSpeech
                    pendingSpeech = null
                    if (queued != null) speak(queued.first, queued.second)
                }
            }
            return
        }
        tts = TextToSpeech(owner) { status ->
            main.post {
                if (closed) return@post
                if (status == TextToSpeech.SUCCESS) {
                    val engine = tts
                    if (engine != null) {
                        val langResult = engine.setLanguage(Locale.getDefault())
                        if (langResult == TextToSpeech.LANG_MISSING_DATA ||
                            langResult == TextToSpeech.LANG_NOT_SUPPORTED
                        ) {
                            engine.setLanguage(Locale.US)
                        }
                        applyPreferredVoice(engine)
                        engine.setAudioAttributes(
                            AudioAttributes.Builder()
                                .setUsage(AudioAttributes.USAGE_ASSISTANT)
                                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                                .build()
                        )
                    }
                    ttsReady = true
                    val queued = pendingSpeech
                    pendingSpeech = null
                    if (queued != null) speak(queued.first, queued.second)
                } else {
                    Log.w(TAG, "TTS init failed with status=$status")
                    val queued = pendingSpeech
                    pendingSpeech = null
                    queued?.second?.invoke()
                }
            }
        }
    }

    private fun applyPreferredVoice(engine: TextToSpeech) {
        val preference = keyStore.voiceGender()
        when (preference) {
            NvidiaKeyStore.VoiceGender.AUTO -> {
                engine.setPitch(1.0f)
                engine.setSpeechRate(1.12f)
            }
            NvidiaKeyStore.VoiceGender.MALE -> {
                val chosen = pickVoice(engine, wantMale = true)
                if (chosen != null) {
                    runCatching { engine.voice = chosen }
                    engine.setPitch(0.95f)
                } else {
                    engine.setPitch(0.76f)
                }
                engine.setSpeechRate(1.06f)
            }
            NvidiaKeyStore.VoiceGender.FEMALE -> {
                val chosen = pickVoice(engine, wantMale = false)
                if (chosen != null) {
                    runCatching { engine.voice = chosen }
                    engine.setPitch(1.02f)
                } else {
                    engine.setPitch(1.12f)
                }
                engine.setSpeechRate(1.12f)
            }
        }
    }

    private fun pickVoice(engine: TextToSpeech, wantMale: Boolean): Voice? {
        val allVoices = runCatching { engine.voices }.getOrNull() ?: return null
        val targetLang = Locale.getDefault().language.lowercase(Locale.ROOT)
        val sameLang = allVoices.filter {
            it.locale?.language?.lowercase(Locale.ROOT) == targetLang
        }.ifEmpty {
            allVoices.filter { it.locale?.language?.lowercase(Locale.ROOT) == "en" }
        }
        if (sameLang.isEmpty()) return null

        val maleHints = listOf("male", "-iom", "-iod", "-iob", "-tpd", "-tpc", "-rjs", "-gbd", "-gbb", "-end", "-ene", "-sfm", "-x-sfb")
        val femaleHints = listOf("female", "-iog", "-iof", "-tpf", "-gba", "-gbc", "-ena", "-enc", "-sfg")

        fun isMaleVoice(v: Voice): Boolean {
            val name = v.name.lowercase(Locale.ROOT)
            val feats = v.features?.joinToString(" ")?.lowercase(Locale.ROOT).orEmpty()
            if (name.contains("female") || feats.contains("gender=female")) return false
            if (name.contains("male") || feats.contains("gender=male")) return true
            return maleHints.any { name.contains(it) }
        }

        fun isFemaleVoice(v: Voice): Boolean {
            val name = v.name.lowercase(Locale.ROOT)
            val feats = v.features?.joinToString(" ")?.lowercase(Locale.ROOT).orEmpty()
            if (name.contains("female") || feats.contains("gender=female")) return true
            return femaleHints.any { name.contains(it) }
        }

        val matches = sameLang.filter { if (wantMale) isMaleVoice(it) else isFemaleVoice(it) }
        if (matches.isEmpty()) return null
        return matches.sortedBy { if (it.isNetworkConnectionRequired) 1 else 0 }.firstOrNull()
    }

    private fun requestAudioFocus() {
        val am = audioManager ?: return
        runCatching {
            val req = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_ASSISTANT)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build()
                )
                .build()
            activeFocusRequest = req
            am.requestAudioFocus(req)
        }
    }

    private fun abandonAudioFocus() {
        val am = audioManager ?: return
        activeFocusRequest?.let { req ->
            runCatching { am.abandonAudioFocusRequest(req) }
            activeFocusRequest = null
        }
    }

    private fun speak(text: String, onDone: (() -> Unit)? = null) {
        val clean = text.trim().replace(Regex("\\s+"), " ")
        if (closed || clean.isEmpty()) {
            onDone?.invoke()
            return
        }
        val offline = offlineTts
        if (offline != null) {
            if (!ttsReady) {
                pendingSpeech = clean to onDone
                return
            }
            main.post {
                if (closed) {
                    onDone?.invoke()
                    return@post
                }
                stopListening()
                speaking = true
                var finished = false
                val complete: (Boolean) -> Unit = { spoken ->
                    if (!finished) {
                        finished = true
                        speaking = false
                        if (!spoken && offlineTts === offline) runCatching { offline.close() }
                        onDone?.invoke()
                    }
                }
                main.postDelayed({ if (!finished) complete(true) }, MAX_TTS_WAIT_MS)
                offline.speak(clean, keyStore.voiceSpeed(), complete)
            }
            return
        }
        main.post {
            if (closed) {
                onDone?.invoke()
                return@post
            }
            if (!ttsReady) {
                pendingSpeech = clean to onDone
                return@post
            }
            val engine = tts ?: run {
                onDone?.invoke()
                return@post
            }
            stopListening()
            speaking = true
            requestAudioFocus()
            val utteranceId = UUID.randomUUID().toString()
            var finished = false
            val complete: () -> Unit = {
                if (!finished) {
                    finished = true
                    speaking = false
                    abandonAudioFocus()
                    onDone?.invoke()
                }
            }
            engine.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                override fun onStart(id: String?) {}
                override fun onDone(id: String?) {
                    if (id == utteranceId) main.post { complete() }
                }
                @Deprecated("Deprecated in Java")
                override fun onError(id: String?) {
                    if (id == utteranceId) main.post { complete() }
                }
                override fun onError(id: String?, errorCode: Int) {
                    if (id == utteranceId) main.post { complete() }
                }
            })
            val res = engine.speak(clean, TextToSpeech.QUEUE_FLUSH, null, utteranceId)
            if (res == TextToSpeech.ERROR) {
                complete()
            } else {
                main.postDelayed({ complete() }, MAX_TTS_WAIT_MS)
            }
        }
    }

    private fun setupSpeechRecognizer() {
        if (!SpeechRecognizer.isRecognitionAvailable(owner)) {
            MainActivity.update("Speech recognition unavailable on this device.")
            return
        }
        runCatching { recognizer?.destroy() }
        val sr = SpeechRecognizer.createSpeechRecognizer(owner)
        sr.setRecognitionListener(object : RecognitionListener {
            override fun onReadyForSpeech(params: Bundle?) {
                if (!closed && !muted && !speaking) {
                    MainActivity.update(owner.getString(R.string.listening))
                }
            }
            override fun onBeginningOfSpeech() {
                consecutiveListenErrors = 0
            }
            override fun onRmsChanged(rmsdB: Float) {}
            override fun onBufferReceived(buffer: ByteArray?) {}
            override fun onEndOfSpeech() {
                isListening = false
            }
            override fun onError(error: Int) {
                isListening = false
                if (closed || muted || runningTask || speaking) return

                if (error == SpeechRecognizer.ERROR_RECOGNIZER_BUSY ||
                    error == SpeechRecognizer.ERROR_AUDIO ||
                    error == SpeechRecognizer.ERROR_CLIENT
                ) {
                    consecutiveListenErrors++
                    main.postDelayed({
                        if (!closed && !muted && !runningTask && !speaking) {
                            setupSpeechRecognizer()
                            scheduleListen(450L)
                        }
                    }, 700L)
                    return
                }

                consecutiveListenErrors = (consecutiveListenErrors + 1).coerceAtMost(4)
                val backoffMs = when (error) {
                    SpeechRecognizer.ERROR_NO_MATCH,
                    SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> 1000L + (consecutiveListenErrors * 500L)
                    else -> 1600L + (consecutiveListenErrors * 600L)
                }.coerceAtMost(3800L)
                scheduleListen(backoffMs)
            }
            override fun onResults(results: Bundle?) {
                isListening = false
                consecutiveListenErrors = 0
                val spoken = results
                    ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                    ?.firstOrNull()
                    ?.trim()
                    .orEmpty()
                if (spoken.isNotEmpty() && !closed) {
                    if (spoken.equals("stop", ignoreCase = true) ||
                        spoken.equals("stop nano", ignoreCase = true) ||
                        spoken.equals("exit", ignoreCase = true)
                    ) {
                        speak("Goodbye.") { finish(null) }
                        return
                    }
                    runCommand(spoken)
                } else {
                    scheduleListen(900L)
                }
            }
            override fun onPartialResults(partialResults: Bundle?) {
                if (closed || muted || runningTask || speaking) return
                val partial = partialResults
                    ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                    ?.firstOrNull()
                    ?.trim()
                    .orEmpty()
                if (partial.isNotEmpty()) {
                    MainActivity.update("“$partial…”")
                }
            }
            override fun onEvent(eventType: Int, params: Bundle?) {}
        })
        recognizer = sr
    }

    private fun scheduleListen(delayMs: Long) {
        restartListenRunnable?.let { main.removeCallbacks(it) }
        val r = Runnable {
            if (!closed && !muted && !runningTask && !speaking) startListening()
        }
        restartListenRunnable = r
        main.postDelayed(r, delayMs)
    }

    private fun startListening() {
        if (closed || muted || runningTask || speaking || isListening) return
        val sr = recognizer ?: run {
            setupSpeechRecognizer()
            recognizer
        } ?: return

        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
            // Shorter silence thresholds cut ~0.9s off every voice turn.
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 900L)
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, 650L)
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_MINIMUM_LENGTH_MILLIS, 700L)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, Locale.getDefault().toLanguageTag())
        }
        runCatching {
            sr.startListening(intent)
            isListening = true
            listenWatchdogRunnable?.let { main.removeCallbacks(it) }
            val wd = Runnable {
                if (isListening && !closed && !muted && !runningTask && !speaking) {
                    Log.w(TAG, "SpeechRecognizer watchdog reset")
                    isListening = false
                    setupSpeechRecognizer()
                    scheduleListen(350L)
                }
            }
            listenWatchdogRunnable = wd
            main.postDelayed(wd, 12_000L)
        }.onFailure {
            isListening = false
            Log.w(TAG, "startListening failed", it)
        }
    }

    private fun stopListening() {
        restartListenRunnable?.let { main.removeCallbacks(it) }
        restartListenRunnable = null
        listenWatchdogRunnable?.let { main.removeCallbacks(it) }
        listenWatchdogRunnable = null
        if (isListening) {
            isListening = false
            runCatching { recognizer?.cancel() }
        }
    }

    /** Handles instant unambiguous device/cursor commands locally with zero AI round-trip latency. */
    private fun tryInstantCommand(goal: String): Pair<String, JSONObject>? {
        val g = goal.trim().lowercase(Locale.ROOT).replace(Regex("[.!?]+$"), "")
        return when {
            g == "go home" || g == "home" || g == "home screen" ->
                "home" to JSONObject().put("say", "Going home.")
            g == "go back" || g == "back" ->
                "back" to JSONObject().put("say", "Going back.")
            g == "recent apps" || g == "recents" || g == "show recents" || g == "open recents" ->
                "recents" to JSONObject().put("say", "Opening recent apps.")
            g == "open notifications" || g == "show notifications" || g == "notifications" ->
                "notifications" to JSONObject().put("say", "Opening notifications.")
            g == "quick settings" || g == "open quick settings" ->
                "quick_settings" to JSONObject().put("say", "Opening quick settings.")
            g == "volume up" || g == "increase volume" || g == "louder" ->
                "volume" to JSONObject().put("direction", "up").put("say", "Turning volume up.")
            g == "volume down" || g == "decrease volume" || g == "quieter" ->
                "volume" to JSONObject().put("direction", "down").put("say", "Turning volume down.")
            g == "mute" || g == "mute volume" ->
                "volume" to JSONObject().put("direction", "mute").put("say", "Muting media volume.")
            g == "scroll down" ->
                "scroll" to JSONObject().put("direction", "down").put("say", "Scrolling down.")
            g == "scroll up" ->
                "scroll" to JSONObject().put("direction", "up").put("say", "Scrolling up.")
            g == "move cursor to center" || g == "cursor center" ->
                "cursor_move" to JSONObject()
                    .put("x", captureWidth / 2)
                    .put("y", captureHeight / 2)
                    .put("press", true)
                    .put("say", "Cursor moved to center.")
            g == "move cursor to top" || g == "cursor top" ->
                "cursor_move" to JSONObject()
                    .put("x", captureWidth / 2)
                    .put("y", (captureHeight * 0.12).toInt())
                    .put("press", true)
                    .put("say", "Cursor moved to top.")
            g == "move cursor to bottom" || g == "cursor bottom" ->
                "cursor_move" to JSONObject()
                    .put("x", captureWidth / 2)
                    .put("y", (captureHeight * 0.88).toInt())
                    .put("press", true)
                    .put("say", "Cursor moved to bottom.")
            g == "move cursor left" || g == "cursor left" ->
                "cursor_move" to JSONObject()
                    .put("x", (captureWidth * 0.15).toInt())
                    .put("y", captureHeight / 2)
                    .put("press", true)
                    .put("say", "Cursor moved left.")
            g == "move cursor right" || g == "cursor right" ->
                "cursor_move" to JSONObject()
                    .put("x", (captureWidth * 0.85).toInt())
                    .put("y", captureHeight / 2)
                    .put("press", true)
                    .put("say", "Cursor moved right.")
            g.contains("battery") && (g.contains("level") || g.contains("percent") || g.contains("status") || g.startsWith("what") || g.startsWith("how much") || g == "battery") -> {
                val info = readBatteryInfo()
                "done" to JSONObject().put("say", "Your battery is at ${info.first}%${if (info.second) " and charging" else ""}.")
            }
            g == "what time is it" || g == "time" || g == "current time" -> {
                val t = SimpleDateFormat("h:mm a", Locale.getDefault()).format(Date())
                "done" to JSONObject().put("say", "It's $t.")
            }
            g == "what date is it" || g == "what's the date" || g == "today's date" || g == "date" -> {
                val d = SimpleDateFormat("EEEE, MMMM d, yyyy", Locale.getDefault()).format(Date())
                "done" to JSONObject().put("say", "Today is $d.")
            }
            g.contains("device info") || g.contains("phone details") || g.contains("phone info") || g == "what phone is this" -> {
                val d = collectDeviceDetails(runCatching { ax.target()?.app }.getOrNull())
                val reply = "This is a ${d.optString("manufacturer")} ${d.optString("model")} running Android ${d.optString("android_version")}, battery ${d.optInt("battery_pct")}%, ${d.optString("network")}, ${d.optLong("ram_free_mb")} MB RAM free, ${d.optLong("storage_free_gb")} GB storage free."
                "done" to JSONObject().put("say", reply)
            }
            else -> null
        }
    }

    /** True when the user's request is unlikely to need a screenshot upload on step 1. */
    private fun likelyNeedsScreenshot(goal: String): Boolean {
        val g = goal.lowercase(Locale.ROOT)
        val noShotHints = listOf(
            "battery", "time", "date", "storage", "ram", "memory", "model", "android version",
            "phone info", "device info", "wifi", "wi-fi", "network", "volume", "brightness",
            "open ", "launch ", "go home", "go back", "notifications", "quick settings", "recents",
            "hello", "hi ", "hey ", "thank", "who are you", "what can you do"
        )
        val forceShotHints = listOf("screen", "see", "read this", "what's on", "tap", "click", "press", "button", "point", "cursor", "scroll", "swipe", "select", "find")
        if (forceShotHints.any { g.contains(it) }) return true
        if (noShotHints.any { g.contains(it) || g == it.trim() }) return false
        return true
    }

    private fun readBatteryInfo(): Pair<Int, Boolean> {
        val intent = owner.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val level = intent?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
        val scale = intent?.getIntExtra(BatteryManager.EXTRA_SCALE, 100)?.coerceAtLeast(1) ?: 100
        val pct = if (level >= 0) (level * 100 / scale) else -1
        val status = intent?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ?: -1
        val charging = status == BatteryManager.BATTERY_STATUS_CHARGING || status == BatteryManager.BATTERY_STATUS_FULL
        return pct to charging
    }

    private fun readNetworkType(): String {
        return runCatching {
            val cm = owner.getSystemService(ConnectivityManager::class.java) ?: return "unknown"
            val net = cm.activeNetwork ?: return "offline"
            val caps = cm.getNetworkCapabilities(net) ?: return "offline"
            when {
                caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "wifi"
                caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "cellular"
                caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> "ethernet"
                else -> "connected"
            }
        }.getOrDefault("unknown")
    }

    private fun collectDeviceDetails(activePkg: String?): JSONObject {
        val (batteryPct, charging) = readBatteryInfo()
        val am = owner.getSystemService(ActivityManager::class.java)
        val memInfo = ActivityManager.MemoryInfo()
        am?.getMemoryInfo(memInfo)
        val stat = runCatching { StatFs(Environment.getDataDirectory().path) }.getOrNull()
        val freeGb = stat?.let { it.availableBytes / (1024L * 1024L * 1024L) } ?: -1L
        val totalGb = stat?.let { it.totalBytes / (1024L * 1024L * 1024L) } ?: -1L
        val vol = audioManager?.getStreamVolume(AudioManager.STREAM_MUSIC) ?: 0
        val maxVol = (audioManager?.getStreamMaxVolume(AudioManager.STREAM_MUSIC) ?: 1).coerceAtLeast(1)
        val activeAppName = activePkg?.let { pkg ->
            runCatching {
                val ai = owner.packageManager.getApplicationInfo(pkg, 0)
                owner.packageManager.getApplicationLabel(ai).toString()
            }.getOrNull()
        }.orEmpty()
        val orientation = if (captureWidth > captureHeight) "landscape" else "portrait"
        return JSONObject()
            .put("manufacturer", Build.MANUFACTURER)
            .put("model", Build.MODEL)
            .put("android_version", Build.VERSION.RELEASE)
            .put("sdk", Build.VERSION.SDK_INT)
            .put("time", SimpleDateFormat("EEE yyyy-MM-dd h:mm a", Locale.getDefault()).format(Date()))
            .put("battery_pct", batteryPct)
            .put("charging", charging)
            .put("network", readNetworkType())
            .put("volume_pct", (vol * 100 / maxVol))
            .put("ram_free_mb", memInfo.availMem / (1024L * 1024L))
            .put("ram_total_mb", memInfo.totalMem / (1024L * 1024L))
            .put("storage_free_gb", freeGb)
            .put("storage_total_gb", totalGb)
            .put("orientation", orientation)
            .put("active_pkg", activePkg.orEmpty())
            .put("active_app", activeAppName)
    }

    private fun resolveAppPackage(query: String): String? {
        val clean = query.trim()
        if (clean.isEmpty()) return null
        val pm = owner.packageManager
        // Fast path: exact package name.
        if (pm.getLaunchIntentForPackage(clean) != null) return clean
        val lower = clean.lowercase(Locale.ROOT)
        val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val apps = runCatching { pm.queryIntentActivities(intent, 0) }.getOrDefault(emptyList())
        // Exact label match first, then substring match.
        val exact = apps.firstOrNull {
            it.loadLabel(pm).toString().trim().equals(clean, ignoreCase = true)
        }
        if (exact != null) return exact.activityInfo.packageName
        val partial = apps.firstOrNull {
            it.loadLabel(pm).toString().lowercase(Locale.ROOT).contains(lower) ||
                it.activityInfo.packageName.lowercase(Locale.ROOT).contains(lower)
        }
        return partial?.activityInfo?.packageName
    }

    private fun runCommand(goal: String) {
        currentJob?.cancel()
        runningTask = true
        stopListening()
        MainActivity.update("Working: $goal")
        showLabel("Heard: ${goal.take(60)}")
        // Immediate cursor pulse so the user knows the assistant heard them right away.
        main.post { if (!closed) owner.acknowledgeCursor() }

        currentJob = scope.launch {
            val history = mutableListOf<String>()
            var lastSpoken = ""
            try {
                // Instant local fast-path for common device info and control commands.
                val instant = tryInstantCommand(goal)
                if (instant != null) {
                    val (act, payload) = instant
                    val say = payload.optString("say", "").trim()
                    if (say.isNotEmpty()) showLabel(say)
                    if (act == "done") {
                        speakAndWait(say.ifEmpty { "Done." })
                        return@launch
                    } else {
                        if (say.isNotEmpty()) speak(say)
                        executeAction(act, payload)
                        delay(200L)
                        return@launch
                    }
                }

                for (step in 1..MAX_STEPS_PER_COMMAND) {
                    if (closed || !isActive) break
                    withContext(Dispatchers.Main) { owner.observe() }

                    val privacyOn = keyStore.privacyShieldEnabled()
                    val activePkg = withContext(Dispatchers.Main) { runCatching { ax.target()?.app }.getOrNull() }
                    val wantsShot = step > 1 || likelyNeedsScreenshot(goal)
                    val blockShot = !wantsShot || !keyStore.sendScreenshotsEnabled() ||
                        (privacyOn && NvidiaKeyStore.isSensitivePackage(activePkg))
                    val frameJpeg = if (blockShot) null else captureScreenshotBase64()
                    val uiTree = dumpUiElements()
                    val deviceDetails = collectDeviceDetails(activePkg)
                    val screenW = captureWidth
                    val screenH = captureHeight
                    if (screenW <= 0 || screenH <= 0) {
                        delay(200)
                        continue
                    }

                    // Always keep overlay frame size synced even if generation < 0.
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
                        deviceDetails = deviceDetails,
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
                        val reply = say.ifEmpty { "Done." }
                        lastSpoken = reply
                        speakAndWait(reply)
                        break
                    }

                    if (action == "wait") {
                        if (say.isNotEmpty() && say != lastSpoken) {
                            lastSpoken = say
                            speakAndWait(say)
                        }
                        delay(actionJson.optLong("ms", 500L).coerceIn(150L, 2000L))
                        continue
                    }

                    // Speak status feedback without blocking the loop.
                    val spokenStep = say.ifEmpty { defaultSpokenStep(action, actionJson) }
                    if (spokenStep.isNotEmpty() && spokenStep != lastSpoken && step <= 2) {
                        lastSpoken = spokenStep
                        speak(spokenStep)
                    }

                    val ok = executeAction(action, actionJson)
                    if (!ok) history.add("step $step result: failed")
                    if (!ok && withContext(Dispatchers.Main) { owner.idleAtSystemUi() }) break
                    delay(STEP_SETTLE_MS)
                }
            } catch (_: CancellationException) {
                // Cancelled cleanly.
            } catch (e: Exception) {
                Log.w(TAG, "Command loop error", e)
                val friendly = e.message?.take(120) ?: "unknown error"
                MainActivity.update("Error: $friendly")
                showLabel("Error: ${friendly.take(80)}")
                speakAndWait("Sorry, I hit an error: $friendly")
            } finally {
                runningTask = false
                if (!closed && !muted && initialTask.isBlank()) {
                    main.post {
                        MainActivity.update(owner.getString(R.string.listening))
                        scheduleListen(ECHO_GUARD_MS)
                    }
                } else if (!closed && initialTask.isNotBlank()) {
                    finish(null)
                }
            }
        }
    }

    private fun defaultSpokenStep(action: String, p: JSONObject): String = when (action) {
        "open_app" -> "Opening app."
        "open_settings" -> "Opening settings."
        "scroll" -> "Scrolling ${p.optString("direction", "down")}."
        "back" -> "Going back."
        "home" -> "Going home."
        "recents" -> "Opening recents."
        "notifications" -> "Opening notifications."
        "quick_settings" -> "Opening quick settings."
        "volume" -> "Adjusting volume."
        "type" -> "Typing."
        else -> ""
    }

    private suspend fun speakAndWait(text: String) {
        withTimeoutOrNull(MAX_TTS_WAIT_MS + 500L) {
            suspendCancellableCoroutine<Unit> { cont ->
                speak(text) {
                    if (cont.isActive) cont.resume(Unit)
                }
            }
        }
    }

    private fun showLabel(text: String) {
        main.post {
            if (!closed) owner.showBanner(text)
        }
    }

    /** Blocks a gesture whose window changed since the model was asked, and says why. */
    private fun canInject(): Boolean {
        if (owner.generation >= 0) return true
        Log.w(TAG, "Gesture refused: target window changed or gone")
        MainActivity.update("nano lost the window it was working in — open another app and repeat.")
        return false
    }

    /** Frame coordinates for the action's cursor preview point. */
    private fun screenPoint(action: String, p: JSONObject): Pair<Float, Float>? {
        if (captureWidth <= 0 || captureHeight <= 0) return null
        fun at(x: Int, y: Int) = Pair(
            x.coerceIn(0, captureWidth - 1).toFloat(),
            y.coerceIn(0, captureHeight - 1).toFloat()
        )
        return when (action) {
            "tap", "click", "long_press", "cursor_move" -> at(p.optInt("x", captureWidth / 2), p.optInt("y", captureHeight / 2))
            "swipe", "drag" -> at(p.optInt("from_x", p.optInt("x", captureWidth / 2)), p.optInt("from_y", p.optInt("y", captureHeight / 2)))
            "scroll" -> {
                val dir = p.optString("direction", "down").lowercase(Locale.ROOT)
                at(captureWidth / 2, (if (dir == "up") captureHeight * 0.25 else captureHeight * 0.75).toInt())
            }
            else -> null
        }
    }

    private suspend fun executeAction(action: String, p: JSONObject): Boolean =
        suspendCancellableCoroutine { cont ->
            main.post {
                owner.observe()
                val epoch = owner.generation
                val done: (Boolean) -> Unit = { ok ->
                    if (cont.isActive) cont.resume(ok)
                }
                if (captureWidth > 0 && captureHeight > 0) {
                    owner.setFrameSize(captureWidth, captureHeight)
                }

                // Direct cursor-only command: works everywhere, even on Home/lock/dialogs.
                if (action == "cursor_move") {
                    val tx = p.optInt("x", captureWidth / 2).coerceIn(0, (captureWidth - 1).coerceAtLeast(0))
                    val ty = p.optInt("y", captureHeight / 2).coerceIn(0, (captureHeight - 1).coerceAtLeast(0))
                    owner.moveCursor(tx.toFloat(), ty.toFloat(), press = p.optBoolean("press", true), travelMs = FLIGHT_MS)
                    main.postDelayed({ done(true) }, FLIGHT_MS)
                    return@post Unit
                }

                // Global actions work everywhere regardless of controllable window.
                when (action) {
                    "home" -> {
                        val ok = ax.performGlobalAction(AccessibilityService.GLOBAL_ACTION_HOME)
                        return@post done(ok)
                    }
                    "back" -> {
                        val ok = ax.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK)
                        return@post done(ok)
                    }
                    "recents" -> {
                        val ok = ax.performGlobalAction(AccessibilityService.GLOBAL_ACTION_RECENTS)
                        return@post done(ok)
                    }
                    "notifications" -> {
                        val ok = ax.performGlobalAction(AccessibilityService.GLOBAL_ACTION_NOTIFICATIONS)
                        return@post done(ok)
                    }
                    "quick_settings" -> {
                        val ok = ax.performGlobalAction(AccessibilityService.GLOBAL_ACTION_QUICK_SETTINGS)
                        return@post done(ok)
                    }
                    "open_settings" -> {
                        val page = p.optString("page", "general").lowercase(Locale.ROOT)
                        val intentAction = when (page) {
                            "wifi", "wi-fi" -> Settings.ACTION_WIFI_SETTINGS
                            "bluetooth" -> Settings.ACTION_BLUETOOTH_SETTINGS
                            "display", "brightness" -> Settings.ACTION_DISPLAY_SETTINGS
                            "sound", "volume" -> Settings.ACTION_SOUND_SETTINGS
                            "battery" -> Intent.ACTION_POWER_USAGE_SUMMARY
                            "apps" -> Settings.ACTION_APPLICATION_SETTINGS
                            else -> Settings.ACTION_SETTINGS
                        }
                        val intent = Intent(intentAction).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        val ok = runCatching { ax.startActivity(intent); true }.getOrDefault(false)
                        return@post done(ok)
                    }
                    "volume" -> {
                        val am = audioManager ?: return@post done(false)
                        val dir = p.optString("direction", "").lowercase(Locale.ROOT)
                        val level = p.optInt("level", -1)
                        val ok = runCatching {
                            when {
                                level in 0..100 -> {
                                    val max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
                                    val target = (level * max / 100f).toInt().coerceIn(0, max)
                                    am.setStreamVolume(AudioManager.STREAM_MUSIC, target, AudioManager.FLAG_SHOW_UI)
                                }
                                dir == "up" -> am.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_RAISE, AudioManager.FLAG_SHOW_UI)
                                dir == "down" -> am.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_LOWER, AudioManager.FLAG_SHOW_UI)
                                dir == "mute" -> am.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_MUTE, AudioManager.FLAG_SHOW_UI)
                                dir == "unmute" -> am.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_UNMUTE, AudioManager.FLAG_SHOW_UI)
                            }
                            true
                        }.getOrDefault(false)
                        return@post done(ok)
                    }
                    "open_app" -> {
                        val raw = p.optString("package", p.optString("app", "")).trim()
                        val pkg = resolveAppPackage(raw)
                        val launch = if (pkg != null) owner.packageManager.getLaunchIntentForPackage(pkg) else null
                        if (launch != null) {
                            launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                            runCatching { ax.startActivity(launch); done(true) }.onFailure { done(false) }
                        } else {
                            done(false)
                        }
                        return@post
                    }
                }

                if (captureWidth <= 0 || captureHeight <= 0) {
                    Log.w(TAG, "Action skipped: no frame dimensions yet")
                    return@post done(false)
                }

                // Move the cursor visually BEFORE checking window control, so the arrow always responds.
                val preview = screenPoint(action, p)
                if (preview != null) {
                    owner.moveCursor(preview.first, preview.second, press = false, travelMs = FLIGHT_MS)
                }

                if (epoch < 0) {
                    Log.i(TAG, "No controllable window; cursor preview only")
                    MainActivity.update("No app to control here — speak again once an app is open.")
                    owner.showBanner("Pointed there — open an app to tap")
                    return@post done(false)
                }
                owner.frame(epoch, System.currentTimeMillis(), captureWidth, captureHeight)
                when (action) {
                    "tap", "click" -> {
                        val tx = p.optInt("x", 0).coerceIn(0, captureWidth - 1)
                        val ty = p.optInt("y", 0).coerceIn(0, captureHeight - 1)
                        main.postDelayed({
                            if (!canInject()) return@postDelayed done(false)
                            val tapPayload = JSONObject()
                                .put("x", tx)
                                .put("y", ty)
                                .put("already_flown", true)
                                .put("input_window", owner.generation)
                            owner.frame(owner.generation, System.currentTimeMillis(), captureWidth, captureHeight)
                            owner.dispatch("click", tapPayload, done)
                        }, FLIGHT_MS)
                    }
                    "long_press" -> {
                        val tx = p.optInt("x", 0).coerceIn(0, captureWidth - 1)
                        val ty = p.optInt("y", 0).coerceIn(0, captureHeight - 1)
                        main.postDelayed({
                            if (!canInject()) return@postDelayed done(false)
                            val pressPayload = JSONObject()
                                .put("x", tx)
                                .put("y", ty)
                                .put("mouse_button", "right")
                                .put("already_flown", true)
                                .put("input_window", owner.generation)
                            owner.frame(owner.generation, System.currentTimeMillis(), captureWidth, captureHeight)
                            owner.dispatch("click", pressPayload, done)
                        }, FLIGHT_MS)
                    }
                    "swipe", "drag" -> {
                        val fx = p.optInt("from_x", p.optInt("x", 0)).coerceIn(0, captureWidth - 1)
                        val fy = p.optInt("from_y", p.optInt("y", 0)).coerceIn(0, captureHeight - 1)
                        val tx = p.optInt("to_x", p.optInt("x", 0)).coerceIn(0, captureWidth - 1)
                        val ty = p.optInt("to_y", p.optInt("y", 0)).coerceIn(0, captureHeight - 1)
                        main.postDelayed({
                            if (!canInject()) return@postDelayed done(false)
                            val payload = JSONObject()
                                .put("from_x", fx)
                                .put("from_y", fy)
                                .put("to_x", tx)
                                .put("to_y", ty)
                                .put("already_flown", true)
                                .put("input_window", owner.generation)
                            owner.dispatch("drag", payload, done)
                        }, FLIGHT_MS)
                    }
                    "scroll" -> {
                        val dir = p.optString("direction", "down").lowercase(Locale.ROOT)
                        val cx = captureWidth / 2
                        val (fy, ty) = when (dir) {
                            "up" -> (captureHeight * 0.25).toInt() to (captureHeight * 0.75).toInt()
                            else -> (captureHeight * 0.75).toInt() to (captureHeight * 0.25).toInt()
                        }
                        main.postDelayed({
                            if (!canInject()) return@postDelayed done(false)
                            val payload = JSONObject()
                                .put("from_x", cx)
                                .put("from_y", fy)
                                .put("to_x", cx)
                                .put("to_y", ty)
                                .put("already_flown", true)
                                .put("input_window", owner.generation)
                            owner.dispatch("drag", payload, done)
                        }, FLIGHT_MS)
                    }
                    "type" -> {
                        val payload = JSONObject()
                            .put("text", p.optString("text", ""))
                            .put("input_window", epoch)
                        owner.dispatch("type_text", payload, done)
                    }
                    "enter" -> {
                        val payload = JSONObject()
                            .put("key", "enter")
                            .put("input_window", epoch)
                        owner.dispatch("press_key", payload, done)
                    }
                    else -> done(false)
                }
            }
        }

    /**
     * On-demand screenshot capture: attaches VirtualDisplay surface only during capture,
     * then immediately detaches it so the phone stays smooth and cool while talking.
     */
    private suspend fun captureScreenshotBase64(): String? {
        val reader = imageReader ?: return null
        val vd = virtualDisplay ?: return null

        withContext(Dispatchers.Main) {
            if (!closed) vd.surface = reader.surface
        }
        return try {
            var image = reader.acquireLatestImage()
            val deadline = System.currentTimeMillis() + CAPTURE_WAIT_MS
            while (image == null && System.currentTimeMillis() < deadline && !closed) {
                delay(30)
                image = reader.acquireLatestImage()
            }
            if (image == null) return null

            try {
                val plane = image.planes[0]
                val buffer = plane.buffer
                val pixelStride = plane.pixelStride
                val rowStride = plane.rowStride
                val rowPadding = rowStride - pixelStride * image.width
                val rawW = image.width + rowPadding / pixelStride
                val rawH = image.height

                var bmp = reusableBitmap
                if (bmp == null || bmp.isRecycled || bmp.width != rawW || bmp.height != rawH) {
                    bmp?.recycle()
                    bmp = Bitmap.createBitmap(rawW, rawH, Bitmap.Config.ARGB_8888)
                    reusableBitmap = bmp
                }
                buffer.rewind()
                bmp.copyPixelsFromBuffer(buffer)

                val out = ByteArrayOutputStream()
                if (rowPadding == 0) {
                    bmp.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, out)
                } else {
                    val cropped = Bitmap.createBitmap(bmp, 0, 0, image.width, image.height)
                    cropped.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, out)
                    cropped.recycle()
                }
                Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP)
            } finally {
                image.close()
            }
        } catch (e: Exception) {
            Log.w(TAG, "Screenshot capture failed", e)
            null
        } finally {
            withContext(Dispatchers.Main) {
                if (!closed) virtualDisplay?.surface = null
            }
        }
    }

    private fun dumpUiElements(): JSONArray {
        val items = JSONArray()
        val root = runCatching { ax.rootInActiveWindow }.getOrNull() ?: return items
        val bounds = owner.getSystemService(android.view.WindowManager::class.java)!!.maximumWindowMetrics.bounds
        val realW = bounds.width().coerceAtLeast(1)
        val realH = bounds.height().coerceAtLeast(1)
        val sx = captureWidth.toFloat() / realW
        val sy = captureHeight.toFloat() / realH

        val queue = ArrayDeque<AccessibilityNodeInfo>()
        queue.add(root)
        val rect = Rect()

        while (queue.isNotEmpty() && items.length() < MAX_UI_NODES) {
            val node = queue.removeFirst()
            val privacyOn = keyStore.privacyShieldEnabled()
            val rawText = node.text?.toString()?.trim().orEmpty()
            val rawDesc = node.contentDescription?.toString()?.trim().orEmpty()
            val text = if (privacyOn) NvidiaKeyStore.redactPii(rawText) else rawText
            val desc = if (privacyOn) NvidiaKeyStore.redactPii(rawDesc) else rawDesc
            val useful = node.isClickable || node.isEditable || node.isScrollable || text.isNotEmpty() || desc.isNotEmpty()
            if (useful && !node.isPassword) {
                node.getBoundsInScreen(rect)
                if (rect.width() > 0 && rect.height() > 0) {
                    val obj = JSONObject()
                        .put("cx", (rect.centerX() * sx).toInt())
                        .put("cy", (rect.centerY() * sy).toInt())
                    if (text.isNotEmpty()) obj.put("text", text.take(70))
                    if (desc.isNotEmpty()) obj.put("desc", desc.take(70))
                    if (node.isClickable) obj.put("click", true)
                    if (node.isEditable) obj.put("edit", true)
                    if (node.isScrollable) obj.put("scroll", true)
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
        deviceDetails: JSONObject,
        history: List<String>,
        screenshotBase64: String?
    ): JSONObject? {
        val provider = keyStore.activeProvider
        val apiKey = keyStore.apiKey(provider) ?: return null
        val baseUrl = keyStore.baseUrl(provider)
        val initialModel = keyStore.model(provider)
        if (baseUrl.isBlank() || initialModel.isBlank()) {
            throw IllegalStateException("Configure Base URL and Model for ${provider.displayName}.")
        }
        val candidates = if (keyStore.autoModelEnabled() && provider != NvidiaKeyStore.Provider.CUSTOM) {
            NvidiaKeyStore.candidateModels(provider, initialModel)
        } else {
            listOf(initialModel)
        }

        val systemPrompt = """
            You are nano, a fast on-device Android voice assistant and phone control agent.
            Use device_info to answer questions about battery, time, storage, RAM, network, model, or active app accurately.
            Always include a short, natural spoken "say" string.
            Output EXACTLY ONE raw JSON object with no markdown fences:
            - {"action":"tap","x":int,"y":int,"say":"short"}
            - {"action":"long_press","x":int,"y":int,"say":"short"}
            - {"action":"cursor_move","x":int,"y":int,"press":true,"say":"short"}
            - {"action":"swipe","from_x":int,"from_y":int,"to_x":int,"to_y":int,"say":"short"}
            - {"action":"scroll","direction":"up|down","say":"short"}
            - {"action":"type","text":"string","say":"short"}
            - {"action":"enter","say":"short"}
            - {"action":"back","say":"short"}
            - {"action":"home","say":"short"}
            - {"action":"recents","say":"short"}
            - {"action":"notifications","say":"short"}
            - {"action":"quick_settings","say":"short"}
            - {"action":"volume","direction":"up|down|mute|unmute","level":0,"say":"short"}
            - {"action":"open_settings","page":"general|wifi|bluetooth|display|sound|battery|apps","say":"short"}
            - {"action":"open_app","app":"App Name or package","say":"short"}
            - {"action":"wait","ms":500,"say":"short"}
            - {"action":"done","say":"concise spoken answer"}
            Coordinates are in ${width}x${height}. Never enter passwords or payment info.
        """.trimIndent()

        val privacyOn = keyStore.privacyShieldEnabled()
        val safeGoal = if (privacyOn) NvidiaKeyStore.redactPii(goal) else goal
        val safeHistory = if (privacyOn) history.takeLast(3).map { NvidiaKeyStore.redactPii(it) } else history.takeLast(3)
        val userText = buildString {
            appendLine("Command: $safeGoal")
            appendLine("Step: $step/$maxSteps")
            appendLine("device_info: $deviceDetails")
            if (safeHistory.isNotEmpty()) appendLine("History: ${safeHistory.joinToString(" | ")}")
            appendLine("UI: $uiElements")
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

        var lastError: Exception? = null
        val endpoint = "$baseUrl/chat/completions"
        for (model in candidates) {
            if (closed) return null
            val body = JSONObject()
                .put("model", model)
                .put("temperature", 0.15)
                .put("max_tokens", MAX_TOKENS)
                .put(
                    "messages",
                    JSONArray()
                        .put(JSONObject().put("role", "system").put("content", systemPrompt))
                        .put(JSONObject().put("role", "user").put("content", content))
                )
            when (provider) {
                NvidiaKeyStore.Provider.OPENROUTER -> {
                    body.put("provider", JSONObject().put("data_collection", "deny"))
                }
                NvidiaKeyStore.Provider.OPENAI -> {
                    body.put("store", false)
                }
                else -> Unit
            }

            for (attempt in 0..1) {
                if (closed) return null
                val conn = (URL(endpoint).openConnection() as HttpsURLConnection).apply {
                    requestMethod = "POST"
                    connectTimeout = CONNECT_TIMEOUT_MS
                    readTimeout = READ_TIMEOUT_MS
                    doOutput = true
                    setRequestProperty("Authorization", "Bearer $apiKey")
                    setRequestProperty("Content-Type", "application/json")
                    setRequestProperty("Accept", "application/json")
                    setRequestProperty("Connection", "keep-alive")
                    if (provider == NvidiaKeyStore.Provider.OPENROUTER) {
                        setRequestProperty("X-Title", "nano")
                    }
                }
                try {
                    conn.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }
                    val code = conn.responseCode
                    if (code == 429 || code in 500..599) {
                        val errText = conn.errorStream?.bufferedReader()?.use { it.readText() }.orEmpty()
                        lastError = IllegalStateException("${provider.displayName} HTTP $code: ${NvidiaKeyStore.extractErrorMessage(errText)}")
                        if (attempt == 0) Thread.sleep(350L)
                        continue
                    }
                    if (code !in 200..299) {
                        val errText = conn.errorStream?.bufferedReader()?.use { it.readText() }.orEmpty()
                        val detail = NvidiaKeyStore.extractErrorMessage(errText)
                        Log.w(TAG, "${provider.displayName} error $code: $detail")
                        if (code == 401 || code == 403) throw NonRetryableApiException("${provider.displayName} HTTP $code: $detail")
                        lastError = IllegalStateException("${provider.displayName} HTTP $code ($model): $detail")
                        break
                    }
                    val raw = conn.inputStream.bufferedReader().use { it.readText() }
                    val reply = extractAssistantText(raw)
                    if (model != initialModel) {
                        keyStore.saveModel(model, provider)
                        showLabel("Switched model: ${model.substringAfterLast('/')}")
                    }
                    return extractJsonObject(reply)
                } catch (e: NonRetryableApiException) {
                    throw e
                } catch (e: Exception) {
                    lastError = e
                    if (attempt == 0) Thread.sleep(350L)
                } finally {
                    conn.disconnect()
                }
            }
        }
        throw lastError ?: IllegalStateException("${provider.displayName} API call failed on all available models")
    }

    private class NonRetryableApiException(message: String) : IllegalStateException(message)

    private fun extractAssistantText(raw: String): String {
        val root = JSONObject(raw)
        val choice = root.getJSONArray("choices").getJSONObject(0)
        val message = choice.optJSONObject("message") ?: return ""
        val content = message.opt("content")
        val text = when (content) {
            is String -> content
            is JSONArray -> buildString {
                for (i in 0 until content.length()) {
                    val part = content.optJSONObject(i)
                    if (part != null && part.has("text")) append(part.optString("text"))
                }
            }
            else -> ""
        }.trim()

        if (text.isNotEmpty()) return text
        return message.optString("reasoning_content", "").trim()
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
            val candidate = cleaned.substring(start, end + 1)
            runCatching { return JSONObject(candidate) }
        }
        val spokenFallback = cleaned.replace(Regex("[`*]"), "").trim().take(200)
        return JSONObject()
            .put("action", "done")
            .put("say", spokenFallback.ifEmpty { "Done." })
    }

    private fun finish(reason: String?) {
        main.post { if (!closed) owner.end(reason) }
    }

    override fun close() {
        closed = true
        currentJob?.cancel()
        scope.cancel()
        main.post {
            restartListenRunnable?.let { main.removeCallbacks(it) }
            restartListenRunnable = null
            abandonAudioFocus()
            runCatching { recognizer?.destroy() }
            recognizer = null
            runCatching { tts?.stop(); tts?.shutdown() }
            tts = null
            runCatching { offlineTts?.close() }
            offlineTts = null
            runCatching { virtualDisplay?.surface = null; virtualDisplay?.release() }
            virtualDisplay = null
            runCatching { imageReader?.close() }
            imageReader = null
            reusableBitmap?.recycle()
            reusableBitmap = null
            runCatching { projection?.stop() }
            projection = null
        }
    }
}
