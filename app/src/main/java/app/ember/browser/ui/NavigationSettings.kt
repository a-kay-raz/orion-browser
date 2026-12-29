package app.ember.browser.ui

import android.app.Dialog
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.ScrollView
import app.ember.browser.BrowserActivity
import app.ember.browser.R
import app.ember.browser.data.Prefs

/** Preview never dispatches to the browser. Settings changes are committed immediately. */
internal fun navigationSettings(a: BrowserActivity, done: () -> Unit) {
    val c = Kit.Colors(a)
    val dialog = Dialog(a, android.R.style.Theme_Material_NoActionBar)
    fun column() = LinearLayout(a).apply { orientation = LinearLayout.VERTICAL }
    val root = column().apply { setBackgroundColor(c.bg); setPadding(dpi(14f), dpi(10f), dpi(14f), 0) }
    val heading = LinearLayout(a).apply { gravity = Gravity.CENTER_VERTICAL }
    heading.addView(Kit.text(a, "Customize pill", 23f, c.ink, Kit.BOLD), LinearLayout.LayoutParams(0, -2, 1f))
    heading.addView(Kit.text(a, "Done", 16f, c.ink, Kit.BOLD).apply {
        minimumHeight = dpi(48f); minimumWidth = dpi(64f); gravity = Gravity.CENTER
        setOnClickListener { dialog.dismiss() }
    })
    root.addView(heading)
    val hint = Kit.text(a, "Try the preview • actions are simulated", 13f, c.soft, lines = 2).apply {
        gravity = Gravity.CENTER; minimumHeight = dpi(34f)
    }
    val preview = PillDock(a, a, preview = { hint.text = "Preview: $it" })
    val drop = a.dockButton(R.drawable.ic_plus, "New tab", Palette.INK) { hint.text = "Preview: New tab" }.apply {
        background = rounded(Palette.SOLID, dp(19f))
    }
    val stage = LinearLayout(a).apply {
        background = rounded(c.raised, dp(20f)); addView(preview)
        addView(drop, LinearLayout.LayoutParams(dpi(38f), dpi(38f)).apply { marginStart = dpi(8f) })
    }
    root.addView(stage); root.addView(hint)
    val body = column()
    val scroll = ScrollView(a).apply { addView(body); isVerticalScrollBarEnabled = false }
    root.addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f))
    var section = ""
    lateinit var render: () -> Unit
    fun changed() { a.refreshNavigation(); render() }
    fun place(id: String, target: String?) {
        val layout = NavigationLayout.drop(PillActions.buttons(), id, target)
        if (layout == null) { hint.text = "Full • drop on a shortcut to replace it"; return }
        Prefs.setChoice("buttons", layout.joinToString(",")); changed()
        hint.text = "Saved • ${PillActions.items[id]?.title}"
    }
    class Drag(val id: String)
    stage.setOnDragListener { view, event ->
        val drag = event.localState as? Drag ?: return@setOnDragListener false
        if (section != "Buttons") return@setOnDragListener false
        when (event.action) {
            android.view.DragEvent.ACTION_DRAG_ENTERED -> { view.alpha = .75f; hint.text = "Release to place • full layouts replace the target" }
            android.view.DragEvent.ACTION_DROP -> {
                val xy = IntArray(2); view.getLocationOnScreen(xy)
                val target = if (preview.detachedPlus && event.x in drop.left.toFloat()..drop.right.toFloat()) "newtab" else preview.dropTarget(xy[0] + event.x)
                place(drag.id, target)
            }
            android.view.DragEvent.ACTION_DRAG_EXITED, android.view.DragEvent.ACTION_DRAG_ENDED -> {
                view.alpha = 1f
                if (hint.text.startsWith("Release")) hint.text = "Hold a row and drag to the pill"
            }
        }
        true
    }
    fun row(title: String, sub: String = "", icon: Int? = null, dragId: String? = null, click: () -> Unit) {
        val line = LinearLayout(a).apply {
            gravity = Gravity.CENTER_VERTICAL; minimumHeight = dpi(55f)
            background = rounded(c.card, dp(16f)); foreground = rippleRounded(a, c)
            setPadding(dpi(14f), dpi(10f), dpi(14f), dpi(10f))
            setOnClickListener { Haptics.tap(it); click() }
        }
        if (icon != null) line.addView(Kit.icon(a, icon, c.ink, 21f), LinearLayout.LayoutParams(line.dpi(24f), line.dpi(24f)).apply { marginEnd = line.dpi(12f) })
        if (dragId != null) line.setOnLongClickListener {
            it.startDragAndDrop(android.content.ClipData.newPlainText("Pill shortcut", title), View.DragShadowBuilder(line.getChildAt(0)), Drag(dragId), 0)
        }
        val text = column()
        text.addView(Kit.text(a, title, 16f, c.ink, Kit.MEDIUM, lines = 3))
        if (sub.isNotEmpty()) text.addView(Kit.text(a, sub, 13f, c.soft, lines = 4))
        line.addView(text, LinearLayout.LayoutParams(0, -2, 1f))
        line.addView(Kit.icon(a, R.drawable.ic_chevron_right, c.soft, 17f))
        body.addView(line, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = body.dpi(5f) })
    }
    fun toggle(title: String, key: String, default: Boolean = true) {
        val on = Prefs.flag(key, default)
        row(title, if (on) "On" else "Off", if (on) R.drawable.ic_check_square else R.drawable.ic_grid) { Prefs.setFlag(key, !on); changed() }
    }
    fun choose(title: String, value: String, values: List<String>, save: (String) -> Unit) {
        row(title, value) {
            val s = Sheet(a, title)
            values.forEach { v -> s.option(v, selected = v == value) { save(v); changed() } }
            s.show()
        }
    }
    fun editButtons(wallet: Boolean) {
        val key = if (wallet) "wallet" else "buttons"
        val ids = (if (wallet) PillActions.walletButtons() else PillActions.buttons()).toMutableList()
        fun save() { Prefs.setChoice(key, ids.joinToString(",")); changed() }
        ids.forEachIndexed { index, id ->
            val item = PillActions.items.getValue(id)
            row(item.title, if (id == "menu") "Always available • tap to move" else "Tap to move or remove", item.icon, if (wallet) null else id) {
                val s = Sheet(a, item.title)
                if (index > 0) s.option("Move earlier") { ids.add(index - 1, ids.removeAt(index)); save() }
                if (index < ids.lastIndex) s.option("Move later") { ids.add(index + 1, ids.removeAt(index)); save() }
                if (id != "menu") s.option("Remove") { ids.removeAt(index); save() }
                if (ids.size > 1 || id != "menu") s.show()
            }
        }
        if (!wallet) {
            toggle("Separate + droplet", "droplet")
            toggle("Buttons before address", "leading", false)
            body.addView(Kit.text(a, "Available • hold and drag onto the pill", 15f, c.soft, lines = 2).apply { setPadding(dpi(8f), dpi(16f), 0, dpi(12f)) })
            PillActions.items.values.filter { it.id !in ids }.forEach { item ->
                row(item.title, icon = item.icon, dragId = item.id) {
                    if (ids.size < 4) place(item.id, "menu") else {
                        val s = Sheet(a, "Replace a shortcut")
                        ids.filterNot { it == "menu" }.forEach { old -> s.option(PillActions.items.getValue(old).title) { place(item.id, old) } }
                        s.show()
                    }
                }
            }
        } else if (ids.size < 3) row("Add button", icon = R.drawable.ic_plus) {
            val s = Sheet(a, "Add button")
            PillActions.items.values.filter { it.id !in ids && (!wallet || it.id in PillActions.wallet) }.forEach { item ->
                s.option(item.title, icon = item.icon) { ids.add(if (wallet) ids.size else ids.indexOf("menu"), item.id); save() }
            }
            s.show()
        }

    }
    val sections = linkedMapOf("Presets" to "Start with a layout, then make it yours", "Appearance" to "Size, position, shape and address", "Buttons" to "Add or reorder up to four controls", "Gestures" to "Set each swipe, tap and hold", "Motion & reading" to "Stretch, feedback and shrink while reading", "Wallet buttons" to "Customize three shortcuts below your cards")
    fun navigate(name: String) { section = name; render(); scroll.scrollTo(0, 0) }
    render = {
        body.removeAllViews()
        preview.refresh(); preview.showAddress("osiris", false)
        preview.background = rounded(Palette.SOLID, preview.dp(if (Prefs.flag("capsule", false)) 28f else 18f))
        stage.gravity = when (Prefs.choice("align", "Center")) { "Left" -> Gravity.LEFT; "Right" -> Gravity.RIGHT; else -> Gravity.CENTER_HORIZONTAL }
        stage.setPadding(stage.dpi(8f), stage.dpi(10f), stage.dpi(8f), stage.dpi(Prefs.dockGap.toFloat()))
        stage.gravity = stage.gravity or Gravity.CENTER_VERTICAL
        drop.visibility = if (preview.detachedPlus) View.VISIBLE else View.GONE
        val width = if (Prefs.flag("compact")) 280f else 400f
        val available = (root.width.takeIf { it > 0 } ?: a.resources.displayMetrics.widthPixels) - root.paddingLeft - root.paddingRight - stage.dpi(16f)
        preview.layoutParams = LinearLayout.LayoutParams((minOf(available, preview.dpi(width)) - if (preview.detachedPlus) preview.dpi(46f) else 0).coerceAtLeast(1), preview.dpi(Prefs.dockHeight.toFloat()))
        hint.text = if (section == "Buttons") "Hold a row and drag to the pill" else "Try the preview • actions are simulated"
        if (section.isNotEmpty()) row(section, "Back to customization", R.drawable.ic_back) { navigate("") }
        when (section) {
            "Presets" -> PillActions.presets.forEach { (name, csv) ->
                row(name, csv.split(',').joinToString(" · ") { PillActions.items.getValue(it).title }) {
                    Prefs.setChoice("buttons", csv); Prefs.setFlag("leading", name == "One-handed")
                    Prefs.setFlag("compact", name !in listOf("Classic", "Power user")); changed(); hint.text = "$name layout applied"
                }
            }
            "Appearance" -> {
                choose("Height (dp)", Prefs.dockHeight.toString(), listOf("38", "42", "48", "54")) { Prefs.dockHeight = it.toInt() }
                choose("Bottom gap (dp)", Prefs.dockGap.toString(), listOf("2", "6", "12")) { Prefs.dockGap = it.toInt() }
                choose("Alignment", Prefs.choice("align", "Center"), listOf("Left", "Center", "Right")) { Prefs.setChoice("align", it) }
                toggle("Compact width", "compact"); toggle("Capsule corners", "capsule", false)
                toggle("Website icon", "favicon"); toggle("Show title instead of domain", "title", false)
            }
            "Buttons" -> editButtons(false)
            "Wallet buttons" -> editButtons(true)
            "Gestures" -> {
                val names = listOf("Swipe left", "Swipe right", "Swipe up", "Swipe down", "Hold address", "Double tap address", "Hold +", "Hold Wallet")
                PillActions.gestures.keys.forEachIndexed { i, key ->
                    val current = PillActions.action(key); val on = PillActions.enabled(key)
                    row(names[i], if (on) PillActions.items[current]?.title ?: "Choose" else "Off") {
                        val s = Sheet(a, names[i])
                        s.option("Off", selected = !on) { Prefs.setFlag(key, false); changed() }
                        PillActions.items.values.forEach { item -> s.option(item.title, icon = item.icon, selected = on && item.id == current) {
                            Prefs.setFlag(key, true); Prefs.setChoice(key + "Action", item.id); changed()
                        } }
                        s.show()
                    }
                }
                toggle("Pull up and hold for Spaces", "fan"); toggle("Longer Spaces hold", "slowFan", false)
                choose("Swipe distance (dp)", Prefs.dockThreshold.toString(), listOf("32", "48", "72")) { Prefs.dockThreshold = it.toInt() }
            }
            "Motion & reading" -> {
                toggle("Pill stretching", "stretch"); toggle("Spring motion", "motion")
                toggle("Tab slide", "tabMotion"); toggle("Haptic feedback", "haptics")
                row("Shrink while reading", if (Prefs.shrinkWhileReading) "On" else "Off") { Prefs.shrinkWhileReading = !Prefs.shrinkWhileReading; changed() }
            }
            else -> {
                sections.forEach { (name, sub) -> row(name, sub) { navigate(name) } }
                row("Restore defaults", "Only pill and Wallet controls") {
                    Sheet(a, "Reset pill?", "Your tabs and browsing data stay unchanged.").buttons("Cancel", "Reset") { Prefs.resetPill(); changed() }.show()
                }
            }
        }
    }
    dialog.setOnKeyListener { _, code, event ->
        if (code == android.view.KeyEvent.KEYCODE_BACK && section.isNotEmpty()) {
            if (event.action == android.view.KeyEvent.ACTION_UP) navigate("")
            true
        } else false
    }
    dialog.setOnDismissListener { if (!a.isDestroyed && !a.isFinishing) done() }
    if (android.os.Build.VERSION.SDK_INT >= 35) root.setOnApplyWindowInsetsListener { view, insets ->
        val safe = insets.getInsets(android.view.WindowInsets.Type.systemBars() or android.view.WindowInsets.Type.displayCutout())
        view.setPadding(view.dpi(14f) + safe.left, view.dpi(10f) + safe.top, view.dpi(14f) + safe.right, safe.bottom)
        insets
    }
    dialog.setContentView(root); render(); dialog.show(); dialog.window?.setLayout(-1, -1)
}
