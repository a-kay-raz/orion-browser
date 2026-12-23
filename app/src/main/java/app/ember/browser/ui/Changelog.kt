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

    private const val SINCE = "v0.9.16"

    private val sections = listOf(
        Section(
            "HIGHLIGHTS",
            listOf(
                Entry(
                    R.drawable.ic_tabs,
                    "Spaces (workspaces)",
                    "Organize tabs into named, color-accented Spaces with a locked OSIRIS default, optional isolated ProfileStore sessions, a Space filter in History, and a pull-through Space fan (plus a + orb to create your first Space).",
                ),
                Entry(
                    R.drawable.ic_globe,
                    "Add apps to Home screen (PWAs)",
                    "Install https:// sites as standalone apps with manifest parsing, branded splash overlay, offline cache fallback, adaptive icons, separate Recents cards, Space-bound sessions, OAuth popups, Find in page, and Settings → Web apps.",
                ),
                Entry(
                    R.drawable.ic_reader,
                    "Built-in PDF & Markdown viewers",
                    "Open PDFs inline with lazy PdfRenderer zoom, go-to-page, and Android 15+ text search (pull-to-refresh disabled), and read .md files with a strict CSP and Black, White, or Paper theme parity — including from Android Open with.",
                ),
                Entry(
                    R.drawable.ic_shield,
                    "Stronger adblock & popup blocking",
                    "New ${'$'}popup rule matcher (~2,892 EasyList, uBO & AdGuard rules), lookahead-free uBO regex fallback (~109 rules), cross-site extensionless script blocking, Referer-aware ${'$'}third-party, 403 aborts, and click-hijack recovery.",
                ),
                Entry(
                    R.drawable.ic_play,
                    "YouTube, YT Music & Spotify in background",
                    "Keep playing with the screen off or in other apps — wake-locked background audio, lock-screen artwork and seekbar for all media, muted-autoplay filtering, and smarter audio-vs-video Picture-in-Picture.",
                ),
            ),
        ),
        Section(
            "EXPERIENCE & POLISH",
            listOf(
                Entry(
                    R.drawable.ic_sparkles,
                    "Gesture Guide & jelly pill",
                    "Versioned animated spotlight tour anchored to the real pill (replay in Settings), GPU jelly pill drag, single dual-function nav chevron, ↙ suggestion insert arrow, debounced suggestions, and deferred color cross-fades.",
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
                    R.drawable.ic_lock,
                    "Hardened redirects, SSL & intents",
                    "Redirect-safe bounded fetchers, cert-pinned SSL bypasses, normalized PWA scope matching, clamped intent:// actions and fallbacks, per-permission grants, and strict Markdown CSP.",
                ),
                Entry(
                    R.drawable.ic_settings,
                    "Reliability & multi-activity fixes",
                    "Adblock 0L rebuild guard, owner-scoped PWA media controls, safe Downloads cleanup, resilient Spaces JSON, Paper Incognito card contrast, and multi-touch pill guards.",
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
        val s = Sheet(act, "What's new", "OSIRIS $version · changes since $SINCE")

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
            Kit.text(act, "Biggest update yet", 12f, col.soft, Kit.MEDIUM).apply {
                setPadding(act.dp(10f).toInt(), 0, 0, 0)
            },
        )
        hero.addView(badges)
        hero.addView(
            Kit.text(act, "Spaces, Home screen Web Apps, PDF & Markdown viewers, stronger ad/popup blocking, and YouTube, YT Music & Spotify background play.", 13.5f, col.ink, Kit.MEDIUM, lines = 3).apply {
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
                act.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://github.com/a-kay-raz/osiris-browser/releases")))
            }
        }
        s.buttons(null, "Let's go") {}
        s.onClose(onClose)
        s.show()
    }
}
