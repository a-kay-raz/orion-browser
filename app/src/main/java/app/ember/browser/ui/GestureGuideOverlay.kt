package app.ember.browser.ui

import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.View
import android.view.animation.LinearInterpolator
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import app.ember.browser.GestureAnchor
import app.ember.browser.GestureAnim
import app.ember.browser.GestureStep
import kotlin.math.PI
import kotlin.math.sin

/**
 * Lightweight, zero-asset versioned gesture guide overlay sitting above [Island].
 * Uses a hardware-accelerated EVEN_ODD spotlight cutout + single looping ValueAnimator
 * thumb dot/trail over the real pill coordinates.
 */
@SuppressLint("ViewConstructor", "SetTextI18n")
class GestureGuideOverlay(ctx: Context) : FrameLayout(ctx) {

    var showing = false; private set

    private var steps: List<GestureStep> = emptyList()
    private var idx = 0
    private var isUpgradeHint = false
    private var anchorProvider: ((GestureAnchor, Rect) -> Boolean)? = null
    private var onFinished: ((seenIds: List<String>, skipped: Boolean) -> Unit)? = null

    private val anchorRect = Rect()
    private val localSpot = RectF()
    private val selfLoc = IntArray(2)
    private var animPhase = 0f
    private var animator: ValueAnimator? = null

    private val scrimView = SpotlightCanvas(ctx)
    private val card = LinearLayout(ctx)
    private val badgeText = Kit.text(ctx, "", 10.5f, Color.WHITE, Kit.FUNKY)
    private val counterText = Kit.text(ctx, "", 11.5f, Color.WHITE, Kit.BOLD)
    private val titleText = Kit.text(ctx, "", 17f, Color.WHITE, Kit.FUNKY, lines = 2)
    private val descText = Kit.text(ctx, "", 13.5f, Color.WHITE, Kit.REGULAR, lines = 3)
    private val dotsRow = LinearLayout(ctx)
    private val skipBtn = Kit.text(ctx, "Skip", 13f, Color.WHITE, Kit.BOLD)
    private val nextBtn = Kit.text(ctx, "Next", 13f, Color.WHITE, Kit.BOLD)

    private val layoutWatcher = OnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
        if (showing) post { if (showing) reposition() }
    }

    init {
        visibility = GONE
        isClickable = true
        isFocusable = true
        addView(scrimView, LayoutParams(-1, -1))
        buildCard()
        addView(card, LayoutParams(-1, -2, Gravity.TOP).apply {
            marginStart = ctx.dp(16f).toInt()
            marginEnd = ctx.dp(16f).toInt()
        })
        addOnLayoutChangeListener(layoutWatcher)
    }

    private fun buildCard() {
        card.orientation = LinearLayout.VERTICAL
        card.elevation = context.dp(16f)
        card.setPadding(
            context.dp(18f).toInt(),
            context.dp(16f).toInt(),
            context.dp(18f).toInt(),
            context.dp(14f).toInt(),
        )
        card.setOnClickListener {
            Haptics.tap(it)
            advance()
        }

        val topRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        badgeText.apply {
            letterSpacing = 0.08f
            setPadding(context.dp(9f).toInt(), context.dp(3f).toInt(), context.dp(9f).toInt(), context.dp(3f).toInt())
        }
        topRow.addView(badgeText)
        topRow.addView(View(context), LinearLayout.LayoutParams(0, 1, 1f))
        topRow.addView(counterText)
        card.addView(topRow)

        card.addView(titleText, LinearLayout.LayoutParams(-1, -2).apply {
            topMargin = context.dp(12f).toInt()
        })
        descText.setLineSpacing(context.dp(2f), 1f)
        card.addView(descText, LinearLayout.LayoutParams(-1, -2).apply {
            topMargin = context.dp(5f).toInt()
        })

        val footer = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        dotsRow.orientation = LinearLayout.HORIZONTAL
        dotsRow.gravity = Gravity.CENTER_VERTICAL
        footer.addView(dotsRow, LinearLayout.LayoutParams(0, -2, 1f))

        skipBtn.apply {
            gravity = Gravity.CENTER
            setPadding(context.dp(12f).toInt(), context.dp(8f).toInt(), context.dp(12f).toInt(), context.dp(8f).toInt())
            Kit.pressable(this)
            setOnClickListener {
                Haptics.tap(it)
                skip()
            }
        }
        footer.addView(skipBtn, LinearLayout.LayoutParams(-2, -2).apply {
            marginEnd = context.dp(6f).toInt()
        })

        nextBtn.apply {
            gravity = Gravity.CENTER
            setPadding(context.dp(16f).toInt(), context.dp(8f).toInt(), context.dp(16f).toInt(), context.dp(8f).toInt())
            Kit.pressable(this)
            setOnClickListener {
                Haptics.tap(it)
                advance()
            }
        }
        footer.addView(nextBtn, LinearLayout.LayoutParams(-2, -2))

        card.addView(footer, LinearLayout.LayoutParams(-1, -2).apply {
            topMargin = context.dp(14f).toInt()
        })
    }

    fun show(
        steps: List<GestureStep>,
        isUpgradeHint: Boolean,
        anchorProvider: (GestureAnchor, Rect) -> Boolean,
        onFinished: (seenIds: List<String>, skipped: Boolean) -> Unit,
    ) {
        if (steps.isEmpty()) return
        this.steps = steps
        this.idx = 0
        this.isUpgradeHint = isUpgradeHint
        this.anchorProvider = anchorProvider
        this.onFinished = onFinished
        this.showing = true

        applyTheme()
        renderStep()
        visibility = VISIBLE
        alpha = 0f
        animate().cancel()
        animate().alpha(1f).setDuration(200).start()
        startAnimator()
        post { if (showing) reposition() }
    }

    fun advance() {
        if (!showing) return
        if (idx + 1 < steps.size) {
            idx++
            renderStep()
            reposition()
            startAnimator()
        } else {
            finish(skipped = false)
        }
    }

    /** Skip or dismiss via Back: marks the entire current queue as seen so users aren't re-nagged. */
    fun skip() {
        if (!showing) return
        finish(skipped = true)
    }

    private fun finish(skipped: Boolean) {
        if (!showing) return
        showing = false
        stopAnimator()
        val ids = steps.map { it.id }
        val cb = onFinished
        onFinished = null
        anchorProvider = null
        animate().cancel()
        animate().alpha(0f).setDuration(170).withEndAction {
            visibility = GONE
            alpha = 1f
        }.start()
        cb?.invoke(ids, skipped)
    }

    private fun applyTheme() {
        val col = Kit.Colors(context)
        val dark = Kit.night(context)
        val sky = Kit.sky()
        val accent = sky[1]
        val accentFg = if (Kit.luminance(accent) > 0.65) 0xFF111113.toInt() else Color.WHITE

        card.background = GradientDrawable().apply {
            cornerRadius = context.dp(24f)
            setColor(if (Palette.theme == Theme.PAPER) Palette.SOLID else if (dark) 0xFF1C1C1E.toInt() else Color.WHITE)
            setStroke(context.dp(1f).toInt().coerceAtLeast(1), col.line)
        }
        badgeText.text = if (isUpgradeHint) "NEW GESTURE" else "GESTURE GUIDE"
        badgeText.setTextColor(accentFg)
        badgeText.background = GradientDrawable(GradientDrawable.Orientation.TL_BR, sky).apply {
            cornerRadius = context.dp(999f)
        }
        counterText.setTextColor(col.soft)
        titleText.setTextColor(col.ink)
        descText.setTextColor(col.soft)
        skipBtn.setTextColor(col.soft)
        nextBtn.setTextColor(accentFg)
        nextBtn.background = GradientDrawable(GradientDrawable.Orientation.TL_BR, sky).apply {
            cornerRadius = context.dp(999f)
        }
        scrimView.updatePalette(
            scrimColor = if (dark) 0xB8000000.toInt() else 0x80000000.toInt(),
            accentColor = accent,
            ringColor = if (dark) Color.WHITE else accent,
        )
    }

    private fun renderStep() {
        val step = steps.getOrNull(idx) ?: return
        counterText.text = "${idx + 1} / ${steps.size}"
        titleText.text = step.title
        descText.text = step.desc
        nextBtn.text = if (idx + 1 >= steps.size) "Got it" else "Next"

        val col = Kit.Colors(context)
        val activeColor = Kit.sky()[1]
        dotsRow.removeAllViews()
        steps.forEachIndexed { i, _ ->
            val active = i == idx
            val dot = View(context).apply {
                background = GradientDrawable().apply {
                    cornerRadius = context.dp(4f)
                    setColor(if (active) activeColor else col.line)
                }
            }
            val w = context.dp(if (active) 16f else 6f).toInt()
            val h = context.dp(6f).toInt()
            dotsRow.addView(dot, LinearLayout.LayoutParams(w, h).apply {
                if (i > 0) marginStart = context.dp(5f).toInt()
            })
        }
        scrimView.invalidate()
    }

    private fun reposition() {
        val step = steps.getOrNull(idx) ?: return
        val provider = anchorProvider ?: return
        getLocationOnScreen(selfLoc)
        val ok = provider(step.anchor, anchorRect)
        if (!ok) return
        val pad = context.dp(if (step.anchor == GestureAnchor.PILL) 8f else 7f)
        localSpot.set(
            (anchorRect.left - selfLoc[0]) - pad,
            (anchorRect.top - selfLoc[1]) - pad,
            (anchorRect.right - selfLoc[0]) + pad,
            (anchorRect.bottom - selfLoc[1]) + pad,
        )

        val lp = card.layoutParams as LayoutParams
        val cardW = (width - context.dp(32f).toInt()).coerceAtLeast(100)
        card.measure(
            MeasureSpec.makeMeasureSpec(cardW, MeasureSpec.EXACTLY),
            MeasureSpec.makeMeasureSpec(height.coerceAtLeast(400), MeasureSpec.AT_MOST),
        )
        val cardH = card.measuredHeight
        val minTop = context.dp(56f).toInt()
        val extraClear = when (step.anim) {
            GestureAnim.SWIPE_UP, GestureAnim.SWIPE_UP_HOLD -> context.dp(88f).toInt()
            else -> context.dp(34f).toInt()
        }
        val desiredTop = (localSpot.top.toInt() - cardH - extraClear).coerceAtLeast(minTop)
        if (lp.topMargin != desiredTop) {
            lp.topMargin = desiredTop
            card.layoutParams = lp
        }
        scrimView.invalidate()
    }

    private fun startAnimator() {
        stopAnimator()
        animator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 1900L
            repeatCount = ValueAnimator.INFINITE
            interpolator = LinearInterpolator()
            addUpdateListener {
                animPhase = it.animatedValue as Float
                scrimView.invalidate()
            }
            start()
        }
    }

    private fun stopAnimator() {
        animator?.cancel()
        animator = null
    }

    override fun onDetachedFromWindow() {
        super.onDetachedFromWindow()
        stopAnimator()
        animate().cancel()
    }

    /** Hardware-accelerated spotlight scrim + glowing thumb dot & motion trail. */
    private inner class SpotlightCanvas(ctx: Context) : View(ctx) {
        private val scrimPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
        private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = ctx.dp(1.8f)
        }
        private val trailPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
            strokeWidth = ctx.dp(6f)
        }
        private val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
        private val dotOutline = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = ctx.dp(2f)
            color = Color.WHITE
        }
        private val ripplePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = ctx.dp(2.5f)
        }
        private val cutoutPath = Path().apply { fillType = Path.FillType.EVEN_ODD }
        private val trailPath = Path()
        private var accentColor = 0xFF4F8EF7.toInt()
        private var ringColor = Color.WHITE

        fun updatePalette(scrimColor: Int, accentColor: Int, ringColor: Int) {
            this.accentColor = accentColor
            this.ringColor = ringColor
            scrimPaint.color = scrimColor
            strokePaint.color = (accentColor and 0x00FFFFFF) or 0xAA000000.toInt()
            invalidate()
        }

        private fun ease(x: Float): Float {
            val c = x.coerceIn(0f, 1f)
            return c * c * (3f - 2f * c)
        }

        override fun onDraw(canvas: Canvas) {
            if (!showing || localSpot.isEmpty) return
            val w = width.toFloat()
            val h = height.toFloat()
            val radius = (localSpot.height() / 2f).coerceAtMost(context.dp(28f))

            // Dim scrim with rounded spotlight hole (hardware-accelerated EVEN_ODD fill).
            cutoutPath.reset()
            cutoutPath.addRect(0f, 0f, w, h, Path.Direction.CW)
            cutoutPath.addRoundRect(localSpot, radius, radius, Path.Direction.CCW)
            canvas.drawPath(cutoutPath, scrimPaint)
            canvas.drawRoundRect(localSpot, radius, radius, strokePaint)

            val step = steps.getOrNull(idx) ?: return
            val cx = localSpot.centerX()
            val cy = localSpot.centerY()
            val t = animPhase

            var dotX = cx
            var dotY = cy
            var dotAlpha = 1f
            var rippleR = 0f
            var rippleAlpha = 0f
            val trailStartX: Float
            val trailStartY: Float
            var drawTrail = false

            when (step.anim) {
                GestureAnim.TAP -> {
                    val pulse = (t * 1.4f).coerceAtMost(1f)
                    rippleR = context.dp(10f) + context.dp(22f) * ease(pulse)
                    rippleAlpha = (1f - pulse) * 0.9f
                    dotAlpha = if (t > 0.85f) (1f - t) / 0.15f else 1f
                }
                GestureAnim.HOLD, GestureAnim.PLUS_HOLD -> {
                    val dwell = (t / 0.72f).coerceIn(0f, 1f)
                    rippleR = context.dp(12f) + context.dp(24f) * sin(dwell * PI).toFloat()
                    rippleAlpha = 0.85f * (1f - 0.35f * dwell)
                    dotAlpha = if (t > 0.88f) (1f - t) / 0.12f else 1f
                }
                GestureAnim.SWIPE_LR -> {
                    val span = (localSpot.width() * 0.34f).coerceAtMost(context.dp(92f))
                    val p = ease(((t - 0.08f) / 0.65f).coerceIn(0f, 1f))
                    trailStartX = cx - span
                    trailStartY = cy
                    dotX = trailStartX + span * 2f * p
                    dotY = cy
                    drawTrail = t > 0.08f
                    if (drawTrail) drawLineTrail(canvas, trailStartX, trailStartY, dotX, dotY, (1f - ((t - 0.75f) / 0.25f).coerceIn(0f, 1f)))
                    dotAlpha = if (t > 0.8f) (1f - t) / 0.2f else 1f
                }
                GestureAnim.CHEVRON_SWIPE -> {
                    val span = context.dp(26f)
                    val firstHalf = t < 0.5f
                    val u = if (firstHalf) t / 0.5f else (t - 0.5f) / 0.5f
                    val p = ease(((u - 0.08f) / 0.62f).coerceIn(0f, 1f))
                    // First half swipes left (Back); second half swipes right (Forward).
                    trailStartX = if (firstHalf) cx + span * 0.5f else cx - span * 0.5f
                    trailStartY = cy
                    dotX = if (firstHalf) trailStartX - span * 1.15f * p else trailStartX + span * 1.15f * p
                    dotY = cy
                    val fade = 1f - ((u - 0.72f) / 0.28f).coerceIn(0f, 1f)
                    drawTrail = u > 0.08f
                    if (drawTrail) drawLineTrail(canvas, trailStartX, trailStartY, dotX, dotY, fade)
                    dotAlpha = fade
                }
                GestureAnim.SWIPE_DOWN -> {
                    val dy = context.dp(46f)
                    val p = ease(((t - 0.1f) / 0.58f).coerceIn(0f, 1f))
                    trailStartX = cx
                    trailStartY = cy - context.dp(10f)
                    dotX = cx
                    dotY = trailStartY + dy * p
                    drawLineTrail(canvas, trailStartX, trailStartY, dotX, dotY, (1f - ((t - 0.72f) / 0.28f).coerceIn(0f, 1f)))
                    dotAlpha = if (t > 0.8f) (1f - t) / 0.2f else 1f
                }
                GestureAnim.SWIPE_UP -> {
                    val dy = context.dp(72f)
                    val p = ease(((t - 0.08f) / 0.52f).coerceIn(0f, 1f))
                    trailStartX = cx
                    trailStartY = cy
                    dotX = cx
                    dotY = cy - dy * p
                    drawLineTrail(canvas, trailStartX, trailStartY, dotX, dotY, (1f - ((t - 0.68f) / 0.32f).coerceIn(0f, 1f)))
                    dotAlpha = if (t > 0.78f) (1f - t) / 0.22f else 1f
                }
                GestureAnim.SWIPE_UP_HOLD -> {
                    val dy = context.dp(66f)
                    val upP = ease(((t - 0.05f) / 0.34f).coerceIn(0f, 1f))
                    dotX = cx
                    dotY = cy - dy * upP
                    val fade = 1f - ((t - 0.82f) / 0.18f).coerceIn(0f, 1f)
                    drawLineTrail(canvas, cx, cy, dotX, dotY, fade)
                    if (t > 0.38f) {
                        val holdP = ((t - 0.38f) / 0.44f).coerceIn(0f, 1f)
                        rippleR = context.dp(12f) + context.dp(24f) * holdP
                        rippleAlpha = (1f - holdP) * 0.95f
                    }
                    dotAlpha = fade
                }
            }

            if (rippleAlpha > 0.01f && rippleR > 0f) {
                ripplePaint.color = (ringColor and 0x00FFFFFF) or ((rippleAlpha * 255).toInt() shl 24)
                canvas.drawCircle(dotX, dotY, rippleR, ripplePaint)
            }
            if (dotAlpha > 0.01f) {
                val a = (dotAlpha.coerceIn(0f, 1f) * 255).toInt()
                dotPaint.color = (accentColor and 0x00FFFFFF) or (a shl 24)
                dotOutline.alpha = a
                val r = context.dp(10.5f)
                canvas.drawCircle(dotX, dotY, r, dotPaint)
                canvas.drawCircle(dotX, dotY, r, dotOutline)
            }
        }

        private fun drawLineTrail(canvas: Canvas, x0: Float, y0: Float, x1: Float, y1: Float, alpha: Float) {
            if (alpha <= 0.02f) return
            trailPath.reset()
            trailPath.moveTo(x0, y0)
            trailPath.lineTo(x1, y1)
            trailPaint.color = (accentColor and 0x00FFFFFF) or (((alpha * 0.5f).coerceIn(0f, 1f) * 255).toInt() shl 24)
            canvas.drawPath(trailPath, trailPaint)
        }
    }
}
