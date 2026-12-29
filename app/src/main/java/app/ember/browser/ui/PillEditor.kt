package app.ember.browser.ui

import android.content.ClipData
import android.view.DragEvent
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import app.ember.browser.BrowserActivity
import app.ember.browser.data.Prefs

/** Local drag only: a drop outside the two accepting surfaces is a cancellation. */
internal class PillEditor(
    private val a: BrowserActivity, private val stage: LinearLayout, private val preview: PillDock,
    private val plus: View, private val scroll: ScrollView, private val hint: TextView,
    private val changed: () -> Unit
) {
    private class Drag(val id: String, val fromPill: Boolean)
    private val c = Kit.Colors(a)
    private val ids get() = PillActions.buttons()
    private fun start(v: View, id: String, fromPill: Boolean): Boolean =
        v.startDragAndDrop(ClipData.newPlainText("Shortcut", id), View.DragShadowBuilder(v), Drag(id, fromPill), 0)

    private fun save(layout: List<String>) {
        Prefs.setChoice("buttons", layout.joinToString(",")); changed()
    }
    private fun place(id: String, target: String?) {
        val next = NavigationLayout.drop(ids, id, target)
        if (next == null) { hint.text = "Full • drop on a button to replace it"; return }
        if (id == "newtab" && target != id && (preview.detachedPlus || target != null)) Prefs.setFlag("droplet", false)
        save(next)
    }
    private fun edit(id: String) {
        val current = ids
        val i = current.indexOf(id)
        val sheet = Sheet(a, PillActions.items.getValue(id).title)
        if (i < 0) {
            if (current.size < NavigationLayout.MAX_BUTTONS) { place(id, null); return }
            current.forEach { old -> sheet.option("Replace ${PillActions.items.getValue(old).title}") { place(id, old) } }
        } else {
            if (i > 0) sheet.option("Move earlier") { place(id, current[i - 1]) }
            if (i < current.lastIndex) sheet.option("Move later") { place(id, current[i + 1]) }
            sheet.option("Remove") { save(ids - id) }
        }
        sheet.show()
    }
    private fun prompt() = "Drag to reorder • drag back to remove • ${ids.size}/5"
    fun bind(editing: Boolean) {
        preview.editDrag = if (editing) { v, id -> start(v, id, true) } else null
        preview.editTap = if (editing) ::edit else null
        plus.setOnLongClickListener { editing && start(it, "newtab", true) }
        plus.setOnClickListener { if (editing) edit("newtab") else hint.text = "Preview: New tab" }
        hint.text = if (editing) prompt() else "Try the preview • actions are simulated"
        stage.setOnDragListener(if (editing) listener(false) else null)
        scroll.setOnDragListener(if (editing) listener(true) else null)
    }
    private fun listener(remove: Boolean) = View.OnDragListener { view, e ->
        val drag = e.localState as? Drag ?: return@OnDragListener false
        if (remove && !drag.fromPill) return@OnDragListener false
        when (e.action) {
            DragEvent.ACTION_DRAG_ENTERED -> {
                view.alpha = .76f
                hint.text = if (remove) "Release to remove" else "Release to place • full layouts replace the target"
            }
            DragEvent.ACTION_DROP -> {
                val xy = IntArray(2); view.getLocationOnScreen(xy)
                val target = if (preview.detachedPlus && e.x in plus.left.toFloat()..plus.right.toFloat()) "newtab"
                    else preview.dropTarget(xy[0] + e.x)
                // Finish Android's drag dispatch before rebuilding either view hierarchy.
                view.post { if (view.isAttachedToWindow) {
                    if (remove) save(ids - drag.id) else place(drag.id, target)
                } }
            }
            DragEvent.ACTION_DRAG_EXITED, DragEvent.ACTION_DRAG_ENDED -> {
                view.alpha = 1f
                if (hint.text.startsWith("Release")) hint.text = prompt()
            }
        }
        true
    }
    fun grid(available: Int): LinearLayout {
        val active = ids
        val box = LinearLayout(a).apply {
            orientation = LinearLayout.VERTICAL; background = rounded(c.card, dp(20f))
            setPadding(dpi(6f), dpi(10f), dpi(6f), dpi(8f))
            addView(Kit.text(a, "All controls · hold to drag or tap to edit", 14f, c.ink, Kit.MEDIUM, lines = 2).apply {
                gravity = Gravity.CENTER; minimumHeight = dpi(36f)
            })
        }
        val cols = (available / box.dpi(94f)).coerceIn(2, 5)
        PillActions.items.values.chunked(cols).forEach { group ->
            val line = LinearLayout(a).apply { weightSum = cols.toFloat() }
            group.forEach { item ->
                val selected = item.id in active
                val tile = LinearLayout(a).apply {
                    orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER; minimumHeight = dpi(84f)
                    setPadding(dpi(3f), dpi(8f), dpi(3f), dpi(8f))
                    background = rounded(if (selected) c.raised else c.bg, dp(14f))
                    foreground = rippleRounded(a, c)
                    contentDescription = item.title + if (selected) ", on pill" else ", available"
                    val icon = Kit.icon(a, item.icon, c.ink, 22f)
                    addView(icon, LinearLayout.LayoutParams(dpi(26f), dpi(26f)))
                    addView(Kit.text(a, (if (selected) "✓ " else "") + item.title, 12f, c.ink, lines = 3).apply { gravity = Gravity.CENTER })
                    setOnLongClickListener { start(icon, item.id, false) }
                    setOnClickListener { edit(item.id) }
                }
                line.addView(tile, LinearLayout.LayoutParams(0, -1, 1f).apply { val m = tile.dpi(3f); setMargins(m, m, m, m) })
            }
            box.addView(line)
        }
        return box
    }
}
