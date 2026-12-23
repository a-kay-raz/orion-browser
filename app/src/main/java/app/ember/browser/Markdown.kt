package app.ember.browser

/**
 * Pure-Kotlin, zero-dependency, XSS-safe Markdown-to-HTML renderer for opening `.md` / `.markdown`
 * files and links inline inside OSIRIS (matches Black, White, and Paper themes).
 */
object Markdown {

    private val HEADING = Regex("^(#{1,6})\\s+(.*)$")
    private val FENCE = Regex("^```([^`]*)$")
    private val HR = Regex("^\\s*([-*_])(\\s*\\1){2,}\\s*$")
    private val UL = Regex("^\\s*[-*+]\\s+(.*)$")
    private val TASK = Regex("^\\s*[-*+]\\s+\\[([ xX])]\\s+(.*)$")
    private val OL = Regex("^\\s*\\d+\\.\\s+(.*)$")
    private val TABLE_SEP = Regex("^\\s*\\|?\\s*:?-+:?\\s*(\\|\\s*:?-+:?\\s*)+\\|?\\s*$")

    private val INLINE_CODE = Regex("`([^`]+)`")
    private val IMAGE = Regex("!\\[([^\\]]*)]\\(([^)\\s]+)\\)")
    private val LINK = Regex("\\[([^\\]]+)]\\(([^)\\s]+)\\)")
    private val BOLD_ITALIC = Regex("\\*\\*\\*(.+?)\\*\\*\\*")
    private val BOLD = Regex("\\*\\*(.+?)\\*\\*|__(.+?)__")
    private val ITALIC = Regex("(?<!\\*)\\*([^*]+)\\*(?!\\*)|(?<!_)_([^_]+)_(?!_)")
    private val STRIKE = Regex("~~(.+?)~~")

    fun isMarkdownName(name: String?): Boolean {
        val n = name?.lowercase().orEmpty()
        return n.endsWith(".md") || n.endsWith(".markdown")
    }

    fun isMarkdownMime(mime: String?): Boolean {
        val m = mime?.substringBefore(';')?.trim()?.lowercase().orEmpty()
        return m == "text/markdown" || m == "text/x-markdown"
    }

    fun escapeHtml(s: String): String = buildString(s.length) {
        for (ch in s) {
            when (ch) {
                '&' -> append("&amp;")
                '<' -> append("&lt;")
                '>' -> append("&gt;")
                '"' -> append("&quot;")
                '\'' -> append("&#39;")
                else -> append(ch)
            }
        }
    }

    private fun safeImageUrl(raw: String): String? {
        val u = raw.trim()
        return if (u.startsWith("https://", true) || u.startsWith("http://", true)) u else null
    }

    private fun safeUrl(raw: String): String? {
        val u = raw.trim()
        return if (
            u.startsWith("https://", true) ||
            u.startsWith("http://", true) ||
            u.startsWith("mailto:", true) ||
            u.startsWith("#")
        ) u else null
    }

    /** Convert Markdown source into a safe HTML body fragment. */
    fun toHtmlBody(source: String): String {
        val lines = source.replace("\r\n", "\n").replace('\r', '\n').split('\n')
        val out = StringBuilder()
        val para = ArrayList<String>()
        var i = 0

        fun flushPara() {
            if (para.isEmpty()) return
            out.append("<p>").append(para.joinToString("<br>") { renderInline(it) }).append("</p>\n")
            para.clear()
        }

        while (i < lines.size) {
            val line = lines[i]

            val fence = FENCE.matchEntire(line.trimStart())
            if (fence != null) {
                flushPara()
                val lang = fence.groupValues[1].trim()
                val code = StringBuilder()
                i++
                while (i < lines.size && !lines[i].trimStart().startsWith("```")) {
                    if (code.isNotEmpty()) code.append('\n')
                    code.append(lines[i])
                    i++
                }
                val cls = if (lang.isNotEmpty() && lang.all { it.isLetterOrDigit() || it in "-_+" }) " class=\"lang-${escapeHtml(lang)}\"" else ""
                out.append("<pre><code$cls>").append(escapeHtml(code.toString())).append("</code></pre>\n")
                i++
                continue
            }

            if (line.isBlank()) {
                flushPara()
                i++
                continue
            }

            if (HR.matches(line)) {
                flushPara()
                out.append("<hr>\n")
                i++
                continue
            }

            val h = HEADING.matchEntire(line)
            if (h != null) {
                flushPara()
                val lvl = h.groupValues[1].length
                out.append("<h$lvl>").append(renderInline(h.groupValues[2].trim())).append("</h$lvl>\n")
                i++
                continue
            }

            if (line.trimStart().startsWith(">")) {
                flushPara()
                val bq = ArrayList<String>()
                while (i < lines.size && lines[i].trimStart().startsWith(">")) {
                    bq += lines[i].trimStart().removePrefix(">").removePrefix(" ")
                    i++
                }
                out.append("<blockquote>").append(toHtmlBody(bq.joinToString("\n"))).append("</blockquote>\n")
                continue
            }

            if (line.contains('|') && i + 1 < lines.size && TABLE_SEP.matches(lines[i + 1])) {
                flushPara()
                val headCells = splitTableRow(line)
                out.append("<div class=\"tbl\"><table><thead><tr>")
                headCells.forEach { out.append("<th>").append(renderInline(it)).append("</th>") }
                out.append("</tr></thead><tbody>")
                i += 2
                while (i < lines.size && lines[i].contains('|') && lines[i].isNotBlank()) {
                    out.append("<tr>")
                    val cells = splitTableRow(lines[i])
                    for (c in headCells.indices) {
                        out.append("<td>").append(renderInline(cells.getOrElse(c) { "" })).append("</td>")
                    }
                    out.append("</tr>")
                    i++
                }
                out.append("</tbody></table></div>\n")
                continue
            }

            if (TASK.matches(line) || UL.matches(line)) {
                flushPara()
                out.append("<ul>\n")
                while (i < lines.size) {
                    val tm = TASK.matchEntire(lines[i])
                    val um = UL.matchEntire(lines[i])
                    if (tm != null) {
                        val done = tm.groupValues[1].equals("x", ignoreCase = true)
                        val box = if (done) "<span class=\"chk on\">&#10003;</span>" else "<span class=\"chk\"></span>"
                        out.append("<li class=\"task\">$box ").append(renderInline(tm.groupValues[2])).append("</li>\n")
                        i++
                    } else if (um != null) {
                        out.append("<li>").append(renderInline(um.groupValues[1])).append("</li>\n")
                        i++
                    } else break
                }
                out.append("</ul>\n")
                continue
            }

            if (OL.matches(line)) {
                flushPara()
                out.append("<ol>\n")
                while (i < lines.size) {
                    val om = OL.matchEntire(lines[i]) ?: break
                    out.append("<li>").append(renderInline(om.groupValues[1])).append("</li>\n")
                    i++
                }
                out.append("</ol>\n")
                continue
            }

            para += line
            i++
        }
        flushPara()
        return out.toString()
    }

    private fun splitTableRow(line: String): List<String> =
        line.trim().removePrefix("|").removeSuffix("|").split('|').map { it.trim() }

    private fun renderInline(raw: String): String {
        // Strip NUL so user content can never collide with internal placeholder sentinels.
        val cleaned = raw.replace("\u0000", "")
        // Stash inline code spans as placeholders so formatting chars inside code aren't touched.
        val codes = ArrayList<String>()
        var s = INLINE_CODE.replace(cleaned) { m ->
            val idx = codes.size
            codes += "<code>${escapeHtml(m.groupValues[1])}</code>"
            "\u0000CODE$idx\u0000"
        }
        s = escapeHtml(s)
        // Stash emitted <img>/<a> tags so emphasis passes can't mangle `_`, `*`, or `~~` inside URLs/alt text.
        val tags = ArrayList<String>()
        s = IMAGE.replace(s) { m ->
            val alt = m.groupValues[1]
            val url = safeImageUrl(unescapeMinimal(m.groupValues[2])) ?: return@replace alt
            val idx = tags.size
            tags += "<img alt=\"$alt\" src=\"${escapeHtml(url)}\">"
            "\u0000TAG$idx\u0000"
        }
        s = LINK.replace(s) { m ->
            val label = applyEmphasis(m.groupValues[1])
            val url = safeUrl(unescapeMinimal(m.groupValues[2])) ?: return@replace label
            val idx = tags.size
            tags += "<a href=\"${escapeHtml(url)}\">$label</a>"
            "\u0000TAG$idx\u0000"
        }
        s = applyEmphasis(s)
        tags.forEachIndexed { idx, html -> s = s.replace("\u0000TAG$idx\u0000", html) }
        codes.forEachIndexed { idx, html -> s = s.replace("\u0000CODE$idx\u0000", html) }
        return s
    }

    private fun applyEmphasis(input: String): String {
        var s = BOLD_ITALIC.replace(input, "<strong><em>$1</em></strong>")
        s = BOLD.replace(s) { m -> "<strong>${m.groupValues[1].ifEmpty { m.groupValues[2] }}</strong>" }
        s = ITALIC.replace(s) { m -> "<em>${m.groupValues[1].ifEmpty { m.groupValues[2] }}</em>" }
        return STRIKE.replace(s, "<del>$1</del>")
    }

    private fun unescapeMinimal(s: String) =
        s.replace("&amp;", "&").replace("&lt;", "<").replace("&gt;", ">").replace("&quot;", "\"").replace("&#39;", "'")

    /** Wrap [source] in a full themed HTML document using OSIRIS's local fonts. */
    fun toDocument(
        title: String,
        source: String,
        bgColor: Int,
        inkColor: Int,
        softColor: Int,
        raisedColor: Int,
        accentColor: Int,
    ): String {
        fun hex(c: Int) = String.format("#%06X", c and 0xFFFFFF)
        val bg = hex(bgColor)
        val ink = hex(inkColor)
        val soft = hex(softColor)
        val raised = hex(raisedColor)
        val accent = hex(accentColor)
        val body = toHtmlBody(source)
        return """<!doctype html><html><head><meta charset="utf-8">
<meta name="viewport" content="width=device-width,initial-scale=1">
<meta http-equiv="Content-Security-Policy" content="default-src 'none'; style-src 'unsafe-inline'; font-src file:; img-src https: http:;">
<title>${escapeHtml(title)}</title>
<style>
@font-face{font-family:U;src:url(fonts/Unbounded.ttf)}
@font-face{font-family:I;src:url(fonts/Inter.ttf);font-weight:100 900}
*{box-sizing:border-box}
html,body{margin:0;background:$bg;color:$ink;font-family:I,system-ui,-apple-system,sans-serif;line-height:1.65;-webkit-font-smoothing:antialiased}
main{max-width:740px;margin:0 auto;padding:24px 20px 104px}
h1,h2,h3,h4,h5,h6{font-family:U,I,sans-serif;line-height:1.25;margin:1.5em 0 .55em;letter-spacing:-0.02em}
h1{font-size:1.75em;margin-top:.2em}
h2{font-size:1.35em;padding-bottom:.25em;border-bottom:1px solid $raised}
h3{font-size:1.12em}
p,ul,ol,blockquote,pre,.tbl{margin:.75em 0}
a{color:$accent;text-decoration:none;font-weight:500}
a:active{opacity:.7}
code{font-family:ui-monospace,SFMono-Regular,Menlo,monospace;font-size:.9em;background:$raised;padding:.15em .4em;border-radius:6px}
pre{background:$raised;padding:14px 16px;border-radius:16px;overflow-x:auto;line-height:1.48}
pre code{background:none;padding:0;font-size:.86em}
blockquote{margin-left:0;padding:2px 0 2px 16px;border-left:3px solid $accent;color:$soft}
hr{border:0;border-top:1px solid $raised;margin:1.6em 0}
ul,ol{padding-left:1.4em}
li{margin:.3em 0}
li.task{list-style:none;margin-left:-1.4em;display:flex;gap:8px;align-items:flex-start}
.chk{display:inline-flex;align-items:center;justify-content:center;width:16px;height:16px;min-width:16px;margin-top:4px;border-radius:5px;border:1.5px solid $soft;font-size:11px;line-height:1}
.chk.on{background:$accent;border-color:$accent;color:#fff}
img{max-width:100%;height:auto;border-radius:14px;margin:.4em 0}
.tbl{overflow-x:auto;border-radius:14px;border:1px solid $raised}
table{border-collapse:collapse;width:100%;font-size:.94em}
th,td{padding:10px 12px;text-align:left;border-bottom:1px solid $raised}
th{font-weight:700;background:$raised}
tr:last-child td{border-bottom:0}
</style></head><body><main>$body</main></body></html>"""
    }
}
