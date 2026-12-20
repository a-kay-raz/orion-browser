package app.ember.browser.ext

import android.annotation.SuppressLint
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.view.ViewGroup
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * UserCSS (.user.css) helpers: @preprocessor / @var parsing, @-moz-document unwrapping
 * and URL-rule extraction, USO variable substitution, and offscreen WebView Stylus compilation.
 */
object UserCss {

    @Volatile private var cachedStylusJs: String? = null

    sealed class MozCond {
        data class Domain(val host: String) : MozCond()
        data class UrlPrefix(val prefix: String) : MozCond()
        data class UrlExact(val url: String) : MozCond()
        data class Regexp(val pattern: String) : MozCond()
    }

    data class CssSection(val conditions: List<MozCond>, val css: String)

    fun extractPreprocessor(metaBlock: String): String {
        for (line in metaBlock.lineSequence()) {
            val m = Regex("^\\s*(?://|/\\*|\\*)?\\s*@preprocessor\\s+(\\S+)").find(line) ?: continue
            return m.groupValues[1].trim().lowercase(Locale.US)
        }
        return "default"
    }

    /** Parse `==UserStyle==` `@var` default values (color, select, checkbox, range, text). */
    fun parseVars(metaBlock: String): Map<String, String> {
        val lines = metaBlock.lines()
        val vars = LinkedHashMap<String, String>()
        var i = 0
        while (i < lines.size) {
            val line = lines[i].trim()
            val vm = Regex("^@var\\s+(\\S+)\\s+(\\S+)\\s+([\"'])([\\s\\S]*?)\\3\\s*([\\s\\S]*)$").find(line)
            if (vm != null) {
                val type = vm.groupValues[1].lowercase(Locale.US)
                val name = vm.groupValues[2]
                var rest = vm.groupValues[5].trim()
                when {
                    type == "select" && ("{" in rest) -> {
                        val blockText = if ("}" in rest) {
                            rest.substringAfter("{").substringBeforeLast("}")
                        } else {
                            val blockLines = ArrayList<String>()
                            val afterBrace = rest.substringAfter("{").trim()
                            if (afterBrace.isNotEmpty()) blockLines += afterBrace
                            while (++i < lines.size && !lines[i].trim().startsWith("}")) {
                                blockLines += lines[i]
                            }
                            blockLines.joinToString("\n")
                        }
                        var chosen: String? = null
                        val entryRx = Regex("""(?:(["'])([\s\S]*?)\1|([A-Za-z0-9_.*:-]+))\s*:\s*(?:(["'])([\s\S]*?)\4|([^,\n}]+))""")
                        for (sm in entryRx.findAll(blockText)) {
                            val label = sm.groupValues[2].ifEmpty { sm.groupValues[3] }
                            val valClean = (sm.groupValues[5].ifEmpty { sm.groupValues[6] }).trim().trim('\'', '"').trim()
                            if (chosen == null || '*' in label) {
                                chosen = valClean
                                if ('*' in label) break
                            }
                        }
                        if (chosen != null) vars[name] = chosen
                    }
                    type == "range" && rest.startsWith("[") -> {
                        val rm = Regex("\\[\\s*([^,\\]]+)").find(rest)
                        val unitM = Regex(",\\s*([\"'])([^\"']*)\\1\\s*]$").find(rest)
                        if (rm != null) {
                            vars[name] = rm.groupValues[1].trim() + (unitM?.groupValues?.get(2) ?: "")
                        }
                    }
                    type == "checkbox" -> {
                        vars[name] = if (rest == "1" || rest.equals("true", ignoreCase = true)) "1" else "0"
                    }
                    type == "text" -> {
                        vars[name] = unquoteCssString(rest)
                    }
                    else -> if (rest.isNotEmpty()) vars[name] = rest
                }
            }
            i++
        }
        return vars
    }

    fun stripHeaderComment(raw: String): String {
        val m = Regex("/\\*(?:(?!\\*/)[\\s\\S])*?==UserStyle==[\\s\\S]*?==/UserStyle==[\\s\\S]*?\\*/").find(raw)
        return if (m != null) raw.removeRange(m.range) else raw
    }

    fun substituteUsoVars(css: String, vars: Map<String, String>): String {
        if (vars.isEmpty() || "/*[[" !in css) return css
        return Regex("/\\*\\[\\[([A-Za-z0-9_.-]+)]]\\*/").replace(css) { m ->
            vars[m.groupValues[1]] ?: m.value
        }
    }

    fun stylusPreamble(vars: Map<String, String>): String = buildString {
        for ((k, v) in vars) {
            if (!Regex("^[A-Za-z_][A-Za-z0-9_-]*$").matches(k)) continue
            val lv = v.lowercase(Locale.US)
            val isLiteral = v.startsWith("#") ||
                Regex("^-?\\d+(?:\\.\\d+)?(?:%|px|rem|em|vh|vw|deg|s|ms)?$").matches(v) ||
                lv in setOf("true", "false", "transparent", "inherit", "initial", "unset", "none", "auto", "currentcolor") ||
                Regex("^(?:rgba?|hsla?|hwb|lab|lch|oklab|oklch|color-mix|var|calc)\\([^;{}]*\\)$", RegexOption.IGNORE_CASE).matches(v)
            val rhs = if (isLiteral) v else ExtMeta.jsonQuote(v)
            append(k).append(" = ").append(rhs).append('\n')
        }
    }

    /** Extract `@match` / `@include` rules from all `@-moz-document` headers in CSS or compiled output. */
    fun extractMozDocRules(css: String): Pair<List<String>, List<String>> {
        val matches = LinkedHashSet<String>()
        val includes = LinkedHashSet<String>()
        for (sec in splitMozDocumentSections(css)) {
            for (cond in sec.conditions) {
                when (cond) {
                    is MozCond.Domain -> matches += "*://*.${cond.host}/*"
                    is MozCond.UrlPrefix -> matches += "${cond.prefix}*"
                    is MozCond.UrlExact -> matches += cond.url
                    is MozCond.Regexp -> includes += "/${cond.pattern}/"
                }
            }
        }
        return matches.toList() to includes.toList()
    }

    /**
     * Split CSS cleanly into unconditional top-level chunks and `@-moz-document (...) { ... }` blocks,
     * tracking balanced `{}` braces while skipping CSS strings and comments.
     */
    fun splitMozDocumentSections(css: String): List<CssSection> {
        val out = ArrayList<CssSection>()
        val plain = StringBuilder()
        val n = css.length
        var i = 0
        var depth = 0

        fun flushPlain() {
            val s = plain.toString().trim()
            if (s.isNotEmpty()) out += CssSection(emptyList(), s)
            plain.setLength(0)
        }

        while (i < n) {
            val ch = css[i]
            if (ch == '/' && i + 1 < n && css[i + 1] == '*') {
                val end = css.indexOf("*/", i + 2).let { if (it < 0) n else it + 2 }
                plain.append(css, i, end)
                i = end
                continue
            }
            if (ch == '\'' || ch == '"') {
                val end = scanQuoted(css, i)
                plain.append(css, i, end)
                i = end
                continue
            }
            if (depth == 0 && ch == '@' && css.regionMatches(i, "@-moz-document", 0, 14, ignoreCase = true)) {
                val condStart = i + 14
                val bracePos = findTopLevelBrace(css, condStart)
                if (bracePos > condStart) {
                    flushPlain()
                    val condStr = css.substring(condStart, bracePos)
                    val conds = parseMozConditions(condStr)
                    val bodyStart = bracePos + 1
                    val bodyEnd = findMatchingBrace(css, bracePos)
                    val inner = css.substring(bodyStart, bodyEnd).trim()
                    if (inner.isNotEmpty()) {
                        out += CssSection(conds, inner)
                    }
                    i = if (bodyEnd < n) bodyEnd + 1 else n
                    continue
                }
            }
            if (ch == '{') depth++
            else if (ch == '}' && depth > 0) depth--
            plain.append(ch)
            i++
        }
        flushPlain()
        return out
    }

    /** Turn CSS (with any `@-moz-document` blocks unwrapped) into JS calling `GM_addStyle(...)`, reactive on SPA routes. */
    fun buildStyleJs(compiledOrPlainCss: String): String {
        val sections = splitMozDocumentSections(compiledOrPlainCss)
        if (sections.isEmpty()) return ""
        val condIndices = sections.indices.filter { sections[it].conditions.isNotEmpty() }
        if (condIndices.isEmpty()) {
            return sections.joinToString("\n") { "GM_addStyle(${ExtMeta.jsonQuote(it.css)});" }
        }
        val sb = StringBuilder(compiledOrPlainCss.length + 768)
        sb.append("(function(){\n")
        for (i in sections.indices) {
            if (sections[i].conditions.isEmpty()) {
                sb.append("GM_addStyle(").append(ExtMeta.jsonQuote(sections[i].css)).append(");\n")
            }
        }
        sb.append("var _el={},_lu='';\n")
        sb.append("function _apply(rawU){\n")
        sb.append("  var _u=(typeof rawU==='string'&&rawU)?rawU:window.location.href,_h='';\n")
        sb.append("  try{_h=new URL(_u).hostname}catch(e){_h=window.location.hostname}\n")
        sb.append("  if(_u===_lu)return;_lu=_u;\n")
        for (i in condIndices) {
            val expr = sections[i].conditions.joinToString("||") { condToJs(it) }
            sb.append("  var _m").append(i).append("=(").append(expr).append(");\n")
            sb.append("  if(_m").append(i).append("&&!_el[").append(i).append("]){_el[").append(i).append("]=GM_addStyle(")
                .append(ExtMeta.jsonQuote(sections[i].css)).append(");}\n")
            sb.append("  else if(!_m").append(i).append("&&_el[").append(i).append("]){try{_el[")
                .append(i).append("].remove()}catch(_){}delete _el[").append(i).append("];}\n")
        }
        sb.append("}\n")
        sb.append("_apply();\n")
        sb.append("""
            function _sched(u){if(typeof u==='string'&&u){_apply(u)}else{setTimeout(function(){_apply()},0)}}
            window.addEventListener('popstate',function(){_sched()});
            window.addEventListener('hashchange',function(){_sched()});
            window.addEventListener('__osiris_spa',function(ev){_sched(ev&&ev.detail)});
            try{if(window.navigation&&window.navigation.addEventListener){window.navigation.addEventListener('navigate',function(ev){if(ev&&ev.destination&&ev.destination.url)_sched(ev.destination.url)});window.navigation.addEventListener('navigatesuccess',function(){_sched()})}}catch(_){}
            try{var _op=history.pushState,_or=history.replaceState;if(typeof _op==='function')history.pushState=function(){var r=_op.apply(this,arguments);_sched();return r};if(typeof _or==='function')history.replaceState=function(){var r=_or.apply(this,arguments);_sched();return r}}catch(_){}
            try{if(typeof MutationObserver!=='undefined'){var _hmo=new MutationObserver(function(){_sched()});var _ah=function(){try{if(document.head)_hmo.observe(document.head,{childList:true})}catch(_){}};if(document.head)_ah();else document.addEventListener('DOMContentLoaded',_ah,{once:true})}}catch(_){}
            try{if(window===window.top){setInterval(function(){if(window.location.href!==_lu)_apply()},1000)}}catch(_){}
        """.trimIndent())
        sb.append("\n})();")
        return sb.toString()
    }

    /**
     * Compile `@preprocessor stylus` UserCSS into pure CSS using Android WebView's V8 + `stylus-renderer.min.js`.
     * Safe to invoke from any background thread; hops to the main looper to drive an ephemeral WebView.
     */
    @SuppressLint("SetJavaScriptEnabled")
    fun compileStylusBlocking(ctx: Context, rawUserCss: String): String {
        check(Looper.myLooper() != Looper.getMainLooper()) { "compileStylusBlocking must not run on main thread" }
        val metaBlock = Regex("==UserStyle==([\\s\\S]*?)==/UserStyle==").find(rawUserCss)?.groupValues?.get(1).orEmpty()
        val vars = parseVars(metaBlock)
        val input = stylusPreamble(vars) + "\n" + stripHeaderComment(rawUserCss)
        val rendererJs = cachedStylusJs ?: ctx.assets.open("ext/stylus-renderer.min.js").bufferedReader().use { it.readText() }.also { cachedStylusJs = it }

        val latch = CountDownLatch(1)
        val resultRef = AtomicReference<Result<String>>(null)
        val webViewRef = AtomicReference<WebView?>(null)
        val dispatched = AtomicBoolean(false)
        val cancelled = AtomicBoolean(false)
        val main = Handler(Looper.getMainLooper())
        try {
            main.post {
                if (cancelled.get()) return@post
                try {
                    val wv = WebView(ctx.applicationContext).apply {
                        settings.javaScriptEnabled = true
                        settings.allowFileAccess = false
                        settings.allowContentAccess = false
                    }
                    if (!webViewRef.compareAndSet(null, wv) || cancelled.get()) {
                        webViewRef.compareAndSet(wv, null)
                        runCatching { wv.destroy() }
                        return@post
                    }
                    val html = "<!doctype html><html><head><meta charset='utf-8'></head><body></body></html>"
                    wv.webViewClient = object : WebViewClient() {
                        override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse =
                            WebResourceResponse("text/plain", "utf-8", 403, "Forbidden", emptyMap(), ByteArrayInputStream(ByteArray(0)))

                        override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
                            resultRef.compareAndSet(null, Result.failure(IllegalStateException("Stylus renderer crashed")))
                            webViewRef.compareAndSet(view, null)
                            (view.parent as? ViewGroup)?.removeView(view)
                            runCatching { view.destroy() }
                            latch.countDown()
                            return true
                        }

                        override fun onPageFinished(view: WebView, url: String) {
                            if (!dispatched.compareAndSet(false, true)) return
                            val js = """
                                (function(){
                                  try{
                                    $rendererJs
                                    var r=new StylusRenderer(${ExtMeta.jsonQuote(input)});
                                    return JSON.stringify({ok:true,css:r.render()});
                                  }catch(e){
                                    return JSON.stringify({ok:false,err:String((e&&e.message)||e)});
                                  }
                                })();
                            """.trimIndent()
                            view.evaluateJavascript(js) { raw ->
                                try {
                                    val unwrapped = unwrapEvalJson(raw)
                                    val o = JSONObject(unwrapped)
                                    if (o.optBoolean("ok")) {
                                        resultRef.compareAndSet(null, Result.success(o.getString("css")))
                                    } else {
                                        resultRef.compareAndSet(null, Result.failure(IllegalStateException("Stylus error: ${o.optString("err")}")))
                                    }
                                } catch (t: Throwable) {
                                    resultRef.compareAndSet(null, Result.failure(t))
                                } finally {
                                    latch.countDown()
                                }
                            }
                        }
                    }
                    wv.loadDataWithBaseURL("https://stylus.local/", html, "text/html", "utf-8", null)
                } catch (t: Throwable) {
                    resultRef.compareAndSet(null, Result.failure(t))
                    latch.countDown()
                }
            }
            if (!latch.await(12, TimeUnit.SECONDS)) {
                throw IllegalStateException("Stylus compilation timed out")
            }
            return resultRef.get()?.getOrThrow() ?: throw IllegalStateException("Stylus compilation failed")
        } finally {
            cancelled.set(true)
            main.post {
                webViewRef.getAndSet(null)?.let { wv ->
                    runCatching {
                        (wv.parent as? ViewGroup)?.removeView(wv)
                        wv.stopLoading()
                        wv.destroy()
                    }
                }
            }
        }
    }

    private fun unwrapEvalJson(raw: String?): String {
        val s = raw?.trim() ?: return "{}"
        return if (s.startsWith("\"")) org.json.JSONArray("[$s]").getString(0) else s
    }

    private fun condToJs(c: MozCond): String = when (c) {
        is MozCond.Domain -> {
            val hq = ExtMeta.jsonQuote(c.host.lowercase(Locale.US))
            val dhq = ExtMeta.jsonQuote("." + c.host.lowercase(Locale.US))
            "(_h===$hq||_h.endsWith($dhq))"
        }
        is MozCond.UrlPrefix -> "(_u.indexOf(${ExtMeta.jsonQuote(c.prefix)})===0)"
        is MozCond.UrlExact -> "(_u===${ExtMeta.jsonQuote(c.url)})"
        is MozCond.Regexp -> "(function(){try{return new RegExp(${ExtMeta.jsonQuote(c.pattern)}).test(_u)}catch(e){return false}})()"
    }

    private fun parseMozConditions(header: String): List<MozCond> {
        val list = ArrayList<MozCond>()
        val n = header.length
        var i = 0
        while (i < n) {
            while (i < n && (header[i].isWhitespace() || header[i] == ',')) i++
            if (i >= n) break
            val open = header.indexOf('(', i)
            if (open < 0) break
            val fn = header.substring(i, open).trim().lowercase(Locale.US)
            val close = findClosingParen(header, open)
            val rawArg = header.substring(open + 1, close).trim()
            val arg = unquoteCssString(rawArg)
            if (arg.isNotEmpty()) {
                when (fn) {
                    "domain" -> list += MozCond.Domain(arg)
                    "url-prefix" -> list += MozCond.UrlPrefix(arg)
                    "url" -> list += MozCond.UrlExact(arg)
                    "regexp" -> list += MozCond.Regexp(arg)
                }
            }
            i = if (close < n) close + 1 else n
        }
        return list
    }

    private fun unquoteCssString(raw: String): String {
        val t = raw.trim()
        if (t.length >= 2 && ((t.first() == '\'' && t.last() == '\'') || (t.first() == '"' && t.last() == '"'))) {
            val inner = t.substring(1, t.length - 1)
            val sb = StringBuilder(inner.length)
            var i = 0
            while (i < inner.length) {
                val c = inner[i]
                if (c == '\\' && i + 1 < inner.length && (inner[i + 1] == '\\' || inner[i + 1] == '\'' || inner[i + 1] == '"')) {
                    sb.append(inner[i + 1])
                    i += 2
                } else {
                    sb.append(c)
                    i++
                }
            }
            return sb.toString()
        }
        return t
    }

    private fun scanQuoted(s: String, start: Int): Int {
        val q = s[start]
        var i = start + 1
        while (i < s.length) {
            val c = s[i]
            if (c == '\\') { i += 2; continue }
            if (c == q) return i + 1
            i++
        }
        return s.length
    }

    private fun findClosingParen(s: String, open: Int): Int {
        var i = open + 1
        var depth = 1
        while (i < s.length) {
            val c = s[i]
            if (c == '\'' || c == '"') { i = scanQuoted(s, i); continue }
            if (c == '(') depth++
            else if (c == ')') {
                depth--
                if (depth == 0) return i
            }
            i++
        }
        return s.length
    }

    private fun findTopLevelBrace(s: String, from: Int): Int {
        var i = from
        while (i < s.length) {
            val c = s[i]
            if (c == '\'' || c == '"') { i = scanQuoted(s, i); continue }
            if (c == '/' && i + 1 < s.length && s[i + 1] == '*') {
                i = s.indexOf("*/", i + 2).let { if (it < 0) s.length else it + 2 }
                continue
            }
            if (c == '{') return i
            i++
        }
        return -1
    }

    private fun findMatchingBrace(s: String, open: Int): Int {
        var depth = 1
        var i = open + 1
        while (i < s.length) {
            val c = s[i]
            if (c == '\'' || c == '"') { i = scanQuoted(s, i); continue }
            if (c == '/' && i + 1 < s.length && s[i + 1] == '*') {
                i = s.indexOf("*/", i + 2).let { if (it < 0) s.length else it + 2 }
                continue
            }
            if (c == '{') depth++
            else if (c == '}') {
                depth--
                if (depth == 0) return i
            }
            i++
        }
        return s.length
    }
}
