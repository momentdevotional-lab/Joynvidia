package inc.`fun`.joyride.skydive

import android.accessibilityservice.AccessibilityService
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.net.Uri
import android.os.IBinder
import android.os.PowerManager
import android.provider.Settings
import android.util.Log
import android.view.accessibility.AccessibilityNodeInfo
import inc.`fun`.joyride.NvidiaKeyStore
import inc.`fun`.joyride.R
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.io.ByteArrayOutputStream

/**
 * Resilient foreground service for multi-hour autonomous Nano sessions.
 *
 * - Maintains an ongoing notification with task status and a "Stop Nano" action button.
 * - Holds a [PowerManager.PARTIAL_WAKE_LOCK] so Android does not suspend long sessions.
 * - Keeps memory flat with a sliding window of the last 8 steps + a compact task summary.
 * - Detects stuck loops (identical screen state across 3 consecutive actions) and recovers
 *   by pressing Back or alerting the user by voice.
 * - Wires [NanoCursorOverlay], [FastCommandRouter], [NanoVoiceAssistant], and optional
 *   [OnDeviceLlmBrain] together with zero cloud API keys required.
 */
class NanoForegroundAgentService : Service() {

    companion object {
        const val ACTION_START = "inc.fun.joyride.action.START_NANO_AGENT"
        const val ACTION_STOP = "inc.fun.joyride.action.STOP_NANO_AGENT"
        private const val CHANNEL_ID = "nano_agent_session"
        private const val NOTIFICATION_ID = 4201
        private const val MAX_HISTORY_STEPS = 8
        private const val STUCK_THRESHOLD = 3
        private const val TAG = "NanoAgentService"

        private val _running = MutableStateFlow(false)
        val running = _running.asStateFlow()

        @Volatile var active: NanoForegroundAgentService? = null
            private set

        /** Prompts the user once to exempt Nano from Android Battery Optimization. */
        fun requestBatteryOptimizationExemption(context: Context) {
            val pm = context.getSystemService(PowerManager::class.java) ?: return
            if (pm.isIgnoringBatteryOptimizations(context.packageName)) return
            val intent = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
                data = Uri.parse("package:${context.packageName}")
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            runCatching { context.startActivity(intent) }
        }

        /** Compresses a screenshot safely and immediately recycles the source Bitmap to keep RAM flat. */
        fun compressAndRecycle(bitmap: Bitmap, maxWidth: Int = 720, jpegQuality: Int = 75): ByteArray {
            var working = bitmap
            return try {
                if (bitmap.width > maxWidth) {
                    val ratio = maxWidth.toFloat() / bitmap.width.toFloat()
                    val targetH = (bitmap.height * ratio).toInt().coerceAtLeast(1)
                    working = Bitmap.createScaledBitmap(bitmap, maxWidth, targetH, true)
                }
                val out = ByteArrayOutputStream()
                working.compress(Bitmap.CompressFormat.JPEG, jpegQuality, out)
                out.toByteArray()
            } finally {
                if (working !== bitmap && !working.isRecycled) working.recycle()
                if (!bitmap.isRecycled) bitmap.recycle()
            }
        }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var wakeLock: PowerManager.WakeLock? = null
    private var cursorOverlay: NanoCursorOverlay? = null
    private var router: FastCommandRouter? = null
    private var voice: NanoVoiceAssistant? = null
    private var localBrain: OnDeviceLlmBrain? = null
    private lateinit var keys: NvidiaKeyStore

    private val stepHistory = ArrayDeque<String>(MAX_HISTORY_STEPS)
    private var compactSummary = ""
    private var lastScreenHash = 0
    private var identicalActionCount = 0

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        keys = NvidiaKeyStore(applicationContext)
        ensureChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopAgent("Stopped")
            return START_NOT_STICKY
        }
        val service = SkydiveWindows.instance
        if (service == null) {
            Log.w(TAG, "Accessibility service not enabled")
            stopSelf()
            return START_NOT_STICKY
        }
        if (active === this) return START_STICKY

        startForeground(
            NOTIFICATION_ID,
            buildNotification("Listening hands-free"),
            ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
        )
        acquireWakeLock()

        cursorOverlay = NanoCursorOverlay(service).also { it.show() }
        router = FastCommandRouter(service, cursorOverlay).also {
            scope.launch(Dispatchers.IO) { it.refreshApps() }
        }
        if (keys.brainMode() == NvidiaKeyStore.BrainMode.OFFLINE_LOCAL_LLM) {
            localBrain = OnDeviceLlmBrain(applicationContext).also { brain ->
                val selected = keys.localModelFile()
                if (selected != null) {
                    scope.launch { brain.loadModel(selected) }
                }
            }
        }
        voice = NanoVoiceAssistant(
            context = applicationContext,
            onTranscript = { command -> handleCommand(command) },
            onStateChanged = { state ->
                val status = when (state) {
                    NanoVoiceAssistant.State.LISTENING -> "Listening…"
                    NanoVoiceAssistant.State.SPEAKING -> "Speaking…"
                    NanoVoiceAssistant.State.IDLE -> "Ready"
                }
                updateNotification(status)
            }
        ).also {
            it.setHandsFree(true)
            val greetingName = keys.userName()
            val greet = if (greetingName.isNotEmpty()) "Hi $greetingName, I'm ready." else "Hi, I'm Nano and ready."
            it.speak(greet)
        }

        active = this
        _running.value = true
        return START_STICKY
    }

    fun handleCommand(rawCommand: String) {
        val text = rawCommand.trim()
        if (text.isEmpty()) return
        if (text.equals("stop nano", ignoreCase = true) || text.equals("stop listening", ignoreCase = true)) {
            voice?.speak("Okay, stopping now.")
            stopAgent("Stopped by voice")
            return
        }

        updateNotification("Working: ${text.take(40)}")
        scope.launch {
            cursorOverlay?.acknowledge()
            val fast = router?.route(text)
            if (fast?.recognized == true) {
                if (fast.succeeded) {
                    recordStep("user:$text -> ${fast.actionTag}")
                    checkStuckLoop(fast.actionTag)
                } else {
                    recordStep("user:$text -> failed:${fast.actionTag}")
                }
                voice?.speak(fast.spokenReply)
                updateNotification("Ready")
                return@launch
            }

            // Optional zero-key offline LLM reasoning when enabled and a model is loaded.
            if (keys.brainMode() == NvidiaKeyStore.BrainMode.OFFLINE_LOCAL_LLM &&
                localBrain?.isModelLoaded() == true && !isDeviceOperationRequest(text)
            ) {
                val prompt = buildLocalPrompt(text)
                val reply = localBrain?.generateReply(prompt)
                if (!reply.isNullOrBlank()) {
                    recordStep("user:$text -> local_llm")
                    voice?.speak(reply)
                    updateNotification("Ready")
                    return@launch
                }
            }

            // Do not claim a failed or unsupported request was completed in instant mode.
            voice?.speak(
                "I didn't recognize that request in Instant mode. I can open apps, navigate, scroll, " +
                    "tap visible labels, or type into an open text field. For broader instructions, " +
                    "configure Cloud BYOK with an API key."
            )
            updateNotification("Ready")
        }
    }

    private fun isDeviceOperationRequest(command: String): Boolean =
        Regex(
            "^(?:open|launch|start|go to|bring up|show|tap|click|press|select|scroll|swipe|type|write|" +
                "enter|paste|back|go back|home|go home|recents|notifications|quick settings|search|find|" +
                "send|message|call|turn on|turn off|set)\\b",
            RegexOption.IGNORE_CASE
        ).containsMatchIn(normalizeVoiceCommand(command))

    private fun buildLocalPrompt(userCommand: String): String {
        val recent = stepHistory.joinToString("\n")
        return buildString {
            append("You are Nano, a helpful, concise Android voice assistant. ")
            append("Reply in 1 or 2 natural spoken sentences with no markdown or JSON.\n")
            if (compactSummary.isNotEmpty()) append("Earlier context: $compactSummary\n")
            if (recent.isNotEmpty()) append("Recent steps:\n$recent\n")
            append("User: $userCommand\nNano:")
        }
    }

    private fun recordStep(entry: String) {
        if (stepHistory.size >= MAX_HISTORY_STEPS) {
            val evicted = stepHistory.removeFirst()
            compactSummary = (compactSummary + " " + evicted).trim().takeLast(320)
        }
        stepHistory.addLast(entry)
    }

    private fun checkStuckLoop(actionTag: String) {
        val ax = SkydiveWindows.instance ?: return
        val currentHash = computeScreenHash(ax.rootInActiveWindow)
        if (currentHash != 0 && currentHash == lastScreenHash) {
            identicalActionCount++
            if (identicalActionCount >= STUCK_THRESHOLD) {
                identicalActionCount = 0
                ax.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK)
                voice?.speak("The screen didn't change after $actionTag, so I went back.")
            }
        } else {
            lastScreenHash = currentHash
            identicalActionCount = 0
        }
    }

    private fun computeScreenHash(root: AccessibilityNodeInfo?): Int {
        if (root == null) return 0
        val sb = StringBuilder()
        val queue = ArrayDeque<AccessibilityNodeInfo>()
        queue.add(root)
        var seen = 0
        while (queue.isNotEmpty() && seen < 40) {
            val n = queue.removeFirst()
            seen++
            n.text?.let { sb.append(it) }
            n.contentDescription?.let { sb.append(it) }
            for (i in 0 until n.childCount) n.getChild(i)?.let(queue::addLast)
        }
        return sb.toString().hashCode()
    }

    private fun acquireWakeLock() {
        if (wakeLock?.isHeld == true) return
        val pm = getSystemService(PowerManager::class.java) ?: return
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Nano:AgentWakeLock").apply {
            setReferenceCounted(false)
            acquire(6 * 60 * 60 * 1000L) // Up to 6 hours continuous protection
        }
    }

    private fun releaseWakeLock() {
        runCatching {
            if (wakeLock?.isHeld == true) wakeLock?.release()
        }
        wakeLock = null
    }

    private fun ensureChannel() {
        val nm = getSystemService(NotificationManager::class.java) ?: return
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, "Nano Background Agent", NotificationManager.IMPORTANCE_LOW)
        )
    }

    private fun buildNotification(statusText: String): Notification {
        val stopIntent = PendingIntent.getService(
            this,
            0,
            Intent(this, NanoForegroundAgentService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val stopAction = Notification.Action.Builder(
            R.drawable.notification_cursor,
            getString(R.string.stop_session),
            stopIntent
        ).build()

        return Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.notification_cursor)
            .setContentTitle(getString(R.string.session_active))
            .setContentText(statusText)
            .setOngoing(true)
            .addAction(stopAction)
            .build()
    }

    private fun updateNotification(statusText: String) {
        val nm = getSystemService(NotificationManager::class.java) ?: return
        nm.notify(NOTIFICATION_ID, buildNotification(statusText))
    }

    fun stopAgent(reason: String = "Stopped") {
        Log.i(TAG, "Stopping Nano agent: $reason")
        active = null
        _running.value = false
        voice?.close()
        voice = null
        localBrain?.close()
        localBrain = null
        cursorOverlay?.close()
        cursorOverlay = null
        releaseWakeLock()
        scope.cancel()
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        if (active === this) stopAgent("Destroyed")
        super.onDestroy()
    }
}
