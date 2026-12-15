package app.ember.browser

import android.app.Activity
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Build
import android.provider.Settings
import android.view.autofill.AutofillManager
import app.ember.browser.ui.Sheet

/**
 * Passwords come from the phone's password manager (Google, Samsung Pass, Bitwarden, 1Password…)
 * through Android's autofill, which WebView supports: it offers saved logins on sign-in boxes
 * and asks to save new ones. Orion keeps no passwords of its own.
 */
object Passwords {

    /** The password manager's package, or null when autofill is off. */
    private fun providerPackage(c: Context): String? {
        if (Build.VERSION.SDK_INT < 26) return null
        val am = c.getSystemService(AutofillManager::class.java) ?: return null
        if (!am.isEnabled) return null
        val comp = Settings.Secure.getString(c.contentResolver, "autofill_service") ?: return null
        return ComponentName.unflattenFromString(comp)?.packageName
    }

    /** The password manager's name ("Google", "Samsung Pass"…), or null when none is on. */
    fun providerName(c: Context): String? = providerPackage(c)?.let { pkg ->
        if (pkg == "com.google.android.gms") "Google"
        else runCatching { c.packageManager.getApplicationLabel(c.packageManager.getApplicationInfo(pkg, 0)).toString() }.getOrDefault(pkg)
            .removePrefix("Autofill with ").removePrefix("Autofill service").trim().ifEmpty { pkg }  // Samsung: "Autofill with Samsung Pass"
    }

    /** Where to pick the password manager: Android 14's "Passwords, passkeys & accounts", else autofill settings. */
    private fun chooseIntent(): Intent =
        if (Build.VERSION.SDK_INT >= 34) Intent("android.settings.CREDENTIAL_PROVIDER")
        else Intent(Settings.ACTION_SETTINGS)

    fun sheet(a: Activity) {
        val name = providerName(a)
        val s = Sheet(a, "Passwords",
            if (name != null) "$name fills in and saves your passwords in OSIRIS"
            else "Turn on a password manager to fill in and save passwords in OSIRIS")
        val pkg = providerPackage(a)
        val launch = pkg?.let { a.packageManager.getLaunchIntentForPackage(it) }
        when {
            pkg == "com.google.android.gms" ->
                s.option("Open Google Password Manager", "See and edit saved passwords", R.drawable.ic_key) {
                    runCatching { a.startActivity(Intent(Intent.ACTION_VIEW, android.net.Uri.parse("https://passwords.google.com"))
                        .setPackage(a.packageName)) }
                }
            launch != null -> s.option("Open $name", "See and edit saved passwords", R.drawable.ic_key) { runCatching { a.startActivity(launch) } }
        }
        s.option(if (name != null) "Change password manager" else "Choose a password manager", "Android settings", R.drawable.ic_settings) {
            runCatching { a.startActivity(chooseIntent()) }.onFailure { runCatching { a.startActivity(Intent(Settings.ACTION_SETTINGS)) } }
        }
        s.show()
    }
}
