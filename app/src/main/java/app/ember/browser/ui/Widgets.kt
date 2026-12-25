package app.ember.browser.ui

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.TextView

/** Orion's looks (Settings → Theme). Everything follows it: pill, tabs, pages, home. */
enum class Theme(val label: String, val sub: String) {
    BLACK("Black", "The pill on pure black"),
    WHITE("White", "Clean and bright"),
    PAPER("Paper", "Warm pages, like a book"),
    GLASS("Glass", "Glass pill on pure black"),
}

/**
 * Colours for all of Ember's own UI. Loaded from Prefs by [load]; the browser recreates itself
 * when [version] changes so every view picks the new colours up.
 */
object Palette {
    var SOLID = 0; private set          // island / bubble background
    var SOLID_INCOG = 0xFF2A2140.toInt(); private set
    var SOLID_BIG = 0; private set      // island background while expanded
    var BORDER = 0; private set         // hairline around the island (white theme)
    var RAISED = 0; private set         // buttons / fields inside the island
    var INK = 0; private set            // main text on the island
    var SOFT = 0; private set           // secondary text
    var ACCENT = 0; private set
    var ON_ACCENT = 0; private set      // text on accent buttons
    var WALLET_BG = 0; private set
    var WALLET_INK = 0; private set
    var BRACKET = 0; private set
    var light = true; private set       // island is light (dark text)
    var RIM = true; private set         // glass rim (dark styles) instead of a hairline border
    var version = 0; private set
    /** The tab cards screen is light (dark status bar icons over it). */
    val walletLight get() = Kit.luminance(WALLET_BG) > 0.5

    private var key = ""

    /** The theme the app is in (read by Kit.Colors, the cards, home.html). */
    var theme = Theme.BLACK; private set
    /** Base colour of the tab cards (their glow sits on it). */
    var CARD = 0xFF151517.toInt(); private set

    /** Glass clarity 0..100 (Settings slider): navigation pill only — higher =
     *  lighter tint, halka blur, clearer backdrop (see KyantGlass). */
    var clarity = 50; private set
    val glass get() = theme == Theme.GLASS
    /**
     * Glass clarity material: clear liquid glass — no frost, no shine. The tint
     * colours below are the dark base under the Kyant0 blurred backdrop (and the
     * whole surface when no backdrop sample is usable). The slider drives tint
     * lightness, backdrop strength and blur. The edge is a fixed hairline at
     * every setting, never a bright band. 0 = darkest; 100 = lightest/clearest.
     */
    // Piecewise linear through the 50 look: the old f*f curve made the whole
    // lower half of the slider nearly invisible (0 vs 50 differed by ~5/255).
    private fun tintChan(c: Int, lo: Int, mid: Int, hi: Int): Int {
        val v = c.coerceIn(0, 100)
        return if (v <= 50) lo + (mid - lo) * v / 50 else mid + (hi - mid) * (v - 50) / 50
    }
    /**
     * Dark material for surfaces floating over a page (island pill, bubble, plus):
     * the tint under the Kyant0 backdrop.
     */
    // Black blur: neutral near-black tints (no slate/blue frost cast);
    // lightness still rises with clarity so the slider reads clearly.
    fun glassClear(c: Int = clarity): Int = argb(1f, tintChan(c, 5, 10, 22), tintChan(c, 5, 10, 22), tintChan(c, 6, 12, 26))
    /** Expanded pill faces: the darkest band, over the blurred backdrop. */
    fun glassBig(c: Int = clarity): Int = argb(1f, tintChan(c, 4, 8, 18), tintChan(c, 4, 8, 18), tintChan(c, 5, 10, 22))
    fun glassIncog(c: Int = clarity) = argb(1f, tintChan(c, 16, 24, 38), tintChan(c, 11, 18, 30), tintChan(c, 24, 38, 64))
    /** The one glass edge: a thin uniform hairline, same at every clarity. */
    const val EDGE = 0x2EFFFFFF
    private fun argb(alpha: Float, r: Int, g: Int, b: Int) =
        Color.argb((alpha.coerceIn(0f, 1f) * 255).toInt(), r, g, b)

    fun load(t: Theme, clarity: Int = 50) {
        val k = if (t == Theme.GLASS) t.name + ":" + clarity.coerceIn(0, 100) else t.name
        if (k == key) return
        key = k
        theme = t
        this.clarity = if (t == Theme.GLASS) clarity.coerceIn(0, 100) else 50  // slider state lives in Glass only
        SOLID_INCOG = 0xFF2A2140.toInt()
        when (t) {
            Theme.BLACK -> {
                // One UI 9.5 Now Bar: a slim pure-black pill, wide art tile flush left, bold white title.
                SOLID = 0xFF000000.toInt(); BORDER = 0x17FFFFFF; RAISED = 0x1FFFFFFF
                INK = 0xFFFFFFFF.toInt(); SOFT = 0xFFA1A1A6.toInt()
                WALLET_BG = 0xFF000000.toInt(); WALLET_INK = 0xFFF5F5F7.toInt()
                BRACKET = 0x8C8E8E93.toInt(); light = false
                SOLID_BIG = 0xFF1C1C1E.toInt(); CARD = 0xFF151517.toInt(); ACCENT = 0xFF2C2C2E.toInt()
            }
            Theme.WHITE -> {
                SOLID = 0xFFFFFFFF.toInt(); BORDER = 0x17000000; RAISED = 0x0F000000
                INK = 0xFF111113.toInt(); SOFT = 0xFF5E5E66.toInt()
                WALLET_BG = 0xFFF2F2F4.toInt(); WALLET_INK = 0xFF111113.toInt(); BRACKET = 0x59000000; light = true
                SOLID_BIG = 0xFFFFFFFF.toInt(); CARD = 0xFF1C1C1E.toInt(); ACCENT = 0xFF2C2C2E.toInt()
            }
            Theme.PAPER -> {
                // a page of a book: parchment pill, everything written in black ink
                SOLID = 0xFFE2D2AE.toInt(); BORDER = 0x1F000000; RAISED = 0x14000000
                INK = 0xFF111111.toInt(); SOFT = 0xFF5C5346.toInt()
                WALLET_BG = 0xFFEFE4CA.toInt(); WALLET_INK = 0xFF111111.toInt(); BRACKET = 0x66000000; light = true
                SOLID_BIG = 0xFFF1E6CC.toInt(); CARD = 0xFFF7EEDA.toInt(); ACCENT = 0xFF111111.toInt()
            }
            Theme.GLASS -> {
                // Dark glass on pure black: SOLID is the dark tint under the Kyant0
                // backdrop on surfaces floating over a page (pill, bubble, plus),
                // CARD and SOLID_BIG are darker still.
                // No milky frost wash and no shine: dark tint + hairline edge only.
                SOLID = glassClear(); BORDER = 0x2EFFFFFF
                RAISED = 0x1FFFFFFF
                INK = 0xFFFFFFFF.toInt(); SOFT = 0xFFD8D8DE.toInt()
                WALLET_BG = 0xFF000000.toInt(); WALLET_INK = 0xFFF5F5F7.toInt()
                BRACKET = 0x59FFFFFF; light = false
                SOLID_BIG = glassBig(); CARD = 0xFF151517.toInt()  // official card base, as Black
                ACCENT = 0xFFFFFFFF.toInt()
                SOLID_INCOG = glassIncog()
            }
        }
        RIM = t == Theme.GLASS
        ON_ACCENT = if (t == Theme.GLASS) 0xFF000000.toInt() else 0xFFFFFFFF.toInt()
        version++
    }

    private val warm = intArrayOf(
        0xFFE07A3F.toInt(), 0xFFD93025.toInt(), 0xFF5B6B85.toInt(), 0xFFE8590C.toInt(),
        0xFF2D333B.toInt(), 0xFF2E7D5B.toInt(), 0xFF7B4FA0.toInt(), 0xFFB5651D.toInt(), 0xFF1F6FB2.toInt(),
    )

    /** Stable color per site when the page doesn't declare a usable theme-color. */
    fun forHost(host: String?): Int = if (host.isNullOrEmpty()) 0xFF8E8E93.toInt() else warm[Math.floorMod(host.hashCode(), warm.size)]

    /** White text must stay readable on cards and icons. */
    fun usable(c: Int): Boolean {
        val l = (0.2126 * Color.red(c) + 0.7152 * Color.green(c) + 0.0722 * Color.blue(c)) / 255
        return l < 0.72
    }
}

fun Context.dp(v: Float) = v * resources.displayMetrics.density
fun View.dp(v: Float) = context.dp(v)
fun View.dpi(v: Float) = context.dp(v).toInt()

fun rounded(color: Int, radius: Float) = GradientDrawable().apply { setColor(color); cornerRadius = radius }

/**
 * Clip this view (and its children) to a rounded rect of [radiusPx]. An explicit outline
 * provider, set once: relying on the background drawable's outline goes stale when the
 * background or its corner radius changes, and square child layers (progress fills,
 * pictures) then peek out at the corners.
 */
fun View.clipRound(radiusPx: Float) {
    outlineProvider = object : android.view.ViewOutlineProvider() {
        override fun getOutline(v: View, o: android.graphics.Outline) =
            o.setRoundRect(0, 0, v.width, v.height, radiusPx)
    }
    clipToOutline = true
}

/**
 * Black glass tint: a near-black tint, a soft black depth gradient fading
 * down from the top (slider-driven, never a shine band), and ONE thin uniform
 * hairline edge so the shape reads. Over a Kyant0 backdrop the blurred page
 * shows through the tint; without a sample this drawn material is the surface.
 * Light styles get a hairline border instead.
 */
class Glass(private val rimPx: Float, private val rim: Boolean = Palette.RIM, private val border: Int = Palette.BORDER,
            clarity: Int = Palette.clarity) : GradientDrawable() {
    /** Slider value this surface was drawn for; live surfaces update it in place. */
    var clarity: Int = clarity
        set(v) { if (field != v) { field = v; invalidateSelf() } }
    private val edge = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
        style = android.graphics.Paint.Style.STROKE; strokeWidth = rimPx
    }
    private val refl = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG or android.graphics.Paint.DITHER_FLAG)
    private val rf = android.graphics.RectF()
    // Cached draw geometry: draw() runs on every pill frame (springs, loading
    // wash, scroll bleed), so rebuilding the Path, radii array and gradient
    // shader per frame was pure allocation churn. Rebuilt only when the
    // bounds, corner radii or clarity actually change.
    private val path = Path()
    private var cachedBounds = android.graphics.Rect()
    private var cachedRadii: FloatArray? = null
    private var cachedCorner = -1f
    private var cachedClarity = -1

    private var radiiMax = 0f
    private var radii: FloatArray? = null
    override fun setCornerRadii(radii: FloatArray?) {
        super.setCornerRadii(radii); radiiMax = radii?.maxOrNull() ?: 0f; this.radii = radii?.copyOf()
    }
    override fun setCornerRadius(radius: Float) { super.setCornerRadius(radius); radii = null; radiiMax = 0f }

    init { if (!rim) setStroke(rimPx.toInt().coerceAtLeast(1), border) }

    override fun draw(c: android.graphics.Canvas) {
        super.draw(c)
        if (!rim) return
        // Follow the fill's corners exactly: per-corner radii when set (a bottom sheet is
        // round on top, square at the flush bottom), uniform radius otherwise.
        rf.set(bounds); rf.inset(rimPx / 2, rimPx / 2)
        val radiiNow = radii
        val radiiChanged = when {
            radiiNow == null -> cachedRadii != null
            cachedRadii == null -> true
            else -> !radiiNow.contentEquals(cachedRadii!!)
        }
        if (bounds != cachedBounds || radiiChanged || cornerRadius != cachedCorner) {
            cachedBounds.set(bounds); cachedCorner = cornerRadius
            cachedRadii = radiiNow?.copyOf()
            path.reset()
            if (radiiNow != null) path.addRoundRect(rf,
                FloatArray(8) { (radiiNow[it] - rimPx / 2).coerceAtLeast(0f) }, Path.Direction.CW)
            else {
                val r = (maxOf(cornerRadius, radiiMax) - rimPx / 2).coerceAtLeast(0f)
                path.addRoundRect(rf, r, r, Path.Direction.CW)
            }
            cachedClarity = -1  // gradient geometry follows the bounds
        }
        // Black-blur depth: a soft black gradient from the top, gone by
        // mid-height — smoked glass, no milky frost wash and no shine band.
        // Strength follows the clarity slider in a safe band (alpha 10..40 of
        // 255, 25 at the default 50), never sampled.
        if (clarity != cachedClarity) {
            cachedClarity = clarity
            val top = (10 + 30 * clarity.coerceIn(0, 100) / 100f).toInt()
            refl.shader = android.graphics.LinearGradient(0f, rf.top, 0f, rf.top + rf.height() * 0.55f,
                intArrayOf(Color.argb(top, 0, 0, 0), Color.argb(top / 3, 0, 0, 0), 0),
                floatArrayOf(0f, 0.45f, 1f), android.graphics.Shader.TileMode.CLAMP)
        }
        c.save(); c.clipPath(path); c.drawRect(rf, refl); c.restore()
        edge.color = Palette.EDGE
        c.drawPath(path, edge)
    }
}

/** Site icon: favicon if we have one, else the first letter on the site color. */
class FavView(ctx: Context, sizeDp: Float, radiusDp: Float, textSp: Float, widthDp: Float = sizeDp) : FrameLayout(ctx) {
    private val letter = TextView(ctx).apply {
        gravity = Gravity.CENTER; setTextColor(Color.WHITE); textSize = textSp; typeface = Kit.BOLD
    }
    private val img = ImageView(ctx).apply { scaleType = ImageView.ScaleType.CENTER_CROP }
    private val art = ImageView(ctx).apply { scaleType = ImageView.ScaleType.CENTER_CROP; visibility = GONE }
    private val bg = rounded(Palette.ACCENT, ctx.dp(radiusDp))
    /**
     * false = keep the tile colour given to [set] even when the icon has its own solid background
     * (One UI's grey "selected tab" tile); such icons get softly rounded corners instead.
     */
    var melt = true
    private val radiusPx = ctx.dp(radiusDp)
    /**
     * true = no rounded box behind the icon at all: just the logo itself in the pill
     * (website/search logo in the nav bar). Size and touch area stay the tile's;
     * only the background fill and the rounded clip go.
     */
    var bare = false
        set(v) {
            if (field == v) return
            field = v
            background = if (v) null else bg
            if (v) { clipToOutline = false; img.clipToOutline = false } else clipRound(radiusPx)
        }

    init {
        background = bg
        clipRound(ctx.dp(radiusDp))
        addView(letter, LayoutParams(-1, -1))
        // icon stays square and centred, so a wide tile (One UI style) doesn't stretch it
        val icon = ctx.dp(sizeDp * 0.62f).toInt()
        addView(img, LayoutParams(icon, icon, Gravity.CENTER))
        addView(art, LayoutParams(-1, -1))
        layoutParams = LayoutParams(ctx.dp(widthDp).toInt(), ctx.dp(sizeDp).toInt())
    }

    /** The icon's background colour if its edges are one solid colour, else null. */
    private fun edgeColor(b: Bitmap): Int? = runCatching {
        val w = b.width; val h = b.height
        // corners too: a round icon (Spotify's green circle with see-through waves) isn't a square background
        val pts = listOf(w / 2 to h / 12, w / 2 to h - 1 - h / 12, w / 12 to h / 2, w - 1 - w / 12 to h / 2,
            w / 12 to h / 12, w - 1 - w / 12 to h - 1 - h / 12)
        val px = pts.map { (x, y) -> b.getPixel(x, y) }
        val first = px[0]
        fun close(a: Int, c: Int) = Math.abs(Color.red(a) - Color.red(c)) + Math.abs(Color.green(a) - Color.green(c)) + Math.abs(Color.blue(a) - Color.blue(c)) < 40
        if (px.all { Color.alpha(it) > 230 && close(it, first) }) first or 0xFF000000.toInt() else null
    }.getOrNull()

    private fun near(a: Int, b: Int) =
        Math.abs(Color.red(a) - Color.red(b)) + Math.abs(Color.green(a) - Color.green(b)) + Math.abs(Color.blue(a) - Color.blue(b)) < 120

    private var customLetterColor: Int? = null

    fun set(color: Int, text: String, icon: Bitmap?) {
        // An icon with its own solid background (e.g. Wikipedia's white square) gets a tile of that
        // colour, so the icon melts into the tile instead of sitting in it as a box.
        val edge = icon?.let { edgeColor(it) }
        var tile = if (melt) edge ?: color else color
        // a white tile glares on a black pill: use a soft graphite one, the icon keeps its own white square
        val glare = !Palette.light && Kit.luminance(tile) > 0.8
        if (glare) tile = 0xFF2C2C2E.toInt()
        // an icon the same colour as its tile vanishes into it: give it a neutral tile instead
        else if (edge == null && icon != null && CardArt.vivid(icon)?.let { near(it, tile) } == true)
            tile = if (Palette.light) 0xFFE9E9EB.toInt() else 0xFF2C2C2E.toInt()
        bg.setColor(tile)
        img.imageTintList = null; img.scaleX = 1f; img.scaleY = 1f
        // bare: the logo alone, no rounded box and no rounded clip on the logo either
        img.clipToOutline = !bare && (!melt || glare) && edge != null
        if (img.clipToOutline) img.outlineProvider = object : android.view.ViewOutlineProvider() {
            override fun getOutline(v: View, o: android.graphics.Outline) = o.setRoundRect(0, 0, v.width, v.height, v.width * 0.24f)
        }
        // no logo yet and no tile behind it: the initial takes the site colour,
        // flipped to ink when that colour would vanish on the pill
        letter.text = text
        letter.setTextColor(customLetterColor ?: when {
            !bare || icon != null -> Color.WHITE
            Palette.light && Kit.luminance(color) > 0.75 -> 0xFF111113.toInt()
            !Palette.light && Kit.luminance(color) < 0.12 -> Color.WHITE
            else -> color
        })
        img.setImageBitmap(icon)
        if (icon != null) img.visibility = VISIBLE else img.visibility = GONE
        letter.visibility = if (icon != null) GONE else VISIBLE
        art.visibility = GONE
    }

    /** A white line icon on [color] (downloads, done, prompts). */
    /** The initial's colour (white by default). */
    fun letterColor(c: Int) { customLetterColor = c; letter.setTextColor(c) }

    fun setIcon(color: Int, res: Int, tint: Int = Color.WHITE) {
        bg.setColor(color)
        img.setImageResource(res)
        img.imageTintList = android.content.res.ColorStateList.valueOf(tint)
        img.scaleX = 0.8f; img.scaleY = 0.8f
        img.visibility = VISIBLE; letter.visibility = GONE; art.visibility = GONE
    }

    /**
     * Fill the tile like One UI's album art: the picture covers the whole tile. Without one the tile
     * stays a clean solid colour with the icon in the middle (like One UI's Torch tile).
     */
    fun setArt(picture: Bitmap?) {
        when {
            picture != null -> {
                art.scaleType = ImageView.ScaleType.CENTER_CROP
                art.setImageBitmap(picture); art.visibility = VISIBLE
                img.visibility = GONE; letter.visibility = GONE
            }
            else -> art.visibility = GONE
        }
        if (picture != null) art.alpha = 1f
    }
}

/** Circular progress ring with a centre glyph. */
class RingView(ctx: Context) : View(ctx) {
    var progress = 0f; set(v) { field = v; invalidate() }
    var glyph = "⬇"; set(v) { field = v; invalidate() }
    var color = if (!Palette.light && Palette.ACCENT == 0xFF2C2C2E.toInt()) 0xFFF5F5F7.toInt() else Palette.ACCENT; set(v) { field = v; invalidate() }
    /** Glyph/track follow the pill's ink (auto-contrast flips them on light pages). */
    var ink = Palette.INK; set(v) { field = v; invalidate() }
    var trackColor = Palette.RAISED; set(v) { field = v; invalidate() }
    private val track = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val arc = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND }
    private val text = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Palette.INK; textAlign = Paint.Align.CENTER; typeface = Kit.BOLD }
    private val r = RectF()

    override fun onDraw(c: Canvas) {
        val s = dp(3.5f)
        track.strokeWidth = s; arc.strokeWidth = s; arc.color = color
        track.color = trackColor or 0x10000000; text.color = ink
        val inset = s / 2f + dp(0.5f)
        r.set(inset, inset, width - inset, height - inset)
        c.drawOval(r, track)
        c.drawArc(r, -90f, 360f * progress.coerceIn(0f, 1f), false, arc)
        text.textSize = height * 0.38f
        c.drawText(glyph, width / 2f, height / 2f - (text.descent() + text.ascent()) / 2, text)
    }
}

/**
 * One of the "( )" hints either side of the island, as in ColorOS: a thin, shallow arc in a
 * soft translucent tone that fades out at both ends. Turns the site colour while swiping.
 */
class BracketView(ctx: Context, private val left: Boolean) : View(ctx) {
    var hot = false; set(v) { if (field != v) { field = v; invalidate() } }
    var hotColor = Palette.ACCENT
    /** Colour of the tab this bracket leads to (null = plain grey). */
    var tint: Int? = null; set(v) { field = v; invalidate() }
    private val p = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND }
    private val r = RectF()

    override fun onDraw(c: Canvas) {
        val w = width.toFloat(); val h = height.toFloat()
        val s = dp(3.2f)
        p.strokeWidth = s
        // the neighbour tab's colour, lifted toward white so even dark sites stay visible
        val base = tint?.let {
            // toward white on dark, toward black on a light page: visible either way
            fun mix(c: Int) = (c + (255 - c) * 0.45f).toInt()
            Color.argb(0xD0, mix(Color.red(it)), mix(Color.green(it)), mix(Color.blue(it)))
        } ?: Palette.BRACKET
        p.color = if (hot) hotColor else base
        // a short slice of a tall ellipse, hugging the pill like One UI's activity hint
        val inset = s / 2 + dp(1f)
        if (left) { r.set(inset, inset, w * 5f, h - inset); c.drawArc(r, 156f, 48f, false, p) }
        else { r.set(-w * 4f, inset, w - inset, h - inset); c.drawArc(r, -24f, 48f, false, p) }
    }
}

/** Shows the top of a page screenshot, scaled to the card width. */
@SuppressLint("AppCompatCustomView")
class TopCropImageView(ctx: Context) : ImageView(ctx) {
    init { scaleType = ScaleType.MATRIX }

    private fun updateMatrix() {
        val d = drawable ?: return
        if (width > 0 && d.intrinsicWidth > 0) {
            val s = width.toFloat() / d.intrinsicWidth
            imageMatrix = Matrix().apply { setScale(s, s) }
        }
    }

    override fun setImageDrawable(drawable: android.graphics.drawable.Drawable?) {
        super.setImageDrawable(drawable)
        updateMatrix()
    }

    override fun setFrame(l: Int, t: Int, r: Int, b: Int): Boolean {
        val changed = super.setFrame(l, t, r, b)
        updateMatrix()
        return changed
    }
}


/** A pill that fills from the left with [color]; [animateTo] glides to the new value. */
class FillView(ctx: Context) : View(ctx) {
    var p = 0f; set(v) { field = v; invalidate() }
    /** Corner radius of the box this fill sits in; the wash is drawn inside it, never square. */
    var radius = 0f; set(v) { if (field != v) { field = v; invalidate() } }
    /** Soft leading edge: the wash fades out over this many px instead of
     *  ending in a hard vertical split (Glass pill loading wash). */
    var featherPx = 0f; set(v) { if (field != v) { field = v; invalidate() } }
    private val clip = Path()
    var color = if (!Palette.light && Palette.ACCENT == 0xFF2C2C2E.toInt()) 0x33FFFFFF else Palette.ACCENT; set(v) { field = v; invalidate() }
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private var anim: android.animation.ValueAnimator? = null

    fun animateTo(target: Float) {
        if (kotlin.math.abs(target - p) < 0.002f) { anim?.cancel(); return }
        anim?.cancel()
        anim = android.animation.ValueAnimator.ofFloat(p, target).apply {
            duration = 260; interpolator = android.view.animation.DecelerateInterpolator()
            addUpdateListener { p = it.animatedValue as Float }
            start()
        }
    }

    override fun onDetachedFromWindow() {
        anim?.cancel()
        anim = null
        super.onDetachedFromWindow()
    }

    override fun onDraw(c: Canvas) {
        val h = height.toFloat()
        if (p <= 0f) return
        paint.color = color
        // Clip to the host box's rounded outline ourselves: a plain square rect relied on
        // the parent's clipToOutline, and where that went stale the wash's square corners
        // showed behind the rounded card (the downloads shelf at 99%).
        val r = radius.coerceAtMost(h / 2)
        clip.reset(); clip.addRoundRect(0f, 0f, width.toFloat(), h, r, r, Path.Direction.CW)
        c.save(); c.clipPath(clip)
        val edge = width * p
        paint.shader = if (featherPx > 0f) android.graphics.LinearGradient(
            (edge - featherPx).coerceAtLeast(0f), 0f, edge, 0f,
            color, color and 0x00FFFFFF, android.graphics.Shader.TileMode.CLAMP) else null
        c.drawRect(0f, 0f, edge, h, paint)
        paint.shader = null
        c.restore()
    }
}
