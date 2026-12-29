package app.ember.browser.ui

import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.content.Context
import app.ember.browser.R
import app.ember.browser.data.Prefs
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
    /** No preview in memory, but one is saved on disk under this key (loaded when the card nears the screen). */
    val thumbKey: String? = null,
    val pinned: Boolean = false,
)

/** Compact chip describing a Space in the Wallet switcher. */
data class SpaceChipInfo(
    val id: String,
    val name: String,
    val color: Int,
    val count: Int,
    val isolated: Boolean = false,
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
    fun walletPin(id: Long)
    fun walletNew(incognito: Boolean)
    fun walletShortcut(command: String)
    fun walletMore(saved: Boolean, openSaved: () -> Unit)
    fun walletReorder(ids: List<Long>)
    fun walletDismissed()
    /** Every unpinned tab in [spaceId] was swiped away at once (from the gathered deck). */
    fun walletCloseAll(spaceId: String)
    /** The deck covers the whole screen (true) or is about to uncover it (false). */
    fun walletCovers(on: Boolean)
    fun walletSelectSpace(id: String)
    fun walletAddSpace()
    fun walletEditSpace(id: String)
    fun walletManageSpaces()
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

    private val header = LinearLayout(ctx)
    private val title = TextView(ctx)
    private val subtitle = TextView(ctx)
    private val bottom = LinearLayout(ctx)
    private val easyRow = LinearLayout(ctx)
    private val refreshShortcuts: () -> Unit
    private val tabCount = Kit.text(ctx, "", 13f, Palette.SOLID, Kit.BOLD)
    private val pillRow = LinearLayout(ctx)
    private val area = Area(ctx)
    private val main = Handler(Looper.getMainLooper())

    private val cards = ArrayList<View>()      // in tab order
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
    private var settleAnim: android.animation.ValueAnimator? = null
    private var busy = false
    private val step get() = peek + spread * (cardH * 0.74f - peek)
    /** The card the whole deck is gathered under (held), or null. */
    private var gathered: View? = null
    private val gatherY get() = (area.height - cardH) / 2f
    private val thumbKeys = HashMap<View, String>()
    private val thumbsShown = HashSet<View>()
    private val pinnedCards = HashSet<View>()

    var showing = false; private set

    // ---- the Saved shelf
    private val stage = FrameLayout(ctx)
    private val savedBtn = FrameLayout(ctx)
    private val savedIcon = Kit.icon(ctx, app.ember.browser.R.drawable.ic_bookmark, Palette.INK, 19f)
    private val shelf = android.widget.ScrollView(ctx)
    private val shelfList = LinearLayout(ctx)
    private var saved: List<SavedInfo> = emptyList()
    private var shelfOpen = false
    // ---- Spaces chip bar (sits directly above the bottom pill in thumb reach)
    private val spaceScroll = android.widget.HorizontalScrollView(ctx).apply {
        isHorizontalScrollBarEnabled = false; overScrollMode = OVER_SCROLL_NEVER
        clipToPadding = false; setPadding(dpi(16f), 0, dpi(16f), 0)
    }
    private val spaceRow = LinearLayout(ctx).apply {
        orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
    }
    private var spaces: List<SpaceChipInfo> = emptyList()
    private var activeSpaceId: String = app.ember.browser.Spaces.DEFAULT_ID
    private val manageSpacesBtn = FrameLayout(ctx)
    private val exitingCards = ArrayList<View>()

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
        manageSpacesBtn.apply {
            contentDescription = "Manage spaces"
            visibility = GONE
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(if (Palette.walletLight) 0x12000000 else 0x22FFFFFF)
            }
            addView(Kit.icon(ctx, app.ember.browser.R.drawable.ic_edit, Palette.WALLET_INK, 18f),
                LayoutParams(dpi(18f), dpi(18f), Gravity.CENTER))
            setOnTouchListener(squish)
            setOnClickListener { Haptics.tap(it); host.walletManageSpaces() }
        }
        header.addView(manageSpacesBtn, LinearLayout.LayoutParams(dpi(38f), dpi(38f)))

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

        // bottom stack: compact Space chips above the pill (zero clutter: only "+ Space" when 1 Space exists)
        pillRow.apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            clipChildren = false; clipToPadding = false
        }
        bottom.orientation = LinearLayout.VERTICAL
        bottom.gravity = Gravity.CENTER_HORIZONTAL
        bottom.clipChildren = false; bottom.clipToPadding = false
        spaceScroll.addView(spaceRow)
        bottom.addView(spaceScroll, LinearLayout.LayoutParams(-2, -2).apply { bottomMargin = dpi(10f) })
        val light = Palette.walletLight
        val pillInk = if (Palette.theme == Theme.WHITE) Color.WHITE else Palette.INK
        val pillBg = if (Palette.theme == Theme.WHITE) 0xFF111113.toInt() else Palette.SOLID
        val pillStroke = if (light) 0 else 0x2EFFFFFF
        savedIcon.imageTintList = android.content.res.ColorStateList.valueOf(pillInk)
        val pill = LinearLayout(ctx).apply {
            gravity = Gravity.CENTER_VERTICAL; elevation = dp(8f)
            background = GradientDrawable().apply {
                setColor(pillBg); cornerRadius = dp(26f); setStroke(dpi(1f), pillStroke)
            }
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
        pillRow.addView(pill, LinearLayout.LayoutParams(-2, dpi(52f)))
        savedBtn.apply {
            contentDescription = "Saved pages"; elevation = dp(8f)
            background = GradientDrawable().apply {
                setColor(pillBg); cornerRadius = dp(26f); setStroke(dpi(1f), pillStroke)
            }
            addView(savedIcon, LayoutParams(dpi(19f), dpi(19f), Gravity.CENTER))
            setOnTouchListener(squish)
            setOnClickListener { Haptics.tap(it); if (shelfOpen) closeShelf() else openShelf() }
        }
        pillRow.addView(savedBtn, LinearLayout.LayoutParams(dpi(52f), dpi(52f)).apply { marginStart = dpi(8f) })
        bottom.addView(pillRow, LinearLayout.LayoutParams(-2, -2))
        fun shell() = GradientDrawable().apply {
            cornerRadius = dp(17f); setColor(pillBg); setStroke(dpi(1f), pillStroke)
        }
        val newTab = ctx.dockButton(R.drawable.ic_plus, "New tab", pillInk) { host.walletNew(false) }
        newTab.background = shell()
        easyRow.addView(newTab, LinearLayout.LayoutParams(dpi(54f), -1).apply { marginEnd = dpi(10f) })
        val shortcuts = LinearLayout(ctx).apply { background = shell() }
        fun shortcut(view: View) = shortcuts.addView(view, LinearLayout.LayoutParams(0, -1, 1f))
        refreshShortcuts = {
            while (shortcuts.childCount > 2) shortcuts.removeViewAt(0)
            PillActions.walletButtons().forEachIndexed { index, id ->
                val item = PillActions.items.getValue(id)
                shortcuts.addView(ctx.dockButton(item.icon, item.title, pillInk) {
                    if (id == "incognito") host.walletNew(true) else host.walletShortcut(id)
                }, index, LinearLayout.LayoutParams(0, -1, 1f))
            }
        }
        tabCount.apply {
            gravity = Gravity.CENTER; setTextColor(pillBg)
            background = GradientDrawable().apply { setColor(pillInk); cornerRadius = dp(6f) }
            importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        shortcut(FrameLayout(ctx).apply {
            foreground = rippleRounded(ctx, Kit.Colors(ctx))
            addView(tabCount, LayoutParams(dpi(26f), dpi(24f), Gravity.CENTER))
            setOnClickListener { Haptics.tap(it); if (shelfOpen) closeShelf() else dismiss() }
        })
        shortcut(ctx.dockButton(R.drawable.ic_more, "More tab actions", pillInk) {
            host.walletMore(saved.isNotEmpty() && !shelfOpen) { if (showing) openShelf() }
        })
        easyRow.addView(shortcuts, LinearLayout.LayoutParams(0, -1, 1f))
        bottom.addView(easyRow, LinearLayout.LayoutParams(-1, dpi(54f)).apply {
            marginStart = dpi(16f); marginEnd = dpi(16f)
        })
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
        (bottom.layoutParams as LayoutParams).bottomMargin = dpi(Prefs.dockGap.toFloat()) + bottomInset
        easyRow.layoutParams.height = dpi(Prefs.dockHeight.toFloat())
        easyRow.getChildAt(0).layoutParams.width = dpi(Prefs.dockHeight.toFloat().coerceAtLeast(48f))
        easyRow.requestLayout()
        bottom.requestLayout()
    }

    private fun rebuildSpaceChips(animateActive: Boolean = false) {
        spaceRow.removeAllViews()
        spaceScroll.visibility = if (shelfOpen) GONE else VISIBLE
        manageSpacesBtn.visibility = if (!shelfOpen && spaces.size >= 2) VISIBLE else GONE
        val darkSurface = !Palette.walletLight
        val baseInk = Palette.WALLET_INK
        val subtleBg = if (darkSurface) 0x24FFFFFF else 0x12000000
        val subtleStroke = if (darkSurface) 0x26FFFFFF else 0x18000000
        if (spaces.size <= 1) {
            // Zero-clutter default: just a minimal "+ Space" trigger.
            val add = LinearLayout(context).apply {
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dpi(12f), dpi(6f), dpi(12f), dpi(6f))
                background = GradientDrawable().apply {
                    setColor(subtleBg); cornerRadius = dp(18f); setStroke(dpi(1f), subtleStroke)
                }
                addView(Kit.icon(context, app.ember.browser.R.drawable.ic_plus, Palette.SOFT, 13f))
                addView(Kit.text(context, "Space", 12f, Palette.SOFT, Kit.MEDIUM), LinearLayout.LayoutParams(-2, -2).apply { marginStart = dpi(5f) })
                setOnTouchListener(squish)
                setOnClickListener { Haptics.tap(it); host.walletAddSpace() }
            }
            spaceRow.addView(add)
            return
        }
        var activeView: View? = null
        spaces.forEachIndexed { idx, sp ->
            val selected = sp.id == activeSpaceId
            val chipInk = if (selected) {
                if (darkSurface) 0xFF111113.toInt() else Color.WHITE
            } else baseInk
            val chipBg = if (selected) {
                if (darkSurface) 0xFFF2F2F7.toInt() else 0xFF111113.toInt()
            } else subtleBg
            val chip = LinearLayout(context).apply {
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dpi(11f), dpi(6f), dpi(11f), dpi(6f))
                background = GradientDrawable().apply {
                    setColor(chipBg); cornerRadius = dp(18f)
                    setStroke(dpi(1f), if (selected) Color.TRANSPARENT else subtleStroke)
                }
                addView(View(context).apply {
                    background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(sp.color) }
                }, LinearLayout.LayoutParams(dpi(8f), dpi(8f)))
                addView(Kit.text(context, sp.name, 12f, chipInk, if (selected) Kit.FUNKY else Kit.MEDIUM),
                    LinearLayout.LayoutParams(-2, -2).apply { marginStart = dpi(6f) })
                if (sp.isolated) {
                    addView(Kit.icon(context, app.ember.browser.R.drawable.ic_shield, chipInk, 11f).apply { alpha = 0.72f },
                        LinearLayout.LayoutParams(dpi(11f), dpi(11f)).apply { marginStart = dpi(4f) })
                }
                addView(Kit.text(context, sp.count.toString(), 11f, chipInk, Kit.MEDIUM).apply { alpha = 0.65f },
                    LinearLayout.LayoutParams(-2, -2).apply { marginStart = dpi(5f) })
                setOnTouchListener(squish)
                setOnClickListener {
                    Haptics.tap(it)
                    if (selected) host.walletEditSpace(sp.id) else host.walletSelectSpace(sp.id)
                }
                setOnLongClickListener { Haptics.long(it); host.walletEditSpace(sp.id); true }
            }
            if (selected) {
                activeView = chip
                if (animateActive) {
                    chip.scaleX = 0.9f; chip.scaleY = 0.9f
                    chip.spring(Spring.SCALE_X, 1f, 480f, 0.58f)
                    chip.spring(Spring.SCALE_Y, 1f, 480f, 0.58f)
                }
            }
            spaceRow.addView(chip, LinearLayout.LayoutParams(-2, -2).apply {
                if (idx > 0) marginStart = dpi(6f)
            })
        }
        val add = FrameLayout(context).apply {
            contentDescription = "New space"
            background = GradientDrawable().apply {
                setColor(subtleBg); cornerRadius = dp(18f); setStroke(dpi(1f), subtleStroke)
            }
            addView(Kit.icon(context, app.ember.browser.R.drawable.ic_plus, baseInk, 14f),
                LayoutParams(dpi(14f), dpi(14f), Gravity.CENTER))
            setOnTouchListener(squish)
            setOnClickListener { Haptics.tap(it); host.walletAddSpace() }
        }
        spaceRow.addView(add, LinearLayout.LayoutParams(dpi(30f), dpi(28f)).apply { marginStart = dpi(6f) })
        activeView?.let { target ->
            spaceScroll.post {
                val x = (target.left - (spaceScroll.width - target.width) / 2).coerceAtLeast(0)
                spaceScroll.smoothScrollTo(x, 0)
            }
        }
    }

    private fun updateTitles() {
        val n = cards.size
        tabCount.text = if (n > 99) "99+" else n.toString()
        (tabCount.parent as View).contentDescription = if (shelfOpen) "Show $n tabs" else "Return to browser, $n tabs"
        val activeSpace = spaces.firstOrNull { it.id == activeSpaceId }
        title.text = when {
            shelfOpen -> "Saved"
            spaces.size >= 2 && activeSpace != null -> activeSpace.name
            else -> "Tabs"
        }
        // the button switches between saved pages and open tabs
        savedIcon.setImageResource(if (shelfOpen) app.ember.browser.R.drawable.ic_tabs else app.ember.browser.R.drawable.ic_bookmark)
        savedBtn.contentDescription = if (shelfOpen) "Open tabs" else "Saved pages"
        savedBtn.visibility = if (saved.isEmpty() && !shelfOpen) GONE else VISIBLE
        val savedHint = if (saved.isNotEmpty()) " · ${saved.size} saved" else ""
        subtitle.text = when {
            shelfOpen -> if (saved.isEmpty()) "Nothing saved · swipe the pill down on a page" else "${saved.size} for later · tap one to open it"
            n == 1 -> "1 open$savedHint"
            gathered != null -> "Swipe away to close all $n"
            spread >= 0.5f -> "$n open$savedHint · tap one to open it"
            else -> "$n open$savedHint · pull down to spread"
        }
    }

    // ================================================================== geometry

    private fun measureCards() {
        cardW = area.width - side * 2
        cardH = cardW * 0.64f // close to a payment card's proportions
    }

    private fun pillTopInArea(): Float {
        val col = area.parent as? View ?: return Float.MAX_VALUE
        if (bottom.top == 0 || area.height == 0) return Float.MAX_VALUE
        return (bottom.top - col.top - area.top).toFloat()
    }

    private fun frontAnchor(): Float {
        val pTop = pillTopInArea()
        return if (pTop == Float.MAX_VALUE) area.height - dp(110f) - cardH else pTop - dp(20f) - cardH
    }

    /** Short decks hug the bottom above the pill in thumb reach, then grow upward until clamped at padTop. */
    private fun baseTop(): Float {
        if (cards.isEmpty() || area.height == 0) return padTop
        return restBaseTop(cards.size, step, padTop, frontAnchor())
    }

    private fun listY(i: Int) = baseTop() + i * step - offset

    private fun maxOffset(): Float {
        if (cards.isEmpty() || area.height == 0) return 0f
        return stackMaxOffset(cards.size, step, padTop, frontAnchor())
    }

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
        offset = (baseTop() + a * step - y).coerceIn(0f, maxOffset())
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
        val targetSpace = activeSpaceId
        Haptics.reject(this)
        gathered = null
        cards.forEachIndexed { i, v ->
            if (v in pinnedCards) return@forEachIndexed   // pinned tabs stay
            v.stopSprings()
            v.animate().translationX(dir * width * 1.1f).rotation(dir * 24f).setStartDelay(min(i, 6) * 12L)
                .setInterpolator(android.view.animation.AccelerateInterpolator()).setDuration(240).start()
        }
        main.postDelayed({ host.walletCloseAll(targetSpace) }, 260)
    }

    /** The card at the top of the screen in the deck. */
    private fun topCard() = ((offset + padTop - baseTop()) / step).toInt().coerceIn(0, max(0, cards.size - 1))

    // ================================================================== show / dismiss / modes

    private var bgAnim: ValueAnimator? = null
    private fun fadeBg(to: Int, dur: Long, delay: Long = 0L, end: (() -> Unit)? = null) {
        bgAnim?.cancel()
        val d = background ?: run { end?.invoke(); return }
        bgAnim = ValueAnimator.ofInt(d.alpha, to).apply {
            duration = dur
            startDelay = delay
            interpolator = Kit.EASE
            addUpdateListener { d.alpha = it.animatedValue as Int; invalidate() }
            if (end != null) doOnEnd { end() }
            start()
        }
    }

    fun show(
        list: List<CardInfo>,
        current: Long,
        savedPages: List<SavedInfo> = emptyList(),
        spaceChips: List<SpaceChipInfo> = emptyList(),
        activeSpace: String = app.ember.browser.Spaces.DEFAULT_ID,
    ) {
        main.removeCallbacksAndMessages(null)
        spreadAnim?.cancel(); settleAnim?.cancel(); scroller.forceFinished(true)
        showing = true; busy = false
        refreshShortcuts()
        pillRow.visibility = GONE
        saved = savedPages; shelfOpen = false
        spaces = spaceChips; activeSpaceId = activeSpace
        rebuildSpaceChips()
        shelf.visibility = GONE; shelfList.removeAllViews(); shelf.isEnabled = true
        animate().cancel()
        bgAnim?.cancel()
        header.animate().cancel()
        bottom.animate().cancel()
        area.animate().cancel(); area.rotationX = 0f; area.scaleX = 1f; area.scaleY = 1f; area.translationY = 0f; area.alpha = 1f
        area.removeAllViews(); cards.clear(); exitingCards.clear()
        offset = 0f; spread = 0f; gathered = null
        thumbKeys.clear(); thumbsShown.clear(); pinnedCards.clear()
        visibility = VISIBLE; alpha = 1f
        background?.alpha = 0
        header.alpha = 0f; header.translationY = -dp(8f)
        bottom.alpha = 0f; bottom.translationY = dp(18f)
        area.post {
            if (!showing) return@post
            measureCards()
            for (c in list) {
                val v = makeCard(c, c.id == current)
                area.addView(v, LayoutParams(cardW.toInt(), cardH.toInt(), Gravity.TOP or Gravity.CENTER_HORIZONTAL))
                v.pivotY = 0f
                cards += v
                c.thumbKey?.let { thumbKeys[v] = it }
                if (c.pinned) pinnedCards += v
            }
            // scroll so the current tab sits near the bottom in thumb reach, fully visible
            val ci = cards.indexOfFirst { it.tag == current }.coerceAtLeast(0)
            offset = (baseTop() + ci * step - frontAnchor()).coerceIn(0f, maxOffset())
            updateTitles()
            showNearThumbs()
            // Fade only the backdrop over the live page (no black flash!), hide WebView once fully covered
            fadeBg(255, dur = 160) { if (showing) host.walletCovers(true) }
            header.animate().alpha(1f).translationY(0f).setStartDelay(0).setDuration(190).setInterpolator(Kit.EASE).start()
            bottom.animate().alpha(1f).translationY(0f).setStartDelay(40).setDuration(220).setInterpolator(Kit.EASE).start()
            if (cards.isEmpty()) return@post
            // Front card emerges straight OUT of the bottom pill (expanding from pill scale/position),
            // and the rest of the deck fans gracefully out behind it in true z-order.
            val pillAnchorY = (area.height - dp(12f) - cardH).coerceAtLeast(target(cards[ci]).y + dp(120f))
            cards.forEachIndexed { i, v ->
                val t = target(v)
                v.translationZ = t.z
                v.pivotX = cardW / 2f
                v.pivotY = cardH
                if (t.alpha <= 0f) {
                    v.translationY = t.y
                    v.scaleX = t.scale
                    v.scaleY = t.scale
                    v.rotationX = 0f
                    v.alpha = 0f
                    return@forEachIndexed
                }
                val dist = abs(i - ci).coerceAtMost(6)
                v.cameraDistance = dp(2600f)
                if (i == ci) {
                    v.alpha = t.alpha
                    v.translationY = pillAnchorY
                    v.scaleX = 0.62f
                    v.scaleY = 0.24f
                    v.rotationX = -22f
                    v.spring(Spring.TY, t.y, 260f, 0.78f)
                    v.spring(Spring.SCALE_X, t.scale, 260f, 0.78f)
                    v.spring(Spring.SCALE_Y, t.scale, 260f, 0.78f) { v.pivotY = 0f }
                    v.spring(Spring.ROT_X, 0f, 260f, 0.84f)
                } else {
                    v.alpha = 0f
                    v.translationY = pillAnchorY - dist * dp(6f)
                    v.scaleX = 0.62f * t.scale
                    v.scaleY = 0.24f * t.scale
                    v.rotationX = -18f
                    val delay = 35L + dist * 22L
                    main.postDelayed({
                        if (!showing) return@postDelayed
                        v.alpha = target(v).alpha
                        v.spring(Spring.TY, target(v).y, 240f, 0.78f)
                        v.spring(Spring.SCALE_X, target(v).scale, 250f, 0.8f)
                        v.spring(Spring.SCALE_Y, target(v).scale, 250f, 0.8f) { v.pivotY = 0f }
                        v.spring(Spring.ROT_X, 0f, 250f, 0.84f)
                    }, delay)
                }
            }
        }
    }

    /** Back: close Shelf, ungather, collapse spread deck, or dismiss. */
    fun back() { when { shelfOpen -> closeShelf(); gathered != null -> ungather(); spread > 0f -> animateSpread(0f, topCard()); else -> dismiss() } }

    fun dismiss(then: (() -> Unit)? = null) {
        if (!showing) return
        showing = false; busy = false
        main.removeCallbacksAndMessages(null)
        scroller.forceFinished(true)
        spreadAnim?.cancel(); settleAnim?.cancel()
        host.walletCovers(false)
        val exitEase = android.view.animation.PathInterpolator(0.35f, 0f, 0.85f, 1f)
        val h = area.height.toFloat()
        animate().cancel()
        bgAnim?.cancel()
        header.animate().cancel()
        bottom.animate().cancel()
        // Back / cancel: clear back cards quickly so the front card shrinks cleanly back into the pill.
        val pillAnchorY = (h - dp(12f) - cardH).coerceAtLeast(0f)
        val front = frontCard()
        cards.forEach { v ->
            v.stopSprings()
            v.animate().cancel()
            if (v.alpha > 0f) {
                v.pivotX = cardW / 2f
                v.pivotY = cardH
                if (v === front) {
                    v.animate()
                        .translationY(pillAnchorY)
                        .scaleX(0.62f)
                        .scaleY(0.24f)
                        .rotationX(-18f)
                        .alpha(0f)
                        .setStartDelay(0).setDuration(200).setInterpolator(exitEase).start()
                } else {
                    v.animate()
                        .translationYBy(dp(60f))
                        .scaleX(0.92f)
                        .scaleY(0.92f)
                        .alpha(0f)
                        .setStartDelay(0).setDuration(120).setInterpolator(exitEase).start()
                }
            }
        }
        if (shelfOpen) for (i in 0 until shelfList.childCount) shelfList.getChildAt(i).let { r ->
            if (r.scaleX <= 1f) r.animate().translationY(h).alpha(0f).setStartDelay(i.coerceAtMost(8) * 14L).setDuration(200).start()
        }
        bottom.animate().alpha(0f).translationY(dp(24f)).setStartDelay(0).setDuration(140).setInterpolator(exitEase).start()
        header.animate().alpha(0f).translationY(-dp(8f)).setStartDelay(0).setDuration(140).setInterpolator(exitEase).start()
        fadeBg(0, dur = 210) {
            visibility = GONE; alpha = 1f; background?.alpha = 255
            header.translationY = 0f; bottom.translationY = 0f
            area.removeAllViews(); cards.clear(); exitingCards.clear(); thumbKeys.clear(); thumbsShown.clear()
            shelfOpen = false; shelf.visibility = GONE; shelfList.removeAllViews()
            area.rotationX = 0f; area.scaleX = 1f; area.scaleY = 1f; area.translationY = 0f; area.alpha = 1f
            host.walletDismissed(); then?.invoke()
        }
    }

    // ================================================================== the Saved shelf

    /** Update Space chip counts and active chip in place without resetting or animating the deck. */
    fun updateSpaceChips(spaceChips: List<SpaceChipInfo>, activeSpace: String) {
        if (!showing) return
        spaces = spaceChips
        activeSpaceId = activeSpace
        rebuildSpaceChips(animateActive = false)
    }

    /** Swap the displayed deck in-place when switching or editing Spaces (no open-animation flash). */
    fun setTabs(
        list: List<CardInfo>,
        current: Long,
        spaceChips: List<SpaceChipInfo>,
        activeSpace: String,
    ) {
        if (!showing) return
        main.removeCallbacks(untilt)
        spreadAnim?.cancel(); settleAnim?.cancel(); scroller.forceFinished(true)
        val curSpaceTabs = spaces
        // Swap the displayed deck with a smooth directional slide (zero blink or abrupt pop).
        val prevIdx = curSpaceTabs.indexOfFirst { it.id == activeSpaceId }
        val nextIdx = spaceChips.indexOfFirst { it.id == activeSpace }
        val dir = if (prevIdx >= 0 && nextIdx >= 0 && prevIdx != nextIdx) nextIdx.compareTo(prevIdx) else 0
        val spaceChanged = activeSpace != activeSpaceId || spaceChips.size != curSpaceTabs.size
        spaces = spaceChips; activeSpaceId = activeSpace
        if (shelfOpen) closeShelf()
        rebuildSpaceChips(animateActive = spaceChanged)

        // Slide out the previous deck smoothly instead of wiping it instantaneously.
        val old = ArrayList(cards)
        cards.clear()
        thumbKeys.clear(); thumbsShown.clear(); pinnedCards.clear()
        gathered = null; spread = 0f; offset = 0f
        val slidePx = dp(58f)
        old.forEach { v ->
            v.stopSprings()
            v.animate().cancel()
            exitingCards += v
            val tx = if (dir != 0) -dir * slidePx else 0f
            val ty = if (dir == 0) v.translationY + dp(18f) else v.translationY
            v.animate()
                .translationX(tx)
                .translationY(ty)
                .scaleX(0.94f)
                .scaleY(0.94f)
                .alpha(0f)
                .setDuration(140)
                .setInterpolator(Kit.EASE)
                .withEndAction {
                    area.removeView(v)
                    exitingCards.remove(v)
                }
                .start()
        }

        measureCards()
        for (c in list) {
            val v = makeCard(c, c.id == current)
            area.addView(v, LayoutParams(cardW.toInt(), cardH.toInt(), Gravity.TOP or Gravity.CENTER_HORIZONTAL))
            v.pivotY = 0f
            cards += v
            c.thumbKey?.let { thumbKeys[v] = it }
            if (c.pinned) pinnedCards += v
        }
        val ci = cards.indexOfFirst { it.tag == current }.coerceAtLeast(0)
        offset = (baseTop() + ci * step - frontAnchor()).coerceIn(0f, maxOffset())
        lastOff = offset
        updateTitles()
        showNearThumbs()
        cards.forEach { v ->
            val t = target(v)
            v.translationZ = t.z
            v.translationY = if (dir == 0) t.y + dp(18f) else t.y
            v.translationX = if (dir != 0) dir * slidePx else 0f
            v.scaleX = t.scale * 0.96f
            v.scaleY = t.scale * 0.96f
            v.alpha = t.alpha * 0.35f
            v.spring(Spring.TX, 0f, 360f, 0.80f)
            v.spring(Spring.TY, t.y, 360f, 0.80f)
            v.spring(Spring.SCALE_X, t.scale, 380f, 0.82f)
            v.spring(Spring.SCALE_Y, t.scale, 380f, 0.82f)
            v.spring(Spring.ALPHA, t.alpha, 420f, 1f)
        }
    }

    private fun openShelf() {
        if (shelfOpen) return
        if (gathered != null) ungather()
        scroller.forceFinished(true)
        shelfOpen = true
        spaceScroll.visibility = GONE
        manageSpacesBtn.visibility = GONE
        Haptics.open(this)
        // the deck recedes smoothly into the background without dropping behind the bottom pill
        area.animate().cancel()
        area.pivotY = area.height * 0.65f; area.pivotX = area.width / 2f; area.cameraDistance = dp(2400f)
        area.animate().rotationX(12f).scaleX(0.88f).scaleY(0.88f).translationY(-dp(20f)).alpha(0.08f)
            .setInterpolator(android.view.animation.PathInterpolator(0.3f, 0f, 0.1f, 1f)).setStartDelay(0).setDuration(260).start()
        shelfList.removeAllViews()
        if (saved.isEmpty()) showEmptyShelf() else saved.forEach { shelfList.addView(savedRow(it)) }
        shelf.scrollTo(0, 0)
        shelf.visibility = VISIBLE
        updateTitles()
        // the pages are dealt out of the button, one after another
        shelf.post {
            val savedBtn = tabCount
            val b = IntArray(2); savedBtn.getLocationOnScreen(b)
            for (i in 0 until shelfList.childCount) {
                val r = shelfList.getChildAt(i)
                val at = IntArray(2); r.getLocationOnScreen(at)
                r.pivotX = r.width / 2f; r.pivotY = r.height / 2f
                r.translationX = (b[0] + savedBtn.width / 2f) - (at[0] + r.width / 2f)
                r.translationY = (b[1] + savedBtn.height / 2f) - (at[1] + r.height / 2f)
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
        shelfOpen = false; busy = false
        spaceScroll.visibility = VISIBLE
        manageSpacesBtn.visibility = if (spaces.size >= 2) VISIBLE else GONE
        Haptics.tick(this)
        // the pages fly back into the button, the deck comes forward again
        val savedBtn = tabCount
        val b = IntArray(2); savedBtn.getLocationOnScreen(b)
        val n = shelfList.childCount
        for (i in 0 until n) {
            val r = shelfList.getChildAt(i)
            r.stopSprings()
            val at = IntArray(2); r.getLocationOnScreen(at)
            r.animate().translationXBy((b[0] + savedBtn.width / 2f) - (at[0] + r.width / 2f)).translationYBy((b[1] + savedBtn.height / 2f) - (at[1] + r.height / 2f))
                .scaleX(0.2f).scaleY(0.2f).alpha(0f).setStartDelay((n - 1 - i).coerceAtMost(8) * 22L).setDuration(240)
                .setInterpolator(android.view.animation.AccelerateInterpolator(1.4f)).start()
        }
        main.postDelayed({ if (!shelfOpen) { shelf.visibility = GONE; shelfList.removeAllViews() } }, 240L + min(n, 9) * 22L)
        area.animate().cancel()
        area.animate().rotationX(0f).scaleX(1f).scaleY(1f).translationY(0f).alpha(1f)
            .setInterpolator(android.view.animation.OvershootInterpolator(0.75f)).setStartDelay(70).setDuration(360).start()
        updateTitles()
    }

    /** One saved page: site mark, title, address. Tap to open, swipe sideways to forget. */
    private fun savedRow(s: SavedInfo): View {
        val light = Palette.walletLight
        val row = LinearLayout(context).apply {
            gravity = Gravity.CENTER_VERTICAL
            background = GradientDrawable().apply { setColor(if (light) Color.WHITE else 0xFF1C1C1E.toInt()); cornerRadius = dp(20f) }
            setPadding(dpi(14f), 0, dpi(16f), 0)
            elevation = dp(2f)
        }
        val mark = FrameLayout(context).apply {
            background = GradientDrawable().apply { setColor(if (s.icon != null) Color.WHITE else s.color); cornerRadius = dp(11f) }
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
                MotionEvent.ACTION_CANCEL -> {
                    v.spring(Spring.SCALE_X, 1f); v.spring(Spring.SCALE_Y, 1f)
                    if (axis == 2) { v.spring(Spring.TX, 0f); v.spring(Spring.ROT, 0f); v.animate().alpha(1f).setDuration(120).start() }
                }
                MotionEvent.ACTION_UP -> {
                    v.spring(Spring.SCALE_X, 1f); v.spring(Spring.SCALE_Y, 1f)
                    when {
                        axis == 2 && abs(dx) > v.width * 0.35f -> forget(v, s, if (dx > 0) 1 else -1)
                        axis == 2 -> { v.spring(Spring.TX, 0f); v.spring(Spring.ROT, 0f); v.animate().alpha(1f).setDuration(120).start() }
                        axis == 0 -> openSaved(v, s)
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
            if (saved.isEmpty()) showEmptyShelf()
            updateTitles()
        }.start()
    }

    private fun showEmptyShelf() {
        shelfList.addView(Kit.text(context, "No saved pages yet.\nSwipe the pill down on any page to save it.", 14.5f, Palette.SOFT, lines = 3).apply {
            gravity = Gravity.CENTER
            setPadding(dpi(24f), dpi(48f), dpi(24f), dpi(48f))
        }, LinearLayout.LayoutParams(-1, -2))
    }

    /** The tapped page lifts toward you while the others fall away, then it opens. */
    private fun openSaved(v: View, s: SavedInfo) {
        if (!showing || !shelfOpen || busy) return
        busy = true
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
        main.postDelayed({ busy = false; if (showing) host.walletOpenSaved(s.url) }, 170)
    }

    private fun open(card: View) {
        if (!showing || busy) return
        busy = true
        Haptics.confirm(card)
        val id = card.tag as Long
        // Switch the underlying tab FIRST while the Wallet backdrop is still opaque,
        // so we reveal the picked page directly instead of flashing the old tab and hard-cutting.
        host.walletPick(id)
        host.walletCovers(false)
        showing = false
        main.removeCallbacksAndMessages(null)
        scroller.forceFinished(true)
        spreadAnim?.cancel(); settleAnim?.cancel()
        animate().cancel(); bgAnim?.cancel(); header.animate().cancel(); bottom.animate().cancel()
        card.translationZ = 100f
        card.pivotX = cardW / 2f; card.pivotY = cardH / 2f
        val ease = Kit.EASE
        cards.forEach { v ->
            v.stopSprings(); v.animate().cancel()
            if (v === card) {
                v.animate().scaleX(1.08f).scaleY(1.08f).translationYBy(-dp(20f)).alpha(0f)
                    .setDuration(220).setInterpolator(ease).start()
            } else if (v.alpha > 0f) {
                v.animate().scaleX(0.94f).scaleY(0.94f).translationYBy(dp(28f)).alpha(0f)
                    .setDuration(140).setInterpolator(ease).start()
            }
        }
        bottom.animate().alpha(0f).translationY(dp(18f)).setDuration(120).setInterpolator(ease).start()
        header.animate().alpha(0f).translationY(-dp(8f)).setDuration(120).setInterpolator(ease).start()
        fadeBg(0, dur = 210) {
            busy = false
            visibility = GONE; alpha = 1f; background?.alpha = 255
            header.translationY = 0f; bottom.translationY = 0f
            area.removeAllViews(); cards.clear(); exitingCards.clear(); thumbKeys.clear(); thumbsShown.clear()
            shelfOpen = false; shelf.visibility = GONE; shelfList.removeAllViews()
            area.rotationX = 0f; area.scaleX = 1f; area.scaleY = 1f; area.translationY = 0f; area.alpha = 1f
            host.walletDismissed()
        }
    }

    private fun togglePin(card: View) {
        val id = card.tag as Long
        val nowPinned = if (pinnedCards.remove(card)) false else { pinnedCards.add(card); true }
        Haptics.tick(card)
        card.findViewWithTag<FrameLayout>("pin")?.let { box ->
            val icon = box.getChildAt(0) as android.widget.ImageView
            val ink = icon.imageTintList?.defaultColor ?: Color.WHITE
            stylePin(box, nowPinned, ink, animate = true)
            box.spring(Spring.SCALE_X, 1f, from = 1.24f)
            box.spring(Spring.SCALE_Y, 1f, from = 1.24f)
        }
        cards.remove(card)
        cards.add(cards.count { it in pinnedCards }, card)
        offset = offset.coerceIn(0f, maxOffset())
        layoutCards(true)
        host.walletPin(id)
        updateTitles()
    }

    private fun stylePin(box: FrameLayout, pinned: Boolean, ink: Int, animate: Boolean = false) {
        box.contentDescription = if (pinned) "Unpin tab" else "Pin tab"
        box.background = if (pinned) rounded((ink and 0x00FFFFFF) or 0x29000000, dp(14f)) else null
        val icon = box.getChildAt(0) as android.widget.ImageView
        val a = if (pinned) 1f else 0.38f
        val rot = if (pinned) 0f else 30f
        if (animate) icon.animate().alpha(a).rotation(rot).setDuration(180).start()
        else { icon.alpha = a; icon.rotation = rot }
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
        // Paper cards are light parchment written in black; Incognito and the other themes are dark with white text.
        val ink = if (Palette.theme == Theme.PAPER && !c.incognito) 0xFF111111.toInt() else Color.WHITE
        val card = FrameLayout(context)
        val r = dp(18f)
        val kind = when { c.incognito -> CardArt.Kind.INCOGNITO; c.home -> CardArt.Kind.HOME; else -> CardArt.Kind.SITE }
        // the card's colour: the site's theme colour if it has one, else the brightest colour in its icon
        val hsv = FloatArray(3).also { Color.colorToHSV(c.color, it) }
        val base = if (hsv[1] > 0.3f && hsv[2] > 0.25f) c.color else CardArt.vivid(c.icon) ?: c.color
        card.background = CardArt(base, c.host.hashCode(), r, kind)
        card.foreground = GradientDrawable().apply {
            cornerRadius = r; setStroke(if (current) dpi(1.6f) else dpi(1f), if (current) (ink and 0x00FFFFFF) or 0xB3000000.toInt() else (ink and 0x00FFFFFF) or 0x1F000000)
        }
        card.clipToOutline = true
        card.outlineProvider = object : android.view.ViewOutlineProvider() {
            override fun getOutline(v: View, o: android.graphics.Outline) = o.setRoundRect(0, 0, v.width, v.height, r)
        }
        card.elevation = dp(4f)
        card.tag = c.id

        val top = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            setPadding(dpi(16f), 0, dpi(12f), 0)
        }
        // logo: the favicon on a small white plate, like a brand mark on a card
        val logo: View = when {
            c.incognito -> Kit.icon(context, app.ember.browser.R.drawable.ic_incognito, ink, 22f)
            // the same round + that drips out of the pill
            c.home -> Kit.tile(context, app.ember.browser.R.drawable.ic_plus, Kit.sky()[1], 24f, 12f)
            else -> FavView(context, 24f, 7f, 12f).apply { set(if (c.icon != null) Color.WHITE else 0x33FFFFFF, c.letter, c.icon) }
        }
        top.addView(logo, LinearLayout.LayoutParams(dpi(24f), dpi(24f)))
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
        }, LinearLayout.LayoutParams((cardW * 0.38f).toInt(), -2))
        val pin = FrameLayout(context).apply {
            tag = "pin"
            addView(Kit.icon(context, app.ember.browser.R.drawable.ic_pin, ink, 14f), LayoutParams(dpi(14f), dpi(14f), Gravity.CENTER))
            stylePin(this, c.pinned, ink)
        }
        top.addView(pin, LinearLayout.LayoutParams(dpi(28f), dpi(28f)).apply { leftMargin = dpi(8f) })
        card.addView(top, LayoutParams(-1, peek.toInt()))

        // the card's body: the page's name written big in Unbounded, the page in a little window
        val body = FrameLayout(context)
        val hasThumb = c.thumb != null || c.thumbKey != null
        if (hasThumb) body.addView(FrameLayout(context).apply {
            background = rounded(Color.WHITE, dp(12f)); clipToOutline = true; elevation = dp(2f)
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
            if (gesture != 0 || h == null || gathered != null) return@Runnable
            if (cards.size > 1 && h === frontCard()) { gesture = 5; gather(h) } else startReorder()
        }

        init { clipChildren = false }

        override fun onInterceptTouchEvent(e: MotionEvent) = true

        /** Topmost card under the finger (highest Z first). */
        private fun cardAt(x: Float, y: Float): View? =
            cards.sortedByDescending { it.translationZ }.firstOrNull { v ->
                if (v.alpha < 0.5f) return@firstOrNull false
                val l = v.left + v.translationX; val t = v.top + v.translationY
                val i = cards.indexOf(v)
                val visibleH = if (i == cards.size - 1) v.height.toFloat() else min(step, v.height.toFloat())
                x >= l && x <= l + v.width && y >= t && y <= t + visibleH * v.scaleY
            }

        private fun hitTag(v: View, tag: String, rawX: Float, rawY: Float): Boolean {
            val x = v.findViewWithTag<View>(tag) ?: return false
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
                    hit?.let { it.spring(Spring.SCALE_X, 0.985f); it.spring(Spring.SCALE_Y, 0.985f) }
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
                            cards.size > 1 && dy > 0 && (offset <= 0f || (spread == 0f && hit != null && hit === cards.lastOrNull())) -> {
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
                        2 -> {
                            // rubber-band past the ends
                            val outside = offset < 0f || offset > maxOffset()
                            offset -= (e.y - lastY) * (if (outside) 0.45f else 1f)
                            layoutCards(false)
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
                MotionEvent.ACTION_CANCEL -> {
                    main.removeCallbacks(hold)
                    vt?.recycle(); vt = null
                    val h = hit
                    when (gesture) {
                        1 -> h?.let {
                            it.spring(Spring.TX, 0f); it.spring(Spring.ROT, 0f); it.spring(Spring.ALPHA, 1f)
                        }
                        2 -> if (offset < 0f || offset > maxOffset()) settleScroll()
                        3 -> endReorder()
                        5 -> ungather()
                        4 -> animateSpread(if (spreadFrom < 0.5f) 0f else 1f, anchor)
                        else -> settlePress()
                    }
                    gesture = 0; hit = null
                }
                MotionEvent.ACTION_UP -> {
                    main.removeCallbacks(hold)
                    vt?.addMovement(e); vt?.computeCurrentVelocity(1000)
                    val vx = vt?.xVelocity ?: 0f; val vy = vt?.yVelocity ?: 0f
                    vt?.recycle(); vt = null
                    val dx = e.x - sx; val dy = e.y - sy
                    val h = hit
                    when (gesture) {
                        1 -> if (h != null) {
                            if (h !in pinnedCards && (abs(dx) > dp(110f) || abs(vx) > dp(1000f))) close(h, if (dx > 0) 1 else -1)
                            else {
                                h.spring(Spring.TX, 0f, velocity = vx); h.spring(Spring.ROT, 0f)
                                h.spring(Spring.ALPHA, 1f)
                            }
                        }
                        2 -> if (offset < 0f || offset > maxOffset()) settleScroll() else fling(-vy)
                        3 -> endReorder()
                        5 -> if (abs(dx) > dp(110f) || abs(vx) > dp(1000f)) closeAll(if (dx > 0) 1 else -1)
                             else ungather() // the deck lasts only while you hold it
                        6 -> {}
                        4 -> {
                            val far = dy > dp(96f) || vy > dp(900f)
                            animateSpread(if ((spreadFrom < 0.5f) == far) 1f else 0f, anchor)
                        }
                        else -> {
                            settlePress()
                            tap(h, e)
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
            val card = h ?: return
            if (hitTag(card, "pin", e.rawX, e.rawY)) { togglePin(card); return }
            open(card)
        }

        private fun settleScroll() {
            val target = offset.coerceIn(0f, maxOffset())
            val from = offset
            settleAnim?.cancel()
            settleAnim = android.animation.ValueAnimator.ofFloat(0f, 1f).apply {
                duration = 280; interpolator = android.view.animation.DecelerateInterpolator()
                addUpdateListener { offset = from + (target - from) * (it.animatedValue as Float); layoutCards(false) }
                start()
            }
        }

        private fun fling(v: Float) {
            scroller.fling(0, offset.toInt(), 0, v.toInt(), 0, 0, 0, maxOffset().toInt(), 0, dpi(40f))
            postOnAnimation(object : Runnable {
                override fun run() {
                    if (scroller.computeScrollOffset()) {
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
            if (i < 0 || cards.isEmpty()) return
            val slot = ((h.translationY - baseTop() + offset) / step).roundToInt().coerceIn(0, cards.size - 1)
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

        fun recycleVelocity() { vt?.recycle(); vt = null }
    }

    companion object {
        internal fun restBaseTop(count: Int, step: Float, padTop: Float, frontAnchor: Float): Float =
            if (count <= 0) padTop else max(padTop, frontAnchor - (count - 1) * step)

        internal fun stackMaxOffset(count: Int, step: Float, padTop: Float, frontAnchor: Float): Float =
            if (count <= 0) 0f else max(0f, padTop + (count - 1) * step - frontAnchor)
    }

    override fun onDetachedFromWindow() {
        super.onDetachedFromWindow()
        main.removeCallbacksAndMessages(null)
        spreadAnim?.cancel(); settleAnim?.cancel(); scroller.forceFinished(true)
        animate().cancel()
        area.recycleVelocity()
        cards.forEach { it.stopSprings(); it.animate().cancel() }
    }
}
