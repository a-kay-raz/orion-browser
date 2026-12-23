package app.ember.browser.ui

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.TextView
import app.ember.browser.R
import app.ember.browser.Space
import app.ember.browser.SpaceFanMath
import app.ember.browser.SpaceFanMath.FanAction
import app.ember.browser.SpaceFanMath.FanMode
import kotlin.math.abs

/**
 * Full-screen sibling overlay shown when the user pulls up on [Island] past the detent.
 * Orbs bloom from the finger in a gentle arc above the pill; sliding onto one previews Switch with haptics.
 */
@SuppressLint("ViewConstructor", "SetTextI18n")
class SpaceFanOverlay(ctx: Context) : FrameLayout(ctx) {

    var showing = false; private set

    private val scrim = View(ctx)
    private val previewPill = TextView(ctx).apply {
        textSize = 12.5f
        typeface = Kit.FUNKY
        gravity = Gravity.CENTER
        setSingleLine()
        setPadding(ctx.dp(14f).toInt(), ctx.dp(7f).toInt(), ctx.dp(14f).toInt(), ctx.dp(7f).toInt())
        elevation = ctx.dp(10f)
    }

    private var spaces: List<Space> = emptyList()
    private var createOnly: Boolean = false
    private var currentSpaceId: String = ""
    private var mode: FanMode = FanMode.SWITCH
    private var orbViews: List<FrameLayout> = emptyList()
    private var orbCenters: List<SpaceFanMath.OrbCenter> = emptyList()
    private var baseCenters: List<SpaceFanMath.OrbCenter> = emptyList()
    private var arcShiftY: Float = 0f
    private var hoveredIdx: Int = -1
    private var originX: Float = 0f
    private var originY: Float = 0f
    private var pillTopRawY: Float = 0f
    private var dragStartRawY: Float = 0f
    private var hitRadius: Float = ctx.dp(36f)
    private val orbSizePx: Float = ctx.dp(46f)
    private val gapPx: Float = ctx.dp(18f)
    private var dismissCleanup: Runnable? = null

    init {
        visibility = GONE
        isClickable = false
        isFocusable = false
        addView(scrim, LayoutParams(-1, -1))
        addView(previewPill, LayoutParams(-2, -2))
    }

    fun show(
        spaces: List<Space>,
        currentSpaceId: String,
        mode: FanMode,
        anchorView: View,
        fingerRawX: Float,
        fingerRawY: Float,
    ) {
        dismissCleanup?.let { removeCallbacks(it) }; dismissCleanup = null
        this.createOnly = spaces.size < 2
        this.spaces = spaces
        this.currentSpaceId = currentSpaceId
        this.mode = mode
        this.dragStartRawY = fingerRawY
        this.hoveredIdx = -1
        this.showing = true

        // Resolve overlay-local coordinates from the pill's screen position.
        val selfLoc = IntArray(2); getLocationOnScreen(selfLoc)
        val anchorLoc = IntArray(2); anchorView.getLocationOnScreen(anchorLoc)
        // Bloom from the finger's current point, not the pill centre, so the pull continues onto the orbs.
        originX = fingerRawX - selfLoc[0]
        originY = fingerRawY - selfLoc[1]
        pillTopRawY = anchorLoc[1].toFloat()

        val dark = Kit.night(context)
        val col = Kit.Colors(context)
        scrim.setBackgroundColor(if (dark) 0xA6000000.toInt() else 0x66000000.toInt())
        scrim.animate().cancel()
        scrim.alpha = 0f
        scrim.animate().alpha(1f).setDuration(160).start()

        previewPill.setTextColor(col.ink)
        previewPill.background = GradientDrawable().apply {
            setColor(if (Palette.theme == Theme.PAPER) Palette.SOLID else if (dark) 0xFF1C1C1E.toInt() else Color.WHITE)
            cornerRadius = context.dp(18f)
            setStroke(context.dp(1f).toInt().coerceAtLeast(1), if (dark) 0x29FFFFFF else 0x1A000000)
        }

        // Remove previous orbs cleanly.
        orbViews.forEach { it.stopSprings(); it.animate().cancel(); removeView(it) }
        val w = (width.takeIf { it > 0 } ?: resources.displayMetrics.widthPixels).toFloat()
        val anchorBottomY = (anchorLoc[1] - selfLoc[1]) - context.dp(64f)
        val count = if (createOnly) 1 else spaces.size
        var centers = SpaceFanMath.computeOrbCenters(
            count = count,
            centerX = originX,
            anchorBottomY = anchorBottomY,
            maxWidth = w - context.dp(28f),
            orbSize = orbSizePx,
            gap = gapPx,
        )
        // Clamp the whole arc inside screen padding so edge pulls never clip an orb off-screen.
        val halfOrb = orbSizePx / 2f
        val edgePad = context.dp(14f)
        val minC = centers.minOfOrNull { it.x - halfOrb }
        val maxC = centers.maxOfOrNull { it.x + halfOrb }
        if (minC != null && maxC != null) {
            val shift = when {
                minC < edgePad -> edgePad - minC
                maxC > w - edgePad -> (w - edgePad) - maxC
                else -> 0f
            }
            if (shift != 0f) centers = centers.map { it.copy(x = it.x + shift) }
        }
        orbCenters = centers
        baseCenters = centers
        arcShiftY = 0f
        hitRadius = orbSizePx / 2f + context.dp(if (createOnly) 22f else 14f)

        val views = ArrayList<FrameLayout>(count)
        val ringInk = col.ink
        val badgeBg = if (dark) 0xFF1C1C1E.toInt() else Color.WHITE
        val badgeStroke = if (dark) 0x33FFFFFF else 0x22000000
        if (createOnly) {
            val orb = FrameLayout(context).apply {
                elevation = context.dp(9f)
                background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(if (Palette.theme == Theme.PAPER) Palette.SOLID else if (dark) 0xFF1C1C1E.toInt() else Color.WHITE)
                    setStroke(context.dp(1.5f).toInt().coerceAtLeast(1), if (dark) 0x38FFFFFF else 0x24000000)
                }
                addView(
                    Kit.icon(context, R.drawable.ic_plus, col.ink, 22f),
                    LayoutParams(context.dp(22f).toInt(), context.dp(22f).toInt(), Gravity.CENTER),
                )
            }
            val sizeInt = orbSizePx.toInt()
            val c = centers[0]
            addView(orb, LayoutParams(sizeInt, sizeInt).apply {
                leftMargin = (c.x - orbSizePx / 2f).toInt()
                topMargin = (c.y - orbSizePx / 2f).toInt()
            })
            orb.translationX = originX - c.x
            orb.translationY = originY - c.y
            orb.scaleX = 0.2f
            orb.scaleY = 0.2f
            orb.alpha = 0f
            orb.spring(Spring.TX, 0f, 220f, 0.72f)
            orb.spring(Spring.TY, 0f, 220f, 0.72f)
            orb.spring(Spring.SCALE_X, 1f, 240f, 0.68f)
            orb.spring(Spring.SCALE_Y, 1f, 240f, 0.68f)
            orb.spring(Spring.ALPHA, 1f, 260f, 1f)
            views += orb
        } else spaces.forEachIndexed { i, sp ->
            val orb = FrameLayout(context).apply {
                elevation = context.dp(9f)
                clipChildren = false
                clipToPadding = false
                val bg = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(sp.color)
                    if (sp.id == currentSpaceId) setStroke(context.dp(2.5f).toInt().coerceAtLeast(2), ringInk)
                }
                val circle = View(context).apply { background = bg }
                addView(circle, LayoutParams(-1, -1))

                val letter = sp.name.firstOrNull { it.isLetterOrDigit() }?.uppercaseChar()?.toString() ?: "S"
                val fg = if (Kit.luminance(sp.color) > 0.56) 0xFF111113.toInt() else Color.WHITE
                addView(
                    Kit.text(context, letter, 17f, fg, Kit.FUNKY).apply { gravity = Gravity.CENTER },
                    LayoutParams(-1, -1, Gravity.CENTER),
                )

                if (sp.isolated) {
                    val sz = context.dp(17f).toInt()
                    val badge = FrameLayout(context).apply {
                        background = GradientDrawable().apply {
                            shape = GradientDrawable.OVAL
                            setColor(badgeBg)
                            setStroke(context.dp(1f).toInt().coerceAtLeast(1), badgeStroke)
                        }
                        addView(
                            Kit.icon(context, R.drawable.ic_shield, col.ink, 10f),
                            LayoutParams(context.dp(10f).toInt(), context.dp(10f).toInt(), Gravity.CENTER),
                        )
                    }
                    addView(badge, LayoutParams(sz, sz, Gravity.TOP or Gravity.END).apply {
                        topMargin = -context.dp(2f).toInt()
                        marginEnd = -context.dp(2f).toInt()
                    })
                }
            }
            val sizeInt = orbSizePx.toInt()
            val c = centers[i]
            val lp = LayoutParams(sizeInt, sizeInt).apply {
                leftMargin = (c.x - orbSizePx / 2f).toInt()
                topMargin = (c.y - orbSizePx / 2f).toInt()
            }
            addView(orb, lp)
            // Bloom out from the finger's detent point using translation relative to laid-out margins.
            orb.translationX = originX - c.x
            orb.translationY = originY - c.y
            orb.scaleX = 0.2f
            orb.scaleY = 0.2f
            orb.alpha = 0f
            orb.spring(Spring.TX, 0f, 220f, 0.72f)
            orb.spring(Spring.TY, 0f, 220f, 0.72f)
            orb.spring(Spring.SCALE_X, 1f, 240f, 0.68f)
            orb.spring(Spring.SCALE_Y, 1f, 240f, 0.68f)
            orb.spring(Spring.ALPHA, 1f, 260f, 1f)
            views += orb
        }
        orbViews = views

        // Position preview pill neatly above the highest orb row using layout margins.
        val topOrbY = centers.minOfOrNull { it.y - orbSizePx / 2f } ?: (anchorBottomY - orbSizePx)
        previewPill.alpha = 0f
        updatePreviewText(null)
        previewPill.post {
            if (!showing) return@post
            val pw = previewPill.width.toFloat()
            val ph = previewPill.height.toFloat()
            val lp = previewPill.layoutParams as LayoutParams
            lp.leftMargin = ((w - pw) / 2f).coerceAtLeast(context.dp(16f)).toInt()
            lp.topMargin = (topOrbY - ph - context.dp(16f)).coerceAtLeast(context.dp(64f)).toInt()
            previewPill.layoutParams = lp
            previewPill.spring(Spring.ALPHA, 1f, 450f, 1f)
        }

        visibility = VISIBLE
        Haptics.threshold(this)
    }

    fun updateTouch(rawX: Float, rawY: Float) {
        if (!showing) return
        val selfLoc = IntArray(2); getLocationOnScreen(selfLoc)
        val lx = rawX - selfLoc[0]
        val ly = rawY - selfLoc[1]
        // The arc rides up with the finger as the pull continues (e.g. up toward mid-screen),
        // clamped so the top orb + preview pill always stay below the status area.
        if (baseCenters.isNotEmpty()) {
            val baseTop = baseCenters.minOf { it.y - orbSizePx / 2f }
            val maxUp = (baseTop - context.dp(110f)).coerceAtLeast(0f)
            // 55% follow: the arc climbs as you pull, but your finger gains on it and can slide onto an orb.
            val desired = ((ly - originY) * 0.55f).coerceIn(-maxUp, 0f)
            if (abs(desired - arcShiftY) > 2f) {
                arcShiftY = desired
                orbCenters = baseCenters.map { it.copy(y = it.y + arcShiftY) }
                orbViews.forEachIndexed { i, v ->
                    val c = orbCenters.getOrNull(i) ?: return@forEachIndexed
                    (v.layoutParams as LayoutParams).apply {
                        topMargin = (c.y - orbSizePx / 2f).toInt()
                        v.layoutParams = this
                    }
                }
                val topOrbY = orbCenters.minOfOrNull { it.y - orbSizePx / 2f } ?: 0f
                if (previewPill.height > 0) {
                    val lp = previewPill.layoutParams as LayoutParams
                    val nextTop = (topOrbY - previewPill.height - context.dp(16f)).coerceAtLeast(context.dp(64f)).toInt()
                    if (lp.topMargin != nextTop) {
                        lp.topMargin = nextTop
                        previewPill.layoutParams = lp
                    }
                } else {
                    previewPill.post {
                        if (!showing) return@post
                        val lp = previewPill.layoutParams as LayoutParams
                        val ty = orbCenters.minOfOrNull { it.y - orbSizePx / 2f } ?: 0f
                        lp.topMargin = (ty - previewPill.height - context.dp(16f)).coerceAtLeast(context.dp(64f)).toInt()
                        previewPill.layoutParams = lp
                    }
                }
            }
        }
        val next = SpaceFanMath.hitTestOrb(lx, ly, orbCenters, hitRadius)
        if (next == hoveredIdx) return
        hoveredIdx = next
        if (next >= 0) Haptics.threshold(this)
        orbViews.forEachIndexed { i, v ->
            val targetScale = when {
                hoveredIdx < 0 -> 1f
                i == hoveredIdx -> 1.28f
                else -> 0.92f
            }
            val liftY = if (i == hoveredIdx) -context.dp(6f) else 0f
            v.elevation = if (i == hoveredIdx) context.dp(14f) else context.dp(9f)
            v.spring(Spring.SCALE_X, targetScale, 520f, 0.62f)
            v.spring(Spring.SCALE_Y, targetScale, 520f, 0.62f)
            v.spring(Spring.TY, liftY, 520f, 0.68f)
        }
        val hoveredSpace = if (createOnly) null else spaces.getOrNull(hoveredIdx)
        updatePreviewText(hoveredSpace)
        val w = (width.takeIf { it > 0 } ?: resources.displayMetrics.widthPixels).toFloat()
        previewPill.post {
            if (!showing) return@post
            val lp = previewPill.layoutParams as LayoutParams
            lp.leftMargin = ((w - previewPill.width) / 2f).coerceAtLeast(context.dp(16f)).toInt()
            previewPill.layoutParams = lp
        }
    }

    private fun updatePreviewText(sp: Space?) {
        previewPill.text = when {
            createOnly -> if (hoveredIdx == 0) "New Space" else "Slide to + · release to cancel"
            sp == null -> "Slide to a Space · release to cancel"
            sp.id == currentSpaceId -> "Current: ${sp.name} · release to cancel"
            mode == FanMode.MOVE -> "Move to ${sp.name}"
            else -> "Switch to ${sp.name}"
        }
    }

    fun finish(rawX: Float, rawY: Float, cancelled: Boolean): Pair<FanAction, Space?> {
        if (!showing) return FanAction.CANCEL to null
        if (!cancelled) updateTouch(rawX, rawY)
        val pulledUp = !cancelled && rawY < pillTopRawY - context.dp(12f)
        if (createOnly) {
            val action = if (cancelled) {
                FanAction.CANCEL
            } else {
                SpaceFanMath.resolveCreateRelease(hoveredIdx == 0, pulledUp)
            }
            dismiss()
            return action to null
        }
        val hovered = spaces.getOrNull(hoveredIdx)
        val action = if (cancelled) {
            FanAction.CANCEL
        } else {
            SpaceFanMath.resolveFanRelease(hovered?.id, currentSpaceId, pulledUp, mode)
        }
        dismiss()
        return action to hovered
    }

    fun dismiss() {
        if (!showing && visibility == GONE) return
        showing = false
        hoveredIdx = -1
        scrim.animate().cancel()
        scrim.animate().alpha(0f).setDuration(140).start()
        previewPill.stopSprings()
        previewPill.animate().cancel()
        previewPill.animate().alpha(0f).setDuration(110).start()
        val views = orbViews
        orbViews.forEachIndexed { i, v ->
            val c = orbCenters.getOrNull(i)
            v.spring(Spring.SCALE_X, 0.2f, 520f, 0.9f)
            v.spring(Spring.SCALE_Y, 0.2f, 520f, 0.9f)
            v.spring(Spring.ALPHA, 0f, 520f, 1f)
            if (c != null) {
                v.spring(Spring.TX, originX - c.x, 480f, 0.85f)
                v.spring(Spring.TY, originY - c.y, 480f, 0.85f)
            }
        }
        val cleanup = Runnable {
            if (!showing) {
                visibility = GONE
                views.forEach { it.stopSprings(); it.animate().cancel(); removeView(it) }
                if (orbViews === views) orbViews = emptyList()
            }
        }
        dismissCleanup?.let { removeCallbacks(it) }
        dismissCleanup = cleanup
        postDelayed(cleanup, 160)
    }

    override fun onDetachedFromWindow() {
        super.onDetachedFromWindow()
        dismissCleanup?.let { removeCallbacks(it) }; dismissCleanup = null
        scrim.animate().cancel()
        previewPill.stopSprings(); previewPill.animate().cancel()
        orbViews.forEach { it.stopSprings(); it.animate().cancel() }
    }
}
