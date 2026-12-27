package inc.`fun`.joyride.skydive

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.os.Build
import android.util.Log
import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import java.io.File
import java.nio.FloatBuffer
import java.nio.IntBuffer
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.json.JSONObject

/**
 * Fully offline speech output using the Apache-2.0 Kokoro-82M model on ONNX Runtime.
 *
 * The model (q8, ~90 MB) and a voice bank (~0.5 MB) are downloaded once from Hugging Face over
 * the same TLS stack the app already uses, cached in app storage, and then every sentence is
 * synthesised on the device. No audio, text or key ever leaves the phone for this path.
 *
 * Synthesis is serialised on one thread: a single OrtSession is not reentrant, and the agent
 * asks for one utterance at a time anyway.
 */
internal class KokoroTts(private val context: Context) {

    companion object {
        private const val TAG = "nanoTts"
        private const val MODEL_URL =
            "https://huggingface.co/onnx-community/Kokoro-82M-v1.0-ONNX/resolve/main/onnx/model_quantized.onnx"
        private const val VOICE_BASE =
            "https://huggingface.co/onnx-community/Kokoro-82M-v1.0-ONNX/resolve/main/voices/"
        private const val SAMPLE_RATE = 24_000
        private const val MAX_TOKENS = 510
        const val MODEL_BYTES = 92_361_116L
        const val VOICE_BYTES = 522_240L

        /** Voices the app exposes; ids match the Hugging Face voice files. */
        val VOICES = listOf("af_heart", "af_bella", "am_michael", "am_fenrir", "bf_emma", "bm_george")

        fun modelFile(context: Context) = File(context.filesDir, "tts/kokoro-v1.0-q8.onnx")
        fun voiceFile(context: Context, voice: String) = File(context.filesDir, "tts/$voice.bin")

        /** True when both files exist at their expected size — cheap enough to call on every start. */
        fun installed(context: Context, voice: String): Boolean {
            val m = modelFile(context)
            val v = voiceFile(context, voice)
            return m.length() == MODEL_BYTES && v.length() == VOICE_BYTES
        }

        fun download(context: Context, voice: String, progress: (Float, String) -> Unit): Boolean {
            val dir = File(context.filesDir, "tts").apply { mkdirs() }
            val model = modelFile(context)
            if (model.length() != MODEL_BYTES) {
                progress(0f, "Downloading voice model (90 MB)…")
                if (!fetch(MODEL_URL, model, { p -> progress(p * .95f, "Downloading voice model…") })) {
                    model.delete()
                    return false
                }
            }
            progress(.95f, "Downloading voice…")
            val vf = voiceFile(context, voice)
            if (vf.length() != VOICE_BYTES && !fetch("$VOICE_BASE$voice.bin", vf, null)) {
                vf.delete()
                return false
            }
            progress(1f, "Installed")
            return true
        }

        /** Streams a URL into [target] through a temp file so a failed download never looks complete. */
        private fun fetch(url: String, target: File, onProgress: ((Float) -> Unit)?): Boolean {
            val tmp = File(target.path + ".part")
            return try {
                val conn = (java.net.URL(url).openConnection() as java.net.HttpURLConnection).apply {
                    instanceFollowRedirects = true
                    connectTimeout = 20_000
                    readTimeout = 120_000
                    setRequestProperty("User-Agent", "nano/0.2.0")
                }
                conn.connect()
                if (conn.responseCode !in 200..299) {
                    Log.w(TAG, "Download $url failed: HTTP ${conn.responseCode}")
                    conn.disconnect()
                    return false
                }
                val total = conn.contentLengthLong
                conn.inputStream.use { input ->
                    tmp.outputStream().use { out ->
                        val buf = ByteArray(64 * 1024)
                        var read = 0L
                        while (true) {
                            val n = input.read(buf)
                            if (n <= 0) break
                            out.write(buf, 0, n)
                            read += n
                            if (onProgress != null && total > 0) onProgress((read.toFloat() / total).coerceIn(0f, 1f))
                        }
                    }
                }
                conn.disconnect()
                if (total > 0 && tmp.length() != total) return false
                tmp.renameTo(target).also { if (!it) tmp.delete() }
            } catch (e: Exception) {
                Log.w(TAG, "Download $url error", e)
                tmp.delete()
                false
            }
        }
    }

    private val worker = Executors.newSingleThreadExecutor { r -> Thread(r, "nanoTtsWorker") }
    @Volatile private var env: OrtEnvironment? = null
    @Volatile private var session: OrtSession? = null
    @Volatile private var voiceName: String = ""
    @Volatile private var voiceBank: FloatArray = FloatArray(0)
    @Volatile private var closed = false

    private val audioManager = context.getSystemService(AudioManager::class.java)
    private var focusRequest: AudioFocusRequest? = null
    private var track: AudioTrack? = null

    /** Loads the session and voice bank off the calling thread. Idempotent. */
    fun ensureLoaded(voice: String): Boolean {
        if (closed) return false
        val model = modelFile(context)
        val vf = voiceFile(context, voice)
        if (!model.isFile || !vf.isFile) return false
        if (session != null && voiceName == voice) return true
        synchronized(this) {
            if (closed) return false
            try {
                val e = env ?: OrtEnvironment.getEnvironment().also { env = it }
                if (session == null) {
                    val opts = OrtSession.SessionOptions().apply {
                        setIntraOpNumThreads(2)
                        setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
                    }
                    session = e.createSession(model.path, opts)
                    Log.i(TAG, "Kokoro loaded in ${model.length() / 1024 / 1024} MB")
                }
                val bank = FloatArray((vf.length() / 4).toInt())
                java.io.RandomAccessFile(vf, "r").use { raf ->
                    val bytes = ByteArray(vf.length().toInt())
                    raf.readFully(bytes)
                    java.nio.ByteBuffer.wrap(bytes).order(java.nio.ByteOrder.LITTLE_ENDIAN)
                        .asFloatBuffer().get(bank)
                }
                voiceBank = bank
                voiceName = voice
                return true
            } catch (e: Exception) {
                Log.w(TAG, "Kokoro load failed", e)
                session = null
                return false
            }
        }
    }

    /**
     * Speech rate 0..1 (as the app's voice-speed slider reports it) becomes the model's speed
     * input, which is a genuine time stretch rather than a resampled, pitched voice.
     */
    private fun speed(rate: Float): Float = (0.6f + rate.coerceIn(0f, 1f) * 1.2f)

    /** Synthesise [text] and play it. [done] fires when playback has drained or on failure. */
    fun speak(text: String, rate: Float, done: (Boolean) -> Unit) {
        if (closed) { done(false); return }
        worker.execute {
            try {
                val pcm = synthesize(text, rate)
                if (pcm == null || closed) { done(false); return@execute }
                play(pcm, done)
            } catch (e: Exception) {
                Log.w(TAG, "Speech failed", e)
                done(false)
            }
        }
    }

    /** Blocking synthesis; returns 16-bit mono PCM at 24 kHz. */
    fun synthesize(text: String, rate: Float): ShortArray? {
        val ids = KokoroG2P.tokens(text) ?: return null
        val s = session ?: return null
        val bank = voiceBank
        if (bank.isEmpty()) return null
        // Pad both ends with token 0 and keep the context under the model's 512 limit.
        val clipped = if (ids.size > MAX_TOKENS) ids.copyOf(MAX_TOKENS) else ids
        val withPad = IntArray(clipped.size + 2)
        clipped.copyInto(withPad, 1)
        val styleIndex = clipped.size.coerceAtMost(bank.size / 256 - 1)
        val style = FloatArray(256)
        bank.copyInto(style, 0, styleIndex * 256, styleIndex * 256 + 256)
        val e = env ?: return null
        OnnxTensor.createTensor(e, IntBuffer.wrap(withPad), longArrayOf(1, withPad.size.toLong())).use { t ->
            OnnxTensor.createTensor(e, FloatBuffer.wrap(style), longArrayOf(1, 256)).use { st ->
                OnnxTensor.createTensor(e, FloatBuffer.wrap(floatArrayOf(speed(rate))), longArrayOf(1)).use { sp ->
                    s.run(mapOf("input_ids" to t, "style" to st, "speed" to sp)).use { result ->
                        val out = result.get(0).value
                        val flat = (out as Array<*>)[0] as Array<*>
                        val pcm = ShortArray(flat.size)
                        for (i in flat.indices) {
                            pcm[i] = ((flat[i] as Float) * 32767f).toInt()
                                .coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()
                        }
                        return pcm
                    }
                }
            }
        }
    }

    private fun play(pcm: ShortArray, done: (Boolean) -> Unit) {
        if (closed || pcm.isEmpty()) { done(false); return }
        val attrs = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_ASSISTANT)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
            .build()
        val req = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
            .setAudioAttributes(attrs)
            .setAcceptsDelayedFocusGain(false)
            .setOnAudioFocusChangeListener { }
            .build()
        focusRequest = req
        audioManager?.requestAudioFocus(req)
        val at = AudioTrack.Builder()
            .setAudioAttributes(attrs)
            .setTransferMode(AudioTrack.MODE_STREAM)
            .setAudioFormat(
                AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(SAMPLE_RATE)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .build()
            )
            .setBufferSizeInBytes(maxOf(
                AudioTrack.getMinBufferSize(SAMPLE_RATE, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT),
                SAMPLE_RATE * 2
            ))
            .build()
        track = at
        try {
            at.play()
            var offset = 0
            val chunk = 4096
            while (offset < pcm.size && !closed) {
                val n = at.write(pcm, offset, minOf(chunk, pcm.size - offset))
                if (n <= 0) break
                offset += n
            }
            // Let the hardware finish before telling the caller the utterance is over, so the
            // agent's microphone half-duplex guard does not open mid-sentence.
            at.stop()
        } catch (e: Exception) {
            Log.w(TAG, "Playback failed", e)
        } finally {
            runCatching { at.release() }
            track = null
            focusRequest?.let { runCatching { audioManager?.abandonAudioFocusRequest(it) } }
            focusRequest = null
            done(true)
        }
    }

    fun stop() {
        runCatching { track?.pause(); track?.flush() }
        track = null
    }

    fun close() {
        closed = true
        worker.shutdownNow()
        runCatching { worker.awaitTermination(1, TimeUnit.SECONDS) }
        runCatching { session?.close() }
        session = null
        runCatching { env?.close() }
        env = null
    }
}