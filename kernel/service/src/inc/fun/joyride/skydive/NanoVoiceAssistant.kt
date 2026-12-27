package inc.`fun`.joyride.skydive

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.util.Log
import java.util.Locale
import java.util.UUID

/**
 * Zero-storage natural voice conversation loop for Nano.
 *
 * Uses Android's built-in [SpeechRecognizer] and [TextToSpeech] (0 MB extra storage, no API keys):
 * - Automatically pauses [SpeechRecognizer] while [TextToSpeech] is speaking so Nano never hears itself.
 * - Uses [UtteranceProgressListener.onDone] to resume listening 300ms after speech completes when
 *   hands-free mode is active.
 * - Strips markdown, URLs, and JSON blobs so spoken replies stay concise (1-2 natural sentences).
 */
class NanoVoiceAssistant(
    private val context: Context,
    private val onTranscript: (String) -> Unit,
    private val onStateChanged: (State) -> Unit = {}
) : AutoCloseable {

    enum class State { IDLE, LISTENING, SPEAKING }

    private val mainHandler = Handler(Looper.getMainLooper())
    private var speechRecognizer: SpeechRecognizer? = null
    private var tts: TextToSpeech? = null
    private var ttsReady = false
    private var closed = false
    private var handsFreeEnabled = true
    private var isSpeaking = false
    private var isListening = false
    private val resumeRunnable = Runnable { if (!closed && handsFreeEnabled && !isSpeaking) startListeningInternal() }

    init {
        mainHandler.post {
            tts = TextToSpeech(context.applicationContext) { status ->
                ttsReady = (status == TextToSpeech.SUCCESS)
                if (ttsReady) {
                    tts?.language = Locale.getDefault()
                    tts?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                        override fun onStart(utteranceId: String?) {
                            mainHandler.post {
                                isSpeaking = true
                                pauseListeningInternal()
                                onStateChanged(State.SPEAKING)
                            }
                        }
                        override fun onDone(utteranceId: String?) {
                            mainHandler.post {
                                isSpeaking = false
                                onStateChanged(State.IDLE)
                                scheduleResumeAfterSpeech()
                            }
                        }
                        @Deprecated("Deprecated in Java")
                        override fun onError(utteranceId: String?) {
                            mainHandler.post {
                                isSpeaking = false
                                onStateChanged(State.IDLE)
                                scheduleResumeAfterSpeech()
                            }
                        }
                    })
                }
            }
        }
    }

    fun setHandsFree(enabled: Boolean) {
        handsFreeEnabled = enabled
        if (!enabled) {
            mainHandler.removeCallbacks(resumeRunnable)
            pauseListening()
        }
    }

    fun startListening() {
        mainHandler.post {
            if (closed || isSpeaking) return@post
            startListeningInternal()
        }
    }

    fun pauseListening() {
        mainHandler.post {
            mainHandler.removeCallbacks(resumeRunnable)
            pauseListeningInternal()
        }
    }

    fun speak(rawText: String) {
        val clean = sanitizeForSpeech(rawText)
        if (clean.isEmpty()) return
        mainHandler.post {
            if (closed) return@post
            mainHandler.removeCallbacks(resumeRunnable)
            pauseListeningInternal()
            isSpeaking = true
            onStateChanged(State.SPEAKING)
            if (!ttsReady || tts == null) {
                isSpeaking = false
                scheduleResumeAfterSpeech()
                return@post
            }
            val utteranceId = "nano-${UUID.randomUUID()}"
            tts?.speak(clean, TextToSpeech.QUEUE_FLUSH, null, utteranceId)
        }
    }

    fun stopSpeaking() {
        mainHandler.post {
            tts?.stop()
            isSpeaking = false
        }
    }

    private fun scheduleResumeAfterSpeech() {
        mainHandler.removeCallbacks(resumeRunnable)
        if (!closed && handsFreeEnabled && !isSpeaking) {
            mainHandler.postDelayed(resumeRunnable, RESUME_DELAY_MS)
        }
    }

    private fun startListeningInternal() {
        if (closed || isSpeaking || isListening) return
        if (!SpeechRecognizer.isRecognitionAvailable(context)) {
            Log.w(TAG, "SpeechRecognizer unavailable on this device")
            return
        }
        if (speechRecognizer == null) {
            speechRecognizer = SpeechRecognizer.createSpeechRecognizer(context.applicationContext).apply {
                setRecognitionListener(listener)
            }
        }
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, false)
            putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, Locale.getDefault())
        }
        isListening = true
        onStateChanged(State.LISTENING)
        runCatching { speechRecognizer?.startListening(intent) }
            .onFailure {
                isListening = false
                onStateChanged(State.IDLE)
                scheduleResumeAfterSpeech()
            }
    }

    private fun pauseListeningInternal() {
        if (!isListening) return
        isListening = false
        runCatching {
            speechRecognizer?.cancel()
        }
        if (!isSpeaking) onStateChanged(State.IDLE)
    }

    private val listener = object : RecognitionListener {
        override fun onReadyForSpeech(params: Bundle?) = Unit
        override fun onBeginningOfSpeech() = Unit
        override fun onRmsChanged(rmsdB: Float) = Unit
        override fun onBufferReceived(buffer: ByteArray?) = Unit
        override fun onEndOfSpeech() {
            isListening = false
        }
        override fun onError(error: Int) {
            isListening = false
            if (!closed && handsFreeEnabled && !isSpeaking) {
                mainHandler.postDelayed(resumeRunnable, if (error == SpeechRecognizer.ERROR_NO_MATCH) 300L else 600L)
            }
        }
        override fun onResults(results: Bundle?) {
            isListening = false
            val matches = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
            val spoken = matches?.firstOrNull()?.trim().orEmpty()
            if (spoken.isNotEmpty()) {
                onTranscript(spoken)
            } else if (handsFreeEnabled && !isSpeaking) {
                scheduleResumeAfterSpeech()
            }
        }
        override fun onPartialResults(partialResults: Bundle?) = Unit
        override fun onEvent(eventType: Int, params: Bundle?) = Unit
    }

    /** Strips markdown, JSON blocks, URLs, and keeps at most 2 concise natural sentences. */
    private fun sanitizeForSpeech(input: String): String {
        val noCode = input.replace(Regex("```[\\s\\S]*?```"), " ")
        val noJson = if (noCode.trim().startsWith("{") && noCode.trim().endsWith("}")) "" else noCode
        val clean = noJson
            .replace(Regex("https?://\\S+"), "")
            .replace(Regex("[*_`#~>|\\[\\]]+"), "")
            .replace(Regex("\\s+"), " ")
            .trim()
        if (clean.isEmpty()) return ""
        val sentences = clean.split(Regex("(?<=[.!?])\\s+")).filter { it.isNotBlank() }
        return sentences.take(2).joinToString(" ").take(240)
    }

    override fun close() {
        closed = true
        mainHandler.removeCallbacksAndMessages(null)
        mainHandler.post {
            runCatching { speechRecognizer?.destroy() }
            speechRecognizer = null
            runCatching {
                tts?.stop()
                tts?.shutdown()
            }
            tts = null
            isListening = false
            isSpeaking = false
        }
    }

    companion object {
        private const val TAG = "NanoVoiceAssistant"
        const val RESUME_DELAY_MS = 300L
    }
}
