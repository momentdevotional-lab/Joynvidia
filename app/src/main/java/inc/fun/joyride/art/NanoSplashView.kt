package inc.`fun`.joyride.art

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.content.Context
import android.graphics.*
import android.view.HapticFeedbackConstants
import android.view.View
import android.view.animation.LinearInterpolator
import inc.`fun`.joyride.R
import kotlin.math.*

/**
 * 120fps native Canvas "Fantasy Nature" opening animation (~950ms total) for Nano.
 * Zero external dependencies. Inspired by an enchanted bioluminescent forest at twilight.
 */
internal class NanoSplashView(
    context: Context,
    private val onFinished: () -> Unit
) : View(context) {

    private data class Firefly(
        val angle: Float,
        val startRadiusFactor: Float,
        val speed: Float,
        val sizeDp: Float,
        val color: Int,
        val phase: Float,
        val riseSpeed: Float
    )

    private val density = resources.displayMetrics.density
    private val tealTop = 0xFF071A19.toInt()
    private val mossMid = 0xFF0B241E.toInt()
    private val mistCenter = 0xFF13382C.toInt()
    private val gold = 0xFFFFD166.toInt()
    private val mint = 0xFF64FFDA.toInt()
    private val lavender = 0xFFC77DFF.toInt()
    private val ivory = 0xFFF8F9FA.toInt()

    private val fireflies = List(22) { i ->
        val angle = (i * 2.39996f) % (2f * PI.toFloat()) // golden-angle distribution
        val color = when (i % 3) {
            0 -> gold
            1 -> mint
            else -> lavender
        }
        Firefly(
            angle = angle,
            startRadiusFactor = 0.28f + (i % 7) * 0.085f,
            speed = 0.7f + (i % 5) * 0.14f,
            sizeDp = 1.8f + (i % 4) * 0.75f,
            color = color,
            phase = i * 0.65f,
            riseSpeed = 28f + (i % 6) * 9f
        )
    }

    private val bgPaint = Paint()
    private val rayPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val glowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val motePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = ivory
        textAlign = Paint.Align.CENTER
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        letterSpacing = 0.22f
    }

    private val iconBitmap: Bitmap? = runCatching {
        BitmapFactory.decodeResource(resources, R.drawable.nano_icon)
    }.getOrNull()

    private val clipPath = Path()
    private val iconRect = RectF()
    private val rayPath = Path()

    private var elapsedMs = 0f
    private var hapticFired = false
    private var finished = false
    private var animator: ValueAnimator? = null

    init {
        isClickable = true
        contentDescription = "Nano"
        setOnClickListener { completeOnce() }
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        startAnimation()
    }

    override fun onDetachedFromWindow() {
        animator?.cancel()
        animator = null
        super.onDetachedFromWindow()
    }

    private fun startAnimation() {
        if (animator != null) return
        if (!ValueAnimator.areAnimatorsEnabled()) {
            post { completeOnce() }
            return
        }
        animator = ValueAnimator.ofFloat(0f, TOTAL_DURATION_MS).apply {
            duration = TOTAL_DURATION_MS.toLong()
            interpolator = LinearInterpolator()
            addUpdateListener { va ->
                elapsedMs = va.animatedValue as Float
                if (!hapticFired && elapsedMs >= LOCK_MS) {
                    hapticFired = true
                    performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                }
                invalidate()
            }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) {
                    completeOnce()
                }
            })
            start()
        }
    }

    private fun completeOnce() {
        if (finished) return
        finished = true
        animator?.cancel()
        animator = null
        onFinished()
    }

    /** Organic underdamped spring response with dampingRatio = 0.65f. */
    private fun springScale(tSec: Float): Float {
        if (tSec <= 0f) return 0f
        val omegaN = 18.0
        val zeta = 0.65
        val root = sqrt(1.0 - zeta * zeta)
        val omegaD = omegaN * root
        val decay = exp(-zeta * omegaN * tSec)
        val osc = cos(omegaD * tSec) + (zeta / root) * sin(omegaD * tSec)
        return (1.0 - decay * osc).toFloat()
    }

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        val cx = w * 0.5f
        val cy = h * 0.46f
        val maxR = hypot(cx, cy)

        // Seamless dissolve fade during final 180ms
        val exitAlpha = if (elapsedMs > EXIT_START_MS) {
            (1f - (elapsedMs - EXIT_START_MS) / (TOTAL_DURATION_MS - EXIT_START_MS)).coerceIn(0f, 1f)
        } else 1f
        alpha = exitAlpha

        // Enchanted Twilight Backdrop: deep canopy teal -> midnight moss -> golden-emerald mist
        bgPaint.shader = LinearGradient(
            0f, 0f, 0f, h,
            intArrayOf(tealTop, mossMid, mistCenter, mossMid),
            floatArrayOf(0f, 0.36f, 0.55f, 1f),
            Shader.TileMode.CLAMP
        )
        canvas.drawRect(0f, 0f, w, h, bgPaint)

        // Phase 1 (0ms -> 450ms): Diagonal volumetric golden-emerald sunbeams
        val rayIn = (elapsedMs / 320f).coerceIn(0f, 1f)
        val rayOut = if (elapsedMs > 560f) (1f - (elapsedMs - 560f) / 390f).coerceIn(0f, 1f) else 1f
        val rayAlpha = rayIn * rayOut
        if (rayAlpha > 0.01f) {
            drawRay(canvas, w, h, -0.05f, 0.24f, mint, (rayAlpha * 34).toInt())
            drawRay(canvas, w, h, 0.22f, 0.52f, gold, (rayAlpha * 28).toInt())
            drawRay(canvas, w, h, 0.48f, 0.72f, mint, (rayAlpha * 20).toInt())
        }

        // Phase 1 & 2: 22 bioluminescent fireflies drifting upward & swirling inward
        val tSec = elapsedMs / 1000f
        val swirlIn = (elapsedMs / 750f).coerceIn(0f, 1f)
        for (f in fireflies) {
            val ang = f.angle + tSec * f.speed * 0.85f
            val r = maxR * f.startRadiusFactor * (1f - 0.55f * swirlIn)
            val fx = cx + cos(ang) * r
            val fy = cy + sin(ang) * r * 0.78f - tSec * f.riseSpeed * density * 0.45f
            val twinkle = 0.55f + 0.45f * sin(tSec * 9f + f.phase)
            val fadeIn = (elapsedMs / 240f).coerceIn(0f, 1f)
            val fadeOut = if (elapsedMs > 700f) (1f - (elapsedMs - 700f) / 250f).coerceIn(0f, 1f) else 1f
            val a = (twinkle * fadeIn * fadeOut * 235f).toInt().coerceIn(0, 255)
            val radius = f.sizeDp * density

            motePaint.shader = RadialGradient(
                fx, fy, radius * 3.4f,
                intArrayOf(
                    Color.argb(a, Color.red(f.color), Color.green(f.color), Color.blue(f.color)),
                    Color.argb((a * 0.35f).toInt(), Color.red(f.color), Color.green(f.color), Color.blue(f.color)),
                    Color.TRANSPARENT
                ),
                floatArrayOf(0f, 0.45f, 1f),
                Shader.TileMode.CLAMP
            )
            canvas.drawCircle(fx, fy, radius * 3.4f, motePaint)
        }

        // Phase 2 (200ms -> 650ms): Dewdrop & Leaf Emblem Reveal
        if (elapsedMs >= 200f) {
            val p2 = ((elapsedMs - 200f) / 450f).coerceIn(0f, 1f)
            val spring = springScale((elapsedMs - 200f) / 1000f)
            val emblemAlpha = (p2 * 2.1f).coerceIn(0f, 1f)
            val emblemSize = 114f * density
            val scale = 0.75f + 0.25f * spring

            // Soft golden-green bloom ripple behind the emblem
            val bloomR = emblemSize * (0.85f + p2 * 0.95f)
            val bloomA = ((1f - p2 * 0.6f) * emblemAlpha * 115f).toInt().coerceIn(0, 255)
            glowPaint.shader = RadialGradient(
                cx, cy, bloomR,
                intArrayOf(
                    Color.argb(bloomA, 0xFF, 0xD1, 0x66),
                    Color.argb((bloomA * 0.75f).toInt(), 0x64, 0xFF, 0xDA),
                    Color.TRANSPARENT
                ),
                floatArrayOf(0f, 0.5f, 1f),
                Shader.TileMode.CLAMP
            )
            canvas.drawCircle(cx, cy, bloomR, glowPaint)

            // Expanding delicate ring of glowing dew/light particles
            val dewR = emblemSize * (0.62f + p2 * 0.42f)
            val dewFade = (1f - p2 * 0.55f) * emblemAlpha
            ringPaint.strokeWidth = 1.2f * density
            ringPaint.color = Color.argb((dewFade * 110).toInt(), 0x64, 0xFF, 0xDA)
            canvas.drawCircle(cx, cy, dewR, ringPaint)

            val dewCount = 12
            motePaint.shader = null
            for (k in 0 until dewCount) {
                val a = (k * (2f * PI.toFloat() / dewCount)) + p2 * 0.45f
                val dx = cx + cos(a) * dewR
                val dy = cy + sin(a) * dewR
                val dotColor = if (k % 2 == 0) gold else mint
                motePaint.color = Color.argb(
                    (dewFade * 215).toInt().coerceIn(0, 255),
                    Color.red(dotColor), Color.green(dotColor), Color.blue(dotColor)
                )
                canvas.drawCircle(dx, dy, (1.8f + (1f - p2) * 1.1f) * density, motePaint)
            }

            // Nano emblem with organic spring scale
            canvas.save()
            canvas.translate(cx, cy)
            canvas.scale(scale, scale)
            val half = emblemSize * 0.5f
            iconRect.set(-half, -half, half, half)
            clipPath.reset()
            clipPath.addRoundRect(iconRect, 26f * density, 26f * density, Path.Direction.CW)
            canvas.clipPath(clipPath)
            if (iconBitmap != null) {
                val bmpPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG).apply {
                    alpha = (emblemAlpha * 255).toInt()
                }
                canvas.drawBitmap(iconBitmap, null, iconRect, bmpPaint)
            }
            canvas.restore()
        }

        // Phase 3 (600ms -> 950ms): Warm ivory "NANO" wordmark with soft emerald-gold outer glow
        if (elapsedMs >= 600f) {
            val p3 = ((elapsedMs - 600f) / 220f).coerceIn(0f, 1f)
            val ease = 1f - (1f - p3).pow(3f)
            textPaint.textSize = 21f * density
            textPaint.color = Color.argb((ease * 255).toInt(), 0xF8, 0xF9, 0xFA)
            textPaint.setShadowLayer(
                12f * density, 0f, 0f,
                Color.argb((ease * 155).toInt(), 0x64, 0xFF, 0xDA)
            )
            val textY = cy + 96f * density + (1f - ease) * 12f * density
            canvas.drawText("NANO", cx, textY, textPaint)
            textPaint.clearShadowLayer()
        }
    }

    private fun drawRay(canvas: Canvas, w: Float, h: Float, startFrac: Float, endFrac: Float, color: Int, alpha: Int) {
        rayPath.reset()
        rayPath.moveTo(w * startFrac, 0f)
        rayPath.lineTo(w * endFrac, 0f)
        rayPath.lineTo(w * (endFrac + 0.36f), h)
        rayPath.lineTo(w * (startFrac + 0.36f), h)
        rayPath.close()
        rayPaint.shader = LinearGradient(
            w * startFrac, 0f, w * (endFrac + 0.36f), h * 0.85f,
            intArrayOf(
                Color.argb(alpha, Color.red(color), Color.green(color), Color.blue(color)),
                Color.argb((alpha * 0.35f).toInt(), Color.red(color), Color.green(color), Color.blue(color)),
                Color.TRANSPARENT
            ),
            floatArrayOf(0f, 0.45f, 1f),
            Shader.TileMode.CLAMP
        )
        canvas.drawPath(rayPath, rayPaint)
    }

    private companion object {
        const val TOTAL_DURATION_MS = 950f
        const val LOCK_MS = 560f
        const val EXIT_START_MS = 770f
    }
}
