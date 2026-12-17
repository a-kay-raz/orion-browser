package app.ember.browser

import android.app.Application
import android.content.Context
import android.content.res.Configuration
import app.ember.browser.adblock.Adblock
import app.ember.browser.data.Db
import app.ember.browser.data.Prefs
import app.ember.browser.ui.Palette

class EmberApp : Application() {
    override fun onCreate() {
        super.onCreate()
        app.ember.browser.ui.Kit.loadFonts(this)
        Prefs.init(this)
        Db.init(this)
        app.ember.browser.ext.Extensions.init(this)
        Adblock.init(this)
        applyTheme(this)
    }

    companion object {
        /** False until the browser screen is first created in this process (see BrowserActivity.onCreate). */
        var browserCreated = false

        /** Load island colours from settings (+ system dark mode for "Follow system"). */
        fun applyTheme(c: Context) {
            Palette.load(Prefs.theme)
        }
    }
}
