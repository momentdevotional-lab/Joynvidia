package inc.`fun`.joyride.skydive

import android.accessibilityservice.AccessibilityService
import android.app.*
import android.content.*
import android.content.pm.ServiceInfo
import android.content.res.Configuration
import android.graphics.Rect
import android.os.*
import android.util.Log
import android.view.WindowManager
import android.widget.Toast
import inc.`fun`.joyride.MainActivity
import inc.`fun`.joyride.R
import inc.`fun`.joyride.StartWidget
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONObject

class SkydiveForeground : android.app.Service() {
    companion object {
        private val current = MutableStateFlow<SkydiveForeground?>(null)
        val session = current.asStateFlow()
        val active get() = current.value
    }
    private val main = Handler(Looper.getMainLooper())
    private val timing by lazy { JSONObject(assets.open("skydive/timing.json").bufferedReader()
        .use { it.readText() }) }
    private val transport get() = timing.getJSONObject("transport")
    val handshake get() = transport.getInt("skydiveHandshakeMs")
    private val start = SystemClock.elapsedRealtime()
    private lateinit var ax: SkydiveWindows
    private lateinit var screen: Rect
    private var controls: SkydiveOverlays? = null
    private var gesture: SkydiveGesture? = null
    private var agent: NvidiaAgent? = null
    internal val muted get() = agent?.muted
    private var target: SkydiveWindows.Target? = null
    private var serial = 0L
    private var w = 0
    private var h = 0
    private var count = 0
    @Volatile var generation = -1L
        private set
    private val locked = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) = end("Screen locked")
    }
    override fun onBind(intent: Intent?) = null
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == "stop") { end(); stopSelf(); return START_NOT_STICKY }
        if (active != null) return START_NOT_STICKY
        val projection = intent?.getParcelableExtra("projection", Intent::class.java)
        val task = intent?.getStringExtra("task")
        val access = SkydiveWindows.instance
        if (access == null || task == null || projection == null) { stopSelf(); return START_NOT_STICKY }
        ax = access
        ax.dismissEndAlert()
        val manager = getSystemService(NotificationManager::class.java)!!
        manager.createNotificationChannel(NotificationChannel("session", getString(R.string.app_name), NotificationManager.IMPORTANCE_LOW))
        val stop = PendingIntent.getService(this, 0, Intent(this, javaClass).setAction("stop"), PendingIntent.FLAG_IMMUTABLE)
        val note = Notification.Builder(this, "session").setSmallIcon(R.drawable.notification_cursor)
            .setContentTitle(getString(R.string.session_active)).setContentText("Tap to stop AI agent control")
            .setContentIntent(stop).setOngoing(true).build()
        val audio = if (task.isEmpty()) ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE else 0
        startForeground(1, note, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION or audio)
        current.value = this
        registerReceiver(locked, IntentFilter(Intent.ACTION_SCREEN_OFF), RECEIVER_NOT_EXPORTED)
        try {
            screen = ax.getSystemService(WindowManager::class.java)!!.maximumWindowMetrics.bounds
            controls = SkydiveOverlays(ax, timing.getJSONObject("overlay").getLong("announcementMs"))
            gesture = SkydiveGesture(ax, screen, controls!!, timing.getJSONObject("input").getLong("skydiveHoldMs"))
            MainActivity.update(getString(R.string.connecting))
            StartWidget.refresh(this)
            check(ax.performGlobalAction(AccessibilityService.GLOBAL_ACTION_HOME))
            agent = NvidiaAgent(this, ax, projection, task).also { it.start() }
            main.postDelayed({ end(getString(R.string.pill_timeout), timedOut = true) },
                transport.getLong("skydiveCallMs"))
        } catch (_: Exception) { end("Could not start screen sharing. Check app control and try again.") }
        return START_NOT_STICKY
    }

    fun connected(voice: Boolean) {
        if (active !== this) return
        controls?.connected(voice)
        if (voice) MainActivity.update(getString(R.string.listening))
        else MainActivity.update(getString(R.string.working))
        observe()
        Log.i("nano", "nano agent connected in ${SystemClock.elapsedRealtime()-start} ms")
    }

    internal fun showBanner(text: String): Boolean = controls?.announce(text) == true

    internal fun runCommand(goal: String) {
        if (active === this) agent?.runExternalCommand(goal)
    }

    internal fun acknowledgeCursor() {
        if (active === this) controls?.acknowledge()
    }

    internal fun moveCursor(x: Float, y: Float, press: Boolean = false, travelMs: Long = 200L, longPress: Boolean = false) {
        if (active === this) controls?.point(x, y, press, travelMs, longPress)
    }

    internal fun setFrameSize(width: Int, height: Int) {
        if (active === this && width > 0 && height > 0) {
            w = width
            h = height
            controls?.frame(generation.toInt(), width, height)
        }
    }

    internal fun setMicrophoneMuted(value: Boolean) {
        if (active === this) agent?.setMuted(value)
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        if (::screen.isInitialized) observe()
    }

    fun observe() {
        if (active !== this) return
        val bounds = ax.getSystemService(WindowManager::class.java)!!.maximumWindowMetrics.bounds
        val resized = bounds != screen
        val next = runCatching { ax.target() }.getOrNull()
        if (!resized && target == next) return
        if (resized) {
            screen.set(bounds)
            w = 0
            h = 0
            agent?.resize(screen.width(), screen.height())
        }
        controls?.targetChanged(next != null)
        target = next
        interruptInput()
    }

    /**
     * True when the visible screen has nothing the assistant may drive but the session is still
     * perfectly alive (launcher, lock screen, a permission dialog). These states used to end the
     * session, which looked like the app had logged the user out.
     */
    fun idleAtSystemUi(): Boolean {
        if (active !== this) return false
        val locked = getSystemService(android.app.KeyguardManager::class.java)!!.isKeyguardLocked
        return locked || runCatching { ax.target() }.getOrNull() == null
    }

    fun interruptInput() {
        generation = if (target == null) -1L else ++serial
        gesture?.cancel()
    }

    fun frame(epoch: Long, stamp: Long, width: Int, height: Int): Boolean {
        if (active !== this) return false
        if ((width > height) != (screen.width() > screen.height())) return false
        // Always keep overlay frame dimensions synced so the cursor maps accurately even on
        // non-controllable windows (launcher, system dialogs).
        w = width
        h = height
        controls?.frame(epoch.toInt(), width, height)
        if (epoch != generation || epoch < 0) return false
        if (++count == 1) Log.i("nano", "First frame ${w}x$h in ${SystemClock.elapsedRealtime()-start} ms")
        return true
    }

    fun dispatch(method: String, p: JSONObject, done: (Boolean) -> Unit) {
        if (active !== this) return done(false)
        if (method == "drag" && p.optString("phase") == "cancel") {
            gesture?.cancel(p.optLong("gesture_id", -1))
            return done(true)
        }
        // Always allow cursor movement and banners to render, even when no controllable window is focused.
        if (method == "skydive_label") {
            return done(controls?.announce(p.optString("text", "")) == true)
        }
        if (method == "skydive_cursor") {
            val fw = if (w > 0) w else controls?.frameWidth ?: 0
            val fh = if (h > 0) h else controls?.frameHeight ?: 0
            if (fw > 0 && fh > 0) {
                controls?.frame(generation.toInt(), fw, fh)
            }
            val cx = p.optDouble("x", Double.NaN)
            val cy = p.optDouble("y", Double.NaN)
            if (!cx.isNaN() && !cy.isNaN()) {
                controls?.point(cx.toFloat(), cy.toFloat(), p.optBoolean("press", false), p.optLong("travel_ms", 200L))
                return done(true)
            }
            return done(false)
        }
        observe()
        val window = target ?: return done(false)
        if (p.optLong("input_window", -1) != generation || w == 0) return done(false)
        if (method == "press_key" || method == "type_text") controls?.dismissGreeting()
        try {
            when (method) {
                "skydive_ink" -> done(controls?.draw(p, w, h) == true)
                "type_text" -> {
                    val value = p.getString("text")
                    if (SkydiveEditor.apply(ax, window, p, value)) {
                        done(true)
                    } else {
                        val node = ax.findFocus(android.view.accessibility.AccessibilityNodeInfo.FOCUS_INPUT)
                            ?.takeIf { it.isEditable && !it.isPassword }
                            ?: findFirstEditable(ax.rootInActiveWindow)
                        if (node == null) {
                            done(false)
                        } else {
                            val needsFocus = !node.isFocused
                            if (needsFocus) node.performAction(android.view.accessibility.AccessibilityNodeInfo.ACTION_CLICK)
                            val inject = Runnable {
                                val args = android.os.Bundle().apply {
                                    putCharSequence(android.view.accessibility.AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, value)
                                }
                                val setOk = node.performAction(android.view.accessibility.AccessibilityNodeInfo.ACTION_SET_TEXT, args)
                                if (setOk) {
                                    done(true)
                                } else {
                                    // Clipboard-paste fallback for WebView / Flutter fields that ignore ACTION_SET_TEXT.
                                    val cm = getSystemService(android.content.ClipboardManager::class.java)
                                    val pasteOk = runCatching {
                                        cm?.setPrimaryClip(android.content.ClipData.newPlainText("Nano", value))
                                        node.performAction(android.view.accessibility.AccessibilityNodeInfo.ACTION_PASTE)
                                    }.getOrDefault(false)
                                    done(pasteOk)
                                }
                            }
                            if (needsFocus) main.postDelayed(inject, 200L) else inject.run()
                        }
                    }
                }
                "press_key" -> done(when (p.getString("key").lowercase()) {
                    "back","esc","escape","browser_back","browserback","alt+left" ->
                        ax.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK)
                    "spotlight" -> {
                        val home = packageManager.resolveActivity(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME), 0)
                        val pkg = home?.activityInfo?.packageName ?: return done(false)
                        ax.startActivity(Intent(Intent.ACTION_ALL_APPS).setPackage(pkg).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                        true
                    }
                    else -> SkydiveEditor.apply(ax, window, p, null)
                })
                else -> gesture!!.apply(method, p, w, h, done)
            }
        } catch (_: Exception) { done(false) }
    }

    fun end(reason: String? = null, timedOut: Boolean = false, accessDenied: Boolean = false) {
        if (active !== this) return
        current.value = null
        ax.clearBinding()
        generation = -1
        main.removeCallbacksAndMessages(null)
        gesture?.cancel()
        runCatching { unregisterReceiver(locked) }
        agent?.close()
        agent = null
        val pillShown = try {
            timedOut && reason != null && controls?.showEndPill(reason) == true
        } catch (e: RuntimeException) {
            Log.w("nano", "Could not show timeout message", e)
            false
        }
        if (!pillShown) controls?.close()
        StartWidget.refresh(this)
        if (reason == null && count > 0) StartWidget.sessionCompleted(this)
        MainActivity.update(reason.orEmpty())
        val message = reason ?: "Session ended"
        if (reason != null && !pillShown) Toast.makeText(this, reason, Toast.LENGTH_SHORT).show()
        Log.i("nano", "$message · $count usable frames")
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }
    private fun findFirstEditable(root: android.view.accessibility.AccessibilityNodeInfo?): android.view.accessibility.AccessibilityNodeInfo? {
        if (root == null) return null
        val q = ArrayDeque<android.view.accessibility.AccessibilityNodeInfo>()
        q.add(root)
        var visited = 0
        while (q.isNotEmpty() && visited < 80) {
            val n = q.removeFirst()
            visited++
            if (n.isEditable && n.isEnabled && !n.isPassword) return n
            for (i in 0 until n.childCount) n.getChild(i)?.let(q::addLast)
        }
        return null
    }

    override fun onDestroy() { end(); super.onDestroy() }
}
