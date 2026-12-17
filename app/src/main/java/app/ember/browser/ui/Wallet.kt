package app.ember.browser.ui

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Rect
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
    /** No preview in memory, but one is saved on disk under this key (loaded when the card nears the screen). */
    val thumbKey: String? = null,
    val pinned: Boolean = false,
)

/** A page saved for later (swipe the pill down), shown on the Saved shelf. */
data class SavedInfo(val url: String, val title: String, val host: String, val icon: Bitmap?, val color: Int)

interface WalletHost {
    /** A saved page was tapped: open it (and take it off the list). */
    fun walletOpenSaved(url: String)
    /** A saved page was swiped off the shelf. */
    fun walletRemoveSaved(url: String)
    fun walletPick(id: Long)
    fun walletClose(id: Long)
    fun walletNew(incognito: Boolean)
    fun walletReorder(ids: List<Long>)
    fun walletDismissed()
    /** Every tab was swiped away at once (from the gathered deck). */
    fun walletCloseAll()
    /** The deck covers the whole screen (true) or is about to uncover it (false). */
    fun walletCovers(on: Boolean)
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
 * SPREAD – pull the deck down: the cards fan apart so each page's preview shows. Cards scrolled
 *         past the top settle into a small pile there, like a deck. Pull down again (or Back) to stack them.
 * GATHER – hold the front card: all the others tuck in under it as one deck in the middle;
 *         swipe that deck sideways (without lifting) to close every tab. Let go and they lay out again.
 * SAVED – the bookmark button by the title: the deck tilts back and sinks, and the pages saved
 *         for later are dealt out of the button as slim cards. Tap one to open it, swipe it away to forget it.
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
    /** 0 = stacked deck (only the top strips show), 1 = spread out (most of each card shows). */
    private var spread = 0f
    private var spreadAnim: android.animation.ValueAnimator? = null
    private val step get() = peek + spread * (cardH * 0.74f - peek)
    /** The card the whole deck is gathered under (held), or null. */
    private var gathered: View? = null
    private val gatherY get() = (area.height - cardH) / 2f
    private val thumbKeys = HashMap<View, String>()
    private val thumbsShown = HashSet<View>()
    private val pinnedCards = HashSet<View>()

    var showing = false; private set
    /** Bumped on every show/dismiss: stale posts and dismiss end-actions from an older deck do nothing. */
    private var generation = 0

    // ---- the Saved shelf
    private val stage = FrameLayout(ctx)
    private val savedBtn = LinearLayout(ctx)
    private val savedIcon = Kit.icon(ctx, app.ember.browser.R.drawable.ic_bookmark, Palette.WALLET_INK, 17f)
    private val savedCount = Kit.text(ctx, "", 14f, Palette.WALLET_INK, Kit.FUNKY)
    // Kyant0 blurred backdrop under the saved button + bottom pill (Glass only);
    // stacked cards / saved rows stay drawn (overlap rule, nothing to blur behind).
    private val savedBackdrop = KyantBackdrop(ctx)
    private val pillBackdrop = KyantBackdrop(ctx)
    private val savedWrap = FrameLayout(ctx)
    private val pillWrap = FrameLayout(ctx)
    private val shelf = android.widget.ScrollView(ctx)
    private val shelfList = LinearLayout(ctx)
    private var saved: List<SavedInfo> = emptyList()
    private var shelfOpen = false

    init {
        // Glass deck is pure black (WALLET_BG), smoked-glass cards on top
        background = if (Palette.theme == Theme.PAPER) Paper(Palette.WALLET_BG)
            else android.graphics.drawable.ColorDrawable(Palette.WALLET_BG)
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
        savedWrap.background = if (Palette.glass) Glass(dp(1f), rim = true).apply { setColor(Palette.SOLID); cornerRadius = dp(19f) }
            else GradientDrawable().apply { setColor(if (Palette.walletLight) 0x14000000 else 0x1AFFFFFF); cornerRadius = dp(19f) }
        savedBackdrop.radii = floatArrayOf(dp(19f), dp(19f), dp(19f), dp(19f))
        savedWrap.addView(savedBackdrop, LayoutParams(-1, -1))
        savedBtn.apply {
            gravity = Gravity.CENTER; contentDescription = "Saved pages"
            setPadding(dpi(13f), 0, dpi(15f), 0)
            addView(savedIcon)
            addView(savedCount, LinearLayout.LayoutParams(-2, -2).apply { leftMargin = dpi(7f) })
            setOnTouchListener(squish)
            setOnClickListener { Haptics.tap(it); if (shelfOpen) closeShelf() else openShelf() }
        }
        savedWrap.addView(savedBtn, LayoutParams(-2, -1))
        header.addView(savedWrap, LinearLayout.LayoutParams(-2, dpi(38f)))

        val col = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
        col.addView(header)
        // the deck, and the Saved shelf over it
        stage.clipChildren = false
        stage.addView(area, LayoutParams(-1, -1))
        shelfList.orientation = LinearLayout.VERTICAL
        shelfList.clipChildren = false
        shelfList.setPadding(side.toInt(), dpi(6f), side.toInt(), dpi(120f))
        shelf.setOnClickListener { closeShelf() }   // a tap beside the pages puts them away
        shelf.apply { isVerticalScrollBarEnabled = false; clipChildren = false; clipToPadding = false; overScrollMode = OVER_SCROLL_NEVER; visibility = GONE; addView(shelfList) }
        stage.addView(shelf, LayoutParams(-1, -1))
        col.addView(stage, LinearLayout.LayoutParams(-1, 0, 1f))
        addView(col, LayoutParams(-1, -1))

        // the same pill as the browser's: [incognito tile]  New tab  ✓  (all in thumb reach)
        bottom.orientation = LinearLayout.HORIZONTAL
        bottom.gravity = Gravity.CENTER
        val light = Palette.walletLight
        val pillInk = if (Palette.theme == Theme.WHITE) Color.WHITE else Palette.INK
        pillWrap.elevation = dp(8f)
        pillWrap.background = if (Palette.glass) Glass(dp(1f), rim = true).apply { setColor(Palette.SOLID); cornerRadius = dp(26f) }
            else GradientDrawable().apply {
                setColor(if (Palette.theme == Theme.WHITE) 0xFF111113.toInt() else Palette.SOLID); cornerRadius = dp(26f)
                setStroke(1, if (light) 0 else 0x2EFFFFFF)
            }
        pillBackdrop.radii = floatArrayOf(dp(26f), dp(26f), dp(26f), dp(26f))
        pillWrap.addView(pillBackdrop, LayoutParams(-1, -1))
        val pill = LinearLayout(ctx).apply {
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dpi(6f), 0, dpi(6f), 0)
            addView(Kit.tile(ctx, app.ember.browser.R.drawable.ic_incognito, 0xFF3A2D5C.toInt(), 38f, 10f).apply {
                contentDescription = "New incognito tab"; setOnTouchListener(squish)
                setOnClickListener { Haptics.tap(it); host.walletNew(true) }
            }, LinearLayout.LayoutParams(dpi(66f), dpi(38f)))
            addView(Kit.text(ctx, "New tab", 14.5f, pillInk, Kit.FUNKY).apply {
                gravity = Gravity.CENTER; setPadding(dpi(22f), 0, dpi(22f), 0); setOnTouchListener(squish)
                setOnClickListener { Haptics.tap(it); host.walletNew(false) }
            }, LinearLayout.LayoutParams(-2, -1))
            addView(FrameLayout(ctx).apply {
                contentDescription = "Done"; setOnTouchListener(squish)
                addView(Kit.icon(ctx, app.ember.browser.R.drawable.ic_done_chunky, pillInk, 20f), LayoutParams(dpi(20f), dpi(20f), Gravity.CENTER))
                setOnClickListener { Haptics.tap(it); dismiss() }
            }, LinearLayout.LayoutParams(dpi(50f), -1))
        }
        pillWrap.addView(pill, LayoutParams(-2, -1))
        bottom.addView(pillWrap, LinearLayout.LayoutParams(-2, dpi(52f)))
        addView(bottom, LayoutParams(-2, -2, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL).apply { bottomMargin = dpi(20f) })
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
        title.text = if (shelfOpen) "Saved" else "Tabs"
        // the button names where it goes: the saved pages, or back to the tabs
        savedCount.text = if (shelfOpen) "$n" else "${saved.size}"
        savedIcon.setImageResource(if (shelfOpen) app.ember.browser.R.drawable.ic_tabs else app.ember.browser.R.drawable.ic_bookmark)
        savedBtn.visibility = if (saved.isEmpty() && !shelfOpen) GONE else VISIBLE
        subtitle.text = when {
            shelfOpen -> if (saved.isEmpty()) "Nothing saved · swipe the pill down on a page" else "${saved.size} for later · tap one to open it"
            n == 1 -> "1 open"
            gathered != null -> "Swipe away to close all $n"
            spread >= 0.5f -> "$n open · tap one to open it"
            else -> "$n open · pull down to spread them out"
        }
    }

    // ================================================================== geometry

    private fun measureCards() {
        cardW = area.width - side * 2
        cardH = cardW * 0.64f // close to a payment card's proportions
    }

    private fun listY(i: Int) = padTop + i * step - offset

    private fun maxOffset(): Float {
        val content = padTop + (cards.size - 1) * step + cardH + dp(110f)
        return max(0f, content - area.height)
    }

    private val focusY get() = padTop + dp(6f)
    private val pileTop get() = focusY + cardH + dp(26f)
    private val pileStep get() = dp(13f)
    private val pileMax = 4

    /** Where cards stop and pile up above the bottom pill (area coordinates). */
    private fun bottomLine(): Float {
        val col = area.parent as? View ?: return Float.MAX_VALUE
        if (bottom.top == 0) return Float.MAX_VALUE
        return (bottom.top - col.top - area.top).toFloat() - dp(46f)
    }

    private class Target(val y: Float, val scale: Float, val alpha: Float, val z: Float)

    private fun target(card: View): Target {
        gathered?.let { g ->
            if (card === g) return Target(gatherY, 1f, 1f, 60f)
            // the rest tuck in behind it, their edges showing above like a deck
            val others = cards.filter { it !== g }
            val k = others.size - others.indexOf(card) // 1 = right behind
            val d = min(k, 3)
            return Target(gatherY - d * dp(7f), 1f - d * 0.04f, if (k <= 3) 1f else 0f, 60f - k * 0.2f)
        }
        val i = cards.indexOf(card)
        val f = focused
        if (mode == Mode.LIST || f == null) {
            val y = listY(i)
            val line = bottomLine()
            if (y > line) {
                // reached the pill: it lands on a small deck there, each newcomer on top of the last
                val depth = (y - line) / step
                val d = min(depth, 3f)
                return Target(line - d * dp(3f), 1f - d * 0.03f, if (depth < 3.5f) 1f else 0f, 50f + (cards.size - i) * 0.2f)
            }
            if (y >= padTop) return Target(y, 1f, 1f, i * 0.2f)
            // scrolled past the top: it settles onto the pile there instead of leaving, a little smaller
            val depth = (padTop - y) / step
            val d = min(depth, 3f)
            return Target(padTop - d * dp(3f), 1f - d * 0.03f, if (depth < 3.5f) 1f else 0f, i * 0.2f)
        }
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
    private var lastOff = 0f
    private val untilt = Runnable { cards.forEach { it.spring(Spring.ROT_X, 0f, 300f, 0.6f) } }
    private fun layoutCards(animate: Boolean, skip: View? = null) {
        val tilt = if (animate) 0f else ((offset - lastOff) * 0.35f).coerceIn(-7f, 7f)
        lastOff = offset
        if (tilt != 0f) { main.removeCallbacks(untilt); main.postDelayed(untilt, 90) }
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
                if (tilt != 0f) { c.cameraDistance = dp(2600f); c.rotationX = -tilt }
            }
        }
        showNearThumbs()
    }

    /**
     * Cards on screen are drawn once into a GPU texture and then only moved: redrawing a dozen
     * gradient cards every frame ran the deck at ~35 fps, textures at ~90 (one is ~2.5 MB, so cards
     * off screen give theirs back). Saved previews are decoded only for cards on or near the screen.
     */
    private fun showNearThumbs() {
        val h = area.height.toFloat()
        for (card in cards) {
            val t = target(card)
            val type = if (t.alpha > 0f && t.y > -cardH && t.y < h) LAYER_TYPE_HARDWARE else LAYER_TYPE_NONE
            if (card.layerType != type) card.setLayerType(type, null)
        }
        for ((card, key) in thumbKeys) {
            val near = target(card).y.let { it > -h && it < h * 2 }
            val img = card.findViewWithTag<android.widget.ImageView>("thumb") ?: continue
            if (near && thumbsShown.add(card)) {
                app.ember.browser.Thumbs.load(context, key) { b -> if (card in thumbsShown) img.setImageBitmap(b) }
            } else if (!near && thumbsShown.remove(card)) img.setImageBitmap(null)
        }
    }

    /** Spread the deck to [v] (0..1), keeping card [anchor] where it is on screen. */
    private fun setSpread(v: Float, anchor: Int) {
        val a = anchor.coerceIn(0, max(0, cards.size - 1))
        val y = listY(a)
        spread = v
        offset = (padTop + a * step - y).coerceIn(0f, maxOffset())
        lastOff = offset // not a scroll: no scroll tilt
        layoutCards(false)
        // the cards lean back while they move apart, and lie flat again once settled
        val lean = -12f * kotlin.math.sin(Math.PI * v).toFloat()
        cards.forEach { it.cameraDistance = dp(2600f); it.rotationX = lean }
    }

    private fun animateSpread(to: Float, anchor: Int) {
        spreadAnim?.cancel()
        scroller.forceFinished(true)
        if (to != spread && (to == 1f) != (spread >= 0.5f)) Haptics.tick(this)
        spreadAnim = android.animation.ValueAnimator.ofFloat(spread, to).apply {
            duration = 380; interpolator = android.view.animation.PathInterpolator(0.3f, 0f, 0.1f, 1f)
            addUpdateListener { setSpread(it.animatedValue as Float, anchor) }
            doOnEnd { updateTitles() }
            start()
        }
    }

    private fun android.animation.Animator.doOnEnd(f: () -> Unit) = addListener(object : android.animation.AnimatorListenerAdapter() {
        override fun onAnimationEnd(a: android.animation.Animator) = f()
    })

    /** The card on top of the deck: the top of the pile above the pill, else the last card. */
    private fun frontCard(): View? {
        val line = bottomLine()
        return cards.filterIndexed { i, _ -> listY(i) > line }.maxByOrNull { target(it).z } ?: cards.lastOrNull()
    }

    private fun gather(card: View) {
        Haptics.long(card)
        spreadAnim?.cancel(); scroller.forceFinished(true)
        gathered = card
        cards.forEach { it.spring(Spring.ROT_X, 0f) }
        layoutCards(true)
        updateTitles()
    }

    private fun ungather() {
        gathered = null
        cards.forEach { it.spring(Spring.TX, 0f); it.spring(Spring.ROT, 0f) }
        layoutCards(true)
        updateTitles()
    }

    private fun closeAll(dir: Int) {
        Haptics.reject(this)
        gathered = null
        cards.forEachIndexed { i, v ->
            if (v in pinnedCards) return@forEachIndexed   // pinned tabs stay
            v.stopSprings()
            v.animate().translationX(dir * width * 1.1f).rotation(dir * 24f).setStartDelay(min(i, 6) * 12L)
                .setInterpolator(android.view.animation.AccelerateInterpolator()).setDuration(240).start()
        }
        main.postDelayed({ host.walletCloseAll() }, 260)
    }

    /** The card at the top of the screen in the deck. */
    private fun topCard() = (offset / step).toInt().coerceIn(0, max(0, cards.size - 1))

    // ================================================================== show / dismiss / modes

    fun show(list: List<CardInfo>, current: Long, savedPages: List<SavedInfo> = emptyList()) {
        if (Palette.glass) {  // clarity may have moved since init baked these
            savedWrap.background = Glass(dp(1f), rim = true).apply { setColor(Palette.SOLID); cornerRadius = dp(19f) }
            pillWrap.background = Glass(dp(1f), rim = true).apply { setColor(Palette.SOLID); cornerRadius = dp(26f) }
        }
        val gen = ++generation
        showing = true
        sampleGlass()  // after the generation bump, so its guard matches this deck
        animate().cancel() // a dismiss still fading out must not hide this deck (its end-action is gen-guarded too)
        saved = savedPages; shelfOpen = false
        shelf.visibility = GONE; shelfList.removeAllViews(); shelf.isEnabled = true
        area.animate().cancel(); area.rotationX = 0f; area.scaleX = 1f; area.scaleY = 1f; area.translationY = 0f; area.alpha = 1f
        currentId = current
        area.removeAllViews(); cards.clear()
        mode = Mode.LIST; focused = null; offset = 0f; spread = 0f; gathered = null
        thumbKeys.clear(); thumbsShown.clear(); pinnedCards.clear()
        visibility = VISIBLE; alpha = 1f
        host.walletCovers(true)
        area.post {
            if (gen != generation || !showing) return@post // superseded by a newer show/dismiss: no duplicate cards
            measureCards()
            for (c in list) {
                val v = makeCard(c, c.id == current)
                area.addView(v, LayoutParams(cardW.toInt(), cardH.toInt(), Gravity.TOP or Gravity.CENTER_HORIZONTAL))
                v.pivotY = 0f
                cards += v
                c.thumbKey?.let { thumbKeys[v] = it }
                if (c.pinned) pinnedCards += v
            }
            // scroll so the current tab sits near the bottom, fully visible
            val ci = cards.indexOfFirst { it.tag == current }.coerceAtLeast(0)
            offset = (padTop + ci * step + cardH + dp(130f) - area.height).coerceIn(0f, maxOffset())
            updateTitles()
            showNearThumbs()
            val h = area.height.toFloat()
            cards.forEachIndexed { i, v ->
                val t = target(v)
                v.translationZ = t.z
                v.translationY = h + i * dp(18f); v.rotationX = -20f; v.cameraDistance = dp(2600f)
                val delay = (abs(i - ci)).coerceAtMost(8) * 32L
                main.postDelayed({
                    if (gen != generation || !showing) return@postDelayed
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
    fun back() { when { shelfOpen -> closeShelf(); gathered != null -> ungather(); mode == Mode.FOCUS -> toList(); spread > 0f -> animateSpread(0f, topCard()); else -> dismiss() } }

    /** Kyant0 sample for the saved button + bottom pill: the strip above each
     *  (cards / deck behind them), once the deck has settled. Throttled one-shot,
     *  never incognito (samplingAllowed), drawn glass on any miss. */
    private fun sampleGlass() {
        if (!Palette.glass || !KyantGlass.supported) return
        val gen = generation
        main.postDelayed({
            val win = (context as? Activity)?.window ?: return@postDelayed
            if (!showing || gen != generation) return@postDelayed
            KyantGlass.captureAbove(win, pillWrap, main) { bmp ->
                if (!showing || gen != generation) bmp?.recycle()
                else if (pillBackdrop.setSample(bmp)) pillBackdrop.refreshAlpha()
            }
            if (savedWrap.isShown) KyantGlass.captureAbove(win, savedWrap, main) { bmp ->
                if (!showing || gen != generation) bmp?.recycle()
                else if (savedBackdrop.setSample(bmp)) savedBackdrop.refreshAlpha()
            }
        }, 650)
    }

    fun dismiss(then: (() -> Unit)? = null) {
        if (!showing) return
        savedBackdrop.clear(); pillBackdrop.clear()
        val gen = ++generation
        showing = false
        scroller.forceFinished(true)
        spreadAnim?.cancel()
        host.walletCovers(false)
        val h = area.height.toFloat()
        cards.forEachIndexed { i, v ->
            v.stopSprings()
            v.animate().translationY(h + dp(40f)).rotationX(-16f).setStartDelay(i.coerceAtMost(8) * 14L).setDuration(250).start()
        }
        if (shelfOpen) for (i in 0 until shelfList.childCount) shelfList.getChildAt(i).let { r ->
            if (r.scaleX <= 1f) r.animate().translationY(h).alpha(0f).setStartDelay(i.coerceAtMost(8) * 14L).setDuration(220).start()
        }
        bottom.animate().alpha(0f).translationY(dp(30f)).setStartDelay(0).setDuration(140).start()
        header.animate().alpha(0f).setStartDelay(0).setDuration(140).start()
        animate().alpha(0f).setStartDelay(170).setDuration(150).withEndAction {
            if (gen != generation) return@withEndAction // a newer deck is up: don't hide or clear it
            visibility = GONE; alpha = 1f
            area.removeAllViews(); cards.clear(); thumbKeys.clear(); thumbsShown.clear()
            shelfOpen = false; shelf.visibility = GONE; shelfList.removeAllViews()
            area.rotationX = 0f; area.scaleX = 1f; area.scaleY = 1f; area.translationY = 0f; area.alpha = 1f
            host.walletDismissed(); then?.invoke()
        }.start()
    }

    // ================================================================== the Saved shelf

    private fun openShelf() {
        if (shelfOpen) return
        if (gathered != null) ungather()
        scroller.forceFinished(true)
        shelfOpen = true
        Haptics.open(this)
        // the deck tilts back and sinks away, like a stack pushed to the back of the table
        area.pivotY = 0f; area.pivotX = area.width / 2f; area.cameraDistance = dp(2400f)
        area.animate().rotationX(32f).scaleX(0.84f).scaleY(0.84f).translationY(dp(190f)).alpha(0.16f)
            .setInterpolator(android.view.animation.PathInterpolator(0.3f, 0f, 0.1f, 1f)).setStartDelay(0).setDuration(420).start()
        shelfList.removeAllViews()
        saved.forEach { shelfList.addView(savedRow(it)) }
        shelf.scrollTo(0, 0)
        shelf.visibility = VISIBLE
        updateTitles()
        sampleGlass()  // shelf rows are behind the pill now
        // the pages are dealt out of the button, one after another
        shelf.post {
            val b = IntArray(2); savedBtn.getLocationOnScreen(b)
            for (i in 0 until shelfList.childCount) {
                val r = shelfList.getChildAt(i)
                val at = IntArray(2); r.getLocationOnScreen(at)
                r.pivotX = r.width.toFloat(); r.pivotY = 0f
                r.translationX = (b[0] + savedBtn.width) - (at[0] + r.width).toFloat()
                r.translationY = (b[1] - at[1]).toFloat()
                r.scaleX = 0.2f; r.scaleY = 0.2f; r.alpha = 0f; r.rotation = 8f
                main.postDelayed({
                    if (!shelfOpen) return@postDelayed
                    r.spring(Spring.TX, 0f, 260f, 0.72f); r.spring(Spring.TY, 0f, 260f, 0.72f)
                    r.spring(Spring.SCALE_X, 1f, 260f, 0.72f); r.spring(Spring.SCALE_Y, 1f, 260f, 0.72f)
                    r.spring(Spring.ROT, 0f, 220f, 0.6f)
                    r.animate().alpha(1f).setDuration(120).start()
                    if (i < 8) Haptics.tick(r)
                }, 60L + i.coerceAtMost(10) * 45L)
            }
        }
    }

    private fun closeShelf() {
        if (!shelfOpen) return
        shelfOpen = false
        Haptics.tick(this)
        // the pages fly back into the button, the deck comes forward again
        val b = IntArray(2); savedBtn.getLocationOnScreen(b)
        val n = shelfList.childCount
        for (i in 0 until n) {
            val r = shelfList.getChildAt(i)
            r.stopSprings()
            val at = IntArray(2); r.getLocationOnScreen(at)
            r.animate().translationXBy((b[0] + savedBtn.width) - (at[0] + r.width).toFloat()).translationYBy((b[1] - at[1]).toFloat())
                .scaleX(0.2f).scaleY(0.2f).alpha(0f).setStartDelay((n - 1 - i).coerceAtMost(8) * 22L).setDuration(240)
                .setInterpolator(android.view.animation.AccelerateInterpolator(1.4f)).start()
        }
        main.postDelayed({ if (!shelfOpen) { shelf.visibility = GONE; shelfList.removeAllViews() } }, 240L + min(n, 9) * 22L)
        area.animate().rotationX(0f).scaleX(1f).scaleY(1f).translationY(0f).alpha(1f)
            .setInterpolator(android.view.animation.OvershootInterpolator(0.8f)).setStartDelay(90).setDuration(420).start()
        updateTitles()
        sampleGlass()
    }

    /** One saved page: site mark, title, address. Tap to open, swipe sideways to forget. */
    private fun savedRow(s: SavedInfo): View {
        val light = Palette.walletLight
        val row = LinearLayout(context).apply {
            gravity = Gravity.CENTER_VERTICAL
            // dark card material, not the clear pill tint: shelf rows stack (overlap rule)
            background = if (Palette.glass) Glass(dp(1f), rim = true).apply { setColor(Palette.glassCard()); cornerRadius = dp(Kit.R_SAVED) }
                else GradientDrawable().apply { setColor(if (light) Color.WHITE else 0xFF1C1C1E.toInt()); cornerRadius = dp(Kit.R_SAVED) }
            clipRound(dp(Kit.R_SAVED))
            setPadding(dpi(14f), 0, dpi(16f), 0)
            elevation = dp(2f)
        }
        val mark = FrameLayout(context).apply {
            background = GradientDrawable().apply { setColor(if (s.icon != null) Color.WHITE else s.color); cornerRadius = dp(Kit.R_TILE) }
            clipRound(dp(Kit.R_TILE))
            if (s.icon != null) addView(android.widget.ImageView(context).apply { setImageBitmap(s.icon) }, LayoutParams(dpi(22f), dpi(22f), Gravity.CENTER))
            else addView(Kit.text(context, s.host.firstOrNull()?.uppercase() ?: "•", 16f, Color.WHITE, Kit.FUNKY), LayoutParams(-2, -2, Gravity.CENTER))
        }
        row.addView(mark, LinearLayout.LayoutParams(dpi(38f), dpi(38f)).apply { rightMargin = dpi(13f) })
        row.addView(LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            addView(Kit.text(context, s.title.ifBlank { s.host }, 15f, Palette.WALLET_INK, Kit.MEDIUM))
            addView(Kit.text(context, s.host, 12.5f, Palette.SOFT), LinearLayout.LayoutParams(-2, -2).apply { topMargin = dpi(4f) })
        }, LinearLayout.LayoutParams(0, -2, 1f))
        row.layoutParams = LinearLayout.LayoutParams(-1, dpi(66f)).apply { bottomMargin = dpi(8f) }
        var sx = 0f; var sy = 0f; var axis = 0
        val slop = ViewConfiguration.get(context).scaledTouchSlop
        row.setOnTouchListener { v, e ->
            val dx = e.rawX - sx; val dy = e.rawY - sy
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> { sx = e.rawX; sy = e.rawY; axis = 0; v.spring(Spring.SCALE_X, 0.97f); v.spring(Spring.SCALE_Y, 0.97f) }
                MotionEvent.ACTION_MOVE -> {
                    if (axis == 0 && max(abs(dx), abs(dy)) > slop) {
                        axis = if (abs(dx) > abs(dy)) 2 else 1
                        v.spring(Spring.SCALE_X, 1f); v.spring(Spring.SCALE_Y, 1f)
                        if (axis == 2) shelf.requestDisallowInterceptTouchEvent(true)
                    }
                    if (axis == 2) { v.translationX = dx; v.rotation = dx / 30f; v.alpha = 1f - min(abs(dx) / v.width, 0.7f) }
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    v.spring(Spring.SCALE_X, 1f); v.spring(Spring.SCALE_Y, 1f)
                    when {
                        axis == 2 && e.actionMasked == MotionEvent.ACTION_UP && abs(dx) > v.width * 0.35f -> forget(v, s, if (dx > 0) 1 else -1)
                        axis == 2 -> { v.spring(Spring.TX, 0f); v.spring(Spring.ROT, 0f); v.animate().alpha(1f).setDuration(120).start() }
                        axis == 0 && e.actionMasked == MotionEvent.ACTION_UP -> openSaved(v, s)
                    }
                }
            }
            true
        }
        return row
    }

    private fun forget(v: View, s: SavedInfo, dir: Int) {
        Haptics.confirm(v)
        saved = saved.filter { it.url != s.url }
        host.walletRemoveSaved(s.url)
        v.animate().translationX(dir * v.width * 1.2f).rotation(dir * 14f).alpha(0f).setDuration(180).withEndAction {
            // the ones below close the gap
            val i = shelfList.indexOfChild(v)
            val gap = v.height + dpi(8f).toFloat()
            shelfList.removeView(v)
            for (j in i until shelfList.childCount) shelfList.getChildAt(j).let { r -> r.translationY = gap; r.spring(Spring.TY, 0f, 400f, 0.75f) }
            updateTitles()
        }.start()
    }

    /** The tapped page lifts toward you while the others fall away, then it opens. */
    private fun openSaved(v: View, s: SavedInfo) {
        Haptics.confirm(v)
        shelf.isEnabled = false
        for (i in 0 until shelfList.childCount) {
            val r = shelfList.getChildAt(i)
            r.setOnTouchListener(null)
            if (r === v) continue
            r.animate().translationY(dp(60f)).alpha(0f).setStartDelay(abs(i - shelfList.indexOfChild(v)).coerceAtMost(6) * 20L).setDuration(200).start()
        }
        v.translationZ = dp(10f)
        v.spring(Spring.SCALE_X, 1.06f, 300f, 0.55f); v.spring(Spring.SCALE_Y, 1.06f, 300f, 0.55f)
        main.postDelayed({ host.walletOpenSaved(s.url) }, 170)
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
            offset = (padTop + i * step + cardH + dp(130f) - area.height).coerceIn(0f, maxOffset())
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
        card.animate().translationX(dir * width * 0.9f).rotation(dir * 28f).scaleX(0.45f).scaleY(0.3f).alpha(0f)
            .setInterpolator(android.view.animation.AnticipateInterpolator(0.8f)).setDuration(300).withEndAction {
            area.removeView(card)
        }.start()
        cards.remove(card)
        thumbKeys.remove(card); thumbsShown.remove(card)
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
        val r = dp(Kit.R_TAB)
        val kind = when { c.incognito -> CardArt.Kind.INCOGNITO; c.home -> CardArt.Kind.HOME; else -> CardArt.Kind.SITE }
        // the card's colour: the site's theme colour if it has one, else the brightest colour in its icon
        val hsv = FloatArray(3).also { Color.colorToHSV(c.color, it) }
        val base = if (hsv[1] > 0.3f && hsv[2] > 0.25f) c.color else CardArt.vivid(c.icon) ?: c.color
        card.background = CardArt(base, c.host.hashCode(), r, kind)
        card.foreground = if (Palette.glass) Glass(dp(1f), rim = true).apply { cornerRadius = r }
            else GradientDrawable().apply {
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
            // the same round + that drips out of the pill
            c.home -> Kit.tile(context, app.ember.browser.R.drawable.ic_plus, Kit.sky()[1], 24f, 12f)
            else -> FavView(context, 24f, 7f, 12f).apply { set(if (c.icon != null) Color.WHITE else 0x33FFFFFF, c.letter, c.icon) }
        }
        top.addView(logo, LinearLayout.LayoutParams(dpi(24f), dpi(24f)))
        if (c.pinned) top.addView(Kit.icon(context, app.ember.browser.R.drawable.ic_pin, ink, 14f).apply { alpha = 0.85f; contentDescription = "Pinned" },
            LinearLayout.LayoutParams(dpi(14f), dpi(14f)).apply { leftMargin = dpi(8f) })
        val brand = when { c.incognito -> "Incognito"; c.home -> "New tab"; else -> c.host.removeSuffix(".com").removeSuffix(".org").substringAfterLast('.', c.host).let { _ ->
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
        val hasThumb = c.thumb != null || c.thumbKey != null
        if (hasThumb) body.addView(FrameLayout(context).apply {
            background = rounded(Color.WHITE, dp(12f)); clipRound(dp(12f)); elevation = dp(2f)
            addView(TopCropImageView(context).apply { tag = "thumb"; setImageBitmap(c.thumb) }, LayoutParams(-1, -1))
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
                text = if (c.home || c.incognito) "OSIRIS" else c.host; textSize = 12f; setTextColor((ink and 0x00FFFFFF) or 0x99000000.toInt()); typeface = Kit.MEDIUM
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
        private var spreadFrom = 0f
        private var anchor = 0
        private val hold = Runnable {
            val h = hit
            if (gesture != 0 || mode != Mode.LIST || h == null || gathered != null) return@Runnable
            if (cards.size > 1 && h === frontCard()) { gesture = 5; gather(h) } else startReorder()
        }

        init { clipChildren = false }

        override fun onInterceptTouchEvent(e: MotionEvent) = true

        /** Topmost card under the finger (highest Z first). */
        private fun cardAt(x: Float, y: Float): View? {
            val front = if (mode == Mode.LIST) gathered ?: frontCard() else null
            return cards.sortedByDescending { it.translationZ }.firstOrNull { v ->
                if (v.alpha < 0.5f) return@firstOrNull false
                val t = v.top + v.translationY
                // the front card (last, or the pile card above the pill) shows its whole body;
                // the rest only their top strip, the next card covers the remainder
                val visibleH = if (mode == Mode.LIST && v !== front) min(step, v.height.toFloat()) else v.height.toFloat()
                val sw = v.width * v.scaleX // scaled around the centre pivot
                val l = v.left + v.translationX + (v.width - sw) / 2f
                x >= l && x <= l + sw && y >= t && y <= t + visibleH * v.scaleY
            }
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
                            // the gathered deck only moves sideways (to close everything)
                            gathered != null -> if (abs(dx) > abs(dy)) 5 else 6
                            abs(dx) > abs(dy) && hit != null -> 1
                            // pulling down at the top (or on the front card of the stacked deck) spreads the
                            // cards out; pulling down again at the top stacks them back
                            mode == Mode.LIST && dy > 0 && (offset <= 0f || (spread == 0f && hit != null && hit === cards.lastOrNull())) -> {
                                spreadAnim?.cancel(); scroller.forceFinished(true)
                                spreadFrom = spread; anchor = hit?.let { cards.indexOf(it) } ?: topCard()
                                4
                            }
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
                        5 -> { val g = gathered; cards.forEach { it.translationX = dx; if (it === g) it.rotation = dx / 26f } }
                        4 -> {
                            val p = (dy / dp(240f)).coerceIn(0f, 1f)
                            setSpread(if (spreadFrom < 0.5f) p else 1f - p, anchor)
                        }
                    }
                    lastY = e.y
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    val cancelled = e.actionMasked == MotionEvent.ACTION_CANCEL // cancel is not a fling: settle back, never close
                    main.removeCallbacks(hold)
                    vt?.addMovement(e); vt?.computeCurrentVelocity(1000)
                    val vx = vt?.xVelocity ?: 0f; val vy = vt?.yVelocity ?: 0f
                    vt?.recycle(); vt = null
                    val dx = e.x - sx; val dy = e.y - sy
                    val h = hit
                    when (gesture) {
                        1 -> if (h != null) {
                            if (!cancelled && (abs(dx) > dp(110f) || abs(vx) > dp(1000f))) close(h, if (dx > 0) 1 else -1)
                            else {
                                h.spring(Spring.TX, 0f, velocity = vx); h.spring(Spring.ROT, 0f)
                                h.spring(Spring.ALPHA, 1f)
                            }
                        }
                        2 -> if (mode == Mode.LIST) {
                            if (cancelled || offset < 0f || offset > maxOffset()) settleScroll()
                            else fling(-vy)
                        } else {
                            if (!cancelled && (dy > dp(70f) || vy > dp(900f))) toList() else layoutCards(true)
                        }
                        3 -> endReorder()
                        5 -> if (!cancelled && (abs(dx) > dp(110f) || abs(vx) > dp(1000f))) closeAll(if (dx > 0) 1 else -1)
                             else ungather() // the deck lasts only while you hold it
                        6 -> {}
                        4 -> {
                            val far = !cancelled && (dy > dp(96f) || vy > dp(900f))
                            animateSpread(if ((spreadFrom < 0.5f) == far) 1f else 0f, anchor)
                        }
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
            if (gathered != null) { ungather(); return }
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
            val slot = ((h.translationY - padTop + offset) / step).roundToInt().coerceIn(0, cards.size - 1)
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
