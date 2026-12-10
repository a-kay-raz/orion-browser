package app.ember.browser.ui

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Rect
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.text.TextUtils
import android.view.Gravity
import android.view.MotionEvent
import android.view.VelocityTracker
import android.view.View
import android.view.ViewConfiguration
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.OverScroller
import android.widget.TextView
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

data class CardInfo(
    val id: Long, val title: String, val host: String, val color: Int, val letter: String,
    val icon: Bitmap?, val thumb: Bitmap?, val incognito: Boolean, val playing: Boolean = false,
    val home: Boolean = false,
)

interface WalletHost {
    fun walletPick(id: Long)
    fun walletClose(id: Long)
    fun walletNew(incognito: Boolean)
    fun walletReorder(ids: List<Long>)
    fun walletDismissed()
}

/**
 * Tabs as cards, modelled on Samsung Wallet.
 *
 * LIST  – a vertical deck: each card shows its top strip, the last one is fully visible.
 *         Scrolls with momentum. Hold a card and drag to reorder.
 * FOCUS – tap a card: it rises to the top at full size and the others sink into a small
 *         pile below it. Tap the focused card to open the tab; swipe it down or tap the
 *         pile to go back to the deck.
 * Fling any card sideways to close the tab.
 *
 * Cards are positioned only with translation/scale (no layout changes), so every move is a spring.
 */
@SuppressLint("ViewConstructor", "ClickableViewAccessibility", "SetTextI18n")
class Wallet(ctx: Context, private val host: WalletHost) : FrameLayout(ctx) {

    private enum class Mode { LIST, FOCUS }

    private val header = LinearLayout(ctx)
    private val title = TextView(ctx)
    private val subtitle = TextView(ctx)
    private val bottom = LinearLayout(ctx)
    private val area = Area(ctx)
    private val main = Handler(Looper.getMainLooper())

    private val cards = ArrayList<View>()      // in tab order
    private var mode = Mode.LIST
    private var focused: View? = null
    private var currentId = -1L
    private var offset = 0f                     // LIST scroll
    private val scroller = OverScroller(ctx)

    private var cardW = 0f
    private var cardH = 0f
    private val peek = dp(54f)
    private val padTop = dp(10f)
    private val side = dp(16f)

    var showing = false; private set

    // ------------------------------------------------------------------ quick actions arc
    // The pill's quick actions, in a row you swipe sideways. Like the home screen's favourites,
    // the row bends into an arc: the tile in the middle rides highest, the sides dip and tilt.
    private val arcRow = LinearLayout(ctx).apply { clipChildren = false; setPadding(dpi(24f), dpi(18f), dpi(24f), 0) }
    private val arc = object : android.widget.HorizontalScrollView(ctx) {
        override fun onScrollChanged(l: Int, t: Int, ol: Int, ot: Int) { super.onScrollChanged(l, t, ol, ot); bend() }
        override fun onLayout(c: Boolean, l: Int, t: Int, r: Int, b: Int) { super.onLayout(c, l, t, r, b); bend() }
    }.apply {
        isHorizontalScrollBarEnabled = false; overScrollMode = OVER_SCROLL_NEVER; clipChildren = false; clipToPadding = false
        addView(arcRow, LayoutParams(-2, -1))
    }

    private var centred = -1
    private fun bend() {
        val mid = arc.scrollX + arc.width / 2f
        val half = arc.width / 2f
        if (half <= 0f) return
        var near = -1; var best = Float.MAX_VALUE
        for (i in 0 until arcRow.childCount) {
            val v = arcRow.getChildAt(i)
            val dx = arcRow.left + v.left + v.width / 2f - mid
            if (abs(dx) < best) { best = abs(dx); near = i }
            val t = (dx / half).coerceIn(-1.3f, 1.3f)
            v.translationY = dp(18f) * t * t          // the middle sits highest
            v.rotation = t * 7f
        }
        // a dial: each tile clicks as it rolls into the middle and springs up to say hello
        if (near != centred) {
            val first = centred < 0
            centred = near
            val v = arcRow.getChildAt(near) ?: return
            if (!first && showing) {
                Haptics.tick(arc)
                v.spring(Spring.SCALE_X, 1f, 600f, 0.38f, from = 1.14f)
                v.spring(Spring.SCALE_Y, 1f, 600f, 0.38f, from = 1.14f)
            }
        }
    }

    /** The quick actions for the front tab; set each time the tabs page opens. */
    fun setActions(list: List<View>) {
        arcRow.removeAllViews(); centred = -1
        // most-used in the middle, the next ones fanning out right, left, right… (…3 1 0 2 4…)
        val cells = ArrayList<View>()
        list.forEachIndexed { i, v -> if (i % 2 == 1) cells.add(0, v) else cells.add(v) }
        cells.forEachIndexed { i, v ->
            arcRow.addView(v, LinearLayout.LayoutParams(dpi(76f), -2))
            v.alpha = 0f; v.scaleX = 0.6f; v.scaleY = 0.6f
            v.animate().alpha(1f).scaleX(1f).scaleY(1f).setStartDelay(180L + i.coerceAtMost(8) * 30L).setDuration(260)
                .setInterpolator(android.view.animation.OvershootInterpolator(2f)).start()
        }
        // room on both sides so the first and last tiles can reach the middle too; start centred
        arc.post {
            val side = ((arc.width - dpi(76f)) / 2).coerceAtLeast(0)
            arcRow.setPadding(side, dpi(18f), side, 0)
            arc.post { arc.scrollTo(side + (list.size / 2) * dpi(76f) + dpi(38f) - arc.width / 2, 0) }
        }
    }

    init {
        background = if (Palette.theme == Theme.PAPER) Paper(Palette.WALLET_BG) else android.graphics.drawable.ColorDrawable(Palette.WALLET_BG)
        visibility = GONE
        isClickable = true

        header.orientation = LinearLayout.HORIZONTAL
        header.gravity = Gravity.CENTER_VERTICAL
        header.setPadding(dpi(22f), dpi(16f), dpi(16f), dpi(8f))
        val texts = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
        title.textSize = 26f; title.setTextColor(Palette.WALLET_INK)
        title.typeface = Kit.FUNKY; title.letterSpacing = -0.01f
        subtitle.textSize = 13f; subtitle.setTextColor(Palette.SOFT); subtitle.typeface = Kit.MEDIUM
        texts.addView(title); texts.addView(subtitle, LinearLayout.LayoutParams(-2, -2).apply { topMargin = dpi(2f) })
        header.addView(texts, LinearLayout.LayoutParams(0, -2, 1f))

        val col = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
        col.addView(header)
        col.addView(area, LinearLayout.LayoutParams(-1, 0, 1f))
        addView(col, LayoutParams(-1, -1))

        bottom.orientation = LinearLayout.VERTICAL
        bottom.gravity = Gravity.CENTER_HORIZONTAL
        bottom.clipChildren = false
        bottom.addView(arc, LinearLayout.LayoutParams(-1, dpi(104f)))
        addView(bottom, LayoutParams(-1, -2, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL).apply { bottomMargin = dpi(20f) })
    }

    private val squish get() = OnTouchListener { v, e ->
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> { v.spring(Spring.SCALE_X, 0.94f); v.spring(Spring.SCALE_Y, 0.94f) }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> { v.spring(Spring.SCALE_X, 1f); v.spring(Spring.SCALE_Y, 1f) }
        }
        false
    }

    fun setInsets(top: Int, bottomInset: Int) {
        header.setPadding(dpi(22f), dpi(16f) + top, dpi(16f), dpi(8f))
        (bottom.layoutParams as LayoutParams).bottomMargin = dpi(20f) + bottomInset
        bottom.requestLayout()
    }

    private fun updateTitles() {
        val n = cards.size
        title.text = "Tabs"
        subtitle.text = if (n == 1) "1 open" else "$n open · swipe a card away to close"
    }

    // ================================================================== geometry

    private fun measureCards() {
        cardW = area.width - side * 2
        cardH = cardW * 0.64f // close to a payment card's proportions
    }

    private fun listY(i: Int) = padTop + i * peek - offset

    private fun maxOffset(): Float {
        val content = padTop + (cards.size - 1) * peek + cardH + dp(150f)
        return max(0f, content - area.height)
    }

    private val focusY get() = padTop + dp(6f)
    private val pileTop get() = focusY + cardH + dp(26f)
    private val pileStep get() = dp(13f)
    private val pileMax = 4

    private class Target(val y: Float, val scale: Float, val alpha: Float, val z: Float)

    private fun target(card: View): Target {
        val i = cards.indexOf(card)
        val f = focused
        if (mode == Mode.LIST || f == null) return Target(listY(i), 1f, 1f, i * 0.2f)
        if (card === f) return Target(focusY, 1f, 1f, 50f)
        // others sink into a pile under the focused card; the front of the pile is the largest
        val others = cards.filter { it !== f }
        val j = others.indexOf(card)
        val visible = min(pileMax, others.size)
        val fromBack = j - (others.size - visible) // <0 = hidden behind the pile
        return if (fromBack < 0) Target(pileTop, 0.86f, 0f, 0f)
        else Target(pileTop + fromBack * pileStep, 0.88f + fromBack * (0.1f / pileMax), 1f, 1f + fromBack * 0.2f)
    }

    /** Move every card to where it belongs. animate=false for scrolling (exact tracking). */
    private fun layoutCards(animate: Boolean, skip: View? = null) {
        for (c in cards) {
            if (c === skip) continue
            val t = target(c)
            c.translationZ = t.z
            if (animate) {
                c.spring(Spring.TY, t.y, 360f, 0.8f)
                c.spring(Spring.SCALE_X, t.scale, 360f, 0.8f); c.spring(Spring.SCALE_Y, t.scale, 360f, 0.8f)
                c.spring(Spring.ALPHA, t.alpha, 400f, 1f)
            } else {
                c.stopSprings()
                c.translationY = t.y; c.scaleX = t.scale; c.scaleY = t.scale; c.alpha = t.alpha
            }
        }
    }

    // ================================================================== show / dismiss / modes

    fun show(list: List<CardInfo>, current: Long) {
        showing = true
        currentId = current
        area.removeAllViews(); cards.clear()
        mode = Mode.LIST; focused = null; offset = 0f
        visibility = VISIBLE; alpha = 1f
        area.post {
            measureCards()
            for (c in list) {
                val v = makeCard(c, c.id == current)
                area.addView(v, LayoutParams(cardW.toInt(), cardH.toInt(), Gravity.TOP or Gravity.CENTER_HORIZONTAL))
                v.pivotY = 0f
                cards += v
            }
            // scroll so the current tab sits near the bottom, fully visible
            val ci = cards.indexOfFirst { it.tag == current }.coerceAtLeast(0)
            offset = (padTop + ci * peek + cardH + dp(170f) - area.height).coerceIn(0f, maxOffset())
            updateTitles()
            val h = area.height.toFloat()
            cards.forEachIndexed { i, v ->
                val t = target(v)
                v.translationZ = t.z
                v.translationY = h + i * dp(18f); v.rotationX = -20f; v.cameraDistance = dp(2600f)
                val delay = (abs(i - ci)).coerceAtMost(8) * 32L
                main.postDelayed({
                    v.spring(Spring.TY, target(v).y, 240f, 0.78f)
                    v.spring(Spring.ROT_X, 0f, 240f, 0.85f)
                }, delay)
            }
        }
        bottom.alpha = 0f; bottom.translationY = dp(30f)
        bottom.animate().alpha(1f).translationY(0f).setStartDelay(160).setDuration(260).start()
        header.alpha = 0f
        header.animate().alpha(1f).setStartDelay(60).setDuration(220).start()
    }

    /** Back: from a focused card to the deck, otherwise close. */
    fun back() { if (mode == Mode.FOCUS) toList() else dismiss() }

    fun dismiss(then: (() -> Unit)? = null) {
        if (!showing) return
        showing = false
        scroller.forceFinished(true)
        val h = area.height.toFloat()
        cards.forEachIndexed { i, v ->
            v.stopSprings()
            v.animate().translationY(h + dp(40f)).rotationX(-16f).setStartDelay(i.coerceAtMost(8) * 14L).setDuration(250).start()
        }
        bottom.animate().alpha(0f).translationY(dp(30f)).setStartDelay(0).setDuration(140).start()
        header.animate().alpha(0f).setStartDelay(0).setDuration(140).start()
        animate().alpha(0f).setStartDelay(170).setDuration(150).withEndAction {
            visibility = GONE; alpha = 1f
            area.removeAllViews(); cards.clear()
            host.walletDismissed(); then?.invoke()
        }.start()
    }

    private fun focus(card: View) {
        Haptics.tick(card)
        mode = Mode.FOCUS; focused = card
        scroller.forceFinished(true)
        layoutCards(true)
        updateTitles()
    }

    private fun toList() {
        val f = focused
        mode = Mode.LIST; focused = null
        // keep the card that was focused in view
        if (f != null) {
            val i = cards.indexOf(f)
            offset = (padTop + i * peek + cardH + dp(170f) - area.height).coerceIn(0f, maxOffset())
        }
        layoutCards(true)
        updateTitles()
    }

    private fun open(card: View) {
        Haptics.confirm(card)
        card.spring(Spring.SCALE_X, 1.04f, 500f, 0.7f); card.spring(Spring.SCALE_Y, 1.04f, 500f, 0.7f)
        val id = card.tag as Long
        main.postDelayed({ dismiss { host.walletPick(id) } }, 90)
    }

    private fun close(card: View, dir: Int) {
        val id = card.tag as Long
        Haptics.reject(card)
        card.stopSprings()
        card.animate().translationX(dir * width * 1.15f).rotation(dir * 12f).alpha(0f).setDuration(210).withEndAction {
            area.removeView(card)
        }.start()
        cards.remove(card)
        if (focused === card) { focused = null; mode = Mode.LIST }
        offset = offset.coerceIn(0f, maxOffset())
        layoutCards(true)
        host.walletClose(id)
        updateTitles()
        if (cards.isEmpty()) main.postDelayed({ dismiss() }, 220)
    }

    // ================================================================== card design

    /**
     * A tab as a Samsung Wallet card: artwork made from the site's colour, the site's logo and name
     * top-left (Unbounded), the page title and tab number top-right. Swipe a card away to close it.
     */
    private fun makeCard(c: CardInfo, current: Boolean): View {
        // Paper cards are light parchment written in black; the others are dark with white text
        val ink = if (Palette.theme == Theme.PAPER) 0xFF111111.toInt() else Color.WHITE
        val card = FrameLayout(context)
        val r = dp(18f)
        val kind = when { c.incognito -> CardArt.Kind.INCOGNITO; c.home -> CardArt.Kind.HOME; else -> CardArt.Kind.SITE }
        // the card's colour: the site's theme colour if it has one, else the brightest colour in its icon
        val hsv = FloatArray(3).also { Color.colorToHSV(c.color, it) }
        val base = if (hsv[1] > 0.3f && hsv[2] > 0.25f) c.color else CardArt.vivid(c.icon) ?: c.color
        card.background = CardArt(base, c.host.hashCode(), r, kind)
        card.foreground = GradientDrawable().apply {
            cornerRadius = r; setStroke(if (current) dpi(1.6f) else 1, if (current) (ink and 0x00FFFFFF) or 0xB3000000.toInt() else (ink and 0x00FFFFFF) or 0x1F000000)
        }
        card.clipToOutline = true
        card.outlineProvider = object : android.view.ViewOutlineProvider() {
            override fun getOutline(v: View, o: android.graphics.Outline) = o.setRoundRect(0, 0, v.width, v.height, r)
        }
        card.elevation = dp(4f)
        card.tag = c.id

        val top = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            setPadding(dpi(16f), 0, dpi(16f), 0)
        }
        // logo: the favicon on a small white plate, like a brand mark on a card
        val logo: View = when {
            c.incognito -> Kit.icon(context, app.ember.browser.R.drawable.ic_incognito, ink, 22f)
            c.home -> Kit.icon(context, app.ember.browser.R.drawable.ic_sparkles, ink, 22f)
            else -> FavView(context, 24f, 7f, 12f).apply { set(if (c.icon != null) Color.WHITE else 0x33FFFFFF, c.letter, c.icon) }
        }
        top.addView(logo, LinearLayout.LayoutParams(dpi(24f), dpi(24f)))
        val brand = when { c.incognito -> "Incognito"; c.home -> "Orion"; else -> c.host.removeSuffix(".com").removeSuffix(".org").substringAfterLast('.', c.host).let { _ ->
            c.host.split('.').let { p -> if (p.size > 2 && (p[0].length == 2 || p[0] == "m" || p[0] == "www")) p[1] else p[0] } } }
        top.addView(TextView(context).apply {
            text = brand.replaceFirstChar { it.uppercase() }; textSize = 13.5f; setTextColor(ink); typeface = Kit.FUNKY
            setSingleLine(); ellipsize = TextUtils.TruncateAt.END; includeFontPadding = false
            setPadding(dpi(9f), 0, dpi(10f), 0)
        }, LinearLayout.LayoutParams(0, -2, 1f))
        top.addView(TextView(context).apply {
            text = if (c.playing) "♪ ${c.title}" else c.title
            textSize = 12.5f; setTextColor((ink and 0x00FFFFFF) or 0xA6000000.toInt()); typeface = Kit.MEDIUM; gravity = Gravity.END
            setSingleLine(); ellipsize = TextUtils.TruncateAt.END; includeFontPadding = false
        }, LinearLayout.LayoutParams((cardW * 0.46f).toInt(), -2))
        card.addView(top, LayoutParams(-1, peek.toInt()))

        // the card's body: the page's name written big in Unbounded, the page in a little window
        val body = FrameLayout(context)
        val hasThumb = c.thumb != null
        if (hasThumb) body.addView(FrameLayout(context).apply {
            background = rounded(Color.WHITE, dp(12f)); clipToOutline = true; elevation = dp(2f)
            addView(TopCropImageView(context).apply { setImageBitmap(c.thumb) }, LayoutParams(-1, -1))
        }, LayoutParams((cardW * 0.36f).toInt(), -1, Gravity.END))
        val big = FunkyText(context).apply {
            textSize = 26f; setTextColor(ink); typeface = Kit.FUNKY; letterSpacing = -0.01f
            maxLines = 3; ellipsize = TextUtils.TruncateAt.END; includeFontPadding = false
            setLineSpacing(0f, 1.05f)
            text = when { c.home -> "Where to?"; c.incognito -> "Nothing is saved"; else -> c.title }
        }
        val words = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL; gravity = Gravity.BOTTOM
            addView(big)
            addView(TextView(context).apply {
                text = if (c.home || c.incognito) "Orion" else c.host; textSize = 12f; setTextColor((ink and 0x00FFFFFF) or 0x99000000.toInt()); typeface = Kit.MEDIUM
                setSingleLine(); ellipsize = TextUtils.TruncateAt.END
            }, LinearLayout.LayoutParams(-2, -2).apply { topMargin = dpi(6f) })
        }
        body.addView(words, LayoutParams(if (hasThumb) (cardW * 0.56f).toInt() else -1, -1, Gravity.START or Gravity.BOTTOM))
        card.addView(body, LayoutParams(-1, -1).apply { setMargins(dpi(18f), peek.toInt() + dpi(4f), dpi(12f), dpi(16f)) })
        // the front card writes its name in as the deck opens
        if (current) big.postDelayed({ val t = big.text; big.show(""); big.show(t) }, 380)
        return card
    }

    // ================================================================== touch

    /** All gestures are handled here, so cards never fight a ScrollView. */
    private inner class Area(c: Context) : FrameLayout(c) {
        private var sx = 0f; private var sy = 0f; private var lastY = 0f
        private var hit: View? = null
        private var gesture = 0 // 0 undecided, 1 swipe-close, 2 scroll / pull, 3 reorder
        private var vt: VelocityTracker? = null
        private val slop = ViewConfiguration.get(c).scaledTouchSlop
        private var dragStartY = 0f
        private val hold = Runnable { if (gesture == 0 && mode == Mode.LIST && hit != null) startReorder() }

        init { clipChildren = false }

        override fun onInterceptTouchEvent(e: MotionEvent) = true

        /** Topmost card under the finger (highest Z first). */
        private fun cardAt(x: Float, y: Float): View? =
            cards.sortedByDescending { it.translationZ }.firstOrNull { v ->
                if (v.alpha < 0.5f) return@firstOrNull false
                val l = v.left + v.translationX; val t = v.top + v.translationY
                val visibleH = if (mode == Mode.LIST) {
                    val i = cards.indexOf(v)
                    if (i == cards.size - 1) v.height.toFloat() else peek
                } else v.height.toFloat()
                x >= l && x <= l + v.width && y >= t && y <= t + visibleH * v.scaleY
            }

        private fun hitClose(v: View, rawX: Float, rawY: Float): Boolean {
            val x = v.findViewWithTag<View>("close") ?: return false
            val r = Rect(); x.getGlobalVisibleRect(r); r.inset(-dpi(8f), -dpi(8f))
            return r.contains(rawX.toInt(), rawY.toInt())
        }

        override fun onTouchEvent(e: MotionEvent): Boolean {
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    scroller.forceFinished(true)
                    sx = e.x; sy = e.y; lastY = e.y; gesture = 0
                    hit = cardAt(e.x, e.y)
                    vt?.recycle(); vt = VelocityTracker.obtain().also { it.addMovement(e) }
                    hit?.let { if (it !== focused) { it.spring(Spring.SCALE_X, 0.985f); it.spring(Spring.SCALE_Y, 0.985f) } }
                    main.postDelayed(hold, 380)
                }
                MotionEvent.ACTION_MOVE -> {
                    vt?.addMovement(e)
                    val dx = e.x - sx; val dy = e.y - sy
                    if (gesture == 0 && (abs(dx) > slop || abs(dy) > slop)) {
                        main.removeCallbacks(hold)
                        gesture = when {
                            abs(dx) > abs(dy) && hit != null -> 1
                            // pulling the front card down puts the deck away (back to where you were)
                            mode == Mode.LIST && dy > 0 && hit != null && hit === cards.lastOrNull() -> 4
                            else -> 2
                        }
                        settlePress()
                    }
                    when (gesture) {
                        1 -> hit?.let { it.translationX = dx; it.rotation = dx / 26f; it.alpha = 1f - (abs(dx) / (width * 0.9f)).coerceAtMost(0.6f) }
                        2 -> if (mode == Mode.LIST) {
                            // rubber-band past the ends
                            val outside = offset < 0f || offset > maxOffset()
                            offset -= (e.y - lastY) * (if (outside) 0.45f else 1f)
                            layoutCards(false)
                        } else focused?.let { f ->
                            // pull the focused card down to return to the deck
                            if (dy > 0) f.translationY = focusY + dy * 0.5f
                        }
                        3 -> dragReorder(e.y)
                        4 -> hit?.let { f ->
                            f.translationY = target(f).y + max(0f, dy) * 0.6f
                            this@Wallet.alpha = 1f - (max(0f, dy) / (height * 0.8f)).coerceAtMost(0.35f)
                        }
                    }
                    lastY = e.y
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    main.removeCallbacks(hold)
                    vt?.addMovement(e); vt?.computeCurrentVelocity(1000)
                    val vx = vt?.xVelocity ?: 0f; val vy = vt?.yVelocity ?: 0f
                    vt?.recycle(); vt = null
                    val dx = e.x - sx; val dy = e.y - sy
                    val h = hit
                    when (gesture) {
                        1 -> if (h != null) {
                            if (abs(dx) > dp(150f) || abs(vx) > dp(1000f)) close(h, if (dx > 0) 1 else -1)
                            else {
                                h.spring(Spring.TX, 0f, velocity = vx); h.spring(Spring.ROT, 0f)
                                h.spring(Spring.ALPHA, 1f)
                            }
                        }
                        2 -> if (mode == Mode.LIST) {
                            if (offset < 0f || offset > maxOffset()) settleScroll()
                            else fling(-vy)
                        } else {
                            if (dy > dp(70f) || vy > dp(900f)) toList() else layoutCards(true)
                        }
                        3 -> endReorder()
                        4 -> if (dy > dp(90f) || vy > dp(900f)) { Haptics.tick(this); dismiss() }
                             else { this@Wallet.animate().alpha(1f).setDuration(150).start(); layoutCards(true) }
                        else -> {
                            settlePress()
                            if (e.actionMasked == MotionEvent.ACTION_UP) tap(h, e)
                        }
                    }
                    gesture = 0; hit = null
                }
            }
            return true
        }

        private fun settlePress() {
            val h = hit ?: return
            if (gesture == 3) return
            val t = target(h)
            h.spring(Spring.SCALE_X, t.scale); h.spring(Spring.SCALE_Y, t.scale)
        }

        private fun tap(h: View?, e: MotionEvent) {
            if (h == null) { if (mode == Mode.FOCUS) toList(); return }
            if (hitClose(h, e.rawX, e.rawY)) { close(h, 1); return }
            when {
                mode == Mode.LIST -> open(h)
                h === focused -> open(h)
                else -> toList() // tapped the pile
            }
        }

        private fun settleScroll() {
            val target = offset.coerceIn(0f, maxOffset())
            val from = offset
            android.animation.ValueAnimator.ofFloat(0f, 1f).apply {
                duration = 280; interpolator = android.view.animation.DecelerateInterpolator()
                addUpdateListener { offset = from + (target - from) * (it.animatedValue as Float); layoutCards(false) }
                start()
            }
        }

        private fun fling(v: Float) {
            scroller.fling(0, offset.toInt(), 0, v.toInt(), 0, 0, 0, maxOffset().toInt(), 0, dpi(40f))
            postOnAnimation(object : Runnable {
                override fun run() {
                    if (scroller.computeScrollOffset() && mode == Mode.LIST) {
                        offset = scroller.currY.toFloat(); layoutCards(false); postOnAnimation(this)
                    }
                }
            })
        }

        // ---- hold to reorder ----
        private fun startReorder() {
            val h = hit ?: return
            gesture = 3
            Haptics.long(h)
            dragStartY = h.translationY - sy
            h.translationZ = 80f
            h.spring(Spring.SCALE_X, 1.04f, 500f, 0.7f); h.spring(Spring.SCALE_Y, 1.04f, 500f, 0.7f)
        }

        private fun dragReorder(y: Float) {
            val h = hit ?: return
            // auto-scroll near the edges
            val edge = dp(90f)
            val before = offset
            if (y < edge && offset > 0f) offset = max(0f, offset - dp(9f))
            else if (y > height - edge && offset < maxOffset()) offset = min(maxOffset(), offset + dp(9f))
            val scrolled = offset != before
            h.translationY = dragStartY + y
            val i = cards.indexOf(h)
            val slot = ((h.translationY - padTop + offset) / peek).roundToInt().coerceIn(0, cards.size - 1)
            if (slot != i) {
                cards.removeAt(i); cards.add(slot, h)
                Haptics.tick(h)
                layoutCards(true, skip = h)
            } else if (scrolled) layoutCards(false, skip = h)
            h.translationZ = 80f
        }

        private fun endReorder() {
            val h = hit ?: return
            val t = target(h)
            h.spring(Spring.TY, t.y, 420f, 0.74f)
            h.spring(Spring.SCALE_X, 1f); h.spring(Spring.SCALE_Y, 1f)
            h.translationZ = t.z
            Haptics.confirm(h)
            host.walletReorder(cards.map { it.tag as Long })
        }
    }
}
