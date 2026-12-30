package app.ember.browser.ui

internal object NavigationLayout {
    // Reserve both bracket slots and an 8dp outer gutter on each side, even on narrow windows.
    fun dockWidth(windowDp: Float, mediaDp: Float) = ((windowDp - 40f).coerceAtMost(400f) - mediaDp).coerceAtLeast(0f)
    fun clearance(easy: Boolean, height: Int = 42, gap: Int = 6) = if (easy) height + gap + 6 else 60

    fun buttons(csv: String, available: Set<String>): List<String> {
        val unique = csv.split(',').distinct().filter { it in available }
        return unique.take(MAX_BUTTONS)
    }
    const val MAX_BUTTONS = 5
    fun compactWidth(count: Int) = 280f + 32f * (count - 3).coerceIn(0, 2)
    fun slot(count: Int) = 48f - 4f * (count - 3).coerceIn(0, 2)
    fun drop(ids: List<String>, id: String, target: String?): List<String>? {
        if (id == target) return ids
        val result = ids.toMutableList()
        val old = result.indexOf(id)
        val index = result.indexOf(target)
        if (old >= 0) result.removeAt(old)
        else if (result.size >= MAX_BUTTONS) {
            if (index < 0) return null
            result.removeAt(index)
        }
        result.add(if (index < 0) result.size else index.coerceAtMost(result.size), id)
        return result
    }
    fun direction(dx: Float, dy: Float, distance: Int, saveDown: Boolean = false): String? = when {
        saveDown && dy >= (distance / 2f).coerceIn(16f, 32f) && dy > kotlin.math.abs(dx) * 1.5f -> "down"
        kotlin.math.abs(dx) >= distance && kotlin.math.abs(dx) > kotlin.math.abs(dy) * 1.5f -> if (dx < 0) "left" else "right"
        kotlin.math.abs(dy) >= distance && kotlin.math.abs(dy) > kotlin.math.abs(dx) * 1.5f -> if (dy < 0) "up" else "down"
        else -> null
    }
    enum class Swipe { TABS, HISTORY, OFF }
    enum class Action { NEXT, PREVIOUS, BACK, FORWARD, WALLET }
    fun gesture(dx: Float, dy: Float, swipe: Swipe, up: Boolean, threshold: Int): Action? = when {
        up && -dy >= threshold && -dy > kotlin.math.abs(dx) * 1.5f -> Action.WALLET
        kotlin.math.abs(dx) < threshold || kotlin.math.abs(dx) <= kotlin.math.abs(dy) * 1.5f -> null
        swipe == Swipe.TABS -> if (dx < 0) Action.NEXT else Action.PREVIOUS
        swipe == Swipe.HISTORY -> if (dx < 0) Action.FORWARD else Action.BACK
        else -> null
    }
    fun addressLabel(host: String?, fallback: CharSequence): CharSequence =
        host?.removePrefix("www.")?.takeIf { it.isNotBlank() } ?: fallback
}
