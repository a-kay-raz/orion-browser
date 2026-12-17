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
import android.graphics.Typeface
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
    GLASS("Glass", "Liquid glass panels"),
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

    /** Glass clarity 0..100 (Settings slider): higher = clearer, more see-through panels. */
    var clarity = 50; private set
    val glass get() = theme == Theme.GLASS
    /**
     * Glass clarity material. Alpha alone inside a safe band was invisible (0.97→0.88
     * of near-black over pure black moves ~1 luminance step), so the slider now drives
     * three axes together: tint lightness, tint opacity, and rim/specular strength.
     * Overlap rule still holds at every setting: even at 100 the tint is 90% opaque,
     * so a stacked card's text behind never reads through. Lightness is quadratic in
     * clarity so the default 50 lands on the shipped look (SOLID rgb 15,15,18).
     * 0 = dark solid smoked glass, faint rim; 100 = light clear smoked, bright rim.
     */
    fun alphaFor(c: Int) = 0.98f - c.coerceIn(0, 100) / 100f * 0.08f   // cards: 0.98 → 0.90
    val panelAlpha get() = alphaFor(clarity)
    private fun tintChan(c: Int, lo: Int, hi: Int): Int {
        val f = c.coerceIn(0, 100) / 100f; return (lo + (hi - lo) * f * f).toInt()
    }
    /**
     * Clear material for surfaces floating over a page (island pill, bubble, plus):
     * Apple-Music-style see-through glass, so the page behind genuinely shows through
     * the tint (and, on the pill, refracted — see Island's backdrop lens). Clarity is
     * how clear: 0.82 opaque at 0, ~0.52 at the default 50, 0.28 at 100. Stacked tab
     * cards do NOT use this — they keep [glassCard]'s near-opaque band (overlap rule).
     */
    fun clearAlphaFor(c: Int): Float { val f = c.coerceIn(0, 100) / 100f; return 0.82f - 0.68f * f + 0.14f * f * f }
    fun glassClear(c: Int = clarity): Int { val v = tintChan(c, 10, 42); return argb(clearAlphaFor(c), v, v, v + 4) }
    fun glassSolid(c: Int = clarity): Int { val v = tintChan(c, 4, 48); return argb(alphaFor(c), v, v, v + 3) }
    /** Expanded pill faces + sheets: clearer than cards, darker than the resting pill
     *  (text fields and suggestion rows sit on it): 0.94 → 0.80 at 50 → 0.66. */
    fun glassBig(c: Int = clarity): Int { val v = tintChan(c, 6, 54); return argb(0.94f - c.coerceIn(0, 100) / 100f * 0.28f, v, v, v + 4) }
    fun glassCard(c: Int = clarity): Int { val v = tintChan(c, 10, 54); return argb(alphaFor(c), v, v, v + 5) }
    fun glassIncog(c: Int = clarity) = argb(clearAlphaFor(c) + 0.10f, tintChan(c, 32, 72), tintChan(c, 23, 63), tintChan(c, 44, 124))
    /** Rim/specular strength: 0.55 at 0, ~0.94 at the default 50, 1.20 at 100.
     *  Diminishing curve — the old linear 1.55 clamped the top rim to a pure-white
     *  band at high clarity (the harsh glare); now even 100 stays soft. */
    fun rimScaleFor(c: Int): Float { val f = c.coerceIn(0, 100) / 100f; return 0.55f + 0.9f * f - 0.25f * f * f }
    val rimScale get() = rimScaleFor(clarity)
    /** White at [base] alpha (0..255) scaled by the current clarity's rim strength. */
    fun rimWhite(base: Int, c: Int = clarity): Int =
        ((base * rimScaleFor(c)).toInt().coerceIn(0, 255) shl 24) or 0xFFFFFF
    private fun argb(alpha: Float, r: Int, g: Int, b: Int) =
        Color.argb((alpha.coerceIn(0f, 1f) * 255).toInt(), r, g, b)

    fun load(t: Theme, clarity: Int = 50) {
        val k = if (t == Theme.GLASS) t.name + ":" + clarity.coerceIn(0, 100) else t.name
        if (k == key) return
        key = k
        theme = t
        this.clarity = clarity.coerceIn(0, 100)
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
                INK = 0xFF111113.toInt(); SOFT = 0xFF8E8E93.toInt()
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
                // Liquid glass on pure black, two materials: SOLID is the CLEAR tint for
                // surfaces floating over a page (pill, bubble, plus — the page shows
                // through, refracted on the pill), CARD stays near-opaque so a stacked
                // tab card never lets the text behind it read through (overlap rule).
                // No milky frost wash: the glass read is the crisp specular edge.
                SOLID = glassClear(); BORDER = rimWhite(0x33)
                RAISED = ((0x16 * (0.55f + 0.75f * clarity / 100f)).toInt() shl 24) or 0xFFFFFF
                INK = 0xFFFFFFFF.toInt(); SOFT = 0xFFD8D8DE.toInt()
                WALLET_BG = 0xFF000000.toInt(); WALLET_INK = 0xFFFFFFFF.toInt()
                BRACKET = rimWhite(0x80); light = false
                SOLID_BIG = glassBig(); CARD = glassCard()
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
 * Liquid glass (iPhone-style, no frost): the fill is a smoked clear tint and the glass
 * read is all in the edge — a bright specular rim strongest along the top, catching
 * again faintly at the bottom, a thin dark outer edge and a fine inner highlight line
 * just inside it (the refraction illusion), plus one soft specular catch in the
 * top-left corner. No milky sheen washing down the face. Light styles get a hairline.
 * The island pill additionally samples the page behind it and refracts that sample
 * at its edges (Island backdrop lens); every other surface gets this drawn edge plus
 * a genuinely clear tint, so the page behind still shows through undistorted.
 */
class Glass(private val rimPx: Float, private val rim: Boolean = Palette.RIM, private val border: Int = Palette.BORDER,
            private val clarity: Int = Palette.clarity) : GradientDrawable() {
    /** Light page behind clear glass: the rim/specular flip dark so the edge still reads. */
    var darkRim = false; set(v) { if (field != v) { field = v; key = -1; invalidateSelf() } }
    // Rim thickens slightly with clarity (0.85x at 0, 1x at 50, 1.15x at 100).
    private val rimW = rimPx * (0.85f + 0.3f * clarity.coerceIn(0, 100) / 100f)
    private val p = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
        style = android.graphics.Paint.Style.STROKE; strokeWidth = rimW
    }
    private val inner = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
        style = android.graphics.Paint.Style.STROKE; strokeWidth = rimW * 0.65f
    }
    private val outer = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
        style = android.graphics.Paint.Style.STROKE; strokeWidth = rimPx
    }
    private val specular = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG)
    private val rf = android.graphics.RectF()
    private var key = -1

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
        val b = bounds
        val k = (b.left * 31 + b.top) * 1000003 + b.width() * 1009 + b.height()
        if (k != key) {
            key = k
            // Specular rim: bright at the top edge, fading down the sides, catching
            // the light again faintly along the bottom edge.
            fun wa(base: Int, rgb: Int) = ((base * Palette.rimScaleFor(clarity)).toInt().coerceIn(0, 255) shl 24) or rgb
            val rimCols = if (darkRim) intArrayOf(wa(0x73, 0), wa(0x47, 0), wa(0x26, 0), wa(0x1A, 0), wa(0x21, 0), wa(0x33, 0))
                else intArrayOf(wa(0xB8, 0xFFFFFF), wa(0x84, 0xFFFFFF), wa(0x4D, 0xFFFFFF), wa(0x33, 0xFFFFFF), wa(0x40, 0xFFFFFF), wa(0x59, 0xFFFFFF))
            p.shader = android.graphics.LinearGradient(0f, b.top.toFloat(), 0f, b.bottom.toFloat(),
                rimCols, floatArrayOf(0f, 0.12f, 0.35f, 0.65f, 0.88f, 1f),
                android.graphics.Shader.TileMode.CLAMP)
            // Fine inner highlight just inside the rim: bright at the top, gone by the
            // middle, catching again along the bottom edge (the lens edge in the
            // reference screenshot reads top AND bottom).
            val innerCols = if (darkRim) intArrayOf(wa(0x26, 0), wa(0x0D, 0), 0x00000000, wa(0x0D, 0), wa(0x1F, 0))
                else intArrayOf(wa(0x40, 0xFFFFFF), wa(0x1A, 0xFFFFFF), 0x00FFFFFF, wa(0x14, 0xFFFFFF), wa(0x2B, 0xFFFFFF))
            inner.shader = android.graphics.LinearGradient(0f, b.top.toFloat(), 0f, b.bottom.toFloat(),
                innerCols, floatArrayOf(0f, 0.28f, 0.55f, 0.82f, 1f),
                android.graphics.Shader.TileMode.CLAMP)
            // Thin dark outer edge: defines the glass against a light page behind it.
            outer.color = if (darkRim) 0x14000000 else 0x40000000
            // One soft specular catch in the top-left corner, not a fog over the face.
            val specCols = if (darkRim) intArrayOf(wa(0x14, 0), wa(0x08, 0), 0x00000000)
                else intArrayOf(wa(0x1F, 0xFFFFFF), wa(0x0C, 0xFFFFFF), 0x00000000)
            specular.shader = android.graphics.RadialGradient(
                b.left + b.width() * 0.22f, b.top + minOf(b.width(), b.height()) * 0.10f,
                maxOf(b.width(), b.height()) * 0.85f,
                specCols, floatArrayOf(0f, 0.5f, 1f),
                android.graphics.Shader.TileMode.CLAMP)
        }
        // Follow the fill's corners exactly: per-corner radii when set (a bottom sheet is
        // round on top, square at the flush bottom), uniform radius otherwise. A plain
        // drawRoundRect here rounded all four corners over a square-bottomed fill.
        fun pathFor(rect: RectF, shrink: Float) = Path().apply {
            val radii = this@Glass.radii
            if (radii != null) addRoundRect(rect,
                FloatArray(8) { (radii[it] - shrink).coerceAtLeast(0f) }, Path.Direction.CW)
            else {
                val r = (maxOf(cornerRadius, radiiMax) - shrink).coerceAtLeast(0f)
                addRoundRect(rect, r, r, Path.Direction.CW)
            }
        }
        rf.set(b)
        c.drawPath(pathFor(rf, 0f), specular)
        rf.inset(rimPx / 2, rimPx / 2)
        c.drawPath(pathFor(rf, rimPx / 2), outer)
        rf.inset(rimPx, rimPx)
        c.drawPath(pathFor(rf, rimPx * 1.5f), p)
        rf.inset(rimPx * 1.2f, rimPx * 1.2f)
        c.drawPath(pathFor(rf, rimPx * 2.7f), inner)
    }
}

/** Site icon: favicon if we have one, else the first letter on the site color. */
class FavView(ctx: Context, sizeDp: Float, radiusDp: Float, textSp: Float, widthDp: Float = sizeDp) : FrameLayout(ctx) {
    private val letter = TextView(ctx).apply {
        gravity = Gravity.CENTER; setTextColor(Color.WHITE); textSize = textSp; typeface = Kit.BOLD
    }
    private val img = ImageView(ctx).apply { scaleType = ImageView.ScaleType.CENTER_CROP }
    /** Full-bleed picture (album-art style): the page's own image, or a soft wash made from the icon. */
    private val art = ImageView(ctx).apply { scaleType = ImageView.ScaleType.CENTER_CROP; visibility = GONE }
    private var lastIcon: Bitmap? = null
    private val bg = rounded(Palette.ACCENT, ctx.dp(radiusDp))
    /**
     * false = keep the tile colour given to [set] even when the icon has its own solid background
     * (One UI's grey "selected tab" tile); such icons get softly rounded corners instead.
     */
    var melt = true

    init {
        background = bg
        clipRound(ctx.dp(radiusDp))
        addView(art, LayoutParams(-1, -1))
        addView(letter, LayoutParams(-1, -1))
        // icon stays square and centred, so a wide tile (One UI style) doesn't stretch it
        val icon = ctx.dp(sizeDp * 0.62f).toInt()
        addView(img, LayoutParams(icon, icon, Gravity.CENTER))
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
        img.clipToOutline = (!melt || glare) && edge != null
        if (img.clipToOutline) img.outlineProvider = object : android.view.ViewOutlineProvider() {
            override fun getOutline(v: View, o: android.graphics.Outline) = o.setRoundRect(0, 0, v.width, v.height, v.width * 0.24f)
        }
        letter.text = text; letter.setTextColor(Color.WHITE)
        img.setImageBitmap(icon)
        img.visibility = if (icon != null) VISIBLE else GONE
        letter.visibility = if (icon != null) GONE else VISIBLE
        lastIcon = icon
        art.visibility = GONE
    }

    /** A white line icon on [color] (downloads, done, prompts). */
    /** The initial's colour (white by default). */
    fun letterColor(c: Int) { letter.setTextColor(c) }

    fun setIcon(color: Int, res: Int, tint: Int = Color.WHITE) {
        bg.setColor(color)
        img.setImageResource(res)
        img.imageTintList = android.content.res.ColorStateList.valueOf(tint)
        img.scaleX = 0.8f; img.scaleY = 0.8f
        img.visibility = VISIBLE; letter.visibility = GONE; art.visibility = GONE
        lastIcon = null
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
    var color = Palette.ACCENT; set(v) { field = v; invalidate() }
    /** Glyph/track follow the pill's ink (auto-contrast flips them on light pages). */
    var ink = Palette.INK; set(v) { field = v; invalidate() }
    var trackColor = Palette.RAISED; set(v) { field = v; invalidate() }
    private val track = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val arc = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND }
    private val text = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Palette.INK; textAlign = Paint.Align.CENTER }
    private val r = RectF()

    override fun onDraw(c: Canvas) {
        val s = dp(3.5f)
        track.strokeWidth = s; arc.strokeWidth = s; arc.color = color
        track.color = trackColor or 0x10000000; text.color = ink
        r.set(s, s, width - s, height - s)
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
    /** Light page behind clear glass: brackets go dark instead of white. */
    var darkInk = false; set(v) { if (field != v) { field = v; invalidate() } }
    private val p = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND }
    private val r = RectF()

    override fun onDraw(c: Canvas) {
        val w = width.toFloat(); val h = height.toFloat()
        val s = dp(3.2f)
        p.strokeWidth = s
        // the neighbour tab's colour, lifted toward white so even dark sites stay visible
        val base = tint?.let {
            // toward white on dark, toward black on a light page: visible either way
            fun mix(c: Int) = if (darkInk) (c * 0.55f).toInt() else (c + (255 - c) * 0.45f).toInt()
            Color.argb(0xD0, mix(Color.red(it)), mix(Color.green(it)), mix(Color.blue(it)))
        } ?: if (darkInk) 0x66000000 else Palette.BRACKET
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

    override fun setFrame(l: Int, t: Int, r: Int, b: Int): Boolean {
        val changed = super.setFrame(l, t, r, b)
        drawable?.let { d ->
            if (d.intrinsicWidth > 0) {
                val s = (r - l).toFloat() / d.intrinsicWidth
                imageMatrix = Matrix().apply { setScale(s, s) }
            }
        }
        return changed
    }
}


/** A pill that fills from the left with [color]; [animateTo] glides to the new value. */
class FillView(ctx: Context) : View(ctx) {
    var p = 0f; set(v) { field = v; invalidate() }
    /** Corner radius of the box this fill sits in; the wash is drawn inside it, never square. */
    var radius = 0f; set(v) { if (field != v) { field = v; invalidate() } }
    private val clip = Path()
    var color = Palette.ACCENT; set(v) { field = v; invalidate() }
    /** Glyph/track follow the pill's ink (auto-contrast flips them on light pages). */
    var ink = Palette.INK; set(v) { field = v; invalidate() }
    var trackColor = Palette.RAISED; set(v) { field = v; invalidate() }
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val rr = RectF()
    private var anim: android.animation.ValueAnimator? = null

    fun animateTo(target: Float) {
        if (kotlin.math.abs(target - p) < 0.002f) return
        anim?.cancel()
        anim = android.animation.ValueAnimator.ofFloat(p, target).apply {
            duration = 260; interpolator = android.view.animation.DecelerateInterpolator()
            addUpdateListener { p = it.animatedValue as Float }
            start()
        }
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
        c.drawRect(0f, 0f, width * p, h, paint)
        c.restore()
    }
}
