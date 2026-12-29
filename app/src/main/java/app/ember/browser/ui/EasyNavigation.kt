package app.ember.browser.ui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.MotionEvent
import android.view.ViewConfiguration
import android.widget.FrameLayout
import android.widget.LinearLayout
import app.ember.browser.data.Prefs

internal fun Context.dockButton(res: Int, label: String, ink: Int, action: () -> Unit) = FrameLayout(this).apply {
    contentDescription = label
    foreground = rippleRounded(context, Kit.Colors(context))
    addView(Kit.icon(context, res, ink), FrameLayout.LayoutParams(dpi(22f), dpi(22f), Gravity.CENTER))
    setOnClickListener { Haptics.tap(it); action() }
}

/** Buttons own taps. The Island observes the same stream for swipes and Spaces. */
internal class PillDock(ctx: Context, private val host: IslandHost, private val preview: ((String) -> Unit)? = null,
    private val observe: (MotionEvent) -> Unit = {}, private val address: () -> Unit = {}) : LinearLayout(ctx) {
    var editDrag: ((android.view.View, String) -> Boolean)? = null
    var editTap: ((String) -> Unit)? = null
    private var picked: String? = null
    private var x = 0f
    private var y = 0f
    private var dragging = false
    private var blocked = false
    private val slop = ViewConfiguration.get(ctx).scaledTouchSlop
    private val single = Runnable { if (preview != null) preview.invoke("Address bar") else address() }
    private var waiting = false
    private val tap = Runnable { waiting = false; single.run() }
    private fun cancel(e: MotionEvent, child: Boolean) {
        val c = MotionEvent.obtain(e)
        c.action = MotionEvent.ACTION_CANCEL
        if (child) super.dispatchTouchEvent(c) else observe(c)
        c.recycle()
    }
    override fun dispatchTouchEvent(e: MotionEvent): Boolean {
        if (e.actionMasked == MotionEvent.ACTION_DOWN) {
            x = e.rawX; y = e.rawY; dragging = false; blocked = false
            picked = if (editDrag != null) dropTarget(x) else null
        }
        if (blocked) {
            if (e.actionMasked == MotionEvent.ACTION_UP || e.actionMasked == MotionEvent.ACTION_CANCEL) cancel(e, true)
            return true
        }
        if (e.pointerCount > 1) {
            cancel(e, true); cancel(e, false); blocked = true; return true
        }
        val dx = e.rawX - x; val dy = e.rawY - y
        if (!dragging && dx * dx + dy * dy > slop * slop) {
            dragging = true; cancel(e, true); removeCallbacks(tap); waiting = false
            picked?.let { id ->
                if (editDrag?.invoke(actions.getValue(id), id) == true) { blocked = true; return true }
            }
        }
        if (preview == null) observe(e) else if (dragging) {
            if (e.actionMasked == MotionEvent.ACTION_MOVE && Prefs.flag("stretch") && Prefs.flag("motion")) {
                scaleX = 1f + (kotlin.math.abs(dx) / width.coerceAtLeast(1)).coerceAtMost(.05f)
                translationY = (dy * .16f).coerceIn(-dp(10f), dp(10f))
            } else {
                spring(Spring.SCALE_X, 1f); spring(Spring.TY, 0f)
                if (e.actionMasked == MotionEvent.ACTION_UP) {
                    val key = NavigationLayout.direction(dx / dp(1f), dy / dp(1f), Prefs.dockThreshold, PillActions.action("down") == "save")
                    if (key != null && PillActions.enabled(key)) perform(PillActions.action(key)) else preview.invoke("No action")
                }
            }
        }
        if (!dragging) super.dispatchTouchEvent(e)
        return true
    }
    private fun perform(id: String) {
        if (preview != null) preview.invoke(PillActions.items[id]?.title ?: id) else PillActions.run(host, id)
    }
    private fun hold(key: String): Boolean {
        if (!PillActions.enabled(key)) return false
        blocked = true; removeCallbacks(tap); waiting = false
        if (preview == null) {
            val cancel = MotionEvent.obtain(0, 0, MotionEvent.ACTION_CANCEL, x, y, 0)
            observe(cancel); cancel.recycle()
        }
        perform(PillActions.action(key)); return true
    }
    override fun onDetachedFromWindow() {
        removeCallbacks(tap); waiting = false; super.onDetachedFromWindow()
    }
    private val field = Kit.text(ctx, "Search", 15f, Palette.INK, Kit.MEDIUM).apply {
        gravity = Gravity.CENTER_VERTICAL
        setPadding(dpi(9f), 0, dpi(6f), 0)
        foreground = rippleRounded(ctx, Kit.Colors(ctx))
        setOnClickListener {
            if (!PillActions.enabled("double")) single.run()
            else if (waiting) { removeCallbacks(tap); waiting = false; perform(PillActions.action("double")) }
            else { waiting = true; postDelayed(tap, ViewConfiguration.getDoubleTapTimeout().toLong()) }
        }
        setOnLongClickListener { hold("hold") }
    }
    private val favicon = FavView(ctx, 20f, 6f, 11f)
    private val addressRow = LinearLayout(ctx).apply {
        gravity = Gravity.CENTER_VERTICAL
        addView(favicon, LayoutParams(dpi(20f), dpi(20f)).apply { marginStart = dpi(8f) })
        favicon.setOnClickListener { field.performClick() }
        favicon.setOnLongClickListener { hold("hold") }
        addView(field, LayoutParams(0, -1, 1f))
    }
    private val actions = linkedMapOf<String, FrameLayout>()
    var detachedPlus = false
        private set
    val plus get() = actions["newtab"] ?: actions["menu"] ?: addressRow
    var buttonCount = 0
        private set
    fun clearTouchFeedback() {
        field.isPressed = false; field.jumpDrawablesToCurrentState()
        actions.values.forEach { it.isPressed = false; it.jumpDrawablesToCurrentState() }
    }
    fun dropTarget(screenX: Float): String? {
        val location = IntArray(2)
        return actions.entries.firstOrNull { (_, button) ->
            button.getLocationOnScreen(location)
            button.visibility == VISIBLE && screenX >= location[0] && screenX < location[0] + button.width
        }?.key
    }
    fun count(n: Int) { actions["tabs"]?.contentDescription = "Open tabs, $n" }
    init { gravity = Gravity.CENTER_VERTICAL; setPadding(dpi(5f), 0, dpi(5f), 0); refresh() }
    fun refresh() {
        removeAllViews(); actions.clear()
        favicon.visibility = if (Prefs.flag("favicon")) VISIBLE else GONE
        addressRow.background = GradientDrawable().apply { cornerRadius = dp(if (Prefs.flag("capsule", false)) 26f else 12f); setColor(Palette.RAISED) }
        val buttons = PillActions.buttons()
        buttonCount = buttons.size
        detachedPlus = "newtab" in buttons && Prefs.flag("droplet")
        buttons.filterNot { detachedPlus && it == "newtab" }.forEach { id ->
            val item = PillActions.items.getValue(id)
            val button = context.dockButton(item.icon, item.title, Palette.INK) { editTap?.invoke(id) ?: perform(id) }
            if (editDrag != null) button.setOnLongClickListener { blocked = true; editDrag?.invoke(it, id) == true }
            else if (id == "newtab" || id == "tabs") button.setOnLongClickListener { hold(if (id == "newtab") "plusHold" else "tabsHold") }
            val side = dpi(22f - (buttonCount - 3).coerceAtLeast(0) * 2f)
            button.getChildAt(0).layoutParams.apply { width = side; height = side }
            actions[id] = button
            addView(button, LayoutParams(dpi(48f), -1))
        }
        addView(addressRow, if (Prefs.flag("leading", false)) childCount else 0, LayoutParams(0, dpi(Prefs.dockHeight - 8f), 1f))
    }
    override fun onMeasure(w: Int, h: Int) {
        val available = MeasureSpec.getSize(w) - paddingLeft - paddingRight
        val slots = ((available - dpi(64f)) / dpi(30f)).coerceIn(1, actions.size.coerceAtLeast(1))
        val size = ((available - dpi(64f)) / slots).coerceIn(dpi(30f), dpi(NavigationLayout.slot(buttonCount)))
        var remaining = slots - if ("menu" in actions) 1 else 0
        actions.forEach { (id, button) ->
            button.layoutParams.width = size
            button.visibility = if (id == "menu" || remaining-- > 0) VISIBLE else GONE
        }
        super.onMeasure(w, h)
    }
    fun showAddress(label: CharSequence, privateTab: Boolean, color: Int = Palette.RAISED, letter: String = "O", icon: Bitmap? = null) {
        field.text = label
        field.contentDescription = (if (privateTab) "Incognito address, " else "Address, ") + label
        favicon.set(color, letter, icon)
    }
}
