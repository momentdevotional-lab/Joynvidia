package inc.`fun`.joyride.skydive

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.PointF
import android.graphics.Rect
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.Gravity
import android.view.View
import android.view.WindowInsets
import android.view.WindowManager
import android.view.WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
import android.view.WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS
import android.view.WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
import android.view.WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
import android.view.WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
import android.view.WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY
import android.view.WindowManager.LayoutParams.WRAP_CONTENT
import android.animation.PropertyValuesHolder
import android.view.animation.AccelerateDecelerateInterpolator
import android.widget.FrameLayout
import android.widget.ImageView
import inc.`fun`.joyride.R
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlin.coroutines.resume
import kotlin.math.roundToInt

/**
 * Hardware-accelerated floating pointer overlay for Nano.
 *
 * Uses [Gravity.TOP] | [Gravity.START] with [FLAG_NOT_FOCUSABLE], [FLAG_NOT_TOUCHABLE], and
 * [FLAG_LAYOUT_IN_SCREEN] so the cursor never blocks taps or steals keyboard focus.
 *
 * Moving to a target animates `layoutParams.x` and `layoutParams.y` on [Dispatchers.Main] over
 * 45–90 ms with [FastOutSlowInInterpolator] and calls [WindowManager.updateViewLayout] every frame
 * **before** dispatching any [AccessibilityService.dispatchGesture] call.
 */
class NanoCursorOverlay(private val service: AccessibilityService) : AutoCloseable {
    private val context: Context = service
    private val wm = service.getSystemService(WindowManager::class.java)!!
    private val density = context.resources.displayMetrics.density
    private val mainHandler = Handler(Looper.getMainLooper())

    // cursor.png is 384x384 RGBA with visible tip at (16, 12) => ~4.2% x 3.1%.
    private val cursorSizePx = (44f * density).roundToInt()
    private val pulseSizePx = (58f * density).roundToInt()
    private val tipOffsetX = 2f * density
    private val tipOffsetY = 1.5f * density

    private val interpolator = AccelerateDecelerateInterpolator()
    private var moveAnimator: ValueAnimator? = null
    private var attached = false
    private val currentTip = PointF(0f, 0f)

    private val pulseRing = object : View(context) {
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
        override fun onDraw(canvas: Canvas) {
            val radius = (width / 2f) - 4f * density
            paint.color = 0xFF071A19.toInt()
            paint.strokeWidth = 5f * density
            canvas.drawCircle(width / 2f, height / 2f, radius, paint)
            paint.color = 0xFF64FFDA.toInt()
            paint.strokeWidth = 2.6f * density
            canvas.drawCircle(width / 2f, height / 2f, radius, paint)
        }
    }.apply { alpha = 0f }

    private val arrowView = ImageView(context).apply {
        setImageResource(R.drawable.cursor)
        scaleType = ImageView.ScaleType.FIT_CENTER
        elevation = 4f * density
    }

    private val cursorView = FrameLayout(context).apply {
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        clipChildren = false
        clipToPadding = false
        addView(pulseRing, FrameLayout.LayoutParams(pulseSizePx, pulseSizePx, Gravity.CENTER))
        addView(arrowView, FrameLayout.LayoutParams(cursorSizePx, cursorSizePx, Gravity.TOP or Gravity.START))
    }

    private val layoutParams = WindowManager.LayoutParams(
        WRAP_CONTENT,
        WRAP_CONTENT,
        TYPE_ACCESSIBILITY_OVERLAY,
        FLAG_NOT_FOCUSABLE or FLAG_NOT_TOUCHABLE or FLAG_LAYOUT_IN_SCREEN or FLAG_LAYOUT_NO_LIMITS,
        PixelFormat.TRANSLUCENT
    ).apply {
        gravity = Gravity.TOP or Gravity.START
        setFitInsetsTypes(0)
        layoutInDisplayCutoutMode = LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
        title = "Nano Cursor"
        x = 0
        y = 0
    }

    /** Full physical screen bounds including status and navigation bars. */
    fun screenBounds(): Rect = wm.maximumWindowMetrics.bounds

    /** Status bar + display cutout top inset in pixels. */
    fun topInsetPx(): Int = wm.maximumWindowMetrics.windowInsets
        .getInsetsIgnoringVisibility(WindowInsets.Type.statusBars() or WindowInsets.Type.displayCutout()).top

    /**
     * Converts coordinates from capture/source space ([srcWidth] x [srcHeight]) into exact
     * full-screen pixel coordinates, accounting for display insets.
     */
    fun scaleToScreen(rawX: Float, rawY: Float, srcWidth: Int, srcHeight: Int): PointF {
        val bounds = screenBounds()
        if (srcWidth <= 0 || srcHeight <= 0) {
            return PointF(
                rawX.coerceIn(0f, (bounds.width() - 1).toFloat()),
                rawY.coerceIn(0f, (bounds.height() - 1).toFloat())
            )
        }
        val sx = bounds.width().toFloat() / srcWidth.toFloat()
        val sy = bounds.height().toFloat() / srcHeight.toFloat()
        return PointF(
            (rawX * sx).coerceIn(0f, (bounds.width() - 1).toFloat()),
            (rawY * sy).coerceIn(0f, (bounds.height() - 1).toFloat())
        )
    }

    fun show() {
        mainHandler.post {
            if (attached) return@post
            val bounds = screenBounds()
            val startX = bounds.width() * 0.42f
            val startY = bounds.height() * 0.36f
            currentTip.set(startX, startY)
            layoutParams.x = (startX - tipOffsetX).roundToInt()
            layoutParams.y = (startY - tipOffsetY).roundToInt()
            runCatching {
                wm.addView(cursorView, layoutParams)
                attached = true
            }.onFailure { Log.w(TAG, "Failed to attach Nano cursor overlay", it) }
        }
    }

    /**
     * Smoothly glides the cursor arrow tip to ([targetX], [targetY]) over [durationMs] (default 70ms)
     * by updating [WindowManager.LayoutParams.x] and [WindowManager.LayoutParams.y] every frame on
     * [Dispatchers.Main]. Suspends until the animation lands.
     */
    suspend fun moveTo(
        targetX: Float,
        targetY: Float,
        durationMs: Long = DEFAULT_MOVE_MS
    ) = withContext(Dispatchers.Main) {
        if (!attached) {
            showSync()
        }
        val bounds = screenBounds()
        val clampedX = targetX.coerceIn(0f, (bounds.width() - 1).toFloat())
        val clampedY = targetY.coerceIn(0f, (bounds.height() - 1).toFloat())

        val startX = currentTip.x
        val startY = currentTip.y
        if (durationMs <= 0L || (kotlin.math.abs(clampedX - startX) < 1f && kotlin.math.abs(clampedY - startY) < 1f)) {
            applyLayoutPosition(clampedX, clampedY)
            return@withContext
        }

        suspendCancellableCoroutine<Unit> { cont ->
            moveAnimator?.cancel()
            val animator = ValueAnimator.ofFloat(0f, 1f).apply {
                duration = durationMs.coerceIn(45L, 90L)
                interpolator = this@NanoCursorOverlay.interpolator
                addUpdateListener { va ->
                    val f = va.animatedValue as Float
                    val nx = startX + (clampedX - startX) * f
                    val ny = startY + (clampedY - startY) * f
                    applyLayoutPosition(nx, ny)
                }
                addListener(object : AnimatorListenerAdapter() {
                    private var finished = false
                    override fun onAnimationEnd(animation: Animator) {
                        if (!finished) {
                            finished = true
                            applyLayoutPosition(clampedX, clampedY)
                            if (cont.isActive) cont.resume(Unit)
                        }
                    }
                    override fun onAnimationCancel(animation: Animator) {
                        if (!finished) {
                            finished = true
                            if (cont.isActive) cont.resume(Unit)
                        }
                    }
                })
            }
            moveAnimator = animator
            cont.invokeOnCancellation { animator.cancel() }
            animator.start()
        }
    }

    /**
     * Smoothly moves the cursor to ([targetX], [targetY]) first, plays the press pulse,
     * and only then executes [AccessibilityService.dispatchGesture].
     */
    suspend fun tapAt(targetX: Float, targetY: Float, longPress: Boolean = false): Boolean {
        moveTo(targetX, targetY, DEFAULT_MOVE_MS)
        withContext(Dispatchers.Main) { playPulse(longPress) }
        return dispatchTapGesture(targetX, targetY, if (longPress) 600L else 45L)
    }

    suspend fun acknowledge() {
        val bounds = screenBounds()
        moveTo(bounds.width() / 2f, bounds.height() / 2f, ACKNOWLEDGE_MOVE_MS)
        withContext(Dispatchers.Main) { playPulse(longPress = false) }
    }

    /** Moves the cursor to the start of a swipe, then dispatches a smooth swipe gesture. */
    suspend fun swipe(fromX: Float, fromY: Float, toX: Float, toY: Float, durationMs: Long = 220L): Boolean {
        moveTo(fromX, fromY, DEFAULT_MOVE_MS)
        val path = Path().apply {
            moveTo(fromX, fromY)
            lineTo(toX, toY)
        }
        val stroke = GestureDescription.StrokeDescription(path, 0L, durationMs.coerceAtLeast(80L))
        return dispatchGestureAsync(GestureDescription.Builder().addStroke(stroke).build())
    }

    private suspend fun dispatchTapGesture(x: Float, y: Float, holdMs: Long): Boolean {
        val path = Path().apply { moveTo(x, y) }
        val stroke = GestureDescription.StrokeDescription(path, 0L, holdMs)
        return dispatchGestureAsync(GestureDescription.Builder().addStroke(stroke).build())
    }

    private suspend fun dispatchGestureAsync(gesture: GestureDescription): Boolean =
        suspendCancellableCoroutine { cont ->
            val accepted = runCatching {
                service.dispatchGesture(
                    gesture,
                    object : AccessibilityService.GestureResultCallback() {
                        override fun onCompleted(gestureDescription: GestureDescription?) {
                            if (cont.isActive) cont.resume(true)
                        }
                        override fun onCancelled(gestureDescription: GestureDescription?) {
                            if (cont.isActive) cont.resume(false)
                        }
                    },
                    mainHandler
                )
            }.getOrDefault(false)
            if (!accepted && cont.isActive) cont.resume(false)
        }

    private fun showSync() {
        if (attached) return
        val bounds = screenBounds()
        currentTip.set(bounds.width() * 0.42f, bounds.height() * 0.36f)
        layoutParams.x = (currentTip.x - tipOffsetX).roundToInt()
        layoutParams.y = (currentTip.y - tipOffsetY).roundToInt()
        runCatching {
            wm.addView(cursorView, layoutParams)
            attached = true
        }.onFailure { Log.w(TAG, "Failed to attach Nano cursor overlay", it) }
    }

    private fun applyLayoutPosition(tipX: Float, tipY: Float) {
        currentTip.set(tipX, tipY)
        layoutParams.x = (tipX - tipOffsetX).roundToInt()
        layoutParams.y = (tipY - tipOffsetY).roundToInt()
        if (attached && cursorView.isAttachedToWindow) {
            runCatching { wm.updateViewLayout(cursorView, layoutParams) }
        }
    }

    private fun playPulse(longPress: Boolean) {
        pulseRing.animate().cancel()
        pulseRing.alpha = 1f
        pulseRing.scaleX = 0.25f
        pulseRing.scaleY = 0.25f
        pulseRing.animate()
            .scaleX(1.05f)
            .scaleY(1.05f)
            .alpha(0f)
            .setDuration(if (longPress) 520L else 260L)
            .start()
    }

    override fun close() {
        mainHandler.post {
            moveAnimator?.cancel()
            moveAnimator = null
            if (attached) {
                runCatching { wm.removeViewImmediate(cursorView) }
                attached = false
            }
        }
    }

    companion object {
        private const val TAG = "NanoCursorOverlay"
        private const val ACKNOWLEDGE_MOVE_MS = 70L
        const val DEFAULT_MOVE_MS = 70L
    }
}
