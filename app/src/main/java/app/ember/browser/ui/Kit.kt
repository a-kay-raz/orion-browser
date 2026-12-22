package app.ember.browser.ui

import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.app.Activity
import android.app.Dialog
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.text.TextUtils
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.WindowManager
import android.view.animation.PathInterpolator
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import app.ember.browser.R

/**
 * Orion's small UI kit, shared by the pill, the tab cards, Settings and the lists, so every screen
 * speaks the same language as the One UI 9.5 pill: black (or white) surfaces, rounded-square
 * colour tiles, bold type, line icons, springy presses.
 */
object Kit {
    // The one corner-radius scale (dp) every box draws from, so a card's fill, rim,
    // clip and ripple always agree. Pill-shaped things use half their height instead.
    const val R_SHEET = 30f   // bottom sheet, top corners only (bottom flush)
    const val R_GROUP = 26f   // settings groups, peek card, wallet pill
    const val R_CARD = 22f    // download shelf cards, home widget tiles
    const val R_SAVED = 20f   // saved-page rows
    const val R_TAB = 18f     // tab cards, rows, fields, ripples
    const val R_CHIP = 16f    // chips, stepper, action tiles (17)
    const val R_TILE = 11f    // icon tiles
    // Paper theme reads like a book: Orion's own text switches to the system serif (Noto Serif)
    private val paper get() = Palette.theme == Theme.PAPER
    private val SANS_BOLD = Typeface.create("sans-serif", Typeface.BOLD)
    private val SANS_MEDIUM = Typeface.create("sans-serif-medium", Typeface.NORMAL)
    private val SERIF_BOLD = Typeface.create(Typeface.SERIF, Typeface.BOLD)
    // Orion's text face is Inter (assets/fonts, also used by its web pages), so it looks the same on
    // every phone: "sans-serif" by name is plain Roboto on Samsung while the default is the phone's
    // font, and the two ended up side by side. Set up in [loadFonts]; Roboto until then.
    private var interBold = SANS_BOLD
    private var interMedium = SANS_MEDIUM
    private var interRegular: Typeface = Typeface.DEFAULT
    val BOLD: Typeface get() = if (paper) SERIF_BOLD else interBold
    val MEDIUM: Typeface get() = if (paper) Typeface.SERIF else interMedium
    val REGULAR: Typeface get() = if (paper) Typeface.SERIF else interRegular
    /**
     * The home clock's sky colours for this hour (same table as home.html's skyInk): the one bit of
     * colour Orion's own screens use (titles, switches).
     */
    fun sky(): IntArray = if (Palette.theme == Theme.PAPER) intArrayOf(0xFF333333.toInt(), 0xFF111111.toInt())  // black ink
        else skyAt(java.util.Calendar.getInstance().get(java.util.Calendar.HOUR_OF_DAY))

    fun skyAt(h: Int): IntArray {
        return when {
            h < 5 || h >= 21 -> intArrayOf(0xFFC4B5FF.toInt(), 0xFF6E8BFF.toInt())
            h < 7 -> intArrayOf(0xFFFFB199.toInt(), 0xFFFF5E8E.toInt())
            h < 10 -> intArrayOf(0xFFFFD36E.toInt(), 0xFFFF7A45.toInt())
            h < 17 -> intArrayOf(0xFF5FD0FF.toInt(), 0xFF3D63FF.toInt())
            h < 19 -> intArrayOf(0xFFFF9A5B.toInt(), 0xFFC45AF0.toInt())
            else -> intArrayOf(0xFFFF7AB6.toInt(), 0xFF7A5CFF.toInt())
        }
    }

    /** Paint a TextView's letters with the sky gradient (after it is laid out). */
    fun skyText(t: android.widget.TextView) {
        t.post {
            val w = t.paint.measureText(t.text.toString())
            val (a, b) = sky().let { it[0] to it[1] }
            t.paint.isDither = true   // gradient letters: no contour steps across the word
            t.paint.shader = android.graphics.LinearGradient(0f, 0f, w, t.textSize, a, b, android.graphics.Shader.TileMode.CLAMP)
            t.invalidate()
        }
    }

    /** "(3) Cats are great - YouTube" -> "Cats are great". null when the title is empty or just a URL. */
    fun cleanTitle(raw: String): String? {
        var t = raw.trim().replace(Regex("^\\(\\d+\\+?\\)\\s*"), "")
        if (t.isEmpty() || t.startsWith("http") || (!t.contains(' ') && t.contains('.'))) return null
        val parts = t.split(Regex("\\s+[-|–—·:]\\s+"))
        if (parts.size > 1 && parts.last().length <= 30 && parts.dropLast(1).joinToString(" ").length >= 2)
            t = t.substring(0, t.length - parts.last().length).trimEnd().trimEnd('-', '|', '–', '—', '·', ':').trimEnd()
        return t.ifEmpty { null }
    }

    /** The pill's title: Unbounded SemiBold, from assets (set up in [loadFonts]). */
    private var unbounded: Typeface = Typeface.DEFAULT_BOLD
    /** The one funky word (pill title, screen titles): Unbounded, or a bold book serif on Paper. */
    val FUNKY: Typeface get() = if (paper) SERIF_BOLD else unbounded
    private var bricolage: Typeface = SANS_BOLD
    /** Editorial companion to Unbounded, for store/card headlines: Bricolage Grotesque (home clock face). */
    val BRIC: Typeface get() = if (paper) SERIF_BOLD else bricolage
    private var dmSerifItalic: Typeface = Typeface.create(Typeface.SERIF, Typeface.ITALIC)
    /** Expressive italic serif display face (bundled assets/fonts/DMSerifItalic.ttf). */
    val SERIF_ITALIC: Typeface get() = dmSerifItalic
    private var assets: android.content.res.AssetManager? = null
    private val funkyCache = HashMap<Int, Typeface>()
    /** Unbounded at any weight (rounded to 50), for the pill's morphing title. */
    fun funky(w: Int): Typeface {
        val k = (w / 50) * 50
        if (paper && Build.VERSION.SDK_INT >= 28) return Typeface.create(Typeface.SERIF, k.coerceIn(100, 1000), false)
        return funkyCache.getOrPut(k) {
            runCatching { Typeface.Builder(assets!!, "fonts/Unbounded.ttf").setFontVariationSettings("'wght' $k").build() }.getOrDefault(FUNKY)
        }
    }
    fun loadFonts(c: android.content.Context) {
        assets = c.assets
        unbounded = runCatching {
            Typeface.Builder(c.assets, "fonts/Unbounded.ttf").setFontVariationSettings("'wght' 600").build()
        }.getOrDefault(Typeface.DEFAULT_BOLD)
        bricolage = runCatching {
            Typeface.Builder(c.assets, "fonts/BricolageGrotesque.ttf").setFontVariationSettings("'wght' 650").build()
        }.getOrDefault(SANS_BOLD)
        dmSerifItalic = runCatching {
            Typeface.createFromAsset(c.assets, "fonts/DMSerifItalic.ttf")
        }.getOrDefault(Typeface.create(Typeface.SERIF, Typeface.ITALIC))
        fun inter(w: Int, fallback: Typeface) = runCatching {
            Typeface.Builder(c.assets, "fonts/Inter.ttf").setFontVariationSettings("'wght' $w").setWeight(w).build()
        }.getOrDefault(fallback)
        interRegular = inter(400, Typeface.DEFAULT); interMedium = inter(500, SANS_MEDIUM)
        interBold = inter(700, SANS_BOLD)
    }

    /** Orion's screens are dark in the Black and Glass themes (White and Paper are light). */
    @Suppress("UNUSED_PARAMETER")
    fun night(c: Context) = Palette.theme == Theme.BLACK || Palette.theme == Theme.GLASS

    /** A card/panel surface: plain official grouped card in every theme. */
    fun surface(c: Context, col: Colors, radiusDp: Float): android.graphics.drawable.Drawable =
        rounded(col.card, c.dp(radiusDp))

    /** Screen colours for Settings / lists / sheets (One UI: black + grouped dark cards, or grey + white cards).
     *  Official upstream look in every theme, Glass included — the Settings page
     *  itself stays official plain; only dialog/menu surfaces take the drawn
     *  blur-theme fill in Glass (see Sheet), never a live page sample. */
    class Colors(c: Context, incognito: Boolean = false) {
        val dark = incognito || night(c)
        val paper = !incognito && Palette.theme == Theme.PAPER
        val bg = when { incognito -> 0xFF120E1A.toInt(); dark -> 0xFF000000.toInt(); paper -> 0xFFF1E6CC.toInt(); else -> 0xFFF4F4F6.toInt() }
        val card = when { incognito -> 0xFF1E1729.toInt(); dark -> 0xFF17171A.toInt(); paper -> 0xFFFAF3E3.toInt(); else -> 0xFFFFFFFF.toInt() }
        val raised = when { incognito -> 0xFF2B223B.toInt(); dark -> 0xFF26262A.toInt(); paper -> 0xFFE9DCC0.toInt(); else -> 0xFFEDEDF0.toInt() }
        val ink = when { dark -> 0xFFF5F5F7.toInt(); paper -> 0xFF111111.toInt(); else -> 0xFF111113.toInt() }
        val soft = when { incognito -> 0xFFB4ACC6.toInt(); dark -> 0xFF8E8E93.toInt(); paper -> 0xFF5C5346.toInt(); else -> 0xFF5E5E66.toInt() }
        val line = when { dark -> 0x14FFFFFF; paper -> 0x1F5A4120; else -> 0x12000000 }
        /** The screen's background: flat colour (pure black in Glass), or paper grain. */
        fun background(): android.graphics.drawable.Drawable =
            if (paper) Paper(bg) else android.graphics.drawable.ColorDrawable(bg)
        /** Accent that reads on this background (graphite accent → white/black). */
        val accent = Palette.ACCENT.let { a ->
            val l = luminance(a)
            when {
                dark && l < 0.18 -> 0xFFF5F5F7.toInt()
                !dark && l > 0.85 -> 0xFF111113.toInt()
                else -> a
            }
        }
        val onAccent = if (luminance(accent) > 0.6) 0xFF111113.toInt() else 0xFFFFFFFF.toInt()
        /**
         * The one switch palette, every screen: ON is the sky colour the
         * Settings switches already used (black ink on Paper), OFF a grey
         * that stands off the card. Never [accent]/[raised]: accent is
         * white in Glass (and graphite turns white in Black), so an accent
         * track with the white knob was a plain white pill, and raised is
         * near-white on the White theme's white card — off vanished there.
         */
        val switchOn = if (paper) 0xFF111111.toInt()
            else skyAt(java.util.Calendar.getInstance().get(java.util.Calendar.HOUR_OF_DAY))[1]
        val switchOff = when {
            incognito -> 0xFF4A3F63.toInt(); dark -> 0xFF3A3A3E.toInt()
            paper -> 0xFFC9B48C.toInt(); else -> 0xFFC7C7CC.toInt()
        }
    }

    fun luminance(c: Int) = (0.2126 * Color.red(c) + 0.7152 * Color.green(c) + 0.0722 * Color.blue(c)) / 255

    fun icon(c: Context, res: Int, color: Int, sizeDp: Float = 22f) = ImageView(c).apply {
        setImageResource(res)
        imageTintList = ColorStateList.valueOf(color)
        scaleType = ImageView.ScaleType.FIT_CENTER
        layoutParams = LinearLayout.LayoutParams(c.dp(sizeDp).toInt(), c.dp(sizeDp).toInt())
    }

    fun text(c: Context, s: CharSequence, sp: Float, color: Int, face: Typeface = REGULAR, lines: Int = 1) = TextView(c).apply {
        text = s; textSize = sp; setTextColor(color); typeface = face; includeFontPadding = false
        if (lines == 1) { setSingleLine(); ellipsize = TextUtils.TruncateAt.END } else maxLines = lines
    }

    fun editText(c: Context, hint: String = "", text: String = "", sp: Float = 15f, color: Int, hintColor: Int) = android.widget.EditText(c).apply {
        setText(text); this.hint = hint; setSingleLine(); textSize = sp
        typeface = REGULAR; setTextColor(color); setHintTextColor(hintColor)
    }

    /** Buttons squish slightly under the finger and spring back. */
    @SuppressLint("ClickableViewAccessibility")
    fun pressable(v: View, scale: Float = 0.95f) = v.setOnTouchListener { view, e ->
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> { view.spring(Spring.SCALE_X, scale); view.spring(Spring.SCALE_Y, scale) }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> { view.spring(Spring.SCALE_X, 1f); view.spring(Spring.SCALE_Y, 1f) }
        }
        false
    }

    /** A rounded-square colour tile with a white line icon: One UI's quick-panel / pill tile. */
    fun tile(c: Context, res: Int, bg: Int, sizeDp: Float = 34f, radiusDp: Float = 11f, fg: Int = Color.WHITE) = FrameLayout(c).apply {
        background = rounded(bg, c.dp(radiusDp))
        addView(icon(c, res, fg, sizeDp * 0.55f), FrameLayout.LayoutParams(c.dp(sizeDp * 0.55f).toInt(), c.dp(sizeDp * 0.55f).toInt(), Gravity.CENTER))
        layoutParams = LinearLayout.LayoutParams(c.dp(sizeDp).toInt(), c.dp(sizeDp).toInt())
    }

    /**
     * Old messages start with an emoji ("✓ Copied", "🛡 …"). The pill shows a line icon instead:
     * returns (icon, text without the emoji), or (null, text).
     */
    fun glyph(text: String): Pair<Int?, String> {
        for ((g, res) in GLYPHS) if (text.startsWith(g)) return res to text.removePrefix(g).trimStart()
        return null to text
    }

    private val GLYPHS = listOf(
        "✓" to R.drawable.ic_check, "🛡" to R.drawable.ic_shield,
        "⤒" to R.drawable.ic_lift_up, "⤓" to R.drawable.ic_lift_down, "📖" to R.drawable.ic_reader,
        "⚠" to R.drawable.ic_alert, "⬇" to R.drawable.ic_download,
        "📍" to R.drawable.ic_location, "↗" to R.drawable.ic_external,
        "📷" to R.drawable.ic_camera, "🎙" to R.drawable.ic_mic,
        "✦" to R.drawable.ic_sparkles, "🔔" to R.drawable.ic_bell,
        "↻" to R.drawable.ic_reload, "🧩" to R.drawable.ic_extensions,
        "🗑" to R.drawable.ic_trash, "🧹" to R.drawable.ic_trash,
        "📹" to R.drawable.ic_camera, "🔐" to R.drawable.ic_lock,
    )

    /** Status / nav bar icons dark on light screens, light on dark ones. */
    fun lightBars(a: Activity, light: Boolean) {
        val w = a.window
        if (Build.VERSION.SDK_INT >= 30) {
            val m = WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS or WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS
            w.insetsController?.setSystemBarsAppearance(if (light) m else 0, m)
        } else {
            @Suppress("DEPRECATION")
            var f = w.decorView.systemUiVisibility
            @Suppress("DEPRECATION")
            f = if (light) f or View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR or View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR
            else f and (View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR or View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR).inv()
            @Suppress("DEPRECATION")
            w.decorView.systemUiVisibility = f
        }
    }

    /** One UI's emphasized ease-out, for things that aren't springs. */
    val EASE = PathInterpolator(0.2f, 0f, 0f, 1f)
}

/**
 * One UI style switch: a pill track with a white knob that springs across.
 * Colours come only from [Kit.Colors.switchOn]/[Kit.Colors.switchOff], so
 * every switch in the app reads the same in every theme.
 */
class OSwitch(ctx: Context, on: Boolean, private val col: Kit.Colors) : View(ctx) {
    var checked = on; private set
    var onChange: ((Boolean) -> Unit)? = null
    private var pos = if (on) 1f else 0f
    private var anim: ValueAnimator? = null
    private val p = Paint(Paint.ANTI_ALIAS_FLAG)
    private val r = RectF()

    init {
        layoutParams = LinearLayout.LayoutParams(dpi(50f), dpi(30f))
        isClickable = true
        setOnClickListener { toggle() }
    }

    override fun onInitializeAccessibilityNodeInfo(info: android.view.accessibility.AccessibilityNodeInfo) {
        super.onInitializeAccessibilityNodeInfo(info)
        info.className = android.widget.Switch::class.java.name
        info.isCheckable = true
        info.isChecked = checked
    }

    fun toggle() = set(!checked, true)

    fun set(v: Boolean, user: Boolean = false) {
        if (v == checked) return
        checked = v
        anim?.cancel()
        anim = ValueAnimator.ofFloat(pos, if (v) 1f else 0f).apply {
            duration = 240; interpolator = Kit.EASE
            addUpdateListener { pos = it.animatedValue as Float; invalidate() }
            start()
        }
        if (user) { Haptics.tick(this); onChange?.invoke(v) }
        sendAccessibilityEvent(android.view.accessibility.AccessibilityEvent.TYPE_VIEW_CLICKED)
    }

    override fun onDetachedFromWindow() {
        anim?.cancel()
        anim = null
        super.onDetachedFromWindow()
    }

    override fun onDraw(c: Canvas) {
        val h = height.toFloat(); val w = width.toFloat()
        p.color = blend(col.switchOff, col.switchOn, pos)
        r.set(0f, 0f, w, h); c.drawRoundRect(r, h / 2, h / 2, p)
        val k = h - dp(6f)
        val x = dp(3f) + (w - k - dp(6f)) * pos
        p.color = Color.WHITE
        p.setShadowLayer(dp(2f), 0f, dp(0.5f), 0x33000000)
        c.drawOval(x, dp(3f), x + k, dp(3f) + k, p)
        p.clearShadowLayer()
        // Hairline edge: the white knob stays readable on the light grey
        // off track (White/Paper themes), not just by its shadow.
        p.style = Paint.Style.STROKE; p.strokeWidth = dp(0.75f); p.color = 0x26000000
        val e = p.strokeWidth / 2
        c.drawOval(x + e, dp(3f) + e, x + k - e, dp(3f) + k - e, p)
        p.style = Paint.Style.FILL
    }

    private fun blend(a: Int, b: Int, t: Float) = Color.argb(
        (Color.alpha(a) + (Color.alpha(b) - Color.alpha(a)) * t).toInt(),
        (Color.red(a) + (Color.red(b) - Color.red(a)) * t).toInt(),
        (Color.green(a) + (Color.green(b) - Color.green(a)) * t).toInt(),
        (Color.blue(a) + (Color.blue(b) - Color.blue(a)) * t).toInt())
}

/**
 * A One UI bottom sheet: rounded top, grabber, title, then rows. Replaces AlertDialogs.
 * [add] puts any view in; [option] / [check] are the common rows.
 *
 * Bottom-flush by design: full width, only the top corners round (one radius, below), the
 * square bottom edge runs to the physical screen edge and the sheet background fills behind
 * the navigation bar. Content keeps 24dp of clear space above the nav bar / keyboard.
 */
class Sheet(private val a: Activity, title: String, sub: String? = null, incognito: Boolean = false) {
    val col = Kit.Colors(a, incognito = incognito)
    private val d = Dialog(a)
    private val body = LinearLayout(a).apply { orientation = LinearLayout.VERTICAL }
    private val footer = LinearLayout(a).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER; visibility = View.GONE }
    private lateinit var panel: android.view.View
    private var closeCb: (() -> Unit)? = null

    init {
        val sidePad = a.dp(8f).toInt()
        val bottomPad = a.dp(24f).toInt()  // clear space below the last row / footer, above nav or keyboard
        val root = LinearLayout(a).apply {
            orientation = LinearLayout.VERTICAL
            // Glass theme: drawn blur-theme surface, NOT live blur — no page
            // sample/capture loop runs for a dialog. Hard blur only: the
            // fill is the dark glassBig tint at 96-92% (slider) with the
            // Glass reflection + hairline, the window's own blur-behind is
            // 64dp (below) and the dim 0.55, so what shows through is
            // dissolved colour — page text shapes never form. Below API 31
            // there is no blur-behind, so the fill is opaque there rather
            // than showing sharp page text. Other themes keep the official
            // plain Settings-page card, dim and blur-behind as upstream.
            background = if (Palette.glass) Glass(a.dp(1f)).apply {
                val alpha = if (Build.VERSION.SDK_INT >= 31) 0.96f - 0.04f * Palette.clarity / 100f else 1f
                setColor(KyantGlass.withAlpha(Palette.glassBig(), alpha))
                val r = a.dp(Kit.R_SHEET); cornerRadii = floatArrayOf(r, r, r, r, 0f, 0f, 0f, 0f)  // top only: bottom flush
            } else GradientDrawable().apply {
                setColor(col.card)
                val r = a.dp(Kit.R_SHEET); cornerRadii = floatArrayOf(r, r, r, r, 0f, 0f, 0f, 0f)  // top only: bottom flush
            }
            setPadding(sidePad, a.dp(10f).toInt(), sidePad, bottomPad)
        }
        val grabber = FrameLayout(a).apply {
            contentDescription = "Drag to dismiss"
            addView(View(a).apply { background = rounded(col.soft and 0x66FFFFFF, a.dp(2f)) },
                FrameLayout.LayoutParams(a.dp(36f).toInt(), a.dp(4f).toInt(), Gravity.CENTER))
            var gy0 = 0f
            setOnTouchListener { _, e ->
                when (e.actionMasked) {
                    android.view.MotionEvent.ACTION_DOWN -> { gy0 = e.rawY; true }
                    android.view.MotionEvent.ACTION_MOVE -> {
                        val dy = (e.rawY - gy0).coerceAtLeast(0f)
                        panel.translationY = dy
                        true
                    }
                    android.view.MotionEvent.ACTION_UP -> {
                        if (e.rawY - gy0 > a.dp(72f)) d.dismiss()
                        else panel.spring(Spring.TY, 0f, 320f, 0.72f)
                        true
                    }
                    android.view.MotionEvent.ACTION_CANCEL -> {
                        panel.spring(Spring.TY, 0f, 320f, 0.72f)
                        true
                    }
                    else -> false
                }
            }
        }
        root.addView(grabber, LinearLayout.LayoutParams(-1, a.dp(24f).toInt()))
        val titleView = Kit.text(a, title, 20f, col.ink, Kit.FUNKY)
        root.addView(titleView, LinearLayout.LayoutParams(-1, -2).apply {
            marginStart = a.dp(16f).toInt(); marginEnd = a.dp(16f).toInt()
        })
        val subView = if (sub != null) Kit.text(a, sub, 13.5f, col.soft, lines = 3).also {
            root.addView(it, LinearLayout.LayoutParams(-1, -2).apply {
                marginStart = a.dp(16f).toInt(); marginEnd = a.dp(16f).toInt(); topMargin = a.dp(6f).toInt()
            })
        } else null
        val scroll = object : ScrollView(a) {
            override fun onMeasure(wSpec: Int, hSpec: Int) {
                val maxH = MeasureSpec.getSize(hSpec)
                val headH = grabber.measuredHeight.takeIf { it > 0 } ?: a.dp(24f).toInt()
                val titleH = titleView.measuredHeight.takeIf { it > 0 } ?: a.dp(32f).toInt()
                val subH = subView?.let { (it.measuredHeight.takeIf { h -> h > 0 } ?: a.dp(24f).toInt()) + a.dp(6f).toInt() } ?: 0
                val footH = if (footer.visibility == View.VISIBLE) (footer.measuredHeight.takeIf { it > 0 } ?: a.dp(60f).toInt()) + a.dp(12f).toInt() else 0
                val chrome = headH + titleH + subH + footH + root.paddingTop + root.paddingBottom + a.dp(10f).toInt()
                // A long sheet never fills the screen: at most 72% of it, chrome included.
                val screenCap = (resources.displayMetrics.heightPixels * 0.72f).toInt()
                val cap = minOf(screenCap, (maxH - chrome).coerceAtLeast(a.dp(120f).toInt()))
                val mh = if (MeasureSpec.getMode(hSpec) == MeasureSpec.UNSPECIFIED)
                    MeasureSpec.makeMeasureSpec(screenCap, MeasureSpec.AT_MOST)
                    else MeasureSpec.makeMeasureSpec(cap, MeasureSpec.AT_MOST)
                super.onMeasure(wSpec, mh)
            }
        }.apply { isVerticalScrollBarEnabled = false; overScrollMode = View.OVER_SCROLL_NEVER; addView(body) }
        root.addView(scroll, LinearLayout.LayoutParams(-1, -2).apply { topMargin = a.dp(10f).toInt() })
        root.addView(footer, LinearLayout.LayoutParams(-1, -2).apply { topMargin = a.dp(12f).toInt() })
        d.setContentView(root)
        panel = root
        d.setOnDismissListener { closeCb?.invoke() }
        d.window?.apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            setGravity(Gravity.BOTTOM)
            setDimAmount(if (Palette.glass) 0.55f else 0.45f)
            addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
            // Upstream blur-behind, every theme (official dialog effect);
            // Glass runs it hard (64dp) so no page text shows through.
            if (Build.VERSION.SDK_INT >= 31) {
                addFlags(WindowManager.LayoutParams.FLAG_BLUR_BEHIND)
                attributes = attributes.apply { blurBehindRadius = a.dp(if (Palette.glass) 64f else 24f).toInt() }
            }
            setWindowAnimations(0)  // the sheet springs up itself (show)
            // Edge-to-edge dialog: without this the decor fits (and consumes) the system
            // insets itself, the listener below sees a nav inset of 0, and the sheet stops
            // short above the navigation bar with its last row against that edge. With it,
            // the sheet background fills behind the nav bar and the real inset reaches root.
            navigationBarColor = Color.TRANSPARENT
            if (Build.VERSION.SDK_INT >= 29) setNavigationBarContrastEnforced(false)
            if (Build.VERSION.SDK_INT >= 30) {
                setDecorFitsSystemWindows(false)
                // nav icons sit on the sheet now: dark on light sheets, light on dark ones
                insetsController?.setSystemBarsAppearance(
                    if (col.dark) 0 else WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS,
                    WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS)
            } else {
                @Suppress("DEPRECATION")
                decorView.systemUiVisibility = decorView.systemUiVisibility.let {
                    if (col.dark) it and View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR.inv()
                    else it or View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR
                }
            }
            setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
        }
        // Content clears the navigation bar (gesture or 3-button, either orientation) and
        // the keyboard by bottomPad. Insets are relative to the window frame, so this
        // never double-counts: frame behind the bar -> inset is the bar height; frame
        // already above it (pre-30) -> inset is 0 and bottomPad alone is the gap.
        // Side insets cover a landscape side nav bar / cutout; top padding is untouched.
        fun applyInsets(ins: WindowInsets) {
            if (Build.VERSION.SDK_INT >= 30) {
                val bars = ins.getInsets(WindowInsets.Type.navigationBars() or WindowInsets.Type.displayCutout())
                val ime = ins.getInsets(WindowInsets.Type.ime()).bottom
                root.setPadding(sidePad + bars.left, root.paddingTop, sidePad + bars.right,
                    bottomPad + maxOf(bars.bottom, ime))
            } else {
                @Suppress("DEPRECATION")
                root.setPadding(sidePad, root.paddingTop, sidePad, bottomPad + ins.systemWindowInsetBottom)
            }
        }
        root.setOnApplyWindowInsetsListener { _, ins -> applyInsets(ins); ins }
        // Pre-apply the activity's insets so the first frame already has the
        // final padding — waiting for the dialog's own inset pass resized
        // the sheet once right after it appeared.
        if (Build.VERSION.SDK_INT >= 30)
            a.window?.decorView?.rootWindowInsets?.let { applyInsets(it) }
    }

    fun add(v: View, lp: LinearLayout.LayoutParams = LinearLayout.LayoutParams(-1, -2)) = apply { body.addView(v, lp) }

    /** A row; [selected] shows a check on the right. */
    fun option(label: String, sub: String? = null, icon: Int? = null, iconBg: Int? = null, selected: Boolean = false, iconTint: Int? = null, onPick: () -> Unit) = apply {
        val row = LinearLayout(a).apply {
            gravity = Gravity.CENTER_VERTICAL; minimumHeight = a.dp(56f).toInt()
            setPadding(a.dp(16f).toInt(), a.dp(8f).toInt(), a.dp(16f).toInt(), a.dp(8f).toInt())
            background = rounded(Color.TRANSPARENT, a.dp(Kit.R_TAB))
            foreground = rippleRounded(a, col)
            setOnClickListener { Haptics.tap(it); d.dismiss(); onPick() }
        }
        if (icon != null) {
            row.addView(if (iconBg != null) Kit.tile(a, icon, iconBg, 34f, fg = iconTint ?: Color.WHITE) else Kit.icon(a, icon, iconTint ?: col.ink, 22f))
            row.addView(View(a), LinearLayout.LayoutParams(a.dp(14f).toInt(), 1))
        }
        val texts = LinearLayout(a).apply { orientation = LinearLayout.VERTICAL }
        texts.addView(Kit.text(a, label, 16f, col.ink, Kit.MEDIUM))
        if (sub != null) texts.addView(Kit.text(a, sub, 13f, col.soft), LinearLayout.LayoutParams(-2, -2).apply { topMargin = a.dp(3f).toInt() })
        row.addView(texts, LinearLayout.LayoutParams(0, -2, 1f))
        if (selected) row.addView(Kit.icon(a, R.drawable.ic_check, col.accent, 22f))
        body.addView(row)
    }

    /** A row with a switch (multi-choice). */
    fun check(label: String, value: Boolean, sub: String? = null, onChange: (Boolean) -> Unit) = apply {
        val row = LinearLayout(a).apply {
            gravity = Gravity.CENTER_VERTICAL; minimumHeight = a.dp(56f).toInt()
            setPadding(a.dp(16f).toInt(), 0, a.dp(14f).toInt(), 0)
        }
        val texts = LinearLayout(a).apply { orientation = LinearLayout.VERTICAL }
        texts.addView(Kit.text(a, label, 16f, col.ink, Kit.MEDIUM))
        if (sub != null) texts.addView(Kit.text(a, sub, 13f, col.soft),
            LinearLayout.LayoutParams(-2, -2).apply { topMargin = a.dp(3f).toInt() })
        row.addView(texts, LinearLayout.LayoutParams(0, -2, 1f))
        val sw = OSwitch(a, value, col).apply { this.onChange = onChange }
        row.addView(sw)
        row.setOnClickListener { sw.toggle() }
        body.addView(row)
    }

    /** Buttons at the bottom: the primary one is filled. */
    fun buttons(cancel: String?, ok: String, onOk: () -> Unit) = apply {
        footer.visibility = View.VISIBLE
        fun btn(t: String, primary: Boolean, click: () -> Unit) = Kit.text(a, t, 15f, if (primary) col.onAccent else col.ink, Kit.BOLD).apply {
            gravity = Gravity.CENTER
            background = rounded(if (primary) col.accent else col.raised, a.dp(24f))
            Kit.pressable(this)
            setOnClickListener { Haptics.tap(it); click() }
        }
        val lp = { LinearLayout.LayoutParams(0, a.dp(48f).toInt(), 1f).apply { marginStart = a.dp(8f).toInt(); marginEnd = a.dp(8f).toInt() } }
        if (cancel != null) footer.addView(btn(cancel, false) { d.dismiss() }, lp())
        footer.addView(btn(ok, true) { d.dismiss(); onOk() }, lp())
    }

    /** Like [buttons], but OK runs before dismiss (JS prompt results must answer first). */
    fun promptButtons(cancel: String, ok: String, onCancel: () -> Unit, onOk: () -> Unit) = apply {
        footer.visibility = View.VISIBLE
        fun btn(t: String, primary: Boolean, click: () -> Unit) = Kit.text(a, t, 15f, if (primary) col.onAccent else col.ink, Kit.BOLD).apply {
            gravity = Gravity.CENTER
            background = rounded(if (primary) col.accent else col.raised, a.dp(24f))
            Kit.pressable(this)
            setOnClickListener { Haptics.tap(it); click() }
        }
        val lp = { LinearLayout.LayoutParams(0, a.dp(48f).toInt(), 1f).apply { marginStart = a.dp(8f).toInt(); marginEnd = a.dp(8f).toInt() } }
        footer.addView(btn(cancel, false) { d.dismiss(); onCancel() }, lp())
        footer.addView(btn(ok, true) { onOk(); d.dismiss() }, lp())
    }

    fun onDismiss(cb: () -> Unit) = apply { d.setOnDismissListener { cb() } }

    /** Springs up with a little overshoot, then its rows pop in one after another. */
    fun show() = apply {
        if (a.isFinishing || a.isDestroyed) return@apply
        // Park the panel and rows BEFORE the window shows: setting this
        // after d.show() flashed one frame at the final position, then the
        // sheet jumped down and sprang up.
        panel.translationY = a.dp(420f)
        for (k in 0 until body.childCount) body.getChildAt(k).apply {
            alpha = 0f; translationY = a.dp(18f); scaleX = 0.94f; scaleY = 0.94f
        }
        d.show()
        panel.spring(Spring.TY, 0f, 320f, 0.72f)
        for (k in 0 until body.childCount) body.getChildAt(k).apply {
            animate().alpha(1f).translationY(0f).scaleX(1f).scaleY(1f).setStartDelay(90L + k * 35L).setDuration(380)
                .setInterpolator(android.view.animation.OvershootInterpolator(1.8f)).start()
        }
    }
    fun onClose(f: () -> Unit) = apply { closeCb = f }
    fun dismiss() { if (d.isShowing && !a.isDestroyed) d.dismiss() }
}

fun rippleRounded(c: Context, col: Kit.Colors) = android.graphics.drawable.RippleDrawable(
    ColorStateList.valueOf(if (col.dark) 0x1FFFFFFF else 0x14000000), null, rounded(Color.WHITE, c.dp(Kit.R_TAB)))

/**
 * Book paper: the cream colour with a soft vignette, fine grain and a few faint fibres, so the
 * Paper theme feels like a page rather than a beige rectangle.
 */
class Paper(private val base: Int) : android.graphics.drawable.Drawable() {
    companion object {
        private val GRAIN: android.graphics.Bitmap by lazy {
            val n = 160
            val b = android.graphics.Bitmap.createBitmap(n, n, android.graphics.Bitmap.Config.ARGB_8888)
            val r = java.util.Random(42)
            val px = IntArray(n * n)
            for (i in px.indices) {
                val v = r.nextInt(255)
                val a = if (v > 247) 26 else if (v < 8) 20 else r.nextInt(9)
                px[i] = Color.argb(a, if (v > 128) 255 else 70, if (v > 128) 250 else 50, if (v > 128) 235 else 25)
            }
            b.setPixels(px, 0, n, 0, 0, n, n)
            val cv = android.graphics.Canvas(b)
            val fp = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply { strokeWidth = 0.6f; color = Color.argb(14, 90, 60, 20) }
            repeat(10) { val x = r.nextFloat() * n; val y = r.nextFloat() * n; cv.drawLine(x, y, x + r.nextFloat() * 14 - 7, y + r.nextFloat() * 5, fp) }
            b
        }
    }
    private val tile = android.graphics.Paint().apply {
        isFilterBitmap = false
        shader = android.graphics.BitmapShader(GRAIN, android.graphics.Shader.TileMode.REPEAT, android.graphics.Shader.TileMode.REPEAT)
    }
    private val vig = android.graphics.Paint()
    override fun onBoundsChange(bounds: android.graphics.Rect) {
        val radius = maxOf(bounds.width(), bounds.height()) * 0.75f
        vig.shader = if (radius > 0f) android.graphics.RadialGradient(
            bounds.exactCenterX(), bounds.exactCenterY(), radius,
            intArrayOf(0x00000000, 0x147A5520), floatArrayOf(0.55f, 1f), android.graphics.Shader.TileMode.CLAMP,
        ) else null
    }
    override fun draw(c: android.graphics.Canvas) {
        val b = bounds
        c.drawColor(base)
        c.drawRect(b, tile)
        if (vig.shader != null) c.drawRect(b, vig)
    }
    override fun setAlpha(alpha: Int) {}
    override fun setColorFilter(cf: android.graphics.ColorFilter?) {}
    @Deprecated("Deprecated in Java") override fun getOpacity() = android.graphics.PixelFormat.OPAQUE
}
