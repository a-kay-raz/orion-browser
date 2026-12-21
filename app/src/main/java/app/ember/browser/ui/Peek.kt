package app.ember.browser.ui

import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Outline
import android.graphics.Rect
import android.view.Gravity
import android.view.MotionEvent
import android.view.VelocityTracker
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewOutlineProvider
import android.view.animation.PathInterpolator
import android.webkit.WebView
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import kotlin.math.abs
import kotlin.math.max

/**
 * Peek: a link held on a page opens as a live card over it, the page shrinking back behind.
 * Grab the card's top edge and move it like a tab card (or swipe the pill the same ways):
 * down drops it, up opens it as a tab, sideways keeps it as a background tab.
 */
@SuppressLint("ViewConstructor", "ClickableViewAccessibility")
class Peek(
    ctx: Context,
    /** The page underneath, which leans back while the card is up. */
    private val behind: View,
    val web: WebView,
    top: Int, bottom: Int,
    chips: List<Triple<Int, String, () -> Unit>>,
    private val popupMode: Boolean = false,
    /** Extension action popup: the card fits the page's own size instead of filling the screen. */
    private val autoSize: Boolean = false,
    incognito: Boolean = false,
) : FrameLayout(ctx) {

    private val topInset = top
    private val bottomInset = bottom

    /** 0 dropped, 1 opened as a tab, 2 kept in the background. Called once the card has gone. */
    var onDone: (Int) -> Unit = {}
    var leaving = false; private set

    private val col = Kit.Colors(ctx, incognito = incognito)
    private val scrim = View(ctx).apply { setBackgroundColor(0x8C000000.toInt()); alpha = 0f }
    private val icon = ImageView(ctx).apply { scaleType = ImageView.ScaleType.FIT_CENTER }
    private val site = Kit.text(ctx, "", 13.5f, col.ink, Kit.FUNKY)
    private val radius = ctx.dp(26f)
    private val head = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
    private val slop = ViewConfiguration.get(ctx).scaledTouchSlop
    private var intercepting = false
    private var downInHead = false
    private var webClaimed = false
    val card: LinearLayout = object : LinearLayout(ctx) {
        override fun requestDisallowInterceptTouchEvent(disallowIntercept: Boolean) {}

        override fun onInterceptTouchEvent(ev: MotionEvent): Boolean {
            if (leaving) return false
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    intercepting = false; webClaimed = false; axis = 0
                    sx = ev.rawX; sy = ev.rawY
                    downInHead = ev.y >= head.top
                    vt?.recycle(); vt = VelocityTracker.obtain().also { it.addMovement(ev) }
                    return false
                }
                MotionEvent.ACTION_MOVE -> {
                    if (intercepting) return true
                    if (webClaimed) return false
                    vt?.addMovement(ev)
                    val dx = ev.rawX - sx; val dy = ev.rawY - sy
                    if (max(abs(dx), abs(dy)) <= slop) return false
                    val horiz = abs(dx) > abs(dy)
                    val grab = when {
                        popupMode && (horiz || dy < 0) -> false
                        downInHead -> true
                        horiz -> !web.canScrollHorizontally(if (dx > 0) -1 else 1)
                        dy > 0 -> web.scrollY == 0 && !web.canScrollVertically(-1)
                        else -> !web.canScrollVertically(1)
                    }
                    if (grab) {
                        intercepting = true
                        axis = if (horiz) 2 else 1
                        sx = ev.rawX; sy = ev.rawY
                        stopSprings()
                        return true
                    }
                    webClaimed = true
                    return false
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    if (!intercepting) { vt?.recycle(); vt = null }
                    intercepting = false; webClaimed = false
                    return false
                }
            }
            return false
        }

        override fun onTouchEvent(ev: MotionEvent): Boolean {
            if (leaving) return false
            drag(ev)
            return true
        }
    }.apply {
        orientation = LinearLayout.VERTICAL
        background = rounded(if (Kit.night(ctx)) 0xFF1C1C1E.toInt() else col.bg, radius)   // official, lifts off the black around it
        outlineProvider = object : ViewOutlineProvider() {
            override fun getOutline(v: View, o: Outline) = o.setRoundRect(0, 0, v.width, v.height, radius)
        }
        clipToOutline = true
        elevation = ctx.dp(12f)
    }
    private val chipViews = ArrayList<View>()

    init {
        addView(scrim, LayoutParams(-1, -1))
        // flipped bottom bar: the site and link actions sit right above the pill in thumb reach
        head.addView(View(ctx).apply { setBackgroundColor((col.ink and 0x00FFFFFF) or 0x1A000000) },
            LinearLayout.LayoutParams(-1, ctx.dp(1f).toInt().coerceAtLeast(1)))
        val row = LinearLayout(ctx).apply { gravity = Gravity.CENTER_VERTICAL; setPadding(ctx.dp(16f).toInt(), ctx.dp(6f).toInt(), ctx.dp(8f).toInt(), ctx.dp(2f).toInt()) }
        row.addView(icon, LinearLayout.LayoutParams(ctx.dp(18f).toInt(), ctx.dp(18f).toInt()).apply { rightMargin = ctx.dp(9f).toInt() })
        row.addView(site, LinearLayout.LayoutParams(0, -2, 1f))
        val chipW = ctx.dp(if (chips.size >= 5) 35f else 38f).toInt()
        chips.forEach { (res, label, go) ->
            row.addView(FrameLayout(ctx).apply {
                contentDescription = label
                addView(Kit.icon(ctx, res, col.ink, 18f), LayoutParams(ctx.dp(18f).toInt(), ctx.dp(18f).toInt(), Gravity.CENTER))
                Kit.pressable(this, 0.85f)
                chipViews += this
                setOnClickListener { if (!leaving) { Haptics.tap(it); go() } }
            }, LinearLayout.LayoutParams(chipW, ctx.dp(38f).toInt()))
        }
        head.addView(row)
        head.addView(View(ctx).apply { background = rounded(col.soft, ctx.dp(2f)); alpha = 0.45f },
            LinearLayout.LayoutParams(ctx.dp(32f).toInt(), ctx.dp(4f).toInt()).apply { gravity = Gravity.CENTER_HORIZONTAL; bottomMargin = ctx.dp(6f).toInt() })
        card.addView(web, LinearLayout.LayoutParams(-1, 0, 1f))
        card.addView(head)
        // ends above the pill, which stays visible: it drives the peek too
        if (autoSize) {
            // Extension popups are sized by their content (Chrome caps them at 800x600 CSS px):
            // start at a typical popup size, then fitPopup() shrinks/grows to the page itself.
            val dm = ctx.resources.displayMetrics
            val w = minOf(dm.widthPixels - ctx.dp(16f).toInt(), ctx.dp(420f).toInt())
            val h = minOf(dm.heightPixels - top - bottom - ctx.dp(98f).toInt(), ctx.dp(600f).toInt())
            addView(card, LayoutParams(w, h, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL).apply {
                setMargins(ctx.dp(8f).toInt(), top + ctx.dp(14f).toInt(), ctx.dp(8f).toInt(), bottom + ctx.dp(84f).toInt())
            })
        } else {
            addView(card, LayoutParams(-1, -1).apply {
                val side = ctx.dp(8f).toInt()
                setMargins(side, top + ctx.dp(14f).toInt(), side, bottom + ctx.dp(84f).toInt())
            })
        }
        scrim.setOnClickListener { leave(0) }
    }

    fun updateInsets(top: Int, bottom: Int, left: Int = 0, right: Int = 0) {
        val lp = card.layoutParams as? LayoutParams ?: return
        val side = dp(8f).toInt()
        val l = side + left; val t = top + dp(14f).toInt()
        val r = side + right; val b = bottom + dp(84f).toInt()
        if (lp.leftMargin != l || lp.topMargin != t || lp.rightMargin != r || lp.bottomMargin != b) {
            lp.setMargins(l, t, r, b)
            card.layoutParams = lp
        }
    }

    fun setSite(icon: Bitmap?, site: String) {
        if (icon != null) this.icon.setImageBitmap(icon)
        this.icon.visibility = if (icon != null) VISIBLE else GONE
        this.site.text = site
    }

    /**
     * Fit an extension popup card to its page: [cssW]/[cssH] are the page's own size in CSS px
     * (1 CSS px = 1dp in the WebView). Capped to the space above the pill; a taller page scrolls
     * inside the card instead of stretching it over the whole screen.
     */
    fun fitPopup(cssW: Float, cssH: Float) {
        if (!autoSize || leaving || width == 0 || height == 0) return
        val side = dp(8f).toInt()
        val maxW = width - side * 2
        val maxH = height - topInset - bottomInset - dp(98f).toInt()
        if (maxW <= 0 || maxH <= 0) return
        val w = dp(cssW.coerceIn(240f, 800f)).toInt().coerceIn(minOf(dp(240f).toInt(), maxW), maxW)
        val h = (dp(cssH.coerceIn(80f, 600f)).toInt() + head.height).coerceIn(minOf(dp(140f).toInt(), maxH), maxH)
        val lp = card.layoutParams as LayoutParams
        if (abs(lp.width - w) <= dp(2f) && abs(lp.height - h) <= dp(2f)) return
        lp.width = w; lp.height = h
        lp.gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
        card.layoutParams = lp
    }

    private val showCard = Runnable {
        if (!isAttachedToWindow || leaving) return@Runnable
        card.translationY = card.height * 0.55f; card.scaleX = 0.9f; card.scaleY = 0.9f
        card.alpha = 1f // parked: only now may it show (no flash at the final spot)
        card.spring(Spring.TY, 0f, Spring.SOFT, 0.8f)
        card.spring(Spring.SCALE_X, 1f, Spring.SOFT, 0.8f); card.spring(Spring.SCALE_Y, 1f, Spring.SOFT, 0.8f)
    }

    fun show() {
        Haptics.open(this)
        scrim.animate().alpha(1f).setDuration(220).start()
        // Hidden until showCard parks it: otherwise the card flashed
        // one frame at its final position before jumping down to spring up.
        card.alpha = 0f
        card.post(showCard)
        behind.spring(Spring.SCALE_X, 0.92f, Spring.SOFT, 0.9f); behind.spring(Spring.SCALE_Y, 0.92f, Spring.SOFT, 0.9f)
    }

    /** The card goes: 0 dropped down, 1 grown into the page, 2 tucked into the pill. */
    fun leave(how: Int, vel: Float = 0f) {
        if (leaving) return
        val mode = if (popupMode && how != 0) return else how
        leaving = true
        intercepting = false
        chipViews.forEach { it.isEnabled = false; it.setOnClickListener(null) } // no chip actions while the card goes
        scrim.animate().alpha(0f).setDuration(220).start()
        when (mode) {
            0 -> {
                Haptics.tick(this)
                lean(false)
                card.spring(Spring.TY, height.toFloat(), Spring.SOFT, 1f, velocity = max(vel, 0f)) { onDone(0) }
            }
            1 -> { Haptics.confirm(this); onDone(1) }   // the activity grows the page out of the card's place
            else -> {
                Haptics.confirm(this)
                lean(false)
                card.pivotY = card.height.toFloat()
                card.animate().scaleX(0.12f).scaleY(0.12f).translationX(0f).translationY(dp(70f)).alpha(0f)
                    .setInterpolator(PathInterpolator(0.4f, 0f, 0.2f, 1f)).setDuration(300).withEndAction { onDone(2) }.start()
            }
        }
    }

    private fun lean(on: Boolean) {
        val s = if (on) 0.92f else 1f
        behind.spring(Spring.SCALE_X, s, Spring.SOFT, 0.9f); behind.spring(Spring.SCALE_Y, s, Spring.SOFT, 0.9f)
    }

    /** Where the web area sits on screen, for the page to grow out of (translation/scale applied; bottom bar excluded). */
    fun cardRect(): Rect {
        val l = card.left + card.translationX + card.pivotX * (1f - card.scaleX)
        val t = card.top + card.translationY + card.pivotY * (1f - card.scaleY)
        return Rect(l.toInt(), t.toInt(),
            (l + card.width * card.scaleX).toInt(), (t + (card.height - head.height) * card.scaleY).toInt())
    }

    // ---- dragging the card (anywhere on the bottom bar or edge of the page)

    private var sx = 0f; private var sy = 0f; private var axis = 0  // 0 undecided, 1 vertical, 2 sideways
    private var vt: VelocityTracker? = null

    private fun drag(e: MotionEvent) {
        val dx = e.rawX - sx; val dy = e.rawY - sy
        val h = height.toFloat().coerceAtLeast(1f)
        val w = width.toFloat().coerceAtLeast(1f)
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                sx = e.rawX; sy = e.rawY; axis = 0; card.stopSprings()
                vt?.recycle(); vt = VelocityTracker.obtain().also { it.addMovement(e) }
            }
            MotionEvent.ACTION_MOVE -> {
                vt?.addMovement(e)
                if (axis == 0 && max(abs(dx), abs(dy)) > slop) {
                    axis = when {
                        popupMode -> if (abs(dy) > abs(dx) && dy > 0) 1 else 0
                        abs(dx) > abs(dy) -> 2
                        else -> 1
                    }
                }
                when (axis) {
                    1 -> {
                        val cy = if (popupMode) dy.coerceAtLeast(0f) else dy
                        // down follows the finger; up is held back, a hint that it opens
                        card.translationY = if (cy > 0) cy else cy * 0.35f
                        val k = if (cy < 0) 1f + (-cy / h) * 0.25f else 1f - cy / h * 0.15f
                        card.scaleX = k; card.scaleY = k
                        scrim.alpha = 1f - (cy / h).coerceIn(0f, 1f)
                    }
                    2 -> if (!popupMode) { card.translationX = dx; card.rotation = dx / 40f; card.alpha = 1f - (abs(dx) / w).coerceIn(0f, 0.6f) }
                }
            }
            MotionEvent.ACTION_CANCEL -> {
                intercepting = false; webClaimed = false
                vt?.recycle(); vt = null
                card.spring(Spring.TY, 0f); card.spring(Spring.TX, 0f); card.spring(Spring.ROT, 0f)
                card.spring(Spring.SCALE_X, 1f); card.spring(Spring.SCALE_Y, 1f); card.spring(Spring.ALPHA, 1f)
                scrim.animate().alpha(1f).setDuration(150).start()
            }
            MotionEvent.ACTION_UP -> {
                intercepting = false; webClaimed = false
                vt?.addMovement(e); vt?.computeCurrentVelocity(1000)
                val vx = vt?.xVelocity ?: 0f; val vy = vt?.yVelocity ?: 0f
                vt?.recycle(); vt = null
                val fling = dp(750f)
                val cancelled = e.actionMasked == MotionEvent.ACTION_CANCEL // cancel is not a fling: spring back
                when {
                    axis == 0 && !cancelled -> {}
                    !cancelled && axis == 1 && (dy > dp(80f) || vy > fling) -> return leave(0, vy)
                    !cancelled && !popupMode && axis == 1 && (dy < -dp(56f) || vy < -fling) -> return leave(1)
                    !cancelled && !popupMode && axis == 2 && (abs(dx) > dp(80f) || abs(vx) > fling) -> return leave(2)
                }
                card.spring(Spring.TY, 0f); card.spring(Spring.TX, 0f); card.spring(Spring.ROT, 0f)
                card.spring(Spring.SCALE_X, 1f); card.spring(Spring.SCALE_Y, 1f); card.spring(Spring.ALPHA, 1f)
                scrim.animate().alpha(1f).setDuration(150).start()
            }
        }
    }

    override fun onDetachedFromWindow() {
        super.onDetachedFromWindow()
        card.removeCallbacks(showCard)
        scrim.animate().cancel(); card.stopSprings(); card.animate().cancel()
        vt?.recycle(); vt = null
    }

    private fun dp(v: Float) = context.dp(v)
}

/** The page under the card grows from the card's place to the whole screen ([pad] = the page's top padding). */
fun growFrom(page: View, r: Rect, pad: Int, done: () -> Unit) {
    val w = page.width.toFloat()
    if (w <= 0f || page.height <= 0 || r.width() <= 0 || r.height() <= 0) {
        page.clipBounds = null; page.translationY = 0f; page.scaleX = 1f; page.scaleY = 1f; done(); return
    }
    val s0 = r.width() / w
    page.pivotX = w / 2; page.pivotY = 0f
    val hh = pad + r.height() / s0
    val anim = ValueAnimator.ofFloat(0f, 1f).apply {
        duration = 320
        interpolator = PathInterpolator(0.3f, 0f, 0.1f, 1f)
        addUpdateListener {
            val f = it.animatedValue as Float
            val s = s0 + (1f - s0) * f
            page.scaleX = s; page.scaleY = s
            page.translationY = (r.top - pad * s0) * (1f - f)
            // only the card's window of the page at first, then all of it
            page.clipBounds = Rect(0, (pad * (1f - f)).toInt(), page.width, (hh + (page.height - hh) * f).toInt())
        }
    }
    var cancelled = false
    val detach = object : View.OnAttachStateChangeListener {
        override fun onViewAttachedToWindow(v: View) {}
        override fun onViewDetachedFromWindow(v: View) { cancelled = true; anim.cancel() }
    }
    page.addOnAttachStateChangeListener(detach)
    anim.addListener(object : android.animation.AnimatorListenerAdapter() {
        override fun onAnimationCancel(a: android.animation.Animator) { cancelled = true }
        override fun onAnimationEnd(a: android.animation.Animator) {
            page.removeOnAttachStateChangeListener(detach)
            page.clipBounds = null; page.translationY = 0f; page.scaleX = 1f; page.scaleY = 1f
            if (!cancelled) done()
        }
    })
    anim.start()
}
