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

    private const val SINCE = "v1.1.0"

    private val sections = listOf(
        Section(
            "FIXES & MEDIA",
            listOf(
                Entry(
                    R.drawable.ic_palette,
                    "Fixed forced dark mode on Light-mode phones",
                    "Restored Light base theme in values/themes.xml so phones using Light mode no longer force Google, GitHub, BBC, and other sites into dark mode.",
                ),
                Entry(
                    R.drawable.ic_play,
                    "Side media button & seamless tab switching",
                    "Kept the normal pill (title, Back chevron, tap for address bar) while media plays and moved Play/Pause to a symmetric side button (hold to jump to the media tab). Playing songs stay attached and held when opening or switching tabs.",
                ),
                Entry(
                    R.drawable.ic_sparkles,
                    "Google profile scroll & cleaner White pill",
                    "Enabled subframe and Shadow DOM scroll tracking so inner drawers like Google's profile menu scroll back up without triggering pull-to-refresh, removed the White-mode pill and drag shadows, and matched Play/+ spacing.",
                ),
            ),
        ),
        Section(
            "TABS, HISTORY & HOME",
            listOf(
                Entry(
                    R.drawable.ic_tabs,
                    "Tab preservation, Auto-close & Pill gestures",
                    "Kept all tabs (including Incognito and when Restore tabs is off) across theme/dark-mode recreate, added Auto-close tabs (Off / 7 / 14 / 30 days), and added a Pill swipe gestures toggle.",
                ),
                Entry(
                    R.drawable.ic_history,
                    "Scoped History Clear, pagination & isolated Space clear",
                    "History Clear now deletes only active Space/search matches (button shows Filtered), loads older entries as you scroll, and Clear browsing data now clears isolated Space profiles too.",
                ),
                Entry(
                    R.drawable.ic_home,
                    "Shared Home note/clock & 12/24h format",
                    "Moved sticky note and clock style into app preferences (migrating existing localStorage values, skipping Incognito saves), and made the Home clock follow the phone's 12/24-hour setting.",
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
            Kit.text(act, "Dark-mode, media & pill fixes", 12f, col.soft, Kit.MEDIUM).apply {
                setPadding(act.dp(10f).toInt(), 0, 0, 0)
            },
        )
        hero.addView(badges)
        hero.addView(
            Kit.text(act, "Fixed forced dark websites on Light-mode phones, kept music playing when opening new tabs with a symmetric side media button, fixed Google profile drawer scroll, removed White-mode pill shadows, and added scoped History Clear, pagination, Auto-close tabs, and Pill swipe gestures.", 13.5f, col.ink, Kit.MEDIUM, lines = 4).apply {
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
