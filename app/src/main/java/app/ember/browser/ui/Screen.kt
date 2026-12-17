package app.ember.browser.ui

import android.app.Activity
import android.content.ContextWrapper
import android.content.Intent
import android.view.View

/** What a screen needs from the browser it lives in. */
interface ScreenHost {
    /** Close the screen's tab. */
    fun screenClose(s: Screen)
    /** Open a page (the screen's tab turns into that page). */
    fun screenOpen(s: Screen, url: String)
    /** startActivityForResult on the screen's behalf; the result comes back to [Screen.onActivityResult]. */
    fun screenForResult(s: Screen, i: Intent, req: Int)
    /** Colours / pill style changed: the browser rebuilds itself. */
    fun screenThemeChanged()
    /** Glass clarity only: surfaces repaint in place, no rebuild. */
    fun screenClarityChanged()
}

/**
 * Orion's own pages (Settings, History, Bookmarks, Downloads) live in tabs like websites do: each
 * is a Screen whose [root] view the browser shows where a WebView would be. Screens are written
 * like small Activities (this is a Context; setContentView / finish / startActivityForResult work).
 */
abstract class Screen(val act: Activity, val host: ScreenHost) : ContextWrapper(act) {
    lateinit var root: View; private set
    protected fun setContentView(v: View) { root = v }
    protected val window get() = act.window
    protected fun finish() = host.screenClose(this)
    protected fun openUrl(url: String) = host.screenOpen(this, url)
    @Suppress("UNUSED_PARAMETER")
    protected fun startActivityForResult(i: Intent, req: Int) = host.screenForResult(this, i, req)
    protected fun runOnUiThread(r: Runnable) = act.runOnUiThread(r)
    protected fun runOnUiThread(f: () -> Unit) = act.runOnUiThread(f)

    /** Build the screen (call once, before [root] is used). */
    abstract fun create()
    /** The screen's tab came to the front / went away. */
    open fun onShow() {}
    open fun onHide() {}
    open fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {}

    companion object {
        /** Room left at the bottom for the pill floating over every tab. */
        const val PILL_ROOM = 64f
    }
}
