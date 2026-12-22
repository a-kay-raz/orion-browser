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
import app.ember.browser.Updater

/**
 * Rich "What's new" changelog sheet shown once after an app update and reachable anytime from
 * Settings → Updates (or by tapping the version label at the bottom of Settings).
 */
object Changelog {
    private data class Entry(val icon: Int, val title: String, val desc: String)
    private data class Section(val label: String, val entries: List<Entry>)

    private const val SINCE = "v0.9.16"

    private val sections = listOf(
        Section(
            "NEW",
            listOf(
                Entry(
                    R.drawable.ic_tabs,
                    "Spaces (workspaces)",
                    "Organize tabs into named, color-accented Spaces with a locked OSIRIS default, optional isolated ProfileStore sessions, a Space filter bar in History, and a swipe-up-and-hold Space fan.",
                ),
                Entry(
                    R.drawable.ic_globe,
                    "Standalone Web Apps (PWAs)",
                    "Install https:// sites to your Home screen with manifest parsing, branded splash overlay, offline cache fallback, Find in page, adaptive safe-zone icons, separate Recents cards, Space-bound sessions, OAuth popups, and a Settings → Web apps manager.",
                ),
                Entry(
                    R.drawable.ic_reader,
                    "Built-in PDF & Markdown viewers",
                    "Open PDFs inline with lazy PdfRenderer zoom, go-to-page, and Android 15+ text search, and view .md files with a strict CSP and Black, White, or Paper theme parity — including from Android Open with.",
                ),
            ),
        ),
        Section(
            "MEDIA & UI POLISH",
            listOf(
                Entry(
                    R.drawable.ic_play,
                    "Background audio & seekbar",
                    "Reliable background playback with wake lock, lock-screen artwork and waveform seekbar for all media, and smarter audio-vs-video Picture-in-Picture.",
                ),
                Entry(
                    R.drawable.ic_sparkles,
                    "Pill polish & loading fixes",
                    "Deferred pill color cross-fade until first paint, Black-theme webpage flash fix, single dual-function nav chevron, ↙ suggestion insert arrow, debounced suggestions, and funky pill flashes.",
                ),
                Entry(
                    R.drawable.ic_phone,
                    "Sticky desktop mode",
                    "Canonical siteKey keeps desktop mode active across subdomains (while isolating multi-tenant hosts like *.vercel.app) and inherits desktop mode on new windows.",
                ),
            ),
        ),
        Section(
            "SECURITY & LEAN CORE",
            listOf(
                Entry(
                    R.drawable.ic_extensions,
                    "Leaner extension runtime",
                    "Removed Tier 2 Chrome/Firefox WebExtensions (.xpi/.crx) to keep OSIRIS fast and focused on userscripts (.user.js) and userstyles (.user.css).",
                ),
                Entry(
                    R.drawable.ic_shield,
                    "Hardened redirects, SSL & intents",
                    "Redirect-safe bounded fetchers (stripping cross-origin cookies and blocking HTTPS downgrades), cert-pinned SSL bypasses, confirmed PWA external-app launches, per-permission grants, and strict Markdown CSP.",
                ),
                Entry(
                    R.drawable.ic_lock,
                    "Multi-touch & stability fixes",
                    "Active-pointer tracking on the pill, Space fan detach cleanup, bounded PDF bitmaps and download/RPC limits, history(space_id, last) index, and owner-scoped multi-activity hooks.",
                ),
            ),
        ),
    )

    fun show(act: Activity, version: String = Updater.installedVersion(act), onClose: () -> Unit = {}) {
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
            Kit.text(act, "Spaces, PWAs & viewers", 12f, col.soft, Kit.MEDIUM).apply {
                setPadding(act.dp(10f).toInt(), 0, 0, 0)
            },
        )
        hero.addView(badges)
        hero.addView(
            Kit.text(act, "Workspaces, standalone Web Apps, inline PDF/Markdown viewers, and tighter security.", 13.5f, col.ink, Kit.MEDIUM, lines = 2).apply {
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
                act.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://github.com/${Updater.REPO}/releases")))
            }
        }
        s.buttons(null, "Let's go") {}
        s.onClose(onClose)
        s.show()
    }
}
