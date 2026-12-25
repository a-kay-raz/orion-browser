package app.ember.browser.ui

import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PathMeasure
import android.graphics.PorterDuff
import android.graphics.PorterDuffColorFilter
import android.graphics.PorterDuffXfermode
import android.graphics.RectF
import android.graphics.RenderEffect
import android.graphics.RenderNode
import android.graphics.Shader
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.text.Editable
import android.text.InputType
import android.text.TextUtils
import android.text.TextWatcher
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.VelocityTracker
import android.view.View
import android.view.ViewConfiguration
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.view.animation.LinearInterpolator
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import app.ember.browser.R
import android.widget.ListView
import android.widget.TextView
import kotlin.math.abs
import kotlin.math.acos
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin
import kotlin.math.PI
import kotlin.math.min

enum class Face {
    IDLE, MINI, MEDIA, DOWNLOAD, FLASH, ASK, FIND, ADDRESS, SHIELD, ACTIONS;
    val big get() = this == ASK || this == FIND || this == ADDRESS || this == SHIELD || this == ACTIONS
}

/** One button in the quick-actions grid. [on] = active toggle state; [longCmd] = optional long-press command. */
data class Action(
    val id: String,
    val label: String,
    val icon: Int,
    val on: Boolean = false,
    val longCmd: String? = null,
)

/** Structured payload for the redesigned bottom-sheet menus (Webpage & Home). */
data class MenuSpec(
    val title: String,
    val onPage: Boolean,
    val favicon: Bitmap? = null,
    val secure: Boolean = false,
    val shieldActive: Boolean = false,
    val showShield: Boolean = false,
    val textZoom: Int? = null,
    val page1: List<Action> = emptyList(),
    val page2: List<Action> = emptyList(),
    val showReload: Boolean = true,
    val showShareCopy: Boolean = true,
    val showNewTab: Boolean = true,
)

interface IslandHost {
    fun islandAddressChanged(text: String)
    fun islandAddressSubmit(text: String)
    fun islandSwipeTab(dir: Int)
    fun islandOpenTabs()
    /** Pill swiped down: save the page for later, or (on home) search. */
    fun islandSwipeDown()
    fun islandMediaToggle()
    fun islandMediaTap()
    fun islandDownloadTap()
    fun islandCommand(id: String)
    fun islandFind(text: String)
    fun islandFindNext(forward: Boolean)
    fun islandFindClosed()
    fun islandShieldToggleSite()
    fun islandShieldUpdate()
    fun islandFaceChanged(face: Face)
    fun islandEngineTap()
    /** Hold on the pill: the host answers with [Island.openActions]. */
    fun islandOpenActions()
    /** The pill's back (-1) / forward (+1) arrows. */
    fun islandNav(dir: Int)
    /** Quick actions' text size stepper: -1 smaller, +1 bigger, 0 back to 100%. Returns the new size. */
    fun islandTextSize(step: Int): Int
    /** Kyant0 backdrop: a PixelCopy sample of the page by the island (async),
     *  or null for drawn glass. */
    fun islandBackdrop(island: Island, cb: (KyantGlass.Sample?) -> Unit)
    /** Optional swipe-up-and-hold Space fan hooks (default no-ops). */
    fun islandCanSpaceFan(): Boolean = false
    fun islandSpaceFanStart(fingerRawX: Float, fingerRawY: Float): Boolean = false
    fun islandSpaceFanMove(rawX: Float, rawY: Float) {}
    fun islandSpaceFanEnd(rawX: Float, rawY: Float, cancelled: Boolean) {}
    /** Pinned-to-toolbar extension icon tapped beside the pill. */
    fun islandPinnedExtTap(id: String) {}
    /** The "+N" overflow button beside the pill: list the rest. */
    fun islandPinnedExtOverflow() {}
}

/** One pinned extension on the toolbar row beside the pill. */
data class PinnedExtItem(
    val id: String,
    val title: String,
    val icon: Bitmap?,
    val badge: String,
    val badgeColor: Int,
    val enabled: Boolean,
)

/**
 * The Ember Island: one slim capsule at the bottom that morphs into whatever is needed
 * (address bar, find, shield, prompts, media, downloads). "( )" brackets either side hint
 * that it can be swiped to change tabs. Layout: [ ( ] [ island ] [ bubble ] [ + ] [ ) ].
 */
@SuppressLint("ViewConstructor", "SetTextI18n")
class Island(ctx: Context, private val host: IslandHost) : LinearLayout(ctx) {

    var face = Face.IDLE; private set
    private val main = Handler(Looper.getMainLooper())
    private val imm = ctx.getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager

    // state
    private var siteColor = Palette.ACCENT
    private var incognito = false
    private var readingMini = false
    private var mediaOn = false
    private var downloadOn = false
    private var pendingAsk: ((Boolean) -> Unit)? = null
    private data class AskReq(val icon: String, val title: String, val sub: String, val no: String?, val yes: String, val timeoutMs: Long, val cb: (Boolean) -> Unit)
    private val askQueue = ArrayDeque<AskReq>()
    private var pendingCmd: Runnable? = null
    private var available = 0
    private var flashWidth = 0f

    // ------------------------------------------------------------------ the capsule
    inner class Card(c: Context) : FrameLayout(c) {
        var curW = 0f; var curH = 0f
        val bg = pillBg(c)
        var loading = false
            set(v) {
                if (field == v) return
                field = v
                if (v) loader.start() else { loader.cancel(); invalidate() }
            }
        private var phase = 0f
        private val loader = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 1100; repeatCount = ValueAnimator.INFINITE; interpolator = LinearInterpolator()
            addUpdateListener { phase = it.animatedValue as Float; invalidate() }
        }
        private val path = Path(); private val seg = Path(); private val pm = PathMeasure(); private val r = RectF()
        private var pathW = 0; private var pathH = 0; private var pathR = -1f; private var pathLen = 0f
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND }

        init {
            background = bg
            outlineProvider = object : android.view.ViewOutlineProvider() {
                override fun getOutline(v: View, o: android.graphics.Outline) =
                    o.setRoundRect(0, 0, v.width, v.height, bg.cornerRadius)
            }
            clipToOutline = true
            elevation = c.dp(8f)
            if (Build.VERSION.SDK_INT >= 28 && Palette.light) {
                outlineAmbientShadowColor = Color.TRANSPARENT
                outlineSpotShadowColor = Color.TRANSPARENT
            }
        }

        override fun onDetachedFromWindow() {
            super.onDetachedFromWindow()
            loader.cancel()
        }

        fun applySize() {
            val lp = layoutParams ?: return
            lp.width = curW.toInt(); lp.height = curH.toInt()
            bg.cornerRadius = if (face == Face.ACTIONS || face == Face.SHIELD) min(dp(28f), curH / 2)
                else if (face.big) min(dp(Kit.R_GROUP), curH / 2) else curH / 2
            invalidateOutline()  // the clip must follow the new radius, not the old face's
            idleFill.radius = bg.cornerRadius; miniFill.radius = bg.cornerRadius; dlFill.radius = bg.cornerRadius
            layoutParams = lp
        }

        override fun dispatchDraw(c: Canvas) {
            super.dispatchDraw(c)
            if (!loading || face.big) return
            val s = dp(2.2f)
            val rad = bg.cornerRadius - s / 2
            if (width != pathW || height != pathH || rad != pathR) {
                pathW = width; pathH = height; pathR = rad
                if (width <= 0 || height <= 0) { pathLen = 0f; return }
                r.set(s / 2, s / 2, width - s / 2, height - s / 2)
                path.reset(); path.addRoundRect(r, rad, rad, Path.Direction.CW)
                pm.setPath(path, false)
                pathLen = pm.length
            }
            if (pathLen <= 0f) return
            paint.strokeWidth = s
            paint.color = loaderColor()
            val segLen = pathLen * 0.22f
            val start = phase * pathLen
            seg.reset()
            if (start + segLen <= pathLen) pm.getSegment(start, start + segLen, seg, true)
            else { pm.getSegment(start, pathLen, seg, true); pm.getSegment(0f, start + segLen - pathLen, seg, true) }
            c.drawPath(seg, paint)
        }

        override fun onInterceptTouchEvent(e: MotionEvent) = !face.big

        @SuppressLint("ClickableViewAccessibility")
        override fun onTouchEvent(e: MotionEvent): Boolean {
            if (face.big) return super.onTouchEvent(e)
            gesture(e)
            return true
        }
    }

    /** The pill's effective background is light (white/paper theme): ink must be black.
     *  Incognito on a light theme stays dark, and Glass is opaque dark tint on any page. */
    private val pillLight get() = Palette.light && !incognito

    private fun loaderColor(): Int {
        val c = siteColor
        val l = Kit.luminance(c)
        return if (!pillLight && l < 0.3) cols[3] else if (pillLight && l > 0.8) cols[3] else c
    }

    /**
     * Loading wash colour: the page's own colour (theme-color, else the host colour),
     * hue kept, lightness/saturation nudged only as far as needed to read on the pill —
     * lifted on a dark pill, deepened on a light one. A grey/white/black page has no hue
     * to match, so it gets a neutral that contrasts with the pill instead of vanishing.
     */
    private fun progressColor(): Int {
        val hsv = FloatArray(3)
        Color.colorToHSV(siteColor, hsv)
        if (hsv[1] < 0.18f) return if (pillLight) 0xFF3F3F46.toInt() else 0xFFD8D8DE.toInt()
        hsv[1] = hsv[1].coerceAtLeast(0.55f)
        hsv[2] = if (pillLight) hsv[2].coerceIn(0.45f, 0.80f) else hsv[2].coerceIn(0.65f, 1f)
        return Color.HSVToColor(hsv)
    }

    /** Wash colour + alpha in one place; refreshed on site change and ink flip.
     *  Glass runs it far softer with a feathered edge: at full strength the
     *  neutral wash read as a solid grey half-pill with a hard vertical
     *  split and killed the text bleed under it. */
    private fun refreshProgressColor() {
        val c = progressColor()
        idleFill.color = Color.argb(if (Palette.glass) 0x59 else 0xA6, Color.red(c), Color.green(c), Color.blue(c))
        idleFill.featherPx = if (Palette.glass) dp(36f) else 0f
    }

    val card = Card(ctx)

    /** Pill surface: the Glass drawable in Glass theme only; other themes keep
     *  their plain fill + hairline border (no glass effect leaks across). */
    private fun pillBg(c: Context): android.graphics.drawable.GradientDrawable =
        if (Palette.glass) Glass(c.dp(1f)).apply { setColor(Palette.SOLID) }
        else android.graphics.drawable.GradientDrawable().apply {
            setColor(Palette.SOLID); setStroke(c.dp(1f).toInt().coerceAtLeast(1), Palette.BORDER)
        }

    // Kyant0 blurred backdrop under the pill / bubble / plus (Glass theme only).
    // Pill family gets the light live blur (behind UI visible); expanded
    // menu/dialog faces freeze it at blur-theme strength, dialogs are drawn.
    private val cardBackdrop = KyantBackdrop(ctx)
    private val bubbleBackdrop = KyantBackdrop(ctx)
    private val plusBackdrop = KyantBackdrop(ctx)
    private val mediaBackdrop = KyantBackdrop(ctx)
    private var backdropActive = false
    private var backdropBusy = false
    private var backdropDirty = false
    private var backdropLooping = false
    private var lastScrollAt = 0L
    // Live while the page moves: a capture every 50ms during scroll (the old
    // fixed 700ms tick is why the blurred UI lagged behind the scroll), one
    // last capture when it settles, then nothing until the next scroll, face
    // change or tab switch — a still page costs no captures.
    private val backdropTick = object : Runnable {
        override fun run() {
            // Menu/dialog face open: blur theme only, not live — the loop
            // stops and the last frame stays frozen under the drawn tint.
            if (face.big) { backdropLooping = false; return }
            sampleBackdrop()
            if (SystemClock.uptimeMillis() - lastScrollAt < 300) main.postDelayed(this, 50)
            else {
                backdropLooping = false
                scheduleBackdrop(60)  // one final frame at the settled position
            }
        }
    }
    private val backdropSettle = Runnable { sampleBackdrop() }
    private var lastCaptureAt = 0L

    // Collapse guard (Glass only): closing a menu/dialog face used to drop
    // the hard blur, raise the backdrop strength and lighten the tint the
    // moment the face changed, while the card was still menu-sized and
    // springing down — page text formed readable through the still-big
    // surface for the whole collapse. The guard keeps the expanded face's
    // hard blur, low strength and dark tint until the card is pill-sized
    // again; only then does the idle pill's halka live blur fade back in.
    private var collapseGuard = false
    private var collapseGuardAt = 0L
    private val releaseCollapse = object : Runnable {
        override fun run() {
            if (!collapseGuard) return
            val settled = card.curH <= dp(PILL_H + 6f) && card.curW <= target(face).first + dp(24f)
            if (!settled && SystemClock.uptimeMillis() - collapseGuardAt < 700) {
                postOnAnimation(this); return
            }
            collapseGuard = false
            cardBackdrop.hardBlur = face.big
            tintCard()
            if (Palette.glass) {
                cardBackdrop.fadeToAlpha(backdropAlpha())
                bubbleBackdrop.fadeToAlpha(pillBackdropAlpha())
                plusBackdrop.fadeToAlpha(pillBackdropAlpha()); mediaBackdrop.fadeToAlpha(pillBackdropAlpha())
            }
            scheduleBackdrop(60)  // fresh frame at the settled pill size
        }
    }

    /** Page is scrolling: keep the pill backdrop live until it settles.
     *  The settle capture is re-armed on every scroll, so one final frame
     *  always lands after the page stops — before, a capture still in
     *  flight at the last tick could leave the backdrop stale by the last
     *  scroll delta. No live loop while a menu/dialog face is open. */
    private var lastBackdropArmAt = 0L

    fun pageScrolled() {
        if (!Palette.glass || !KyantGlass.supported || incognito || face.big) return
        val now = SystemClock.uptimeMillis()
        lastScrollAt = now
        // Touch-move + WebView scroll fire this per event; re-arming the settle
        // timer every time was pure main-thread churn. The tick loop re-arms the
        // final settle frame itself when scrolling stops.
        if (now - lastBackdropArmAt >= 160) {
            lastBackdropArmAt = now
            scheduleBackdrop(340)
        }
        if (!backdropLooping) { backdropLooping = true; main.post(backdropTick) }
    }

    private fun scheduleBackdrop(delayMs: Long) {
        if (!Palette.glass || !KyantGlass.supported) return
        main.removeCallbacks(backdropSettle)
        main.postDelayed(backdropSettle, delayMs)
    }
    private val brL = BracketView(ctx, true)
    private val brR = BracketView(ctx, false)
    private val mediaBtn = FrameLayout(ctx)
    private val mediaBtnThumb = FavView(ctx, PILL_H - 8f, (PILL_H - 8f) / 2f, 13f)
    private val mediaBtnScrim = View(ctx).apply {
        background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(0x66000000) }
    }
    private val mediaBtnIcon = icon(R.drawable.ic_play, 16f, Color.WHITE)
    private val bubbleRing = RingView(ctx)
    private val bubble = FrameLayout(ctx)
    /** New tab: a small round twin of the pill on its right (hold = incognito). */
    private val plus = FrameLayout(ctx)
    /** Where the + sits on screen (its centre), or null when it's tucked away. */
    fun plusCenter(): IntArray? {
        if (!plus.isShown || plus.width == 0 || plus.alpha < 0.5f) return null
        val p = IntArray(2); plus.getLocationOnScreen(p)
        return intArrayOf(p[0] + plus.width / 2, p[1] + plus.height / 2)
    }
    private val plusIcon = ImageView(ctx).apply { setImageResource(R.drawable.ic_plus) }
    // Pinned extensions: round twins of the + on the pill's left. At most
    // three show; the rest sit behind a "+N" overflow button so the pill
    // itself never gets squeezed.
    private val pinRow = LinearLayout(ctx)
    private var pinItems: List<PinnedExtItem> = emptyList()
    private var pinSig = ""
    private val pinButtons = ArrayList<FrameLayout>()
    private val pinBackdrops = ArrayList<KyantBackdrop>()

    private fun pinVisibleCount() = minOf(3, pinItems.size) + if (pinItems.size > 3) 1 else 0
    private fun pinWidth() = if (pinItems.isEmpty()) 0f else pinVisibleCount() * dp(PILL_H + 6f)

    /** Host pushes the pinned list (already filtered: running + incognito-allowed).
     *  Rebuilds only when something actually changed — no flicker on refresh. */
    fun setPinnedExts(items: List<PinnedExtItem>) {
        val sig = items.joinToString("|") { "${it.id}:${it.badge}:${it.badgeColor}:${it.enabled}:${it.icon?.hashCode()}" }
        if (sig == pinSig) { updatePinRow(); return }
        pinSig = sig; pinItems = items
        pinRow.removeAllViews(); pinButtons.clear(); pinBackdrops.clear()
        for (item in items.take(3)) pinRow.addView(pinButton(item))
        if (items.size > 3) pinRow.addView(pinOverflowButton(items.size - 3))
        updatePinRow()
        if (!face.big) resize()
        scheduleBackdrop(60)
    }

    private fun pinButton(item: PinnedExtItem): FrameLayout {
        val b = FrameLayout(context)
        b.background = pillBg(context).apply { cornerRadius = dp(PILL_H / 2) }
        b.elevation = dp(7f)
        // Clip only the backdrop to the circle, never the whole button: the
        // badge sits in the top-end corner, where a circular clip on the
        // button itself sheared the counting number off (uBlock's badge).
        val bd = KyantBackdrop(context); pinBackdrops += bd
        bd.clipRound(dp(PILL_H / 2))
        b.addView(bd, FrameLayout.LayoutParams(-1, -1))
        val img = ImageView(context)
        if (item.icon != null) img.setImageBitmap(item.icon)
        else {
            img.setImageResource(R.drawable.ic_extensions)
            img.imageTintList = android.content.res.ColorStateList.valueOf(Palette.INK)
        }
        img.scaleType = ImageView.ScaleType.FIT_CENTER
        // Smaller logo (16dp, was 20) so logo and badge both read whole;
        // with a badge it also steps down-start, clear of the counting pill.
        if (item.badge.isNotBlank()) { img.translationX = -dp(2.5f); img.translationY = dp(2.5f) }
        b.addView(img, FrameLayout.LayoutParams(dpi(16f), dpi(16f), Gravity.CENTER))
        if (item.badge.isNotBlank()) {
            val badge = TextView(context).apply {
                text = item.badge.take(4); textSize = 8f; gravity = Gravity.CENTER
                typeface = Kit.BOLD; includeFontPadding = false; setSingleLine()
                setTextColor(Color.WHITE)
                background = GradientDrawable().apply {
                    cornerRadius = dp(6f)
                    setColor(if (item.badgeColor != 0) item.badgeColor else 0xFFE5534B.toInt())
                    setStroke(dpi(1f).coerceAtLeast(1), Palette.SOLID)
                }
                setPadding(dpi(2.5f), dpi(0.5f), dpi(2.5f), dpi(0.5f))
                minWidth = dpi(13f)
            }
            b.addView(badge, FrameLayout.LayoutParams(-2, -2, Gravity.TOP or Gravity.END).apply {
                topMargin = dpi(2f); marginEnd = dpi(2f)
            })
        }
        b.contentDescription = item.title
        b.alpha = if (item.enabled) 1f else 0.35f
        b.setOnTouchListener(pressSpring)
        b.setOnClickListener { if (item.enabled) { Haptics.tap(it); host.islandPinnedExtTap(item.id) } }
        b.layoutParams = LayoutParams(dpi(PILL_H), dpi(PILL_H)).apply { marginEnd = dpi(6f) }
        pinButtons += b
        return b
    }

    private fun pinOverflowButton(extra: Int): FrameLayout {
        val b = FrameLayout(context)
        b.background = pillBg(context).apply { cornerRadius = dp(PILL_H / 2) }
        b.elevation = dp(7f); b.clipRound(dp(PILL_H / 2))
        val bd = KyantBackdrop(context); pinBackdrops += bd
        b.addView(bd, FrameLayout.LayoutParams(-1, -1))
        val label = TextView(context).apply {
            text = "+$extra"; textSize = 12f; gravity = Gravity.CENTER
            typeface = Kit.BOLD; includeFontPadding = false; setTextColor(Palette.INK)
        }
        b.addView(label, FrameLayout.LayoutParams(-2, -2, Gravity.CENTER))
        b.contentDescription = "More pinned extensions"
        b.setOnTouchListener(pressSpring)
        b.setOnClickListener { Haptics.tap(it); host.islandPinnedExtOverflow() }
        b.layoutParams = LayoutParams(dpi(PILL_H), dpi(PILL_H)).apply { marginEnd = dpi(6f) }
        pinButtons += b
        return b
    }

    /** Pins ride with the + faces only; panels/mini keep the full row. */
    private fun updatePinRow() {
        val show = plusOn(face) && pinItems.isNotEmpty()
        val want = if (show) VISIBLE else GONE
        if (pinRow.visibility != want) pinRow.visibility = want
    }

    private val W = Spring.prop<Card>("w", { it.curW }, { v, x -> v.curW = x; v.applySize() })
    private val H = Spring.prop<Card>("h", { it.curH }, { v, x -> v.curH = x; v.applySize() })

    // ------------------------------------------------------------------ faces
    private val faces = HashMap<Face, View>()

    // idle
    // One UI 9.5: a wide rounded tile that almost fills the pill's height
    // bare: website/search logo only in the nav bar, no rounded box around it
    private val idleFav = FavView(ctx, TILE_H, 8f, 13f, widthDp = TILE_W).apply { bare = true }
    /** Subtle Space accent dot tucked on the tile's bottom-end corner when in a non-default Space. */
    private val spaceDot = View(ctx).apply {
        visibility = GONE
        background = GradientDrawable().apply { shape = GradientDrawable.OVAL }
    }
    private var activeSpaceColor: Int? = null
    // the Now Bar's title runs off the end and fades instead of "…"
    // funky title: Unbounded (the clock's font), centred on the whole pill; the logo stays left
    private val idleText = FunkyText(ctx).apply {
        textSize = 13.5f; setTextColor(Palette.INK); setSingleLine(); includeFontPadding = false
        fade(); gravity = Gravity.CENTER; typeface = Kit.FUNKY; letterSpacing = 0.02f
    }
    // Single navigation arrow on the right of the idle pill: tap/swipe-left = back, swipe-right/hold = forward.
    private val navBack = icon(R.drawable.ic_nav_chevron, 19f).apply { rotation = 180f; scaleType = ImageView.ScaleType.FIT_CENTER }
    private val navTile = FrameLayout(ctx).apply {
        // No box behind the back arrow in any theme: just the plain icon in the pill.
        // The tile keeps its size, so the tap area and press spring stay as they were.
        contentDescription = "Back or forward"
        addView(navBack, FrameLayout.LayoutParams(dpi(19f), dpi(19f), Gravity.CENTER))
    }
    /** Download progress: the whole idle pill fills from the left. */
    private val idleFill = FillView(ctx)
    private val idleFillOut = Runnable {
        idleFill.animate().alpha(0f).setDuration(500).withEndAction { idleFill.p = 0f; idleFill.alpha = 1f }.start()
    }
    private var canBack = false
    private var canForward = false
    // mini
    // mini (while reading): the same One UI pill, just smaller — small wide tile + bold label
    private val miniFav = FavView(ctx, 20f, 6f, 10f, widthDp = 40f).apply { bare = true }
    private val miniText = label(11f, Palette.INK, true).apply { fade(); typeface = Kit.FUNKY }
    /** Reading progress: the mini pill fills with the site's colour from left to right. */
    private val miniFill = FillView(ctx)
    /** Open tabs, in a little outlined square on the right of the mini pill (Chrome's tab button). */
    private val miniTabs = TextView(ctx).apply {
        textSize = 9.5f; setTextColor(Palette.INK); typeface = Kit.FUNKY; gravity = Gravity.CENTER; includeFontPadding = false
        background = GradientDrawable().apply { cornerRadius = dp(6f); setStroke(dpi(1.6f), Palette.INK) }
        layoutParams = LayoutParams(dpi(20f), dpi(20f))
    }
    // media
    private val mediaThumb = FavView(ctx, TILE_H, 8f, 13f, widthDp = TILE_W).apply { bare = true }
    private val mediaTitle = label(14f, Palette.INK, true)
    private val playIcon = icon(R.drawable.ic_pause, 18f)
    private val playBtn = FrameLayout(ctx).apply {
        contentDescription = "Play or pause"
        background = if (Palette.glass) Glass(dp(1f), rim = true).apply { setColor(Palette.RAISED); cornerRadius = dp(15f) }
            else rounded(Palette.RAISED, dp(15f))
        addView(playIcon, FrameLayout.LayoutParams(dpi(15f), dpi(15f), Gravity.CENTER))
        layoutParams = LayoutParams(dpi(30f), dpi(30f))
    }
    // download
    // download: same filling pill as reading — tile, file name, percentage
    private val dlFill = FillView(ctx)
    private val dlTile = FavView(ctx, TILE_H, 8f, 13f, widthDp = TILE_W)
    private val dlTitle = label(13.5f, Palette.SOFT, true)
    private val dlPct = label(15f, Palette.INK, true)
    // flash
    private val flashText = label(13f, Palette.INK, true).apply {
        gravity = Gravity.CENTER
        typeface = Kit.FUNKY
        letterSpacing = 0.01f
    }
    private val flashIcon = icon(R.drawable.ic_check, 17f)
    // ask
    private val askIcon = FrameLayout(ctx)
    private val askGlyph = icon(R.drawable.ic_bell, 20f)
    private val askText = label(16f, Color.WHITE, true).apply { gravity = Gravity.CENTER }
    private val askTitle = label(15f, Palette.INK, true)
    private val askSub = label(12.5f, Palette.SOFT, true).apply {
        isSingleLine = false; maxLines = 4; setLineSpacing(0f, 1.15f)
    }
    private val askNo = pillButton("Block", false)
    private val askYes = pillButton("Allow", true)
    // find
    val findInput = field("Find in page")
    private val findCount = label(12f, Palette.SOFT, true)
    // address
    val addressInput = field("Search or type a site")
    val suggestList = ListView(ctx)
    // the search field is a twin of the idle pill: same height, same logo in the same place,
    // bare — the search-engine logo alone, no rounded box around it
    private val engineBtn = FavView(ctx, TILE_H, 8f, 13f, widthDp = TILE_W).apply { bare = true }
    private val addrBg = pillBg(ctx)
    private var suggestCount = 0
    /** On the home tab the idle face shows the search engine; tapping it switches engines. */
    var engineOnIdle = false
    private val chips = LinearLayout(ctx)
    // shield
    private val shTitle = label(12f, Palette.SOFT, true)
    private val shIcon = icon(R.drawable.ic_shield, 15f)
    // quick actions (redesigned bottom-sheet menu)
    private val actionBody = LinearLayout(ctx).apply { orientation = VERTICAL }
    private var menuTargetH = 0f
    private var menuCopyReset: Runnable? = null
    private var chipScroll: HorizontalScrollView? = null
    private val shStats = Array(3) { label(20f, Palette.ACCENT, true).apply { gravity = Gravity.CENTER } }
    private val shLabels = Array(3) { label(11f, Palette.SOFT, false).apply { gravity = Gravity.CENTER } }
    private val shToggle = pillButton("Turn off here", false)
    private val shUpdate = pillButton("Update lists", true)

    private fun clearLightShadow(v: View) {
        if (Build.VERSION.SDK_INT >= 28 && Palette.light) {
            v.outlineAmbientShadowColor = Color.TRANSPARENT
            v.outlineSpotShadowColor = Color.TRANSPARENT
        }
    }

    init {
        orientation = HORIZONTAL
        gravity = Gravity.CENTER
        clipChildren = false; clipToPadding = false

        addView(brL, LayoutParams(dpi(7f), dpi(24f)).apply { marginEnd = dpi(5f) })
        pinRow.orientation = HORIZONTAL; pinRow.gravity = Gravity.CENTER_VERTICAL
        pinRow.visibility = GONE
        addView(pinRow, LayoutParams(-2, dpi(PILL_H)))
        mediaBtn.background = pillBg(ctx).apply { cornerRadius = dp(PILL_H / 2) }
        mediaBtn.elevation = dp(8f); mediaBtn.clipRound(dp(PILL_H / 2))
        clearLightShadow(mediaBtn)
        mediaBtn.addView(mediaBackdrop, FrameLayout.LayoutParams(-1, -1))
        mediaBtn.addView(mediaBtnThumb, FrameLayout.LayoutParams(dpi(PILL_H - 8f), dpi(PILL_H - 8f), Gravity.CENTER))
        mediaBtn.addView(mediaBtnScrim, FrameLayout.LayoutParams(dpi(PILL_H - 8f), dpi(PILL_H - 8f), Gravity.CENTER))
        mediaBtn.addView(mediaBtnIcon, FrameLayout.LayoutParams(dpi(16f), dpi(16f), Gravity.CENTER))
        mediaBtn.contentDescription = "Play or pause media"
        mediaBtn.visibility = GONE
        mediaBtn.setOnTouchListener { v, e ->
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> { v.spring(Spring.SCALE_X, 0.9f); v.spring(Spring.SCALE_Y, 0.9f) }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> { v.spring(Spring.SCALE_X, 1f); v.spring(Spring.SCALE_Y, 1f) }
            }
            false
        }
        mediaBtn.setOnClickListener { Haptics.tap(it); host.islandMediaToggle() }
        mediaBtn.setOnLongClickListener { Haptics.long(it); host.islandMediaTap(); true }
        addView(mediaBtn, LayoutParams(dpi(PILL_H), dpi(PILL_H)).apply { marginEnd = dpi(8f) })
        card.addView(cardBackdrop, FrameLayout.LayoutParams(-1, -1))
        addView(card, LayoutParams(dpi(280f), dpi(PILL_H)))
        bubble.contentDescription = "Downloads"
        bubble.background = pillBg(ctx).apply { cornerRadius = dp(PILL_H / 2) }; bubble.elevation = dp(8f); bubble.clipRound(dp(PILL_H / 2))
        clearLightShadow(bubble)
        bubble.addView(bubbleBackdrop, FrameLayout.LayoutParams(-1, -1))
        bubble.addView(bubbleRing, FrameLayout.LayoutParams(dpi(30f), dpi(30f), Gravity.CENTER))
        bubble.visibility = GONE
        bubble.setOnClickListener { Haptics.tap(it); host.islandDownloadTap() }
        addView(bubble, LayoutParams(dpi(PILL_H), dpi(PILL_H)).apply { marginStart = dpi(8f) })
        // just under the pill (elevation 7 < 8), so the drop is born from inside the pill's end
        plus.background = pillBg(ctx).apply { cornerRadius = dp(PILL_H / 2) }; plus.elevation = dp(7f); plus.clipRound(dp(PILL_H / 2))
        clearLightShadow(plus)
        plus.addView(plusBackdrop, FrameLayout.LayoutParams(-1, -1))
        plusIcon.imageTintList = android.content.res.ColorStateList.valueOf(Palette.INK)
        plus.visibility = INVISIBLE
        plus.addView(plusIcon, FrameLayout.LayoutParams(dpi(18f), dpi(18f), Gravity.CENTER))
        plus.contentDescription = "New tab"
        plus.setOnTouchListener { v, e ->
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> { val s = if (Palette.glass) 1.06f else 0.9f
                    v.spring(Spring.SCALE_X, s, 340f, 0.72f); v.spring(Spring.SCALE_Y, s, 340f, 0.72f) }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> { v.spring(Spring.SCALE_X, 1f, 225f, 0.48f); v.spring(Spring.SCALE_Y, 1f, 225f, 0.48f) }
            }
            false
        }
        plus.setOnClickListener { Haptics.tap(it); host.islandCommand(if (scanMode) "scan" else "newtab") }
        plus.setOnLongClickListener { Haptics.long(it); host.islandCommand("plusmenu"); true }
        addView(plus, LayoutParams(dpi(PILL_H), dpi(PILL_H)).apply { marginStart = -dpi(PILL_H) })
        setWillNotDraw(false)
        postDelayed({ updatePlus() }, 420)  // after the window opens, so the drip is seen
        addView(brR, LayoutParams(dpi(7f), dpi(24f)).apply { marginStart = dpi(5f) })

        buildFaces()
        faces.values.forEach { it.visibility = INVISIBLE; it.alpha = 0f }
        faces[Face.IDLE]!!.apply { visibility = VISIBLE; alpha = 1f }
        val (w, h) = target(Face.IDLE)
        card.curW = w; card.curH = h
        post { card.applySize() }
    }

    // ------------------------------------------------------------------ building

    private fun TextView.fade() {
        ellipsize = null; isHorizontalFadingEdgeEnabled = true; setFadingEdgeLength(dpi(18f))
    }

    private fun label(sp: Float, color: Int, bold: Boolean = false) = TextView(context).apply {
        textSize = sp; setTextColor(color); setSingleLine(); ellipsize = TextUtils.TruncateAt.END
        typeface = if (bold) Kit.BOLD else Kit.REGULAR
        includeFontPadding = false
    }

    private fun icon(res: Int, sizeDp: Float, color: Int = Palette.INK) = ImageView(context).apply {
        setImageResource(res); imageTintList = android.content.res.ColorStateList.valueOf(color)
        layoutParams = LayoutParams(dpi(sizeDp), dpi(sizeDp))
    }

    private fun iconButton(res: Int, sizeDp: Float, filled: Boolean = true) = FrameLayout(context).apply {
        if (filled) background = rounded(Palette.RAISED, dp(sizeDp / 2))
        addView(icon(res, sizeDp * 0.52f), FrameLayout.LayoutParams(dpi(sizeDp * 0.52f), dpi(sizeDp * 0.52f), Gravity.CENTER))
        layoutParams = LayoutParams(dpi(sizeDp), dpi(sizeDp))
        setOnTouchListener(pressSpring)
    }

    private fun pillButton(text: String, primary: Boolean) = TextView(context).apply {
        this.text = text; gravity = Gravity.CENTER; textSize = 14f
        typeface = Kit.BOLD
        setTextColor(if (primary) Palette.ON_ACCENT else Palette.INK)
        background = rounded(if (primary) Palette.ACCENT else Palette.RAISED, dp(21f))
        setOnTouchListener(pressSpring)
    }

    private fun field(hint: String) = EditText(context).apply {
        this.hint = hint; setHintTextColor(Palette.SOFT); setTextColor(Palette.INK); textSize = 15f
        background = null; setSingleLine(); setPadding(0, 0, 0, 0)
        typeface = Kit.BOLD
        imeOptions = EditorInfo.IME_FLAG_NO_EXTRACT_UI
    }

    /** Buttons squish under the finger; in Glass they swell like Netvio's viscoelastic
     *  droplet (press spring 340/0.72, release recoil 225/0.48), capped below Netvio's
     *  1.075/1.15 so the pill never covers the page text it floats over. */
    @SuppressLint("ClickableViewAccessibility")
    private val pressSpring = OnTouchListener { v, e ->
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> { val s = if (Palette.glass) 1.05f else 0.94f
                v.spring(Spring.SCALE_X, s, 340f, 0.72f); v.spring(Spring.SCALE_Y, s, 340f, 0.72f) }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                v.spring(Spring.SCALE_X, 1f, 225f, 0.48f); v.spring(Spring.SCALE_Y, 1f, 225f, 0.48f) }
        }
        false
    }

    private fun twoLine(a: TextView, b: TextView) = LinearLayout(context).apply {
        orientation = VERTICAL
        addView(a); addView(b, LayoutParams(-2, -2).apply { topMargin = dpi(2f) })
    }

    private fun row(l: Float, r: Float, vararg views: View) = LinearLayout(context).apply {
        orientation = HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; setPadding(dpi(l), 0, dpi(r), 0)
        views.forEach { addView(it) }
    }

    private fun gap(dpW: Float) = View(context).apply { layoutParams = LayoutParams(dpi(dpW), 1) }
    private fun grow(v: View) = v.apply { layoutParams = LayoutParams(0, -2, 1f) }

    private fun addFace(f: Face, v: View) {
        faces[f] = v
        card.addView(v, FrameLayout.LayoutParams(-1, -1))
    }

    private fun buildFaces() {
        // idle: [fav] host · title
        addFace(Face.IDLE, FrameLayout(context).apply {
            addView(idleFill, FrameLayout.LayoutParams(-1, -1))
            addView(idleText, FrameLayout.LayoutParams(-1, -1).apply { leftMargin = dpi(TEXT_L); rightMargin = dpi(textR()) })
            addView(idleFav, FrameLayout.LayoutParams(dpi(TILE_W), dpi(TILE_H), Gravity.START or Gravity.CENTER_VERTICAL).apply { leftMargin = dpi(5f) })
            addView(spaceDot, FrameLayout.LayoutParams(dpi(9f), dpi(9f), Gravity.START or Gravity.BOTTOM).apply {
                leftMargin = dpi(5f + TILE_W - 6f); bottomMargin = dpi(4f)
            })
            addView(navTile, FrameLayout.LayoutParams(dpi(TILE_W), dpi(TILE_H), Gravity.END or Gravity.CENTER_VERTICAL).apply { rightMargin = dpi(5f) })
        })

        // mini: tiny capsule with reading progress
        addFace(Face.MINI, FrameLayout(context).apply {
            addView(miniFill, FrameLayout.LayoutParams(-1, -1))
            // a smaller Now Bar: tile + title; reading progress is a soft light filling it from the left
            addView(row(4f, 5f, miniFav, gap(8f), grow(miniText), gap(6f), miniTabs), FrameLayout.LayoutParams(-1, -1))
        })

        // media
        addFace(Face.MEDIA, row(4f, 3f, mediaThumb, gap(10f), grow(mediaTitle.apply { fade() }), gap(8f), playBtn))

        // download
        addFace(Face.DOWNLOAD, FrameLayout(context).apply {
            addView(dlFill, FrameLayout.LayoutParams(-1, -1))
            addView(row(4f, 16f, dlTile, gap(12f), grow(dlTitle), gap(10f), dlPct), FrameLayout.LayoutParams(-1, -1))
        })

        // flash
        addFace(Face.FLASH, LinearLayout(context).apply {
            gravity = Gravity.CENTER; setPadding(dpi(14f), 0, dpi(16f), 0)
            addView(flashIcon); addView(gap(8f))
            addView(flashText, LayoutParams(-2, -2))
        })

        // ask (permissions, open-in-app, downloads)
        addFace(Face.ASK, LinearLayout(context).apply {
            orientation = VERTICAL; setPadding(dpi(14f), dpi(14f), dpi(14f), dpi(14f))
            askIcon.addView(askGlyph, FrameLayout.LayoutParams(dpi(20f), dpi(20f), Gravity.CENTER))
            askIcon.addView(askText, FrameLayout.LayoutParams(-1, -1))
            askIcon.layoutParams = LayoutParams(dpi(44f), dpi(36f))
            addView(row(2f, 2f, askIcon, gap(12f), grow(twoLine(askTitle, askSub))))
            addView(View(context), LayoutParams(1, 0, 1f))
            addView(LinearLayout(context).apply {
                addView(askNo, LayoutParams(0, dpi(42f), 1f))
                addView(gap(8f)); addView(askYes, LayoutParams(0, dpi(42f), 1f))
            })
        })
        askNo.setOnClickListener { answer(false) }
        askYes.setOnClickListener { answer(true) }

        // find
        val findField = row(16f, 12f, grow(findInput), findCount).apply { background = rounded(Palette.RAISED, dp(19f)) }
        val prev = iconButton(R.drawable.ic_chevron_down, 40f, filled = false).apply { rotation = 180f; contentDescription = "Previous match" }
        val next = iconButton(R.drawable.ic_chevron_down, 40f, filled = false).apply { contentDescription = "Next match" }
        val close = iconButton(R.drawable.ic_close, 40f, filled = false).apply { contentDescription = "Close find" }
        addFace(Face.FIND, object : LinearLayout(context) {
            // swipe the find bar: left = next match, right = previous
            private var fx = 0f; private var swiped = false
            override fun onInterceptTouchEvent(e: MotionEvent): Boolean {
                when (e.actionMasked) {
                    MotionEvent.ACTION_DOWN -> { fx = e.rawX; swiped = false }
                    MotionEvent.ACTION_MOVE -> if (!swiped && abs(e.rawX - fx) > dp(48f)) {
                        swiped = true; Haptics.tick(this); host.islandFindNext(e.rawX < fx); return true
                    }
                }
                return false
            }
            @SuppressLint("ClickableViewAccessibility")
            override fun onTouchEvent(e: MotionEvent) = true
        }.apply {
            gravity = Gravity.CENTER_VERTICAL; setPadding(dpi(4f), dpi(4f), dpi(4f), dpi(4f))
            addView(findField, LayoutParams(0, -1, 1f)); addView(prev); addView(next); addView(close)
        })
        findInput.addTextChangedListener(watcher { host.islandFind(it) })
        findInput.setOnEditorActionListener { _, _, _ -> host.islandFindNext(true); true }
        prev.setOnClickListener { Haptics.tick(it); host.islandFindNext(false) }
        next.setOnClickListener { Haptics.tick(it); host.islandFindNext(true) }
        close.setOnClickListener { rest() }

        // address
        suggestList.divider = null
        suggestList.isStackFromBottom = true
        suggestList.selector = rounded(Palette.RAISED, dp(14f))
        suggestList.isVerticalScrollBarEnabled = false
        val chipScroll = HorizontalScrollView(context).apply {
            isHorizontalScrollBarEnabled = false; overScrollMode = OVER_SCROLL_NEVER
            addView(chips)
        }
        addressInput.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
        addressInput.imeOptions = EditorInfo.IME_ACTION_GO or EditorInfo.IME_FLAG_NO_EXTRACT_UI
        addressInput.setSelectAllOnFocus(true)
        val addrClose = FrameLayout(context).apply {
            contentDescription = "Clear or close address bar"
            background = rounded(Palette.RAISED, dp(8f))
            addView(icon(R.drawable.ic_close, 15f), FrameLayout.LayoutParams(dpi(15f), dpi(15f), Gravity.CENTER))
            layoutParams = LayoutParams(dpi(44f), dpi(TILE_H))
            setOnTouchListener(pressSpring)
        }
        engineBtn.setOnTouchListener(pressSpring)
        engineBtn.setOnClickListener { Haptics.tap(it); host.islandEngineTap() }
        addrBg.cornerRadius = dp(PILL_H / 2)
        val addrField = row(5f, 5f, engineBtn, gap(10f), grow(addressInput), addrClose).apply { background = addrBg }
        addFace(Face.ADDRESS, LinearLayout(context).apply {
            orientation = VERTICAL; setPadding(dpi(10f), dpi(12f), dpi(10f), dpi(10f))
            addView(suggestList, LayoutParams(-1, 0, 1f))
            addView(chipScroll, LayoutParams(-1, -2).apply { setMargins(0, dpi(6f), 0, dpi(10f)) })
            this@Island.chipScroll = chipScroll
            addView(addrField, LayoutParams(-1, dpi(PILL_H)))
        })
        addressInput.addTextChangedListener(watcher { if (face == Face.ADDRESS) host.islandAddressChanged(it) })
        addressInput.setOnEditorActionListener { _, id, ev ->
            if (id == EditorInfo.IME_ACTION_GO || ev?.keyCode == KeyEvent.KEYCODE_ENTER) {
                val t = addressInput.text.toString()
                // unchanged short form of the current page ("theverge.com/…") = the full URL
                host.islandAddressSubmit(if (shownAddress.isNotEmpty() && t == shownAddress) currentUrl else t); true
            } else false
        }
        addrClose.setOnClickListener { rest() }

        // shield: matches redesigned menu chrome (drag handle, crisp contrast stats, clear button hierarchy)
        addFace(Face.SHIELD, LinearLayout(context).apply {
            orientation = VERTICAL; setPadding(dpi(14f), dpi(8f), dpi(14f), dpi(14f))
            val handleWrap = LinearLayout(context).apply {
                orientation = VERTICAL
                var gy0 = 0f; var dragging = false
                setOnTouchListener { _, e ->
                    when (e.actionMasked) {
                        MotionEvent.ACTION_DOWN -> { gy0 = e.rawY; dragging = false; true }
                        MotionEvent.ACTION_MOVE -> {
                            val dy = (e.rawY - gy0).coerceAtLeast(0f)
                            if (dy > dp(6f)) dragging = true
                            if (dragging) card.translationY = dy
                            true
                        }
                        MotionEvent.ACTION_UP -> {
                            val dy = e.rawY - gy0
                            if (dragging && dy > dp(48f)) {
                                card.spring(Spring.TY, 0f, 340f, 0.72f); rest()
                            } else card.spring(Spring.TY, 0f, 340f, 0.65f)
                            dragging = false; true
                        }
                        MotionEvent.ACTION_CANCEL -> {
                            card.spring(Spring.TY, 0f, 340f, 0.65f); dragging = false; true
                        }
                        else -> false
                    }
                }
            }
            handleWrap.addView(View(context).apply {
                background = rounded(if (!Palette.light || incognito) 0x47FFFFFF else 0x33000000, dp(2f))
            }, LayoutParams(dpi(36f), dpi(4f)).apply {
                gravity = Gravity.CENTER_HORIZONTAL; topMargin = dpi(2f); bottomMargin = dpi(10f)
            })
            shTitle.isAllCaps = true; shTitle.letterSpacing = 0.08f
            handleWrap.addView(row(4f, 0f, shIcon, gap(7f), grow(shTitle)), LayoutParams(-1, -2).apply { bottomMargin = dpi(12f) })
            addView(handleWrap)

            addView(LinearLayout(context).apply {
                for (i in 0..2) {
                    val box = LinearLayout(context).apply {
                        orientation = VERTICAL; gravity = Gravity.CENTER
                        setPadding(dpi(8f), dpi(12f), dpi(8f), dpi(12f))
                        background = GradientDrawable().apply {
                            setColor(Palette.RAISED)
                            cornerRadius = dp(16f)
                            setStroke(dpi(1f), if (Palette.light) 0x0C000000 else 0x12FFFFFF)
                        }
                        shStats[i].textSize = if (i == 2) 17f else 21f
                        shLabels[i].textSize = 10.5f
                        shLabels[i].setSingleLine()
                        shLabels[i].ellipsize = TextUtils.TruncateAt.END
                        addView(shStats[i])
                        addView(shLabels[i], LayoutParams(-2, -2).apply { topMargin = dpi(4f) })
                    }
                    addView(box, LayoutParams(0, -1, 1f).apply { if (i > 0) marginStart = dpi(8f) })
                }
            }, LayoutParams(-1, dpi(74f)))
            addView(LinearLayout(context).apply {
                addView(shToggle, LayoutParams(0, dpi(46f), 1f))
                addView(gap(8f))
                addView(shUpdate, LayoutParams(0, dpi(46f), 1f))
            }, LayoutParams(-1, -2).apply { topMargin = dpi(12f) })
        })
        // quick actions: bottom-up thumb-ergonomic sheet (Webpage & Home)
        addFace(Face.ACTIONS, actionBody)

        shLabels[0].text = "blocked here"; shLabels[1].text = "blocked in total"; shLabels[2].text = "filter lists"
        shToggle.setOnClickListener { Haptics.confirm(it); host.islandShieldToggleSite(); rest() }
        shUpdate.setOnClickListener { Haptics.confirm(it); host.islandShieldUpdate(); rest() }
    }

    private fun watcher(f: (String) -> Unit) = object : TextWatcher {
        override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
        override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
        override fun afterTextChanged(s: Editable?) = f(s?.toString() ?: "")
    }

    // ------------------------------------------------------------------ sizes & morphing

    private fun target(f: Face): Pair<Float, Float> {
        val sw = resources.displayMetrics.widthPixels.toFloat()
        val mediaW = if (mediaOn && f == Face.IDLE) dp(PILL_H + plusGap) else 0f
        val small = min(sw - dp(70f), dp(300f)) - (if (plusOn(f)) dp(PILL_H + plusGap) + pinWidth() else 0f) - mediaW
        val big = min(sw - dp(24f), dp(440f))
        return when (f) {
            Face.IDLE -> idleWidth(small) to dp(PILL_H)
            Face.MINI -> dp(170f) to dp(28f)
            Face.MEDIA -> (if (downloadOn) small - dp(PILL_H + 8f) else small) to dp(PILL_H)
            Face.DOWNLOAD -> small to dp(PILL_H)
            Face.FLASH -> flashWidth to dp(PILL_H)
            Face.ASK -> {
                val askView = faces[Face.ASK]
                val natural = if (askView != null) {
                    val textW = (big - dp(14f + 14f + 2f + 2f + 44f + 12f)).toInt().coerceAtLeast(dpi(120f))
                    val specW = MeasureSpec.makeMeasureSpec(textW, MeasureSpec.EXACTLY)
                    val specH = MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED)
                    askTitle.measure(specW, specH)
                    askSub.measure(specW, specH)
                    val rowH = maxOf(dpi(36f), askTitle.measuredHeight + dpi(3f) + askSub.measuredHeight)
                    (rowH + dpi(14f + 14f + 12f + 42f + 4f)).toFloat()
                } else dp(122f)
                val max = (if (available > 0) min(dp(340f), available * 0.85f) else dp(300f)).coerceAtLeast(dp(122f))
                big to natural.coerceIn(dp(122f), max)
            }
            Face.FIND -> big to dp(46f)
            Face.ADDRESS -> {
                val max = (if (available > 0) min(dp(380f), available * 0.82f) else dp(340f)).coerceAtLeast(dp(120f))
                val chipsH = if (chipScroll?.visibility == VISIBLE) dp(48f) else 0f
                big to min(max, dp(64f) + chipsH + suggestCount * dp(56f))
            }
            Face.ACTIONS -> {
                val screenCap = resources.displayMetrics.heightPixels * 0.58f
                val max = (if (available > 0) min(screenCap, available * 0.94f) else screenCap).coerceAtLeast(dp(210f))
                val desired = if (menuTargetH > 0f) menuTargetH else dp(260f)
                big to min(max, desired)
            }
            Face.SHIELD -> big to dp(204f)
        }
    }

    /** One UI pill: only as wide as tile + text. */
    private fun idleWidth(max: Float): Float {
        val text = idleText.paint.measureText(idleText.text?.toString() ?: "")
        val minW = if (mediaOn) dp(150f) else dp(220f)
        return (dp(TEXT_L + textR()) + text + dp(4f)).coerceIn(min(minW, max), max)
    }

    private fun setFace(f: Face) {
        val prev = face
        face = f
        if (prev != f) {
            if (prev == Face.FIND) host.islandFindClosed()  // highlights don't outlive the find bar
            stopJellyImmediately()
            if (f == Face.MINI) miniFill.p = readProgress
            faces[prev]?.let { v ->
                v.animate().cancel()
                v.animate().alpha(0f).scaleX(0.96f).scaleY(0.96f).setStartDelay(0).setDuration(110)
                    .withEndAction { if (face != prev) v.visibility = INVISIBLE }.start()
            }
            faces[f]?.let { v ->
                v.animate().cancel()
                v.visibility = VISIBLE; v.alpha = 0f; v.scaleX = 0.96f; v.scaleY = 0.96f
                v.animate().alpha(1f).scaleX(1f).scaleY(1f).setStartDelay(70).setDuration(200).start()
            }
            if (prev.big && !f.big) hideIme()
            host.islandFaceChanged(f)
        }
        if (prev.big != f.big) {
            removeCallbacks(releaseCollapse)
            collapseGuard = Palette.glass && prev.big && !f.big
            if (collapseGuard) {
                collapseGuardAt = SystemClock.uptimeMillis()
                postOnAnimation(releaseCollapse)
            }
        }
        resize()
        updateBrackets()
        updateMediaBtn()
        updateBubble()
        updatePlus()
        updatePinRow()
        tintCard()
        // Menu/dialog face: backdrop strength eases down to the frozen
        // blur-theme level instead of popping, and the blur goes hard the
        // moment the morph starts so page text behind the menu never
        // forms. On close the hard blur, low strength and dark tint all
        // stay until the collapse guard releases at pill size (above) —
        // easing back up only then, never mid-collapse.
        if (prev.big != f.big) cardBackdrop.hardBlur = f.big || collapseGuard
        if (Palette.glass && prev.big != f.big) cardBackdrop.fadeToAlpha(backdropAlpha())
        // Face size changed: re-sample once the morph settles, not mid-spring.
        // One static frame for the expanded face — no live loop while open.
        scheduleBackdrop(420)  // face morph settled
    }

    private var cardColor = 0
    private var tintAnim: ValueAnimator? = null
    private fun tintCard() {
        val to = pillFill(face.big || collapseGuard)
        if (to == cardColor) return
        val from = if (cardColor == 0) to else cardColor
        cardColor = to
        tintAnim?.cancel()
        tintAnim = ValueAnimator.ofArgb(from, to).apply {
            duration = 220
            addUpdateListener { card.bg.setColor(it.animatedValue as Int) }
            start()
        }
    }

    // Brackets only where there is a tab to swipe to, in that tab's colour.
    private var hasPrev = false; private var hasNext = false
    fun setNeighbours(prev: Int?, next: Int?) {
        brL.tint = prev; brR.tint = next
        val p = prev != null; val n = next != null
        if (p != hasPrev || n != hasNext) { hasPrev = p; hasNext = n; updateBrackets() }
    }

    fun refreshGestureSetting() = updateBrackets()

    private fun resize() {
        val (w, h) = target(face)
        val damping = if (face.big) Spring.SMOOTH else Spring.BOUNCY
        card.spring(W, w, Spring.STIFF, damping)
        card.spring(H, h, Spring.STIFF, damping)
    }

    private fun updateBrackets() {
        val big = face.big
        val gesturesOn = app.ember.browser.data.Prefs.pillGestures
        for (b in arrayOf(brL, brR)) {
            val present = gesturesOn && (if (b === brL) hasPrev else hasNext)
            b.spring(Spring.ALPHA, if (big || !present) 0f else if (face == Face.MINI) 0.7f else 1f, Spring.SOFT, Spring.SMOOTH)
            b.spring(Spring.SCALE_X, if (big) 0.4f else 1f)
            b.spring(Spring.SCALE_Y, if (big) 0.4f else if (face == Face.MINI) 0.65f else 1f)
        }
    }

    private fun updateMediaBtn() {
        val show = mediaOn && face == Face.IDLE
        if (show) {
            (mediaBtn.layoutParams as? LayoutParams)?.let { lp ->
                val m = dpi(plusGap)
                if (lp.marginEnd != m) { lp.marginEnd = m; mediaBtn.layoutParams = lp }
            }
        }
        if (show && mediaBtn.visibility != VISIBLE) {
            mediaBtn.visibility = VISIBLE
            mediaBtn.spring(Spring.SCALE_X, 1f, from = 0.3f)
            mediaBtn.spring(Spring.SCALE_Y, 1f, from = 0.3f)
            mediaBtn.spring(Spring.ALPHA, 1f, from = 0f)
        } else if (!show && mediaBtn.visibility == VISIBLE) {
            mediaBtn.visibility = GONE
        }
    }

    private fun updateBubble() {
        val show = downloadOn && face == Face.MEDIA
        if (show && bubble.visibility != VISIBLE) {
            bubble.visibility = VISIBLE
            bubble.spring(Spring.SCALE_X, 1f, from = 0.3f); bubble.spring(Spring.SCALE_Y, 1f, from = 0.3f)
            bubble.spring(Spring.ALPHA, 1f, from = 0f)
        } else if (!show && bubble.visibility == VISIBLE) {
            bubble.visibility = GONE
        }
    }

    private fun plusOn(f: Face) = f == Face.IDLE || f == Face.MEDIA

    // ------------------------------------------------------------------ the + droplet
    // The + is a drop of the pill: it swells out of the pill's right end joined by a liquid neck,
    // the neck thins and snaps, and the drop wobbles round. Hiding pulls it back in.
    // dropT: 0 = inside the pill, 1 = resting beside it (> 1 while it overshoots).
    private var dropT = 0f
    private var dropWant = 0f
    private var dropWob = 0f
    private var joined = false
    private var wobbleFired = false
    private val DROP = Spring.prop<Island>("drop", { it.dropT * K }, { v, x -> v.dropT = x / K; v.applyDrop() })
    private val WOB = Spring.prop<Island>("wob", { it.dropWob * K }, { v, x -> v.dropWob = x / K; v.applyDrop() })
    /** Springs stop below a change of ~1 unit: run these 0..1 values ×1000 so they animate. */
    private val K = 1000f
    private val neck = Path()
    private val neckPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL; color = Palette.SOLID }
    private val rimPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND }
    private val edge = Path(); private val clip = Path(); private val rr = RectF()
    private val dropIn = Path(); private val cardOut = Path()
    private var overPx = 0f

    private fun updatePlus() {
        val want = if (plusOn(face)) 1f else 0f
        if (want == dropWant) return
        dropWant = want
        removeCallbacks(dripWhenPill)
        when {
            want > 0f -> dripWhenPill.run()
            // the pill opening into a panel swallows the drop as fast as the pill grows
            face.big -> spring(DROP, 0f, 900f, 1f)
            else -> spring(DROP, 0f, 420f, 1f)
        }
    }

    /** A panel closing back into the pill: the drop waits until the pill has its own shape again. */
    private val dripWhenPill = object : Runnable {
        override fun run() {
            if (dropWant == 0f) return
            if (card.curH > dp(PILL_H + 6f) || card.curW > target(face).first + dp(24f)) postOnAnimation(this)
            else emerge()
        }
    }

    private fun emerge() {
        wobbleFired = false
        spring(DROP, K, 170f, 0.42f)
    }

    /** Landing on a home tab: the + is pulled back in and drips out again. */
    private var homeKey = -1L
    /** Gap between the pill and the + : roomier on the dark home screen, snug over a (usually light) page. */
    private var plusGap = 8f
    /** On the home page the + has nothing to add (it already is a new tab): it bursts into a QR scanner. */
    private var scanMode = false
    private fun setScan(on: Boolean) {
        if (on == scanMode) return
        scanMode = on
        plus.contentDescription = if (on) "Scan a QR code" else "New tab"
        plusIcon.animate().cancel()
        plusIcon.animate().rotation(if (on) 135f else -135f).scaleX(0f).scaleY(0f).setDuration(140).withEndAction {
            plusIcon.setImageResource(if (on) R.drawable.ic_scan else R.drawable.ic_plus)
            plusIcon.rotation = 0f
            plusIcon.spring(Spring.SCALE_X, 1f, 420f, 0.42f, from = 0.2f); plusIcon.spring(Spring.SCALE_Y, 1f, 420f, 0.42f, from = 0.2f)
            // the button itself bursts a little as the new icon lands
            plus.spring(Spring.SCALE_X, 1f, 500f, 0.35f, from = 1.22f); plus.spring(Spring.SCALE_Y, 1f, 500f, 0.35f, from = 1.22f)
        }.start()
    }

    fun setHomeKey(key: Long) {
        setScan(key >= 0)
        if (key == homeKey) return
        homeKey = key
        val gap = if (key >= 0) 8f else 5f
        if (gap != plusGap) {
            plusGap = gap
            (mediaBtn.layoutParams as? LayoutParams)?.let { lp ->
                val m = dpi(plusGap)
                if (lp.marginEnd != m) { lp.marginEnd = m; mediaBtn.layoutParams = lp }
            }
            applyDrop()
            if (!face.big) resize()
        }
        if (mediaOn && !face.big && face != Face.FLASH) setFace(restingFace())
        if (key < 0 || dropWant == 0f) return
        if (dropT < 0.05f) { spring(DROP, 0f, from = 0f); emerge() }
        else spring(DROP, 0f, 700f, 1f) { if (dropWant > 0f) emerge() }
    }

    private fun applyDrop() {
        val t = dropT.coerceAtLeast(0f)
        val tl = t.coerceAtMost(1f)
        if (t < 0.7f) wobbleFired = false
        // room in the row grows with the drop (the pill slides over to share it); overshoot is translation only
        (plus.layoutParams as? LayoutParams)?.let { lp ->
            val m = (dp(PILL_H + plusGap) * tl - dp(PILL_H)).toInt()
            if (lp.marginStart != m) { lp.marginStart = m; plus.layoutParams = lp }
        }
        val over = (t - 1f).coerceAtLeast(0f) * dp(PILL_H + plusGap)
        plus.translationX = over + plusLagX
        brR.translationX += over - overPx; overPx = over   // the ) bracket makes way for the overshoot
        val s = 0.42f + 0.58f * tl
        // Clamp the wobble so the circular + can never squash into a distorted oval.
        val wob = dropWob.coerceIn(-0.06f, 0.06f)
        plus.scaleX = s * (1f + wob); plus.scaleY = s * (1f - wob)
        plusIcon.alpha = ((t - 0.72f) / 0.28f).coerceIn(0f, 1f)
        plus.visibility = if (t > 0.02f) VISIBLE else INVISIBLE
        invalidate()
    }

    /**
     * The liquid neck between the pill's end and the drop (a metaball bridge). Drawn over both,
     * but cut out of their insides, so it only melts their rims together where they join.
     */
    override fun dispatchDraw(c: Canvas) {
        if (jellyActive) {
            // Draw the bent, blurred mesh behind the + drop & brackets so nothing looks clipped.
            super.dispatchDraw(c)
            drawJelly(c)
            return
        }
        super.dispatchDraw(c)
        drawNeck(c)
    }

    private fun drawNeck(c: Canvas) {
        val was = joined
        joined = false
        if (plus.visibility != VISIBLE || bubble.visibility == VISIBLE || face.big) { return }
        val r1 = card.height * card.scaleY / 2f
        val r2 = plus.height * (0.42f + 0.58f * dropT.coerceIn(0f, 1f)) / 2f
        if (r1 <= 0f || r2 <= 0f) return
        val ccx = card.x + card.pivotX + (card.width / 2f - card.pivotX) * card.scaleX
        val cy = card.y + card.pivotY + (card.height / 2f - card.pivotY) * card.scaleY
        val x1 = ccx + card.width * card.scaleX / 2f - r1
        val x2 = plus.x + plus.width / 2f
        val y2 = plus.y + plus.height / 2f
        val d = hypot(x2 - x1, y2 - cy)
        val maxD = r1 + r2 + dp(2f)   // snaps before the drop reaches its rest, so it doesn't re-join while wobbling
        if (d >= maxD || d <= abs(r1 - r2)) {
            // the neck just snapped on the way out: the freed drop wobbles once per emerge
            if (was && d >= maxD && dropWant > 0f && !wobbleFired) {
                wobbleFired = true
                Haptics.tick(plus)
                spring(WOB, 0f, 520f, 0.22f, from = 0.16f * K)
            }
            return
        }
        joined = true
        // thinner as it stretches, to nothing at the snap
        val stretch = ((d - (r1 + r2) * 0.75f) / (maxD - (r1 + r2) * 0.75f)).coerceIn(0f, 1f)
        val v = 0.55f * (1f - stretch) + 0.02f
        val u1 = if (d < r1 + r2) acos(((r1 * r1 + d * d - r2 * r2) / (2 * r1 * d)).coerceIn(-1f, 1f)) else 0f
        val u2 = if (d < r1 + r2) acos(((r2 * r2 + d * d - r1 * r1) / (2 * r2 * d)).coerceIn(-1f, 1f)) else 0f
        val between = atan2(y2 - cy, x2 - x1)
        val spread = acos(((r1 - r2) / d).coerceIn(-1f, 1f))
        val pi = PI.toFloat()
        val a1 = between + u1 + (spread - u1) * v
        val a2 = between - u1 - (spread - u1) * v
        val a3 = between + pi - u2 - (pi - u2 - spread) * v
        val a4 = between - pi + u2 + (pi - u2 - spread) * v
        val p1x = x1 + cos(a1) * r1; val p1y = cy + sin(a1) * r1
        val p2x = x1 + cos(a2) * r1; val p2y = cy + sin(a2) * r1
        val p3x = x2 + cos(a3) * r2; val p3y = y2 + sin(a3) * r2
        val p4x = x2 + cos(a4) * r2; val p4y = y2 + sin(a4) * r2
        val hs = (minOf(v * 2.4f, hypot(p3x - p1x, p3y - p1y) / (r1 + r2)) * minOf(1f, d * 2f / (r1 + r2)))
        val h1 = r1 * hs; val h2 = r2 * hs
        neck.reset()
        neck.moveTo(p1x, p1y)
        neck.cubicTo(p1x + cos(a1 - pi / 2) * h1, p1y + sin(a1 - pi / 2) * h1,
            p3x + cos(a3 + pi / 2) * h2, p3y + sin(a3 + pi / 2) * h2, p3x, p3y)
        neck.lineTo(p4x, p4y)
        neck.cubicTo(p4x + cos(a4 - pi / 2) * h2, p4y + sin(a4 - pi / 2) * h2,
            p2x + cos(a2 + pi / 2) * h1, p2y + sin(a2 + pi / 2) * h1, p2x, p2y)
        neck.close()
        val inset = dp(1.6f)
        clip.reset()
        val cw = card.width * card.scaleX / 2f; val ch = card.height * card.scaleY / 2f
        rr.set(ccx - cw + inset, cy - ch + inset, ccx + cw - inset, cy + ch - inset)
        clip.addRoundRect(rr, r1 - inset, r1 - inset, Path.Direction.CW)
        // the drop's inside, less where the pill lies over it (the pill's rim crosses it there)
        val pw = plus.width * plus.scaleX / 2f
        rr.set(x2 - pw + inset, y2 - r2 + inset, x2 + pw - inset, y2 + r2 - inset)
        dropIn.reset(); dropIn.addOval(rr, Path.Direction.CW)
        rr.set(ccx - cw, cy - ch, ccx + cw, cy + ch)
        cardOut.reset(); cardOut.addRoundRect(rr, r1, r1, Path.Direction.CW)
        dropIn.op(cardOut, Path.Op.DIFFERENCE)
        clip.op(dropIn, Path.Op.UNION)
        c.save()
        c.clipOutPath(clip)
        c.drawPath(neck, neckPaint)
        // the glass rim continues along the neck's two curved sides
        edge.reset()
        edge.moveTo(p1x, p1y)
        edge.cubicTo(p1x + cos(a1 - pi / 2) * h1, p1y + sin(a1 - pi / 2) * h1,
            p3x + cos(a3 + pi / 2) * h2, p3y + sin(a3 + pi / 2) * h2, p3x, p3y)
        edge.moveTo(p4x, p4y)
        edge.cubicTo(p4x + cos(a4 - pi / 2) * h2, p4y + sin(a4 - pi / 2) * h2,
            p2x + cos(a2 + pi / 2) * h1, p2y + sin(a2 + pi / 2) * h1, p2x, p2y)
        rimPaint.strokeWidth = dp(1f)
        // Same plain hairline as the pill edge — no bright band along the neck.
        rimPaint.shader = null
        rimPaint.color = if (Palette.RIM) Palette.EDGE else Palette.BORDER
        if (stretch < 0.85f) c.drawPath(edge, rimPaint)
        c.restore()
    }

    private fun restingFace() = if (readingMini) Face.MINI else Face.IDLE

    // ------------------------------------------------------------------ gestures (small faces)

    private var sx = 0f; private var sy = 0f; private var moved = false; private var crossed = false
    /** 0 = undecided, 1 = horizontal (tabs), 2 = vertical (Wallet / Space fan / Save). */
    private var dragAxis = 0
    private var activePointerId = MotionEvent.INVALID_POINTER_ID
    private var navTouch = false; private var navCrossedDir = 0; private var navHoldFired = false
    private var fanArmed = false; private var fanActive = false
    private var fanAnchorX = 0f; private var fanAnchorY = 0f
    private var fanLastX = 0f; private var fanLastY = 0f
    private var vt: VelocityTracker? = null
    private val slop = ViewConfiguration.get(ctx).scaledTouchSlop
    private var jellyActive = false
    private var jellyDragging = false
    private var jellyBmp: Bitmap? = null
    private var jellyCardLeft = 0f
    private var jellyCardTop = 0f
    private var jellyCardW = 0f
    private var jellyCardH = 0f
    private var jellyFingerU = 0.5f
    private var jellyPullX = 0f
    private var jellyPullY = 0f
    private var jellyBlurX = 0f
    private var jellyBlurY = 0f
    private var jellyAxis = 0
    private var jellyNode: Any? = null
    private val jellyMeshW = 24
    private val jellyMeshH = 6
    private val jellyVerts = FloatArray((jellyMeshW + 1) * (jellyMeshH + 1) * 2)
    private val jellyPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val jellyShadowPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG).apply {
        colorFilter = PorterDuffColorFilter(0x33000000, PorterDuff.Mode.SRC_IN)
    }
    private val jellyClearPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        xfermode = PorterDuffXfermode(PorterDuff.Mode.CLEAR)
    }
    private val jellyClipPath = Path()
    private val JELLY_X = Spring.prop<Island>("jellyX", { it.jellyPullX }, { v, x -> v.jellyPullX = x; v.invalidate() })
    private val JELLY_Y = Spring.prop<Island>("jellyY", { it.jellyPullY }, { v, y -> v.jellyPullY = y; v.invalidate() })
    private val JELLY_BX = Spring.prop<Island>("jellyBX", { it.jellyBlurX }, { v, x -> v.jellyBlurX = x.coerceAtLeast(0f); v.invalidate() })
    private val JELLY_BY = Spring.prop<Island>("jellyBY", { it.jellyBlurY }, { v, y -> v.jellyBlurY = y.coerceAtLeast(0f); v.invalidate() })
    private var jellyReleasing = 0

    private fun startJelly(axis: Int, downRawX: Float) {
        if (card.width <= 0 || card.height <= 0 || face.big) return
        stopJellyImmediately()
        // Capture the crisp, un-squished resting capsule right before dragging begins.
        card.cancelSpring(Spring.SCALE_X)
        card.cancelSpring(Spring.SCALE_Y)
        card.scaleX = 1f; card.scaleY = 1f
        card.translationX = 0f; card.translationY = 0f
        card.pivotX = card.width / 2f; card.pivotY = card.height / 2f
        val bmp = try {
            Bitmap.createBitmap(card.width, card.height, Bitmap.Config.ARGB_8888).also { b ->
                val bc = Canvas(b)
                card.draw(bc)
                // clipToOutline is hardware-only; mask the software snapshot with an AA capsule so
                // FillView (reading/download progress) stays visible and crisply rounded during drag.
                val w = card.width.toFloat()
                val h = card.height.toFloat()
                val rad = card.bg.cornerRadius.takeIf { it > 0f } ?: (h / 2f)
                jellyClipPath.reset()
                jellyClipPath.fillType = Path.FillType.INVERSE_WINDING
                jellyClipPath.addRoundRect(0f, 0f, w, h, rad, rad, Path.Direction.CW)
                bc.drawPath(jellyClipPath, jellyClearPaint)
            }
        } catch (_: Throwable) {
            return
        }
        val loc = IntArray(2); card.getLocationOnScreen(loc)
        jellyFingerU = ((downRawX - loc[0]) / card.width.toFloat()).coerceIn(0.14f, 0.86f)
        jellyBmp = bmp
        jellyCardLeft = card.left.toFloat()
        jellyCardTop = card.top.toFloat()
        jellyCardW = card.width.toFloat()
        jellyCardH = card.height.toFloat()
        jellyAxis = axis
        jellyPullX = 0f; jellyPullY = 0f
        jellyBlurX = 0f; jellyBlurY = 0f
        jellyActive = true
        jellyDragging = true
        jellyReleasing = 0
        card.alpha = 0f
        invalidate()
    }

    private fun stopJellyImmediately() {
        cancelSpring(JELLY_X); cancelSpring(JELLY_Y)
        cancelSpring(JELLY_BX); cancelSpring(JELLY_BY)
        jellyActive = false
        jellyDragging = false
        jellyReleasing = 0
        jellyPullX = 0f; jellyPullY = 0f
        jellyBlurX = 0f; jellyBlurY = 0f
        card.alpha = 1f
        jellyBmp?.recycle()
        jellyBmp = null
        if (Build.VERSION.SDK_INT >= 31) {
            (jellyNode as? RenderNode)?.setRenderEffect(null)
        }
        invalidate()
    }

    private fun buildJellyVerts() {
        val w = jellyCardW
        val h = jellyCardH
        val ox = jellyCardLeft
        val oy = jellyCardTop
        val pullX = jellyPullX
        val pullY = jellyPullY
        val pfx = (abs(pullX) / dp(32f)).coerceIn(0f, 1.35f)
        val pfy = (abs(pullY) / dp(34f)).coerceIn(0f, 1f)
        var idx = 0
        for (row in 0..jellyMeshH) {
            val v = row.toFloat() / jellyMeshH
            val vc = v - 0.5f // -0.5..0.5
            // Parabolic curve so vertical ends bow like pulled gelatin.
            val hBow = 1f - vc * vc * 4f
            for (col in 0..jellyMeshW) {
                val u = col.toFloat() / jellyMeshW
                var px = ox + u * w
                var py = oy + v * h

                if (abs(pullX) > 0.01f) {
                    val stretch = if (pullX > 0f) u else 1f - u
                    val factor = 0.24f + 0.76f * stretch
                    val bowBoost = 0.84f + 0.24f * hBow
                    px += pullX * factor * bowBoost
                    // Subtle volume-preserving waist pinch as the pill stretches sideways.
                    py += vc * (-pfx * 0.19f * stretch * h)
                }

                if (abs(pullY) > 0.01f) {
                    // Gaussian hump centered right under the user's thumb.
                    val du = (u - jellyFingerU) / 0.46f
                    val bell = kotlin.math.exp(-du * du)
                    val arc = 0.18f + 0.82f * bell
                    val edgeBias = if (pullY < 0f) 1.22f - 0.44f * v else 0.78f + 0.44f * v
                    py += pullY * arc * edgeBias
                    // Narrow horizontally around the pulled dome to feel like real jelly volume.
                    px += (u - jellyFingerU) * (-pfy * 0.11f * bell * w)
                }

                jellyVerts[idx++] = px
                jellyVerts[idx++] = py
            }
        }
    }

    private fun drawJelly(c: Canvas) {
        val bmp = jellyBmp ?: return
        if (bmp.isRecycled) return
        buildJellyVerts()
        val bx = jellyBlurX
        val by = jellyBlurY
        val shadow = !Palette.light
        if (Build.VERSION.SDK_INT >= 31 && c.isHardwareAccelerated && (bx > 0.25f || by > 0.25f)) {
            val pad = dpi(64f)
            val node = (jellyNode as? RenderNode) ?: RenderNode("jelly").also { jellyNode = it }
            node.setPosition(0, 0, width + pad * 2, height + pad * 2)
            node.setClipToBounds(false)
            node.setRenderEffect(
                RenderEffect.createBlurEffect(
                    bx.coerceAtLeast(0.01f),
                    by.coerceAtLeast(0.01f),
                    Shader.TileMode.CLAMP,
                )
            )
            val nc = node.beginRecording()
            nc.translate(pad.toFloat(), pad.toFloat())
            if (shadow && Palette.light) {
                nc.save()
                nc.translate(0f, dp(4f))
                nc.drawBitmapMesh(bmp, jellyMeshW, jellyMeshH, jellyVerts, 0, null, 0, jellyShadowPaint)
                nc.restore()
            }
            nc.drawBitmapMesh(bmp, jellyMeshW, jellyMeshH, jellyVerts, 0, null, 0, jellyPaint)
            node.endRecording()
            c.save()
            c.translate(-pad.toFloat(), -pad.toFloat())
            c.drawRenderNode(node)
            c.restore()
            return
        }
        if (shadow && Palette.light) {
            c.save()
            c.translate(0f, dp(4f))
            c.drawBitmapMesh(bmp, jellyMeshW, jellyMeshH, jellyVerts, 0, null, 0, jellyShadowPaint)
            c.restore()
        }
        c.drawBitmapMesh(bmp, jellyMeshW, jellyMeshH, jellyVerts, 0, null, 0, jellyPaint)
    }

    private var neckFollowTicks = 0
    private var plusLagX = 0f
    private val PLUS_LAG_X = Spring.prop<Island>("plusLagX", { it.plusLagX }, { v, x ->
        v.plusLagX = x
        v.plus.translationX = v.overPx + x
        v.invalidate()
    })
    private val neckFollow = object : Runnable {
        override fun run() {
            invalidate()
            val moving = abs(card.translationX) > 0.25f ||
                abs(card.translationY) > 0.25f ||
                abs(plusLagX) > 0.25f ||
                abs(plus.translationY) > 0.25f ||
                abs(card.scaleX - 1f) > 0.003f ||
                abs(card.scaleY - 1f) > 0.003f ||
                jellyActive
            if (moving && ++neckFollowTicks < 90) postOnAnimation(this) else neckFollowTicks = 0
        }
    }

    private fun rubberBand(d: Float, limit: Float): Float = d * limit / (abs(d) + limit)

    private fun applyJellyHorizontal(dx: Float) {
        val rx = rubberBand(dx * 0.68f, dp(32f))
        val hx = (abs(rx) / dp(32f)).coerceIn(0f, 1f)
        if (jellyActive) {
            jellyPullX = rx
            jellyPullY = 0f
            jellyBlurX = hx * dp(2.4f)
            jellyBlurY = hx * dp(0.35f)
            plusLagX = if (dx > 0f) rx * 0.56f else rx * 0.42f
            plus.translationX = overPx + plusLagX
            plus.translationY = 0f
            brL.translationX = (if (dx > 0f) rx * 0.24f else rx * 1.04f) * 0.85f
            brR.translationX = overPx + (if (dx > 0f) rx * 1.04f else rx * 0.24f) * 0.85f
            val brScale = 1f + 0.26f * hx
            if (dx > 0f) { brL.scaleY = brScale; brR.scaleY = if (face == Face.MINI) 0.65f else 1f }
            else { brR.scaleY = brScale; brL.scaleY = if (face == Face.MINI) 0.65f else 1f }
            invalidate()
            return
        }
        invalidate()
    }

    private fun applyJellyVertical(dy: Float, limit: Float = dp(34f)) {
        // Hard ceiling: the pill can never stretch past `limit`, however far the finger travels.
        val ry = rubberBand(dy * 0.72f, limit).coerceIn(-limit, limit)
        val vf = (abs(ry) / dp(34f)).coerceIn(0f, 1f)
        if (jellyActive) {
            jellyPullX = 0f
            jellyPullY = ry
            jellyBlurX = vf * dp(0.35f)
            jellyBlurY = vf * dp(2.4f)
            plusLagX = 0f
            plus.translationX = overPx
            plus.translationY = ry * 0.28f
            invalidate()
            return
        }
        invalidate()
    }

    private fun resetJelly(vx: Float = 0f, vy: Float = 0f) {
        val restBrY = if (face == Face.MINI) 0.65f else 1f
        jellyDragging = false
        if (jellyActive) {
            val needX = abs(jellyPullX) > 0.1f || abs(vx) > 10f
            val needY = abs(jellyPullY) > 0.1f || abs(vy) > 10f
            if (!needX && !needY) {
                stopJellyImmediately()
            } else {
                jellyReleasing = (if (needX) 1 else 0) + (if (needY) 1 else 0)
                val onDone = {
                    if (!jellyDragging && --jellyReleasing <= 0) stopJellyImmediately()
                }
                // Blur snaps sharp quickly while the gelatinous body springs & overshoots back to rest.
                spring(JELLY_BX, 0f, 680f, 0.95f)
                spring(JELLY_BY, 0f, 680f, 0.95f)
                if (needX) spring(JELLY_X, 0f, 320f, 0.34f, velocity = vx * 0.22f, end = onDone)
                if (needY) spring(JELLY_Y, 0f, 320f, 0.34f, velocity = vy * 0.22f, end = onDone)
            }
        }
        spring(Spring.TX, 0f, Spring.SOFT, 0.48f)
        card.spring(Spring.TX, 0f, 340f, 0.42f)
        card.spring(Spring.TY, 0f, 340f, 0.42f)
        card.spring(Spring.SCALE_X, 1f, 380f, 0.38f)
        card.spring(Spring.SCALE_Y, 1f, 380f, 0.38f)
        card.elevation = dp(8f)
        spring(PLUS_LAG_X, 0f, 290f, 0.40f, velocity = vx * 0.12f)
        plus.spring(Spring.TY, 0f, 290f, 0.40f, velocity = vy * 0.12f)
        brL.spring(Spring.TX, 0f, Spring.SOFT, 0.46f)
        brR.spring(Spring.TX, overPx, Spring.SOFT, 0.46f)
        brL.spring(Spring.SCALE_Y, restBrY, Spring.SOFT, 0.48f)
        brR.spring(Spring.SCALE_Y, restBrY, Spring.SOFT, 0.48f)
        removeCallbacks(neckFollow)
        neckFollowTicks = 0
        postOnAnimation(neckFollow)
        invalidate()
    }

    private val navHold = Runnable {
        if (navTouch && !moved && canForward) {
            navHoldFired = true
            Haptics.threshold(navTile)
            navTap(1)
        }
    }
    private val longPress = Runnable {
        // an ASK (or any big face) may have opened since the finger went down:
        // opening actions over it would orphan its pending answer
        if (!moved && !face.big) { Haptics.long(card); host.islandOpenActions() }
    }
    /** Fire the Space fan if still armed past the arm threshold. The pill keeps reacting while
     *  the fan is open (see fanActive branch in gesture MOVE); release springs it smoothly back. */
    private fun fanFire() {
        if (!fanArmed || fanActive || takeover != null) return
        if (face != Face.IDLE && face != Face.MINI && face != Face.MEDIA) return
        if (fanLastY - sy >= -dp(30f)) return
        fanArmed = false
        main.removeCallbacks(longPress); main.removeCallbacks(fanDwell); main.removeCallbacks(fanDetentCheck)
        if (host.islandSpaceFanStart(fanLastX, fanLastY)) {
            fanActive = true
            brL.hot = false; brR.hot = false
            host.islandSpaceFanMove(fanLastX, fanLastY)
        }
    }
    private val fanDwell = Runnable { fanFire() }
    /** Fast upward flicks cross the detent in <100ms: re-check after 110ms so a flick that
     *  releases first still opens Wallet instead of the fan. */
    private val fanDetentCheck = Runnable { fanFire() }
    private fun fanUpVelocity(): Float {
        vt?.computeCurrentVelocity(1000)
        return vt?.yVelocity ?: 0f
    }

    /** Something over the page (a peek) answers the pill's tap (0), swipe up (1), down (2) or sideways (3) first. */
    var takeover: ((Int) -> Boolean)? = null

    private fun isOnNavTile(rawX: Float): Boolean {
        if (face != Face.IDLE || navTile.visibility != VISIBLE) return false
        val nl = IntArray(2); navTile.getLocationOnScreen(nl)
        return rawX >= nl[0] - dp(6f)
    }

    private fun resetNavChevron() {
        navBack.animate().rotation(if (canBack || !canForward) 180f else 0f).setDuration(140).start()
        navBack.spring(Spring.TX, 0f, Spring.STIFF, Spring.SMOOTH)
    }

    private fun pointerRawXY(e: MotionEvent, index: Int): Pair<Float, Float> {
        val ox = e.rawX - e.x
        val oy = e.rawY - e.y
        return (e.getX(index) + ox) to (e.getY(index) + oy)
    }

    private fun gesture(e: MotionEvent) {
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                activePointerId = e.getPointerId(0)
                sx = e.rawX; sy = e.rawY; moved = false; crossed = false; dragAxis = 0
                fanArmed = false; fanActive = false
                removeCallbacks(neckFollow); neckFollowTicks = 0
                fanAnchorX = e.rawX; fanAnchorY = e.rawY
                fanLastX = e.rawX; fanLastY = e.rawY
                main.removeCallbacks(fanDwell); main.removeCallbacks(fanDetentCheck)
                main.removeCallbacks(navHold)
                navTouch = takeover == null && isOnNavTile(e.rawX) && (canBack || canForward)
                navCrossedDir = 0; navHoldFired = false
                if (navTouch) {
                    navTile.spring(Spring.SCALE_X, 0.9f); navTile.spring(Spring.SCALE_Y, 0.9f)
                    if (canForward) main.postDelayed(navHold, 360)
                    return
                }
                vt?.recycle(); vt = VelocityTracker.obtain().also { it.addMovement(e) }
                main.postDelayed(longPress, 430)
                card.pivotX = card.width / 2f; card.pivotY = card.height / 2f
                card.spring(Spring.SCALE_X, 0.96f, 480f, 0.55f)
                card.spring(Spring.SCALE_Y, 0.96f, 480f, 0.55f)
                removeCallbacks(neckFollow); neckFollowTicks = 0; postOnAnimation(neckFollow)
            }
            MotionEvent.ACTION_POINTER_DOWN -> return // Ignore secondary fingers so rawX/rawY never jump.
            MotionEvent.ACTION_POINTER_UP -> {
                val upId = e.getPointerId(e.actionIndex)
                if (upId != activePointerId) return
                val nextIdx = if (e.actionIndex == 0) 1 else 0
                if (nextIdx >= e.pointerCount) return
                val (nx, ny) = pointerRawXY(e, nextIdx)
                activePointerId = e.getPointerId(nextIdx)
                sx = nx - (fanLastX - sx)
                sy = ny - (fanLastY - sy)
                fanLastX = nx; fanLastY = ny
                return
            }
            MotionEvent.ACTION_MOVE -> {
                val pIdx = if (activePointerId != MotionEvent.INVALID_POINTER_ID) e.findPointerIndex(activePointerId) else 0
                if (pIdx < 0) return
                val (curX, curY) = pointerRawXY(e, pIdx)
                if (navTouch) {
                    if (navHoldFired) return
                    val dx = curX - sx; val dy = curY - sy
                    if (!moved && hypot(dx, dy) > slop) {
                        main.removeCallbacks(navHold)
                        if (app.ember.browser.data.Prefs.pillGestures && abs(dy) > abs(dx) * 0.8f) {
                            // Vertical drag starting on the right nav chevron: hand off to pill drag
                            // (Wallet / Space fan / Save) instead of swallowing the upward swipe.
                            navTouch = false
                            navCrossedDir = 0
                            navTile.spring(Spring.SCALE_X, 1f); navTile.spring(Spring.SCALE_Y, 1f)
                            resetNavChevron()
                            vt?.recycle(); vt = VelocityTracker.obtain().also { it.addMovement(e) }
                        } else {
                            moved = true
                        }
                    }
                    if (navTouch) {
                        if (!app.ember.browser.data.Prefs.pillGestures) return
                        val maxDrag = dp(18f)
                        navBack.translationX = (dx * 0.4f).coerceIn(-maxDrag, maxDrag)
                        val wantDir = when {
                            dx > dp(22f) && canForward -> 1
                            dx < -dp(22f) && canBack -> -1
                            else -> 0
                        }
                        if (wantDir != navCrossedDir) {
                            navCrossedDir = wantDir
                            if (wantDir != 0) Haptics.threshold(navTile)
                            val rot = if (wantDir > 0) 0f else 180f
                            navBack.animate().rotation(rot).setDuration(110).start()
                        }
                        return
                    }
                }
                vt?.addMovement(e)
                val prevFanX = fanLastX
                fanLastX = curX; fanLastY = curY
                if (fanActive) {
                    // Keep the pill alive while selecting: stretch further up with the pull
                    // (taller rubber-band limit) and the jelly dome follows the finger
                    // horizontally toward the orb being selected.
                    applyJellyVertical(curY - sy, limit = dp(48f))
                    if (card.width > 0) {
                        jellyFingerU = (jellyFingerU + (curX - prevFanX) / card.width.toFloat()).coerceIn(0.18f, 0.82f)
                    }
                    host.islandSpaceFanMove(curX, curY)
                    return
                }
                val dx = curX - sx; val dy = curY - sy
                if (!app.ember.browser.data.Prefs.pillGestures && takeover == null) {
                    if (!moved && hypot(dx, dy) > slop) {
                        moved = true
                        main.removeCallbacks(longPress)
                    }
                    return
                }
                if (!moved && hypot(dx, dy) > slop) {
                    moved = true
                    dragAxis = if (abs(dy) > abs(dx) * 0.7f) 2 else 1
                    main.removeCallbacks(longPress)
                    // Hand control from the tap-down squish spring directly to the drag curve.
                    cancelSpring(Spring.TX)
                    cancelSpring(PLUS_LAG_X)
                    card.cancelSpring(Spring.TX)
                    card.cancelSpring(Spring.TY)
                    card.cancelSpring(Spring.SCALE_X)
                    card.cancelSpring(Spring.SCALE_Y)
                    plus.cancelSpring(Spring.TY)
                    brL.cancelSpring(Spring.TX); brR.cancelSpring(Spring.TX)
                    brL.cancelSpring(Spring.SCALE_Y); brR.cancelSpring(Spring.SCALE_Y)
                    startJelly(dragAxis, sx)
                }
                if (moved && dragAxis == 1) {
                    fanArmed = false; main.removeCallbacks(fanDwell); main.removeCallbacks(fanDetentCheck)
                    applyJellyHorizontal(dx)
                    brL.hot = dx > dp(30f); brR.hot = dx < -dp(30f)
                    val over = abs(dx) > dp(56f)
                    if (over && !crossed) { crossed = true; Haptics.threshold(card) } else if (!over) crossed = false
                } else if (moved && dragAxis == 2) {
                    brL.hot = false; brR.hot = false
                    applyJellyVertical(dy)
                    val canFan = takeover == null && (face == Face.IDLE || face == Face.MINI || face == Face.MEDIA) && host.islandCanSpaceFan()
                    if (canFan && dy < -dp(72f) && fanUpVelocity() > -dp(360f)) {
                        // Pull-through detent: slow deliberate pull fires immediately, no freeze needed.
                        fanArmed = true
                        fanFire()
                    } else if (canFan && dy < -dp(30f)) {
                        if (!fanArmed) {
                            fanArmed = true
                            Haptics.tick(card)
                            main.removeCallbacks(fanDwell)
                            main.postDelayed(fanDwell, 150)
                        }
                        if (dy < -dp(72f)) {
                            // Crossed detent fast: likely a Wallet flick — verify finger is still down in 110ms.
                            main.removeCallbacks(fanDetentCheck)
                            main.postDelayed(fanDetentCheck, 110)
                        }
                    } else if (fanArmed && dy > -dp(20f)) {
                        fanArmed = false; main.removeCallbacks(fanDwell); main.removeCallbacks(fanDetentCheck)
                    }
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                val pIdx = if (activePointerId != MotionEvent.INVALID_POINTER_ID) e.findPointerIndex(activePointerId) else 0
                val (endX, endY) = if (pIdx >= 0) pointerRawXY(e, pIdx) else (fanLastX to fanLastY)
                activePointerId = MotionEvent.INVALID_POINTER_ID
                if (navTouch) {
                    main.removeCallbacks(navHold)
                    navTouch = false
                    navTile.spring(Spring.SCALE_X, 1f); navTile.spring(Spring.SCALE_Y, 1f)
                    val fired = navHoldFired; val dir = navCrossedDir
                    navHoldFired = false; navCrossedDir = 0
                    if (e.actionMasked == MotionEvent.ACTION_CANCEL || fired) { resetNavChevron(); return }
                    when {
                        dir > 0 && canForward -> { Haptics.tap(navTile); navTap(1) }
                        dir < 0 && canBack -> { Haptics.tap(navTile); navTap(-1) }
                        !moved && canBack -> { Haptics.tap(navTile); navTap(-1) }
                        !moved && canForward -> { Haptics.tap(navTile); navTap(1) }
                    }
                    resetNavChevron()
                    return
                }
                main.removeCallbacks(longPress)
                main.removeCallbacks(fanDwell); main.removeCallbacks(fanDetentCheck)
                fanArmed = false
                dragAxis = 0
                vt?.addMovement(e); vt?.computeCurrentVelocity(1000)
                val vx = vt?.xVelocity ?: 0f; val vy = vt?.yVelocity ?: 0f
                vt?.recycle(); vt = null
                resetJelly(vx, vy)
                if (fanActive) {
                    fanActive = false
                    brL.hot = false; brR.hot = false
                    host.islandSpaceFanEnd(endX, endY, e.actionMasked == MotionEvent.ACTION_CANCEL)
                    return
                }
                val dx = endX - sx; val dy = endY - sy
                if (e.actionMasked == MotionEvent.ACTION_CANCEL) { brL.hot = false; brR.hot = false; return }
                val fling = dp(900f)
                takeover?.let { f ->
                    val kind = when {
                        abs(dx) > abs(dy) && (abs(dx) > dp(56f) || (abs(vx) > fling && abs(dx) > dp(20f))) -> 3
                        dy < -dp(40f) || (vy < -fling && dy < -dp(16f)) -> 1
                        dy > dp(40f) || (vy > fling && dy > dp(16f)) -> 2
                        !moved -> 0
                        else -> -1
                    }
                    brL.hot = false; brR.hot = false
                    if (kind >= 0 && f(kind)) { Haptics.open(card); return }
                }
                if (!app.ember.browser.data.Prefs.pillGestures) {
                    brL.hot = false; brR.hot = false
                    if (!moved) tap(e)
                    return
                }
                when {
                    abs(dx) > abs(dy) && (abs(dx) > dp(56f) || (abs(vx) > fling && abs(dx) > dp(20f))) -> {
                        val dir = if (dx < 0) 1 else -1
                        Haptics.tick(card)
                        val b = if (dir > 0) brR else brL
                        b.hot = true
                        b.spring(Spring.TX, 0f, from = if (dir > 0) dp(6f) else -dp(6f), damping = 0.45f)
                        main.postDelayed({ brL.hot = false; brR.hot = false }, 350)
                        host.islandSwipeTab(dir)
                    }
                    dy < -dp(40f) || (vy < -fling && dy < -dp(16f)) -> {
                        brL.hot = false; brR.hot = false; Haptics.open(card); host.islandOpenTabs()
                    }
                    dy > dp(40f) || (vy > fling && dy > dp(16f)) -> {
                        brL.hot = false; brR.hot = false; Haptics.open(card); host.islandSwipeDown()
                    }
                    !moved -> { brL.hot = false; brR.hot = false; tap(e) }
                    else -> { brL.hot = false; brR.hot = false }
                }
            }
        }
    }

    private fun tap(e: MotionEvent) {
        Haptics.tap(card)
        when (face) {
            Face.IDLE -> {
                if (navTile.visibility == VISIBLE) {
                    val nl = IntArray(2); navTile.getLocationOnScreen(nl)
                    if (e.rawX >= nl[0] - dp(6f)) {
                        if (canBack) navTap(-1)
                        return
                    }
                }
                val loc = IntArray(2); idleFav.getLocationOnScreen(loc)
                val onLogo = e.rawX <= loc[0] + idleFav.width + dp(10f)
                if (engineOnIdle && onLogo) { openAddress(""); host.islandEngineTap() } else openAddress(null)
            }
            Face.MINI -> {
                val l = IntArray(2); miniTabs.getLocationOnScreen(l)
                if (e.rawX >= l[0] - dp(10f)) host.islandOpenTabs() else setReading(false)
            }
            Face.MEDIA -> {
                val loc = IntArray(2); playBtn.getLocationOnScreen(loc)
                val hit = e.rawX >= loc[0] - dp(8f) && e.rawX <= loc[0] + playBtn.width + dp(8f)
                if (hit) host.islandMediaToggle() else host.islandMediaTap()
            }
            Face.DOWNLOAD -> host.islandDownloadTap()
            Face.FLASH -> rest()
            else -> {}
        }
    }

    // Island text/field colours: ink, soft, raised, accent, on-accent. Two things flip them:
    // incognito (dark even in the white theme). Glass needs no page-dependent flip: its
    // the dark tint is near-opaque, so white ink reads on any page behind it. Every view
    // built with the old colours is switched over by matching exact colour values.
    private var cols = intArrayOf(Palette.INK, Palette.SOFT, Palette.RAISED, Palette.ACCENT, Palette.ON_ACCENT)
    val ink get() = cols[0]
    val soft get() = cols[1]
    val raised get() = cols[2]
    val accent get() = cols[3]
    val onAccent get() = cols[4]

    private fun colorsFor(incog: Boolean) = when {
        incog && Palette.light ->
            intArrayOf(0xFFF5F5F7.toInt(), 0xFFB4ACC6.toInt(), 0x24FFFFFF, Palette.ACCENT, Palette.ON_ACCENT)
        else -> intArrayOf(Palette.INK, Palette.SOFT, Palette.RAISED, Palette.ACCENT, Palette.ON_ACCENT)
    }

    /**
     * The page behind the pill (computed background, read on page finish). Kept as the
     * call site's hook: Glass is a dark near-opaque tint over the page, white ink reads on
     * both light and dark pages through it, so no flip is needed.
     */
    fun setPageBg(@Suppress("UNUSED_PARAMETER") c: Int?) {}

    /** Push the current colour set onto every pill surface. */
    private fun applyColors() {
        val next = colorsFor(incognito)
        if (!next.contentEquals(cols)) {
            recolor(card, cols, next); cols = next
            (miniTabs.background as GradientDrawable).setStroke(dpi(1.6f), ink)
            suggestList.selector = rounded(raised, dp(14f))
            shStats.forEach { it.setTextColor(if (incognito && Palette.light) ink else cols[3]) }
        }
        plusIcon.imageTintList = android.content.res.ColorStateList.valueOf(ink)
        bubbleRing.ink = ink; bubbleRing.trackColor = raised
        miniFill.color = if (pillLight) 0x14000000 else 0x29FFFFFF
        refreshProgressColor()  // wash follows the ink flip, no stale colour on light pages
    }

    /** Pill fill: dark tint at rest, darkest glassBig while expanded (face.big). */
    private fun pillFill(big: Boolean = false): Int =
        if (incognito) Palette.SOLID_INCOG else if (big) Palette.SOLID_BIG else Palette.SOLID

    /** Backdrop strength over the black tint. The expanded menu/dialog
     *  face keeps KING's recipe: 1 - black opacity, 40% page at the
     *  default slider 50 (25% at 0, 55% at 100) under the 24dp hard blur.
     *  The navigation pill family runs stronger ([KyantGlass.pillBackdropAlpha],
     *  61% at 50) under its halka blur, so the page text behind bleeds
     *  through as shapes over the black tint. The collapse guard keeps
     *  the card on the menu strength until it is pill-sized again. */
    private fun backdropAlpha() =
        if (face.big || collapseGuard) 1f - KyantGlass.pillTintAlpha(Palette.clarity)
        else KyantGlass.pillBackdropAlpha(Palette.clarity)
    private fun pillBackdropAlpha() = KyantGlass.pillBackdropAlpha(Palette.clarity)

    private fun recolor(v: View, from: IntArray, to: IntArray) {
        if (v is TextView) {
            val i = from.indexOf(v.currentTextColor)
            if (i == 0 || i == 1 || i == 4) v.setTextColor(to[i])
            if (v is EditText) v.setHintTextColor(to[1])
        }
        if (v is ImageView && v.imageTintList?.defaultColor == from[0]) v.imageTintList = android.content.res.ColorStateList.valueOf(to[0])
        (v.background as? GradientDrawable)?.let { g ->
            when (g.color?.defaultColor) {
                from[2] -> g.setColor(to[2])
                from[3] -> g.setColor(to[3])
            }
        }
        if (v is android.view.ViewGroup) for (i in 0 until v.childCount) recolor(v.getChildAt(i), from, to)
    }

    // ------------------------------------------------------------------ public API

    /** Text to show in the address field when the user starts editing (current URL). */
    var currentUrl: String = ""

    private var siteColorAnim: ValueAnimator? = null
    private var shownLoaderColor = 0

    private fun applyLoaderColor(c: Int) {
        shownLoaderColor = c
        brL.hotColor = c; brR.hotColor = c
        val glow = Color.argb(0xB3, Color.red(c) + (255 - Color.red(c)) / 5, Color.green(c) + (255 - Color.green(c)) / 5, Color.blue(c) + (255 - Color.blue(c)) / 5)
        dlFill.color = glow
        // idleFill (progress wash) stays on our refreshProgressColor, not the raw loader colour
        dlTile.setIcon(c, if (dlDone) R.drawable.ic_check else R.drawable.ic_download)
        bubbleRing.color = c
        idleFill.invalidate()
        card.invalidate()
    }

    fun setSite(color: Int, letter: String, icon: Bitmap?, line: CharSequence, incog: Boolean, art: Bitmap? = null) {
        if (jellyActive && !jellyDragging) stopJellyImmediately()
        siteColor = color
        incognito = incog
        scheduleBackdrop(350)  // new page/tab: refresh the backdrop once it paints
        // Website/search logo only in the nav bar, no rounded box (bare).
        idleFav.set(color, letter, icon); idleFav.setArt(art)
        miniFav.set(color, letter, icon); miniFav.setArt(art)
        idleText.show(line); miniText.text = line
        if (face == Face.IDLE) resize()
        applyColors()
        tintCard()
        val next = colorsFor(incog)
        if (!next.contentEquals(cols)) {
            recolor(card, cols, next); cols = next
            (miniTabs.background as GradientDrawable).setStroke(dpi(1.6f), ink)
            suggestList.selector = rounded(raised, dp(14f))
            shStats.forEach { it.setTextColor(ink) }
        }
        (bubble.background as GradientDrawable).setColor(pillFill())
        (plus.background as GradientDrawable).setColor(pillFill())
        refreshSpaceDot()
        neckPaint.color = pillFill()
        addrBg.setColor(pillFill())
        refreshProgressColor()
        val targetLoader = loaderColor()
        val startLoader = shownLoaderColor
        siteColorAnim?.cancel()
        if (startLoader == 0 || startLoader == targetLoader) {
            applyLoaderColor(targetLoader)
        } else {
            siteColorAnim = ValueAnimator.ofArgb(startLoader, targetLoader).apply {
                duration = 260
                addUpdateListener { applyLoaderColor(it.animatedValue as Int) }
                start()
            }
        }
    }

    /** Glass clarity changed: every live Glass surface takes the new reflection
     *  strength; fills are recoloured by setSite/tintCard via updateIsland. */
    fun refreshGlass() {
        if (!Palette.glass) return
        fun walk(v: View) {
            (v.background as? Glass)?.clarity = Palette.clarity
            if (v is android.view.ViewGroup) for (i in 0 until v.childCount) walk(v.getChildAt(i))
        }
        walk(this)  // card, bubble, plus and the address field all live under the island
        cardBackdrop.applyClarity(); bubbleBackdrop.applyClarity(); plusBackdrop.applyClarity(); mediaBackdrop.applyClarity()
        pinBackdrops.forEach { it.applyClarity(); it.targetAlpha = pillBackdropAlpha() }
        cardBackdrop.targetAlpha = backdropAlpha(); bubbleBackdrop.targetAlpha = pillBackdropAlpha(); plusBackdrop.targetAlpha = pillBackdropAlpha(); mediaBackdrop.targetAlpha = pillBackdropAlpha()
        card.invalidate(); bubble.invalidate(); plus.invalidate(); pinRow.invalidate()
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        // Sampling exists in Glass theme only; other themes never capture.
        main.removeCallbacks(backdropTick); backdropLooping = false
        // A detach mid-collapse killed the guard's release: never leave the
        // idle pill stuck on the menu's hard blur after a re-attach.
        if (!face.big) { collapseGuard = false; cardBackdrop.hardBlur = false }
        scheduleBackdrop(0)
    }

    override fun onDetachedFromWindow() {
        stopJellyImmediately()
        main.removeCallbacks(backdropTick); backdropLooping = false
        main.removeCallbacks(backdropSettle)
        main.removeCallbacks(fanDwell); main.removeCallbacks(fanDetentCheck)
        removeCallbacks(neckFollow); neckFollowTicks = 0
        siteColorAnim?.cancel()
        cardBackdrop.clear(); bubbleBackdrop.clear(); plusBackdrop.clear(); mediaBackdrop.clear(); pinBackdrops.forEach { it.clear() }
        backdropActive = false
        collapseGuard = false
        pendingCmd = null
        menuCopyReset?.let { main.removeCallbacks(it); menuCopyReset = null }
        main.removeCallbacksAndMessages(null)
        removeCallbacks(dripWhenPill)
        vt?.recycle(); vt = null
        tintAnim?.cancel()
        super.onDetachedFromWindow()
    }

    /**
     * Kyant0 backdrop sample: one PixelCopy capture of the page by the island
     * row, cropped per surface. Glass theme only, never incognito; a blank
     * capture falls back to the drawn opaque glass. One capture in flight:
     * a scroll during it marks the frame dirty and the freshest page is
     * recaptured the moment it lands — frames are never queued stale.
     */
    private fun sampleBackdrop() {
        if (!Palette.glass || !KyantGlass.supported || incognito || !isShown) {
            if (backdropActive) {
                cardBackdrop.clear(); bubbleBackdrop.clear(); plusBackdrop.clear(); mediaBackdrop.clear(); pinBackdrops.forEach { it.clear() }
                backdropActive = false
            }
            return
        }
        if (backdropBusy) { backdropDirty = true; return }
        backdropBusy = true
        lastCaptureAt = SystemClock.uptimeMillis()
        host.islandBackdrop(this) { sample ->
            backdropBusy = false
            if (!Palette.glass || incognito || !isShown) {
                cardBackdrop.clear(); bubbleBackdrop.clear(); plusBackdrop.clear(); mediaBackdrop.clear(); pinBackdrops.forEach { it.clear() }
                backdropActive = false
                KyantGlass.release(sample)
                return@islandBackdrop
            }
            // Radii arrays only when the radius moved: this runs per
            // captured frame while scrolling.
            val r = card.bg.cornerRadius
            if (cardBackdrop.radii[0] != r) cardBackdrop.radii = floatArrayOf(r, r, r, r)
            val pr = dp(PILL_H / 2)
            if (bubbleBackdrop.radii[0] != pr) bubbleBackdrop.radii = floatArrayOf(pr, pr, pr, pr)
            if (plusBackdrop.radii[0] != pr) plusBackdrop.radii = floatArrayOf(pr, pr, pr, pr)
            if (mediaBackdrop.radii[0] != pr) mediaBackdrop.radii = floatArrayOf(pr, pr, pr, pr)
            pinBackdrops.forEach {
                if (it.radii[0] != pr) it.radii = floatArrayOf(pr, pr, pr, pr)
                it.targetAlpha = pillBackdropAlpha()
            }
            // Strength first, so a first frame fades to the right alpha.
            // Hidden bubble/plus keep their last frame: clearing them made
            // the backdrop pop back in when they reappeared.
            cardBackdrop.targetAlpha = backdropAlpha(); bubbleBackdrop.targetAlpha = pillBackdropAlpha(); plusBackdrop.targetAlpha = pillBackdropAlpha(); mediaBackdrop.targetAlpha = pillBackdropAlpha()
            backdropActive = cardBackdrop.setSample(sample, card)
            if (bubble.isShown) bubbleBackdrop.setSample(sample, bubble)
            if (plus.isShown && plus.alpha > 0.5f) plusBackdrop.setSample(sample, plus)
            if (mediaBtn.isShown) mediaBackdrop.setSample(sample, mediaBtn)
            if (pinRow.isShown) pinButtons.forEachIndexed { i, b -> pinBackdrops.getOrNull(i)?.setSample(sample, b) }
            KyantGlass.release(sample)
            if (backdropDirty) {
                backdropDirty = false
                // Always recapture once: this is the final settle frame when
                // the scroll ended mid-capture. Paced to one capture start
                // per 40ms so back-to-back PixelCopy bursts don't jank the
                // scroll they are trying to keep live.
                val wait = 40 - (SystemClock.uptimeMillis() - lastCaptureAt)
                if (wait > 0) main.postDelayed({ sampleBackdrop() }, wait) else sampleBackdrop()
            }
        }
    }

    fun setLoading(on: Boolean) { card.loading = on }

    /** Page loading: early stall traces the pill border; once bytes flow it fills left to right (downloads win). */
    fun setProgress(p: Int) {
        if (downloadOn) { card.loading = false; return }
        card.loading = p in 1..20
        if (p in 1..99) {
            main.removeCallbacks(idleFillOut)
            // A fade-out from the last load may still be running: cancel it
            // (and its reset end action) or the fill vanishes mid-load.
            idleFill.animate().cancel(); idleFill.animate().withEndAction(null)
            idleFill.alpha = 0.62f
            idleFill.animateTo(p / 100f)
        } else if (idleFill.p > 0f) { idleFill.animateTo(1f); main.removeCallbacks(idleFillOut); main.postDelayed(idleFillOut, 280) }
    }

    /** Show a subtle colored dot when browsing in a non-default Space (null hides it). */
    fun setSpaceColor(color: Int?) {
        val changed = color != activeSpaceColor
        activeSpaceColor = color
        refreshSpaceDot()
        if (changed && color != null) {
            spaceDot.scaleX = 1.75f; spaceDot.scaleY = 1.75f
            spaceDot.spring(Spring.SCALE_X, 1f, 460f, 0.52f)
            spaceDot.spring(Spring.SCALE_Y, 1f, 460f, 0.52f)
        }
    }

    private fun refreshSpaceDot() {
        val c = activeSpaceColor
        if (c == null) {
            spaceDot.visibility = GONE
            return
        }
        val ring = if (incognito) Palette.SOLID_INCOG else Palette.SOLID
        (spaceDot.background as? GradientDrawable)?.apply {
            setColor(c)
            setStroke(dpi(1.6f), ring)
        }
        spaceDot.visibility = VISIBLE
    }

    fun setTabCount(n: Int) {
        val t = if (n > 99) ":D" else n.toString()
        if (miniTabs.text.toString() == t) return
        miniTabs.text = t
        miniTabs.spring(Spring.SCALE_X, 1f, from = 0.6f, damping = 0.4f); miniTabs.spring(Spring.SCALE_Y, 1f, from = 0.6f, damping = 0.4f)
    }

    /** The single nav arrow handles Back (tap/swipe left) and Forward (swipe right/hold). */
    fun setNav(back: Boolean, fwd: Boolean) {
        val wasAny = canBack || canForward
        canBack = back
        canForward = fwd
        val show = back || fwd
        navTile.visibility = if (show) VISIBLE else GONE
        if (show) {
            navBack.rotation = if (back) 180f else 0f
            navTile.contentDescription = when {
                back && fwd -> "Back (tap or swipe left), forward (swipe right or hold)"
                fwd -> "Forward"
                else -> "Back"
            }
        }
        fitTitle()
        if (show && !wasAny) navBack.spring(Spring.SCALE_X, 1f, from = 0.4f, damping = 0.45f).also { navBack.spring(Spring.SCALE_Y, 1f, from = 0.4f, damping = 0.45f) }
    }

    /**
     * The title sits in the middle of what you see: between the logo tile and the back arrow's
     * glyph (not the arrow's whole slot), else between the tile and the pill's end.
     */
    private fun textR() = if (navTile.visibility == VISIBLE) 5f + TILE_W / 2 + 16f else 18f  // the chevron glyph is ~5dp wide

    private fun fitTitle() {
        val lp = idleText.layoutParams as? FrameLayout.LayoutParams ?: return
        val r = dpi(textR())
        if (lp.rightMargin != r) { lp.rightMargin = r; idleText.layoutParams = lp; if (face == Face.IDLE) resize() }
    }

    /** Funky tap: the arrow darts the way it points and springs back, the tile squishes. */
    private fun navTap(dir: Int) {
        val a = navBack
        a.spring(Spring.TX, 0f, from = dp(7f) * dir, damping = 0.35f)
        navTile.spring(Spring.SCALE_X, 1f, from = 0.88f, damping = 0.4f)
        navTile.spring(Spring.SCALE_Y, 1f, from = 0.88f, damping = 0.4f)
        host.islandNav(dir)
    }

    fun setEngine(color: Int, letter: String, icon: Bitmap?) = engineBtn.set(color, letter, icon)

    fun setSuggestCount(n: Int) {
        if (suggestCount == n) return
        suggestCount = n
        if (face == Face.ADDRESS) resize()
    }

    fun setReading(mini: Boolean) {
        if (readingMini == mini) return
        readingMini = mini
        if (!face.big && face != Face.FLASH) setFace(restingFace())
    }

    val isReading get() = readingMini

    private var readProgress = 0f

    fun setReadProgress(p: Float) {
        val clamped = p.coerceIn(0f, 1f)
        readProgress = clamped
        if (face != Face.MINI) return
        if (abs(clamped - miniFill.p) >= 0.004f || clamped == 0f || clamped == 1f) {
            miniFill.p = clamped
        }
    }

    // Upstream dropped the dead media sub-line; art stays in the API but the
    // media logo is bare (no box), so artwork is not applied to the thumb.
    fun setMedia(title: String?, playing: Boolean, color: Int, letter: String, icon: Bitmap?, art: Bitmap? = null) {
        val was = mediaOn
        mediaOn = title != null
        if (title != null) {
            mediaTitle.text = title
            val res = if (playing) R.drawable.ic_pause else R.drawable.ic_play
            playIcon.setImageResource(res)
            mediaBtnIcon.setImageResource(res)
            mediaBtn.contentDescription = "${if (playing) "Pause" else "Play"} $title"
            mediaThumb.set(color, letter, icon); mediaThumb.setArt(art)
            mediaBtnThumb.set(color, letter, icon); mediaBtnThumb.setArt(art)
        }
        if (was != mediaOn && !face.big && face != Face.FLASH) {
            updateMediaBtn()
            resize()
        }
    }

    private var dlDone = false

    fun setDownload(name: String?, progress: Float, sub: String, done: Boolean) {
        val was = downloadOn
        downloadOn = name != null
        if (downloadOn) card.loading = false
        // the pill itself fills up with the site's colour as the file comes in, then fades away
        if (name != null) {
            main.removeCallbacks(idleFillOut)
            idleFill.animate().cancel(); idleFill.animate().withEndAction(null); idleFill.alpha = 1f
            if (!was) {
                if (readingMini) { readingMini = false; if (!face.big && face != Face.FLASH) setFace(Face.IDLE) }
                idleFill.animate().cancel(); idleFill.alpha = 1f; idleFill.p = 0f
            }
            idleFill.animateTo(if (done) 1f else progress.coerceIn(0.02f, 1f))
            if (done) main.postDelayed(idleFillOut, 1400)
        } else if (was && idleFill.p > 0f) main.post(idleFillOut)
        if (name != null) {
            dlTitle.text = name
            dlPct.text = if (done) "Done" else "${(progress * 100).toInt().coerceIn(0, 100)}%"
            if (!was) dlFill.p = 0f
            dlFill.animateTo(if (done) 1f else progress.coerceIn(0f, 1f))
            dlDone = done
            dlTile.setIcon(loaderColor(), if (done) R.drawable.ic_check else R.drawable.ic_download)
            bubbleRing.progress = progress; bubbleRing.glyph = if (done) "✓" else "↓"
        }
        if (was != downloadOn && !face.big && face != Face.FLASH) setFace(restingFace())
        else if (face == Face.MEDIA) { resize(); updateBubble() }
    }

    private val unflash = Runnable { if (face == Face.FLASH) setFace(restingFace()) }

    /** Short confirmation ("✓ Copied"). Replaces toasts. */
    /**
     * A page saved for later: the card that just dropped into the pill lands as a small page in
     * it (overshooting, leaning, then settling) next to "Saved · 3 for later".
     */
    fun flashSaved(page: android.graphics.Bitmap, count: Int) {
        if (face == Face.ASK || face == Face.ADDRESS || face == Face.ACTIONS) return
        flashIcon.apply {
            visibility = VISIBLE; setImageBitmap(page); imageTintList = null; scaleType = ImageView.ScaleType.CENTER_CROP
            outlineProvider = object : android.view.ViewOutlineProvider() {
                override fun getOutline(v: View, o: android.graphics.Outline) = o.setRoundRect(0, 0, v.width, v.height, dp(5f))
            }
            clipToOutline = true
            layoutParams = (layoutParams as LinearLayout.LayoutParams).apply { width = dpi(22f); height = dpi(30f) }
        }
        val more = if (count > 1) "  ·  $count for later" else "  ·  read it later"
        flashText.text = android.text.SpannableString("Saved$more").apply {
            setSpan(android.text.style.ForegroundColorSpan(soft), 5, length, 0)
            setSpan(android.text.style.RelativeSizeSpan(0.9f), 5, length, 0)
            // "Saved" is the one word in Orion's display face
            if (android.os.Build.VERSION.SDK_INT >= 28) setSpan(android.text.style.TypefaceSpan(Kit.FUNKY), 0, 5, 0)
        }
        val sw = resources.displayMetrics.widthPixels.toFloat()
        flashWidth = (android.text.Layout.getDesiredWidth(flashText.text, flashText.paint) + dp(22f + 8f + 44f)).coerceIn(dp(120f), (sw - dp(80f)).coerceAtLeast(dp(120f)))
        main.removeCallbacks(unflash)
        setFace(Face.FLASH)
        // the page lands: big and tilted, then settles with a bounce; the words slide in after it
        flashIcon.scaleX = 1.9f; flashIcon.scaleY = 1.9f; flashIcon.rotation = -16f; flashIcon.translationY = -dp(10f)
        flashIcon.spring(Spring.SCALE_X, 1f, 420f, 0.45f); flashIcon.spring(Spring.SCALE_Y, 1f, 420f, 0.45f)
        flashIcon.spring(Spring.ROT, -6f, 260f, 0.35f); flashIcon.spring(Spring.TY, 0f, 420f, 0.5f)
        flashText.alpha = 0f; flashText.translationX = -dp(14f)
        flashText.animate().alpha(1f).translationX(0f).setStartDelay(90).setDuration(260)
            .setInterpolator(android.view.animation.DecelerateInterpolator(2f)).start()
        main.postDelayed(unflash, 1900)
    }

    /** Back to a line icon after [flashSaved] showed a page there. */
    private fun plainFlashIcon() {
        if (!flashIcon.clipToOutline) return
        flashIcon.stopSprings(); flashIcon.rotation = 0f; flashIcon.scaleX = 1f; flashIcon.scaleY = 1f; flashIcon.translationY = 0f
        flashIcon.clipToOutline = false; flashIcon.scaleType = ImageView.ScaleType.FIT_CENTER
        flashIcon.layoutParams = (flashIcon.layoutParams as LinearLayout.LayoutParams).apply { width = dpi(17f); height = dpi(17f) }
        flashText.animate().cancel(); flashText.alpha = 1f; flashText.translationX = 0f
    }

    fun flash(text: String) {
        if (face == Face.ASK || face == Face.ADDRESS || face == Face.ACTIONS) return
        val (res, msg) = Kit.glyph(text)
        plainFlashIcon()
        flashText.text = msg
        flashIcon.visibility = if (res != null) VISIBLE else GONE
        res?.let { flashIcon.setImageResource(it) }
        flashIcon.imageTintList = android.content.res.ColorStateList.valueOf(ink)
        val sw = resources.displayMetrics.widthPixels.toFloat()
        val iconW = if (res != null) dp(25f) else 0f
        flashWidth = (flashText.paint.measureText(msg) + iconW + dp(44f)).coerceIn(dp(120f), (sw - dp(80f)).coerceAtLeast(dp(120f)))
        main.removeCallbacks(unflash)
        setFace(Face.FLASH)
        main.postDelayed(unflash, 1600)
    }

    /** A question inside the island (permissions, open in app, downloads). Dismissing = no. */
    /** timeoutMs > 0: a passing offer (not a question that must be answered) that quietly goes away. */
    fun ask(icon: String, title: String, sub: String, no: String?, yes: String, timeoutMs: Long = 0, cb: (Boolean) -> Unit) {
        if (pendingAsk != null) {
            askQueue.addLast(AskReq(icon, title, sub, no, yes, timeoutMs, cb))
            return
        }
        showAsk(AskReq(icon, title, sub, no, yes, timeoutMs, cb))
    }

    private fun showAsk(req: AskReq) {
        pendingAsk = req.cb
        if (req.timeoutMs > 0) main.postDelayed({ if (pendingAsk === req.cb && face == Face.ASK) answer(false) }, req.timeoutMs)
        val bg = loaderColor()
        val light = (0.2126 * Color.red(bg) + 0.7152 * Color.green(bg) + 0.0722 * Color.blue(bg)) / 255 > 0.6
        val fg = if (light) 0xFF1C1C1E.toInt() else 0xFFFFFFFF.toInt()
        askIcon.background = rounded(bg, dp(11f))
        val res = Kit.glyph(req.icon).first
        askGlyph.visibility = if (res != null) VISIBLE else GONE
        askText.visibility = if (res != null) GONE else VISIBLE
        res?.let { askGlyph.setImageResource(it) }
        askGlyph.imageTintList = android.content.res.ColorStateList.valueOf(fg)
        askText.text = req.icon; askText.setTextColor(fg)
        askTitle.text = req.title; askSub.text = req.sub
        askNo.text = req.no ?: ""; askNo.visibility = if (req.no == null) GONE else VISIBLE; askYes.text = req.yes
        Haptics.tick(card)
        setFace(Face.ASK)
    }

    private fun answer(yes: Boolean) {
        val cb = pendingAsk ?: return
        pendingAsk = null
        if (yes) Haptics.confirm(card) else Haptics.reject(card)
        val next = askQueue.removeFirstOrNull()
        cb(yes)
        if (next != null) showAsk(next) else setFace(restingFace())
    }

    /** prefill: null = current URL (selected), "" = empty. commands = show the command list. */
    fun openAddress(prefill: String?, commands: Boolean = false) {
        chipScroll?.visibility = GONE
        setFace(Face.ADDRESS)
        // the current page reads site-first ("theverge.com/tech/…"), like One UI's internet bar
        shownAddress = if (!commands && prefill == null) shortUrl(currentUrl) else ""
        val text = if (commands) ">" else prefill ?: shownAddress
        addressInput.setText(text)
        host.islandAddressChanged(if (text == shownAddress && text.isNotEmpty()) currentUrl else text)
        main.postDelayed({
            addressInput.requestFocus()
            // select it all with the cursor at the start, so the site name stays in view
            if (prefill == null && text.isNotEmpty()) addressInput.setSelection(addressInput.length(), 0)
            else addressInput.setSelection(addressInput.length())
            imm.showSoftInput(addressInput, 0)
        }, 60)
    }

    /** What the address field shows for the current page, and what Enter maps back to [currentUrl]. */
    private var shownAddress = ""

    private fun shortUrl(u: String) = u.removePrefix("https://").removePrefix("http://").removePrefix("www.").removeSuffix("/")

    /** Quick actions: a grid that grows out of the pill. */
    /**
     * Redesigned bottom-sheet menu:
     * - Webpage: Handle+Header (domain, Shield, Edit) -> Zoom pill -> Swipeable 2-page 2x4 grid -> Pinned Thumb Dock.
     * - Home: Handle+Header (QUICK ACTIONS, Edit) -> Symmetrical 2x4 grid (bottom row = thumb zone).
     */
    fun openActions(spec: MenuSpec) {
        menuCopyReset?.let { main.removeCallbacks(it); menuCopyReset = null }
        main.removeCallbacks(longPress)
        main.removeCallbacks(fanDwell)
        main.removeCallbacks(fanDetentCheck)
        main.removeCallbacks(navHold)
        removeCallbacks(neckFollow); neckFollowTicks = 0
        stopJellyImmediately()
        vt?.recycle(); vt = null
        activePointerId = MotionEvent.INVALID_POINTER_ID
        moved = false; crossed = false; dragAxis = 0
        fanArmed = false; fanActive = false; navTouch = false; navHoldFired = false; navCrossedDir = 0
        brL.hot = false; brR.hot = false
        card.spring(Spring.SCALE_X, 1f, 480f, 0.72f)
        card.spring(Spring.SCALE_Y, 1f, 480f, 0.72f)
        card.spring(Spring.TX, 0f, 480f, 0.72f)
        card.spring(Spring.TY, 0f, 480f, 0.72f)
        buildMenu(spec, animate = true)
        setFace(Face.ACTIONS)
    }

    /** Rebuild menu states in place (e.g. toggling Desktop / Reader / Pin / Bookmark) without closing. */
    fun refreshActions(spec: MenuSpec) {
        if (face == Face.ACTIONS) {
            buildMenu(spec, animate = false)
            resize()
        }
    }

    private fun menuAccent(): Int = when {
        incognito -> 0xFFC4B5FF.toInt()
        Palette.theme == Theme.PAPER -> 0xFF1C1915.toInt()
        Palette.theme == Theme.WHITE -> Kit.sky()[1]
        else -> Kit.sky()[0]
    }

    private fun menuSurface(alphaHex: Int): Int {
        val acc = menuAccent()
        return (acc and 0x00FFFFFF) or (alphaHex shl 24)
    }

    private fun buildMenu(spec: MenuSpec, animate: Boolean) {
        val curPage = (actionBody.tag as? Int) ?: 0
        actionBody.removeAllViews()
        actionBody.setPadding(dpi(14f), dpi(8f), dpi(14f), dpi(14f))

        val dark = incognito || !Palette.light
        val accent = menuAccent()
        val tileH = 74f
        val hasPager = spec.onPage && spec.page2.isNotEmpty()
        val hasDock = spec.onPage && (spec.showNewTab || spec.showReload || spec.showShareCopy)
        val hasZoom = spec.onPage && spec.textZoom != null

        // 1) Drag handle + compact header bar (drag down anywhere on header to dismiss)
        val headerWrap = LinearLayout(context).apply {
            orientation = VERTICAL
            var gy0 = 0f
            var dragging = false
            setOnTouchListener { _, e ->
                when (e.actionMasked) {
                    MotionEvent.ACTION_DOWN -> { gy0 = e.rawY; dragging = false; true }
                    MotionEvent.ACTION_MOVE -> {
                        val dy = (e.rawY - gy0).coerceAtLeast(0f)
                        if (dy > dp(6f)) dragging = true
                        if (dragging) card.translationY = dy
                        true
                    }
                    MotionEvent.ACTION_UP -> {
                        val dy = e.rawY - gy0
                        if (dragging && dy > dp(56f)) {
                            card.spring(Spring.TY, 0f, 340f, 0.72f)
                            rest()
                        } else {
                            card.spring(Spring.TY, 0f, 340f, 0.65f)
                        }
                        dragging = false
                        true
                    }
                    MotionEvent.ACTION_CANCEL -> {
                        card.spring(Spring.TY, 0f, 340f, 0.65f)
                        dragging = false
                        true
                    }
                    else -> false
                }
            }
        }
        val handle = View(context).apply {
            background = rounded(if (dark) 0x47FFFFFF else 0x33000000, dp(2f))
        }
        headerWrap.addView(handle, LayoutParams(dpi(36f), dpi(4f)).apply {
            gravity = Gravity.CENTER_HORIZONTAL
            topMargin = dpi(2f); bottomMargin = dpi(8f)
        })

        val headerRow = LinearLayout(context).apply {
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dpi(4f), 0, dpi(2f), dpi(6f))
        }
        if (spec.onPage) {
            if (spec.favicon != null) {
                val fav = ImageView(context).apply {
                    setImageBitmap(spec.favicon)
                    scaleType = ImageView.ScaleType.CENTER_CROP
                    clipToOutline = true
                    outlineProvider = object : android.view.ViewOutlineProvider() {
                        override fun getOutline(v: View, o: android.graphics.Outline) = o.setRoundRect(0, 0, v.width, v.height, dp(4f))
                    }
                }
                headerRow.addView(fav, LayoutParams(dpi(16f), dpi(16f)).apply { marginEnd = dpi(7f) })
            } else if (spec.secure) {
                headerRow.addView(icon(R.drawable.ic_lock, 13.5f, soft), LayoutParams(dpi(14f), dpi(14f)).apply { marginEnd = dpi(6f) })
            }
        }
        val titleTv = label(12.5f, if (spec.onPage) ink else soft, true).apply {
            text = spec.title.uppercase()
            letterSpacing = 0.08f
            setSingleLine()
            ellipsize = TextUtils.TruncateAt.END
        }
        headerRow.addView(titleTv, LayoutParams(0, -2, 1f).apply { marginEnd = dpi(8f) })

        fun headerCircle(res: Int, desc: String, active: Boolean = false, showDot: Boolean = false, onClick: () -> Unit): FrameLayout {
            val btn = FrameLayout(context).apply {
                contentDescription = desc
                background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(if (active) menuSurface(if (dark) 0x33 else 0x1E) else raised)
                    if (active) setStroke(dpi(1f), menuSurface(if (dark) 0x66 else 0x44))
                }
                val iv = icon(res, 17f, if (active) accent else ink)
                addView(iv, FrameLayout.LayoutParams(dpi(17f), dpi(17f), Gravity.CENTER))
                if (showDot) {
                    val dot = View(context).apply {
                        background = GradientDrawable().apply {
                            shape = GradientDrawable.OVAL
                            setColor(accent)
                        }
                    }
                    addView(dot, FrameLayout.LayoutParams(dpi(5.5f), dpi(5.5f), Gravity.TOP or Gravity.END).apply {
                        topMargin = dpi(6f); marginEnd = dpi(6f)
                    })
                }
                setOnTouchListener(pressSpring)
                setOnClickListener {
                    if (pendingCmd != null || face != Face.ACTIONS) return@setOnClickListener
                    Haptics.tap(it)
                    alive(iv, res)
                    onClick()
                }
            }
            return btn
        }

        if (spec.showShield) {
            val shRes = if (spec.shieldActive) R.drawable.ic_shield else R.drawable.ic_shield_off
            headerRow.addView(
                headerCircle(shRes, "Shield", active = spec.shieldActive, showDot = spec.shieldActive) {
                    fireCmd("shield", 120L)
                },
                LayoutParams(dpi(34f), dpi(34f)).apply { marginEnd = dpi(6f) },
            )
        }
        headerRow.addView(
            headerCircle(R.drawable.ic_edit, "Edit menu") {
                fireCmd("edit", 120L)
            },
            LayoutParams(dpi(34f), dpi(34f)),
        )
        headerWrap.addView(headerRow)
        actionBody.addView(headerWrap)

        // 2) Scrollable middle section (zoom bar + pager/grid + tab bar) so header and Thumb Dock stay pinned in landscape/split-screen
        val middleWrap = LinearLayout(context).apply { orientation = VERTICAL }
        val middleScroll = android.widget.ScrollView(context).apply {
            isVerticalScrollBarEnabled = false
            overScrollMode = OVER_SCROLL_IF_CONTENT_SCROLLS
            addView(middleWrap, LayoutParams(-1, -2))
        }
        actionBody.addView(middleScroll, LayoutParams(-1, 0, 1f))

        // Compact zoom control bar (Webpage only)
        if (hasZoom) {
            middleWrap.addView(
                textStepper(spec.textZoom!!, dark),
                LayoutParams(-1, dpi(44f)).apply { bottomMargin = dpi(10f) },
            )
        }

        // 3) Action grid (Swipeable 2-page for Webpage, symmetrical 2x4 for Home)
        val animatedItems = ArrayList<View>()
        if (hasPager) {
            val tabBar = LinearLayout(context).apply {
                gravity = Gravity.CENTER
                orientation = HORIZONTAL
            }
            val indicatorWrap = LinearLayout(context).apply {
                gravity = Gravity.CENTER
                orientation = HORIZONTAL
                background = rounded(if (dark) 0x16FFFFFF else 0x0E000000, dp(14f))
                setPadding(dpi(3f), dpi(3f), dpi(3f), dpi(3f))
            }
            val tabLabels = arrayOf("Page", "Tools")
            val tabViews = Array(2) { idx ->
                label(11.5f, soft, true).apply {
                    text = tabLabels[idx]
                    gravity = Gravity.CENTER
                    setPadding(dpi(14f), dpi(4f), dpi(14f), dpi(4f))
                }
            }
            fun styleTabs(pageIdx: Int) {
                actionBody.tag = pageIdx
                for (k in 0..1) {
                    val active = k == pageIdx
                    tabViews[k].setTextColor(if (active) ink else soft)
                    tabViews[k].alpha = if (active) 1f else 0.72f
                    tabViews[k].background = if (active) rounded(if (dark) 0x26FFFFFF else 0xFFFFFFFF.toInt(), dp(11f)) else null
                }
            }

            val pagerW = (min(resources.displayMetrics.widthPixels - dp(24f), dp(440f)) - dp(28f)).toInt().coerceAtLeast(dpi(240f))
            val pageViews = listOf(
                buildGridPage(spec.page1, tileH, dark, accent, animatedItems, collectAnim = curPage == 0),
                buildGridPage(spec.page2, tileH, dark, accent, animatedItems, collectAnim = curPage == 1),
            )
            val pagerTrack = LinearLayout(context).apply { orientation = HORIZONTAL }
            pageViews.forEach { pv -> pagerTrack.addView(pv, LayoutParams(pagerW, -2)) }

            val pager = object : HorizontalScrollView(context) {
                var page = curPage.coerceIn(0, 1)
                fun snapTo(targetPage: Int, smooth: Boolean = true) {
                    page = targetPage.coerceIn(0, 1)
                    styleTabs(page)
                    val x = page * pagerW
                    if (smooth) smoothScrollTo(x, 0) else scrollTo(x, 0)
                }
                override fun onTouchEvent(ev: MotionEvent): Boolean {
                    val handled = super.onTouchEvent(ev)
                    if (ev.actionMasked == MotionEvent.ACTION_UP || ev.actionMasked == MotionEvent.ACTION_CANCEL) {
                        val threshold = if (page == 0) pagerW * 0.28f else pagerW * 0.72f
                        val next = if (scrollX > threshold) 1 else 0
                        if (next != page) Haptics.tick(this)
                        post { snapTo(next, smooth = true) }
                    }
                    return handled
                }
            }.apply {
                isHorizontalScrollBarEnabled = false
                overScrollMode = OVER_SCROLL_NEVER
                addView(pagerTrack)
                post { scrollTo(curPage.coerceIn(0, 1) * pagerW, 0) }
            }

            for (k in 0..1) {
                tabViews[k].setOnClickListener {
                    Haptics.tick(it)
                    pager.snapTo(k, smooth = true)
                }
                indicatorWrap.addView(tabViews[k])
            }
            tabBar.addView(indicatorWrap)
            styleTabs(curPage.coerceIn(0, 1))

            middleWrap.addView(pager, LayoutParams(-1, -2))
            middleWrap.addView(tabBar, LayoutParams(-1, dpi(30f)).apply { topMargin = dpi(6f) })
        } else {
            val grid = buildGridPage(spec.page1, tileH, dark, accent, animatedItems, collectAnim = true)
            middleWrap.addView(grid, LayoutParams(-1, -2))
        }

        // 4) Pinned Thumb Dock (Bottom Row, higher contrast, Webpage only)
        var dockWrap: LinearLayout? = null
        if (hasDock) {
            dockWrap = LinearLayout(context).apply { orientation = VERTICAL }
            val dockDivider = View(context).apply {
                setBackgroundColor(if (dark) 0x0FFFFFFF else 0x10000000)
            }
            dockWrap.addView(dockDivider, LayoutParams(-1, dpi(1f)).apply {
                topMargin = dpi(7f); marginStart = dpi(4f); marginEnd = dpi(4f)
            })
            dockWrap.addView(buildThumbDock(spec, dark, accent), LayoutParams(-1, dpi(54f)).apply { topMargin = dpi(8f) })
            actionBody.addView(dockWrap, LayoutParams(-1, -2))
        }

        // Measure header, scrollable middle, and pinned dock separately because ScrollView uses weight=1f.
        val sheetW = min(resources.displayMetrics.widthPixels - dp(24f), dp(440f)).toInt()
        val innerW = (sheetW - actionBody.paddingLeft - actionBody.paddingRight).coerceAtLeast(1)
        val wSpec = MeasureSpec.makeMeasureSpec(innerW, MeasureSpec.EXACTLY)
        val hSpec = MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED)
        headerWrap.measure(wSpec, hSpec)
        middleWrap.measure(wSpec, hSpec)
        val dockH = if (dockWrap != null) { dockWrap.measure(wSpec, hSpec); dockWrap.measuredHeight } else 0
        menuTargetH = (actionBody.paddingTop + actionBody.paddingBottom +
            headerWrap.measuredHeight + middleWrap.measuredHeight + dockH).toFloat() + dp(4f)

        if (animate) {
            animatedItems.forEachIndexed { i, v ->
                val delay = 30L + i * 22L
                v.alpha = 0f; v.translationY = dp(10f); v.scaleX = 0.88f; v.scaleY = 0.88f
                v.animate().alpha(1f).translationY(0f).scaleX(1f).scaleY(1f)
                    .setStartDelay(delay).setDuration(300)
                    .setInterpolator(android.view.animation.OvershootInterpolator(1.5f)).start()
            }
        }
    }

    private fun buildGridPage(
        items: List<Action>,
        tileH: Float,
        dark: Boolean,
        accent: Int,
        animOut: MutableList<View>,
        collectAnim: Boolean,
    ): LinearLayout {
        val page = LinearLayout(context).apply { orientation = VERTICAL }
        val perRow = 4
        val chunks = items.chunked(perRow)
        chunks.forEachIndexed { rowIdx, chunk ->
            val r = LinearLayout(context).apply { orientation = HORIZONTAL }
            chunk.forEach { a ->
                val cell = actionCell(a, dark, accent)
                r.addView(cell, LayoutParams(0, dpi(tileH), 1f))
                if (collectAnim) animOut += cell
            }
            repeat(perRow - chunk.size) { r.addView(View(context), LayoutParams(0, 1, 1f)) }
            page.addView(r, LayoutParams(-1, -2).apply { if (rowIdx > 0) topMargin = dpi(6f) })
        }
        return page
    }

    private fun buildThumbDock(spec: MenuSpec, dark: Boolean, accent: Int): LinearLayout {
        // ~4-5% higher luminance contrast than grid tiles (`raised` = 0x1FFFFFFF over #1C1C1E ~= #38383A)
        val dockBg = when {
            incognito -> 0xFF4C4363.toInt()
            dark -> 0xFF424247.toInt()
            Palette.theme == Theme.PAPER -> 0xFFD5C5A3.toInt()
            else -> 0xFFE2E2E8.toInt()
        }
        val dockStroke = if (dark) 0x28FFFFFF else 0x18000000
        fun pillBg() = GradientDrawable().apply {
            setColor(dockBg)
            cornerRadius = dp(27f)
            setStroke(dpi(1f), dockStroke)
        }
        val dock = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        if (spec.showNewTab) {
            val newTabBtn = FrameLayout(context).apply {
                background = pillBg()
                contentDescription = "New tab (hold for Incognito)"
                val plusIv = icon(R.drawable.ic_plus, 21f, ink)
                addView(plusIv, FrameLayout.LayoutParams(dpi(21f), dpi(21f), Gravity.CENTER))
                // Subtle corner dot cue for long-press Incognito (aligned cleanly to the pill curve)
                val dot = View(context).apply {
                    background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(accent); alpha = 210 }
                }
                addView(dot, FrameLayout.LayoutParams(dpi(4.5f), dpi(4.5f), Gravity.TOP or Gravity.END).apply {
                    topMargin = dpi(8.5f); marginEnd = dpi(10.5f)
                })
                setOnTouchListener(pressSpring)
                setOnClickListener {
                    if (pendingCmd != null || face != Face.ACTIONS) return@setOnClickListener
                    Haptics.tap(it); alive(plusIv, R.drawable.ic_plus)
                    fireCmd("newtab", 130L)
                }
                setOnLongClickListener {
                    if (pendingCmd != null || face != Face.ACTIONS) return@setOnLongClickListener false
                    Haptics.threshold(it)
                    fireCmd("incognito", 60L)
                    true
                }
            }
            dock.addView(newTabBtn, LayoutParams(0, -1, 1f).apply { marginEnd = dpi(8f) })
        }

        if (spec.showReload) {
            val reloadBtn = FrameLayout(context).apply {
                background = pillBg()
                contentDescription = "Reload page"
                val relIv = icon(R.drawable.ic_reload, 20f, ink)
                addView(relIv, FrameLayout.LayoutParams(dpi(20f), dpi(20f), Gravity.CENTER))
                setOnTouchListener(pressSpring)
                setOnClickListener {
                    if (pendingCmd != null || face != Face.ACTIONS) return@setOnClickListener
                    Haptics.tap(it); alive(relIv, R.drawable.ic_reload)
                    fireCmd("reload", 220L)
                }
            }
            dock.addView(reloadBtn, LayoutParams(0, -1, 1f).apply { marginEnd = dpi(8f) })
        }

        if (spec.showShareCopy) {
            val split = LinearLayout(context).apply {
                orientation = HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                background = pillBg()
                clipToOutline = true
            }
            val shareHalf = LinearLayout(context).apply {
                gravity = Gravity.CENTER
                orientation = HORIZONTAL
                contentDescription = "Share link"
                val shIv = icon(R.drawable.ic_share, 18f, ink)
                addView(shIv, LayoutParams(dpi(18f), dpi(18f)).apply { marginEnd = dpi(7f) })
                addView(label(13.5f, ink, true).apply { text = "Share" })
                setOnTouchListener(pressSpring)
                setOnClickListener {
                    if (pendingCmd != null || face != Face.ACTIONS) return@setOnClickListener
                    Haptics.tap(it); alive(shIv, R.drawable.ic_share)
                    fireCmd("share", 140L)
                }
            }
            val divider = View(context).apply {
                setBackgroundColor(if (dark) 0x24FFFFFF else 0x1A000000)
            }
            val copyHalf = FrameLayout(context).apply {
                contentDescription = "Copy link"
                val copyIv = icon(R.drawable.ic_link, 19f, ink)
                addView(copyIv, FrameLayout.LayoutParams(dpi(19f), dpi(19f), Gravity.CENTER))
                setOnTouchListener(pressSpring)
                setOnClickListener {
                    if (face != Face.ACTIONS) return@setOnClickListener
                    Haptics.confirm(it)
                    host.islandCommand("copy_inline")
                    copyIv.animate().cancel()
                    copyIv.scaleX = 0.6f; copyIv.scaleY = 0.6f
                    copyIv.setImageResource(R.drawable.ic_check)
                    copyIv.imageTintList = android.content.res.ColorStateList.valueOf(accent)
                    copyIv.animate().scaleX(1.1f).scaleY(1.1f).setDuration(160)
                        .withEndAction { copyIv.animate().scaleX(1f).scaleY(1f).setDuration(160).start() }.start()
                    menuCopyReset?.let { r -> main.removeCallbacks(r) }
                    val r = Runnable {
                        menuCopyReset = null
                        copyIv.setImageResource(R.drawable.ic_link)
                        copyIv.imageTintList = android.content.res.ColorStateList.valueOf(ink)
                    }
                    menuCopyReset = r
                    main.postDelayed(r, 1100L)
                }
            }
            split.addView(shareHalf, LayoutParams(0, -1, 1.35f))
            split.addView(divider, LayoutParams(dpi(1f), dpi(22f)))
            split.addView(copyHalf, LayoutParams(0, -1, 0.9f))
            dock.addView(split, LayoutParams(0, -1, 1.95f))
        }
        return dock
    }

    private fun fireCmd(id: String, delayMs: Long) {
        val r = Runnable { pendingCmd = null; host.islandCommand(id) }
        pendingCmd = r
        main.postDelayed(r, delayMs)
    }

    /** A−  Text 100%  A+ : compact pill zoom bar; tap center to reset to 100%. */
    private fun textStepper(zoom: Int, dark: Boolean) = LinearLayout(context).apply {
        gravity = Gravity.CENTER_VERTICAL
        background = GradientDrawable().apply {
            setColor(raised)
            cornerRadius = dp(22f)
            setStroke(dpi(1f), if (dark) 0x14FFFFFF else 0x0F000000)
        }
        val value = label(14f, ink, true).apply { gravity = Gravity.CENTER }
        fun show(z: Int) {
            value.text = android.text.SpannableString("Text  $z%").apply {
                setSpan(android.text.style.ForegroundColorSpan(soft), 0, 4, 0)
                setSpan(android.text.style.RelativeSizeSpan(0.84f), 0, 4, 0)
            }
        }
        show(zoom)
        fun step(d: Int) {
            show(host.islandTextSize(d))
            value.scaleX = 1.12f; value.scaleY = 1.12f
            value.spring(Spring.SCALE_X, 1f, 600f, 0.45f); value.spring(Spring.SCALE_Y, 1f, 600f, 0.45f)
        }
        fun side(textStr: String, sp: Float, d: Int, desc: String) = label(sp, ink, true).apply {
            text = textStr; gravity = Gravity.CENTER; contentDescription = desc
            setOnTouchListener(pressSpring)
            setOnClickListener { Haptics.tick(it); step(d) }
        }
        addView(side("A−", 13.5f, -1, "Smaller text"), LayoutParams(dpi(64f), -1))
        addView(value.apply {
            contentDescription = "Text size, tap for 100%"
            setOnClickListener { Haptics.tap(it); step(0) }
        }, LayoutParams(0, -1, 1f))
        addView(side("A+", 16.5f, 1, "Bigger text"), LayoutParams(dpi(64f), -1))
    }

    private fun actionCell(a: Action, dark: Boolean, accent: Int) = LinearLayout(context).apply {
        orientation = VERTICAL; gravity = Gravity.CENTER_HORIZONTAL
        val fg = if (a.on) accent else ink
        val glyph = icon(a.icon, 21f, fg)
        val tile = FrameLayout(context).apply {
            background = GradientDrawable().apply {
                cornerRadius = dp(16f)
                if (a.on) {
                    setColor(menuSurface(if (dark) 0x2E else 0x1A))
                    setStroke(dpi(1f), menuSurface(if (dark) 0x66 else 0x42))
                } else {
                    setColor(raised)
                    setStroke(dpi(1f), if (dark) 0x10FFFFFF else 0x0A000000)
                }
            }
            addView(glyph, FrameLayout.LayoutParams(dpi(22f), dpi(22f), Gravity.CENTER))
            if (a.longCmd != null) {
                val dot = View(context).apply {
                    background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(accent); alpha = 210 }
                }
                addView(dot, FrameLayout.LayoutParams(dpi(4.5f), dpi(4.5f), Gravity.TOP or Gravity.END).apply {
                    topMargin = dpi(7f); marginEnd = dpi(7f)
                })
            }
        }
        addView(tile, LayoutParams(-1, dpi(48f)).apply { setMargins(dpi(4f), dpi(2f), dpi(4f), 0) })
        addView(label(11f, if (a.on) ink else soft, a.on).apply {
            text = a.label; gravity = Gravity.CENTER; setSingleLine(); ellipsize = TextUtils.TruncateAt.END
            alpha = if (a.on) 0.95f else 0.78f
            setPadding(dpi(2f), 0, dpi(2f), 0)
        }, LayoutParams(-1, -2).apply { topMargin = dpi(6f) })
        tag = glyph to a.icon
        setOnTouchListener(pressSpring)
        setOnClickListener {
            if (pendingCmd != null || face != Face.ACTIONS) return@setOnClickListener
            Haptics.tap(it); alive(glyph, a.icon)
            fireCmd(a.id, 150L)
        }
        if (a.longCmd != null) {
            setOnLongClickListener {
                if (pendingCmd != null || face != Face.ACTIONS) return@setOnLongClickListener false
                Haptics.confirm(it); alive(glyph, a.icon)
                host.islandCommand(a.longCmd)
                true
            }
        }
    }

    /**
     * Every icon has its own little move: reload spins, the star twinkles, share flies off,
     * download drops, the moon rocks, translate flips… Played as the grid opens and on tap.
     */
    private fun alive(v: View, res: Int) {
        v.animate().cancel()
        v.rotation = 0f; v.rotationY = 0f; v.translationX = 0f; v.translationY = 0f; v.scaleX = 1f; v.scaleY = 1f
        val d = dp(6f)
        val bounce = android.view.animation.OvershootInterpolator(3f)
        fun nudge(x: Float, y: Float) = v.animate().translationX(x).translationY(y).setDuration(130).setInterpolator(Kit.EASE)
            .withEndAction { v.animate().translationX(0f).translationY(0f).setDuration(420).setInterpolator(bounce).start() }.start()
        fun wobble(deg: Float, times: Int = 3) {
            var k = 0
            fun step() {
                if (k >= times * 2) { v.animate().rotation(0f).setDuration(120).start(); return }
                val to = if (k % 2 == 0) deg else -deg; k++
                v.animate().rotation(to * (1f - k / (times * 2f + 1))).setDuration(85).withEndAction { step() }.start()
            }
            step()
        }
        fun pulse(to: Float) = v.animate().scaleX(to).scaleY(to).setDuration(140).setInterpolator(Kit.EASE)
            .withEndAction { v.animate().scaleX(1f).scaleY(1f).setDuration(460).setInterpolator(bounce).start() }.start()
        when (res) {
            R.drawable.ic_reload, R.drawable.ic_refresh -> v.animate().rotation(360f).setDuration(620).setInterpolator(Kit.EASE).withEndAction { v.rotation = 0f }.start()
            R.drawable.ic_star, R.drawable.ic_sparkles -> { pulse(1.35f); v.animate().rotation(72f).setDuration(600).setInterpolator(bounce).withEndAction { v.rotation = 0f }.start() }
            R.drawable.ic_share, R.drawable.ic_external, R.drawable.ic_link -> nudge(d, -d)
            R.drawable.ic_download, R.drawable.ic_lift_down -> nudge(0f, d)
            R.drawable.ic_lift_up -> nudge(0f, -d)
            R.drawable.ic_back -> nudge(-d, 0f)
            R.drawable.ic_forward -> nudge(d, 0f)
            R.drawable.ic_moon -> wobble(18f)
            R.drawable.ic_sun -> v.animate().rotation(90f).setDuration(600).setInterpolator(bounce).withEndAction { v.rotation = 0f }.start()
            R.drawable.ic_translate, R.drawable.ic_desktop, R.drawable.ic_phone ->
                v.animate().rotationY(360f).setDuration(650).setInterpolator(Kit.EASE).withEndAction { v.rotationY = 0f }.start()
            R.drawable.ic_bookmark -> { v.translationY = -d * 1.6f; v.animate().translationY(0f).setDuration(520).setInterpolator(android.view.animation.BounceInterpolator()).start() }
            R.drawable.ic_trash, R.drawable.ic_close, R.drawable.ic_shield_off -> wobble(14f, 2)
            R.drawable.ic_find, R.drawable.ic_search, R.drawable.ic_zoom -> { nudge(d * 0.6f, -d * 0.4f); pulse(1.2f) }
            R.drawable.ic_text_size, R.drawable.ic_reader, R.drawable.ic_shield -> pulse(1.3f)
            R.drawable.ic_incognito, R.drawable.ic_eye_off -> v.animate().scaleY(0.15f).setDuration(110).withEndAction { v.animate().scaleY(1f).setDuration(380).setInterpolator(bounce).start() }.start()
            R.drawable.ic_plus, R.drawable.ic_settings -> v.animate().rotation(180f).setDuration(560).setInterpolator(bounce).withEndAction { v.rotation = 0f }.start()
            else -> pulse(1.25f)
        }
    }

    fun setCommands(list: List<Pair<String, String>>) {
        chipScroll?.visibility = if (list.isEmpty()) GONE else VISIBLE
        if (face == Face.ADDRESS) resize()
        chips.removeAllViews()
        list.forEachIndexed { i, (id, text) ->
            val chip = TextView(context).apply {
                this.text = text; textSize = 12.5f; setTextColor(ink); gravity = Gravity.CENTER
                typeface = Kit.BOLD
                setPadding(dpi(13f), 0, dpi(13f), 0); background = rounded(raised, dp(16f))
                setOnTouchListener(pressSpring)
                setOnClickListener { Haptics.tap(it); host.islandCommand(id) }
            }
            chips.addView(chip, LayoutParams(-2, dpi(32f)).apply { if (i > 0) marginStart = dpi(8f) })
        }
    }

    fun openFind() {
        setFace(Face.FIND)
        findInput.setText(""); findCount.text = ""
        main.postDelayed({ findInput.requestFocus(); imm.showSoftInput(findInput, 0) }, 60)
    }

    fun setFindCount(text: String) { findCount.text = text }

    fun openShield(hostName: String, blocked: String, total: String, lists: String, toggleLabel: String?) {
        val dark = incognito || !Palette.light
        val accent = menuAccent()
        val blocking = toggleLabel == null || toggleLabel.startsWith("Turn off", ignoreCase = true)
        shTitle.text = "Shield · $hostName"
        shTitle.setTextColor(soft)
        shIcon.setImageResource(if (blocking) R.drawable.ic_shield else R.drawable.ic_shield_off)
        shIcon.imageTintList = android.content.res.ColorStateList.valueOf(if (blocking) accent else soft)

        shStats[0].text = blocked
        shStats[0].setTextColor(if (blocking) accent else soft)
        shStats[1].text = total
        shStats[1].setTextColor(ink)
        val cleanLists = lists.removePrefix("✓").trim().replaceFirstChar { it.uppercase() }
        val isReady = cleanLists.equals("Ready", ignoreCase = true)
        shStats[2].text = cleanLists
        shStats[2].setTextColor(if (isReady) (if (dark) 0xFF30D158.toInt() else 0xFF1E8E3E.toInt()) else ink)

        // Clear primary vs secondary button hierarchy (matches Toggle Squash contrast)
        shToggle.visibility = if (toggleLabel == null) GONE else VISIBLE
        shToggle.text = toggleLabel ?: ""
        shToggle.setTextColor(ink)
        shToggle.background = GradientDrawable().apply {
            setColor(if (dark) 0xFF35353A.toInt() else raised)
            cornerRadius = dp(23f)
            setStroke(dpi(1f), if (dark) 0x22FFFFFF else 0x16000000)
        }
        val primaryBg = when {
            incognito -> 0xFFC4B5FF.toInt()
            Palette.theme == Theme.PAPER -> 0xFF1C1915.toInt()
            dark -> 0xFFF5F5F7.toInt()
            else -> 0xFF111113.toInt()
        }
        val primaryInk = when {
            incognito -> 0xFF1A1429.toInt()
            Palette.theme == Theme.PAPER -> 0xFFFAF3E3.toInt()
            dark -> 0xFF111113.toInt()
            else -> Color.WHITE
        }
        shUpdate.setTextColor(primaryInk)
        shUpdate.background = rounded(primaryBg, dp(23f))
        setFace(Face.SHIELD)
    }

    /** Height available above the keyboard / nav bar, for the expanded address face. */
    fun setAvailableHeight(px: Int) {
        if (available == px) return
        available = px
        if (face == Face.ADDRESS) resize()
    }

    /** Close any expanded face and return to the resting state. */
    fun rest() {
        if (face == Face.FIND) host.islandFindClosed()
        pendingAsk?.let { pendingAsk = null; it(false) }
        main.removeCallbacks(unflash)
        setFace(restingFace())
    }

    /** Screen-space bounds of the spotlighted target for [GestureGuideOverlay]. */
    fun guideAnchorRect(target: app.ember.browser.GestureAnchor, out: android.graphics.Rect): Boolean {
        if (card.width <= 0 || card.height <= 0) return false
        val cardLoc = IntArray(2); card.getLocationOnScreen(cardLoc)
        when (target) {
            app.ember.browser.GestureAnchor.PILL -> {
                out.set(cardLoc[0], cardLoc[1], cardLoc[0] + card.width, cardLoc[1] + card.height)
            }
            app.ember.browser.GestureAnchor.CHEVRON -> {
                if (navTile.visibility == VISIBLE && navTile.width > 0 && navTile.height > 0) {
                    val nl = IntArray(2); navTile.getLocationOnScreen(nl)
                    out.set(nl[0], nl[1], nl[0] + navTile.width, nl[1] + navTile.height)
                } else {
                    // Home hides navTile: spotlight the right end where the chevron appears on webpages.
                    val w = dpi(TILE_W).coerceAtMost(card.width)
                    out.set(
                        cardLoc[0] + card.width - w - dpi(5f),
                        cardLoc[1] + dpi(5f),
                        cardLoc[0] + card.width - dpi(5f),
                        cardLoc[1] + card.height - dpi(5f),
                    )
                }
            }
            app.ember.browser.GestureAnchor.PLUS -> {
                if (plus.visibility == VISIBLE && plus.width > 0 && plus.height > 0) {
                    val pl = IntArray(2); plus.getLocationOnScreen(pl)
                    out.set(pl[0], pl[1], pl[0] + plus.width, pl[1] + plus.height)
                } else {
                    val sz = dpi(PILL_H)
                    val x = (cardLoc[0] + card.width + dpi(8f)).coerceAtMost(resources.displayMetrics.widthPixels - sz - dpi(8f))
                    out.set(x, cardLoc[1], x + sz, cardLoc[1] + sz)
                }
            }
        }
        return true
    }

    private fun hideIme() {
        imm.hideSoftInputFromWindow(windowToken, 0)
        addressInput.clearFocus(); findInput.clearFocus()
    }

    companion object {
        /** Width of the pill's tile (One UI 9.5: a rounded square, a little wider than tall). */
        /** One UI 9.5 Now Bar proportions: a slim pill, a wide short tile inset 4dp. */
        const val PILL_H = 38f
        const val STEPPER_H = 48f
        const val TILE_H = 28f
        const val TILE_W = 60f
        /** Title's left edge: past the logo tile plus a breath. */
        const val TEXT_L = 5f + TILE_W + 10f
    }

}
