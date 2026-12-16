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
                on() && !adguardOnly(line) -> out.append(line).append('\n')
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

    // AdGuard-only modifiers ($app=, $network, $replace=, $cookie=, $stealth, $header=,
    // $dnsrewrite=) target other Android apps / AdGuard's own engine. adblock-rust does not
    // know them; a rule it keeps without the modifier becomes a plain block — AdGuard Mobile's
    // `||youtube.com^$app=com.apkpure.aegon` then blocks every YouTube subresource and the
    // video never plays. Drop such network rules whole; cosmetic rules are untouched.
    // Only the modifier section counts: a ",app=" inside the pattern (a path, a regex) is
    // not a modifier and must not drop the rule.
    private val ADGUARD_ONLY =
        Regex("""(?:^|,)(app|network|replace|cookie|stealth|header|dnsrewrite|extension)(=|,|$)""")

    fun adguardOnly(line: String): Boolean {
        // comments and cosmetic/HTML rules (##, #@#, #?#, #$#, #%#, #$?#, $$) are untouched
        if (line.startsWith("!") || "##" in line || "#@#" in line || "#?#" in line ||
            "#\$#" in line || "#%#" in line || "#\$?#" in line || "\$\$" in line) return false
        val rule = line.removePrefix("@@")
        val mods = if (rule.startsWith("/")) {
            // regex rule /pattern/$options: options follow the closing unescaped slash
            var i = 1
            while (i < rule.length && !(rule[i] == '/' && rule[i - 1] != '\\')) i++
            if (i + 1 >= rule.length || rule[i + 1] != '\$') return false
            rule.substring(i + 2)
        } else {
            val dollar = rule.indexOf('\$')
            if (dollar < 0) return false
            rule.substring(dollar + 1)
        }
        return ADGUARD_ONLY.containsMatchIn(mods)
    }
}
