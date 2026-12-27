package inc.`fun`.joyride.skydive

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.*
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.animation.OvershootInterpolator
import android.view.animation.PathInterpolator
import android.widget.FrameLayout
import android.widget.ImageView
import inc.`fun`.joyride.R
import kotlin.math.roundToInt

/**
 * The cursor the assistant flies to the point it is about to act on.
 *
 * Three things matter for "the arrow goes where I meant":
 *  1. The drawn tip is the tip that presses. Every coordinate below is the *point* coordinate;
 *     the bitmap is offset by its own tip so the nose, not the picture's centre, lands on it.
 *  2. The travel is visible: the cursor flies to the target, waits for the flight to land, and
 *     only then shows the press. It never teleports and it never presses at an unflown position.
 *  3. Nothing gates the picture on a window being "controllable". Whenever the agent knows where
 *     it is going, the pointer draws there, even if the injected touch is refused.
 */
internal class SkydivePointer(context: Context) : FrameLayout(context) {
    private val d = resources.displayMetrics.density
    private val glide = PathInterpolator(.2f, 0f, .15f, 1f)
    private val ink = 0xff161522.toInt()
    // A visual position only. Input authorization and gesture coordinates belong to the current window.
    private var destination: PointF? = null
    private var parked = false
    private var moveAnimator: ValueAnimator? = null
    // Whether a window can be controlled right now. The cursor itself stays visible regardless:
    // it is the only sign the session is alive, so hiding it on a transient target change made the
    // app look dead right after start.
    private var available = false
    private var greeting: SkydiveAnnouncement? = null
    private var greetingPending = false
    private var connecting = false
    // cursor.png is 384x384 RGBA with visible bounds starting at (16, 12) => ~4.2% x 3.1%.
    // Inside a 44 dp box that is ~1.8 dp x 1.4 dp, so offsetting by the tip aligns the nose to the tap.
    private val tipX = 2f * d
    private val tipY = 1.5f * d
    private val cursor = ImageView(context).apply {
        setImageResource(R.drawable.cursor)
        scaleType = ImageView.ScaleType.FIT_CENTER
        alpha = 0f
        elevation = 4f * d
        // Do NOT use LAYER_TYPE_SOFTWARE on TYPE_ACCESSIBILITY_OVERLAY: it silently fails to render
        // or clips on many Android 13-16 GPU compositors when animated with scale/rotation.
    }
    // Animate only rotation, around the tip. Gliding and pressing own translation and scale.
    private val idle = CursorIdle()
    private val rocking = ValueAnimator.ofFloat(0f, 1f).apply {
        duration = CursorIdle.PERIOD_MS
        repeatCount = ValueAnimator.INFINITE
        addUpdateListener { cursor.rotation = idle.angle(it.currentPlayTime) }
    }
    private val pulse = object : View(context) {
        private val pen = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
        override fun onDraw(canvas: Canvas) {
            pen.color = 0xFF071A19.toInt()
            pen.strokeWidth = 5.5f * d
            canvas.drawCircle(width / 2f, height / 2f, 27 * d, pen)
            pen.color = 0xFF64FFDA.toInt()
            pen.strokeWidth = 2.8f * d
            canvas.drawCircle(width / 2f, height / 2f, 27 * d, pen)
        }
    }.apply {
        alpha = 0f
    }
    // Short trails keep the flight legible on a busy screen, where a small cursor can be lost.
    private val trail = object : View(context) {
        private val dots = FloatArray(16) { -10_000f }
        private val count = 8
        private val pen = Paint(Paint.ANTI_ALIAS_FLAG)
        private var lastAt = 0L
        fun record(x: Float, y: Float) {
            for (i in count - 1 downTo 1) {
                dots[i * 2] = dots[(i - 1) * 2]
                dots[i * 2 + 1] = dots[(i - 1) * 2 + 1]
            }
            dots[0] = x
            dots[1] = y
            lastAt = System.currentTimeMillis()
            invalidate()
        }
        fun reset() {
            for (i in dots.indices) dots[i] = -10_000f
            invalidate()
        }
        override fun onDraw(canvas: Canvas) {
            val now = System.currentTimeMillis()
            var hasDot = false
            for (i in count - 1 downTo 0) {
                val x = dots[i * 2]
                val y = dots[i * 2 + 1]
                if (x < -9_999f) continue
                hasDot = true
                val alpha = ((1f - i / count.toFloat()) * 0.55f * 255).toInt().coerceIn(0, 255)
                pen.color = Color.argb(alpha, 22, 21, 34)
                canvas.drawCircle(x, y, (6 - i * 0.6f) * d, pen)
            }
            if (hasDot && now - lastAt > 450L) reset()
        }
    }

    init {
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        clipChildren = false // Let the greeting's shadow extend beyond the text view.
        // Touch coordinates and the parked cursor are measured from the left edge.
        layoutDirection = LAYOUT_DIRECTION_LTR
        addView(trail, MATCH_PARENT, MATCH_PARENT)
        addView(pulse, (62 * d).toInt(), (62 * d).toInt())
        addView(cursor, (44 * d).toInt(), (44 * d).toInt())
        cursor.pivotX = tipX
        cursor.pivotY = tipY
        targetChanged(false)
    }

    private fun prepareBubble() {
        if (greeting != null) return
        greeting = SkydiveAnnouncement(context, GREETING_MS, besideCursor = true).apply {
            // Keep the moving tip in front. A separate alpha layer would clip the soft shadow.
            translationZ = -1f
            forceHasOverlappingRendering(false)
        }
        addView(greeting, LayoutParams(WRAP_CONTENT, WRAP_CONTENT, Gravity.TOP or Gravity.START).apply {
            rightMargin = (12 * d).roundToInt()
        })
    }

    fun connecting() {
        prepareBubble()
        connecting = true
        greetingPending = true
        showIfReady()
    }

    fun greet() {
        if (greeting != null && !connecting) return
        prepareBubble()
        connecting = false
        greetingPending = true
        showIfReady()
    }

    fun finishConnecting() {
        connecting = false
        dismissGreeting()
        showIfReady()
    }

    fun dismissGreeting() {
        greetingPending = false
        greeting?.fadeOut()
    }

    /** Visual feedback pulse at the cursor's current location when a command is heard. */
    fun acknowledge() {
        showIfReady()
        val pos = destination ?: return
        val sx = if (pos.x + 41 * d > width) -1f else 1f
        val sy = if (pos.y + 41 * d > height) -1f else 1f
        applyPress(pos.x, pos.y, sx, sy, longPress = false)
    }

    fun targetChanged(available: Boolean) {
        // Only the press ring depends on a controllable window. The cursor keeps flying and keeps
        // rocking, so the user always sees where the assistant is looking.
        this.available = available
        if (!available) {
            pulse.animate().cancel()
            pulse.alpha = 0f
        }
        showIfReady()
    }

    private fun stopIdle() {
        moveAnimator?.cancel()
        rocking.cancel()
        cursor.rotation = 0f
        idle.reset()
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        post { showIfReady() }
    }

    override fun onDetachedFromWindow() {
        stopIdle()
        super.onDetachedFromWindow()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (oldw > 0 && oldh > 0) {
            moveAnimator?.cancel()
        cursor.animate().cancel()
            // Keep the cursor visible across a rotation so the next command still has a point
            // of reference; only its destination is invalid.
            destination = null
            parked = false
            if (connecting) greetingPending = true else dismissGreeting()
        }
        showIfReady()
    }

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        super.onLayout(changed, l, t, r, b)
        val bubble = greeting ?: return
        if (bubble.visibility == VISIBLE) {
            // Align the middle of the bubble with Joy's eyes, including wrapped text.
            val top = (cursor.translationY + 17 * d - bubble.height / 2f).roundToInt()
            bubble.offsetTopAndBottom(top - bubble.top)
        }
    }

    private fun showIfReady() {
        if (width == 0 || height == 0 || !isAttachedToWindow) return
        // Park the cursor visibly on screen right away before any command arrives.
        if (!parked || cursor.alpha == 0f) {
            val last = destination
            // Park Joy just left of center, one-third down the screen.
            val startX = width * .38f
            val startY = height / 3f - 17 * d + tipY
            parked = true
            move(last?.x ?: startX, last?.y ?: startY, false, 0)
        }
        if (!rocking.isStarted && ValueAnimator.areAnimatorsEnabled()) rocking.start()
        val bubble = greeting ?: return
        if (!greetingPending) return
        // onSizeChanged runs after measuring the children. Change the text outside that layout.
        if (isInLayout) {
            post { showIfReady() }
            return
        }
        val params = bubble.layoutParams as LayoutParams
        params.leftMargin = (cursor.translationX + cursor.width + 8 * d).roundToInt()
        val text = if (connecting) R.string.connecting else R.string.voice_greeting
        greetingPending = !bubble.show(context.getString(text), persistent = connecting)
    }

    /**
     * Fly to ([x], [y]) and optionally press there. These are real screen pixels, so the picture
     * and the injected gesture cannot drift apart.
     *
     * [travelMs] is how long the flight lasts; [press] fires after the flight lands so the pulse
     * and the touch read as one action.
     */
    fun point(x: Float, y: Float, press: Boolean = false, travelMs: Long = 140, longPress: Boolean = false) {
        dismissGreeting()
        // The pointer always draws what the agent asks for. It is a read-only overlay; hiding it
        // because a window is not "controllable" is what made the arrow seem dead.
        move(x, y, press, travelMs, longPress = longPress)
    }

    private fun move(x: Float, y: Float, press: Boolean, travelMs: Long, longPress: Boolean = false) {
        val clampedX = if (width > 0) x.coerceIn(0f, (width - 1).toFloat()) else x
        val clampedY = if (height > 0) y.coerceIn(0f, (height - 1).toFloat()) else y
        val moved = destination?.equals(clampedX, clampedY) != true
        if (moved) destination = PointF(clampedX, clampedY)
        if (width == 0 || height == 0) return
        parked = true
        if (!rocking.isStarted && ValueAnimator.areAnimatorsEnabled() && isAttachedToWindow) rocking.start()
        if (rocking.isStarted && (moved || press)) {
            idle.move(rocking.currentPlayTime, if (press) maxOf(travelMs, PRESS_MS) else travelMs)
        }
        val left = clampedX - tipX
        val top = clampedY - tipY
        val sx = if (clampedX + 41 * d > width) -1f else 1f
        val sy = if (clampedY + 41 * d > height) -1f else 1f
        // A move and its click often arrive before the same display frame. Scale independently
        // so the click never cancels the trip to the point.
        if (moved || cursor.alpha == 0f) {
            cursor.animate().cancel()
            cursor.scaleX = sx
            cursor.scaleY = sy
            cursor.alpha = 1f
            if (!rocking.isStarted && isAttachedToWindow) rocking.start()
            if (travelMs <= 0L) {
                cursor.translationX = left
                cursor.translationY = top
            } else {
                val startX = cursor.translationX + tipX
                val startY = cursor.translationY + tipY
                trail.reset()
                trail.record(startX, startY)
                trail.record((startX + clampedX) * 0.5f, (startY + clampedY) * 0.5f)
                trail.record(clampedX, clampedY)
                val targetX = left
                val targetY = top
                val startTx = cursor.translationX
                val startTy = cursor.translationY
                moveAnimator?.cancel()
                moveAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
                    duration = if (travelMs <= 0L) 0L else travelMs.coerceIn(120L, 160L)
                    interpolator = glide
                    addUpdateListener { va ->
                        val frac = va.animatedValue as Float
                        cursor.translationX = startTx + (targetX - startTx) * frac
                        cursor.translationY = startTy + (targetY - startTy) * frac
                    }
                    start()
                }
                postDelayed({ trail.reset() }, travelMs + 200L)
            }
        }
        if (!press) return
        // The press visuals are scheduled after the flight so the pulse never appears at the
        // old position while the cursor is still travelling.
        val fire = { applyPress(clampedX, clampedY, sx, sy, longPress) }
        if (travelMs > 0L && moved) postDelayed(fire, travelMs.coerceAtMost(PRESS_DELAY_MAX)) else fire()
    }

    private fun applyPress(x: Float, y: Float, sx: Float, sy: Float, longPress: Boolean) {
        pulse.animate().cancel()
        pulse.translationX = x - 31 * d
        pulse.translationY = y - 31 * d
        pulse.alpha = 1f
        pulse.scaleX = .25f
        pulse.scaleY = .25f
        // A long press holds the ring open for the duration of the contact instead of a tap flash.
        pulse.animate().scaleX(1f).scaleY(1f).alpha(0f)
            .setDuration(if (longPress) 550L else 280L).start()
        cursor.scaleX = sx * .82f
        cursor.scaleY = sy * .74f
        cursor.animate().scaleX(sx).scaleY(sy).setDuration(PRESS_MS)
            .setInterpolator(OvershootInterpolator(2f)).start()
    }

    private companion object {
        const val GREETING_MS = 3_000L
        const val PRESS_MS = 170L
        const val PRESS_DELAY_MAX = 450L
    }
}