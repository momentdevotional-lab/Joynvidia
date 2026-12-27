package inc.`fun`.joyride.skydive

import android.accessibilityservice.AccessibilityService
import android.app.ActivityManager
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
import android.net.Uri
import android.os.BatteryManager
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.os.StatFs
import android.provider.AlarmClock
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
import java.net.URLEncoder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID
import javax.net.ssl.HttpsURLConnection

/**
 * Fast, second-to-second live voice + vision screen agent supporting multiple AI providers:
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
        private const val MAX_IMAGE_WIDTH = 720
        private const val JPEG_QUALITY = 75
        private const val MAX_STEPS_PER_COMMAND = 12
        private const val MAX_UI_NODES = 40
        private const val CONNECT_TIMEOUT_MS = 6_000
        private const val READ_TIMEOUT_MS = 15_000
        private const val ECHO_GUARD_MS = 80L
        private const val CAPTURE_WAIT_MS = 180L
        private const val MAX_TOKENS = 160
        private const val MAX_TTS_WAIT_MS = 8_000L
        private const val FLIGHT_MS = 140L
        private const val STEP_SETTLE_MS = 130L
        private const val DUPLICATE_CMD_WINDOW_MS = 1_500L

        private val APP_ALIASES = mapOf(
            "youtube" to "com.google.android.youtube",
            "yt" to "com.google.android.youtube",
            "youtube music" to "com.google.android.apps.youtube.music",
            "whatsapp" to "com.whatsapp",
            "instagram" to "com.instagram.android",
            "insta" to "com.instagram.android",
            "facebook" to "com.facebook.katana",
            "fb" to "com.facebook.katana",
            "chrome" to "com.android.chrome",
            "browser" to "com.android.chrome",
            "gmail" to "com.google.android.gm",
            "email" to "com.google.android.gm",
            "maps" to "com.google.android.apps.maps",
            "google maps" to "com.google.android.apps.maps",
            "telegram" to "org.telegram.messenger",
            "spotify" to "com.spotify.music",
            "netflix" to "com.netflix.mediaclient",
            "play store" to "com.android.vending",
            "settings" to "com.android.settings",
            "camera" to "com.android.camera",
            "clock" to "com.google.android.deskclock",
            "alarm" to "com.google.android.deskclock",
            "calculator" to "com.google.android.calculator",
            "photos" to "com.google.android.apps.photos",
            "calendar" to "com.google.android.calendar",
            "contacts" to "com.google.android.contacts",
            "files" to "com.google.android.apps.nbu.files",
            "twitter" to "com.twitter.android",
            "x" to "com.twitter.android",
            "snapchat" to "com.snapchat.android",
            "discord" to "com.discord",
            "reddit" to "com.reddit.frontpage",
            "amazon" to "in.amazon.mShop.android.shopping",
            "flipkart" to "com.flipkart.android",
            "paytm" to "net.one97.paytm",
            "phonepe" to "com.phonepe.app",
            "gpay" to "com.google.android.apps.nbu.paisa.user",
            "google pay" to "com.google.android.apps.nbu.paisa.user",
            "swiggy" to "in.swiggy.android",
            "zomato" to "com.application.zomato",
            "uber" to "com.ubercab"
        )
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
    @Volatile private var autoScrolling = false
    @Volatile private var speaking = false
    @Volatile private var lastCommandText = ""
    @Volatile private var lastCommandAt = 0L

    private var currentJob: Job? = null

    private fun userName(): String = keyStore.userName()
    private fun namePrefix(): String = userName().let { if (it.isNotEmpty()) "$it, " else "" }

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
            scope.launch { preloadInstalledApps() }
            setupTts()
            if (initialTask.isNotBlank()) {
                owner.connected(voice = false)
                runCommand(initialTask)
            } else {
                setupSpeechRecognizer()
                owner.connected(voice = true)
                val greeting = if (userName().isNotEmpty()) {
                    "Hi ${userName()}, I'm ready. Tell me what to do."
                } else {
                    "Hi, I'm ready. Tell me what to do."
                }
                speak(greeting) {
                    scheduleListen(ECHO_GUARD_MS)
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "Failed to start agent", e)
            finish("Could not start screen capture: ${e.message ?: e.javaClass.simpleName}")
        }
    }

    /** Entry point for scheduled alarm tasks. */
    fun runExternalCommand(goal: String) {
        if (closed || goal.isBlank()) return
        runCommand(goal, allowDuplicate = true)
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
                if (!speaking) scheduleListen(100L)
            }
        }
    }

    fun interrupt() {
        autoScrolling = false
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
                engine.setSpeechRate(1.16f)
            }
            NvidiaKeyStore.VoiceGender.MALE -> {
                val chosen = pickVoice(engine, wantMale = true)
                if (chosen != null) {
                    runCatching { engine.voice = chosen }
                    engine.setPitch(0.95f)
                } else {
                    engine.setPitch(0.76f)
                }
                engine.setSpeechRate(1.10f)
            }
            NvidiaKeyStore.VoiceGender.FEMALE -> {
                val chosen = pickVoice(engine, wantMale = false)
                if (chosen != null) {
                    runCatching { engine.voice = chosen }
                    engine.setPitch(1.02f)
                } else {
                    engine.setPitch(1.12f)
                }
                engine.setSpeechRate(1.16f)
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
                        if (onDone != null) onDone.invoke()
                        else if (!closed && !muted && initialTask.isBlank()) scheduleListen(ECHO_GUARD_MS)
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
            // Only pause the mic during active speech playback to prevent echo; resume right after
            // even if a task or scroll is still running (live barge-in conversation!).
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
                    if (onDone != null) onDone.invoke()
                    else if (!closed && !muted && initialTask.isBlank()) scheduleListen(ECHO_GUARD_MS)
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
                if (closed || muted || speaking) return

                if (error == SpeechRecognizer.ERROR_RECOGNIZER_BUSY ||
                    error == SpeechRecognizer.ERROR_AUDIO ||
                    error == SpeechRecognizer.ERROR_CLIENT
                ) {
                    consecutiveListenErrors++
                    main.postDelayed({
                        if (!closed && !muted && !speaking) {
                            setupSpeechRecognizer()
                            scheduleListen(350L)
                        }
                    }, 550L)
                    return
                }

                consecutiveListenErrors = (consecutiveListenErrors + 1).coerceAtMost(4)
                val backoffMs = when (error) {
                    SpeechRecognizer.ERROR_NO_MATCH,
                    SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> 700L + (consecutiveListenErrors * 350L)
                    else -> 1200L + (consecutiveListenErrors * 450L)
                }.coerceAtMost(2800L)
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
                    val lower = spoken.lowercase(Locale.ROOT).replace(Regex("[.!?]+$"), "")
                    if (lower == "stop" || lower == "stop scrolling" || lower == "pause" || lower == "hold on" || lower == "wait") {
                        autoScrolling = false
                        currentJob?.cancel()
                        runningTask = false
                        showLabel("Stopped.")
                        speak("Okay${if (userName().isNotEmpty()) " ${userName()}" else ""}, stopped.")
                        return
                    }
                    if (lower == "stop nano" || lower == "exit" || lower == "goodbye" || lower == "close nano") {
                        speak("Goodbye${if (userName().isNotEmpty()) " ${userName()}" else ""}.") { finish(null) }
                        return
                    }
                    runCommand(spoken)
                } else {
                    scheduleListen(400L)
                }
            }
            override fun onPartialResults(partialResults: Bundle?) {
                if (closed || muted || speaking) return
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
            // Live barge-in: allow listening even while runningTask or autoScrolling is true!
            if (!closed && !muted && !speaking) startListening()
        }
        restartListenRunnable = r
        main.postDelayed(r, delayMs)
    }

    private fun startListening() {
        if (closed || muted || speaking || isListening) return
        val sr = recognizer ?: run {
            setupSpeechRecognizer()
            recognizer
        } ?: return

        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
            // Fast silence thresholds for second-to-second conversation.
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 550L)
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, 400L)
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_MINIMUM_LENGTH_MILLIS, 450L)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, Locale.getDefault().toLanguageTag())
        }
        runCatching {
            sr.startListening(intent)
            isListening = true
            listenWatchdogRunnable?.let { main.removeCallbacks(it) }
            val wd = Runnable {
                if (isListening && !closed && !muted && !speaking) {
                    Log.w(TAG, "SpeechRecognizer watchdog reset")
                    isListening = false
                    setupSpeechRecognizer()
                    scheduleListen(250L)
                }
            }
            listenWatchdogRunnable = wd
            main.postDelayed(wd, 11_000L)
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

    /** Parses simple voice alarm commands like "set alarm for 7:30 am for gym". */
    private fun parseAlarmCommand(raw: String): JSONObject? {
        val m = Regex(
            "(?:set|add|create)\\s+(?:an?\\s+)?alarm\\s+(?:for|at)\\s+(\\d{1,2})(?::(\\d{2}))?\\s*(am|pm|a\\.m\\.|p\\.m\\.)?(?:\\s+(?:for|called|named|label|task)\\s+(.+))?",
            RegexOption.IGNORE_CASE
        ).find(raw.trim()) ?: return null
        var hour = m.groupValues[1].toIntOrNull() ?: return null
        val minute = m.groupValues[2].toIntOrNull() ?: 0
        val ampm = m.groupValues[3].lowercase(Locale.ROOT).replace(".", "")
        if (ampm == "pm" && hour in 1..11) hour += 12
        if (ampm == "am" && hour == 12) hour = 0
        if (hour !in 0..23 || minute !in 0..59) return null
        val label = m.groupValues[4].trim().ifEmpty { "nano alarm" }
        return JSONObject()
            .put("hour", hour)
            .put("minute", minute)
            .put("label", label)
            .put("say", "Setting alarm for ${String.format(Locale.getDefault(), "%02d:%02d", hour, minute)}${if (label != "nano alarm") " — $label" else ""}.")
    }

    /**
     * Ultra-fast on-device router (< 50ms, zero AI call) for system/installed apps, device info,
     * alarms, search, typing, scrolling, and cursor commands. Anything conversational or indirect
     * falls through to the AI for full natural-language understanding.
     */
    private fun tryInstantCommand(goal: String): Pair<String, JSONObject>? {
        val trimmed = goal.trim()
        val g = trimmed.lowercase(Locale.ROOT).replace(Regex("[.!?]+$"), "").trim()
        val name = namePrefix()

        // Continuous scroll
        if (g == "keep scrolling" || g == "auto scroll" || g == "scroll down continuously" || g == "keep scrolling down") {
            return "auto_scroll" to JSONObject().put("direction", "down").put("say", "Scrolling down, ${if (userName().isNotEmpty()) "${userName()} — " else ""}say stop anytime.")
        }
        if (g == "keep scrolling up" || g == "scroll up continuously") {
            return "auto_scroll" to JSONObject().put("direction", "up").put("say", "Scrolling up, ${if (userName().isNotEmpty()) "${userName()} — " else ""}say stop anytime.")
        }

        // List installed/system apps without AI
        if (g == "what apps do i have" || g == "list apps" || g == "show apps" || g == "installed apps" || g == "read apps" || g == "system apps") {
            val apps = cachedApps.ifEmpty { preloadInstalledApps() }
            val sysCount = apps.count { it.isSystem }
            val userCount = apps.size - sysCount
            val sample = apps.take(12).joinToString(", ") { it.label }
            return "done" to JSONObject().put(
                "say",
                "${name}you have ${apps.size} launchable apps ($sysCount system, $userCount installed), including $sample."
            )
        }

        // Alarm command
        parseAlarmCommand(trimmed)?.let { return "set_alarm" to it }

        // Direct YouTube / Google search
        Regex("^(?:search|find|play)\\s+(.+?)\\s+(?:on|in)\\s+youtube$").find(g)?.let {
            val q = it.groupValues[1].trim()
            return "search_web" to JSONObject().put("engine", "youtube").put("query", q).put("say", "Searching YouTube for $q.")
        }
        Regex("^search\\s+youtube\\s+(?:for\\s+)?(.+)$").find(g)?.let {
            val q = it.groupValues[1].trim()
            return "search_web" to JSONObject().put("engine", "youtube").put("query", q).put("say", "Searching YouTube for $q.")
        }
        Regex("^(?:search|google|search for|look up)\\s+(.+)$").find(g)?.let {
            val q = it.groupValues[1].trim()
            if (q.isNotEmpty() && !q.startsWith("settings")) {
                return "search_web" to JSONObject().put("engine", "google").put("query", q).put("say", "Searching for $q.")
            }
        }

        // Direct typing
        Regex("^(?:type|write)\\s+(.+)$", RegexOption.IGNORE_CASE).find(trimmed)?.let {
            val txt = it.groupValues[1].trim().removeSurrounding("\"")
            if (txt.isNotEmpty()) return "type" to JSONObject().put("text", txt).put("say", "Typing now.")
        }

        // Direct open of any real installed or system app (falls through to AI if not exact/clear!)
        Regex("^(?:open|launch|start|go to)\\s+(.+)$").find(g)?.let {
            val target = it.groupValues[1].trim()
            if (!target.contains(" and ") && !target.contains(" then ")) {
                when (target) {
                    "notifications" -> return "notifications" to JSONObject().put("say", "Opening notifications.")
                    "quick settings" -> return "quick_settings" to JSONObject().put("say", "Opening quick settings.")
                    "recents", "recent apps" -> return "recents" to JSONObject().put("say", "Opening recent apps.")
                    "wifi settings", "wi-fi settings" -> return "open_settings" to JSONObject().put("page", "wifi").put("say", "Opening Wi-Fi settings.")
                    "bluetooth settings" -> return "open_settings" to JSONObject().put("page", "bluetooth").put("say", "Opening Bluetooth settings.")
                    "display settings", "brightness settings" -> return "open_settings" to JSONObject().put("page", "display").put("say", "Opening display settings.")
                    "battery settings" -> return "open_settings" to JSONObject().put("page", "battery").put("say", "Opening battery settings.")
                    "sound settings" -> return "open_settings" to JSONObject().put("page", "sound").put("say", "Opening sound settings.")
                    "app settings", "apps settings" -> return "open_settings" to JSONObject().put("page", "apps").put("say", "Opening app settings.")
                }
                val pkg = resolveAppPackage(target)
                if (pkg != null) {
                    val label = cachedApps.firstOrNull { it.pkg == pkg }?.label ?: target
                    return "open_app" to JSONObject().put("package", pkg).put("say", "Opening $label.")
                }
            }
        }

        return when {
            g == "go home" || g == "home" || g == "home screen" ->
                "home" to JSONObject().put("say", "Going home.")
            g == "go back" || g == "back" ->
                "back" to JSONObject().put("say", "Going back.")
            g == "recent apps" || g == "recents" || g == "show recents" ->
                "recents" to JSONObject().put("say", "Opening recents.")
            g == "notifications" || g == "show notifications" ->
                "notifications" to JSONObject().put("say", "Opening notifications.")
            g == "quick settings" ->
                "quick_settings" to JSONObject().put("say", "Opening quick settings.")
            g == "volume up" || g == "increase volume" || g == "louder" ->
                "volume" to JSONObject().put("direction", "up").put("say", "Volume up.")
            g == "volume down" || g == "decrease volume" || g == "quieter" ->
                "volume" to JSONObject().put("direction", "down").put("say", "Volume down.")
            g == "mute" || g == "mute volume" ->
                "volume" to JSONObject().put("direction", "mute").put("say", "Muted.")
            g == "unmute" || g == "unmute volume" ->
                "volume" to JSONObject().put("direction", "unmute").put("say", "Unmuted.")
            g == "scroll down" ->
                "scroll" to JSONObject().put("direction", "down").put("say", "Scrolling down.")
            g == "scroll up" ->
                "scroll" to JSONObject().put("direction", "up").put("say", "Scrolling up.")
            g == "move cursor to center" || g == "cursor center" ->
                "cursor_move" to JSONObject().put("x", captureWidth / 2).put("y", captureHeight / 2).put("press", true).put("say", "Center.")
            g == "move cursor to top" || g == "cursor top" ->
                "cursor_move" to JSONObject().put("x", captureWidth / 2).put("y", (captureHeight * 0.12).toInt()).put("press", true).put("say", "Top.")
            g == "move cursor to bottom" || g == "cursor bottom" ->
                "cursor_move" to JSONObject().put("x", captureWidth / 2).put("y", (captureHeight * 0.88).toInt()).put("press", true).put("say", "Bottom.")
            g == "move cursor left" || g == "cursor left" ->
                "cursor_move" to JSONObject().put("x", (captureWidth * 0.15).toInt()).put("y", captureHeight / 2).put("press", true).put("say", "Left.")
            g == "move cursor right" || g == "cursor right" ->
                "cursor_move" to JSONObject().put("x", (captureWidth * 0.85).toInt()).put("y", captureHeight / 2).put("press", true).put("say", "Right.")
            g.contains("battery") && (g.contains("level") || g.contains("percent") || g.contains("status") || g.startsWith("what") || g.startsWith("how much") || g == "battery") -> {
                val info = readBatteryInfo()
                "done" to JSONObject().put("say", "${name}battery is ${info.first}%${if (info.second) " and charging" else ""}.")
            }
            g == "what time is it" || g == "time" || g == "current time" -> {
                val t = SimpleDateFormat("h:mm a", Locale.getDefault()).format(Date())
                "done" to JSONObject().put("say", "${name}it's $t.")
            }
            g == "what date is it" || g == "what's the date" || g == "today's date" || g == "date" -> {
                val d = SimpleDateFormat("EEEE, MMMM d", Locale.getDefault()).format(Date())
                "done" to JSONObject().put("say", "${name}today is $d.")
            }
            g.contains("device info") || g.contains("phone details") || g.contains("phone info") || g == "what phone is this" -> {
                val d = collectDeviceDetails(runCatching { ax.target()?.app }.getOrNull())
                val reply = "${name}${d.optString("manufacturer")} ${d.optString("model")}, Android ${d.optString("android_version")}, battery ${d.optInt("battery_pct")}%, ${d.optString("network")}, ${d.optLong("ram_free_mb")} MB RAM free, ${d.optLong("storage_free_gb")} GB storage free."
                "done" to JSONObject().put("say", reply)
            }
            g == "what is my name" || g == "what's my name" || g == "who am i" -> {
                val u = userName()
                "done" to JSONObject().put("say", if (u.isNotEmpty()) "Your name is $u." else "You haven't told me your name yet.")
            }
            else -> null
        }
    }

    private fun likelyNeedsScreenshot(goal: String): Boolean {
        val g = goal.lowercase(Locale.ROOT)
        val noShotHints = listOf(
            "battery", "time", "date", "storage", "ram", "memory", "model", "android version",
            "phone info", "device info", "wifi", "wi-fi", "network", "volume", "brightness",
            "open ", "launch ", "go home", "go back", "notifications", "quick settings", "recents",
            "alarm", "search ", "google ", "hello", "hi ", "hey ", "thank", "who are you", "what can you do",
            "my name"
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
            .put("user_name", userName())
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

    private data class AppEntry(val label: String, val labelLower: String, val pkg: String, val isSystem: Boolean)
    @Volatile private var cachedApps: List<AppEntry> = emptyList()
    @Volatile private var cachedAppsList: String = ""

    /** Pre-indexes both system and user-installed launchable apps off the main thread for instant local lookup. */
    private fun preloadInstalledApps(): List<AppEntry> {
        val pm = owner.packageManager
        val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val resolved = runCatching { pm.queryIntentActivities(intent, 0) }.getOrDefault(emptyList())
        val entries = resolved.mapNotNull { info ->
            val pkg = info.activityInfo?.packageName ?: return@mapNotNull null
            val label = runCatching { info.loadLabel(pm).toString().trim() }.getOrDefault("")
            if (label.isEmpty()) return@mapNotNull null
            val flags = info.activityInfo?.applicationInfo?.flags ?: 0
            val isSys = (flags and android.content.pm.ApplicationInfo.FLAG_SYSTEM) != 0
            AppEntry(label, label.lowercase(Locale.ROOT), pkg, isSys)
        }.distinctBy { it.pkg }.sortedBy { it.labelLower }
        cachedApps = entries
        cachedAppsList = entries.take(40).joinToString(", ") { "${it.label}=${it.pkg}" }
        return entries
    }

    private fun installedAppsList(): String {
        val existing = cachedAppsList
        if (existing.isNotEmpty()) return existing
        preloadInstalledApps()
        return cachedAppsList
    }

    /** Strict instant app resolver using pre-indexed installed + system apps. Never opens a wrong app. */
    private fun resolveAppPackage(query: String): String? {
        val clean = query.trim()
        if (clean.isEmpty()) return null
        val apps = cachedApps.ifEmpty { preloadInstalledApps() }
        if (clean.contains('.')) {
            apps.firstOrNull { it.pkg == clean }?.let { return it.pkg }
            if (owner.packageManager.getLaunchIntentForPackage(clean) != null) return clean
        }
        val lower = clean.lowercase(Locale.ROOT)
        APP_ALIASES[lower]?.let { pkg ->
            if (apps.any { it.pkg == pkg } || owner.packageManager.getLaunchIntentForPackage(pkg) != null) return pkg
        }
        apps.firstOrNull { it.labelLower == lower }?.let { return it.pkg }
        apps.firstOrNull { it.labelLower.split(Regex("\\s+")).any { w -> w == lower } }?.let { return it.pkg }
        return null
    }

    private fun actionSignature(action: String, p: JSONObject): String = when (action) {
        "open_app" -> "open_app:${p.optString("package", p.optString("app", "")).lowercase(Locale.ROOT)}"
        "open_settings" -> "open_settings:${p.optString("page", "general").lowercase(Locale.ROOT)}"
        "search_web" -> "search_web:${p.optString("engine")}:${p.optString("query").lowercase(Locale.ROOT)}"
        "set_alarm" -> "set_alarm:${p.optInt("hour")}:${p.optInt("minute")}"
        "home", "back", "recents", "notifications", "quick_settings" -> action
        else -> ""
    }

    private fun runCommand(goal: String, allowDuplicate: Boolean = false) {
        val now = System.currentTimeMillis()
        val norm = goal.trim().lowercase(Locale.ROOT)
        // Deduplicate rapid duplicate SpeechRecognizer callbacks (fixes running the same command twice).
        if (!allowDuplicate && norm == lastCommandText && (now - lastCommandAt) < DUPLICATE_CMD_WINDOW_MS) {
            Log.i(TAG, "Ignoring duplicate command: $goal")
            return
        }
        lastCommandText = norm
        lastCommandAt = now

        // Barge-in: cancel any in-progress scroll or command immediately.
        autoScrolling = false
        currentJob?.cancel()
        runningTask = true
        MainActivity.update("Working: $goal")
        showLabel("Heard: ${goal.take(60)}")
        main.post { if (!closed) owner.acknowledgeCursor() }

        currentJob = scope.launch {
            val history = mutableListOf<String>()
            var lastSpoken = ""
            var lastSig = ""
            var lastSigOk = false
            try {
                // Fast local execution path (< 100ms, zero AI call).
                val instant = tryInstantCommand(goal)
                if (instant != null) {
                    val (act, payload) = instant
                    val say = payload.optString("say", "").trim()
                    if (say.isNotEmpty()) showLabel(say)
                    if (act == "auto_scroll") {
                        autoScrolling = true
                        if (say.isNotEmpty()) speak(say)
                        val dir = payload.optString("direction", "down")
                        while (autoScrolling && !closed && isActive) {
                            executeAction("scroll", JSONObject().put("direction", dir))
                            delay(650L)
                        }
                        return@launch
                    }
                    if (act == "done") {
                        speak(say.ifEmpty { "Done." })
                        return@launch
                    }
                    // Speak while executing so the user gets immediate verbal feedback.
                    if (say.isNotEmpty()) speak(say)
                    executeAction(act, payload)
                    return@launch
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
                        delay(150)
                        continue
                    }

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
                    val sig = actionSignature(action, actionJson)

                    // Prevent repeating the exact same launch/navigation/alarm action twice in a row!
                    if (sig.isNotEmpty() && sig == lastSig && lastSigOk) {
                        Log.i(TAG, "Skipping duplicate AI action: $sig")
                        if (say.isNotEmpty() && say != lastSpoken) speak(say)
                        break
                    }

                    if (say.isNotEmpty()) {
                        showLabel(say)
                        history.add("step $step: $action ($say)")
                    } else {
                        history.add("step $step: $action")
                    }

                    if (action == "done") {
                        val reply = say.ifEmpty { "Done." }
                        speak(reply)
                        break
                    }

                    if (action == "wait") {
                        if (say.isNotEmpty() && say != lastSpoken) {
                            lastSpoken = say
                            speak(say)
                        }
                        delay(actionJson.optLong("ms", 450L).coerceIn(150L, 1800L))
                        continue
                    }

                    // Always talk naturally while performing actions (non-blocking).
                    val spokenStep = say.ifEmpty { defaultSpokenStep(action, actionJson) }
                    if (spokenStep.isNotEmpty() && spokenStep != lastSpoken) {
                        lastSpoken = spokenStep
                        speak(spokenStep)
                    }

                    val ok = executeAction(action, actionJson)
                    if (sig.isNotEmpty()) {
                        lastSig = sig
                        lastSigOk = ok
                    }
                    if (!ok) history.add("step $step result: failed")
                    if (!ok && withContext(Dispatchers.Main) { owner.idleAtSystemUi() }) break

                    // Wait longer after open_app so the app finishes loading before the next step.
                    if (action == "open_app" && ok) {
                        // Avoid re-opening the same app when the user only asked to open/launch it.
                        if (!norm.contains(" and ") && !norm.contains(" then ") &&
                            !norm.contains("search") && !norm.contains("type") &&
                            !norm.contains("message") && !norm.contains("send") &&
                            !norm.contains("scroll") && !norm.contains("play")
                        ) break
                        delay(1100L)
                    } else {
                        delay(STEP_SETTLE_MS)
                    }
                }
            } catch (_: CancellationException) {
                // Interrupted cleanly by user barge-in.
            } catch (e: Exception) {
                Log.w(TAG, "Command loop error", e)
                val friendly = e.message?.take(120) ?: "unknown error"
                MainActivity.update("Error: $friendly")
                showLabel("Error: ${friendly.take(80)}")
                speak("Sorry${if (userName().isNotEmpty()) " ${userName()}" else ""}, I hit an error.")
            } finally {
                runningTask = false
                if (!closed && !muted && initialTask.isBlank()) {
                    main.post {
                        if (!speaking) {
                            MainActivity.update(owner.getString(R.string.listening))
                            scheduleListen(ECHO_GUARD_MS)
                        }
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
        "search_web" -> "Searching now."
        "set_alarm" -> "Setting your alarm."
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

    private fun showLabel(text: String) {
        main.post {
            if (!closed) owner.showBanner(text)
        }
    }

    private fun canInject(): Boolean {
        if (owner.generation >= 0) return true
        Log.w(TAG, "Gesture refused: target window changed or gone")
        MainActivity.update("nano lost the window it was working in — open another app and repeat.")
        return false
    }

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

                if (action == "cursor_move") {
                    val tx = p.optInt("x", captureWidth / 2).coerceIn(0, (captureWidth - 1).coerceAtLeast(0))
                    val ty = p.optInt("y", captureHeight / 2).coerceIn(0, (captureHeight - 1).coerceAtLeast(0))
                    owner.moveCursor(tx.toFloat(), ty.toFloat(), press = p.optBoolean("press", true), travelMs = FLIGHT_MS)
                    main.postDelayed({ done(true) }, FLIGHT_MS)
                    return@post Unit
                }

                when (action) {
                    "home" -> return@post done(ax.performGlobalAction(AccessibilityService.GLOBAL_ACTION_HOME))
                    "back" -> return@post done(ax.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK))
                    "recents" -> return@post done(ax.performGlobalAction(AccessibilityService.GLOBAL_ACTION_RECENTS))
                    "notifications" -> return@post done(ax.performGlobalAction(AccessibilityService.GLOBAL_ACTION_NOTIFICATIONS))
                    "quick_settings" -> return@post done(ax.performGlobalAction(AccessibilityService.GLOBAL_ACTION_QUICK_SETTINGS))
                    "set_alarm" -> {
                        val hour = p.optInt("hour", -1)
                        val minute = p.optInt("minute", 0)
                        val label = p.optString("label", "nano alarm")
                        if (hour !in 0..23 || minute !in 0..59) return@post done(false)
                        val intent = Intent(AlarmClock.ACTION_SET_ALARM).apply {
                            putExtra(AlarmClock.EXTRA_HOUR, hour)
                            putExtra(AlarmClock.EXTRA_MINUTES, minute)
                            putExtra(AlarmClock.EXTRA_MESSAGE, label)
                            putExtra(AlarmClock.EXTRA_SKIP_UI, true)
                            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        }
                        return@post done(runCatching { ax.startActivity(intent); true }.getOrDefault(false))
                    }
                    "search_web" -> {
                        val q = p.optString("query", "").trim()
                        if (q.isEmpty()) return@post done(false)
                        val enc = URLEncoder.encode(q, "UTF-8")
                        val engine = p.optString("engine", "google").lowercase(Locale.ROOT)
                        val uri = if (engine == "youtube") {
                            Uri.parse("https://www.youtube.com/results?search_query=$enc")
                        } else {
                            Uri.parse("https://www.google.com/search?q=$enc")
                        }
                        val intent = Intent(Intent.ACTION_VIEW, uri).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        return@post done(runCatching { ax.startActivity(intent); true }.getOrDefault(false))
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
                        return@post done(runCatching { ax.startActivity(intent); true }.getOrDefault(false))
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
                            speak("I couldn't find $raw on your phone.")
                            done(false)
                        }
                        return@post
                    }
                }

                if (captureWidth <= 0 || captureHeight <= 0) {
                    Log.w(TAG, "Action skipped: no frame dimensions yet")
                    return@post done(false)
                }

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
                delay(25)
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

        val userIntro = if (userName().isNotEmpty()) {
            "The user's name is ${userName()}. Address them warmly by name naturally in conversation."
        } else ""

        val systemPrompt = """
            You are Nano, a warm, helpful, natural-sounding Android mobile assistant. Speak briefly and conversationally like a thoughtful human helper — never sound robotic or expose JSON chatter in your spoken reply.
            $userIntro
            Use device_info to answer questions about battery, time, storage, RAM, network, model, or active app accurately.
            Always include a short, natural spoken "say" string so you talk to the user while doing work.
            Understand natural human conversation: the user may describe what they want casually or indirectly.
            Pick the exact matching app package from installed_apps before using open_app; never guess or open an unrelated app.
            If no matching app is installed, tell the user honestly with action "done".
            Never repeat an action that already succeeded in History.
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
            - {"action":"search_web","engine":"google|youtube","query":"string","say":"short"}
            - {"action":"set_alarm","hour":0,"minute":0,"label":"task","say":"short"}
            - {"action":"volume","direction":"up|down|mute|unmute","level":0,"say":"short"}
            - {"action":"open_settings","page":"general|wifi|bluetooth|display|sound|battery|apps","say":"short"}
            - {"action":"open_app","app":"App Name or package","say":"short"}
            - {"action":"wait","ms":450,"say":"short"}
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
            if (step == 1) {
                val apps = installedAppsList()
                if (apps.isNotEmpty()) appendLine("installed_apps: $apps")
            }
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
                    setRequestProperty("User-Agent", "Nano-Android/1.0")
                    if (provider == NvidiaKeyStore.Provider.OPENROUTER) {
                        setRequestProperty("X-Title", "Nano")
                    }
                }
                try {
                    conn.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }
                    val code = conn.responseCode
                    if (code == 429 || code in 500..599) {
                        val errText = conn.errorStream?.bufferedReader()?.use { it.readText() }.orEmpty()
                        lastError = IllegalStateException("${provider.displayName} HTTP $code: ${NvidiaKeyStore.extractErrorMessage(errText)}")
                        if (attempt == 0) Thread.sleep(300L)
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
                    if (attempt == 0) Thread.sleep(300L)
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
        autoScrolling = false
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
