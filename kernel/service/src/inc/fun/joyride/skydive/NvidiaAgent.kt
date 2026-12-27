package inc.`fun`.joyride.skydive

import android.content.Intent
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
import android.os.Bundle
import android.os.Handler
import android.os.Looper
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
        private const val MAX_IMAGE_WIDTH = 540
        private const val JPEG_QUALITY = 60
        private const val MAX_STEPS_PER_COMMAND = 12
        private const val MAX_UI_NODES = 65
        private const val CONNECT_TIMEOUT_MS = 15_000
        private const val READ_TIMEOUT_MS = 45_000
        private const val ECHO_GUARD_MS = 350L
        private const val CAPTURE_WAIT_MS = 450L
        private const val MAX_TOKENS = 1024
        private const val MAX_TTS_WAIT_MS = 12_000L
        /** How long the cursor takes to fly to a target before the press is injected. */
        private const val FLIGHT_MS = 420L
        /** Post-gesture settle before the next screenshot; long enough for a list to scroll, short
         *  enough not to dominate the round trip. */
        private const val STEP_SETTLE_MS = 420L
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
                if (!runningTask && !speaking) scheduleListen(150L)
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

        val metrics = owner.resources.displayMetrics
        val scale = if (metrics.widthPixels > MAX_IMAGE_WIDTH) MAX_IMAGE_WIDTH.toFloat() / metrics.widthPixels else 1f
        captureWidth = ((metrics.widthPixels * scale).toInt() and 1.inv()).coerceAtLeast(2)
        captureHeight = ((metrics.heightPixels * scale).toInt() and 1.inv()).coerceAtLeast(2)

        imageReader = ImageReader.newInstance(captureWidth, captureHeight, PixelFormat.RGBA_8888, 2)
        // Start with surface = null so we only capture on demand (prevents phone lag while talking!).
        virtualDisplay = proj.createVirtualDisplay(
            "nanoCapture",
            captureWidth,
            captureHeight,
            metrics.densityDpi,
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
            // Session + 90 MB model load off the main thread; speech queued meanwhile is replayed
            // by the callback in speak().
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
                engine.setSpeechRate(1.05f)
            }
            NvidiaKeyStore.VoiceGender.MALE -> {
                val chosen = pickVoice(engine, wantMale = true)
                if (chosen != null) {
                    runCatching { engine.voice = chosen }
                    engine.setPitch(0.95f)
                } else {
                    // Fallback so the user always gets a deeper male tone even with 1 installed voice.
                    engine.setPitch(0.76f)
                }
                engine.setSpeechRate(1.0f)
            }
            NvidiaKeyStore.VoiceGender.FEMALE -> {
                val chosen = pickVoice(engine, wantMale = false)
                if (chosen != null) {
                    runCatching { engine.voice = chosen }
                    engine.setPitch(1.02f)
                } else {
                    engine.setPitch(1.12f)
                }
                engine.setSpeechRate(1.05f)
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
        // Prefer offline local voices for lower latency and zero lag.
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
            // The microphone is paused before synthesis so the offline model never competes with
            // recognition for CPU, and speaking stays true until the audio has drained.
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
            // Always pause the microphone before speaking to prevent echo and harsh mic feedback.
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
                // Safety fallback if the TTS engine never invokes onDone.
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

                // Recreate recognizer if Android audio/binder got stuck.
                if (error == SpeechRecognizer.ERROR_RECOGNIZER_BUSY ||
                    error == SpeechRecognizer.ERROR_AUDIO ||
                    error == SpeechRecognizer.ERROR_CLIENT
                ) {
                    consecutiveListenErrors++
                    main.postDelayed({
                        if (!closed && !muted && !runningTask && !speaking) {
                            setupSpeechRecognizer()
                            scheduleListen(600L)
                        }
                    }, 900L)
                    return
                }

                // Avoid aggressive beep spam on silence / no-match: back off smoothly.
                consecutiveListenErrors = (consecutiveListenErrors + 1).coerceAtMost(4)
                val backoffMs = when (error) {
                    SpeechRecognizer.ERROR_NO_MATCH,
                    SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> 1400L + (consecutiveListenErrors * 700L)
                    else -> 2000L + (consecutiveListenErrors * 700L)
                }.coerceAtMost(4500L)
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
                    scheduleListen(1200L)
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
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 1800L)
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, 1200L)
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_MINIMUM_LENGTH_MILLIS, 1500L)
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
                    scheduleListen(400L)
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

    private fun runCommand(goal: String) {
        currentJob?.cancel()
        runningTask = true
        stopListening()
        MainActivity.update("Working: $goal")
        showLabel("Heard: ${goal.take(60)}")

        currentJob = scope.launch {
            val history = mutableListOf<String>()
            var lastSpoken = ""
            try {
                for (step in 1..MAX_STEPS_PER_COMMAND) {
                    if (closed || !isActive) break
                    // Always run observe() on Main thread to avoid UI race conditions and jank.
                    withContext(Dispatchers.Main) { owner.observe() }

                    val privacyOn = keyStore.privacyShieldEnabled()
                    val activePkg = withContext(Dispatchers.Main) { runCatching { ax.target()?.app }.getOrNull() }
                    val blockShot = !keyStore.sendScreenshotsEnabled() ||
                        (privacyOn && NvidiaKeyStore.isSensitivePackage(activePkg))
                    // Prewarm starts the capture a beat before it is needed; retry an empty one so a
                    // single dropped frame does not cost the user a whole model round trip.
                    val frameJpeg = if (blockShot) null else
                        (captureScreenshotBase64() ?: captureScreenshotBase64())
                    val uiTree = dumpUiElements()
                    val screenW = captureWidth
                    val screenH = captureHeight
                    if (screenW <= 0 || screenH <= 0) {
                        delay(250)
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
                        delay(actionJson.optLong("ms", 800L).coerceIn(200L, 2500L))
                        continue
                    }

                    // Speak status feedback without waiting for it. Each utterance used to block the
                    // loop for its whole playback (several seconds per step), which is what made
                    // answers feel slow. Speech still runs through speak(), which pauses the mic.
                    val spokenStep = say.ifEmpty { defaultSpokenStep(action, actionJson) }
                    if (spokenStep.isNotEmpty() && spokenStep != lastSpoken && step <= 2) {
                        lastSpoken = spokenStep
                        speak(spokenStep)
                    }

                    val ok = executeAction(action, actionJson)
                    if (!ok) history.add("step $step result: failed")
                    // A launcher or lock screen is a pause, not a reason to hang up. End the command
                    // and go back to listening instead of letting finish() close the session.
                    if (!ok && withContext(Dispatchers.Main) { owner.idleAtSystemUi() }) break
                    // Settle for the screen to repaint after the gesture, not for the voice.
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
        "scroll" -> "Scrolling ${p.optString("direction", "down")}."
        "back" -> "Going back."
        "home" -> "Going home."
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

    /** Screen pixels for the action's target, used to fly the cursor before anything is injected. */
    private fun screenPoint(action: String, p: JSONObject): Pair<Float, Float>? {
        if (captureWidth <= 0 || captureHeight <= 0) return null
        fun at(x: Int, y: Int) = Pair(
            x.coerceIn(0, captureWidth - 1).toFloat(),
            y.coerceIn(0, captureHeight - 1).toFloat()
        )
        return when (action) {
            "tap", "click", "long_press" -> at(p.optInt("x", 0), p.optInt("y", 0))
            "swipe", "drag" -> if (p.has("to_x")) at(p.optInt("to_x"), p.optInt("to_y")) else null
            "scroll" -> at(captureWidth / 2, captureHeight / 2)
            else -> null
        }
    }

    private suspend fun executeAction(action: String, p: JSONObject): Boolean =
        suspendCancellableCoroutine { cont ->
            main.post {
                // Re-sync active window and frame dimensions right before dispatching so gestures
                // never fail due to a stale generation ID after the AI network call finishes.
                owner.observe()
                val epoch = owner.generation
                val done: (Boolean) -> Unit = { ok ->
                    if (cont.isActive) cont.resume(ok)
                }
                if (captureWidth <= 0 || captureHeight <= 0) {
                    Log.w(TAG, "Action skipped: no frame dimensions yet")
                    return@post done(false)
                }
                // Show where the action will land even when the touch itself is refused below.
                // A dead arrow told the user nothing; a flying one tells them the app understood.
                val preview = screenPoint(action, p)
                if (preview != null) {
                    owner.dispatch("skydive_cursor", JSONObject()
                        .put("x", preview.first)
                        .put("y", preview.second)
                        .put("input_window", epoch), done = {})
                }
                if (epoch < 0) {
                    // Nothing to drive on the visible screen (launcher, lock screen, system dialog).
                    // Say so and keep the session alive so the next command still works.
                    Log.i(TAG, "No controllable window; cursor preview only")
                    MainActivity.update("No app to control here — speak again once an app is open.")
                    owner.showBanner("Nothing to control here — open an app and ask again")
                    return@post done(false)
                }
                owner.frame(epoch, System.currentTimeMillis(), captureWidth, captureHeight)
                when (action) {
                    "tap", "click" -> {
                        val tx = p.optInt("x", 0).coerceIn(0, captureWidth - 1)
                        val ty = p.optInt("y", 0).coerceIn(0, captureHeight - 1)
                        main.postDelayed({
                            val tapPayload = JSONObject()
                                .put("x", tx)
                                .put("y", ty)
                                .put("input_window", owner.generation)
                            owner.frame(owner.generation, System.currentTimeMillis(), captureWidth, captureHeight)
                            canInject()
                            owner.dispatch("click", tapPayload, done)
                        }, FLIGHT_MS)
                    }
                    "long_press" -> {
                        val tx = p.optInt("x", 0).coerceIn(0, captureWidth - 1)
                        val ty = p.optInt("y", 0).coerceIn(0, captureHeight - 1)
                        main.postDelayed({
                            val pressPayload = JSONObject()
                                .put("x", tx)
                                .put("y", ty)
                                .put("mouse_button", "right")
                                .put("input_window", owner.generation)
                            owner.frame(owner.generation, System.currentTimeMillis(), captureWidth, captureHeight)
                            canInject()
                            owner.dispatch("click", pressPayload, done)
                        }, FLIGHT_MS)
                    }
                    "swipe", "drag" -> {
                        if (!canInject()) return@post done(false)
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
                        // "home" means the launcher. Going home used to leave no controllable window,
                        // which ended the whole session and looked exactly like being logged out.
                        val ok = ax.performGlobalAction(android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_HOME)
                        if (ok) {
                            main.postDelayed({
                                if (!closed) finish(null)
                            }, 500L)
                        }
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
                delay(40)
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
        val realW = ax.resources.displayMetrics.widthPixels.coerceAtLeast(1)
        val realH = ax.resources.displayMetrics.heightPixels.coerceAtLeast(1)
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
            val useful = node.isClickable || node.isEditable || text.isNotEmpty() || desc.isNotEmpty()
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
            You are nano, a friendly, fast on-device Android voice assistant and phone control agent.
            Always include a short, natural, spoken "say" string so you talk back to the user on every command.
            If the user asks a general question, greets you, or wants a chat reply (no phone action needed), respond with:
            {"action":"done","say":"your helpful spoken answer"}
            Otherwise, given the current screen image (${width}x${height}) and UI elements JSON (cx,cy in ${width}x${height}), output EXACTLY ONE raw JSON object with no markdown fences:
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
            Never enter passwords or payment info. Keep "say" short and conversational.
        """.trimIndent()

        val privacyOn = keyStore.privacyShieldEnabled()
        val safeGoal = if (privacyOn) NvidiaKeyStore.redactPii(goal) else goal
        // Three steps of history is enough context to avoid repeating an action, and every saved
        // token shortens time-to-first-token on the phone.
        val safeHistory = if (privacyOn) history.takeLast(3).map { NvidiaKeyStore.redactPii(it) } else history.takeLast(3)
        val userText = buildString {
            appendLine("User command: $safeGoal")
            appendLine("Step: $step / $maxSteps")
            if (safeHistory.isNotEmpty()) appendLine("History: ${safeHistory.joinToString(" | ")}")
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

        var lastError: Exception? = null
        val endpoint = "$baseUrl/chat/completions"
        for (model in candidates) {
            if (closed) return null
            val body = JSONObject()
                .put("model", model)
                .put("temperature", 0.2)
                .put("max_tokens", MAX_TOKENS)
                .put(
                    "messages",
                    JSONArray()
                        .put(JSONObject().put("role", "system").put("content", systemPrompt))
                        .put(JSONObject().put("role", "user").put("content", content))
                )
            // Request zero data retention / no training where supported by the provider API.
            when (provider) {
                NvidiaKeyStore.Provider.OPENROUTER -> {
                    body.put("provider", JSONObject().put("data_collection", "deny"))
                }
                NvidiaKeyStore.Provider.OPENAI -> {
                    body.put("store", false)
                }
                else -> Unit
            }
    
    
            for (attempt in 0..2) {
                if (closed) return null
                val conn = (URL(endpoint).openConnection() as HttpsURLConnection).apply {
                    requestMethod = "POST"
                    connectTimeout = CONNECT_TIMEOUT_MS
                    readTimeout = READ_TIMEOUT_MS
                    doOutput = true
                    setRequestProperty("Authorization", "Bearer $apiKey")
                    setRequestProperty("Content-Type", "application/json")
                    setRequestProperty("Accept", "application/json")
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
                        Thread.sleep(900L * (attempt + 1))
                        continue
                    }
                    if (code !in 200..299) {
                        val errText = conn.errorStream?.bufferedReader()?.use { it.readText() }.orEmpty()
                        val detail = NvidiaKeyStore.extractErrorMessage(errText)
                        Log.w(TAG, "${provider.displayName} error $code: $detail")
                        // Do not retry auth/model/bad-request errors (400, 401, 403, 404).
                        if (code == 401 || code == 403) throw NonRetryableApiException("${provider.displayName} HTTP $code: $detail")
                        lastError = IllegalStateException("${provider.displayName} HTTP $code ($model): $detail")
                        break
                    }
                    val raw = conn.inputStream.bufferedReader().use { it.readText() }
                    val reply = extractAssistantText(raw)
                    if (model != initialModel) {
                            keyStore.saveModel(model, provider)
                            showLabel("Switched to free model: ${model.substringAfterLast('/')}")
                        }
                        return extractJsonObject(reply)
                } catch (e: NonRetryableApiException) {
                    throw e
                } catch (e: Exception) {
                    lastError = e
                    if (attempt < 2) Thread.sleep(700L * (attempt + 1))
                } finally {
                    conn.disconnect()
                }
            }
            continue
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
        // Fallback for reasoning models that put output in reasoning_content when content is empty.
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
