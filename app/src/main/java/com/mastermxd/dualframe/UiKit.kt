package com.mastermxd.dualframe

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.animation.DecelerateInterpolator
import android.view.animation.OvershootInterpolator
import android.widget.FrameLayout
import android.widget.ImageView
import kotlin.math.abs

/**
 * DualFrame design system (2.1): near-black, warm gold, frosted-glass
 * surfaces faked with translucent gradients + hairline borders (no live
 * blur over the preview, so recording frame rate is untouched).
 */
object Df {
    val INK = Color.rgb(10, 10, 12)                 // #0A0A0C
    val GOLD = Color.rgb(201, 164, 92)              // #C9A45C
    val GOLD_BRIGHT = Color.rgb(226, 194, 130)
    val WHITE = Color.WHITE
    val WHITE_70 = Color.argb(179, 255, 255, 255)
    val WHITE_45 = Color.argb(115, 255, 255, 255)
    val WHITE_25 = Color.argb(64, 255, 255, 255)
    val RED = Color.rgb(255, 59, 48)                // REC only
    val GLASS_TOP = Color.argb(88, 38, 38, 44)
    val GLASS_BOTTOM = Color.argb(104, 16, 16, 20)
    val GLASS_BORDER = Color.argb(46, 255, 255, 255)
    val SHEET_TOP = Color.argb(246, 30, 30, 36)
    val SHEET_BOTTOM = Color.argb(250, 14, 14, 18)

    fun dp(ctx: Context, v: Float): Float = v * ctx.resources.displayMetrics.density
    fun dpi(ctx: Context, v: Float): Int = dp(ctx, v).toInt()

    /** Clean sans hierarchy: medium for labels, regular for body. */
    fun font(weight: Int): Typeface = Typeface.create("sans-serif", weight)
    val MEDIUM: Typeface get() = font(Typeface.BOLD).let {
        // sans-serif-medium where available, graceful fallback otherwise.
        try { Typeface.create("sans-serif-medium", Typeface.NORMAL) } catch (_: Exception) { it }
    }
    val LIGHT: Typeface get() =
        try { Typeface.create("sans-serif-light", Typeface.NORMAL) }
        catch (_: Exception) { Typeface.SANS_SERIF }
}

/** Frosted-glass rounded surface: vertical gradient, hairline border, top sheen. */
class GlassDrawable(
    private val radiusDp: Float,
    private val top: Int = Df.GLASS_TOP,
    private val bottom: Int = Df.GLASS_BOTTOM,
    private val border: Int = Df.GLASS_BORDER,
    private val borderDp: Float = 1f
) : Drawable() {
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val sheen = Paint(Paint.ANTI_ALIAS_FLAG)
    private var cachedH = -1

    override fun draw(canvas: Canvas) {
        val b = bounds
        val density = canvas.density.takeIf { it > 0 }?.toFloat()
            ?: (b.width() / 360f).coerceAtLeast(1f)
        val r = radiusDp * density
        val rect = RectF(b.left + 0.5f, b.top + 0.5f, b.right - 0.5f, b.bottom - 0.5f)
        if (cachedH != b.height()) {
            cachedH = b.height()
            fill.shader = LinearGradient(
                0f, b.top.toFloat(), 0f, b.bottom.toFloat(), top, bottom, Shader.TileMode.CLAMP
            )
            sheen.shader = LinearGradient(
                0f, b.top.toFloat(), 0f, b.top + b.height() * 0.45f,
                Color.argb(26, 255, 255, 255), Color.argb(0, 255, 255, 255),
                Shader.TileMode.CLAMP
            )
        }
        canvas.drawRoundRect(rect, r, r, fill)
        canvas.drawRoundRect(rect, r, r, sheen)
        stroke.color = border
        stroke.strokeWidth = borderDp * density
        val inset = stroke.strokeWidth / 2f
        canvas.drawRoundRect(
            RectF(rect.left + inset, rect.top + inset, rect.right - inset, rect.bottom - inset),
            r, r, stroke
        )
    }

    override fun setAlpha(alpha: Int) { fill.alpha = alpha; stroke.alpha = alpha }
    override fun setColorFilter(cf: android.graphics.ColorFilter?) { fill.colorFilter = cf }
    @Deprecated("Deprecated in Java")
    override fun getOpacity(): Int = android.graphics.PixelFormat.TRANSLUCENT
}

/** Soft drop shadow + glass, for floating panels. */
fun View.glassElevation(ctx: Context, radiusDp: Float) {
    elevation = Df.dp(ctx, 14f)
    outlineProvider = object : android.view.ViewOutlineProvider() {
        override fun getOutline(view: View, outline: android.graphics.Outline) {
            outline.setRoundRect(0, 0, view.width, view.height, Df.dp(ctx, radiusDp))
        }
    }
}

/** Press feedback: gentle scale-down + haptic tick, flagship style. */
fun View.pressable(haptic: Int = HapticFeedbackConstants.KEYBOARD_TAP) {
    setOnTouchListener { v, e ->
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                v.animate().scaleX(0.92f).scaleY(0.92f).setDuration(90)
                    .setInterpolator(DecelerateInterpolator()).start()
                v.performHapticFeedback(haptic)
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                v.animate().scaleX(1f).scaleY(1f).setDuration(180)
                    .setInterpolator(OvershootInterpolator(2.2f)).start()
            }
        }
        false // let click handling proceed
    }
}

/** Circular glass icon button with an active (gold) state. */
class GlassIconButton(ctx: Context, iconRes: Int, private val sizeDp: Float = 44f) : FrameLayout(ctx) {
    private val image = ImageView(ctx)
    var active: Boolean = false
        set(value) {
            field = value
            image.setColorFilter(if (value) Df.GOLD_BRIGHT else Df.WHITE)
            background = GlassDrawable(
                sizeDp / 2f,
                top = if (value) Color.argb(110, 92, 74, 40) else Df.GLASS_TOP,
                bottom = if (value) Color.argb(130, 52, 42, 22) else Df.GLASS_BOTTOM,
                border = if (value) Color.argb(140, 201, 164, 92) else Df.GLASS_BORDER
            )
        }

    init {
        background = GlassDrawable(sizeDp / 2f)
        val pad = Df.dpi(ctx, sizeDp * 0.27f)
        image.setPadding(pad, pad, pad, pad)
        image.setImageResource(iconRes)
        image.setColorFilter(Df.WHITE)
        addView(image, LayoutParams(-1, -1))
        isClickable = true
        pressable()
    }

    fun setIcon(res: Int) = image.setImageResource(res)
}

/**
 * Segmented control with a sliding indicator (Apple-style).
 * Indicator is white on dark glass; selected label turns near-black.
 */
class SegmentedControl(
    ctx: Context,
    private val labels: List<String>,
    initial: Int,
    private val goldIndicator: Boolean = false,
    private val onSelect: (Int) -> Unit
) : View(ctx) {
    var selected: Int = initial
        private set
    private var indicatorPos: Float = initial.toFloat()
    private var animator: ValueAnimator? = null
    private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val indPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        typeface = Df.MEDIUM
    }
    private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE; color = Df.GLASS_BORDER
    }

    init {
        isClickable = true
        contentDescription = labels.joinToString(" / ")
    }

    fun setSelected(index: Int, animate: Boolean = true) {
        if (index == selected && animate) { /* still settle */ }
        selected = index
        animator?.cancel()
        if (!animate) {
            indicatorPos = index.toFloat(); invalidate(); return
        }
        animator = ValueAnimator.ofFloat(indicatorPos, index.toFloat()).apply {
            duration = 320
            interpolator = OvershootInterpolator(1.1f)
            addUpdateListener { indicatorPos = it.animatedValue as Float; invalidate() }
            start()
        }
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (event.actionMasked == MotionEvent.ACTION_UP) {
            val segW = width.toFloat() / labels.size
            val idx = (event.x / segW).toInt().coerceIn(0, labels.size - 1)
            performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
            if (idx != selected) {
                setSelected(idx)
                onSelect(idx)
            }
            performClick()
            return true
        }
        return true
    }

    override fun performClick(): Boolean = super.performClick()

    override fun onDraw(canvas: Canvas) {
        val d = resources.displayMetrics.density
        val r = height / 2f
        val rect = RectF(0.5f, 0.5f, width - 0.5f, height - 0.5f)
        trackPaint.shader = LinearGradient(
            0f, 0f, 0f, height.toFloat(),
            Color.argb(120, 40, 40, 46), Color.argb(140, 18, 18, 22), Shader.TileMode.CLAMP
        )
        canvas.drawRoundRect(rect, r, r, trackPaint)
        borderPaint.strokeWidth = d
        canvas.drawRoundRect(rect, r, r, borderPaint)

        val segW = width.toFloat() / labels.size
        val inset = 3f * d
        val ix = indicatorPos * segW
        indPaint.shader = LinearGradient(
            0f, inset, 0f, height - inset,
            if (goldIndicator) Df.GOLD_BRIGHT else Color.WHITE,
            if (goldIndicator) Df.GOLD else Color.rgb(232, 232, 236),
            Shader.TileMode.CLAMP
        )
        canvas.drawRoundRect(
            RectF(ix + inset, inset, ix + segW - inset, height - inset),
            r - inset, r - inset, indPaint
        )

        textPaint.textSize = 12.5f * d
        textPaint.letterSpacing = 0.08f
        val baseline = height / 2f - (textPaint.descent() + textPaint.ascent()) / 2f
        labels.forEachIndexed { i, label ->
            val closeness = 1f - abs(indicatorPos - i).coerceIn(0f, 1f)
            textPaint.color = blend(
                Df.WHITE_70, if (goldIndicator) Df.INK else Df.INK, closeness
            )
            canvas.drawText(label, segW * i + segW / 2f, baseline, textPaint)
        }
    }

    private fun blend(from: Int, to: Int, t: Float): Int {
        fun ch(shift: Int): Int {
            val a = (from shr shift) and 0xFF
            val b = (to shr shift) and 0xFF
            return (a + (b - a) * t).toInt().coerceIn(0, 255)
        }
        return Color.argb(ch(24), ch(16), ch(8), ch(0))
    }
}

/**
 * The record button: white ring, red centre that morphs circle → rounded
 * square while recording (with a soft pulse), hollow white in photo mode.
 */
class RecordButton(ctx: Context) : View(ctx) {
    enum class State { VIDEO_IDLE, RECORDING, PAUSED, PHOTO }
    var state: State = State.VIDEO_IDLE
        set(value) {
            val was = field
            field = value
            val target = if (value == State.RECORDING || value == State.PAUSED) 1f else 0f
            if (was != value) {
                ValueAnimator.ofFloat(morph, target).apply {
                    duration = 340
                    interpolator = OvershootInterpolator(1.4f)
                    addUpdateListener { morph = it.animatedValue as Float; invalidate() }
                    start()
                }
            }
            if (value == State.RECORDING) startPulse() else stopPulse()
            invalidate()
        }
    private var morph = 0f
    private var pulse = 0f
    private var pulsing = false
    private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE; color = Color.WHITE
    }
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val pulsePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }

    init { isClickable = true; pressable(HapticFeedbackConstants.LONG_PRESS) }

    private fun startPulse() {
        if (pulsing) return
        pulsing = true
        ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 1600
            repeatCount = ValueAnimator.INFINITE
            addUpdateListener {
                if (!pulsing) { cancel(); return@addUpdateListener }
                pulse = it.animatedValue as Float; invalidate()
            }
            start()
        }
    }
    private fun stopPulse() { pulsing = false; pulse = 0f }

    override fun onDraw(canvas: Canvas) {
        val d = resources.displayMetrics.density
        val cx = width / 2f; val cy = height / 2f
        val outerR = minOf(width, height) / 2f - 2f * d
        // Pulse halo while recording.
        if (state == State.RECORDING) {
            pulsePaint.color = Color.argb((70 * (1f - pulse)).toInt(), 255, 59, 48)
            pulsePaint.strokeWidth = 2f * d
            canvas.drawCircle(cx, cy, outerR + pulse * 9f * d, pulsePaint)
        }
        // Glass disc behind the ring.
        fillPaint.shader = LinearGradient(
            0f, cy - outerR, 0f, cy + outerR,
            Color.argb(70, 50, 50, 58), Color.argb(90, 14, 14, 18), Shader.TileMode.CLAMP
        )
        canvas.drawCircle(cx, cy, outerR, fillPaint)
        ringPaint.strokeWidth = 3.5f * d
        canvas.drawCircle(cx, cy, outerR - ringPaint.strokeWidth / 2f, ringPaint)

        when (state) {
            State.PHOTO -> {
                fillPaint.shader = null
                fillPaint.color = Color.WHITE
                canvas.drawCircle(cx, cy, outerR * 0.78f, fillPaint)
                fillPaint.color = Df.INK
                canvas.drawCircle(cx, cy, outerR * 0.30f, fillPaint)
                fillPaint.color = Df.GOLD
                canvas.drawCircle(cx, cy, outerR * 0.13f, fillPaint)
            }
            else -> {
                fillPaint.shader = LinearGradient(
                    0f, cy - outerR, 0f, cy + outerR,
                    Color.rgb(255, 92, 82), Df.RED, Shader.TileMode.CLAMP
                )
                val idleR = outerR * 0.74f
                val recHalf = outerR * 0.36f
                val half = idleR + (recHalf - idleR) * morph
                val corner = half * (1f - morph) + 7f * d * morph
                canvas.drawRoundRect(
                    RectF(cx - half, cy - half, cx + half, cy + half),
                    corner, corner, fillPaint
                )
                if (state == State.PAUSED) {
                    // Two pause bars knocked out of the red square.
                    fillPaint.shader = null
                    fillPaint.color = Color.WHITE
                    val bw = 4.5f * d; val bh = half * 1.05f
                    canvas.drawRoundRect(
                        RectF(cx - bw - 3.5f * d, cy - bh / 2, cx - 3.5f * d, cy + bh / 2),
                        bw / 2, bw / 2, fillPaint
                    )
                    canvas.drawRoundRect(
                        RectF(cx + 3.5f * d, cy - bh / 2, cx + bw + 3.5f * d, cy + bh / 2),
                        bw / 2, bw / 2, fillPaint
                    )
                }
            }
        }
    }
}

/** Custom gold slider — no stock SeekBar anywhere near it. */
class GlassSlider(
    ctx: Context,
    private val minV: Float,
    private val maxV: Float,
    initial: Float,
    private val onChange: (Float) -> Unit
) : View(ctx) {
    var value: Float = initial.coerceIn(minV, maxV)
        set(v) { field = v.coerceIn(minV, maxV); invalidate() }
    private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        strokeCap = Paint.Cap.ROUND
    }
    private val thumbPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private var dragging = false

    init { isClickable = true }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        val d = resources.displayMetrics.density
        val pad = 14f * d
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_MOVE -> {
                dragging = true
                parent?.requestDisallowInterceptTouchEvent(true)
                val frac = ((event.x - pad) / (width - 2 * pad)).coerceIn(0f, 1f)
                value = minV + frac * (maxV - minV)
                onChange(value)
                invalidate()
                return true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                dragging = false
                parent?.requestDisallowInterceptTouchEvent(false)
                performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                performClick(); invalidate()
                return true
            }
        }
        return true
    }

    override fun performClick(): Boolean = super.performClick()

    override fun onDraw(canvas: Canvas) {
        val d = resources.displayMetrics.density
        val pad = 14f * d
        val cy = height / 2f
        val frac = (value - minV) / (maxV - minV)
        val x = pad + frac * (width - 2 * pad)
        trackPaint.strokeWidth = 4f * d
        trackPaint.color = Color.argb(56, 255, 255, 255)
        canvas.drawLine(pad, cy, width - pad, cy, trackPaint)
        trackPaint.shader = LinearGradient(
            pad, 0f, width - pad, 0f, Df.GOLD, Df.GOLD_BRIGHT, Shader.TileMode.CLAMP
        )
        canvas.drawLine(pad, cy, x, cy, trackPaint)
        trackPaint.shader = null
        val thumbR = (if (dragging) 13f else 11f) * d
        thumbPaint.color = Color.argb(60, 0, 0, 0)
        canvas.drawCircle(x, cy + 2f * d, thumbR, thumbPaint)
        thumbPaint.shader = LinearGradient(
            0f, cy - thumbR, 0f, cy + thumbR,
            Color.WHITE, Color.rgb(226, 226, 232), Shader.TileMode.CLAMP
        )
        canvas.drawCircle(x, cy, thumbR, thumbPaint)
        thumbPaint.shader = null
        thumbPaint.color = Df.GOLD
        canvas.drawCircle(x, cy, 3.5f * d, thumbPaint)
    }
}

/** iOS-style toggle, gold when on. */
class GlassToggle(ctx: Context, initial: Boolean, private val onChange: (Boolean) -> Unit) : View(ctx) {
    var checked: Boolean = initial
        private set
    private var pos: Float = if (initial) 1f else 0f
    private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val knobPaint = Paint(Paint.ANTI_ALIAS_FLAG)

    init {
        isClickable = true
        setOnClickListener {
            setChecked(!checked, animate = true)
            performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
            onChange(checked)
        }
    }

    fun setChecked(v: Boolean, animate: Boolean) {
        checked = v
        val target = if (v) 1f else 0f
        if (!animate) { pos = target; invalidate(); return }
        ValueAnimator.ofFloat(pos, target).apply {
            duration = 280
            interpolator = OvershootInterpolator(1.6f)
            addUpdateListener { pos = it.animatedValue as Float; invalidate() }
            start()
        }
    }

    override fun onDraw(canvas: Canvas) {
        val d = resources.displayMetrics.density
        val r = height / 2f
        trackPaint.color = blendColor(Color.argb(70, 255, 255, 255), Df.GOLD, pos)
        canvas.drawRoundRect(RectF(0f, 0f, width.toFloat(), height.toFloat()), r, r, trackPaint)
        val knobR = r - 2.5f * d
        val cx = r + pos * (width - 2 * r)
        knobPaint.color = Color.argb(70, 0, 0, 0)
        canvas.drawCircle(cx, r + 1.5f * d, knobR, knobPaint)
        knobPaint.shader = LinearGradient(
            0f, r - knobR, 0f, r + knobR,
            Color.WHITE, Color.rgb(228, 228, 234), Shader.TileMode.CLAMP
        )
        canvas.drawCircle(cx, r, knobR, knobPaint)
        knobPaint.shader = null
    }

    private fun blendColor(from: Int, to: Int, t: Float): Int {
        fun ch(shift: Int): Int {
            val a = (from shr shift) and 0xFF
            val b = (to shr shift) and 0xFF
            return (a + (b - a) * t).toInt().coerceIn(0, 255)
        }
        return Color.argb(ch(24), ch(16), ch(8), ch(0))
    }
}

/** The DualFrame mark: overlapping vertical (gold) + horizontal (white) frames. */
class LogoMarkView(ctx: Context) : View(ctx) {
    private val goldPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE; color = Df.GOLD; strokeCap = Paint.Cap.ROUND
    }
    private val whitePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE; color = Color.WHITE; strokeCap = Paint.Cap.ROUND
    }

    override fun onDraw(canvas: Canvas) {
        val s = minOf(width, height).toFloat()
        val cx = width / 2f; val cy = height / 2f
        goldPaint.strokeWidth = s * 0.045f
        whitePaint.strokeWidth = s * 0.045f
        val vW = s * 0.42f; val vH = s * 0.74f
        val hW = s * 0.74f; val hH = s * 0.42f
        val r = s * 0.07f
        canvas.drawRoundRect(RectF(cx - hW / 2, cy - hH / 2, cx + hW / 2, cy + hH / 2), r, r, whitePaint)
        canvas.drawRoundRect(RectF(cx - vW / 2, cy - vH / 2, cx + vW / 2, cy + vH / 2), r, r, goldPaint)
    }
}

/** Small-caps micro label, the modern-website eyebrow style. */
fun microLabel(ctx: Context, text: String, color: Int = Df.WHITE_45): android.widget.TextView =
    android.widget.TextView(ctx).apply {
        this.text = text
        setTextColor(color)
        textSize = 10.5f
        typeface = Df.MEDIUM
        letterSpacing = 0.22f
        gravity = Gravity.START
    }
