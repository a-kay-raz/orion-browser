package app.ember.browser

import android.content.Context
import java.security.SecureRandom

/**
 * The scripts Orion runs in every page, and the names of its JavaScript bridges.
 *
 * Bridge objects added with addJavascriptInterface are visible to every script in every frame.
 * With fixed names, any site (or ad iframe) could detect Orion, or call the bridges: fake
 * "now playing" in the island, pop download prompts. So:
 *  - each bridge gets a random name, new every time the app starts;
 *  - one document-start script runs before the page's own scripts, keeps the bridges in a
 *    closure and deletes them from `window`. The page never sees them.
 * The home bridge keeps its fixed name on Orion's own home page (it only answers there).
 * Only the download bridge stays on `window` (under its random name), because the blob download
 * script is injected later with evaluateJavascript; `Bridge.begin` requires a one-time token
 * minted per user-approved download.
 */
object PageScripts {
    private val rnd = SecureRandom()
    private fun name(): String {
        val b = ByteArray(8).also { rnd.nextBytes(it) }
        return "_" + b.joinToString("") { "%02x".format(it) }
    }

    val AB = name()
    val MEDIA = name()
    val SCROLL = name()
    val FOCUS = name()
    /** Fixed name: home.html is ours and reads it directly; removed from every other page. */
    const val HOME = "__emberHome"
    val DL = name()
    /** Hidden window property holding the play/pause function (see media.js). */
    val TOGGLE = name()
    /** Hidden window property holding the dark-pages on/off function (see amoled.js). */
    val AMOLED = name()
    private val RAN = name()

    /** Runs at document start in every frame. */
    lateinit var main: String
        private set

    fun load(c: Context) {
        if (::main.isInitialized) return
        fun asset(n: String) = c.assets.open(n).bufferedReader().use { it.readText() }
        paper = asset("paper.js")
        amoledTemplate = asset("amoled.js")
        main = """(function(){var w=window;if(w['$RAN'])return;try{Object.defineProperty(w,'$RAN',{value:1})}catch(e){}
var __emberAb=w['$AB'],__emberMedia=w['$MEDIA'],__emberScroll=w['$SCROLL'],__emberFocus=w['$FOCUS'],__emberToggleKey='$TOGGLE';
try{delete w['$AB'];delete w['$MEDIA'];delete w['$SCROLL'];delete w['$FOCUS'];
if(location.href.split(/[?#]/)[0]!=='file:///android_asset/home.html')delete w['$HOME']}catch(e){}
// Names pages give downloads (<a download="…">), also for links that are never in the page (FileSaver.js).
try{var dn=Object.create(null);Object.defineProperty(w,'${DL}n',{value:function(u){return dn[u]||''}});
var note=function(a){if(a&&a.download&&a.href)dn[a.href]=a.download};var A=HTMLAnchorElement.prototype,ac=A.click,ad=EventTarget.prototype.dispatchEvent;
A.click=function(){note(this);return ac.apply(this,arguments)};A.dispatchEvent=function(e){if(e&&e.type==='click')note(this);return ad.apply(this,arguments)};
document.addEventListener('click',function(e){note(e.target&&e.target.closest&&e.target.closest('a[download]'))},true)}catch(e){}
try{
${asset("cosmetic.js")}
}catch(e){}
try{
${asset("media.js")}
}catch(e){}
try{
${asset("scroll.js")}
}catch(e){}
try{
${asset("focus.js")}
}catch(e){}
})();"""
    }

    const val TOGGLE_MEDIA_JS_FMT = "window['%s']&&window['%s']()"
    /** Websites in the Paper theme: cream paper, black ink (assets/paper.js). */
    lateinit var paper: String; private set

    private lateinit var amoledTemplate: String

    /**
     * Dark pages: pure black AMOLED webpages (assets/amoled.js), applied at once if [on].
     * When off, the registered document-start script is a no-op: flipping the toggle on
     * re-registers the full script and runs it on the showing page (applyDarkPages), and
     * flipping off removes it through the window toggle. The full script at document
     * start is only needed while on, to paint black before first paint (no flash).
     */
    fun amoled(on: Boolean): String =
        if (!on) ";"
        else amoledTemplate.replace("__AMOLED_NAME__", AMOLED).replace("__AMOLED_ON__", "true")

    fun toggleMediaJs() = TOGGLE_MEDIA_JS_FMT.format(TOGGLE, TOGGLE)
}
