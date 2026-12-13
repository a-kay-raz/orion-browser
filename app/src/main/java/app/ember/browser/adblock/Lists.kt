package app.ember.browser.adblock

/** Filter-list text handling that needs no Android (unit-tested). */
object Lists {
    /** What Orion is, in uBO's `!#if` terms: Chromium on a phone, without Firefox-only abilities. */
    val ENV = setOf("env_chromium", "env_mobile")

    /**
     * Applies uBO's `!#if` / `!#else` / `!#endif` and `!#include` the way uBO on mobile Chromium
     * does. adblock-rust skips the directive lines but keeps every rule inside them, so without this
     * Orion would use rules meant for Safari, Firefox or uBO Lite, which break sites.
     */
    fun preprocess(text: String, depth: Int = 0, include: (String) -> String?): String {
        val out = StringBuilder(text.length)
        val stack = ArrayList<Boolean>() // whether each open block is active
        fun on() = stack.all { it }
        for (line in text.lineSequence()) {
            when {
                line.startsWith("!#if ") -> stack += evalCond(line.substring(5))
                line.startsWith("!#else") -> { if (stack.isNotEmpty()) stack[stack.lastIndex] = !stack.last() }
                line.startsWith("!#endif") -> { if (stack.isNotEmpty()) stack.removeAt(stack.lastIndex) }
                line.startsWith("!#include ") -> if (on() && depth < 3) {
                    val name = line.substring(10).trim()
                    include(name)?.let { out.append(preprocess(it, depth + 1, include)).append('\n') }
                }
                on() -> out.append(line).append('\n')
            }
        }
        return out.toString()
    }

    /** `!#if` expression: names, `!`, `&&`, `||`, parentheses. Unknown names are false, as in uBO. */
    fun evalCond(expr: String): Boolean {
        val t = Regex("!|&&|\\|\\||\\(|\\)|[A-Za-z_0-9]+").findAll(expr).map { it.value }.toList()
        var i = 0
        fun or(): Boolean {
            fun unary(): Boolean = when (val tok = t.getOrNull(i++)) {
                "!" -> !unary()
                "(" -> or().also { if (t.getOrNull(i) == ")") i++ }
                null -> false
                else -> tok in ENV
            }
            fun and(): Boolean { var v = unary(); while (t.getOrNull(i) == "&&") { i++; v = unary() && v }; return v }
            var v = and(); while (t.getOrNull(i) == "||") { i++; v = and() || v }; return v
        }
        return or()
    }
}
