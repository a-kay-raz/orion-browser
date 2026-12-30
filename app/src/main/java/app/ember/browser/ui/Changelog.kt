package app.ember.browser.ui

import android.app.Activity
import android.content.Intent
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import app.ember.browser.R

/**
 * Rich "What's new" changelog sheet shown once after an app update and reachable anytime by
 * tapping the version label at the bottom of Settings.
 */
object Changelog {
    private data class Entry(val icon: Int, val title: String, val desc: String)
    private data class Section(val label: String, val entries: List<Entry>)

    private const val SINCE = "v1.1.1"

    private val sections = listOf(
        Section(
            "WHAT’S NEW",
            listOf(
                Entry(
                    R.drawable.ic_palette,
                    "Choose up to five buttons",
                    "Drag buttons onto the pill, move them left or right, or drag them back to remove them. Even the menu is optional. Type >pill in the address bar to get back to the editor.",
                ),
                Entry(
                    R.drawable.ic_download,
                    "More reliable downloads",
                    "ORION handles invoices and other files created by websites more reliably. On Android 10 or newer, it can also retry some failed downloads from GitHub and Flipkart, as well as PDFs.",
                ),
            ),
        ),
        Section(
            "EVERYDAY BROWSING",
            listOf(
                Entry(
                    R.drawable.ic_bookmark,
                    "Swipe down to save",
                    "A short swipe down on the pill saves the page for later. You can change what each gesture does or turn it off.",
                ),
                Entry(
                    R.drawable.ic_sparkles,
                    "More room to read",
                    "By default, the pill shows the page title and shrinks as you scroll down. Scroll up to bring it back. Prefer the website address? Turn off Show title instead of domain under Appearance.",
                ),
                Entry(
                    R.drawable.ic_tabs,
                    "Pick your Wallet shortcuts",
                    "Choose up to three shortcuts for the tab switcher, such as Bookmarks, History or Downloads.",
                ),
                Entry(
                    R.drawable.ic_phone,
                    "Client Hints, PiP & viewport fixes",
                    "Stripped WebView from spoofed Sec-CH-UA brands, fixed half-cropped PiP framing, kept wide viewport enabled for mobile presets when Desktop site is off, prevented paused tabs from stealing active media notifications, and stripped tracking params on inline Copy.",
                ),
                Entry(
                    R.drawable.ic_lift_up,
                    "Lift page above pill toggle",
                    "Added a global Lift page above pill switch in Settings that applies live while still respecting the pill position you set in the menu.",
                ),
                Entry(
                    R.drawable.ic_phone,
                    "Sticky desktop mode & live Dark pages",
                    "Independent User Client vs. desktop viewport, canonical siteKey across subdomains (isolating *.vercel.app etc.), desktop mode inherited on new windows, and live Dark pages toggling.",
                ),
            ),
        ),
        Section(
            "SECURITY & STABILITY",
            listOf(
                Entry(
                    R.drawable.ic_extensions,
                    "Safer extension & userscript runtime",
                    "Userscripts (.user.js), userstyles (.user.css), and WebExtensions stay available behind the Enable extensions switch, plus null-prototype RPC payloads and strict JSON storage validation.",
                ),
                Entry(
                    R.drawable.ic_settings,
                    "Reliability & multi-activity fixes",
                    "Adblock 0L rebuild guard, owner-scoped PWA media controls, safe Downloads cleanup, resilient Spaces JSON, and multi-touch pill guards.",
                ),
            ),
        ),
        Section(
            "ADBLOCK & FIXES",
            listOf(
                Entry(
                    R.drawable.ic_shield,
                    "uBO scriptlet compatibility",
                    "Defined an isolated scriptletGlobals wrapper in cosmetic.js, activating dozens more uBO scriptlets and fixing scroll-lock issues on sites like uswitch.com.",
                ),
            ),
        ),
    )

    fun show(
        act: Activity,
        version: String = runCatching { act.packageManager.getPackageInfo(act.packageName, 0).versionName }.getOrNull() ?: "?",
        onClose: () -> Unit = {},
    ) {
        val col = Kit.Colors(act)
        val sky = Kit.sky()
        val s = Sheet(act, "What's new", "ORION $version · changes since $SINCE")

        // Hero summary banner
        val hero = LinearLayout(act).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable(
                GradientDrawable.Orientation.TL_BR,
                intArrayOf((sky[0] and 0x00FFFFFF) or 0x24000000, (sky[1] and 0x00FFFFFF) or 0x18000000),
            ).apply {
                cornerRadius = act.dp(20f)
                setStroke(act.dp(1f).toInt().coerceAtLeast(1), (sky[1] and 0x00FFFFFF) or 0x3D000000)
            }
            setPadding(act.dp(16f).toInt(), act.dp(14f).toInt(), act.dp(16f).toInt(), act.dp(14f).toInt())
        }
        val badges = LinearLayout(act).apply { gravity = Gravity.CENTER_VERTICAL }
        val verPill = Kit.text(act, "v$version", 11f, Color.WHITE, Kit.FUNKY).apply {
            background = GradientDrawable(GradientDrawable.Orientation.TL_BR, sky).apply { cornerRadius = act.dp(10f) }
            setPadding(act.dp(9f).toInt(), act.dp(3f).toInt(), act.dp(9f).toInt(), act.dp(3f).toInt())
        }
        if (Kit.luminance(sky[1]) > 0.65) verPill.setTextColor(0xFF111113.toInt())
        badges.addView(verPill)
        badges.addView(
            Kit.text(act, "Make the pill yours", 12f, col.soft, Kit.MEDIUM).apply {
                setPadding(act.dp(10f).toInt(), 0, 0, 0)
            },
        )
        hero.addView(badges)
        hero.addView(
            Kit.text(act, "Open Settings → Customize pill to choose the buttons and gestures you use most. Try them in the preview without leaving your page.", 13.5f, col.ink, Kit.MEDIUM, lines = 4).apply {
                setLineSpacing(act.dp(2f), 1f)
            },
            LinearLayout.LayoutParams(-1, -2).apply { topMargin = act.dp(9f).toInt() },
        )
        s.add(hero, LinearLayout.LayoutParams(-1, -2).apply {
            setMargins(act.dp(12f).toInt(), act.dp(2f).toInt(), act.dp(12f).toInt(), act.dp(6f).toInt())
        })

        // Categorized sections
        val totalEntries = sections.sumOf { it.entries.size }
        var idx = 0
        sections.forEach { sec ->
            val header = LinearLayout(act).apply {
                gravity = Gravity.CENTER_VERTICAL
                setPadding(act.dp(16f).toInt(), act.dp(14f).toInt(), act.dp(16f).toInt(), act.dp(6f).toInt())
            }
            header.addView(
                Kit.text(act, sec.label, 10.5f, col.soft, Kit.FUNKY).apply { letterSpacing = 0.14f },
                LinearLayout.LayoutParams(0, -2, 1f),
            )
            header.addView(Kit.text(act, "${sec.entries.size}", 11f, col.soft, Kit.BOLD))
            s.add(header)

            val card = LinearLayout(act).apply {
                orientation = LinearLayout.VERTICAL
                background = rounded(col.raised, act.dp(20f))
                setPadding(act.dp(4f).toInt(), act.dp(4f).toInt(), act.dp(4f).toInt(), act.dp(4f).toInt())
            }
            sec.entries.forEachIndexed { j, e ->
                if (j > 0) {
                    card.addView(
                        View(act).apply { setBackgroundColor(col.line) },
                        LinearLayout.LayoutParams(-1, act.dp(1f).toInt().coerceAtLeast(1)).apply {
                            marginStart = act.dp(64f).toInt(); marginEnd = act.dp(14f).toInt()
                        },
                    )
                }
                val row = LinearLayout(act).apply {
                    gravity = Gravity.TOP
                    setPadding(act.dp(12f).toInt(), act.dp(11f).toInt(), act.dp(14f).toInt(), act.dp(11f).toInt())
                }
                val k = idx++ / (totalEntries - 1f).coerceAtLeast(1f)
                val c1 = Color.HSVToColor(FloatArray(3).also {
                    Color.colorToHSV(sky[0], it)
                    it[0] = (it[0] + k * 55f) % 360f
                })
                val iconFg = if (Kit.luminance(sky[1]) > 0.65) 0xFF111113.toInt() else Color.WHITE
                val tile = Kit.tile(act, e.icon, 0, 38f, 12f, fg = iconFg).apply {
                    background = GradientDrawable(GradientDrawable.Orientation.TL_BR, intArrayOf(c1, sky[1])).apply {
                        cornerRadius = act.dp(12f)
                    }
                }
                row.addView(tile, LinearLayout.LayoutParams(act.dp(38f).toInt(), act.dp(38f).toInt()).apply {
                    topMargin = act.dp(1f).toInt()
                })
                val texts = LinearLayout(act).apply {
                    orientation = LinearLayout.VERTICAL
                    setPadding(act.dp(13f).toInt(), 0, 0, 0)
                }
                texts.addView(Kit.text(act, e.title, 14.5f, col.ink, Kit.FUNKY, lines = 2))
                texts.addView(
                    Kit.text(act, e.desc, 12.5f, col.soft, Kit.REGULAR, lines = 6).apply {
                        setLineSpacing(act.dp(2f), 1f)
                    },
                    LinearLayout.LayoutParams(-1, -2).apply { topMargin = act.dp(3f).toInt() },
                )
                row.addView(texts, LinearLayout.LayoutParams(0, -2, 1f))
                card.addView(row)
            }
            s.add(card, LinearLayout.LayoutParams(-1, -2).apply {
                marginStart = act.dp(12f).toInt(); marginEnd = act.dp(12f).toInt()
            })
        }

        s.add(Kit.text(act, "Thank you for testing ORION, reporting failed downloads and telling us which gestures felt awkward. Your feedback shaped this update. ❤️", 13f, col.ink, Kit.MEDIUM, lines = 8).apply {
            setPadding(act.dp(18f).toInt(), act.dp(18f).toInt(), act.dp(18f).toInt(), act.dp(8f).toInt())
        })
        s.option("View releases on GitHub", "Full commit history and older versions", R.drawable.ic_external) {
            runCatching {
                act.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://github.com/a-kay-raz/orion-browser/releases")))
            }
        }
        s.buttons(null, "Let's go") {}
        s.onClose(onClose)
        s.show()
    }
}
